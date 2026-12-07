package me.rerere.rikkahub.ui.components.ai

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Package01
/** 本机安装的一个应用，[apkPath] 是安装包在磁盘上的实际位置 */
internal data class InstalledApp(
    val packageName: String,
    val label: String,
    val apkPath: String,
    val isSystem: Boolean,
    val versionName: String?,
)

private data class AppQueryResult(
    val apps: List<InstalledApp>,
    val denied: Boolean,
)

/**
 * 读出本机所有可见应用。
 *
 * 没有 QUERY_ALL_PACKAGES 的话 Android 11 起只会返回一部分包，这里把「结果为空」当成
 * 权限没拿到，交给界面提示，而不是静默显示一个空列表。
 */
private fun queryInstalledApps(context: Context, includeSystem: Boolean): AppQueryResult {
    val pm = context.packageManager
    val self = context.packageName
    val apps = pm.getInstalledPackages(0).mapNotNull { info ->
        val appInfo = info.applicationInfo ?: return@mapNotNull null
        if (info.packageName == self) return@mapNotNull null
        val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        if (isSystem && !includeSystem) return@mapNotNull null
        val apk = appInfo.sourceDir?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (!File(apk).isFile) return@mapNotNull null
        InstalledApp(
            packageName = info.packageName,
            label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrDefault(info.packageName),
            apkPath = apk,
            isSystem = isSystem,
            versionName = info.versionName,
        )
    }
    return AppQueryResult(apps = apps, denied = apps.isEmpty())
}

/**
 * 「本机应用」页：列已装应用，按名称首字母排序，支持搜索和多选。
 *
 * 选中的是应用本身，确认后由调用方把对应安装包复制成附件。
 */
@Composable
internal fun InstalledAppsPickerPage(
    onBack: () -> Unit,
    onConfirm: (List<InstalledApp>) -> Unit,
) {
    val context = LocalContext.current
    var keyword by remember { mutableStateOf("") }
    var includeSystem by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }

    val result by produceState(
        initialValue = AppQueryResult(emptyList(), denied = false),
        includeSystem,
    ) {
        value = withContext(Dispatchers.IO) { queryInstalledApps(context, includeSystem) }
    }

    val collator = remember { Collator.getInstance(Locale.getDefault()) }
    val byLabel = remember(collator) { Comparator<InstalledApp> { a, b -> collator.compare(a.label, b.label) } }
    val visible = remember(result.apps, keyword, byLabel) {
        val text = keyword.trim()
        result.apps
            .filter {
                text.isEmpty() ||
                    it.label.contains(text, ignoreCase = true) ||
                    it.packageName.contains(text, ignoreCase = true)
            }
            .sortedWith(byLabel)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(HugeIcons.ArrowLeft01, contentDescription = null)
            }
            Text(text = "本机应用", style = MaterialTheme.typography.titleMedium)
        }

        OutlinedTextField(
            value = keyword,
            onValueChange = { keyword = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            placeholder = { Text("搜索应用名或包名") },
            singleLine = true,
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "包含系统应用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Switch(checked = includeSystem, onCheckedChange = { includeSystem = it })
        }

        HorizontalDivider()

        when {
            result.denied && result.apps.isEmpty() -> {
                Text(
                    text = "读不到应用列表。可能是系统限制了应用可见性，或这台设备上没有第三方应用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp),
                )
            }

            visible.isEmpty() -> {
                Text(
                    text = "没有匹配的应用",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }

            else -> {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(visible, key = { it.packageName }) { app ->
                        val checked = app.packageName in selected
                        ListItem(
                            modifier = Modifier.clickable {
                                selected = if (checked) {
                                    selected - app.packageName
                                } else {
                                    selected + app.packageName
                                }
                            },
                            leadingContent = {
                                Icon(HugeIcons.Package01, contentDescription = null)
                            },
                            headlineContent = {
                                Text(text = app.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Text(
                                    text = app.packageName + (app.versionName?.let { " · $it" } ?: ""),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingContent = {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        selected = if (checked) {
                                            selected - app.packageName
                                        } else {
                                            selected + app.packageName
                                        }
                                    },
                                )
                            },
                        )
                    }
                }
            }
        }

        Button(
            onClick = {
                onConfirm(visible.filter { it.packageName in selected })
            },
            enabled = selected.isNotEmpty(),
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Text(if (selected.isEmpty()) "选择要添加的应用" else "添加 ${selected.size} 个应用")
        }
    }
}

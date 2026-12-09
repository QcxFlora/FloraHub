package me.rerere.rikkahub.ui.pages.setting

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import me.rerere.rikkahub.service.KeepAliveAccessibilityService
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus

/**
 * 「通用」偏好设置。
 *
 * 这里放的是不属于主题、界面、网络的那些全局能力，目前是无障碍保活。
 */
@Composable
fun SettingPreferencesCommonPage() {
    val context = LocalContext.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("通用") },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                // 保活没有本地开关：授予无障碍权限就保活，撤销就停止。
                // 这一项只显示状态，开关动作全部交给系统设置。
                // 注意：CardGroup 的 content 不是 Composable lambda，状态必须在它外面取。
                val keepAliveEnabled = rememberAccessibilityServiceEnabled()
                CardGroup {
                    item(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        headlineContent = { Text("无障碍保活") },
                        supportingContent = {
                            Text(
                                if (keepAliveEnabled) {
                                    "已开启：熄屏和切后台时进程不会被回收，CPU 保持唤醒"
                                } else {
                                    "未开启：点击前往系统设置授予无障碍权限。授权即保活，撤销即停止"
                                }
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = keepAliveEnabled,
                                onCheckedChange = null,
                            )
                        },
                    )
                }
            }
        }
    }
}

/**
 * 无障碍服务当前是否已启用。
 *
 * 保活完全由这个状态决定：服务在就持锁保活，服务被撤销锁就释放。
 * 所以界面只读它来显示，不另存一份自己的开关状态。
 */
@Composable
private fun rememberAccessibilityServiceEnabled(): Boolean {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
    // 从系统设置返回时要重新读，否则显示的永远是进页面那一刻的状态
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        enabled = isAccessibilityServiceEnabled(context)
    }
    return enabled
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
    val expectedId = "${context.packageName}/${KeepAliveAccessibilityService::class.java.name}"
    return manager
        .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .any { it.id == expectedId }
}

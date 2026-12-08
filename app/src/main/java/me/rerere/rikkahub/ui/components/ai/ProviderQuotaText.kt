package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.QuotaQuery
import me.rerere.ai.provider.QuotaQueryMode
import me.rerere.ai.provider.UsageWindow
import me.rerere.ai.provider.supportsQuota
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.DashboardSpeed02
import me.rerere.hugeicons.stroke.MoneyBag02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.web.WebQuotaFetcher
import me.rerere.rikkahub.utils.SimpleCache
import me.rerere.rikkahub.utils.toDp
import org.koin.compose.koinInject
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

private val cache = SimpleCache.builder<String, ProviderQuota>()
    .expireAfterWrite(2, TimeUnit.MINUTES)
    .build()

/**
 * 查询提供商的额度，结果缓存 2 分钟，失败不缓存。返回 null 表示还在查询。
 *
 * 调用前先用 [supportsQuota] 判断有没有额度可查。
 */
@Composable
fun rememberProviderQuota(providerSetting: ProviderSetting): Result<ProviderQuota>? {
    val providerManager = koinInject<ProviderManager>()
    val context = LocalContext.current
    // 查询配置或登录的账号变了要重新查
    val cacheKey = "${providerSetting.id}," + when (providerSetting) {
        is ProviderSetting.ApiKey -> providerSetting.quotaQuery.hashCode()
        is ProviderSetting.Account -> providerSetting.credential?.accountId
    }
    val quota by produceState(
        initialValue = cache.getIfPresent(cacheKey)?.let { Result.success(it) },
        cacheKey,
    ) {
        val cached = cache.getIfPresent(cacheKey)
        if (cached != null) {
            value = Result.success(cached)
            return@produceState
        }
        value = null
        value = runCatching { queryQuota(providerManager, providerSetting, context) }
            .onSuccess { cache.put(cacheKey, it) }
    }
    return quota
}

/** 一行显示额度，用在模型列表的提供商标题和设置项的副标题上 */
@Composable
fun ProviderQuotaText(
    providerSetting: ProviderSetting,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified
) {
    if (!providerSetting.supportsQuota) return
    QuotaLabel(result = rememberProviderQuota(providerSetting), modifier = modifier, style = style, color = color)
}

/**
 * 每 [intervalMillis] 重新查一次额度，给聊天页输入框边上实时显示用。
 * 不做缓存：查询本身失败时显示错误，等下一次轮询恢复。
 *
 * 间隔别调小：查询余额要走一次提供商接口，有的平台按请求计费或计次，
 * 一秒一次等于让人白扣钱。
 */
@Composable
fun rememberLiveProviderQuota(
    providerSetting: ProviderSetting,
    intervalMillis: Long = 10_000L,
    enabled: Boolean = true,
    // 变一次就立刻重查，不需要等下一轮
    refreshKey: Int = 0,
): Result<ProviderQuota>? {
    val providerManager = koinInject<ProviderManager>()
    val context = LocalContext.current
    var result by remember(providerSetting.id, providerSetting.hashCode()) {
        mutableStateOf<Result<ProviderQuota>?>(null)
    }
    LaunchedEffect(providerSetting.id, providerSetting.hashCode(), enabled, refreshKey) {
        if (!enabled) return@LaunchedEffect
        while (currentCoroutineContext().isActive) {
            result = runCatching { queryQuota(providerManager, providerSetting, context) }
            delay(intervalMillis)
        }
    }
    return result
}

/** 网页模式的查询配置；没填地址或没标记时返回 null，回落到接口查询 */
private fun ProviderSetting.webQuotaQuery(): QuotaQuery? =
    (this as? ProviderSetting.ApiKey)?.quotaQuery?.takeIf {
        it.mode == QuotaQueryMode.WEB && it.webUrl.isNotBlank() && it.webXPath.isNotBlank()
    }

private suspend fun queryQuota(
    providerManager: ProviderManager,
    providerSetting: ProviderSetting,
    context: android.content.Context,
): ProviderQuota {
    val web = providerSetting.webQuotaQuery()
    if (web != null) {
        return ProviderQuota.Balance(
            WebQuotaFetcher.fetch(context, web.webUrl, web.webXPath)
        )
    }
    return providerManager.getProviderByType(providerSetting).getQuota(providerSetting)
        ?: error("Quota is not available")
}

/** 和 [ProviderQuotaText] 一样，但定期重新查询；接口模式点一下可以立刻再查 */
@Composable
fun LiveProviderQuotaText(
    providerSetting: ProviderSetting,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    enabled: Boolean = true,
) {
    if (!providerSetting.supportsQuota) return
    // 网页模式读的是本地那个常驻 WebView，不发网络请求，一秒一次不花钱；
    // 接口模式每查一次都打提供商的余额接口，十秒一次，点一下立刻重查
    val isWebMode = (providerSetting as? ProviderSetting.ApiKey)
        ?.quotaQuery?.mode == QuotaQueryMode.WEB
    val intervalMillis = if (isWebMode) 1_000L else 10_000L
    var refreshKey by remember { mutableIntStateOf(0) }
    QuotaLabel(
        result = rememberLiveProviderQuota(providerSetting, intervalMillis, enabled, refreshKey),
        modifier = if (isWebMode) {
            modifier
        } else {
            modifier.clickable { refreshKey++ }
        },
        style = style,
        color = color,
    )
}

@Composable
private fun QuotaLabel(
    result: Result<ProviderQuota>?,
    modifier: Modifier,
    style: TextStyle,
    color: Color,
) {
    val quota = result?.getOrNull()
    val text = when {
        result == null -> "~"
        // 查询失败只给中文短提示：英文异常原文又长又会顶开布局，原因写日志里
        quota == null -> "查询失败"
        else -> when (quota) {
            is ProviderQuota.Balance -> quota.value
            is ProviderQuota.UsageLimits -> quota.windows.joinToString(" · ") { window ->
                "${window.shortLabel()} ${window.usedPercent.roundToInt()}%".trim()
            }
        }
    }

    // 余额为负时用警示色，负号本身原样显示，不做任何过滤
    val negative = (quota as? ProviderQuota.Balance)?.value?.trim()?.startsWith("-") == true

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = if (quota is ProviderQuota.UsageLimits) HugeIcons.DashboardSpeed02 else HugeIcons.MoneyBag02,
            contentDescription = null,
            modifier = Modifier.size(style.fontSize.toDp()),
            tint = if (negative) {
                MaterialTheme.colorScheme.error
            } else {
                color.takeOrElse { LocalContentColor.current }
            }
        )
        Text(
            text = text,
            style = style,
            maxLines = 1,
            // 查询失败时错误信息可能很长，不限宽会把同一排后面的按钮挤出屏幕
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 110.dp),
            color = if (negative) MaterialTheme.colorScheme.error else color
        )
    }
}

private enum class WindowUnit(val minutes: Int, val suffix: String) {
    WEEK(7 * 24 * 60, "w"),
    DAY(24 * 60, "d"),
    HOUR(60, "h"),
    MINUTE(1, "m"),
}

// 按能整除的最大单位拆分窗口长度：300 -> 5 小时，10080 -> 1 周
private fun Int.toWindowSpan(): Pair<Int, WindowUnit> {
    val unit = WindowUnit.entries.first { this % it.minutes == 0 }
    return this / unit.minutes to unit
}

// 300 -> 5h，10080 -> 1w，未知时为空
internal fun UsageWindow.shortLabel(): String {
    val (count, unit) = windowMinutes?.toWindowSpan() ?: return ""
    return "$count${unit.suffix}"
}

// 5 小时 -> 5-hour limit，一周 -> Weekly limit
@Composable
internal fun UsageWindow.longLabel(): String {
    val (count, unit) = windowMinutes?.toWindowSpan()
        ?: return stringResource(R.string.setting_provider_page_usage_limit)
    return when (unit) {
        WindowUnit.WEEK -> if (count == 1) {
            stringResource(R.string.setting_provider_page_usage_limit_weekly)
        } else {
            stringResource(R.string.setting_provider_page_usage_limit_weeks, count)
        }

        WindowUnit.DAY -> if (count == 1) {
            stringResource(R.string.setting_provider_page_usage_limit_daily)
        } else {
            stringResource(R.string.setting_provider_page_usage_limit_days, count)
        }

        WindowUnit.HOUR -> stringResource(R.string.setting_provider_page_usage_limit_hours, count)
        WindowUnit.MINUTE -> stringResource(R.string.setting_provider_page_usage_limit_minutes, count)
    }
}

package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * 提供商的额度状态，由 [Provider.getQuota] 返回。
 *
 * 按语义而不是按提供商分类型，界面按类型分别展示；新的提供商优先复用已有类型。
 */
sealed interface ProviderQuota {
    /** 余额。用户自定义查询（[QuotaQuery]）的结果都归到这里 */
    data class Balance(val value: String) : ProviderQuota

    /** 订阅制的用量限制，按时间窗口统计已用比例 */
    data class UsageLimits(
        val windows: List<UsageWindow>,
        // 已经触发限额，暂时不能继续使用
        val limitReached: Boolean,
    ) : ProviderQuota
}

data class UsageWindow(
    // 0~100
    val usedPercent: Double,
    // 窗口长度，未知时为 null
    val windowMinutes: Int?,
    val resetsAt: Instant?,
)

/**
 * 用户自定义的额度查询，只有 API Key 类提供商有。账号类的查询写死在各自的 Provider 里，
 * 不让用户配置，账号凭据就不会被发往自定义地址。
 *
 * [url]、[headers] 的值和 [body] 可以引用 [VARIABLES] 里的变量，写作 `{{apiKey}}`。
 * [body] 只在 [method] 为 POST 时发送，按 JSON 发出。
 * 查询结果按 [resultPath] 从响应 JSON 里取值，表达式语法见 `evaluateJsonExpr`。
 */
@Serializable
data class QuotaQuery(
    val enabled: Boolean = false,
    // HTTP：按 url/headers 请求接口取 JSON；WEB：打开网页，取标记的那段文字
    val mode: QuotaQueryMode = QuotaQueryMode.HTTP,
    // 网页模式：余额页地址
    val webUrl: String = "",
    // 标记时记录的节点路径，抓取时按它取文字
    val webXPath: String = "",
    // 标记时的文字样例，只用于界面确认
    val webSample: String = "",
    val method: QuotaQueryMethod = QuotaQueryMethod.GET,
    val url: String = "{{baseUrl}}/credits",
    // 鉴权头也在这里配置，默认值按提供商类型给
    val headers: List<CustomHeader> = listOf(CustomHeader("Authorization", "Bearer {{apiKey}}")),
    val body: String = "",
    val resultPath: String = "data.total_usage",
) {
    companion object {
        const val VARIABLE_BASE_URL = "baseUrl"

        // 填了多个 key 时取其中一个，和对话请求一样轮换
        const val VARIABLE_API_KEY = "apiKey"

        val VARIABLES = listOf(VARIABLE_BASE_URL, VARIABLE_API_KEY)
    }
}

@Serializable
enum class QuotaQueryMethod {
    GET,
    POST,
}

/** 额度查询的取值方式 */
@Serializable
enum class QuotaQueryMode {
    /** 请求接口，按 JSON 路径取值 */
    HTTP,

    /** 打开余额网页，取用户长按标记的那段文字 */
    WEB,
}

/** 是否有额度可查，界面据此决定要不要显示 */
val ProviderSetting.supportsQuota: Boolean
    get() = when (this) {
        is ProviderSetting.ApiKey -> quotaQuery.enabled
        is ProviderSetting.Account -> credential != null
    }

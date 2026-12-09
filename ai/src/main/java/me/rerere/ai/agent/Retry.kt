package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 请求模型失败时的重试策略：最多重试 [maxRetries] 次，等待时间从 [initialDelay] 开始每次翻倍。
 *
 * 默认只重试 [IOException]，也就是连不上、超时、读到一半断开这类网络故障。
 */
data class RetryPolicy(
    val maxRetries: Int,
    val initialDelay: Duration = 1.seconds,
    val retryOn: (Throwable) -> Boolean = { it is IOException },
) {
    companion object {
        val NONE = RetryPolicy(maxRetries = 0)

        /** 网络自动重试：最多 3 次，间隔 1s、2s、4s */
        val NETWORK = RetryPolicy(maxRetries = 3)
    }
}

/** 第 [retry] 次重试（共 [maxRetries] 次）将在 [delay] 后开始，[cause] 是上一次失败的原因 */
data class RetryAttempt(
    val cause: Throwable,
    val retry: Int,
    val maxRetries: Int,
    val delay: Duration,
)

/**
 * 按 [policy] 执行 [block]：失败且允许重试时先调用 [onRetry]，等待后再执行一次。
 */
suspend fun <T> withRetry(
    policy: RetryPolicy,
    onRetry: suspend (RetryAttempt) -> Unit = {},
    block: suspend () -> T,
): T {
    var retries = 0
    var rateLimitRetries = 0
    while (true) {
        try {
            return block()
        } catch (error: Throwable) {
            // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
            // 先检查协程状态，确保取消不会被当作网络波动重新拉起。
            currentCoroutineContext().ensureActive()
            if (error is CancellationException) throw error

            // 免费模型常见的限流（访问量大、并发超限）：不弹给用户，
            // 保持「正在请求」的转圈，快速重试到拿到结果为止
            if (isRateLimited(error)) {
                if (rateLimitRetries >= RATE_LIMIT_MAX_RETRIES) throw error
                rateLimitRetries++
                delay(RATE_LIMIT_RETRY_DELAY_MS)
                continue
            }

            if (retries >= policy.maxRetries || !policy.retryOn(error)) {
                throw error
            }
            retries++
            val backoff = policy.initialDelay * (1 shl (retries - 1))
            onRetry(RetryAttempt(error, retries, policy.maxRetries, backoff))
            delay(backoff)
        }
    }
}

/**
 * 判断是不是限流类错误。
 *
 * 免费额度模型最常返回的不是网络故障，而是「访问量大 / 并发超限 / 稍后重试」，
 * 这类错误重试就会好，没必要弹给用户看。
 */
private fun isRateLimited(error: Throwable): Boolean {
    val text = buildString {
        append(error.message.orEmpty())
        append(' ')
        append(error.cause?.message.orEmpty())
    }.lowercase()
    return text.contains("429") ||
        text.contains("rate limit") ||
        text.contains("too many requests") ||
        text.contains("overloaded") ||
        text.contains("server busy") ||
        text.contains("访问量") ||
        text.contains("请求过于频繁") ||
        text.contains("服务繁忙") ||
        text.contains("并发")
}

/** 限流时的重试上限与间隔：0.5 秒一发，最多 120 次，约 60 秒窗口 */
private const val RATE_LIMIT_MAX_RETRIES = 120
private const val RATE_LIMIT_RETRY_DELAY_MS = 500L

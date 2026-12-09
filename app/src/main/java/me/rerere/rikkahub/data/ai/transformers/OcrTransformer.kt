package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.cache.LruCache
import me.rerere.common.cache.SingleFileCacheStore
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import kotlin.time.Duration.Companion.days
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.withRetry
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

private const val TAG = "OcrTransformer"

/** 图片描述存在 Image.metadata 的这个键上，随消息一起落库 */
const val METADATA_KEY = "image_description"

object OcrTransformer : InputMessageTransformer, KoinComponent {
    private val cache by lazy {
        val context = get<Context>()
        val json = Json { allowStructuredMapKeys = true }
        val store = SingleFileCacheStore(
            file = File(context.cacheDir, "ocr_cache.json"),
            keySerializer = String.serializer(),
            valueSerializer = String.serializer(),
            json = json
        )
        LruCache(
            capacity = 64,
            store = store,
            deleteOnEvict = true,
            preloadFromStore = true,
            expireAfterWriteMillis = 3.days.inWholeMilliseconds,
        )
    }

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (ctx.model.inputModalities.contains(Modality.IMAGE)) {
            return messages
        }

        val hasImages = messages.any { message ->
            message.parts.any { it is UIMessagePart.Image && it.url.startsWith("file:") }
        }
        if (!hasImages) return messages

        return withContext(Dispatchers.IO) {
            try {
                ctx.processingStatus.value = "正在识别图片..."
                messages.map { message ->
                    message.copy(
                        parts = message.parts.map { part ->
                            when {
                                part is UIMessagePart.Image && part.url.startsWith("file:") -> {
                                    UIMessagePart.Text(performOcr(part))
                                }

                                else -> part
                            }
                        }
                    )
                }
            } finally {
                ctx.processingStatus.value = null
            }
        }
    }

    suspend fun performOcr(part: UIMessagePart.Image, forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            // 1. 消息里已经存过描述：直接用，历史里不再重复识别
            part.metadata?.get(METADATA_KEY)?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }

            // 2. 文件缓存（换模型、换会话时的兜底）
            cache.get(part.url)?.let { cachedResult ->
                Log.i(TAG, "performOcr: Using cached result for ${part.url}")
                return cachedResult
            }
        }

        val settings = get<SettingsStore>().settingsFlow.value
        val model = settings.findModelById(settings.ocrModelId)
            ?: error("没有配置图片识别模型，无法识别这张图")
        val providerSetting = model.findProvider(settings.providers)
            ?: error("图片识别模型没有可用的提供方")
        val provider = get<UsageRecorder>().wrap(
            get<ProviderManager>().getProviderByType(providerSetting),
            UsageTag(UsageSource.OCR),
        )

        // 和主请求走同一套重试：免费模型限流时自动退避，不会一句话失败就把错误当描述
        val result = withRetry(RetryPolicy.NETWORK) {
            provider.generateText(
                providerSetting = providerSetting,
                messages = listOf(
                    UIMessage.system(settings.ocrPrompt),
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Image(part.url)),
                    ),
                ),
                params = TextGenerationParams(
                    model = model,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies,
                ),
            )
        }

        val content = result.message.toText().trim()
        // 免费模型限流时会把「访问量过大」这类话当正文返回，那不是描述
        if (content.isBlank() || looksLikeServiceError(content)) {
            error("图片识别失败，返回内容不是描述：$content")
        }
        Log.i(TAG, "performOcr: ${content.length} chars")

        val ocrResult = """
            <image_file_ocr>
               $content
            </image_file_ocr>
            * The image_file_ocr tag contains a description of an image that the user uploaded to you, not the user's prompt.
        """.trimIndent()

        cache.put(part.url, ocrResult)
        return ocrResult
    }

}

/** 判断识别结果其实是服务端错误话术，而不是真正的图片描述 */
private fun looksLikeServiceError(text: String): Boolean {
    val lower = text.lowercase()
    return lower.contains("访问量") ||
        lower.contains("请求过于频繁") ||
        lower.contains("服务繁忙") ||
        lower.contains("稍后重试") ||
        lower.contains("rate limit") ||
        lower.contains("too many requests") ||
        lower.contains("429") ||
        lower.contains("overloaded") ||
        lower.contains("current period") ||
        (lower.length < 40 && (lower.contains("error") || lower.contains("failed")))
}

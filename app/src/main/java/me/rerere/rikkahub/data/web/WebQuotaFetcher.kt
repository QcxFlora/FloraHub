package me.rerere.rikkahub.data.web

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 网页模式的余额抓取：开一个不可见的 WebView 打开余额页，等页面渲染完再按标记的 XPath 取文字。
 *
 * 和标记页面共用 WebView 的 Cookie 存储，用户在那里登录过，这里就能直接用。
 * 抓不到内容时抛错并说明是超时、没登录还是页面结构变了，不返回空值。
 */
object WebQuotaFetcher {
    private const val RENDER_DELAY_MS = 1_500L
    private const val TIMEOUT_MS = 30_000L

    suspend fun fetch(context: Context, url: String, xpath: String): String {
        require(url.isNotBlank()) { "还没有填余额网页地址" }
        require(xpath.isNotBlank()) {
            "还没有标记余额文字：打开余额网页，长按显示余额的地方，再点「标记为余额」"
        }
        val text = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.Main) { load(context.applicationContext, url, xpath) }
        } ?: error("打开余额网页超时（${TIMEOUT_MS / 1000} 秒），检查网络，或先在网页里登录一次")
        return text.trim().ifBlank {
            error("页面上没找到已标记的文字。网页结构可能变了，重新标记一次；需要登录的站点先打开网页登录")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun load(context: Context, url: String, xpath: String): String =
        suspendCancellableCoroutine { cont ->
            val view = WebView(context)
            var finished = false
            fun finish(result: Result<String>) {
                if (finished) return
                finished = true
                view.stopLoading()
                view.destroy()
                result.onSuccess { cont.resume(it) }
                    .onFailure { cont.resumeWithException(it) }
            }
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, pageUrl: String) {
                    // 余额多半是 JS 渲染出来的，onPageFinished 时可能还没有，等一拍再取
                    view.postDelayed({
                        view.evaluateJavascript(script(xpath)) { raw ->
                            val text = runCatching {
                                Json.parseToJsonElement(raw).jsonPrimitive.content
                            }.getOrElse { "" }
                            finish(Result.success(text))
                        }
                    }, RENDER_DELAY_MS)
                }
            }
            cont.invokeOnCancellation {
                view.post {
                    if (!finished) {
                        finished = true
                        view.destroy()
                    }
                }
            }
            view.loadUrl(url)
        }

    private fun script(xpath: String): String {
        val literal = JsonPrimitive(xpath).toString()
        return """
            (function() {
              try {
                var node = document.evaluate($literal, document, null,
                  XPathResult.FIRST_ORDERED_NODE_TYPE, null).singleNodeValue;
                if (!node) return '';
                return ((node.innerText || node.textContent || '') + '').trim();
              } catch (e) {
                return '';
              }
            })()
        """.trimIndent()
    }
}

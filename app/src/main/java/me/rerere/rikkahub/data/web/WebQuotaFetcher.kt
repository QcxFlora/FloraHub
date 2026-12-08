package me.rerere.rikkahub.data.web

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 网页模式的余额抓取。
 *
 * 有些站点只能登录后在网页上看余额，这里用一个常驻的隐藏 WebView 打开余额页：
 * 第一次加载完就留着，之后每秒只执行一次取值脚本，页面自己刷新数据时能立刻读到；
 * 每隔一段时间重新加载一次，防止单页应用长时间不更新。
 *
 * 和标记页面共用 WebView 的 Cookie 存储，用户在那里登录过，这里就直接能用。
 * 抓不到内容时抛错并说明是超时、没登录还是页面结构变了，不返回空值。
 */
object WebQuotaFetcher {
    private const val RENDER_DELAY_MS = 1_200L
    private const val LOAD_TIMEOUT_MS = 10_000L
    private const val RELOAD_AFTER_MS = 30_000L

    // 单页应用的余额是异步渲染的，页面加载完那一刻往往还没有内容，多试几次再判失败
    private const val READ_RETRY_WINDOW_MS = 8_000L
    private const val EVALUATE_TIMEOUT_MS = 3_000L

    private class Session(val view: WebView, val url: String) {
        var ready = CompletableDeferred<Unit>()
        var loadedAt = 0L
    }

    private var session: Session? = null

    suspend fun fetch(context: Context, url: String, xpath: String): String {
        require(url.isNotBlank()) { "还没有填余额网页地址" }
        require(xpath.isNotBlank()) {
            "还没有标记余额文字：打开余额网页，长按显示余额的地方，再点「标记为余额」"
        }
        return withContext(Dispatchers.Main) {
            // 不转 applicationContext：要拿 Activity 的窗口把 WebView 挂上去，否则某些机型不执行 JS
            val current = ensureSession(context, normalizeQuotaUrl(url))
            if (!current.ready.isCompleted) {
                val loaded = withTimeoutOrNull(LOAD_TIMEOUT_MS) { current.ready.await(); true } ?: false
                if (!loaded) {
                    // 有些页面 onPageFinished 迟迟不来，但内容其实已经渲染了，照样往下取值
                    android.util.Log.w("QuotaWeb", "余额页没有在 ${LOAD_TIMEOUT_MS}ms 内报告加载完成，先尝试取值")
                }
            }
            if (System.currentTimeMillis() - current.loadedAt > RELOAD_AFTER_MS) {
                reload(current)
            }
            var text = ""
            val deadline = System.currentTimeMillis() + READ_RETRY_WINDOW_MS
            while (System.currentTimeMillis() < deadline) {
                text = withTimeoutOrNull(EVALUATE_TIMEOUT_MS) { evaluate(current.view, xpath) }.orEmpty()
                if (text.isNotBlank()) break
                delay(400)
            }
            text.trim().ifBlank {
                error("页面上没找到已标记的文字。网页结构可能变了，重新标记一次；需要登录的站点先打开网页登录")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureSession(context: Context, url: String): Session {
        val existing = session
        if (existing != null && existing.url == url) return existing
        existing?.view?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        val view = WebView(context).apply {
            // 和标记页用同一套配置：UA、Cookie、混合内容必须一致，否则登录态和页面内容都对不上
            applyQuotaProfile()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, pageUrl: String) {
                    view.postDelayed({ session?.takeIf { it.view === view }?.let(::markReady) }, RENDER_DELAY_MS)
                }
            }
            installPopupHandler(this)
        }
        // 没挂到窗口上的 WebView 在部分机型上不会执行 JavaScript，
        // evaluateJavascript 永远不回调，读余额就一直是「~」。挂一个 1x1 的透明视图给它
        context.findActivity()?.window?.decorView
            ?.let { decor -> (decor as? ViewGroup)?.addView(view, ViewGroup.LayoutParams(1, 1)) }
        val created = Session(view, url)
        session = created
        view.loadUrl(url)
        return created
    }

    private fun reload(current: Session) {
        current.loadedAt = System.currentTimeMillis()
        current.view.reload()
    }

    /** 抓取时也可能遇到 window.open，交回当前 WebView 处理，别让请求丢掉 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun installPopupHandler(view: WebView) {
        view.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message,
            ): Boolean {
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(view.context).apply {
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView, request: android.webkit.WebResourceRequest): Boolean {
                            view.loadUrl(request.url.toString())
                            destroy()
                            return true
                        }
                    }
                }
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }
    }

    private fun Context.findActivity(): Activity? {
        var current: Context = this
        while (current is android.content.ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    private fun markReady(current: Session) {
        current.loadedAt = System.currentTimeMillis()
        if (!current.ready.isCompleted) current.ready.complete(Unit)
    }

    private suspend fun evaluate(view: WebView, xpath: String): String =
        suspendCancellableCoroutine { cont ->
            view.evaluateJavascript(script(xpath)) { raw ->
                val text = runCatching {
                    Json.parseToJsonElement(raw).jsonPrimitive.content
                }.getOrElse { "" }
                if (cont.isActive) cont.resume(text)
            }
        }

    private fun script(xpath: String): String {
        val literal = JsonPrimitive(xpath).toString()
        return """
            (function() {
              try {
                var node = document.evaluate($literal, document, null,
                  XPathResult.FIRST_ORDERED_NODE_TYPE, null).singleNodeValue;
                if (!node) return '';
                // 负号经常是 CSS 伪元素画出来的（比如 ::before 里一个 "-"），innerText 取不到，
                // 只读文本会把 -12.34 读成 12.34，所以伪元素的内容也要拼上
                function pseudo(n, which) {
                  try {
                    var c = window.getComputedStyle(n, which).content;
                    if (!c || c === 'none' || c === 'normal' || c === 'initial') return '';
                    return c.replace(/^["']|["']${'$'}/g, '');
                  } catch (e) {
                    return '';
                  }
                }
                var body = ((node.innerText || node.textContent || '') + '');
                return (pseudo(node, '::before') + body + pseudo(node, '::after')).trim();
              } catch (e) {
                return '';
              }
            })()
        """.trimIndent()
    }
}

package me.rerere.rikkahub.ui.pages.setting.components

import android.annotation.SuppressLint
import android.os.Message
import android.view.WindowManager
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import me.rerere.rikkahub.data.web.applyQuotaProfile
import me.rerere.rikkahub.data.web.flushQuotaCookies
import me.rerere.rikkahub.data.web.normalizeQuotaUrl

private const val TAG = "QuotaWeb"

/**
 * 打开余额网页让用户登录、浏览，长按显示余额的文字后点底部按钮标记。
 *
 * 标记结果带着节点路径和当时的文字样例回传；登录状态留在 WebView 的 Cookie 里，
 * 之后抓取余额时用同一个存储，不用再登一次。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun QuotaWebMarkDialog(
    url: String,
    onDismiss: () -> Unit,
    onMarked: (xpath: String, sample: String) -> Unit,
) {
    val context = LocalContext.current
    val currentOnMarked by rememberUpdatedState(onMarked)
    var loadError by remember { mutableStateOf<String?>(null) }
    // 页面自己报的 JS 错误：SPA 白屏时这通常就是根因
    var consoleError by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }
    val target = remember(url) { normalizeQuotaUrl(url) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val view = LocalView.current
        SideEffect {
            // 对话框里的 WebView 没有窗口级硬件加速时，SPA 会只画出白底
            (view.parent as? DialogWindowProvider)?.window
                ?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        }
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = when {
                            loadError != null -> "网页没能正常显示：$loadError"
                            consoleError != null -> "页面报错：$consoleError"
                            else -> "长按显示余额的文字，然后点底部「标记为余额」"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (loadError == null && consoleError == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                    )
                    if (loadError != null) {
                        TextButton(onClick = {
                            loadError = null
                            consoleError = null
                            reloadKey++
                        }) { Text("重试") }
                    }
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
                Box(modifier = Modifier.weight(1f)) {
                    // 重试时换一个 key，让 WebView 重建并重新加载
                    key(reloadKey) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    applyQuotaProfile()
                                    addJavascriptInterface(
                                        object {
                                            @JavascriptInterface
                                            fun mark(xpath: String, text: String) {
                                                post { currentOnMarked(xpath, text) }
                                            }
                                        },
                                        "FloraQuota",
                                    )
                                    webViewClient = object : WebViewClient() {
                                        override fun onPageStarted(
                                            view: WebView,
                                            pageUrl: String,
                                            favicon: android.graphics.Bitmap?,
                                        ) {
                                            // 新的一次加载开始，上一次的错误不再成立
                                            loadError = null
                                        }

                                        override fun onPageFinished(view: WebView, pageUrl: String) {
                                            // 每次加载都重新注入，站内跳转后长按同样能标记
                                            view.evaluateJavascript(MARK_SCRIPT, null)
                                            // 200 但内容是空壳（未登录、风控页）时两个错误回调都不会来，
                                            // 这里主动看一眼正文，别让用户对着白屏猜
                                            view.evaluateJavascript(
                                                "(document.body ? (document.body.innerText || '').trim().length : 0)",
                                            ) { raw ->
                                                val length = raw?.trim()?.toIntOrNull() ?: 0
                                                if (length < 20) {
                                                    loadError = "页面是空的（可能需要登录，或被站点拦截）"
                                                }
                                            }
                                        }

                                        override fun onReceivedError(
                                            view: WebView,
                                            request: WebResourceRequest,
                                            error: android.webkit.WebResourceError,
                                        ) {
                                            if (request.isForMainFrame) {
                                                loadError = "${error.description}（${error.errorCode}）"
                                            }
                                        }

                                        override fun onReceivedHttpError(
                                            view: WebView,
                                            request: WebResourceRequest,
                                            errorResponse: WebResourceResponse,
                                        ) {
                                            if (request.isForMainFrame) {
                                                loadError = "网页返回 HTTP ${errorResponse.statusCode}"
                                            }
                                        }
                                    }
                                    webChromeClient = object : WebChromeClient() {
                                        // 登录按钮开新窗口时，把目标导航回当前 WebView：对话框里不适合再弹一个窗
                                        override fun onCreateWindow(
                                            view: WebView,
                                            isDialog: Boolean,
                                            isUserGesture: Boolean,
                                            resultMsg: Message,
                                        ): Boolean {
                                            val transport = resultMsg.obj as? WebView.WebViewTransport
                                                ?: return false
                                            val popup = WebView(view.context).apply {
                                                webViewClient = object : WebViewClient() {
                                                    override fun shouldOverrideUrlLoading(
                                                        v: WebView,
                                                        request: WebResourceRequest,
                                                    ): Boolean {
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

                                        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                                            Log.d(TAG, "${message.messageLevel()} ${message.message()}")
                                            if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                                consoleError = message.message()
                                            }
                                            return true
                                        }
                                    }
                                }
                            },
                            update = { view ->
                                if (view.url != target) {
                                    Log.d(TAG, "load $target")
                                    view.loadUrl(target)
                                }
                            },
                            onRelease = { view ->
                                flushQuotaCookies()
                                view.stopLoading()
                                view.destroy()
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 在页面底部加一个只在有选中文字时出现的按钮。
 * 选中节点优先用 id 定位，没有 id 时用标签序号拼出的绝对路径；抓取时按同一路径取值。
 */
private const val MARK_SCRIPT = """
    (function() {
      if (window.__floraQuotaInstalled) return;
      window.__floraQuotaInstalled = true;
      var bar = document.createElement('div');
      bar.style.cssText = 'position:fixed;left:0;right:0;bottom:0;z-index:2147483647;display:none;' +
        'padding:12px;background:rgba(20,20,20,.92);text-align:center;font:14px sans-serif;';
      var btn = document.createElement('button');
      btn.textContent = '标记为余额';
      btn.style.cssText = 'padding:10px 22px;border:0;border-radius:22px;background:#4c8bf5;' +
        'color:#fff;font-size:15px;';
      bar.appendChild(btn);
      document.documentElement.appendChild(bar);

      function pathOf(el) {
        if (!el) return '';
        if (el.id) return '//*[@id="' + String(el.id).replace(/"/g, '') + '"]';
        var parts = [];
        while (el && el.nodeType === 1) {
          var index = 1;
          var sibling = el;
          while ((sibling = sibling.previousElementSibling)) {
            if (sibling.tagName === el.tagName) index++;
          }
          parts.unshift(el.tagName.toLowerCase() + '[' + index + ']');
          el = el.parentElement;
        }
        return '/' + parts.join('/');
      }

      var picked = { xpath: '', text: '' };
      function refresh() {
        var selection = window.getSelection();
        var text = selection ? selection.toString().trim() : '';
        if (!text) {
          bar.style.display = 'none';
          picked = { xpath: '', text: '' };
          return;
        }
        var node = selection.anchorNode;
        var element = node && node.nodeType === 3 ? node.parentElement : node;
        picked = { xpath: pathOf(element), text: text };
        bar.style.display = 'block';
      }
      document.addEventListener('selectionchange', refresh);
      document.addEventListener('touchend', function() { setTimeout(refresh, 200); }, { passive: true });
      document.addEventListener('mouseup', function() { setTimeout(refresh, 200); }, { passive: true });
      btn.addEventListener('click', function() {
        if (picked.xpath) FloraQuota.mark(picked.xpath, picked.text);
      });
    })();
"""

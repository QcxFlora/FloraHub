package me.rerere.rikkahub.ui.pages.setting.components

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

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
    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            // 默认 UA 带 "; wv"，不少站点会直接返回空白页；伪装成普通 Chrome
            settings.userAgentString = settings.userAgentString
                ?.replace("; wv", "")
                ?.replace(Regex("Version/\\d+\\.\\d+ "), "")
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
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
                override fun onPageFinished(view: WebView, pageUrl: String) {
                    // 每次加载都重新注入，站内跳转后长按同样能标记
                    view.evaluateJavascript(MARK_SCRIPT, null)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: android.webkit.WebResourceRequest,
                    error: android.webkit.WebResourceError,
                ) {
                    // 主文档加载失败就一直是白的，把原因显示出来而不是让用户猜
                    if (request.isForMainFrame) {
                        loadError = "${error.description}（${error.errorCode}）"
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: android.webkit.WebResourceRequest,
                    errorResponse: android.webkit.WebResourceResponse,
                ) {
                    if (request.isForMainFrame) {
                        loadError = "网页返回 HTTP ${errorResponse.statusCode}"
                    }
                }
            }
        }
    }
    DisposableEffect(Unit) {
        webView.loadUrl(url)
        onDispose { webView.destroy() }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "长按显示余额的文字，然后点底部「标记为余额」",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                    )
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
                Box(modifier = Modifier.weight(1f)) {
                    AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
                    loadError?.let { message ->
                        Text(
                            text = "网页加载失败：$message",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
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

package me.rerere.rikkahub.ui.pages.setting.components

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import me.rerere.rikkahub.data.web.applyQuotaProfile
import me.rerere.rikkahub.data.web.flushQuotaCookies
import me.rerere.rikkahub.data.web.normalizeQuotaUrl

/**
 * 余额网页的全屏浏览器页。
 *
 * 不放在对话框里：对话框的 Window 在很多机型上不给 WebView 正常的光栅化通道，SPA 会只画白底；
 * 而且登录过程常要用新窗口、选文件、授权，这些在对话框里根本做不到。
 * 这里用原生 View 搭界面，不经过 Compose 嵌套，避免再踩一层测量与渲染的坑。
 *
 * 长按选中页面上的余额数字，页面底部会浮出「标记为余额」按钮，点了就把节点路径和文字一并回传。
 */
class QuotaWebActivity : ComponentActivity() {

    private var webView: WebView? = null
    private lateinit var titleView: TextView
    private lateinit var hintView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorView: TextView
    private lateinit var popupHost: FrameLayout
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var requestUrl: String = ""

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileCallback
            fileCallback = null
            if (callback == null) return@registerForActivityResult
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            callback.onReceiveValue(uris)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestUrl = normalizeQuotaUrl(intent.getStringExtra(EXTRA_URL).orEmpty())
        if (requestUrl.isBlank()) {
            Log.w(TAG, "没有拿到要打开的地址")
            finish()
            return
        }
        setContentView(buildContent())

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val popup = popupHost.childCount > 0
                val view = webView
                when {
                    popup -> closePopup()
                    view != null && view.canGoBack() -> view.goBack()
                    else -> finish()
                }
            }
        })

        if (savedInstanceState == null) {
            webView?.loadUrl(requestUrl)
        }
    }

    override fun onDestroy() {
        flushQuotaCookies()
        webView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.destroy()
        }
        webView = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 界面

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildContent(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        topBar.addView(
            TextView(this).apply {
                text = "关闭"
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { finish() }
            },
        )
        titleView = TextView(this).apply {
            text = hostOf(requestUrl)
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), 0)
        }
        topBar.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        topBar.addView(
            TextView(this).apply {
                text = "浏览器"
                setTextColor(COLOR_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { openInSystemBrowser() }
            },
        )
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        root.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)))

        hintView = TextView(this).apply {
            text = "长按选中页面上的余额数字，再点底部出现的按钮"
            setTextColor(COLOR_HINT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        root.addView(hintView)

        val body = FrameLayout(this)
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val view = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            overScrollMode = View.OVER_SCROLL_NEVER
            applyQuotaProfile()
            addJavascriptInterface(MarkBridge(), "FloraQuota")
            webViewClient = QuotaClient()
            webChromeClient = QuotaChromeClient()
        }
        webView = view
        body.addView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        errorView = TextView(this).apply {
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
        }
        errorPanel.addView(errorView)
        errorPanel.addView(
            Button(this).apply {
                text = "重试"
                setOnClickListener {
                    hideError()
                    webView?.reload()
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            },
        )
        errorPanel.addView(
            Button(this).apply {
                text = "用系统浏览器打开"
                setOnClickListener { openInSystemBrowser() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        body.addView(
            errorPanel,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        // 页面里 window.open 出来的窗口挂在这里，必须先 attach 才能开始加载
        popupHost = FrameLayout(this).apply { visibility = View.GONE }
        body.addView(
            popupHost,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        return root
    }

    private fun hostOf(url: String): String =
        runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("").ifBlank { url } // discipline-ok: 只用于显示来源，不参与鉴权

    private fun showError(message: String) {
        errorView.text = message
        errorPanel.visibility = View.VISIBLE
        Log.w(TAG, message)
    }

    private fun hideError() {
        errorPanel.visibility = View.GONE
    }

    private fun openInSystemBrowser() {
        val target = webView?.url ?: requestUrl
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target))
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "这台设备上没有可用的浏览器", Toast.LENGTH_LONG).show()
            Log.w(TAG, "没有能处理浏览器的应用", e)
        }
    }

    private fun closePopup() {
        popupHost.visibility = View.GONE
        while (popupHost.childCount > 0) {
            val child = popupHost.getChildAt(0)
            popupHost.removeViewAt(0)
            (child as? WebView)?.let {
                it.stopLoading()
                it.destroy()
            }
        }
    }

    private fun mark(xpath: String, sample: String) {
        flushQuotaCookies()
        setResult(
            Activity.RESULT_OK,
            Intent().putExtra(EXTRA_XPATH, xpath).putExtra(EXTRA_SAMPLE, sample),
        )
        finish()
    }

    /** 页面里的按钮点下来时要换到主线程，并且不能在 JS 线程里直接 finish */
    private inner class MarkBridge {
        @JavascriptInterface
        fun mark(xpath: String, sample: String) {
            runOnUiThread { this@QuotaWebActivity.mark(xpath, sample) }
        }
    }

    // ---------------------------------------------------------------- WebView 回调

    private inner class QuotaClient : WebViewClient() {

        override fun onPageStarted(view: WebView, pageUrl: String, favicon: android.graphics.Bitmap?) {
            titleView.text = hostOf(pageUrl)
            hideError()
        }

        override fun onPageFinished(view: WebView, pageUrl: String) {
            progressBar.visibility = View.GONE
            // 每次加载都重新注入：站内跳转后长按同样能标记
            view.evaluateJavascript(MARK_SCRIPT, null)
            // 200 但正文是空壳（未登录、风控页）时不会有任何错误回调，这里主动看一眼
            view.evaluateJavascript(
                "(function(){try{return (document.body ? (document.body.innerText || '') : '').trim().length}catch(e){return -1}})()",
            ) { raw ->
                val length = raw?.trim()?.toIntOrNull() ?: -1
                if (length in 0..20) {
                    hintView.text = "页面几乎是空的，可能没加载出来，或站点要求先登录"
                } else {
                    hintView.text = "长按选中页面上的余额数字，再点底部出现的按钮"
                }
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (!request.isForMainFrame) return
            showError("打不开这个页面：${error.description}（${error.errorCode}）")
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (!request.isForMainFrame) return
            val code = errorResponse.statusCode
            val hint = when (code) {
                401, 403 -> "，站点没有放行当前登录状态"
                404 -> "，地址不存在"
                else -> ""
            }
            showError("网页返回 HTTP $code$hint")
        }
    }

    private inner class QuotaChromeClient : WebChromeClient() {

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (newProgress >= 100) {
                progressBar.visibility = View.GONE
            } else {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = newProgress
            }
        }

        /** 登录按钮常用 window.open：真给一个窗口，否则请求被丢掉，页面停在原地像卡死 */
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            val popup = WebView(this@QuotaWebActivity).apply {
                setBackgroundColor(Color.WHITE)
                applyQuotaProfile()
                addJavascriptInterface(MarkBridge(), "FloraQuota")
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        // 弹窗里再往外跳就交回主页面，避免一层层叠窗
                        val url = request.url.toString()
                        closePopup()
                        webView?.loadUrl(url)
                        return true
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView) {
                        closePopup()
                    }
                }
            }
            popupHost.visibility = View.VISIBLE
            popupHost.addView(
                popup,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            // 必须挂上去之后再把 WebView 交给发起方，否则首个请求会丢
            transport.webView = popup
            resultMsg.sendToTarget()
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            // 麦克风、摄像头这类登录场景用不到的授权直接放行，避免页面卡在授权回调上
            request.grant(request.resources)
        }

        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>,
            params: FileChooserParams,
        ): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = callback
            return try {
                filePicker.launch(params.createIntent())
                true
            } catch (e: ActivityNotFoundException) {
                fileCallback = null
                Log.w(TAG, "没有可用的文件选择器", e)
                false
            }
        }

        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            Log.d(TAG, "${message.messageLevel()} ${message.message()} @${message.sourceId()}:${message.lineNumber()}")
            return true
        }
    }

    companion object {
        private const val TAG = "QuotaWeb"
        private const val COLOR_TEXT = 0xFF1F1F1F.toInt()
        private const val COLOR_HINT = 0xFF6B6B6B.toInt()
        private const val COLOR_ACCENT = 0xFF2F6BD8.toInt()

        const val EXTRA_URL = "url"
        const val EXTRA_XPATH = "xpath"
        const val EXTRA_SAMPLE = "sample"

        fun intent(context: Context, url: String): Intent =
            Intent(context, QuotaWebActivity::class.java).putExtra(EXTRA_URL, url)
    }
}

/**
 * 在页面底部加一个只在有选中文字时出现的按钮。
 *
 * 用页面内的浮层而不是宿主按钮：点宿主按钮会让 WebView 失焦，选中态当场消失，
 * 页面内的按钮吃掉点击时选中还在。
 */
private const val MARK_SCRIPT = """
    (function() {
      if (window.__floraQuotaInstalled) return;
      window.__floraQuotaInstalled = true;

      function host() { return document.body || document.documentElement; }

      var bar = document.createElement('div');
      bar.style.cssText = 'position:fixed;left:0;right:0;bottom:0;z-index:2147483647;display:none;' +
        'padding:12px;background:rgba(20,20,20,.92);text-align:center;font:14px sans-serif;';
      var btn = document.createElement('button');
      btn.textContent = '标记为余额';
      btn.style.cssText = 'padding:10px 22px;border:0;border-radius:22px;background:#4c8bf5;' +
        'color:#fff;font-size:15px;';
      bar.appendChild(btn);
      host().appendChild(bar);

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

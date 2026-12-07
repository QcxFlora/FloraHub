package me.rerere.rikkahub.data.web

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * 余额网页统一用这套 WebView 配置。
 *
 * 标记页和抓取页必须是同一个身份：UA 不同会让站点返回不同页面，
 * Cookie 不共享会让「登录一次就能抓」不成立。
 */
@SuppressLint("SetJavaScriptEnabled")
internal fun WebView.applyQuotaProfile() {
    setBackgroundColor(Color.WHITE)
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        useWideViewPort = true
        loadWithOverviewMode = true
        // 页面自己缩放，别把桌面版布局挤成一列
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        // 登录按钮常用 window.open，不开多窗口的话请求会被直接丢掉，页面停在原地像卡死
        setSupportMultipleWindows(true)
        javaScriptCanOpenWindowsAutomatically = true
        mediaPlaybackRequiresUserGesture = false
        cacheMode = WebSettings.LOAD_DEFAULT
        // 默认 UA 带 "; wv"，不少站点对 WebView 直接返回空白页
        userAgentString = userAgentString
            ?.replace("; wv", "")
            ?.replace(Regex("Version/\\d+\\.\\d+ "), "")
    }
    CookieManager.getInstance().apply {
        setAcceptCookie(true)
        // SSO 站点常把登录态放在跨域 iframe 里，不打开第三方 Cookie 就等于没登录
        setAcceptThirdPartyCookies(this@applyQuotaProfile, true)
    }
}

/** 抓取前落盘 Cookie，进程被杀之后登录态还在 */
internal fun flushQuotaCookies() {
    CookieManager.getInstance().flush()
}

/** 用户经常只填域名，补上 https:// 再加载，否则 WebView 直接白屏 */
internal fun normalizeQuotaUrl(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return trimmed
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
}

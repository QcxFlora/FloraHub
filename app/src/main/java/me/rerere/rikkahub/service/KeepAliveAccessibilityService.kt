package me.rerere.rikkahub.service

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

private const val TAG = "KeepAliveService"

/**
 * 保活用无障碍服务。
 *
 * 它不读取屏幕内容、不做任何自动化操作，唯一作用是让系统把本进程视为
 * 「正在使用无障碍」的高优先级进程，从而在熄屏和切后台时不容易被回收。
 *
 * 用户可以在系统设置里随时关掉；关掉后本服务即失效，不影响其它功能。
 */
class KeepAliveAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 具体参数在 res/xml/keep_alive_accessibility.xml 里配置
        Log.i(TAG, "保活服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 故意不做任何事：能收到事件就说明进程还活着
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        Log.i(TAG, "保活服务已断开")
        return super.onUnbind(intent)
    }
}

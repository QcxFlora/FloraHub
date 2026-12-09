package me.rerere.rikkahub.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent

private const val TAG = "KeepAliveService"
private const val WAKE_LOCK_TAG = "FloraHub:keepalive"

/**
 * 保活用无障碍服务。
 *
 * 它不读取屏幕内容、不做任何自动化操作，作用有两个：
 *
 * 1. 让系统把本进程视为「正在使用无障碍」的高优先级进程，切后台时不容易被回收；
 * 2. 持有一个 PARTIAL_WAKE_LOCK，熄屏后 CPU 不进入深度睡眠，后台任务才能继续跑。
 *
 * 用户在系统设置里关掉本服务即完全失效，同时会释放 WakeLock，不影响其它功能。
 */
class KeepAliveAccessibilityService : AccessibilityService() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        acquireWakeLock()
        Log.i(TAG, "保活服务已连接，WakeLock 已获取")
    }

    /**
     * 拿部分唤醒锁：只保证 CPU 不睡，不点亮屏幕。
     *
     * 用非引用计数模式，避免重复 acquire 后忘了 release 造成永久占用；
     * 再加一个超时兜底，防止进程异常退出时锁泄漏。
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java) ?: run {
            Log.w(TAG, "拿不到 PowerManager，熄屏保活不可用")
            return
        }
        wakeLock = powerManager
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply {
                setReferenceCounted(false)
                // 超时后自动释放，下一次服务重连会重新获取
                acquire(10 * 60 * 1000L)
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                runCatching { lock.release() }
                    .onFailure { Log.w(TAG, "释放 WakeLock 失败", it) }
            }
        }
        wakeLock = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 故意不做任何事：能收到事件说明进程还活着。
        // 同时在每次事件时续一下锁，避免 10 分钟超时后熄屏掉锁。
        acquireWakeLock()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        releaseWakeLock()
        Log.i(TAG, "保活服务已断开，WakeLock 已释放")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }
}

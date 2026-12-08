package me.rerere.rikkahub.data.logging

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.FileNotFoundException
import java.util.concurrent.Executors

/**
 * 运行日志的统一出口。
 *
 * 开关打开且选过目录时才落盘，否则 write 直接返回。
 * 写入走单线程队列，避免主线程做文件 IO；写失败记一条 Log.e，不静默吞掉。
 */
object AppLog {
    private const val TAG = "AppLog"

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AppLogWriter").apply { isDaemon = true }
    }

    @Volatile
    private var sink: FileLogSink? = null

    fun install(context: Context, treeUri: Uri) {
        sink = FileLogSink(context, treeUri)
    }

    fun uninstall() {
        sink = null
    }

    fun write(level: String, tag: String, message: String, throwable: Throwable? = null) {
        val target = sink ?: return
        executor.execute {
            try {
                target.append(level, tag, message, throwable)
            } catch (e: FileNotFoundException) {
                // 目录被删或授权失效，继续写只会一直失败
                sink = null
                Log.e(TAG, "日志目录不可写，已停止落盘", e)
            } catch (e: Exception) {
                Log.e(TAG, "写日志失败", e)
            }
        }
    }

    /** 崩溃兜底：同步写，进程马上要退出，排队来不及。 */
    fun writeSync(level: String, tag: String, message: String, throwable: Throwable?) {
        val target = sink ?: return
        try {
            target.append(level, tag, message, throwable)
        } catch (e: Exception) {
            Log.e(TAG, "崩溃日志写入失败", e)
        }
    }
}

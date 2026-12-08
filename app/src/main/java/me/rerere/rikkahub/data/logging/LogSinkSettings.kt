package me.rerere.rikkahub.data.logging

import android.content.Context

/** 日志落盘的开关与目录。 */
data class LogSinkConfig(
    val enabled: Boolean = false,
    val treeUri: String = "",
) {
    /** 只有开关打开且选过目录，才真正写文件。 */
    val isReady: Boolean get() = enabled && treeUri.isNotEmpty()
}

/**
 * 日志落盘设置，存在应用的 SharedPreferences 里。
 *
 * 用同步读取：应用启动时要立刻决定是否挂崩溃处理，等不了协程。
 * 键与界面上的开关共用一个，避免两套状态互相打架。
 */
object LogSinkPrefs {
    const val PREFS_NAME = "rikkahub.preferences"
    const val KEY_ENABLED = "log_to_file_enabled"
    const val KEY_TREE_URI = "log_directory_uri"

    fun read(context: Context): LogSinkConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return LogSinkConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            treeUri = prefs.getString(KEY_TREE_URI, "").orEmpty(),
        )
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun setTreeUri(context: Context, uri: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TREE_URI, uri)
            .apply()
    }
}

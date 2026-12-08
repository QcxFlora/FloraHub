package me.rerere.rikkahub.data.logging

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把日志追加到用户选定的文件夹，按天一个文件（florahub-2026-12-08.log）。
 *
 * 目录授权由调用方持有持久化权限。目录被删或授权失效时直接抛错，
 * 由上层关掉开关并提示，不做「写不进去就悄悄丢掉」。
 */
class FileLogSink(
    private val context: Context,
    private val treeUri: Uri,
) {
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun append(level: String, tag: String, message: String, throwable: Throwable?) {
        val name = "florahub-${dateFormat.format(Date())}.log"
        val docUri = ensureDocument(name)
        val line = buildString {
            append(timeFormat.format(Date()))
            append(' ')
            append(level)
            append('/')
            append(tag)
            append(": ")
            append(message)
            if (throwable != null) {
                append('\n')
                append(throwable.stackTraceToString())
            }
            append('\n')
        }
        context.contentResolver.openOutputStream(docUri, "wa")?.use { out ->
            out.write(line.toByteArray())
        } ?: throw FileNotFoundException("无法写入日志文件: $docUri")
    }

    private fun ensureDocument(name: String): Uri {
        val parent = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        findChild(parent, name)?.let { return it }
        return DocumentsContract.createDocument(
            context.contentResolver,
            parent,
            "text/plain",
            name,
        ) ?: throw FileNotFoundException("无法在选定目录创建 $name")
    }

    private fun findChild(parent: Uri, name: String): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(parent),
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == name) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0))
                }
            }
        }
        return null
    }
}

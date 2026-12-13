package io.github.dongshull.caro.diagnostics

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** 保存和上报正文完全一致的本地脱敏副本。 */
internal object DiagnosticsExport {
    sealed class Result {
        class Saved(val location: String) : Result()
        class Failed(val reason: String) : Result()
    }

    fun saveReportedLog(app: Context, name: String, content: ByteArray): Result =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToDownloads(app, name, content)
        } else {
            saveToAppFolder(app, name, content)
        }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun saveToDownloads(app: Context, name: String, content: ByteArray): Result {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${DiagnosticsReport.FOLDER}")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return Result.Failed("系统不让在「下载」里建文件")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("打不开要写的文件")
            out.use { it.write(content) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return Result.Saved("下载/${DiagnosticsReport.FOLDER}/$name")
    }

    private fun saveToAppFolder(app: Context, name: String, content: ByteArray): Result {
        val base = app.getExternalFilesDir(null) ?: return Result.Failed("读不到存储（可能没挂载）")
        val dir = File(base, DiagnosticsReport.FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return Result.Failed("建不了文件夹 ${dir.absolutePath}")
        val file = File(dir, name)
        FileOutputStream(file).use { it.write(content) }
        return Result.Saved(file.absolutePath)
    }
}

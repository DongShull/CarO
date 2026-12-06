package io.github.dongshull.caro

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.dongshull.caro.platform.log.Log

/**
 * 跨模块复用的系统应用跳转工具（文件管理、外部浏览器等），避免诊断页与更新模块互相耦合。
 */
internal object SystemIntents {
    private const val TAG = "OpenHC-SystemIntents"

    /** 常见比亚迪 DiLink 与安卓车机自带文件管理器包名（按车机优先顺序尝试）。 */
    private val FILE_MANAGER_PACKAGES = listOf(
        "com.byd.filemanager",
        "com.byd.filebrowser",
        "com.byd.file",
        "com.android.fileexplorer",
        "com.android.documentsui",
        "com.google.android.documentsui",
    )

    /** 一键打开车机自带「文件管理」或系统「下载」界面，供查看已导出的安装包或诊断日志。 */
    fun openFileManager(context: Context): Boolean {
        val pm = context.packageManager
        for (pkg in FILE_MANAGER_PACKAGES) {
            val launch = try {
                pm.getLaunchIntentForPackage(pkg)
            } catch (_: Exception) {
                null
            } ?: continue
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(launch)
                Log.i(TAG, "已打开文件管理器：$pkg")
                return true
            } catch (_: Exception) {
                // 尝试下一个候选
            }
        }
        val fallbackIntents = listOf(
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS),
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload"),
                    "vnd.android.document/directory",
                )
            },
        )
        for (intent in fallbackIntents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                if (intent.resolveActivity(pm) != null) {
                    context.startActivity(intent)
                    Log.i(TAG, "已打开系统下载视图：${intent.action}")
                    return true
                }
            } catch (_: Exception) {
                // 尝试下一个候选
            }
        }
        return false
    }

    /** 用系统浏览器打开指定网页；无浏览器车机返回 false。 */
    fun openUrl(context: Context, url: String): Boolean = try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

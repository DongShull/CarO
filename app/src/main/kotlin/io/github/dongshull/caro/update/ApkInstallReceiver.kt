package io.github.dongshull.caro.update

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import io.github.dongshull.caro.platform.log.Log

/**
 * 接收 [PackageInstaller.Session.commit] 的系统回调：
 * - [PackageInstaller.STATUS_PENDING_USER_ACTION]：系统已解析好当前 ROM 的确认安装界面，直接拉起；
 * - [PackageInstaller.STATUS_FAILURE_ABORTED]：用户主动取消，恢复可重试状态；
 * - 其余失败码：记录真实系统原因并自动把 APK 导出到公共「下载/CarO」目录，方便车机自带文件管理安装。
 */
internal class ApkInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null || intent.action != ACTION_INSTALL_RESULT) return
        if (!AppUpdater.isActiveInstall(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = extractConfirmIntent(intent)
                if (confirm == null) {
                    Log.w(TAG, "PackageInstaller 返回待用户确认但缺少确认 Intent（$message）")
                    AppUpdater.onSessionInstallFailed(context, "系统未提供安装确认界面")
                    return
                }
                try {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                    AppUpdater.onSessionConfirmationLaunched()
                    Log.i(TAG, "已通过 PackageInstaller 会话拉起系统安装确认页")
                } catch (e: ActivityNotFoundException) {
                    Log.w(TAG, "PackageInstaller 确认页不存在：${e.message}")
                    AppUpdater.onSessionInstallFailed(context, "车机缺少系统安装确认页")
                } catch (e: SecurityException) {
                    Log.w(TAG, "PackageInstaller 确认页被系统拦截：${e.message}")
                    AppUpdater.onSessionInstallFailed(context, "车机系统策略拦截了应用内安装")
                } catch (e: Exception) {
                    Log.w(TAG, "PackageInstaller 确认页启动异常：${e.javaClass.simpleName}: ${e.message}")
                    AppUpdater.onSessionInstallFailed(context, e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "PackageInstaller 会话安装成功")
                AppUpdater.finishSessionInstall("系统确认安装成功。")
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Log.i(TAG, "用户取消了系统安装确认")
                AppUpdater.finishSessionInstall("系统安装已取消，可重试。")
            }
            else -> {
                val detail = describeStatus(status, message)
                Log.w(TAG, "PackageInstaller 会话安装失败（status=$status）：$detail")
                AppUpdater.onSessionInstallFailed(context, detail)
            }
        }
    }

    private fun extractConfirmIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    companion object {
        private const val TAG = "CarO-Update"
        const val ACTION_INSTALL_RESULT = "io.github.dongshull.caro.update.ACTION_INSTALL_RESULT"

        internal fun describeStatus(status: Int, rawMessage: String): String = when (status) {
            PackageInstaller.STATUS_FAILURE_BLOCKED ->
                "车机系统拦截了应用内安装（${rawMessage.ifBlank { "BLOCKED" }}）"
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                "安装包签名或版本冲突（${rawMessage.ifBlank { "CONFLICT" }}）"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                "安装包与当前系统不兼容（${rawMessage.ifBlank { "INCOMPATIBLE" }}）"
            PackageInstaller.STATUS_FAILURE_INVALID ->
                "安装包解析失败（${rawMessage.ifBlank { "INVALID" }}）"
            PackageInstaller.STATUS_FAILURE_STORAGE ->
                "车机存储空间不足（${rawMessage.ifBlank { "STORAGE" }}）"
            else -> rawMessage.ifBlank { "系统安装服务拒绝安装（错误码 $status）" }
        }
    }
}

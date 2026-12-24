package org.caro.receiver.wifi

import android.content.Context
import androidx.core.content.edit
import org.caro.receiver.platform.log.Log

/** 「连接时暂停车机 WiFi 扫描」的开关和待恢复记号（单独一个 SharedPreferences 文件）。 */
class ScanPausePreferences(context: Context) : PendingJournal {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 设置开关，默认开。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /** 同步写盘：暂停前必须先落盘，进程随时可能没了。 */
    override var pending: Boolean
        get() = prefs.getBoolean(KEY_PENDING, false)
        set(value) = prefs.edit(commit = true) { putBoolean(KEY_PENDING, value) }

    private companion object {
        const val FILE = "caro-scan-pause"
        const val KEY_ENABLED = "enabled"
        const val KEY_PENDING = "pending"
    }
}

internal fun createScanPause(context: Context): ScanPause {
    val prefs = ScanPausePreferences(context)
    return ScanPause(
        runner = LocalAdbRunner(context, ScanSwitchCommand.helper, "ScanPause"),
        journal = prefs,
        enabled = {
            val userEnabled = prefs.enabled
            // 车型网络 ROM 差异：返回 true/false 表示始终暂停/从不暂停；null = 只看用户设置。
            org.caro.receiver.vehicle.VehicleRuntime.current(context.applicationContext)
                .network?.scanPauseWanted(userEnabled) ?: userEnabled
        },
        worker = ExecutorWorker("caro-scan-pause"),
        log = { Log.i("ScanPause", "t=${android.os.SystemClock.elapsedRealtime()} $it") },
        guide = {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context, "未暂停 WiFi 扫描，请在暂停扫描设置中检查并授权本机 ADB", android.widget.Toast.LENGTH_LONG).show()
            }
        },
    )
}

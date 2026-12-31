package org.caro.receiver.wifi

import android.content.Context
import androidx.core.content.edit
import org.caro.receiver.platform.log.Log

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

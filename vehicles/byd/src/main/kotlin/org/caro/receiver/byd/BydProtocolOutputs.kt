package org.caro.receiver.byd

import android.content.Context
import com.shilapi.xcertplay.hud.BydBluetoothSuspend
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.BydOutputSettings
import com.shilapi.xcertplay.network.WifiScanPause
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import org.caro.receiver.vehicle.api.VehicleCallPhase
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleMediaMetadata
import org.caro.receiver.vehicle.api.VehicleNavigationGuidance
import org.caro.receiver.vehicle.api.VehicleProtocolOutputs

/**
 * 比亚迪的协议输出适配：把底盘转来的中性导航/媒体/通话/蓝牙/Wi-Fi 扫描暂停事件落到原车能力。
 * 偏好文件名、键名、日志 tag 与探针类名全部沿用既有值。
 */
internal class BydProtocolOutputs(
    context: Context,
    private val host: VehicleHost,
) : VehicleProtocolOutputs {
    private val app = context.applicationContext
    private val wifiScanPauseLock = Any()
    private val wifiScanPauseOwners = HashMap<Any, WifiScanPause>()

    override fun onNavigationSessionStarted() {
        BydNavigationOutputs.start(app, host.adb)
    }

    override fun onNavigationSessionEnded(preserveTurnOverlay: Boolean) {
        BydNavigationOutputs.endNow(preserveTurnOverlay)
    }

    override fun onNavigationGuidance(guidance: VehicleNavigationGuidance?) {
        BydNavigationOutputs.onNavigationGuidance(guidance)
    }

    override fun onMediaCard(card: VehicleMediaMetadata?) {
        BydNavigationOutputs.onMediaCard(card)
    }

    override fun onCallPhase(phase: VehicleCallPhase) {
        BydNavigationOutputs.onCallPhase(phase)
    }

    override fun attachNavigationLog(owner: Any, sink: (String) -> Unit) {
        BydNavigationOutputs.attachLog(owner, sink)
    }

    override fun detachNavigationLog(owner: Any) {
        BydNavigationOutputs.detachLog(owner)
    }

    override fun suspendVehicleBluetooth(
        owner: Any,
        delayMillis: Long,
        log: (String) -> Unit,
        stillActive: () -> Boolean,
    ) {
        BydBluetoothSuspend.suspend(app, owner, delayMillis, log, stillActive)
    }

    override fun resumeVehicleBluetooth(owner: Any, log: (String) -> Unit) {
        BydBluetoothSuspend.resume(app, owner, log)
    }

    override fun resumeVehicleBluetoothAndWait(timeoutMillis: Long): Boolean =
        BydBluetoothSuspend.resumeAndWait(app, null, timeoutMillis)

    override fun isVehicleBluetoothSuspended(): Boolean =
        BydBluetoothSuspend.isSuspendedByUs(app)

    override fun supportsVehiclePhoneAudio(): Boolean = true

    override fun isVehiclePhoneAudioEnabled(): Boolean = BydOutputSettings.phoneAudioRoute(app)

    override fun setVehiclePhoneAudio(enabled: Boolean) {
        BydOutputSettings.setPhoneAudioRoute(app, enabled)
    }

    override fun shouldUseVehiclePhoneAudio(): Boolean = PhoneAudioRoute.carPlayCallsUseCarAudio()

    override fun onVehicleClusterSongOption(enabled: Boolean) {
        BydOutputSettings.setClusterSong(app, enabled)
        BydNavigationOutputs.clusterSongChanged(enabled)
    }

    override fun navigationOutputEnabled(): Boolean = BydOutputSettings.enabled(app)

    override fun navigationReceivers(): List<String> = BydOutputSettings.navigationReceivers(app)

    override fun acquireWifiScanPause(owner: Any, log: (String) -> Unit) {
        synchronized(wifiScanPauseLock) {
            val pause = wifiScanPauseOwners.getOrPut(owner) { WifiScanPause(app, log) }
            pause.pause()
        }
    }

    override fun releaseWifiScanPause(owner: Any, log: (String) -> Unit) {
        val pause = synchronized(wifiScanPauseLock) { wifiScanPauseOwners.remove(owner) }
        pause?.close()
    }

    override fun restoreWifiScanPauseOnStartup() {
        WifiScanPause.restoreIfNeeded(app)
    }

    override fun teardown() {
        synchronized(wifiScanPauseLock) {
            wifiScanPauseOwners.values.forEach { runCatching { it.close() } }
            wifiScanPauseOwners.clear()
        }
        runCatching { BydNavigationOutputs.teardown() }
        runCatching { PhoneAudioRoute.carPlayCall(false) }
    }
}

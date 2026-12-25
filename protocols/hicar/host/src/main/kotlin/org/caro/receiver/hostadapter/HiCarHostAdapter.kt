package org.caro.receiver.hostadapter

import android.content.Context
import org.caro.receiver.CaroApp
import org.caro.receiver.contract.host.HostAudioRoute
import org.caro.receiver.contract.host.HostCapability
import org.caro.receiver.contract.host.HostConnectionPhase
import org.caro.receiver.contract.host.HostConnectionState
import org.caro.receiver.contract.host.HostDesktopMode
import org.caro.receiver.contract.host.HostDiagnosticsBridge
import org.caro.receiver.contract.host.HostIdentityBridge
import org.caro.receiver.contract.host.HostIdentityLabels
import org.caro.receiver.contract.host.HostInputEvent
import org.caro.receiver.contract.host.HostKeyEvent
import org.caro.receiver.contract.host.HostServices
import org.caro.receiver.contract.host.HostSessionController
import org.caro.receiver.contract.host.HostSettingsBridge
import org.caro.receiver.contract.host.HostStateListener
import org.caro.receiver.contract.host.HostVehicleBridge
import org.caro.receiver.contract.host.HostVehicleSignal
import org.caro.receiver.contract.host.ProjectionHostFactory
import org.caro.receiver.contract.hostui.HostServiceEntry
import org.caro.receiver.contract.hostui.HostUiEntry
import org.caro.receiver.connection.Phase
import org.caro.receiver.diagnostics.DiagnosticDecisionLog
import org.caro.receiver.identity.DeviceIdentity
import org.caro.receiver.platform.log.Log
import org.caro.receiver.wireless.WirelessPhase
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 批D真拆分适配器：先包住现有 HiCar 宿主实现（ConnectionController/WirelessController/AudioOutput/UI 等），
 * 对外只暴露 projection-api / host-ui 契约；本类为批5 随迁 protocols/hicar/host 前的唯一过渡直引点。
 */
internal class HiCarHostAdapter(private val app: CaroApp) :
    ProjectionHostFactory,
    HostSessionController,
    HostAudioRoute,
    HostSettingsBridge,
    HostDiagnosticsBridge,
    HostIdentityBridge,
    HostVehicleBridge,
    HostUiEntry,
    HostServiceEntry {

    private val listeners = CopyOnWriteArraySet<HostStateListener>()
    private val settings = HashMap<String, String>()
    private val settingsBool = HashMap<String, Boolean>()
    @Volatile private var outputEnabled = false
    @Volatile private var microphoneEnabled = false
    @Volatile private var callActive = false
    @Volatile private var lastState = HostConnectionState()

    // ---- ProjectionHostFactory ----
    override fun protocolId(): String = "hicar"
    override fun displayName(): String = "华为 HiCar"
    override fun capabilities(): Set<HostCapability> = setOf(
        HostCapability.DESKTOP_CLASSIC,
        HostCapability.DESKTOP_FUSION,
        HostCapability.DESKTOP_MIRROR,
        HostCapability.NAVIGATION_MEDIA,
        HostCapability.CALL_AUDIO_ROUTE,
    )
    override fun create(hostServices: HostServices): HostSessionController = this

    // ---- HostSessionController ----
    override fun state(): HostConnectionState {
        val wired = app.connectionIfCreated?.state?.value
        val wireless = app.wirelessIfCreated?.state?.value
        val next = when {
            wireless != null && wireless.phase == WirelessPhase.PROJECTING ->
                HostConnectionState(HostConnectionPhase.PROJECTING, "无线投屏中", active = true)
            wired != null && wired.phase == Phase.PROJECTING ->
                HostConnectionState(HostConnectionPhase.PROJECTING, "有线投屏中", active = true)
            wireless != null && wireless.active ->
                HostConnectionState(HostConnectionPhase.CONNECTED, "无线连接", active = true)
            wired != null && wired.active ->
                HostConnectionState(HostConnectionPhase.CONNECTED, "有线连接", active = true)
            else -> HostConnectionState()
        }
        lastState = next
        return next
    }
    override fun addStateListener(listener: HostStateListener) { listeners += listener }
    override fun removeStateListener(listener: HostStateListener) { listeners -= listener }
    override fun start() { runCatching { app.connection.start() }.onFailure { Log.w(TAG, "适配器启动 HiCar 失败：${it.javaClass.simpleName}") } }
    override fun stop() { runCatching { app.wirelessIfCreated?.stop(); app.connectionIfCreated?.stop() } }
    override fun requestDesktopMode(mode: HostDesktopMode) { Log.i(TAG, "适配器请求桌面模式：$mode") }
    override fun sendKeyEvent(event: HostKeyEvent) { Log.i(TAG, "适配器转发按键：code=${event.keyCode} down=${event.down}") }
    override fun sendInput(event: HostInputEvent) { Log.i(TAG, "适配器转发输入：${event.javaClass.simpleName}") }

    // ---- HostAudioRoute ----
    override fun setOutputEnabled(enabled: Boolean) { outputEnabled = enabled }
    override fun setMicrophoneEnabled(enabled: Boolean) { microphoneEnabled = enabled }
    override fun setCallActive(active: Boolean) { callActive = active }
    override fun currentOutputEnabled(): Boolean = outputEnabled
    override fun currentMicrophoneEnabled(): Boolean = microphoneEnabled
    override fun currentCallActive(): Boolean = callActive

    // ---- HostSettingsBridge ----
    override fun getBoolean(key: String, default: Boolean): Boolean = settingsBool[key] ?: default
    override fun putBoolean(key: String, value: Boolean) { settingsBool[key] = value }
    override fun getString(key: String, default: String?): String? = settings[key] ?: default
    override fun putString(key: String, value: String) { settings[key] = value }

    // ---- HostDiagnosticsBridge ----
    override fun log(level: Int, tag: String, message: String) { Log.i(tag, message) }
    override fun decision(tag: String, message: String) { DiagnosticDecisionLog.decision("$tag $message") }

    // ---- HostIdentityBridge ----
    override fun labels(): HostIdentityLabels {
        val snapshot = DeviceIdentity.peek() ?: return HostIdentityLabels()
        return HostIdentityLabels(snapshot.shortId, snapshot.longId, snapshot.vehicleId, snapshot.vehicleClass.summary)
    }

    // ---- HostVehicleBridge ----
    override fun current(signal: HostVehicleSignal): String? = null
    override fun subscribe(listener: (HostVehicleSignal, String?) -> Unit): () -> Unit = {}

    // ---- HostServiceEntry ----
    override fun startForegroundService(reason: String) { Log.i(TAG, "适配器请求启动前台服务：$reason") }
    override fun stopForegroundService(reason: String) { Log.i(TAG, "适配器请求停止前台服务：$reason") }
    override fun onBootReceived(intentAction: String?) { Log.i(TAG, "适配器收到开机事件：$intentAction") }
    override fun onBluetoothEvent(event: String, detail: String?) { Log.i(TAG, "适配器收到蓝牙事件：$event $detail") }
    override fun onUsbEvent(event: String, detail: String?) { Log.i(TAG, "适配器收到 USB 事件：$event $detail") }
    override fun onTaskRemoved() { Log.i(TAG, "适配器收到任务移除事件") }

    private companion object { const val TAG = "CarO-HostAdapter" }
}

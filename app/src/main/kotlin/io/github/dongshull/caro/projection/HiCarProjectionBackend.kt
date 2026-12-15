package io.github.dongshull.caro.projection

import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.connection.DisplayArea
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.projection.api.ProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionBackendState
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionProtocol
import io.github.dongshull.caro.projection.api.ProjectionTransport
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.wireless.WirelessPhase

/**
 * 内置华为 HiCar 协议后端包装：把现有的有线（[CaroApp.connection]）与无线（[CaroApp.wireless]）
 * 调度以只读适配方式接入 [ProjectionBackend]，不修改任何既有 HiCar 状态机与协议实现。
 */
internal class HiCarProjectionBackend(private val app: CaroApp) : ProjectionBackend {

    override val protocol: ProjectionProtocol = PROTOCOL

    private val lock = Any()
    private val listeners = LinkedHashSet<(ProjectionBackendState) -> Unit>()

    override val state: ProjectionBackendState
        get() {
            val wired = app.connectionIfCreated?.state?.value
            val wireless = app.wirelessIfCreated?.state?.value
            val fullScreen = DisplayArea.activeFullScreen
            return when {
                wireless != null && wireless.phase == WirelessPhase.PROJECTING -> ProjectionBackendState(
                    protocolId = PROTOCOL.id,
                    phase = ProjectionPhase.PROJECTING,
                    attempt = wireless.attempt,
                    bluetoothAddress = app.wirelessPrefs.lastPhone,
                    statusDetail = "无线投屏中",
                    view = wireless.projection.toProjectionViewState(fullScreen),
                )
                wired != null && wired.phase == Phase.PROJECTING -> ProjectionBackendState(
                    protocolId = PROTOCOL.id,
                    phase = ProjectionPhase.PROJECTING,
                    attempt = wired.attempt,
                    statusDetail = "有线投屏中",
                    view = wired.toProjectionViewState(fullScreen),
                )
                wireless != null && wireless.active -> ProjectionBackendState(
                    protocolId = PROTOCOL.id,
                    phase = wireless.phase.toProjectionPhase(),
                    attempt = wireless.attempt,
                    statusDetail = "无线连接",
                    view = wireless.projection.toProjectionViewState(fullScreen),
                )
                wired != null && wired.active -> ProjectionBackendState(
                    protocolId = PROTOCOL.id,
                    phase = wired.phase.toProjectionPhase(),
                    attempt = wired.attempt,
                    statusDetail = "有线连接",
                    view = wired.toProjectionViewState(fullScreen),
                )
                else -> ProjectionBackendState(protocolId = PROTOCOL.id)
            }
        }

    override fun addStateListener(listener: (ProjectionBackendState) -> Unit) {
        synchronized(lock) { listeners += listener }
    }

    override fun removeStateListener(listener: (ProjectionBackendState) -> Unit) {
        synchronized(lock) { listeners -= listener }
    }

    override fun start() {
        if (BootStart.phonePlugged(app)) {
            app.connection.start()
        } else {
            app.wireless.start()
        }
    }

    override fun stop() {
        app.wirelessIfCreated?.stop()
        app.connectionIfCreated?.stop()
    }

    override fun yieldToOtherProtocol() {
        app.wirelessIfCreated?.yieldToOtherProtocol()
        val wired = app.connectionIfCreated
        if (wired != null && wired.state.value.phase != Phase.PROJECTING) {
            wired.stop()
        }
    }

    override fun setNightMode(night: Boolean) {
        app.wirelessIfCreated?.setNightMode(night)
        app.connectionIfCreated?.setNightMode(night)
    }

    override fun sendInput(input: ProjectionInput) {
        val hisight = input.toHiSightInput()
        val wireless = app.wirelessIfCreated
        if (wireless != null && wireless.state.value.phase == WirelessPhase.PROJECTING) {
            wireless.sendInput(hisight)
            return
        }
        val wired = app.connectionIfCreated
        if (wired != null && wired.state.value.phase == Phase.PROJECTING) {
            wired.sendInput(hisight)
        }
    }

    /** 由 [CaroApp] 在有线/无线宿主状态变更时回调，通知多协议协调器与观察者。 */
    internal fun notifyChanged() {
        val snapshot = state
        val copy = synchronized(lock) { listeners.toList() }
        for (listener in copy) listener(snapshot)
    }

    companion object {
        val LOG_PROFILE = ProjectionLogProfile(
            channelId = "hicar",
            badge = "HiCar",
            tagPrefixes = setOf(
                "CarO-506", "CarO-502", "CarO-HiCarCaps", "CarO-BydProbe",
                "CarO-BydSong", "CarO-BydYield", "CarO-BydCallPopup", "CarO-Volume", "CarO-Session",
                "CarO-Wired",
                "CarO-Wireless",
                "CarO-Connection",
                "CarO-Audio",
                "CarO-Video",
                "CarO-Mic",
                "CarO-Keys",
                "CarO-LePair",
                "CarO-CarHome",
                "CarHotspotAuto",
                "ScanPause",
            ),
        )

        val PROTOCOL = ProjectionProtocol(
            id = "hicar",
            displayName = "华为 HiCar",
            summary = "内置核心协议：支持华为与荣耀手机有线 USB 及无线投屏",
            transports = setOf(ProjectionTransport.WIRED, ProjectionTransport.WIRELESS),
            builtIn = true,
            logProfile = LOG_PROFILE,
        )
    }
}

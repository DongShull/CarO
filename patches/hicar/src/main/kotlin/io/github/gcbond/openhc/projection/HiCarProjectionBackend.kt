package io.github.gcbond.openhc.projection

import android.content.Context
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.DisplayArea
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.host.HiCarProtocolSpec
import io.github.gcbond.openhc.projection.api.ProjectionBackend
import io.github.gcbond.openhc.projection.api.ProjectionBackendState
import io.github.gcbond.openhc.projection.api.ProjectionInput
import io.github.gcbond.openhc.projection.api.ProjectionPhase
import io.github.gcbond.openhc.projection.api.ProjectionProtocol
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase

/**
 * 华为 HiCar 协议后端包装（位于独立 `hicar-v*.hcp` 补丁包内）：
 * 把有线与无线调度接入 [ProjectionBackend]，不修改任何既有 HiCar 状态机与协议实现。
 */
internal class HiCarProjectionBackend(
    private val appContext: Context,
    private val wiredOrNull: () -> ConnectionController?,
    private val wiredOrCreate: () -> ConnectionController,
    private val wirelessOrNull: () -> WirelessController?,
    private val wirelessOrCreate: () -> WirelessController,
) : ProjectionBackend {

    override val protocol: ProjectionProtocol = HiCarProtocolSpec.PROTOCOL

    private val lock = Any()
    private val listeners = LinkedHashSet<(ProjectionBackendState) -> Unit>()

    override val state: ProjectionBackendState
        get() {
            val wired = wiredOrNull()?.state?.value
            val wireless = wirelessOrNull()?.state?.value
            val fullScreen = DisplayArea.activeFullScreen
            return when {
                wireless != null && wireless.phase == WirelessPhase.PROJECTING -> ProjectionBackendState(
                    protocolId = protocol.id,
                    phase = ProjectionPhase.PROJECTING,
                    attempt = wireless.attempt,
                    statusDetail = "无线投屏中",
                    view = wireless.projection.toProjectionViewState(fullScreen),
                )
                wired != null && wired.phase == Phase.PROJECTING -> ProjectionBackendState(
                    protocolId = protocol.id,
                    phase = ProjectionPhase.PROJECTING,
                    attempt = wired.attempt,
                    statusDetail = "有线投屏中",
                    view = wired.toProjectionViewState(fullScreen),
                )
                wireless != null && wireless.active -> ProjectionBackendState(
                    protocolId = protocol.id,
                    phase = wireless.phase.toProjectionPhase(),
                    attempt = wireless.attempt,
                    statusDetail = "无线连接",
                    view = wireless.projection.toProjectionViewState(fullScreen),
                )
                wired != null && wired.active -> ProjectionBackendState(
                    protocolId = protocol.id,
                    phase = wired.phase.toProjectionPhase(),
                    attempt = wired.attempt,
                    statusDetail = "有线连接",
                    view = wired.toProjectionViewState(fullScreen),
                )
                else -> ProjectionBackendState(protocolId = protocol.id)
            }
        }

    override fun addStateListener(listener: (ProjectionBackendState) -> Unit) {
        synchronized(lock) { listeners += listener }
    }

    override fun removeStateListener(listener: (ProjectionBackendState) -> Unit) {
        synchronized(lock) { listeners -= listener }
    }

    override fun start() {
        if (BootStart.phonePlugged(appContext)) {
            wiredOrCreate().start()
        } else {
            wirelessOrCreate().start()
        }
    }

    override fun stop() {
        wirelessOrNull()?.stop()
        wiredOrNull()?.stop()
    }

    override fun sendInput(input: ProjectionInput) {
        val hisight = input.toHiSightInput()
        val wireless = wirelessOrNull()
        if (wireless != null && wireless.state.value.phase == WirelessPhase.PROJECTING) {
            wireless.sendInput(hisight)
            return
        }
        val wired = wiredOrNull()
        if (wired != null && wired.state.value.phase == Phase.PROJECTING) {
            wired.sendInput(hisight)
        }
    }

    internal fun notifyChanged() {
        val snapshot = state
        val copy = synchronized(lock) { listeners.toList() }
        for (listener in copy) listener(snapshot)
    }
}

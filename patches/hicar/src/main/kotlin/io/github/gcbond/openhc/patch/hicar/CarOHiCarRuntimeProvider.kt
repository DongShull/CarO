package io.github.gcbond.openhc.patch.hicar

import android.view.KeyEvent
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.core.auth.KotlinAccessoryAuthenticator
import io.github.gcbond.openhc.host.CarOShellHost
import io.github.gcbond.openhc.host.HiCarRuntime
import io.github.gcbond.openhc.host.HiCarRuntimeProvider
import io.github.gcbond.openhc.host.HiCarWiredBridge
import io.github.gcbond.openhc.host.HiCarWirelessBridge
import io.github.gcbond.openhc.host.LePairingHandle
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.projection.HiCarProjectionBackend
import io.github.gcbond.openhc.projection.api.ProjectionBackend
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.wireless.LePairingSession
import io.github.gcbond.openhc.wireless.LePairingStatus
import io.github.gcbond.openhc.wireless.WirelessController

/**
 * 华为 HiCar 独立热更补丁包（`hicar-v<ver>.hcp`）主入口：
 * 完整承载有线/无线调度、音频、麦克风、蓝牙回连、媒体键与五大协议核心，不修改任何既定状态机行为。
 */
class CarOHiCarRuntimeProvider : HiCarRuntimeProvider {

    override fun createRuntime(host: CarOShellHost): HiCarRuntime = CarOHiCarRuntime(host)
}

private class CarOHiCarRuntime(private val host: CarOShellHost) : HiCarRuntime {

    private val connectionLazy = lazy {
        ConnectionController(host.appContext).also { controller ->
            controller.addHostListener {
                wirelessIfCreated?.onWiredChanged()
                backendImpl.notifyChanged()
                host.notifyHiCarHostChanged()
            }
        }
    }

    private val wirelessLazy = lazy {
        WirelessController(
            host.appContext,
            wiredActive = { connectionIfCreated?.state?.value?.active == true },
            wiredWaitingForPhone = {
                connectionIfCreated?.state?.value?.phase in WIRED_WAITING_PHASES && !BootStart.phonePlugged(host.appContext)
            },
            stopWiredWaiting = { connectionIfCreated?.stop() },
            resumeWiredWaiting = { connection.start() },
            phoneOnCable = { BootStart.phonePlugged(host.appContext) },
        ).also { controller ->
            controller.addHostListener {
                backendImpl.notifyChanged()
                host.notifyHiCarHostChanged()
            }
        }
    }

    private val connection: ConnectionController by connectionLazy
    private val wirelessController: WirelessController by wirelessLazy

    private val connectionIfCreated: ConnectionController?
        get() = if (connectionLazy.isInitialized()) connection else null

    private val wirelessIfCreated: WirelessController?
        get() = if (wirelessLazy.isInitialized()) wirelessController else null

    private val backendImpl = HiCarProjectionBackend(
        appContext = host.appContext,
        wiredOrNull = { connectionIfCreated },
        wiredOrCreate = { connection },
        wirelessOrNull = { wirelessIfCreated },
        wirelessOrCreate = { wirelessController },
    )

    override val wired: HiCarWiredBridge get() = connection
    override val wireless: HiCarWirelessBridge get() = wirelessController
    override val backend: ProjectionBackend get() = backendImpl
    override val wiredCreated: Boolean get() = connectionLazy.isInitialized()
    override val wirelessCreated: Boolean get() = wirelessLazy.isInitialized()

    override fun onWindowKeyEvent(event: KeyEvent): Boolean = MediaKeys.onWindowKey(event)

    override fun onBroadcastKey(keyCode: Int, source: String): Boolean = MediaKeys.onBroadcastKey(keyCode, source)

    override fun syncMediaKeysPreferences() {
        MediaKeys.syncPreferences(host.appContext)
    }

    override fun createLePairingSession(onStatus: (LePairingStatus) -> Unit): LePairingHandle {
        val session = LePairingSession(host.appContext)
        return object : LePairingHandle {
            override fun start() {
                session.start()
            }

            override fun stop() {
                session.close("宿主关闭")
            }
        }
    }

    override fun warmUp() {
        KotlinAccessoryAuthenticator.warmUp()
    }

    private companion object {
        val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)
    }
}

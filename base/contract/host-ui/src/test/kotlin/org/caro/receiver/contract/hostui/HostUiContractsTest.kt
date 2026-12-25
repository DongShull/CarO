package org.caro.receiver.contract.hostui

import org.caro.receiver.contract.host.HostCapability
import org.caro.receiver.contract.host.HostConnectionState
import org.caro.receiver.contract.host.HostSessionController
import org.caro.receiver.contract.host.HostServices
import org.caro.receiver.contract.host.HostSettingsBridge
import org.caro.receiver.contract.host.HostDiagnosticsBridge
import org.caro.receiver.contract.host.HostIdentityBridge
import org.caro.receiver.contract.host.HostVehicleBridge
import org.caro.receiver.contract.host.ProjectionHostFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 宿主 UI/服务入口契约单测：假实现可实例化，服务事件可回传，Factory 可产出入口集合。 */
class HostUiContractsTest {
    private class FakeService : HostServiceEntry {
        val events = mutableListOf<String>()
        override fun startForegroundService(reason: String) { events += "start:$reason" }
        override fun stopForegroundService(reason: String) { events += "stop:$reason" }
        override fun onBootReceived(intentAction: String?) { events += "boot:$intentAction" }
        override fun onBluetoothEvent(event: String, detail: String?) { events += "bt:$event:$detail" }
        override fun onUsbEvent(event: String, detail: String?) { events += "usb:$event:$detail" }
        override fun onTaskRemoved() { events += "removed" }
    }

    private object DummyFactory : ProjectionHostFactory {
        override fun protocolId(): String = "demo"
        override fun displayName(): String = "演示协议"
        override fun capabilities(): Set<HostCapability> = emptySet()
        override fun create(hostServices: HostServices): HostSessionController =
            object : HostSessionController {
                override val protocolId: String = "demo"
                override val displayName: String = "演示协议"
                override fun state(): HostConnectionState = HostConnectionState()
                override fun addStateListener(listener: org.caro.receiver.contract.host.HostStateListener) {}
                override fun removeStateListener(listener: org.caro.receiver.contract.host.HostStateListener) {}
                override fun start() {}
                override fun stop() {}
                override fun requestDesktopMode(mode: org.caro.receiver.contract.host.HostDesktopMode) {}
                override fun sendKeyEvent(event: org.caro.receiver.contract.host.HostKeyEvent) {}
                override fun sendInput(event: org.caro.receiver.contract.host.HostInputEvent) {}
            }
    }

    @Test
    fun serviceEntryReceivesGenericEvents() {
        val service = FakeService()
        service.startForegroundService("boot")
        service.onBluetoothEvent("connected", "AA:BB")
        service.onUsbEvent("attached")
        service.onTaskRemoved()
        service.stopForegroundService("idle")
        assertEquals(
            listOf("start:boot", "bt:connected:AA:BB", "usb:attached:null", "removed", "stop:idle"),
            service.events,
        )
    }

    @Test
    fun entryBundleHoldsOptionalUiAndService() {
        val bundle = HostEntryBundle(protocolId = "demo", ui = object : HostUiEntry {}, service = FakeService())
        assertEquals("demo", bundle.protocolId)
        assertTrue(bundle.ui != null)
        assertTrue(bundle.service != null)
        val empty = HostEntryBundle(protocolId = "demo2")
        assertTrue(empty.ui == null && empty.service == null)
    }

    @Test
    fun factoryInHostUiModuleUsesProjectionContract() {
        assertEquals("demo", DummyFactory.protocolId())
    }
}

package org.caro.receiver.contract.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 宿主通用契约单测：假实现可实例化，状态流转/能力位/桥接回调可用。 */
class HostContractTest {
    private class FakeSession(override val protocolId: String, override val displayName: String) : HostSessionController {
        private val listeners = LinkedHashSet<HostStateListener>()
        private var state = HostConnectionState()
        val keys = mutableListOf<HostKeyEvent>()
        val inputs = mutableListOf<HostInputEvent>()
        var desktopMode: HostDesktopMode? = null

        override fun state(): HostConnectionState = state
        override fun addStateListener(listener: HostStateListener) { listeners += listener }
        override fun removeStateListener(listener: HostStateListener) { listeners -= listener }
        override fun start() {
            state = HostConnectionState(HostConnectionPhase.DISCOVERING, detail = "start", attempt = 1)
            listeners.forEach { it.onState(state) }
        }
        override fun stop() {
            state = HostConnectionState(HostConnectionPhase.DISCONNECTED, detail = "stop")
            listeners.forEach { it.onState(state) }
        }
        override fun requestDesktopMode(mode: HostDesktopMode) { desktopMode = mode }
        override fun sendKeyEvent(event: HostKeyEvent) { keys += event }
        override fun sendInput(event: HostInputEvent) { inputs += event }
        override fun capabilities(): Set<HostCapability> = setOf(HostCapability.DESKTOP_CLASSIC)
    }

    private class FakeAudioRoute : HostAudioRoute {
        var output = false; var mic = false; var call = false
        override fun setOutputEnabled(enabled: Boolean) { output = enabled }
        override fun setMicrophoneEnabled(enabled: Boolean) { mic = enabled }
        override fun setCallActive(active: Boolean) { call = active }
        override fun currentOutputEnabled(): Boolean = output
        override fun currentMicrophoneEnabled(): Boolean = mic
        override fun currentCallActive(): Boolean = call
    }

    private class FakeBridges : HostSettingsBridge, HostDiagnosticsBridge, HostIdentityBridge, HostVehicleBridge {
        private val booleans = mutableMapOf<String, Boolean>()
        private val strings = mutableMapOf<String, String>()
        val logs = mutableListOf<Triple<Int, String, String>>()
        val decisions = mutableListOf<Pair<String, String>>()
        private val listeners = mutableListOf<(HostVehicleSignal, String?) -> Unit>()
        var gear: String? = null

        override fun getBoolean(key: String, default: Boolean): Boolean = booleans[key] ?: default
        override fun putBoolean(key: String, value: Boolean) { booleans[key] = value }
        override fun getString(key: String, default: String?): String? = strings[key] ?: default
        override fun putString(key: String, value: String) { strings[key] = value }
        override fun log(level: Int, tag: String, message: String) { logs += Triple(level, tag, message) }
        override fun decision(tag: String, message: String) { decisions += tag to message }
        override fun labels(): HostIdentityLabels = HostIdentityLabels(shortId = "ABCD-2345", longId = null, vehicleId = "generic")
        override fun current(signal: HostVehicleSignal): String? = if (signal == HostVehicleSignal.GEAR) gear else null
        override fun subscribe(listener: (HostVehicleSignal, String?) -> Unit): () -> Unit {
            listeners += listener
            return { listeners -= listener }
        }
        fun emit(signal: HostVehicleSignal, value: String?) { listeners.forEach { it(signal, value) } }
    }

    @Test
    fun sessionControllerStateFlowAndInputs() {
        val session = FakeSession("demo", "演示协议")
        val seen = mutableListOf<HostConnectionPhase>()
        val listener = HostStateListener { seen += it.phase }
        session.addStateListener(listener)
        assertEquals(HostConnectionPhase.DISCONNECTED, session.state().phase)
        assertFalse(session.state().active)
        session.start()
        assertEquals(HostConnectionPhase.DISCOVERING, session.state().phase)
        assertTrue(session.state().active)
        session.requestDesktopMode(HostDesktopMode.MIRROR)
        assertEquals(HostDesktopMode.MIRROR, session.desktopMode)
        session.sendKeyEvent(HostKeyEvent(keyCode = 4, down = true))
        session.sendInput(HostInputEvent.Text("abc"))
        assertEquals(4, session.keys.single().keyCode)
        assertEquals("abc", (session.inputs.single() as HostInputEvent.Text).text)
        session.stop()
        assertEquals(HostConnectionPhase.DISCONNECTED, session.state().phase)
        assertEquals(listOf(HostConnectionPhase.DISCOVERING, HostConnectionPhase.DISCONNECTED), seen)
        session.removeStateListener(listener)
        session.start()
        assertEquals(2, seen.size)
    }

    @Test
    fun audioRouteTogglesGenericFlags() {
        val route = FakeAudioRoute()
        assertFalse(route.currentOutputEnabled())
        route.setOutputEnabled(true)
        route.setMicrophoneEnabled(true)
        route.setCallActive(true)
        assertTrue(route.currentOutputEnabled())
        assertTrue(route.currentMicrophoneEnabled())
        assertTrue(route.currentCallActive())
        route.setCallActive(false)
        assertFalse(route.currentCallActive())
    }

    @Test
    fun hostSettingsDiagnosticsIdentityAndVehicleBridges() {
        val bridges = FakeBridges()
        bridges.putBoolean("k", true)
        bridges.putString("s", "v")
        assertTrue(bridges.getBoolean("k", false))
        assertEquals("v", bridges.getString("s"))
        bridges.log(4, "Tag", "msg")
        bridges.decision("Decision", "d")
        assertEquals(Triple(4, "Tag", "msg"), bridges.logs.single())
        assertEquals("Decision" to "d", bridges.decisions.single())
        val labels = bridges.labels()
        assertEquals("ABCD-2345", labels.shortId)
        assertNull(labels.longId)
        assertEquals("generic", labels.vehicleId)
        val received = mutableListOf<String?>()
        val off = bridges.subscribe { signal, value -> if (signal == HostVehicleSignal.GEAR) received += value }
        bridges.gear = "P"
        bridges.emit(HostVehicleSignal.GEAR, "P")
        assertEquals(listOf<String?>("P"), received)
        off()
        bridges.emit(HostVehicleSignal.GEAR, "D")
        assertEquals(listOf<String?>("P"), received)
    }

    @Test
    fun factoryCreatesSessionWithHostServices() {
        val bridges = FakeBridges()
        val services = HostServices(bridges, bridges, bridges, bridges)
        val factory = object : ProjectionHostFactory {
            override fun protocolId(): String = "demo"
            override fun displayName(): String = "演示协议"
            override fun capabilities(): Set<HostCapability> = setOf(HostCapability.DESKTOP_CLASSIC, HostCapability.NAVIGATION_MEDIA)
            override fun create(hostServices: HostServices): HostSessionController = FakeSession(protocolId(), displayName())
        }
        val session = factory.create(services)
        assertEquals("demo", session.protocolId)
        assertEquals("演示协议", session.displayName)
        assertTrue(factory.capabilities().contains(HostCapability.NAVIGATION_MEDIA))
        assertFalse(session.capabilities().contains(HostCapability.DESKTOP_FUSION))
        assertTrue(services.settings.getBoolean("missing", true))
    }
}

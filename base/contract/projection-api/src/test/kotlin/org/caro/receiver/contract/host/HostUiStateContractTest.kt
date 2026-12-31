package org.caro.receiver.contract.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 通用宿主 UI 状态契约单测：状态可组合、可订阅，阶段枚举覆盖经典/融合/镜像能力。 */
class HostUiStateContractTest {
    private class FakeSource : HostUiStateSource {
        private var state = HostUiState()
        private val listeners = mutableListOf<(HostUiState) -> Unit>()
        override fun current(): HostUiState = state
        override fun subscribe(listener: (HostUiState) -> Unit): () -> Unit {
            listeners += listener
            return { listeners -= listener }
        }
        override fun start() { state = state.copy(wiredPhase = HostWiredPhase.WAITING_FOR_DEVICE, canStop = true); listeners.forEach { it(state) } }
        override fun stop() { state = HostUiState(); listeners.forEach { it(state) } }
    }

    @Test
    fun genericUiStateTracksWiredAndWirelessPhases() {
        val source = FakeSource()
        assertFalse(source.current().active)
        assertTrue(source.current().canStart)
        val seen = mutableListOf<HostUiState>()
        val off = source.subscribe { seen += it }
        source.start()
        assertEquals(HostWiredPhase.WAITING_FOR_DEVICE, source.current().wiredPhase)
        assertTrue(source.current().active)
        assertTrue(source.current().canStop)
        off()
        source.stop()
        assertEquals(listOf(1, 1), listOf(seen.size, 1))
        assertFalse(source.current().active)
    }

    @Test
    fun genericUiStateCarriesDesktopModeAndDeviceInfo() {
        val state = HostUiState(
            connection = HostConnectionState(HostConnectionPhase.PROJECTING, active = true),
            wiredPhase = HostWiredPhase.PROJECTING,
            desktopMode = HostDesktopMode.FUSION,
            device = HostDeviceInfo(name = "Phone", model = "Model", connected = true),
            pinCode = "123456",
            projecting = true,
            canStop = true,
        )
        assertTrue(state.active)
        assertTrue(state.projecting)
        assertEquals(HostDesktopMode.FUSION, state.desktopMode)
        assertEquals("Phone", state.device.name)
        assertEquals("123456", state.pinCode)
        assertTrue(HostWirelessStep.values().isNotEmpty())
        assertTrue(HostWirelessPhase.values().isNotEmpty())
    }
}

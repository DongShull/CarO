package io.github.dongshull.caro.widget

import io.github.dongshull.caro.settings.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CaroWidgetLogicTest {

    @Test
    fun buildsSnapshotsForIdleStoppedConnectingAndProjectingStates() {
        val idle = CaroWidgetLogic.buildSnapshot(
            isActive = false,
            isProjecting = false,
            activeProtocolName = null,
            protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
            hasCarPlayExtension = true,
            userStopped = false,
        )
        assertEquals("未连接", idle.statusTitle)
        assertEquals("连接", idle.primaryButtonText)
        assertEquals("自动", idle.protocolBadge)
        assertFalse(idle.isActive)

        val stopped = CaroWidgetLogic.buildSnapshot(
            isActive = false,
            isProjecting = false,
            activeProtocolName = null,
            protocolMode = AppSettings.DEFAULT_PROTOCOL_HICAR,
            hasCarPlayExtension = false,
            userStopped = true,
        )
        assertEquals("已停止", stopped.statusTitle)
        assertTrue("已手动停止" in stopped.subtitle)
        assertEquals("连接", stopped.primaryButtonText)
        assertTrue(stopped.userStopped)

        val connecting = CaroWidgetLogic.buildSnapshot(
            isActive = true,
            isProjecting = false,
            activeProtocolName = "HiCar 无线",
            protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
            hasCarPlayExtension = true,
            userStopped = false,
        )
        assertEquals("连接中", connecting.statusTitle)
        assertEquals("停止", connecting.primaryButtonText)
        assertTrue(connecting.isActive)

        val projecting = CaroWidgetLogic.buildSnapshot(
            isActive = true,
            isProjecting = true,
            activeProtocolName = "HiCar 无线",
            protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
            hasCarPlayExtension = true,
            userStopped = false,
            liveFps = 60,
        )
        assertEquals("投屏中", projecting.statusTitle)
        assertEquals("HiCar 无线 · 60fps", projecting.subtitle)
        assertEquals("停止", projecting.primaryButtonText)
        assertTrue(projecting.isProjecting)
    }

    @Test
    fun cyclesProtocolModeWhenCarPlayAvailable() {
        assertEquals(
            AppSettings.DEFAULT_PROTOCOL_HICAR,
            CaroWidgetLogic.nextProtocolMode(AppSettings.PROTOCOL_MODE_AUTO, hasCarPlayExtension = true),
        )
        assertEquals(
            AppSettings.PROTOCOL_MODE_CARPLAY,
            CaroWidgetLogic.nextProtocolMode(AppSettings.DEFAULT_PROTOCOL_HICAR, hasCarPlayExtension = true),
        )
        assertEquals(
            AppSettings.PROTOCOL_MODE_AUTO,
            CaroWidgetLogic.nextProtocolMode(AppSettings.PROTOCOL_MODE_CARPLAY, hasCarPlayExtension = true),
        )
        assertEquals(
            AppSettings.DEFAULT_PROTOCOL_HICAR,
            CaroWidgetLogic.nextProtocolMode(AppSettings.PROTOCOL_MODE_AUTO, hasCarPlayExtension = false),
        )
    }
}

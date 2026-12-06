package io.github.dongshull.caro.projection.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectionInputTest {

    @Test
    fun protocolValidatesNonBlankIdentityAndTransports() {
        assertFailsWith<IllegalArgumentException> {
            ProjectionProtocol(" ", "名称", "说明", setOf(ProjectionTransport.WIRELESS))
        }
        assertFailsWith<IllegalArgumentException> {
            ProjectionProtocol("demo", "", "说明", setOf(ProjectionTransport.WIRELESS))
        }
        assertFailsWith<IllegalArgumentException> {
            ProjectionProtocol("demo", "名称", "说明", emptySet())
        }
    }

    @Test
    fun backendStateComputesActivityFlags() {
        val idle = ProjectionBackendState(protocolId = "hicar")
        assertFalse(idle.isActive)
        assertFalse(idle.isProjecting)

        val waiting = idle.copy(phase = ProjectionPhase.WAITING)
        assertTrue(waiting.isActive)
        assertFalse(waiting.isProjecting)

        val projecting = idle.copy(phase = ProjectionPhase.PROJECTING)
        assertTrue(projecting.isActive)
        assertTrue(projecting.isProjecting)
    }

    @Test
    fun touchAndKeyInputsPreserveValueSemantics() {
        val touch = ProjectionInput.Touch(
            action = ProjectionInput.Touch.Action.MOVE,
            points = listOf(ProjectionInput.Point(0, 120, 340), ProjectionInput.Point(1, 560, 780)),
            width = 1920,
            height = 1080,
        )
        assertEquals(2, touch.points.size)
        assertEquals(1920, touch.width)

        val key = ProjectionInput.Key(ProjectionInput.Key.Action.DOWN, keyCode = 87)
        assertEquals(0L, key.metaState)
    }
}

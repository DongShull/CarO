package io.github.dongshull.caro.projection

import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.wireless.WirelessPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProjectionAdaptersTest {

    @Test
    fun touchInputRoundTripsLosslessly() {
        val original = HiSightInput.Touch(
            action = HiSightInput.Touch.Action.MOVE,
            points = listOf(HiSightInput.Point(0, 128, 256), HiSightInput.Point(2, 640, 480)),
            width = 1280,
            height = 720,
        )
        val generic = original.toProjectionInput() as ProjectionInput.Touch
        assertEquals(ProjectionInput.Touch.Action.MOVE, generic.action)
        assertEquals(listOf(ProjectionInput.Point(0, 128, 256), ProjectionInput.Point(2, 640, 480)), generic.points)

        val back = generic.toHiSightInput() as HiSightInput.Touch
        assertEquals(HiSightInput.Touch.Action.MOVE, back.action)
        assertEquals(2, back.points.size)
        assertEquals(640, back.points[1].x)
        assertEquals(1280, back.width)
        assertEquals(720, back.height)
    }

    @Test
    fun keyAndTextInputsRoundTripLosslessly() {
        val key = HiSightInput.Key(HiSightInput.Key.Action.UP, 231, 16L)
        val backKey = key.toProjectionInput().toHiSightInput() as HiSightInput.Key
        assertEquals(HiSightInput.Key.Action.UP, backKey.action)
        assertEquals(231, backKey.keyCode)
        assertEquals(16L, backKey.metaState)

        val text = HiSightInput.Text("你好OpenHC")
        val backText = text.toProjectionInput().toHiSightInput() as HiSightInput.Text
        assertEquals("你好OpenHC", backText.text)
    }

    @Test
    fun connectionStateMapsToProtocolAgnosticViewState() {
        val state = ConnectionUiState(
            phase = Phase.PROJECTING,
            videoWidth = 1920,
            videoHeight = 1080,
            firstFrame = true,
            decoderProblem = "回退软解",
        )
        val view = state.toProjectionViewState(fullScreen = false)
        assertEquals(1920, view.videoWidth)
        assertEquals(1080, view.videoHeight)
        assertTrue(view.firstFrame)
        assertEquals("回退软解", view.decoderProblem)
        assertEquals(false, view.fullScreen)
    }

    @Test
    fun hiCarPhasesMapToUnifiedProjectionPhases() {
        assertEquals(ProjectionPhase.IDLE, Phase.IDLE.toProjectionPhase())
        assertEquals(ProjectionPhase.WAITING, Phase.WAITING_FOR_PHONE.toProjectionPhase())
        assertEquals(ProjectionPhase.PAIRING, Phase.PAIRING.toProjectionPhase())
        assertEquals(ProjectionPhase.PROJECTING, Phase.PROJECTING.toProjectionPhase())

        assertEquals(ProjectionPhase.IDLE, WirelessPhase.IDLE.toProjectionPhase())
        assertEquals(ProjectionPhase.WAITING, WirelessPhase.WAITING_FOR_SCAN.toProjectionPhase())
        assertEquals(ProjectionPhase.CONNECTING, WirelessPhase.CONNECTING.toProjectionPhase())
        assertEquals(ProjectionPhase.PROJECTING, WirelessPhase.PROJECTING.toProjectionPhase())
    }
}

package io.github.dongshull.caro.projection

import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.wireless.WirelessPhase

/** HiCar 输入类型与多协议通用输入之间的无损转换。 */
internal fun HiSightInput.toProjectionInput(): ProjectionInput = when (this) {
    is HiSightInput.Touch -> ProjectionInput.Touch(
        action = when (action) {
            HiSightInput.Touch.Action.DOWN -> ProjectionInput.Touch.Action.DOWN
            HiSightInput.Touch.Action.UP -> ProjectionInput.Touch.Action.UP
            HiSightInput.Touch.Action.MOVE -> ProjectionInput.Touch.Action.MOVE
        },
        points = points.map { ProjectionInput.Point(it.id, it.x, it.y) },
        width = width,
        height = height,
    )
    is HiSightInput.Key -> ProjectionInput.Key(
        action = when (action) {
            HiSightInput.Key.Action.DOWN -> ProjectionInput.Key.Action.DOWN
            HiSightInput.Key.Action.UP -> ProjectionInput.Key.Action.UP
        },
        keyCode = keyCode,
        metaState = metaState,
    )
    is HiSightInput.Text -> ProjectionInput.Text(text)
}

internal fun ProjectionInput.toHiSightInput(): HiSightInput = when (this) {
    is ProjectionInput.Touch -> HiSightInput.Touch(
        action = when (action) {
            ProjectionInput.Touch.Action.DOWN -> HiSightInput.Touch.Action.DOWN
            ProjectionInput.Touch.Action.UP -> HiSightInput.Touch.Action.UP
            ProjectionInput.Touch.Action.MOVE -> HiSightInput.Touch.Action.MOVE
        },
        points = points.map { HiSightInput.Point(it.id, it.x, it.y) },
        width = width,
        height = height,
    )
    is ProjectionInput.Key -> HiSightInput.Key(
        action = when (action) {
            ProjectionInput.Key.Action.DOWN -> HiSightInput.Key.Action.DOWN
            ProjectionInput.Key.Action.UP -> HiSightInput.Key.Action.UP
        },
        keyCode = keyCode,
        metaState = metaState,
    )
    is ProjectionInput.Text -> HiSightInput.Text(text)
}

internal fun ConnectionUiState.toProjectionViewState(fullScreen: Boolean = true): ProjectionViewState =
    ProjectionViewState(
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        firstFrame = firstFrame,
        decoderProblem = decoderProblem,
        fullScreen = fullScreen,
    )

internal fun Phase.toProjectionPhase(): ProjectionPhase = when (this) {
    Phase.IDLE -> ProjectionPhase.IDLE
    Phase.PREPARING -> ProjectionPhase.PREPARING
    Phase.WAITING_FOR_PHONE,
    Phase.USB_DEBUGGING_ON,
    Phase.WAITING_USB_PERMISSION,
    Phase.CONFIRM_ON_PHONE,
    Phase.REPLUG_REQUIRED,
    -> ProjectionPhase.WAITING
    Phase.PAIRING -> ProjectionPhase.PAIRING
    Phase.CONNECTING -> ProjectionPhase.CONNECTING
    Phase.PROJECTING -> ProjectionPhase.PROJECTING
    Phase.STOPPING -> ProjectionPhase.STOPPING
}

internal fun WirelessPhase.toProjectionPhase(): ProjectionPhase = when (this) {
    WirelessPhase.IDLE -> ProjectionPhase.IDLE
    WirelessPhase.PREPARING -> ProjectionPhase.PREPARING
    WirelessPhase.WAITING_FOR_SCAN -> ProjectionPhase.WAITING
    WirelessPhase.CONNECTING -> ProjectionPhase.CONNECTING
    WirelessPhase.PROJECTING -> ProjectionPhase.PROJECTING
    WirelessPhase.STOPPING -> ProjectionPhase.STOPPING
}

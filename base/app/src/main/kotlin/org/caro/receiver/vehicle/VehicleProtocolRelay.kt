package org.caro.receiver.vehicle

import android.content.Context
import org.caro.receiver.projection.api.ProjectionCallPhase
import org.caro.receiver.projection.api.ProjectionManeuver
import org.caro.receiver.projection.api.ProjectionMediaCard
import org.caro.receiver.projection.api.ProjectionNavigationGuidance
import org.caro.receiver.projection.api.ProjectionVehicleOutputSink
import org.caro.receiver.vehicle.api.VehicleCallPhase
import org.caro.receiver.vehicle.api.VehicleMediaMetadata
import org.caro.receiver.vehicle.api.VehicleNavigationGuidance
import org.caro.receiver.vehicle.api.VehicleNavigationManeuver
import org.caro.receiver.vehicle.api.VehicleProtocolOutputs

/**
 * 底座中转（协议契约 → 车型契约）：把协议手指推来的中性输出转给当前车型的 [VehicleProtocolOutputs]。
 * 每次调用都按当前车型解析；generic 车型或切换中拿不到输出时静默不动作，绝不伪造成功。
 */
internal class VehicleProtocolRelay(context: Context) : ProjectionVehicleOutputSink {
    private val app = context.applicationContext ?: context

    private fun outputs(): VehicleProtocolOutputs? =
        runCatching { VehicleRuntime.current(app).protocolOutputs }.getOrNull()

    override fun onNavigationSessionStarted() {
        outputs()?.onNavigationSessionStarted()
    }

    override fun onNavigationSessionEnded(preserveTurnOverlay: Boolean) {
        outputs()?.onNavigationSessionEnded(preserveTurnOverlay)
    }

    override fun onNavigationGuidance(guidance: ProjectionNavigationGuidance?) {
        outputs()?.onNavigationGuidance(guidance?.toVehicle())
    }

    override fun onMediaCard(card: ProjectionMediaCard?) {
        outputs()?.onMediaCard(card?.let { VehicleMediaMetadata(it.title, it.artist, it.playing) })
    }

    override fun onCallPhase(phase: ProjectionCallPhase) {
        outputs()?.onCallPhase(phase.toVehicle())
    }

    override fun attachNavigationLog(owner: Any, sink: (String) -> Unit) {
        outputs()?.attachNavigationLog(owner, sink)
    }

    override fun detachNavigationLog(owner: Any) {
        outputs()?.detachNavigationLog(owner)
    }

    override fun suspendVehicleBluetooth(
        owner: Any,
        delayMillis: Long,
        log: (String) -> Unit,
        stillActive: () -> Boolean,
    ) {
        outputs()?.suspendVehicleBluetooth(owner, delayMillis, log, stillActive)
    }

    override fun resumeVehicleBluetooth(owner: Any, log: (String) -> Unit) {
        outputs()?.resumeVehicleBluetooth(owner, log)
    }

    override fun resumeVehicleBluetoothAndWait(timeoutMillis: Long): Boolean =
        outputs()?.resumeVehicleBluetoothAndWait(timeoutMillis) ?: true

    override fun isVehicleBluetoothSuspended(): Boolean =
        outputs()?.isVehicleBluetoothSuspended() ?: false

    override fun supportsVehiclePhoneAudio(): Boolean =
        outputs()?.supportsVehiclePhoneAudio() ?: false

    override fun isVehiclePhoneAudioEnabled(): Boolean =
        outputs()?.isVehiclePhoneAudioEnabled() ?: false

    override fun setVehiclePhoneAudio(enabled: Boolean) {
        outputs()?.setVehiclePhoneAudio(enabled)
    }

    override fun shouldUseVehiclePhoneAudio(): Boolean =
        outputs()?.shouldUseVehiclePhoneAudio() ?: false

    override fun onVehicleClusterSongOption(enabled: Boolean) {
        outputs()?.onVehicleClusterSongOption(enabled)
    }

    override fun navigationOutputEnabled(): Boolean =
        outputs()?.navigationOutputEnabled() ?: false

    override fun navigationReceivers(): List<String> =
        outputs()?.navigationReceivers().orEmpty()

    override fun acquireWifiScanPause(owner: Any, log: (String) -> Unit) {
        outputs()?.acquireWifiScanPause(owner, log)
    }

    override fun releaseWifiScanPause(owner: Any, log: (String) -> Unit) {
        outputs()?.releaseWifiScanPause(owner, log)
    }

    override fun restoreWifiScanPauseOnStartup() {
        outputs()?.restoreWifiScanPauseOnStartup()
    }
}

private fun ProjectionNavigationGuidance.toVehicle(): VehicleNavigationGuidance = VehicleNavigationGuidance(
    distanceMeters = distanceMeters,
    maneuver = when (maneuver) {
        ProjectionManeuver.NONE -> VehicleNavigationManeuver.NONE
        ProjectionManeuver.LEFT -> VehicleNavigationManeuver.LEFT
        ProjectionManeuver.RIGHT -> VehicleNavigationManeuver.RIGHT
        ProjectionManeuver.SLIGHT_LEFT -> VehicleNavigationManeuver.SLIGHT_LEFT
        ProjectionManeuver.SLIGHT_RIGHT -> VehicleNavigationManeuver.SLIGHT_RIGHT
        ProjectionManeuver.SHARP_LEFT -> VehicleNavigationManeuver.SHARP_LEFT
        ProjectionManeuver.SHARP_RIGHT -> VehicleNavigationManeuver.SHARP_RIGHT
        ProjectionManeuver.U_TURN_LEFT -> VehicleNavigationManeuver.U_TURN_LEFT
        ProjectionManeuver.U_TURN_RIGHT -> VehicleNavigationManeuver.U_TURN_RIGHT
        ProjectionManeuver.STRAIGHT -> VehicleNavigationManeuver.STRAIGHT
        ProjectionManeuver.ROUNDABOUT_ENTER -> VehicleNavigationManeuver.ROUNDABOUT_ENTER
        ProjectionManeuver.ROUNDABOUT_EXIT -> VehicleNavigationManeuver.ROUNDABOUT_EXIT
        ProjectionManeuver.ROUNDABOUT -> VehicleNavigationManeuver.ROUNDABOUT
        ProjectionManeuver.DESTINATION -> VehicleNavigationManeuver.DESTINATION
    },
    roundaboutExit = roundaboutExit,
    leftHandTraffic = leftHandTraffic,
    road = road,
    remainingMeters = remainingMeters,
    remainingSeconds = remainingSeconds,
    arrivalEpochSeconds = arrivalEpochSeconds,
    remainingAtMillis = remainingAtMillis,
    validUntilNanos = validUntilNanos,
)

private fun ProjectionCallPhase.toVehicle(): VehicleCallPhase = when (this) {
    ProjectionCallPhase.IDLE -> VehicleCallPhase.IDLE
    ProjectionCallPhase.RINGING -> VehicleCallPhase.RINGING
    ProjectionCallPhase.DIALING -> VehicleCallPhase.DIALING
    ProjectionCallPhase.ACTIVE -> VehicleCallPhase.ACTIVE
}

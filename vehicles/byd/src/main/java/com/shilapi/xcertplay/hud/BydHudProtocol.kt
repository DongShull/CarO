package com.shilapi.xcertplay.hud

import org.caro.receiver.vehicle.api.VehicleNavigationManeuver
import java.io.ByteArrayOutputStream

/** 比亚迪 SOME/IP 挡风玻璃 HUD 协议常量与退避策略。 */
internal object BydHudProtocol {
    const val SERVICE_TOPIC = 0x000B010A00010000L
    const val NAVIGATION_TOPIC = 0x0004010A00018001L
    const val REPEAT_MILLIS = 300L
    const val MAX_BIND_RETRY_MILLIS = 60_000L

    fun bindRetryMillis(failures: Int): Long =
        if (failures <= 0) 0L else (REPEAT_MILLIS shl (failures - 1).coerceAtMost(10)).coerceAtMost(MAX_BIND_RETRY_MILLIS)

    fun serviceStarted(code: Int): Boolean = code == 0 || code == 13

    fun eventAccepted(code: Int): Boolean = code == 0
}

/** 中性导航动作 → 高德导航动作码与比亚迪原生 HUD 箭头码映射。 */
internal object BydManeuverCodes {
    const val NONE = 0
    const val LEFT = 1
    const val RIGHT = 2
    const val SLIGHT_LEFT = 3
    const val SLIGHT_RIGHT = 4
    const val SHARP_LEFT = 7
    const val SHARP_RIGHT = 8
    const val U_TURN_LEFT = 9
    const val U_TURN_RIGHT = 10
    const val STRAIGHT = 11
    const val ROUNDABOUT_ENTER = 13
    const val ROUNDABOUT_EXIT = 24
    const val DESTINATION = 48

    private const val ROUNDABOUT_EXIT_BASE = 24
    private const val ROUNDABOUT_EXIT_BASE_LEFT_HAND = 34

    fun gaode(maneuver: VehicleNavigationManeuver, roundaboutExit: Int = 0, leftHand: Boolean = false): Int = when (maneuver) {
        VehicleNavigationManeuver.NONE -> NONE
        VehicleNavigationManeuver.LEFT -> LEFT
        VehicleNavigationManeuver.RIGHT -> RIGHT
        VehicleNavigationManeuver.SLIGHT_LEFT -> SLIGHT_LEFT
        VehicleNavigationManeuver.SLIGHT_RIGHT -> SLIGHT_RIGHT
        VehicleNavigationManeuver.SHARP_LEFT -> SHARP_LEFT
        VehicleNavigationManeuver.SHARP_RIGHT -> SHARP_RIGHT
        VehicleNavigationManeuver.U_TURN_LEFT -> U_TURN_LEFT
        VehicleNavigationManeuver.U_TURN_RIGHT -> U_TURN_RIGHT
        VehicleNavigationManeuver.STRAIGHT -> STRAIGHT
        VehicleNavigationManeuver.ROUNDABOUT_ENTER -> ROUNDABOUT_ENTER
        VehicleNavigationManeuver.ROUNDABOUT_EXIT -> ROUNDABOUT_EXIT
        VehicleNavigationManeuver.DESTINATION -> DESTINATION
        VehicleNavigationManeuver.ROUNDABOUT -> when {
            roundaboutExit > 10 -> ROUNDABOUT_ENTER
            leftHand -> ROUNDABOUT_EXIT_BASE_LEFT_HAND + roundaboutExit
            else -> ROUNDABOUT_EXIT_BASE + roundaboutExit
        }
    }

    fun hudArrow(gaode: Int): Int = when (gaode) {
        NONE -> 0
        LEFT, SHARP_LEFT -> 1
        RIGHT, SHARP_RIGHT -> 2
        SLIGHT_LEFT -> 3
        SLIGHT_RIGHT -> 5
        U_TURN_LEFT -> 7
        U_TURN_RIGHT -> 8
        STRAIGHT -> 11
        else -> 99
    }
}

/** 比亚迪挡风玻璃 HUD DirectTbtPayload Protobuf 线格式编码器。 */
internal object BydHudPayload {
    private const val MIN_DISTANCE_METERS = 11
    private const val MAX_TEXT_BYTES = 200

    fun guidance(
        distanceMeters: Int,
        maneuver: Int,
        icon: ByteArray? = null,
        road: String = "",
        eta: String = "",
    ): ByteArray =
        ByteArrayOutputStream(64 + (icon?.size ?: 0)).apply {
            field(2, 2)
            field(6, 1)
            bytes(7, ByteArray(0))
            bytes(8, icon ?: ByteArray(0))
            field(9, displayDistance(distanceMeters).toLong())
            bytes(10, text(road))
            field(16, 2)
            bytes(26, text(eta))
            field(28, maneuver.coerceAtLeast(0).toLong())
        }.toByteArray().wrap()

    fun clear(): ByteArray = ByteArrayOutputStream(12).apply {
        field(2, 2)
        field(6, 255)
        field(16, 1)
    }.toByteArray().wrap()

    private fun displayDistance(meters: Int): Int = meters.coerceAtLeast(0).coerceAtLeast(MIN_DISTANCE_METERS)

    private fun text(value: String): ByteArray {
        val encoded = value.toByteArray(Charsets.UTF_8)
        if (encoded.size <= MAX_TEXT_BYTES) return encoded
        var end = MAX_TEXT_BYTES
        while (end > 0 && (encoded[end].toInt() and 0xc0) == 0x80) end--
        return encoded.copyOf(end)
    }

    private fun ByteArrayOutputStream.field(number: Int, value: Long) {
        writeVarint(number.toLong() shl 3)
        writeVarint(value)
    }

    private fun ByteArrayOutputStream.bytes(number: Int, value: ByteArray) {
        writeVarint((number.toLong() shl 3) or 2)
        writeVarint(value.size.toLong())
        write(value)
    }

    private fun ByteArray.wrap(): ByteArray = ByteArrayOutputStream(size + 4).apply {
        write(0x0a)
        writeVarint(size.toLong())
        write(this@wrap)
    }.toByteArray()

    private fun ByteArrayOutputStream.writeVarint(initialValue: Long) {
        var value = initialValue
        do {
            var next = (value and 0x7f).toInt()
            value = value ushr 7
            if (value != 0L) next = next or 0x80
            write(next)
        } while (value != 0L)
    }
}

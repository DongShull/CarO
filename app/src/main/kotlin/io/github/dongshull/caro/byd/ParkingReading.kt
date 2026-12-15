package io.github.dongshull.caro.byd

/**
 * Both clocks are elapsedRealtime on the same head unit.
 * [drivingMode] follows HiCar 506: -1 = unsupported/unknown, 0 = driving (R/N/D), 1 = parking (P).
 */
internal data class ParkingReading(val at: Long, val drivingMode: Int, val rawMode: String) {
    fun current(now: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Int? =
        drivingMode.takeIf { at >= 0 && now >= at && now - at < maxAgeMs }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 2_000L
        const val UNSUPPORTED = -1
        const val DRIVING = 0
        const val PARKING = 1

        private val frame = Regex("""GEAR ([0-9]+) (-1|0|1|true|false) (-?[0-9]+|true|false|\?)""")

        fun parse(line: String): ParkingReading? {
            val fields = frame.matchEntire(line)?.groupValues ?: return null
            val at = fields[1].toLongOrNull() ?: return null
            val mode = when (fields[2]) {
                "-1" -> UNSUPPORTED
                "0", "false" -> DRIVING
                "1", "true" -> PARKING
                else -> return null
            }
            return ParkingReading(at, mode, fields[3])
        }
    }
}

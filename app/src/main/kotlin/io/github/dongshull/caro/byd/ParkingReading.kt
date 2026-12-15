package io.github.dongshull.caro.byd

/**
 * Both clocks are elapsedRealtime on the same head unit.
 * [drivingMode] follows HiCar 506: -1 = unsupported/unknown, 0 = driving (R/N/D), 1 = parking (P).
 */
internal data class ParkingReading(val at: Long, val drivingMode: Int, val rawMode: String) {
    fun current(now: Long): Int? = drivingMode.takeIf { at >= 0 && now >= at && now - at < 2_000L }

    companion object {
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

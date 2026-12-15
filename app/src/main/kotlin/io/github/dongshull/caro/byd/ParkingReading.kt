package io.github.dongshull.caro.byd

/** Both clocks are elapsedRealtime on the same head unit. Never restore permission from a log. */
internal data class ParkingReading(val at: Long, val parked: Boolean, val rawMode: String) {
    fun current(now: Long): Boolean? = parked.takeIf { at >= 0 && now >= at && now - at < 2_000L }

    companion object {
        private val frame = Regex("""GEAR ([0-9]+) (true|false) (-?[0-9]+|\?)""")
        fun parse(line: String): ParkingReading? {
            val fields = frame.matchEntire(line)?.groupValues ?: return null
            return ParkingReading(fields[1].toLongOrNull() ?: return null, fields[2] == "true", fields[3])
        }
    }
}

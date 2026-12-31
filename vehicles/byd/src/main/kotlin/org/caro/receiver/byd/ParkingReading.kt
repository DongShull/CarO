package org.caro.receiver.byd

import org.caro.receiver.vehicle.api.Gear

/**
 * 一次档位读数（中性值，不带任何协议含义）。两个时钟都是车机上的 elapsedRealtime。
 * [gear] 是中性档位：车机返回不认识的值时为 [Gear.UNKNOWN]，怎么翻译成某个协议的行驶状态由协议自己决定。
 */
internal data class ParkingReading(val at: Long, val gear: Gear, val rawMode: String) {
    /** 读数还在 [maxAgeMs] 内就返回档位（可能是 [Gear.UNKNOWN]）；过期、时钟倒退或从没采到返回 null。 */
    fun current(now: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Gear? =
        gear.takeIf { at >= 0 && now >= at && now - at < maxAgeMs }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 2_000L

        const val BYD_GEAR_P = 1
        const val BYD_GEAR_R = 2
        const val BYD_GEAR_N = 3
        const val BYD_GEAR_D = 4

        /** 比亚迪 getGearboxAutoModeType 原始档位 → 中性档位：1=P，2=R，3=N，4=D，其余未知。 */
        fun mapGearboxAutoMode(rawGear: Int): Gear = when (rawGear) {
            BYD_GEAR_P -> Gear.PARK
            BYD_GEAR_R -> Gear.REVERSE
            BYD_GEAR_N -> Gear.NEUTRAL
            BYD_GEAR_D -> Gear.DRIVE
            else -> Gear.UNKNOWN
        }

        /** 原始档位值的人读名称（只进日志）。 */
        fun label(rawMode: String): String = when (rawMode) {
            "1" -> "P档"
            "2" -> "R档"
            "3" -> "N档"
            "4" -> "D档"
            else -> "未知($rawMode)"
        }

        private val frame = Regex("""GEAR ([0-9]+) (-1|0|1|true|false) (-?[0-9]+|true|false|\?)""")

        /** 解析 ADB 档位探针（[BydGearProbeMain]）的一行输出：`GEAR <时刻> <-1|0|1|true|false> <原始值>`。 */
        fun parse(line: String): ParkingReading? {
            val fields = frame.matchEntire(line)?.groupValues ?: return null
            val at = fields[1].toLongOrNull() ?: return null
            val gear = when (fields[2]) {
                "-1" -> Gear.UNKNOWN
                "0", "false" -> Gear.DRIVE
                "1", "true" -> Gear.PARK
                else -> return null
            }
            return ParkingReading(at, gear, fields[3])
        }
    }
}

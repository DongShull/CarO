package org.caro.receiver.vehicle.api

import java.util.Locale

/**
 * 车型分类标签（主板 / 硬件 / 型号归类）：同型号车归类相同，只用于上报目录、日志头与排障分类，
 * **绝不参与身份码哈希**。车型层拿不到的分类字段如实留空/unknown，不编造。
 */
data class VehicleClassInfo(
    val board: String = UNKNOWN,
    val hardware: String = UNKNOWN,
    val model: String = UNKNOWN,
) {
    /** 日志与上报头里展示的归类串：主板/硬件/型号。 */
    val summary: String get() = "$board/$hardware/$model"

    companion object {
        const val UNKNOWN = "unknown"

        /** 由原始主板 / 硬件 / 型号字段规范化成稳定的车型归类标签（小写、空白折叠、只留安全字符）。 */
        fun of(board: String?, hardware: String?, model: String?): VehicleClassInfo = VehicleClassInfo(
            board = normalize(board),
            hardware = normalize(hardware),
            model = normalize(model),
        )

        internal fun normalize(raw: String?): String {
            val cleaned = raw.orEmpty()
                .trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("\\s+"), "-")
                .replace(Regex("[^a-z0-9._-]+"), "-")
                .trim('-')
                .take(48)
            return cleaned.ifBlank { UNKNOWN }
        }
    }
}

/**
 * 车型层向底座提供的身份分类标签接口：
 * - [vehicleId]：车型标识（上报目录/日志头标签，例如 `byd-dilink3`、`generic`）；
 * - [classInfo]：车型分类（主板/硬件/型号归类，同型号同类）。
 *
 * 铁律：本接口只提供分类标签，**不提供身份原料、不参与身份码哈希**；任何车型/未知设备装上 CarO
 * 都有完整身份码，车型层缺失或识别错误只影响分类标签落 `generic`。
 */
interface VehicleIdentityProvider {
    /** 车型标识（安全的小写标识；缺失/非法时底座会退回 `generic`）。 */
    val vehicleId: String

    /** 当前车机的车型分类标签。 */
    fun classInfo(): VehicleClassInfo

    companion object {
        const val GENERIC_VEHICLE_ID = "generic"

        /** 上报目录/文件名里使用的车型标识规范化：只允许小写字母、数字、下划线、点、短横线，空则 generic。 */
        fun sanitizeVehicleId(raw: String?): String {
            val cleaned = raw.orEmpty()
                .trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9._-]+"), "-")
                .trim('-')
                .take(48)
            return cleaned.ifBlank { GENERIC_VEHICLE_ID }
        }
    }
}

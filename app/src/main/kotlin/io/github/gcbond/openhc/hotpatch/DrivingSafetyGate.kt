package io.github.gcbond.openhc.hotpatch

import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.wireless.WirelessPhase

/**
 * 车机行车安全与投屏更新互斥门控（对应方案 §8 更新互斥 + §9 行车安全策略）：
 * - 存在任何正在运行的 HiCar / CarPlay / 扩展投屏会话时，禁止切槽重启，仅允许后台下载进非活动槽并等待下次冷启动生效；
 * - 尝试探测车机挡位/行车状态（兼容比亚迪 DiLink 等常见系统属性），确认行驶中（非 P 挡）时禁止主动弹出更新打扰弹窗。
 */
internal object DrivingSafetyGate {

    data class SafetySnapshot(
        val projectionActive: Boolean,
        val drivingDetected: Boolean,
        val gearLabel: String,
    ) {
        /** 是否允许主动弹出更新提示或立即切槽重启。 */
        val canPromptOrActivateNow: Boolean get() = !projectionActive && !drivingDetected
    }

    fun inspect(app: OpenHcApp): SafetySnapshot {
        val wiredActive = app.connectionIfCreated?.state?.value?.phase?.let { it != Phase.IDLE } == true
        val wirelessActive = app.wirelessIfCreated?.state?.value?.phase?.let { it != WirelessPhase.IDLE } == true
        val extActive = app.projectionRegistryIfCreated?.extensions?.value?.any { it.state.isActive } == true
        val projectionActive = wiredActive || wirelessActive || extActive
        val (driving, gearLabel) = probeGearState()
        return SafetySnapshot(
            projectionActive = projectionActive,
            drivingDetected = driving,
            gearLabel = gearLabel,
        )
    }

    /**
     * 安全只读探测常见车机挡位属性（未暴露该属性的车机默认按驻车可操作处理，绝不崩溃或阻塞）。
     */
    private fun probeGearState(): Pair<Boolean, String> {
        val props = listOf("persist.sys.byd.gear", "sys.car.gear", "vendor.car.gear")
        for (key in props) {
            val value = readSystemProperty(key)?.trim()?.uppercase() ?: continue
            if (value.isEmpty()) continue
            return when (value) {
                "P", "PARK", "0", "4" -> false to "P 挡驻车"
                "D", "DRIVE", "R", "REVERSE", "S", "SPORT" -> true to "行驶中（$value 挡）"
                else -> false to "挡位 $value"
            }
        }
        return false to "未上报挡位（按驻车允许手动操作）"
    }

    private fun readSystemProperty(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String)?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

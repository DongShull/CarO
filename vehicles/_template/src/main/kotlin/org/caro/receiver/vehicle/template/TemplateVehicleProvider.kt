package org.caro.receiver.vehicle.template

import org.caro.receiver.vehicle.api.Vehicle
import org.caro.receiver.vehicle.api.VehicleFingerprint
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleProvider

/**
 * 新车型适配入口模板（未编入构建，仅作接入示例）。
 *
 * 实现要点：
 * - 指纹规则只读 [VehicleFingerprint]（厂商/品牌/型号/产品名 + 可解析的车型私有入口动作）；
 * - 八组能力按需实现，拿不到就返回 null，不拿别的值顶替；
 * - 日志统一走 [VehicleHost.log]（tag 与既有日志字段保持稳定，不打印密钥/个人信息）；
 * - ADB 通道走 [VehicleHost.adb]，不自带钥匙；设置键名与偏好文件名沿用存量值，只搬访问层。
 */
internal object TemplateVehicleProvider : VehicleProvider {
    override val id: String = "template"

    override val displayName: String = "新车型模板"

    override val detectionEntryActions: Set<String> = emptySet()

    override fun matches(fingerprint: VehicleFingerprint): Boolean =
        fingerprint.containsKeyword("template")

    override fun create(host: VehicleHost): Vehicle = TemplateVehicle(host)
}

private class TemplateVehicle(private val host: VehicleHost) : Vehicle {
    override val identity = object : org.caro.receiver.vehicle.api.VehicleIdentity {
        override val id: String = TemplateVehicleProvider.id
        override val displayName: String = TemplateVehicleProvider.displayName
        override val detected: Boolean = true
        override fun defaultOf(setting: org.caro.receiver.vehicle.api.VehicleSetting): Boolean? = null
    }

    // 八组能力：没有实现的保持 null（底座按不支持处理，绝不伪造成功）。
    override val display: org.caro.receiver.vehicle.api.VehicleDisplay? = null
    override val wheelKeys: org.caro.receiver.vehicle.api.VehicleWheelKeys? = null
    override val accessibility: org.caro.receiver.vehicle.api.AccessibilityKeepAlive? = null
    override val signals: org.caro.receiver.vehicle.api.VehicleSignals? = null
    override val outputs: org.caro.receiver.vehicle.api.VehicleOutputs? = null
    override val lifecycle: org.caro.receiver.vehicle.api.VehicleLifecycle? = null
    override val network: org.caro.receiver.vehicle.api.VehicleNetwork? = null
}

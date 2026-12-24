package org.caro.receiver.vehicle.api

/** 通用安卓的身份：不认车型，对所有车型设置都没有默认值。 */
object GenericVehicleIdentity : VehicleIdentity {
    override val id: String = GENERIC_VEHICLE_ID

    override val displayName: String = "通用安卓"

    override val detected: Boolean = true

    override fun defaultOf(setting: VehicleSetting): Boolean? = null
}

/**
 * 通用安卓兜底：原生安卓车机上没有任何车型适配时的实例。
 *
 * 八组能力里除了身份全部如实标缺（`null`）：不读车辆信号、不写仪表、不屏蔽来电浮窗、不动别的应用，
 * 也不内置任何厂商键码。底座看到 `null` 就按「不支持」处理并写日志，绝不拿默认值伪造成功。
 */
object GenericVehicle : Vehicle {
    override val identity: VehicleIdentity = GenericVehicleIdentity

    override val display: VehicleDisplay? = null

    override val wheelKeys: VehicleWheelKeys? = null

    override val accessibility: AccessibilityKeepAlive? = null

    override val signals: VehicleSignals? = null

    override val outputs: VehicleOutputs? = null

    override val lifecycle: VehicleLifecycle? = null

    override val network: VehicleNetwork? = null

    override fun toString(): String = "GenericVehicle"
}

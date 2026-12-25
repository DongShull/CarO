package org.caro.receiver.platform.vehicleui

/** 通用协议能力可用性（由宿主能力上报桥使用，枚举名与协议侧注册表保持一致）。 */
enum class CapabilityAvailability {
    AVAILABLE,
    WAITING,
    MISSING_VEHICLE_SIGNAL,
    MISSING_BACKEND,
    PHONE_NOT_OPENED,
    RESERVED,
    UNSUPPORTED_BY_POLICY,
}

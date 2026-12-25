package org.caro.receiver.platform.host

/**
 * 宿主壳向协议/车型宿主模块暴露的通用回调点（由 base/app 的 CaroApp 在启动时注册）。
 * 只传无参动作，不含任何协议/车型专属类型，避免 host 模块反向依赖 base/app。
 */
object HostRuntimeCallbacks {
    @Volatile var onVehicleSwitched: (() -> Unit)? = null
    @Volatile var onBluetoothSilentModeChanged: (() -> Unit)? = null
    @Volatile var isAnyProjectionActive: (() -> Boolean)? = null
    @Volatile var onCallStateChanged: ((Boolean, String) -> Unit)? = null
    @Volatile var addCapabilityPlugListener: (((Int, Boolean) -> Unit) -> Unit)? = null
    @Volatile var removeCapabilityPlugListener: (((Int, Boolean) -> Unit) -> Unit)? = null
    @Volatile var isCapabilityPlugged: ((Int) -> Boolean)? = null
    @Volatile var isVirtualModemProbe: (() -> Boolean)? = null
    @Volatile var updateCapability: ((Int, String, String, String?, String?, String?, String?, String?, String?) -> Unit)? = null
    @Volatile var currentVehicle: ((android.content.Context) -> org.caro.receiver.vehicle.api.Vehicle)? = null
}

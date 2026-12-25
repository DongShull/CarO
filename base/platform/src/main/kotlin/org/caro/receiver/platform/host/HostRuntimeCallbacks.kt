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
    @Volatile var syncMirrorOverlay: ((String) -> Unit)? = null
    @Volatile var awaitBluetoothPreProbe: (() -> Unit)? = null
    @Volatile var awaitHotspotPreProbe: (() -> Unit)? = null
    @Volatile var recoverAdbSwitchesIfNeeded: ((String) -> Unit)? = null
    @Volatile var uiVisible: (() -> Boolean)? = null
    @Volatile var scanPause: (() -> Any?)? = null
    @Volatile var scanPauseIfCreated: (() -> Any?)? = null
    @Volatile var carHotspotAuto: (() -> Any?)? = null
    @Volatile var hostHotspotProvisioner: (() -> Any?)? = null
    @Volatile var startConnectionService: ((android.content.Context) -> Boolean)? = null
    @Volatile var startWirelessService: ((android.content.Context) -> Boolean)? = null
    @Volatile var syncBluetoothReceiver: ((android.content.Context, Boolean) -> Unit)? = null
    @Volatile var wheelKeyConnected: (() -> Boolean)? = null
    @Volatile var wheelKeyBindState: ((android.content.Context) -> String)? = null
    @Volatile var bootStartSurfaceIntent: ((android.content.Context) -> android.content.Intent)? = null
    @Volatile var bootStartCanDrawOverlays: ((android.content.Context) -> Boolean)? = null
    @Volatile var bootStartEnabled: ((android.content.Context) -> Boolean)? = null
    @Volatile var accessibilityIntents: ((android.content.Context) -> List<android.content.Intent>)? = null
    @Volatile var wakeStartupPreProbe: ((String) -> Unit)? = null
    @Volatile var prewarmKnownPhone: ((String, String) -> Unit)? = null
    @Volatile var onPhoneBluetooth: ((Boolean, String) -> Unit)? = null
}

package org.caro.receiver.vehicle

import android.content.Context
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleLog
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.wifi.LocalAdbChannel

/**
 * 底座交给车型适配的运行环境：宿主上下文、本机网络 ADB 通道、日志通道、设置变更回调。
 *
 * ADB 钥匙是底座（[org.caro.receiver.wifi.LocalAdbRunner]）的那一把；车型适配经 [LocalAdbChannel] 只拿到
 * 已经握手的连接，不接触密钥。车型联动开关变了时底座在这里把变化同步给各协议（车型侧不认识任何协议）。
 */
internal class CaroVehicleHost(context: Context) : VehicleHost {
    private val app = context.applicationContext

    override val applicationContext: Any get() = app

    override val adb: VehicleAdbChannel by lazy { LocalAdbChannel.shared(app) }

    override val log: VehicleLog = VehicleLog { tag, message -> Log.i(tag, message) }

    override fun onVehicleSettingChanged(setting: VehicleSetting, enabled: Boolean) {
        // 目前需要联动协议的只有「仪表歌名」：协议会话参数与 CarPlay 的同名开关都跟着它走（键名保持原值）。
        if (setting == VehicleSetting.CLUSTER_SONG) {
            (app as? org.caro.receiver.CaroApp)?.projectionRegistryIfCreated
                ?.setExtensionFeatureToggle(
                    "carplay",
                    org.caro.receiver.vehicle.VehicleUi.plugin(app)?.clusterSongToggleKey ?: "vehicle_cluster_song",
                    enabled,
                )
        }
    }
}

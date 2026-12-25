package org.caro.receiver.vehicle

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import org.caro.receiver.CaroApp
import org.caro.receiver.platform.vehicleui.VehicleUiHost
import org.caro.receiver.platform.vehicleui.VehicleUiPlugin
import org.caro.receiver.platform.vehicleui.VehicleUiPlugins

/** 当前车型 UI 插件与宿主环境：底座按当前认到的车型动态加载对应车型贡献，不点名任何车型。 */
internal object VehicleUi {
    fun plugin(context: Context): VehicleUiPlugin? {
        val vehicle = VehicleRuntime.current(context)
        return VehicleUiPlugins.forVehicle(vehicle.identity.id)
    }

    fun pluginFor(vehicleId: String): VehicleUiPlugin? = VehicleUiPlugins.forVehicle(vehicleId)

    fun host(context: Context, vehicle: org.caro.receiver.vehicle.api.Vehicle = VehicleRuntime.current(context)): VehicleUiHost {
        val app = context.applicationContext as? CaroApp
        val base = app ?: context
        return VehicleUiHost(
            context = base,
            vehicle = vehicle,
            isAnyProjectionActive = { app?.hasAnyProjectionActive() == true },
        )
    }
}

/** 组合内观察车型切换（手动改车型后立即重组，设置分类跟着换）。 */
@Composable
internal fun rememberVehicleUiHost(): VehicleUiHost {
    val context = LocalContext.current
    val version by VehicleRuntime.version.collectAsState()
    return remember(version, context) { VehicleUi.host(context) }
}

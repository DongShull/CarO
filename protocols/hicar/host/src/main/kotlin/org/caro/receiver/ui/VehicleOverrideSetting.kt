package org.caro.receiver.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.vehicle.VehicleRuntime

/** 通用设置：手动选择当前车型（既有 vehicle_override 键名不变），选完立即重建车型运行时并切换设置分类。 */
@Composable
internal fun VehicleOverrideSetting() {
    val context = LocalContext.current
    val version by VehicleRuntime.version.collectAsState()
    val options = remember(version) { VehicleRuntime.options() }
    val overrideId = remember(version, context) { AppSettings(context).vehicleOverride }
    val selectedIndex = options.indexOfFirst { it.id == overrideId }.coerceAtLeast(0)
    ChoiceRow(
        title = "车型适配",
        summary = "启动自动识别；识别不对可在这里手动改，设置页会立即跟着切换",
        options = options.map { it.displayName },
        selected = selectedIndex,
    ) { index ->
        val picked = options.getOrNull(index) ?: return@ChoiceRow
        val current = AppSettings(context).vehicleOverride
        if (picked.id != current) {
            org.caro.receiver.platform.log.Log.i(
                "CarO-App",
                "设置变更：车型适配手动改为 ${picked.displayName}（${picked.id.ifEmpty { "auto" }}）",
            )
            VehicleRuntime.setOverride(context, picked.id)
        }
    }
}

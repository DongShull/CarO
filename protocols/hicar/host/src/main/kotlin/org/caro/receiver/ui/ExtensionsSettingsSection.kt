package org.caro.receiver.ui
import org.caro.receiver.vehicle.rememberVehicleUiHost

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.caro.receiver.CaroApp
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.vehicle.VehicleUi
import org.caro.receiver.platform.log.Log
import org.caro.receiver.projection.HiCarProjectionBackend
import org.caro.receiver.settings.AppSettings

/**
 * 设置页「扩展协议」分类：提供启动默认协议选择（华为 HiCar / 已启用的扩展协议），以及每个扩展的
 * 运行时熔断开关、连接模式与凭据状态检查。仅当安装包启用了至少一个扩展模块时显示；构建期切割扩展后彻底消失。
 */
@Composable
internal fun ExtensionsSettingsSection() {
    val context = LocalContext.current
    val appSettings = remember(context) { AppSettings(context) }
    val registry = (context.applicationContext as CaroApp).projectionRegistry
    val snapshots by registry.extensions.collectAsState()
    val enabledList = remember(snapshots) { snapshots.filter { it.enabled } }
    var defaultProtocolId by remember(appSettings, enabledList) {
        val stored = appSettings.defaultProtocolId
        val valid = if (enabledList.any { it.protocol.id == stored }) stored else HiCarProjectionBackend.PROTOCOL.id
        mutableStateOf(valid)
    }

    if (enabledList.isNotEmpty()) {
        val protocolChoices = buildList {
            add(HiCarProjectionBackend.PROTOCOL.id to stringResource(R.string.extensions_protocol_hicar))
            for (ext in enabledList) {
                add(ext.protocol.id to ext.protocol.displayName)
            }
        }
        val selectedIdx = protocolChoices.indexOfFirst { it.first == defaultProtocolId }.coerceAtLeast(0)
        SettingsGroup(stringResource(R.string.extensions_default_group)) {
            ChoiceRow(
                title = stringResource(R.string.extensions_default_protocol_title),
                summary = stringResource(R.string.extensions_default_protocol_summary),
                options = protocolChoices.map { it.second },
                selected = selectedIdx,
            ) { idx ->
                val chosen = protocolChoices.getOrNull(idx)?.first ?: return@ChoiceRow
                defaultProtocolId = chosen
                appSettings.defaultProtocolId = chosen
                Log.i("CarO-App", "设置变更：默认启动协议改为 $chosen")
            }
        }
    }

    for (item in snapshots) {
        val backend = registry.backend(item.protocol.id)
        val modes = backend?.availableModes().orEmpty()
        SettingsGroup(item.protocol.displayName) {
            SwitchRow(
                title = stringResource(R.string.extensions_runtime_switch_title, item.protocol.displayName),
                summary = stringResource(R.string.extensions_runtime_switch_summary),
                description = item.protocol.summary,
                checked = item.enabled,
                note = item.credentialsSummary?.let { summary ->
                    if (item.credentialsReady) {
                        stringResource(R.string.extensions_credentials_ready, summary)
                    } else {
                        stringResource(R.string.extensions_credentials_missing, summary)
                    }
                },
                noteWarn = !item.credentialsReady,
            ) { checked ->
                Log.i("CarO-App", "设置变更：扩展协议 ${item.protocol.displayName} 开关设为 ${if (checked) "开启" else "关闭"}")
                registry.setExtensionEnabled(item.protocol.id, checked)
                if (!checked && appSettings.defaultProtocolId == item.protocol.id) {
                    appSettings.defaultProtocolId = HiCarProjectionBackend.PROTOCOL.id
                    defaultProtocolId = HiCarProjectionBackend.PROTOCOL.id
                }
            }
            if (modes.isNotEmpty()) {
                val selectedIdx = modes.indexOfFirst { it.id == item.selectedModeId }.coerceAtLeast(0)
                ChoiceRow(
                    title = stringResource(R.string.extensions_mode_title),
                    summary = stringResource(R.string.extensions_mode_summary),
                    description = modes.getOrNull(selectedIdx)?.description?.takeIf { it.isNotEmpty() },
                    options = modes.map { it.label },
                    selected = selectedIdx,
                ) { idx ->
                    modes.getOrNull(idx)?.let { mode ->
                        Log.i("CarO-App", "设置变更：${item.protocol.displayName} 连接方式改为 ${mode.label}（${mode.id}）")
                        registry.selectExtensionMode(item.protocol.id, mode.id)
                    }
                }
            }
            if (item.enabled && item.toggles.isNotEmpty()) {
                val generalToggles = item.toggles.filter { it.group != org.caro.receiver.projection.api.ProjectionToggleOption.GROUP_VEHICLE }
                val vehicleToggles = item.toggles.filter { it.group == org.caro.receiver.projection.api.ProjectionToggleOption.GROUP_VEHICLE }
                if (generalToggles.isNotEmpty()) {
                    ExpandableAdvancedSection(
                        title = stringResource(R.string.extensions_general_group_title, item.protocol.displayName),
                        summary = stringResource(R.string.extensions_general_group_summary),
                        defaultExpanded = false,
                    ) {
                        for (toggle in generalToggles) {
                            SwitchRow(
                                title = toggle.title,
                                summary = toggle.summary,
                                description = toggle.description.takeIf { it.isNotEmpty() },
                                checked = toggle.checked,
                                note = toggle.note,
                                noteWarn = toggle.noteWarn,
                            ) { checked ->
                                Log.i("CarO-App", "设置变更：${item.protocol.displayName} 功能「${toggle.title}」设为 ${if (checked) "开启" else "关闭"}")
                                registry.setExtensionFeatureToggle(item.protocol.id, toggle.id, checked)
                            }
                        }
                    }
                }
                if (vehicleToggles.isNotEmpty()) {
                    val host = rememberVehicleUiHost()
                    val group = remember(host) {
                        VehicleUi.pluginFor(host.vehicle.identity.id)?.extensionToggleGroup(host)
                    }
                    ExpandableAdvancedSection(
                        title = group?.title ?: stringResource(R.string.extensions_vehicle_group_title),
                        summary = group?.summary ?: stringResource(R.string.extensions_vehicle_group_summary),
                        defaultExpanded = false,
                    ) {
                        for (toggle in vehicleToggles) {
                            SwitchRow(
                                title = toggle.title,
                                summary = toggle.summary,
                                description = toggle.description.takeIf { it.isNotEmpty() },
                                checked = toggle.checked,
                                note = toggle.note,
                                noteWarn = toggle.noteWarn,
                            ) { checked ->
                                Log.i("CarO-App", "设置变更：${item.protocol.displayName} 功能「${toggle.title}」设为 ${if (checked) "开启" else "关闭"}")
                                registry.setExtensionFeatureToggle(item.protocol.id, toggle.id, checked)
                            }
                        }
                    }
                }
            }
            GroupRow {
                RowNote(stringResource(R.string.extensions_shared_settings_note))
            }
        }
    }
}

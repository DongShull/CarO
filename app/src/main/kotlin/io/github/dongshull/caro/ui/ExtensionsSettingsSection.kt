package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.settings.AppSettings

/**
 * 设置页「扩展协议」分类：提供启动默认协议选择（华为 HiCar / 已启用的扩展协议），以及每个扩展的
 * 运行时熔断开关、连接模式与凭据状态检查。仅当安装包启用了至少一个扩展模块时显示；构建期切割扩展后彻底消失。
 */
@Composable
internal fun ExtensionsSettingsSection() {
    val context = LocalContext.current
    val appSettings = remember(context) { AppSettings(context) }
    val registry = (context.applicationContext as CaroApp).projectionRegistry
    val snapshots by registry.extensions.collectAsStateWithLifecycle()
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
                iconSpec = SettingsItemSpec.EXTENSION_DEFAULT_PROTOCOL,
            ) { idx ->
                val chosen = protocolChoices.getOrNull(idx)?.first ?: return@ChoiceRow
                defaultProtocolId = chosen
                appSettings.defaultProtocolId = chosen
                Log.i("CarO-App", "设置变更：默认启动协议改为 $chosen")
            }
        }
    }

    val dynamicTones = SettingIconTone.entries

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
                iconSpec = SettingsItemSpec.EXTENSION_RUNTIME_SWITCH,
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
                    iconSpec = SettingsItemSpec.EXTENSION_CONNECTION_MODE,
                ) { idx ->
                    modes.getOrNull(idx)?.let { mode ->
                        Log.i("CarO-App", "设置变更：${item.protocol.displayName} 连接方式改为 ${mode.label}（${mode.id}）")
                        registry.selectExtensionMode(item.protocol.id, mode.id)
                    }
                }
            }
            if (item.enabled && item.toggles.isNotEmpty()) {
                val generalToggles = item.toggles.filter { it.group != io.github.dongshull.caro.projection.api.ProjectionToggleOption.GROUP_BYD }
                val bydToggles = item.toggles.filter { it.group == io.github.dongshull.caro.projection.api.ProjectionToggleOption.GROUP_BYD }
                if (generalToggles.isNotEmpty()) {
                    ExpandableAdvancedSection(
                        title = stringResource(R.string.extensions_general_group_title, item.protocol.displayName),
                        summary = stringResource(R.string.extensions_general_group_summary),
                        defaultExpanded = true,
                    ) {
                        generalToggles.forEachIndexed { idx, toggle ->
                            SwitchRow(
                                title = toggle.title,
                                summary = toggle.summary,
                                description = toggle.description.takeIf { it.isNotEmpty() },
                                checked = toggle.checked,
                                note = toggle.note,
                                noteWarn = toggle.noteWarn,
                                iconGlyph = extensionToggleGlyph(item.protocol.id, toggle.id),
                                iconGradient = dynamicTones[idx % dynamicTones.size].gradient(),
                            ) { checked ->
                                Log.i("CarO-App", "设置变更：${item.protocol.displayName} 功能「${toggle.title}」设为 ${if (checked) "开启" else "关闭"}")
                                registry.setExtensionFeatureToggle(item.protocol.id, toggle.id, checked)
                            }
                        }
                    }
                }
                if (bydToggles.isNotEmpty()) {
                    ExpandableAdvancedSection(
                        title = stringResource(R.string.extensions_byd_group_title),
                        summary = stringResource(R.string.extensions_byd_group_summary),
                        defaultExpanded = true,
                    ) {
                        bydToggles.forEachIndexed { idx, toggle ->
                            val offset = generalToggles.size + idx
                            SwitchRow(
                                title = toggle.title,
                                summary = toggle.summary,
                                description = toggle.description.takeIf { it.isNotEmpty() },
                                checked = toggle.checked,
                                note = toggle.note,
                                noteWarn = toggle.noteWarn,
                                iconGlyph = extensionToggleGlyph(item.protocol.id, toggle.id),
                                iconGradient = dynamicTones[offset % dynamicTones.size].gradient(),
                            ) { checked ->
                                Log.i("CarO-App", "设置变更：${item.protocol.displayName} 功能「${toggle.title}」设为 ${if (checked) "开启" else "关闭"}")
                                registry.setExtensionFeatureToggle(item.protocol.id, toggle.id, checked)
                            }
                        }
                    }
                }
            }
            if (LocalSettingsQuery.current.isBlank()) {
                GroupRow {
                    RowNote(stringResource(R.string.extensions_shared_settings_note))
                }
            }
        }
    }
}

private fun extensionToggleGlyph(protocolId: String, toggleId: String) =
    if (protocolId == "carplay") {
        when (toggleId) {
            "smooth_video" -> Glyphs.VideoCadence
            "auto_reconnect" -> Glyphs.ReconnectRadio
            "hevc" -> Glyphs.VideoCodec
            "nav_audio_focus" -> Glyphs.NavigationDucking
            "gps_forwarding" -> Glyphs.GpsForwarding
            "phone_audio_route" -> Glyphs.CallAudioRoute
            "auto_appearance" -> Glyphs.AutomaticAppearance
            "byd_nav_output" -> Glyphs.NavigationHud
            else -> null
        }
    } else {
        null
    }

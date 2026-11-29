package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R

/**
 * 设置页「扩展协议」分类：提供每个已编入扩展的运行时熔断总开关、连接模式选择与凭据状态检查。
 * 仅当安装包启用了至少一个扩展模块时显示；构建期切割扩展后该分类彻底消失。
 */
@Composable
internal fun ExtensionsSettingsSection() {
    val context = LocalContext.current
    val registry = (context.applicationContext as OpenHcApp).projectionRegistry
    val snapshots by registry.extensions.collectAsState()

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
                registry.setExtensionEnabled(item.protocol.id, checked)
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
                    modes.getOrNull(idx)?.let { registry.selectExtensionMode(item.protocol.id, it.id) }
                }
            }
            GroupRow {
                RowNote(stringResource(R.string.extensions_shared_settings_note))
            }
        }
    }
}

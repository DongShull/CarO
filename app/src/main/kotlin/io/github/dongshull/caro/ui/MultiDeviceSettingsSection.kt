package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.multidevice.MultiDeviceLogic
import io.github.dongshull.caro.multidevice.PairedBluetoothCandidate
import io.github.dongshull.caro.multidevice.SavedPhoneProfile
import io.github.dongshull.caro.platform.log.Log

/**
 * 设置页「多手机优先级」分组：
 * 单一车机管理多台华为（HiCar）与苹果（CarPlay）手机的连接优先级、超时降级与实时蓝牙在线状态。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MultiDeviceSettingsSection() {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as? CaroApp } ?: return
    val coordinator = remember(app) { app.multiDevice }
    val state by coordinator.state.collectAsStateWithLifecycle()
    val wiredState by app.connection.state.collectAsStateWithLifecycle()
    val wirelessState by app.wireless.state.collectAsStateWithLifecycle()
    val extensions by app.projectionRegistry.extensions.collectAsStateWithLifecycle()
    val isAnyProjectionActive = wiredState.phase == io.github.dongshull.caro.connection.Phase.PROJECTING ||
        wirelessState.phase == io.github.dongshull.caro.wireless.WirelessPhase.PROJECTING ||
        extensions.any { it.enabled && it.state.isProjecting }
    val hasCarPlay = remember(extensions) {
        extensions.any { it.protocol.id == MultiDeviceLogic.PROTOCOL_CARPLAY && it.enabled }
    }
    var showPicker by remember { mutableStateOf(false) }
    var btCandidates by remember { mutableStateOf<List<PairedBluetoothCandidate>>(emptyList()) }
    var pendingRemoveProfile by remember { mutableStateOf<SavedPhoneProfile?>(null) }

    SettingsGroup(stringResource(R.string.settings_group_multidevice)) {
        SwitchRow(
            title = stringResource(R.string.multidevice_enable_title),
            summary = stringResource(R.string.multidevice_enable_summary),
            description = stringResource(R.string.multidevice_enable_desc),
            checked = state.enabled,
            note = state.statusMessage,
            noteWarn = false,
            iconSpec = SettingsItemSpec.MULTIDEVICE_ENABLE,
        ) { checked ->
            Log.i("CarO-App", "设置变更：多手机优先级自动降级设为 ${if (checked) "开启" else "关闭"}")
            coordinator.setEnabled(checked)
        }

        AdvancedSetting {
            val timeoutOptions = MultiDeviceLogic.ALLOWED_TIMEOUT_SECONDS
            val selectedTimeoutIdx = timeoutOptions.indexOf(state.failoverTimeoutSec).let { if (it >= 0) it else 1 }
            ChoiceRow(
                title = stringResource(R.string.multidevice_timeout_title),
                summary = stringResource(R.string.multidevice_timeout_summary),
                options = timeoutOptions.map { stringResource(R.string.multidevice_timeout_option, it) },
                selected = selectedTimeoutIdx,
                iconSpec = SettingsItemSpec.MULTIDEVICE_TIMEOUT,
            ) { idx ->
                val sec = timeoutOptions[idx]
                Log.i("CarO-App", "设置变更：多手机降级超时改为 ${sec}s")
                coordinator.setFailoverTimeoutSec(sec)
            }

            SwitchRow(
                title = stringResource(R.string.multidevice_prefer_bt_title),
                summary = stringResource(R.string.multidevice_prefer_bt_summary),
                description = stringResource(R.string.multidevice_prefer_bt_desc),
                checked = state.preferConnectedBluetooth,
                iconSpec = SettingsItemSpec.MULTIDEVICE_PREFER_BT,
            ) { checked ->
                coordinator.setPreferConnectedBluetooth(checked)
            }

            SwitchRow(
                title = stringResource(R.string.multidevice_autolearn_title),
                summary = stringResource(R.string.multidevice_autolearn_summary),
                checked = state.autoLearnPhones,
                iconSpec = SettingsItemSpec.MULTIDEVICE_AUTOLEARN,
            ) { checked ->
                coordinator.setAutoLearnPhones(checked)
            }
        }

        if (!settingsMatch(SettingsItemSpec.MULTIDEVICE_LIST, "多手机 已保存的手机 优先级 已配对手机 信任设备")) return@SettingsGroup
        IconGroupRow(iconSpec = SettingsItemSpec.MULTIDEVICE_LIST, spacing = 10.dp) {
            RowTitle(stringResource(R.string.multidevice_list_title))
            if (isAnyProjectionActive) {
                DetailNote(stringResource(R.string.multidevice_projecting_guard), warn = false)
            }
            if (state.profiles.isEmpty()) {
                RowDescription(stringResource(R.string.multidevice_list_empty))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    state.profiles.forEachIndexed { index, profile ->
                        PhonePriorityRow(
                            rank = index,
                            total = state.profiles.size,
                            profile = profile,
                            btOnline = profile.bluetoothAddress in state.connectedBluetoothAddresses,
                            hasCarPlay = hasCarPlay,
                            connectEnabled = !isAnyProjectionActive,
                            onPromoteFirst = { coordinator.promoteProfileToFirst(profile.id) },
                            onMoveUp = { coordinator.moveProfile(profile.id, -1) },
                            onMoveDown = { coordinator.moveProfile(profile.id, +1) },
                            onToggleProtocol = {
                                val nextProto = if (profile.protocolId == MultiDeviceLogic.PROTOCOL_CARPLAY) {
                                    MultiDeviceLogic.PROTOCOL_HICAR
                                } else {
                                    MultiDeviceLogic.PROTOCOL_CARPLAY
                                }
                                coordinator.setProfileProtocol(profile.id, nextProto)
                            },
                            onConnectNow = {
                                if (!isAnyProjectionActive) {
                                    coordinator.connectSpecificProfile(profile.id, forceSwitch = false)
                                }
                            },
                            onRemove = { pendingRemoveProfile = profile },
                        )
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    text = stringResource(R.string.multidevice_add_from_bt),
                    kind = ActionKind.PRIMARY,
                    onClick = {
                        btCandidates = coordinator.listPairedBluetoothCandidates()
                        showPicker = true
                    },
                )
                if (state.profiles.isNotEmpty()) {
                    if (state.isTrying) {
                        ActionButton(
                            text = stringResource(R.string.multidevice_stop_try),
                            kind = ActionKind.DANGER,
                            onClick = { coordinator.cancel("设置页手动取消") },
                        )
                    } else {
                        ActionButton(
                            text = stringResource(R.string.multidevice_try_now),
                            kind = ActionKind.ACTIVE,
                            enabled = !isAnyProjectionActive,
                            onClick = {
                                if (!isAnyProjectionActive) {
                                    coordinator.startPrioritySequence("设置页立即测试")
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    pendingRemoveProfile?.let { target ->
        DialogCard(
            title = stringResource(R.string.multidevice_remove_confirm_title, target.displayName),
            onDismiss = { pendingRemoveProfile = null },
            buttons = {
                ActionButton(
                    text = stringResource(R.string.multidevice_home_cancel),
                    kind = ActionKind.NORMAL,
                    onClick = { pendingRemoveProfile = null },
                )
                ActionButton(
                    text = stringResource(R.string.multidevice_remove_confirm_ok),
                    kind = ActionKind.DANGER,
                    onClick = {
                        coordinator.removeProfile(target.id)
                        pendingRemoveProfile = null
                    },
                )
            },
        ) {
            DialogText(
                text = stringResource(R.string.multidevice_remove_confirm_body),
                color = Palette.Text2,
            )
        }
    }

    if (showPicker) {
        PairedBluetoothPickerDialog(
            candidates = btCandidates,
            existingMacs = state.profiles.map { it.bluetoothAddress }.toSet(),
            hasCarPlay = hasCarPlay,
            onAdd = { candidate, protocolId ->
                coordinator.addOrUpdateProfile(
                    bluetoothAddress = candidate.address,
                    displayName = candidate.name,
                    protocolId = protocolId,
                )
                showPicker = false
            },
            onDismiss = { showPicker = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhonePriorityRow(
    rank: Int,
    total: Int,
    profile: SavedPhoneProfile,
    btOnline: Boolean,
    hasCarPlay: Boolean,
    connectEnabled: Boolean,
    onPromoteFirst: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleProtocol: () -> Unit,
    onConnectNow: () -> Unit,
    onRemove: () -> Unit,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.Raised)
            .border(1.dp, if (rank == 0) Palette.TintBorder else Palette.CardBorder, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Tag(
                text = if (rank == 0) {
                    stringResource(R.string.multidevice_badge_primary)
                } else {
                    stringResource(R.string.multidevice_badge_rank, rank + 1)
                },
                highlight = rank == 0,
            )
            Text(
                text = profile.displayName,
                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (btOnline) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(Palette.Positive),
                    )
                    Text(
                        text = stringResource(R.string.multidevice_bt_online),
                        style = UiType.footer(true),
                        color = Palette.Positive,
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val protoLabel = stringResource(
                if (profile.protocolId == MultiDeviceLogic.PROTOCOL_CARPLAY) R.string.multidevice_proto_carplay else R.string.multidevice_proto_hicar,
            )
            Text(
                text = "$protoLabel · ${MultiDeviceLogic.maskMac(profile.bluetoothAddress)}",
                style = UiType.rowSummary(compact),
                color = Palette.Muted,
                modifier = Modifier.weight(1f),
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ActionButton(
                text = stringResource(R.string.multidevice_action_connect),
                kind = ActionKind.ACTIVE,
                enabled = connectEnabled,
                onClick = onConnectNow,
            )
            if (hasCarPlay) {
                ActionButton(
                    text = stringResource(
                        if (profile.protocolId == MultiDeviceLogic.PROTOCOL_CARPLAY) {
                            R.string.multidevice_action_switch_hicar
                        } else {
                            R.string.multidevice_action_switch_carplay
                        },
                    ),
                    kind = ActionKind.NORMAL,
                    onClick = onToggleProtocol,
                )
            }
            if (rank > 0) {
                ActionButton(
                    text = stringResource(R.string.multidevice_action_promote_first),
                    onClick = onPromoteFirst,
                )
                ActionButton(
                    text = stringResource(R.string.multidevice_action_up),
                    kind = ActionKind.NORMAL,
                    onClick = onMoveUp,
                )
            }
            if (rank < total - 1) {
                ActionButton(
                    text = stringResource(R.string.multidevice_action_down),
                    kind = ActionKind.NORMAL,
                    onClick = onMoveDown,
                )
            }
            ActionButton(
                text = stringResource(R.string.multidevice_action_remove),
                kind = ActionKind.DANGER,
                onClick = onRemove,
            )
        }
    }
}

@Composable
private fun PairedBluetoothPickerDialog(
    candidates: List<PairedBluetoothCandidate>,
    existingMacs: Set<String>,
    hasCarPlay: Boolean,
    onAdd: (PairedBluetoothCandidate, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val compact = LocalCompact.current
    DialogCard(
        title = stringResource(R.string.multidevice_dialog_title),
        onDismiss = onDismiss,
        buttons = {
            ActionButton(
                text = stringResource(R.string.multidevice_action_close),
                kind = ActionKind.NORMAL,
                onClick = onDismiss,
            )
        },
    ) {
        if (candidates.isEmpty()) {
            DialogText(stringResource(R.string.multidevice_dialog_empty), color = Palette.Muted)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (item in candidates) {
                    val alreadyAdded = item.address in existingMacs
                    val shape = RoundedCornerShape(Dimens.RadiusMd)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(Palette.Card)
                            .border(1.dp, Palette.CardBorder, shape)
                            .clickable(enabled = !alreadyAdded) { onAdd(item, item.suggestedProtocolId) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = item.name,
                                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.Medium),
                                color = Palette.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (item.connected) {
                                Tag(stringResource(R.string.multidevice_bt_online), highlight = true)
                            }
                            if (alreadyAdded) {
                                Tag(stringResource(R.string.multidevice_badge_added), highlight = false)
                            }
                        }
                        Text(
                            text = MultiDeviceLogic.maskMac(item.address),
                            style = UiType.footer(true),
                            color = Palette.Muted,
                        )
                        if (!alreadyAdded) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ActionButton(
                                    text = stringResource(R.string.multidevice_action_add_hicar),
                                    kind = if (item.suggestedProtocolId == MultiDeviceLogic.PROTOCOL_HICAR) ActionKind.PRIMARY else ActionKind.NORMAL,
                                    onClick = { onAdd(item, MultiDeviceLogic.PROTOCOL_HICAR) },
                                )
                                if (hasCarPlay) {
                                    ActionButton(
                                        text = stringResource(R.string.multidevice_action_add_carplay),
                                        kind = if (item.suggestedProtocolId == MultiDeviceLogic.PROTOCOL_CARPLAY) ActionKind.PRIMARY else ActionKind.NORMAL,
                                        onClick = { onAdd(item, MultiDeviceLogic.PROTOCOL_CARPLAY) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

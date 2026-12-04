package io.github.gcbond.openhc.ui

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.host.CarOHostLocator
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.SystemIntents
import io.github.gcbond.openhc.host.HotPatchHostBridge
import io.github.gcbond.openhc.host.HotPatchUiState
import io.github.gcbond.openhc.host.formatPatchVersion
import io.github.gcbond.openhc.net.HostNetworkMonitor
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 设置页侧边栏底部「版本与热更补丁检测」卡片：
 * 彻底移除旧版 APK 覆盖安装逻辑，100% 面向 `.hcp`/`.hcd` 模块化热更新补丁包（HiCar / CarPlay 等），
 * 支持国内 Gitee 与 GitHub 双源检测、Ed25519 验签、A/B 槽位一键热更、一键重启生效与回滚。
 */
@Composable
internal fun VersionUpdateCard(
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val host = remember(context) { CarOHostLocator.hostOrNull(context) }
    if (host == null || !host.includeUpdater) {
        OfflineVersionCard(compact = compact, modifier = modifier)
        return
    }
    val hotPatchManager = remember(host) { host.hotPatch }
    val fallbackFlow = remember { MutableStateFlow(HotPatchUiState()) }
    val hotPatchState by (hotPatchManager?.state ?: fallbackFlow).collectAsState()
    var showDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (HostNetworkMonitor.state.value.isConnected && hotPatchState.lastSource == null && !hotPatchState.checking) {
            hotPatchManager?.maybeAutoCheckOnStartup()
        }
    }

    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val highlighted = hotPatchState.updatableCount > 0 || hotPatchState.downloadingModule != null
    val positive = hotPatchState.pendingColdRestart

    val targetBg = when {
        positive -> Palette.TilePositive
        highlighted -> Palette.TileActive
        else -> Palette.CardElevated
    }
    val targetBorder = when {
        positive -> Palette.TilePositiveBorder
        highlighted -> Palette.TileActiveBorder
        else -> Palette.CardBorder
    }
    val bg by animateColorAsState(targetBg, tween(160), label = "ver_card_bg")
    val border by animateColorAsState(targetBorder, tween(160), label = "ver_card_border")

    val (badgeText, badgeFg, badgeBg, subtitleText) = cardPresentation(hotPatchState)

    Column(
        modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.975f)
            .clip(shape)
            .background(bg)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, border, shape)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = { showDialog = true },
            )
            .padding(horizontal = 13.dp, vertical = if (compact) 10.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.update_card_version, CarOHostLocator.hostOrNull(LocalContext.current)?.versionName.orEmpty()),
                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = badgeText,
                style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                color = badgeFg,
                maxLines = 1,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(badgeBg)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = subtitleText,
                style = UiType.footer(true),
                color = if (highlighted || positive) Palette.Text2 else Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                Glyphs.Chevron,
                contentDescription = null,
                tint = Palette.Muted,
                modifier = Modifier.size(14.dp),
            )
        }
        if (hotPatchState.downloadingModule != null) {
            val fraction = (hotPatchState.downloadPercent / 100f).coerceIn(0.05f, 1f)
            val animated by animateFloatAsState(fraction, tween(150), label = "ver_card_prog")
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(Palette.Divider),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(animated)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(Palette.Accent),
                )
            }
        }
        hotPatchState.latestRemoteSummary?.takeIf { it.isNotBlank() }?.let { teaser ->
            Text(
                text = teaser,
                style = UiType.footer(true),
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (showDialog && hotPatchManager != null) {
        PatchUpdateDialog(
            state = hotPatchState,
            manager = hotPatchManager,
            onDismiss = { showDialog = false },
        )
    }
}

private data class CardPresentation(
    val badge: String,
    val badgeFg: Color,
    val badgeBg: Color,
    val subtitle: String,
)

@Composable
private fun cardPresentation(hotPatch: HotPatchUiState): CardPresentation {
    val downloadingMod = hotPatch.downloadingModule
    return when {
        downloadingMod != null -> CardPresentation(
            badge = stringResource(R.string.hotpatch_card_badge_downloading, hotPatch.downloadPercent),
            badgeFg = Palette.Accent,
            badgeBg = Palette.Tint,
            subtitle = stringResource(R.string.hotpatch_card_sub_downloading, downloadingMod, hotPatch.downloadPercent),
        )
        hotPatch.pendingColdRestart -> CardPresentation(
            badge = stringResource(R.string.hotpatch_card_badge_pending),
            badgeFg = Palette.Positive,
            badgeBg = Palette.PositiveBackground,
            subtitle = stringResource(R.string.hotpatch_card_sub_pending),
        )
        hotPatch.updatableCount > 0 -> CardPresentation(
            badge = stringResource(R.string.hotpatch_card_badge_available),
            badgeFg = Palette.OnAccent,
            badgeBg = Palette.Accent,
            subtitle = stringResource(R.string.hotpatch_card_sub_available, hotPatch.updatableCount),
        )
        hotPatch.checking -> CardPresentation(
            badge = stringResource(R.string.update_badge_checking),
            badgeFg = Palette.Accent,
            badgeBg = Palette.Tint,
            subtitle = stringResource(R.string.update_sub_checking),
        )
        hotPatch.noticeWarn && hotPatch.notice != null -> CardPresentation(
            badge = stringResource(R.string.update_badge_failed),
            badgeFg = Palette.Warn,
            badgeBg = Palette.WarnBackground,
            subtitle = stringResource(R.string.update_sub_failed),
        )
        hotPatch.lastSource != null -> CardPresentation(
            badge = stringResource(R.string.update_badge_latest),
            badgeFg = Palette.Positive,
            badgeBg = Palette.PositiveBackground,
            subtitle = stringResource(R.string.hotpatch_card_sub_latest),
        )
        else -> CardPresentation(
            badge = stringResource(R.string.update_badge_idle),
            badgeFg = Palette.Text2,
            badgeBg = Palette.Button,
            subtitle = stringResource(R.string.hotpatch_card_sub_idle),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PatchUpdateDialog(
    state: HotPatchUiState,
    manager: HotPatchHostBridge,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val host = remember(context) { CarOHostLocator.host(context) }
    val releasesUrl = remember(host) { "https://github.com/${host.updateRepo}/releases" }
    val noBrowserMsg = stringResource(R.string.update_no_browser)
    val keyCount = remember(manager) { manager.trustedKeyCount }

    DialogCard(
        title = stringResource(R.string.hotpatch_dialog_title),
        onDismiss = onDismiss,
        dismissOnClickOutside = state.downloadingModule == null,
        buttons = {
            ActionButton(
                text = stringResource(R.string.update_action_github),
                onClick = {
                    if (!SystemIntents.openUrl(context, releasesUrl)) {
                        Toast.makeText(context, noBrowserMsg, Toast.LENGTH_LONG).show()
                    }
                },
            )
            ActionButton(
                text = stringResource(R.string.update_action_close),
                onClick = onDismiss,
            )
            when {
                state.pendingColdRestart -> ActionButton(
                    text = stringResource(R.string.hotpatch_action_restart_now),
                    kind = ActionKind.PRIMARY,
                    enabled = state.downloadingModule == null,
                    onClick = { manager.restartAppNow(context) },
                )
                state.updatableCount > 0 -> ActionButton(
                    text = stringResource(R.string.hotpatch_action_update_all),
                    kind = ActionKind.PRIMARY,
                    enabled = !state.checking && state.downloadingModule == null,
                    onClick = { manager.installAllUpdatable() },
                )
                else -> ActionButton(
                    text = stringResource(
                        if (state.checking) R.string.hotpatch_action_checking else R.string.hotpatch_action_check,
                    ),
                    kind = ActionKind.PRIMARY,
                    enabled = !state.checking && state.downloadingModule == null,
                    onClick = { manager.checkForPatches(silent = false) },
                )
            }
        },
    ) {
        val infoShape = RoundedCornerShape(12.dp)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(infoShape)
                .background(Palette.CardElevated)
                .border(1.dp, Palette.CardBorder, infoShape)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VersionKeyValue(
                label = stringResource(R.string.hotpatch_dialog_shell_label),
                value = "CarO v${host.versionName} (${host.versionCode})",
                compact = compact,
            )
            VersionKeyValue(
                label = stringResource(R.string.hotpatch_dialog_source_label),
                value = state.lastSource ?: stringResource(R.string.hotpatch_dialog_source_pending),
                valueColor = if (state.lastSource != null) Palette.Positive else Palette.Muted,
                compact = compact,
            )
            VersionKeyValue(
                label = stringResource(R.string.hotpatch_dialog_verify_label),
                value = if (keyCount > 0) {
                    stringResource(R.string.hotpatch_dialog_verify_ok, keyCount)
                } else {
                    stringResource(R.string.hotpatch_dialog_verify_missing)
                },
                valueColor = if (keyCount > 0) Palette.Positive else Palette.Warn,
                compact = compact,
            )
        }

        val activeDownloadingMod = state.downloadingModule
        if (activeDownloadingMod != null) {
            Spacer(Modifier.height(10.dp))
            val fraction = (state.downloadPercent / 100f).coerceIn(0.03f, 1f)
            val animated by animateFloatAsState(fraction, tween(150), label = "dialog_patch_prog")
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(Palette.SegmentBackground),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(animated)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(Palette.Accent),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.hotpatch_card_sub_downloading, activeDownloadingMod, state.downloadPercent),
                style = UiType.footer(compact),
                color = Palette.Text2,
            )
        }

        state.watchdogNote?.let { alert ->
            Spacer(Modifier.height(8.dp))
            Text(alert, style = UiType.footer(compact), color = Palette.Warn)
        }
        state.notice?.let { note ->
            Spacer(Modifier.height(8.dp))
            Text(note, style = UiType.footer(compact), color = if (state.noticeWarn) Palette.Warn else Palette.Positive)
        }

        Spacer(Modifier.height(12.dp))
        if (state.modules.isEmpty()) {
            Text(
                text = stringResource(R.string.hotpatch_dialog_empty_hint),
                style = UiType.footer(compact),
                color = Palette.Muted,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (mod in state.modules) {
                    val localVer = if (mod.activeVersion > 0) formatPatchVersion(mod.activeVersion) else stringResource(R.string.hotpatch_version_builtin)
                    val remoteVer = mod.remoteVersion?.let { formatPatchVersion(it) } ?: stringResource(R.string.hotpatch_version_none)
                    val tone = when {
                        mod.disabledByRemote || mod.requiresShellUpgrade -> BadgeTone.WARN
                        mod.canUpdate || mod.pendingVersion != null -> BadgeTone.ACCENT
                        else -> BadgeTone.POSITIVE
                    }
                    val badgeLabel = when {
                        mod.disabledByRemote -> stringResource(R.string.hotpatch_badge_disabled)
                        mod.requiresShellUpgrade -> stringResource(R.string.hotpatch_badge_shell_upgrade)
                        mod.pendingVersion != null -> stringResource(R.string.hotpatch_badge_pending)
                        mod.canUpdate -> stringResource(R.string.hotpatch_badge_updatable)
                        else -> stringResource(R.string.hotpatch_badge_active)
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(infoShape)
                            .background(Palette.CardElevated)
                            .border(1.dp, Palette.CardBorder, infoShape)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = displayModuleName(mod.module),
                                style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
                                color = Palette.Text,
                            )
                            StatusBadge(text = badgeLabel, tone = tone)
                        }
                        Text(
                            text = stringResource(R.string.hotpatch_slot_meta, mod.activeSlotLabel, localVer, remoteVer),
                            style = UiType.footer(compact),
                            color = Palette.Muted,
                        )
                        Text(text = mod.statusText, style = UiType.footer(compact), color = Palette.Text2)
                        if (mod.remoteSummary.isNotBlank()) {
                            Text(text = mod.remoteSummary, style = UiType.footer(compact), color = Palette.Muted)
                        }
                        if (mod.canUpdate || mod.canRollback) {
                            FlowRow(
                                modifier = Modifier.padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (mod.canUpdate) {
                                    ActionButton(
                                        text = stringResource(R.string.hotpatch_action_update),
                                        kind = ActionKind.PRIMARY,
                                        enabled = !state.checking && state.downloadingModule == null,
                                        onClick = { manager.installOrUpdate(mod.module) },
                                    )
                                }
                                if (mod.canRollback) {
                                    ActionButton(
                                        text = stringResource(R.string.hotpatch_action_rollback),
                                        kind = ActionKind.NORMAL,
                                        enabled = !state.checking && state.downloadingModule == null,
                                        onClick = { manager.rollbackModule(mod.module) },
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

private fun displayModuleName(moduleId: String): String = when (moduleId.lowercase()) {
    "ui" -> "CarO 核心界面包（ui）"
    "hicar" -> "华为 HiCar 协议补丁（hicar）"
    "carplay" -> "Apple CarPlay 协议补丁（carplay）"
    "carlink" -> "ICCOA CarLink 协议补丁（carlink）"
    else -> moduleId
}

@Composable
private fun VersionKeyValue(
    label: String,
    value: String,
    compact: Boolean,
    valueColor: Color = Palette.Text,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = UiType.rowSummary(compact), color = Palette.Muted)
        Text(
            value,
            style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OfflineVersionCard(
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.CardElevated)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, Palette.CardBorder, shape)
            .padding(horizontal = 13.dp, vertical = if (compact) 10.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.update_card_version, CarOHostLocator.hostOrNull(LocalContext.current)?.versionName.orEmpty()),
                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.update_badge_offline_build),
                style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Muted,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Palette.SegmentBackground)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        Text(
            text = stringResource(R.string.update_sub_offline_build),
            style = UiType.footer(compact),
            color = Palette.Muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

package io.github.gcbond.openhc.ui

import android.content.ActivityNotFoundException
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.SystemIntents
import io.github.gcbond.openhc.hotpatch.HotPatchManager
import io.github.gcbond.openhc.hotpatch.HotPatchUiState
import io.github.gcbond.openhc.net.HostNetworkMonitor
import io.github.gcbond.openhc.update.AppUpdateLogic
import io.github.gcbond.openhc.update.AppUpdateLogic.DownloadRoute
import io.github.gcbond.openhc.update.AppUpdater
import io.github.gcbond.openhc.update.UpdateState
import java.util.Locale

/**
 * 设置页侧边栏「诊断」下方的版本与更新卡片：
 * 实时展示当前版本、GitHub 检查状态、下载进度，点击展开详情弹窗支持直连优先 + ghfast.top 代理回退下载与覆盖安装。
 */
@Composable
internal fun VersionUpdateCard(
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!BuildConfig.INCLUDE_UPDATER) {
        OfflineVersionCard(compact = compact, modifier = modifier)
        return
    }
    val context = LocalContext.current
    val hotPatchManager = remember(context) { (context.applicationContext as? OpenHcApp)?.hotPatchManager }
    val hotPatchState by (hotPatchManager?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(HotPatchUiState()) }).collectAsState()
    val state by AppUpdater.state.collectAsState()
    var showDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (HostNetworkMonitor.state.value.isConnected) {
            hotPatchManager?.maybeAutoCheckOnStartup()
            AppUpdater.checkIfNeeded()
        }
    }

    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val hotAvailable = hotPatchState.updatableCount > 0
    val hotDownloading = hotPatchState.downloadingModule != null
    val hotPending = hotPatchState.pendingColdRestart
    val highlighted = hotAvailable || hotDownloading || state is UpdateState.Available || state is UpdateState.Downloading
    val positive = hotPending || state is UpdateState.ReadyToInstall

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

    val (badgeText, badgeFg, badgeBg, subtitleText) = cardPresentation(state, hotPatchState)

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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f, fill = false),
            ) {
                Text(
                    text = stringResource(R.string.update_card_version, BuildConfig.VERSION_NAME),
                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
        if (state is UpdateState.Downloading) {
            val dl = state as UpdateState.Downloading
            val fraction = if (dl.totalBytes > 0L) (dl.downloadedBytes.toFloat() / dl.totalBytes.toFloat()).coerceIn(0.03f, 1f) else 0.35f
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
        val teaser = when (state) {
            is UpdateState.Available -> AppUpdateLogic.firstChangeLine((state as UpdateState.Available).release.notes)
            is UpdateState.Downloading -> AppUpdateLogic.firstChangeLine((state as UpdateState.Downloading).release.notes)
            else -> ""
        }
        if (teaser.isNotEmpty()) {
            Text(
                text = teaser,
                style = UiType.footer(true),
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (showDialog) {
        VersionUpdateDialog(
            state = state,
            hotPatchState = hotPatchState,
            hotPatchManager = hotPatchManager,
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
private fun cardPresentation(state: UpdateState, hotPatch: HotPatchUiState): CardPresentation {
    // 优先展示免覆盖安装的在线热更新状态，后续版本默认均走热更新通道。
    if (hotPatch.downloadingModule != null) {
        return CardPresentation(
            badge = stringResource(R.string.hotpatch_card_badge_downloading, hotPatch.downloadPercent),
            badgeFg = Palette.Accent,
            badgeBg = Palette.Tint,
            subtitle = stringResource(R.string.hotpatch_card_sub_downloading, hotPatch.downloadingModule, hotPatch.downloadPercent),
        )
    }
    if (hotPatch.pendingColdRestart) {
        return CardPresentation(
            badge = stringResource(R.string.hotpatch_card_badge_pending),
            badgeFg = Palette.Positive,
            badgeBg = Palette.PositiveBackground,
            subtitle = stringResource(R.string.hotpatch_card_sub_pending),
        )
    }
    if (hotPatch.updatableCount > 0) {
        return CardPresentation(
            badge = stringResource(R.string.hotpatch_card_badge_available),
            badgeFg = Palette.OnAccent,
            badgeBg = Palette.Accent,
            subtitle = stringResource(R.string.hotpatch_card_sub_available, hotPatch.updatableCount),
        )
    }
    return when (state) {
    UpdateState.Idle -> CardPresentation(
        badge = stringResource(R.string.update_badge_idle),
        badgeFg = Palette.Text2,
        badgeBg = Palette.Button,
        subtitle = stringResource(R.string.update_sub_idle),
    )
    UpdateState.Checking -> CardPresentation(
        badge = stringResource(R.string.update_badge_checking),
        badgeFg = Palette.Accent,
        badgeBg = Palette.Tint,
        subtitle = stringResource(R.string.update_sub_checking),
    )
    is UpdateState.UpToDate -> CardPresentation(
        badge = stringResource(R.string.update_badge_latest),
        badgeFg = Palette.Positive,
        badgeBg = Palette.PositiveBackground,
        subtitle = stringResource(R.string.update_sub_latest),
    )
    is UpdateState.Available -> CardPresentation(
        badge = stringResource(R.string.update_badge_available),
        badgeFg = Palette.OnAccent,
        badgeBg = Palette.Accent,
        subtitle = stringResource(R.string.update_sub_available, state.release.versionName),
    )
    is UpdateState.Downloading -> {
        val pct = if (state.totalBytes > 0L) ((state.downloadedBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100) else -1
        CardPresentation(
            badge = if (pct >= 0) stringResource(R.string.update_badge_downloading, pct) else stringResource(R.string.update_badge_downloading_indet),
            badgeFg = Palette.Accent,
            badgeBg = Palette.Tint,
            subtitle = stringResource(
                when (state.route) {
                    DownloadRoute.DIRECT -> R.string.update_sub_downloading_direct
                    DownloadRoute.PROXY -> R.string.update_sub_downloading_proxy
                    DownloadRoute.GITEE -> R.string.update_sub_downloading_gitee
                },
            ),
        )
    }
    is UpdateState.ReadyToInstall -> CardPresentation(
        badge = stringResource(R.string.update_badge_ready),
        badgeFg = Palette.Positive,
        badgeBg = Palette.PositiveBackground,
        subtitle = stringResource(R.string.update_sub_ready, state.release.versionName),
    )
    is UpdateState.Failed -> CardPresentation(
        badge = stringResource(R.string.update_badge_failed),
        badgeFg = Palette.Warn,
        badgeBg = Palette.WarnBackground,
        subtitle = stringResource(R.string.update_sub_failed),
    )
    }
}

@Composable
private fun VersionUpdateDialog(
    state: UpdateState,
    hotPatchState: HotPatchUiState,
    hotPatchManager: HotPatchManager?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    var canInstall by remember(context) { mutableStateOf(AppUpdater.canInstallPackages(context)) }
    val isByd = remember(context) { AppUpdater.isBydHeadUnit(context) }
    val installPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        canInstall = AppUpdater.canInstallPackages(context)
        val ready = AppUpdater.state.value as? UpdateState.ReadyToInstall
        if (canInstall && ready != null) {
            if (!AppUpdater.launchInstaller(context, ready.apkPath)) {
                Toast.makeText(context, context.getString(R.string.update_install_failed), Toast.LENGTH_LONG).show()
            }
        }
    }
    DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canInstall = AppUpdater.canInstallPackages(context)
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    val permOpenFailedMsg = stringResource(R.string.update_perm_open_failed)
    val openUnknownSources: () -> Boolean = {
        val opened = AppUpdater.unknownSourcesIntents(context).any { intent ->
            try {
                installPermLauncher.launch(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        if (!opened) {
            Toast.makeText(context, permOpenFailedMsg, Toast.LENGTH_LONG).show()
        }
        opened
    }

    val releaseUrl = when (state) {
        is UpdateState.Available -> state.release.htmlUrl
        is UpdateState.Downloading -> state.release.htmlUrl
        is UpdateState.ReadyToInstall -> state.release.htmlUrl
        is UpdateState.Failed -> state.release?.htmlUrl ?: AppUpdateLogic.RELEASES_PAGE_URL
        else -> AppUpdateLogic.RELEASES_PAGE_URL
    }
    val noBrowserMsg = stringResource(R.string.update_no_browser)
    val installFailedMsg = stringResource(R.string.update_install_failed)

    DialogCard(
        title = stringResource(R.string.update_dialog_title),
        onDismiss = onDismiss,
        dismissOnClickOutside = state !is UpdateState.Downloading,
        buttons = {
            ActionButton(
                text = stringResource(R.string.update_action_github),
                onClick = {
                    if (!AppUpdater.openReleasesPage(context, releaseUrl)) {
                        Toast.makeText(context, noBrowserMsg, Toast.LENGTH_LONG).show()
                    }
                },
            )
            when {
                hotPatchState.pendingColdRestart && hotPatchManager != null -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_close),
                        onClick = onDismiss,
                    )
                    ActionButton(
                        text = stringResource(R.string.hotpatch_action_restart_now),
                        kind = ActionKind.PRIMARY,
                        onClick = { hotPatchManager.restartAppNow(context) },
                    )
                }
                hotPatchState.updatableCount > 0 && hotPatchState.downloadingModule == null && hotPatchManager != null -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_close),
                        onClick = onDismiss,
                    )
                    ActionButton(
                        text = stringResource(R.string.hotpatch_action_update_all),
                        kind = ActionKind.PRIMARY,
                        onClick = { hotPatchManager.installAllUpdatable() },
                    )
                }
                state is UpdateState.Downloading -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_cancel),
                        kind = ActionKind.DANGER,
                        onClick = { AppUpdater.cancelDownload() },
                    )
                }
                state is UpdateState.Available -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_close),
                        onClick = onDismiss,
                    )
                    ActionButton(
                        text = stringResource(R.string.update_action_download),
                        kind = ActionKind.PRIMARY,
                        onClick = { AppUpdater.download(context, state.release) },
                    )
                }
                state is UpdateState.ReadyToInstall -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_close),
                        onClick = onDismiss,
                    )
                    // 始终直接允许点击「立即覆盖安装」拉起系统安装器（比亚迪 DiLink 虽会拦截 ACTION_MANAGE_UNKNOWN_APP_SOURCES
                    // 提示「多媒体不支持这个操作」，但直接调起 ACTION_VIEW / PackageInstaller 可正常唤起软件安装器）。
                    ActionButton(
                        text = stringResource(
                            if (state.installingViaSession) R.string.update_action_installing else R.string.update_action_install,
                        ),
                        kind = ActionKind.PRIMARY,
                        enabled = !state.installingViaSession,
                        onClick = {
                            if (!AppUpdater.launchInstaller(context, state.apkPath)) {
                                Toast.makeText(context, installFailedMsg, Toast.LENGTH_LONG).show()
                            }
                        },
                    )
                }
                state is UpdateState.Failed -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_close),
                        onClick = onDismiss,
                    )
                    val retryRelease = state.release
                    ActionButton(
                        text = stringResource(if (retryRelease != null) R.string.update_action_download else R.string.update_action_check),
                        kind = ActionKind.PRIMARY,
                        onClick = {
                            if (retryRelease != null) {
                                AppUpdater.download(context, retryRelease)
                            } else {
                                hotPatchManager?.checkForPatches(silent = false)
                                AppUpdater.checkNow()
                            }
                        },
                    )
                }
                else -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_close),
                        onClick = onDismiss,
                    )
                    ActionButton(
                        text = stringResource(R.string.update_action_check),
                        kind = ActionKind.PRIMARY,
                        enabled = state !is UpdateState.Checking && !hotPatchState.checking && hotPatchState.downloadingModule == null,
                        onClick = {
                            hotPatchManager?.checkForPatches(silent = false)
                            AppUpdater.checkNow()
                        },
                    )
                }
            }
        },
    ) {
        // 在线热更新优先提示卡（后续版本默认走免覆盖安装热更，零系统安装器弹窗）
        val infoShape = RoundedCornerShape(12.dp)
        if (hotPatchManager != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(infoShape)
                    .background(if (hotPatchState.updatableCount > 0 || hotPatchState.pendingColdRestart) Palette.TileActive else Palette.CardElevated)
                    .border(
                        1.dp,
                        if (hotPatchState.updatableCount > 0 || hotPatchState.pendingColdRestart) Palette.TileActiveBorder else Palette.CardBorder,
                        infoShape,
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.hotpatch_dialog_section_title),
                        style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                    )
                    if (hotPatchState.downloadingModule != null) {
                        StatusBadge(
                            text = stringResource(R.string.hotpatch_card_badge_downloading, hotPatchState.downloadPercent),
                            tone = BadgeTone.ACCENT,
                        )
                    } else if (hotPatchState.pendingColdRestart) {
                        StatusBadge(
                            text = stringResource(R.string.hotpatch_card_badge_pending),
                            tone = BadgeTone.POSITIVE,
                        )
                    } else if (hotPatchState.updatableCount > 0) {
                        StatusBadge(
                            text = stringResource(R.string.hotpatch_card_badge_available),
                            tone = BadgeTone.ACCENT,
                        )
                    }
                }
                val hotText = when {
                    hotPatchState.pendingColdRestart -> stringResource(R.string.hotpatch_dialog_section_pending)
                    hotPatchState.updatableCount > 0 -> stringResource(R.string.hotpatch_dialog_section_available, hotPatchState.updatableCount)
                    else -> stringResource(R.string.hotpatch_dialog_section_ready)
                }
                Text(hotText, style = UiType.footer(compact), color = Palette.Text2)
                hotPatchState.latestRemoteSummary?.let { summary ->
                    Text(summary, style = UiType.footer(compact), color = Palette.Accent)
                }
                hotPatchState.notice?.let { note ->
                    Text(note, style = UiType.footer(compact), color = if (hotPatchState.noticeWarn) Palette.Warn else Palette.Positive)
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // 版本对比面板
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
                label = stringResource(R.string.update_dialog_current),
                value = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                compact = compact,
            )
            val latestValue = when (state) {
                UpdateState.Idle -> "—"
                UpdateState.Checking -> stringResource(R.string.update_badge_checking)
                is UpdateState.UpToDate -> "v${state.latestVersion} · ${stringResource(R.string.update_badge_latest)}"
                is UpdateState.Available -> "v${state.release.versionName}"
                is UpdateState.Downloading -> "v${state.release.versionName}"
                is UpdateState.ReadyToInstall -> "v${state.release.versionName}"
                is UpdateState.Failed -> state.release?.let { "v${it.versionName}" } ?: "—"
            }
            val latestColor = when (state) {
                is UpdateState.UpToDate, is UpdateState.ReadyToInstall -> Palette.Positive
                is UpdateState.Available, is UpdateState.Downloading -> Palette.Accent
                is UpdateState.Failed -> Palette.Warn
                else -> Palette.Text
            }
            VersionKeyValue(
                label = stringResource(R.string.update_dialog_latest),
                value = latestValue,
                valueColor = latestColor,
                compact = compact,
            )
        }

        // 安装未知应用权限卡片（安卓 8.0+ 常驻可见，下载前即可像悬浮窗一样一键打开系统授权页）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(infoShape)
                    .background(Palette.CardElevated)
                    .border(1.dp, if (canInstall) Palette.CardBorder else Palette.Warn, infoShape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.update_perm_title),
                            style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Text,
                        )
                        StatusBadge(
                            text = stringResource(if (canInstall) R.string.update_perm_badge_ok else R.string.update_perm_badge_missing),
                            tone = if (canInstall) BadgeTone.POSITIVE else BadgeTone.WARN,
                        )
                    }
                    Text(
                        text = stringResource(
                            when {
                                canInstall -> R.string.update_perm_granted_hint
                                isByd -> R.string.update_perm_byd_hint
                                else -> R.string.update_perm_missing_hint
                            },
                        ),
                        style = UiType.footer(compact),
                        color = if (canInstall || isByd) Palette.Muted else Palette.Warn,
                    )
                }
                if (!canInstall) {
                    ActionButton(
                        text = stringResource(if (isByd) R.string.settings_boot_open_app_settings else R.string.update_perm_action),
                        kind = if (isByd) ActionKind.NORMAL else ActionKind.PRIMARY,
                        onClick = { openUnknownSources() },
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 通道策略说明或当前实际通道
        val routeResFor: (DownloadRoute) -> Int = { route ->
            when (route) {
                DownloadRoute.DIRECT -> R.string.update_dialog_route_direct
                DownloadRoute.PROXY -> R.string.update_dialog_route_proxy
                DownloadRoute.GITEE -> R.string.update_dialog_route_gitee
            }
        }
        val routeLine = when (state) {
            is UpdateState.Downloading -> stringResource(routeResFor(state.route))
            is UpdateState.ReadyToInstall -> stringResource(routeResFor(state.route))
            is UpdateState.UpToDate -> stringResource(routeResFor(state.route))
            is UpdateState.Available -> if (state.route == DownloadRoute.GITEE) {
                stringResource(R.string.update_dialog_route_gitee)
            } else {
                stringResource(R.string.update_dialog_route_hint)
            }
            else -> stringResource(R.string.update_dialog_route_hint)
        }
        Text(routeLine, style = UiType.footer(compact), color = Palette.Muted)

        // 下载进度条
        if (state is UpdateState.Downloading) {
            Spacer(Modifier.height(12.dp))
            val fraction = if (state.totalBytes > 0L) (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0.02f, 1f) else 0.35f
            val animated by animateFloatAsState(fraction, tween(150), label = "dialog_prog")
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
            Spacer(Modifier.height(6.dp))
            val progressText = if (state.totalBytes > 0L) {
                val pct = ((state.downloadedBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100)
                "${formatMb(state.downloadedBytes)} / ${formatMb(state.totalBytes)}（$pct%）"
            } else {
                formatMb(state.downloadedBytes)
            }
            Text(progressText, style = UiType.footer(compact), color = Palette.Text2)
        }

        // 就绪校验、安装权限与车机文件管理兜底卡片
        if (state is UpdateState.ReadyToInstall) {
            Spacer(Modifier.height(10.dp))
            if (state.verifiedSha256) {
                Text(stringResource(R.string.update_dialog_verified), style = UiType.footer(compact), color = Palette.Positive)
            }
            val hint = state.installHint
            if (!hint.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = hint,
                    style = UiType.footer(compact),
                    color = if (state.exportedPublicPath != null) Palette.Accent else Palette.Warn,
                )
            }
            Spacer(Modifier.height(10.dp))
            val exportShape = RoundedCornerShape(12.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(exportShape)
                    .background(Palette.CardElevated)
                    .border(1.dp, Palette.CardBorder, exportShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val exportedPath = state.exportedPublicPath
                Text(
                    text = if (exportedPath != null) {
                        stringResource(R.string.update_dialog_exported_path, exportedPath)
                    } else {
                        stringResource(R.string.update_dialog_byd_tip)
                    },
                    style = UiType.footer(compact),
                    color = if (exportedPath != null) Palette.Positive else Palette.Text2,
                    modifier = Modifier.weight(1f),
                )
                if (exportedPath == null) {
                    ActionButton(
                        text = stringResource(R.string.update_action_export_downloads),
                        onClick = { AppUpdater.exportReadyApkToDownloads(context) },
                    )
                } else {
                    ActionButton(
                        text = stringResource(R.string.update_action_open_file_manager),
                        kind = ActionKind.PRIMARY,
                        onClick = {
                            if (!SystemIntents.openFileManager(context)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.update_no_file_manager, exportedPath),
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        },
                    )
                }
            }
        }

        // 错误提示
        if (state is UpdateState.Failed) {
            Spacer(Modifier.height(10.dp))
            Text(state.message, style = UiType.rowSummary(compact), color = Palette.Warn)
        }

        // 本次更新内容：有新版本、下载中、下载完成就绪及下载重试态全程展示，支持滚动阅读。
        val activeRelease = when (state) {
            is UpdateState.Available -> state.release
            is UpdateState.Downloading -> state.release
            is UpdateState.ReadyToInstall -> state.release
            is UpdateState.Failed -> state.release
            else -> null
        }
        if (activeRelease != null) {
            Spacer(Modifier.height(12.dp))
            val notesShape = RoundedCornerShape(12.dp)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(notesShape)
                    .background(Palette.CardElevated)
                    .border(1.dp, Palette.CardBorder, notesShape)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.update_dialog_changelog_title),
                        style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                    )
                    Text(
                        text = "v${activeRelease.versionName}",
                        style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Accent,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Palette.Tint)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                val notesBody = activeRelease.notes.ifBlank {
                    stringResource(R.string.update_dialog_changelog_empty)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = if (compact) 128.dp else 176.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = notesBody,
                        style = UiType.footer(compact),
                        color = Palette.Text2,
                    )
                }
            }
        }
    }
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
                text = stringResource(R.string.update_card_version, BuildConfig.VERSION_NAME),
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

private fun formatMb(bytes: Long): String = String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))

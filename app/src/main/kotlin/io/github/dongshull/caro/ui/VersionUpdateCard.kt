package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.R
import io.github.dongshull.caro.SystemIntents
import io.github.dongshull.caro.net.HostNetworkMonitor
import io.github.dongshull.caro.update.AppUpdateLogic
import io.github.dongshull.caro.update.AppUpdateLogic.DownloadRoute
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.update.UpdateState
import java.util.Locale

/**
 * 设置页「更新」分类专属整页内容（对照原型 v15 大 Logo 版本卡 + 更新说明分组卡 + 渠道说明）：
 * - 顶部大 Logo 版本卡：大号无背景双弧 Logo + 当前版本号 + 实时检查/下载/安装状态 + 品牌蓝渐变主操作按钮；
 * - 下载进度、SHA-256 校验、比亚迪文件管理导出兜底、未知应用安装权限提示全部无缝内嵌，复用 [AppUpdater] 既有逻辑；
 * - 下方「更新说明」分组卡呈现最新/当前版本说明与 Gitee 镜像入口；
 * - 底部标注正式版与预发布版渠道隔离说明（与 `AppUpdater.performCheck` 严格一致）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VersionUpdatePage(
    modifier: Modifier = Modifier,
    stateOverride: UpdateState? = null,
) {
    val context = LocalContext.current
    val scale = LocalUiScale.current
    val compact = LocalCompact.current
    val state = stateOverride ?: currentUpdateState()
    val testing by AppUpdater.testingChannel.collectAsStateWithLifecycle()
    val network by HostNetworkMonitor.state.collectAsStateWithLifecycle()
    var canInstall by remember(context) { mutableStateOf(AppUpdater.canInstallPackages(context)) }
    val isByd = remember(context) { AppUpdater.isBydHeadUnit(context) }

    LaunchedEffect(stateOverride, network.isConnected) {
        if (stateOverride == null && BuildConfig.INCLUDE_UPDATER && network.isConnected) {
            AppUpdater.loadChannel(context)
            AppUpdater.checkIfNeeded()
        }
    }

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
    val noBrowserMsg = stringResource(R.string.update_no_browser)
    val installFailedMsg = stringResource(R.string.update_install_failed)
    val openUnknownSources: () -> Unit = {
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
        if (!opened) Toast.makeText(context, permOpenFailedMsg, Toast.LENGTH_LONG).show()
    }

    val channelLabel = stringResource(
        when {
            !BuildConfig.INCLUDE_UPDATER -> R.string.update_hero_channel_offline
            testing -> R.string.update_hero_channel_beta
            else -> R.string.update_hero_channel_release
        },
    )
    val heroSubtitle = if (!BuildConfig.INCLUDE_UPDATER) {
        stringResource(R.string.update_hero_sub_offline, channelLabel)
    } else when (state) {
        UpdateState.Idle -> stringResource(R.string.update_hero_sub_idle, channelLabel)
        UpdateState.Checking -> stringResource(R.string.update_hero_sub_checking, channelLabel)
        is UpdateState.UpToDate -> stringResource(R.string.update_hero_sub_latest, channelLabel)
        is UpdateState.Available -> stringResource(R.string.update_hero_sub_available, channelLabel, state.release.versionName)
        is UpdateState.Downloading -> {
            val pct = if (state.totalBytes > 0L) ((state.downloadedBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100) else -1
            if (pct >= 0) {
                stringResource(R.string.update_hero_sub_downloading, channelLabel, state.release.versionName, pct)
            } else {
                stringResource(R.string.update_hero_sub_downloading_indet, channelLabel, state.release.versionName)
            }
        }
        is UpdateState.ReadyToInstall -> stringResource(R.string.update_hero_sub_ready, channelLabel, state.release.versionName)
        is UpdateState.Failed -> stringResource(R.string.update_hero_sub_failed, channelLabel)
    }

    val logoRes = if (Palette.dark) R.drawable.ic_launcher_symbol_dark else R.drawable.ic_launcher_symbol
    val logoHeight = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 46.dp
        ScreenTier.COMPACT_CAR -> 54.dp
        ScreenTier.STANDARD -> 66.dp
        ScreenTier.LARGE_TABLET -> scale.dp(76f, minDp = 68f, maxDp = 88f)
    }
    val logoWidth = logoHeight * (244f / 280f)
    val cardRadius = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) Dimens.SubCardRadius else Dimens.CardRadius
    val cardShape = RoundedCornerShape(cardRadius)
    val cardPadH = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 16.dp
        ScreenTier.COMPACT_CAR -> 20.dp
        ScreenTier.STANDARD -> 24.dp
        ScreenTier.LARGE_TABLET -> 28.dp
    }
    val cardPadV = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 14.dp
        ScreenTier.COMPACT_CAR -> 18.dp
        ScreenTier.STANDARD -> 22.dp
        ScreenTier.LARGE_TABLET -> 26.dp
    }

    val primaryActionBlock: @Composable () -> Unit = {
        if (BuildConfig.INCLUDE_UPDATER) {
            when (state) {
                is UpdateState.Available -> PillButton(
                    text = stringResource(R.string.update_hero_btn_now),
                    primary = true,
                    onClick = { AppUpdater.download(context, state.release) },
                )
                is UpdateState.Downloading -> PillButton(
                    text = stringResource(R.string.update_action_cancel),
                    primary = false,
                    onClick = { AppUpdater.cancelDownload() },
                )
                is UpdateState.ReadyToInstall -> PillButton(
                    text = stringResource(
                        if (state.installingViaSession) R.string.update_action_installing else R.string.update_action_install,
                    ),
                    primary = true,
                    enabled = !state.installingViaSession,
                    onClick = {
                        if (!AppUpdater.launchInstaller(context, state.apkPath)) {
                            Toast.makeText(context, installFailedMsg, Toast.LENGTH_LONG).show()
                        }
                    },
                )
                is UpdateState.Failed -> {
                    val retryRelease = state.release
                    PillButton(
                        text = stringResource(if (retryRelease != null) R.string.update_hero_btn_now else R.string.update_hero_btn_retry),
                        primary = true,
                        onClick = {
                            if (retryRelease != null) AppUpdater.download(context, retryRelease) else AppUpdater.checkNow()
                        },
                    )
                }
                UpdateState.Checking -> PillButton(
                    text = stringResource(R.string.update_hero_btn_checking),
                    primary = true,
                    enabled = false,
                    onClick = {},
                )
                else -> PillButton(
                    text = stringResource(R.string.update_action_check),
                    primary = true,
                    onClick = { AppUpdater.checkNow() },
                )
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 12.dp else 18.dp),
    ) {
        // 1. 大 Logo 版本卡（对照原型 .update-card）
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .cockpitPanel(
                    shape = cardShape,
                    stateTint = when (state) {
                        is UpdateState.ReadyToInstall -> Palette.TilePositive
                        is UpdateState.Available, is UpdateState.Downloading -> Palette.TileActive
                        else -> Color.Transparent
                    },
                    stateRim = when (state) {
                        is UpdateState.ReadyToInstall -> Palette.TilePositiveBorder
                        is UpdateState.Available, is UpdateState.Downloading -> Palette.TileActiveBorder
                        else -> Color.Transparent
                    },
                )
                .padding(horizontal = cardPadH, vertical = cardPadV),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wideHero = maxWidth >= 460.dp
                if (wideHero) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (scale.tier == ScreenTier.LARGE_TABLET) 22.dp else 18.dp),
                    ) {
                        Image(
                            painter = painterResource(logoRes),
                            contentDescription = null,
                            modifier = Modifier.size(width = logoWidth, height = logoHeight),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.update_hero_title, BuildConfig.VERSION_NAME),
                                    style = UiType.settingsUpdateTitle(scale),
                                    color = Palette.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                HostNetworkBadge(showOffline = true, compactBadge = true)
                            }
                            Text(
                                text = heroSubtitle,
                                style = UiType.settingsPaneSub(scale),
                                color = when (state) {
                                    is UpdateState.Available -> Palette.AccentBright
                                    is UpdateState.ReadyToInstall, is UpdateState.UpToDate -> Palette.Positive
                                    is UpdateState.Failed -> Palette.Warn
                                    else -> Palette.Muted
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        primaryActionBlock()
                    }
                } else {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Image(
                                painter = painterResource(logoRes),
                                contentDescription = null,
                                modifier = Modifier.size(width = logoWidth, height = logoHeight),
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = stringResource(R.string.update_hero_title, BuildConfig.VERSION_NAME),
                                    style = UiType.settingsUpdateTitle(scale),
                                    color = Palette.Text,
                                    maxLines = 1,
                                )
                                Text(
                                    text = heroSubtitle,
                                    style = UiType.settingsRowSub(scale),
                                    color = Palette.Muted,
                                    maxLines = 2,
                                )
                            }
                        }
                        primaryActionBlock()
                    }
                }
            }

            // 下载进度条
            if (state is UpdateState.Downloading) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.totalBytes > 0L) {
                        val fraction = (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0.02f, 1f)
                        val animated = uiAnimateFloat(fraction, tween(150), label = "page_dl_prog")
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
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                            color = Palette.Accent,
                            trackColor = Palette.SegmentBackground,
                        )
                    }
                    val routeLabel = stringResource(
                        when (state.route) {
                            DownloadRoute.DIRECT -> R.string.update_dialog_route_direct
                            DownloadRoute.PROXY -> R.string.update_dialog_route_proxy
                            DownloadRoute.GITEE -> R.string.update_dialog_route_gitee
                        },
                    )
                    val progressText = if (state.totalBytes > 0L) {
                        val pct = ((state.downloadedBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100)
                        "${formatMb(state.downloadedBytes)} / ${formatMb(state.totalBytes)}（$pct%）· $routeLabel"
                    } else {
                        "${formatMb(state.downloadedBytes)} · $routeLabel"
                    }
                    Text(progressText, style = UiType.footer(compact), color = Palette.Text2)
                }
            }

            // 已就绪校验 + 车机文件管理兜底
            if (state is UpdateState.ReadyToInstall) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.verifiedSha256) {
                        Text(
                            stringResource(R.string.update_dialog_verified),
                            style = UiType.footer(compact),
                            color = Palette.Positive,
                        )
                    }
                    val hint = state.installHint
                    if (!hint.isNullOrBlank()) {
                        Text(
                            text = hint,
                            style = UiType.footer(compact),
                            color = if (state.exportedPublicPath != null) Palette.Accent else Palette.Warn,
                        )
                    }
                    val exportShape = RoundedCornerShape(Dimens.RadiusMd)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(exportShape)
                            .background(Palette.CardElevated)
                            .border(1.dp, Palette.CardBorder, exportShape)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
            }

            // 失败详情
            if (state is UpdateState.Failed) {
                Text(state.message, style = UiType.rowSummary(compact), color = Palette.Warn)
            }

            // Android 8.0+ 非比亚迪未知应用安装权限缺失提醒
            if (BuildConfig.INCLUDE_UPDATER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isByd && !canInstall) {
                val permShape = RoundedCornerShape(Dimens.RadiusMd)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(permShape)
                        .background(Palette.WarnBackground)
                        .border(1.dp, Palette.WarnBorder, permShape)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.update_perm_title),
                            style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Warn,
                        )
                        Text(
                            text = stringResource(R.string.update_perm_missing_hint),
                            style = UiType.footer(compact),
                            color = Palette.Text2,
                        )
                    }
                    ActionButton(
                        text = stringResource(R.string.update_perm_action),
                        kind = ActionKind.PRIMARY,
                        onClick = openUnknownSources,
                    )
                }
            }
        }

        // 2. 下方「更新说明」分组卡（对照原型 <h3>更新说明</h3> + .group）
        val activeRelease = when (state) {
            is UpdateState.Available -> state.release
            is UpdateState.Downloading -> state.release
            is UpdateState.ReadyToInstall -> state.release
            is UpdateState.Failed -> state.release
            else -> null
        }
        SettingsGroup(stringResource(R.string.settings_group_release_notes)) {
            GroupRow(spacing = 8.dp) {
                if (activeRelease != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RowTitle(activeRelease.versionName, Modifier.weight(1f, fill = false))
                        StatusBadge("v${activeRelease.versionName}", BadgeTone.ACCENT)
                    }
                    Text(
                        text = activeRelease.notes.ifBlank { stringResource(R.string.update_dialog_changelog_empty) },
                        style = UiType.settingsRowSub(scale),
                        color = Palette.Text2,
                    )
                } else {
                    RowTitle(stringResource(R.string.update_notes_current_title, BuildConfig.VERSION_NAME))
                    Text(
                        text = when {
                            !BuildConfig.INCLUDE_UPDATER -> stringResource(R.string.update_sub_offline_build)
                            state is UpdateState.UpToDate -> stringResource(R.string.update_notes_latest_body, BuildConfig.VERSION_CODE)
                            else -> stringResource(R.string.update_notes_idle_body)
                        },
                        style = UiType.settingsRowSub(scale),
                        color = Palette.Text2,
                    )
                }
                if (BuildConfig.INCLUDE_UPDATER) {
                    val routeLine = when (state) {
                        is UpdateState.Downloading -> stringResource(routeLabelRes(state.route))
                        is UpdateState.ReadyToInstall -> stringResource(routeLabelRes(state.route))
                        is UpdateState.UpToDate -> stringResource(routeLabelRes(state.route))
                        is UpdateState.Available -> if (state.route == DownloadRoute.GITEE) {
                            stringResource(R.string.update_dialog_route_gitee)
                        } else {
                            stringResource(R.string.update_dialog_route_hint)
                        }
                        else -> stringResource(R.string.update_dialog_route_hint)
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = routeLine,
                            style = UiType.footer(compact),
                            color = Palette.Faint,
                            modifier = Modifier.weight(1f),
                        )
                        ActionButton(
                            text = stringResource(R.string.update_action_gitee),
                            onClick = {
                                if (!AppUpdater.openReleasesPage(context)) {
                                    Toast.makeText(context, noBrowserMsg, Toast.LENGTH_LONG).show()
                                }
                            },
                        )
                    }
                }
            }
        }

        // 3. 底部渠道承诺说明（与 AppUpdater.kt 正式版/测试共存版通道规则 100% 一致）
        Text(
            text = stringResource(
                when {
                    !BuildConfig.INCLUDE_UPDATER -> R.string.update_channel_policy_offline
                    testing -> R.string.update_channel_policy_beta
                    else -> R.string.update_channel_policy_release
                },
            ),
            style = UiType.aux(scale),
            color = Palette.Faint,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
    }
}

private fun routeLabelRes(route: DownloadRoute): Int = when (route) {
    DownloadRoute.DIRECT -> R.string.update_dialog_route_direct
    DownloadRoute.PROXY -> R.string.update_dialog_route_proxy
    DownloadRoute.GITEE -> R.string.update_dialog_route_gitee
}

private fun formatMb(bytes: Long): String = String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))

internal val LocalUpdateState = androidx.compose.runtime.compositionLocalOf<UpdateState?> { null }

@Composable
internal fun currentUpdateState(): UpdateState =
    LocalUpdateState.current ?: AppUpdater.state.collectAsStateWithLifecycle().value

@Composable
internal fun SettingsUpdateCard(
    state: UpdateState,
    statusRes: Int,
    hasUpdate: Boolean,
    onOpen: () -> Unit,
) {
    CardBox(Modifier.fillMaxWidth(), contentPadding = 10.dp) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("v${BuildConfig.VERSION_NAME}", color = Palette.Text, style = UiType.rowTitle(true))
            HostNetworkBadge(showOffline = true, compactBadge = true)
        }
        ActionButton(
            text = stringResource(statusRes),
            modifier = Modifier.fillMaxWidth(),
            kind = if (hasUpdate) ActionKind.PRIMARY else ActionKind.NORMAL,
            onClick = onOpen,
        )
        UpdateChannelButtons(state)
    }
}

@Composable
internal fun UpdateChannelButtons(state: UpdateState) {
    if (!BuildConfig.INCLUDE_UPDATER) return
    val context = LocalContext.current
    val testing by AppUpdater.testingChannel.collectAsStateWithLifecycle()
    val busy = state is UpdateState.Checking || state is UpdateState.Downloading ||
        state is UpdateState.ReadyToInstall && state.installingViaSession
    LaunchedEffect(context) { AppUpdater.loadChannel(context) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(false to R.string.update_channel_stable, true to R.string.update_channel_testing).forEach { (isTesting, label) ->
            ActionButton(
                text = stringResource(label),
                modifier = Modifier.weight(1f),
                enabled = !busy,
                kind = if (testing == isTesting) ActionKind.ACTIVE else ActionKind.NORMAL,
                onClick = { AppUpdater.selectChannel(context, isTesting) },
            )
        }
    }
}

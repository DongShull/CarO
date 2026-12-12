package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
 * - 下方「更新说明」分组卡呈现最新/当前版本说明与 GitHub 发布页入口；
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
    val liveState by AppUpdater.state.collectAsState()
    val state = stateOverride ?: liveState
    val network by HostNetworkMonitor.state.collectAsState()
    var canInstall by remember(context) { mutableStateOf(AppUpdater.canInstallPackages(context)) }
    val isByd = remember(context) { AppUpdater.isBydHeadUnit(context) }

    LaunchedEffect(stateOverride) {
        if (stateOverride == null && BuildConfig.INCLUDE_UPDATER && network.isConnected) {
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
            BuildConfig.BETA_COEXIST -> R.string.update_hero_channel_beta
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
                .cockpitGlass(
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
                        val animated by animateFloatAsState(fraction, tween(150), label = "page_dl_prog")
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
        val releaseUrl = activeRelease?.htmlUrl ?: AppUpdateLogic.RELEASES_PAGE_URL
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
                            text = stringResource(R.string.update_action_github),
                            onClick = {
                                if (!AppUpdater.openReleasesPage(context, releaseUrl)) {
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
                    BuildConfig.BETA_COEXIST -> R.string.update_channel_policy_beta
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

/**
 * 设置侧边栏与窄屏「版本更新」页共用的卡片：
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
    val state by AppUpdater.state.collectAsState()
    var showDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (HostNetworkMonitor.state.value.isConnected) {
            AppUpdater.checkIfNeeded()
        }
    }

    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val highlighted = state is UpdateState.Available || state is UpdateState.Downloading
    val positive = state is UpdateState.ReadyToInstall

    val targetBg = when {
        positive -> Palette.TilePositive
        highlighted -> Palette.TileActive
        else -> Color.Transparent
    }
    val targetBorder = when {
        positive -> Palette.TilePositiveBorder
        highlighted -> Palette.TileActiveBorder
        else -> Color.Transparent
    }
    val bg by animateColorAsState(targetBg, tween(160), label = "ver_card_bg")
    val border by animateColorAsState(targetBorder, tween(160), label = "ver_card_border")

    val (badgeText, badgeFg, badgeBg, subtitleText) = cardPresentation(state)

    Column(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .pressScale(interactionSource, pressedScale = 0.975f)
            .cockpitGlass(shape, bg, border)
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
        Text(
            text = stringResource(R.string.settings_update_tab),
            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
            color = Palette.Text,
        )
        Text(
            text = stringResource(R.string.update_card_version, BuildConfig.VERSION_NAME),
            style = UiType.rowSummary(compact),
            color = Palette.Text2,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = badgeText,
                style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
                color = badgeFg,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(CircleShape)
                    .background(badgeBg)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            HostNetworkBadge(showOffline = true, compactBadge = true)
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
            if (dl.totalBytes > 0L) {
                val fraction = (dl.downloadedBytes.toFloat() / dl.totalBytes.toFloat()).coerceIn(0.03f, 1f)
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
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp)
                        .height(3.dp)
                        .clip(CircleShape),
                    color = Palette.Accent,
                    trackColor = Palette.Divider,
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
private fun cardPresentation(state: UpdateState): CardPresentation = when (state) {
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

@Composable
private fun VersionUpdateDialog(
    state: UpdateState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val network by HostNetworkMonitor.state.collectAsState()
    var canInstall by remember(context) { mutableStateOf(AppUpdater.canInstallPackages(context)) }
    val isByd = remember(context) { AppUpdater.isBydHeadUnit(context) }
    // U12：在 Idle 态主动点开版本弹窗且车机联网时自动触发一次检查，无需再手动点「检查更新」。
    LaunchedEffect(Unit) {
        if (state is UpdateState.Idle && network.isConnected) {
            AppUpdater.checkNow()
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
        titleTrailing = { HostNetworkBadge(showOffline = true, compactBadge = true) },
        buttons = {
            ActionButton(
                text = stringResource(R.string.update_action_github),
                onClick = {
                    if (!AppUpdater.openReleasesPage(context, releaseUrl)) {
                        Toast.makeText(context, noBrowserMsg, Toast.LENGTH_LONG).show()
                    }
                },
            )
            when (state) {
                is UpdateState.Downloading -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_cancel),
                        kind = ActionKind.DANGER,
                        onClick = { AppUpdater.cancelDownload() },
                    )
                }
                is UpdateState.Available -> {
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
                is UpdateState.ReadyToInstall -> {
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
                is UpdateState.Failed -> {
                    ActionButton(
                        text = stringResource(R.string.update_action_close),
                        onClick = onDismiss,
                    )
                    val retryRelease = state.release
                    ActionButton(
                        text = stringResource(if (retryRelease != null) R.string.update_action_download else R.string.update_action_check),
                        kind = ActionKind.PRIMARY,
                        onClick = {
                            if (retryRelease != null) AppUpdater.download(context, retryRelease) else AppUpdater.checkNow()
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
                        enabled = state !is UpdateState.Checking,
                        onClick = { AppUpdater.checkNow() },
                    )
                }
            }
        },
    ) {
        // 版本对比面板
        val infoShape = RoundedCornerShape(Dimens.RadiusMd)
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

        // 安装未知应用权限卡片（0.3.51 改进 4：仅标准 Android 8.0+ 显示，比亚迪 DiLink 无此系统开关直接隐藏；复用已缓存 isByd 避免下载进度每帧触发 Binder）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isByd) {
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
            if (state.totalBytes > 0L) {
                val fraction = (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0.02f, 1f)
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
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(CircleShape),
                    color = Palette.Accent,
                    trackColor = Palette.SegmentBackground,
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
            val exportShape = RoundedCornerShape(Dimens.RadiusMd)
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
            val notesShape = RoundedCornerShape(Dimens.RadiusMd)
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
                // U12：取消内嵌 verticalScroll，交给外层 DialogCard 统一滚动，避免双滚动容器手势打架。
                Text(
                    text = notesBody,
                    style = UiType.footer(compact),
                    color = Palette.Text2,
                )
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
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = UiType.rowSummary(compact), color = Palette.Muted)
        Text(
            value,
            style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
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
            .cockpitGlass(shape)
            .padding(horizontal = 13.dp, vertical = if (compact) 10.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = stringResource(R.string.update_card_version, BuildConfig.VERSION_NAME),
            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
            color = Palette.Text,
        )
        Text(
            text = stringResource(R.string.update_badge_offline_build),
            style = UiType.rowSummary(compact),
            color = Palette.Text2,
        )
        Text(
            text = stringResource(R.string.update_sub_offline_build),
            style = UiType.footer(compact),
            color = Palette.Muted,
        )
    }
}

private fun formatMb(bytes: Long): String = String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))

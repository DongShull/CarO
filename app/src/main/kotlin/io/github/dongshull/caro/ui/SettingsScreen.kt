package io.github.dongshull.caro.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ScreenSpec
import io.github.dongshull.caro.settings.AppSettings

/** 屏幕宽到这个值进入左右全高分栏设置视图（类似 HarmonyOS / iPadOS 设置页）。 */
private val RAIL_MIN = 720.dp

/** 右侧设置内容的最大可读宽度，避免宽屏上开关与文字拉得过远。 */
private val DETAIL_CONTENT_MAX = 820.dp

/**
 * 设置页：
 * - 宽屏：全高极简左右分栏——左侧整条导航栏（返回 + 标题 + 分类列表 + 版本），中间 1px 细线分隔，
 *   右侧聚焦可读宽度的纯文字大标题、紧凑主题切换与干净分组卡片；
 * - 窄屏：单列顶栏 + 滚动分组列表。
 */
@Composable
internal fun SettingsScreen(
    settings: AppSettings,
    screen: ScreenSpec,
    systemBluetoothAddress: String?,
    onBack: () -> Unit,
    warningSource: @Composable (wiredOnly: Boolean, bootEnabled: Boolean) -> List<HomeWarning>,
) {
    val wireless = rememberWirelessSettingsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = context.applicationContext as CaroApp
    val hasExtensions = remember(context) { app.projectionRegistry.hasExtensions }
    val showBydCategory = remember(context) {
        io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(context) ||
            io.github.dongshull.caro.byd.BydCallPopupController.isDeviceCandidate(context) ||
            io.github.dongshull.caro.byd.BydAppYieldController.isAnyTargetInstalled(context)
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .cockpitBackground()
            .systemBarsPadding(),
    ) {
        val compact = maxHeight < Dimens.CompactHeight
        val rail = maxWidth >= RAIL_MIN
        val narrowBack = maxWidth < 460.dp
        var selected by rememberSaveable { mutableStateOf(SettingsCategory.CONNECTION) }
        var bootEnabled by remember(context) { mutableStateOf(io.github.dongshull.caro.startup.BootStart.isEnabled(context)) }
        var jumpToWarning by remember { mutableIntStateOf(0) }
        val warnings = warningSource(wireless.wiredOnly, bootEnabled)
        val warningBadge: @Composable () -> Unit = {
            SettingsWarningBadge(warnings) { destination ->
                selected = when (destination) {
                    WarningDestination.CONNECTION -> SettingsCategory.CONNECTION
                    WarningDestination.AUTOMATION -> SettingsCategory.AUTOMATION
                    WarningDestination.DIAGNOSTICS -> SettingsCategory.DIAGNOSTICS
                    WarningDestination.EXTENSIONS -> SettingsCategory.EXTENSIONS
                }
                jumpToWarning++
            }
        }
        val detailScroll = rememberScrollState()
        LaunchedEffect(selected, jumpToWarning) {
            detailScroll.scrollTo(0)
        }
        val content: @Composable (SettingsCategory) -> Unit = { category ->
            CategoryContent(category, settings, screen, systemBluetoothAddress, wireless) {
                bootEnabled = io.github.dongshull.caro.startup.BootStart.isEnabled(context)
            }
        }
        CompositionLocalProvider(LocalCompact provides compact) {
            if (rail) {
                Row(Modifier.fillMaxSize()) {
                    SettingsSidebar(
                        selected = selected,
                        onSelect = { selected = it },
                        warningBadge = warningBadge,
                        onBack = onBack,
                        compact = compact,
                        hasExtensions = hasExtensions,
                        showBydCategory = showBydCategory,
                    )
                    if (selected == SettingsCategory.DIAGNOSTICS) {
                        Box(Modifier.weight(1f).fillMaxHeight().padding(16.dp)) {
                            DiagnosticsSettingsSection()
                        }
                    } else BoxWithConstraints(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        val minDetailHeight = maxHeight
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(detailScroll)
                                .padding(
                                    horizontal = if (compact) 26.dp else 36.dp,
                                    vertical = if (compact) 20.dp else 28.dp,
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val verticalPad = if (compact) 40.dp else 56.dp
                            Column(
                                Modifier
                                    .widthIn(max = DETAIL_CONTENT_MAX)
                                    .fillMaxWidth()
                                    .heightIn(min = (minDetailHeight - verticalPad).coerceAtLeast(0.dp)),
                            ) {
                                // ThemeToggle 固定在 AnimatedContent 之外，切分类时不闪烁。
                                DetailHeader(selected, compact)
                                Spacer(Modifier.size(if (compact) 12.dp else 16.dp))
                                SettingsAuthStatusBanner(
                                    wireless = wireless,
                                    onJumpAutomation = { selected = SettingsCategory.AUTOMATION },
                                    modifier = Modifier.padding(bottom = if (compact) 10.dp else 14.dp),
                                )
                                AnimatedContent(
                                    targetState = selected,
                                    modifier = Modifier.fillMaxWidth(),
                                    transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(90)) },
                                    label = "settings_category",
                                ) { category ->
                                    CompositionLocalProvider(LocalGroupTitles provides false) { content(category) }
                                }
                                Spacer(Modifier.weight(1f, fill = true))
                                DetailFooter(compact)
                            }
                        }
                    }
                }
            } else {
                val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = side),
                ) {
                    TopBar(
                        start = {
                            TopBarButton(
                                text = stringResource(R.string.action_back),
                                onClick = onBack,
                                glyph = Glyphs.Back,
                                iconOnly = narrowBack,
                            )
                            PageTitle(stringResource(R.string.settings_title))
                            warningBadge()
                        },
                        end = {
                            ThemeToggle()
                        },
                        modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = if (compact) 10.dp else 14.dp)
                            .horizontalScroll(rememberScrollState())
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (category in SettingsCategory.visibleEntries(hasExtensions, showBydCategory)) {
                            CompactCategoryPill(
                                category = category,
                                selected = category == selected,
                                compact = compact,
                                onClick = { selected = category },
                            )
                        }
                    }
                    if (selected == SettingsCategory.DIAGNOSTICS) {
                        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp)) {
                            DiagnosticsSettingsSection()
                        }
                    } else Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(detailScroll)
                            .padding(top = if (compact) 12.dp else 16.dp, bottom = if (compact) 14.dp else 20.dp),
                        verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
                    ) {
                        SettingsAuthStatusBanner(
                            wireless = wireless,
                            onJumpAutomation = { selected = SettingsCategory.AUTOMATION },
                        )
                        val subtitleText = if (selected == SettingsCategory.CREDITS) {
                            stringResource(selected.subtitle)
                        } else {
                            stringResource(selected.subtitle) + " · " + stringResource(R.string.settings_apply_hint)
                        }
                        Text(
                            text = subtitleText,
                            style = UiType.footer(compact),
                            color = Palette.Muted,
                            modifier = Modifier.padding(horizontal = 2.dp),
                        )
                        AnimatedContent(
                            targetState = selected,
                            modifier = Modifier.fillMaxWidth(),
                            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(90)) },
                            label = "settings_category_narrow",
                        ) { category ->
                            CompositionLocalProvider(LocalGroupTitles provides false) { content(category) }
                        }
                        NarrowVersionFooter()
                    }
                }
            }
        }
    }
}

/** 左侧全高极简导航栏：无外框套娃，右侧一条极淡发丝线与内容区分隔。 */
@Composable
private fun SettingsSidebar(
    selected: SettingsCategory,
    onSelect: (SettingsCategory) -> Unit,
    warningBadge: @Composable () -> Unit,
    onBack: () -> Unit,
    compact: Boolean,
    hasExtensions: Boolean,
    showBydCategory: Boolean,
) {
    val backInteraction = remember { MutableInteractionSource() }
    Column(
        Modifier
            .width(if (compact) 220.dp else 256.dp)
            .fillMaxHeight()
            .background(Palette.RailBackground)
            .drawBehind {
                drawRect(
                    color = Palette.Divider,
                    topLeft = Offset(size.width - 1f, 0f),
                    size = Size(1f, size.height),
                )
            }
            .padding(
                horizontal = if (compact) 12.dp else 16.dp,
                vertical = if (compact) 14.dp else 22.dp,
            ),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 4.dp, bottom = if (compact) 16.dp else 22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier
                    .size(if (compact) 36.dp else 40.dp)
                    .pressScale(backInteraction, pressedScale = 0.94f)
                    .clip(CircleShape)
                    .background(Palette.Button)
                    .dpadFocusRing(CircleShape)
                    .clickable(
                        interactionSource = backInteraction,
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = onBack,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Glyphs.Back,
                    contentDescription = stringResource(R.string.action_back),
                    tint = Palette.ButtonText,
                    modifier = Modifier.size(20.dp),
                )
            }
            PageTitle(stringResource(R.string.settings_title))
            warningBadge()
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (category in SettingsCategory.visibleEntries(hasExtensions, showBydCategory)) {
                NavItem(category, category == selected) { onSelect(category) }
            }
        }

        VersionUpdateCard(
            compact = compact,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

/** 右侧顶部：干净纯文字大标题（平滑切换），右侧固定常驻日夜切换胶囊不闪烁。 */
@Composable
private fun DetailHeader(category: SettingsCategory, compact: Boolean) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        AnimatedContent(
            targetState = category,
            modifier = Modifier.weight(1f),
            transitionSpec = { fadeIn(tween(140)) togetherWith fadeOut(tween(80)) },
            label = "settings_header_title",
        ) { current ->
            Column(Modifier.fillMaxWidth()) {
                Text(
                    stringResource(current.label),
                    style = UiType.title(compact).copy(fontSize = if (compact) 22.sp else 26.sp),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitleText = if (current == SettingsCategory.CREDITS) {
                    stringResource(current.subtitle)
                } else {
                    stringResource(current.subtitle) + " · " + stringResource(R.string.settings_apply_hint)
                }
                Text(
                    subtitleText,
                    style = UiType.rowSummary(compact),
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
        Spacer(Modifier.width(16.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ThemeToggle()
        }
    }
}

/** 设置的分类：按车机高频心智模型重组，比亚迪深度特色功能与自动化策略各自独立成组。 */
private enum class SettingsCategory(val label: Int, val subtitle: Int) {
    CONNECTION(R.string.settings_group_connection, R.string.settings_subtitle_connection),
    AUTOMATION(R.string.settings_group_automation, R.string.settings_subtitle_automation),
    BYD_FEATURES(R.string.settings_group_byd, R.string.settings_subtitle_byd),
    HICAR_SPEC(R.string.settings_group_hicar_spec, R.string.settings_subtitle_hicar_spec),
    KEYS(R.string.settings_media_keys, R.string.settings_subtitle_keys),
    AUDIO(R.string.settings_audio, R.string.settings_subtitle_audio),
    PICTURE(R.string.settings_group_picture, R.string.settings_subtitle_picture),
    EXTENSIONS(R.string.settings_group_extensions, R.string.settings_subtitle_extensions),
    DIAGNOSTICS(R.string.settings_group_diagnostics, R.string.settings_subtitle_diagnostics),
    CREDITS(CreditsPageFeature.labelRes, CreditsPageFeature.subtitleRes),
    ;

    companion object {
        fun visibleEntries(hasExtensions: Boolean, showBydCategory: Boolean): List<SettingsCategory> = values().filter { category ->
            when (category) {
                BYD_FEATURES -> showBydCategory
                EXTENSIONS -> hasExtensions
                CREDITS -> CreditsPageFeature.ENABLED
                else -> true
            }
        }
    }
}

private fun SettingsCategory.glyph(): ImageVector = when (this) {
    SettingsCategory.CONNECTION -> Glyphs.Wifi
    SettingsCategory.AUTOMATION -> Glyphs.AutoLink
    SettingsCategory.BYD_FEATURES -> Glyphs.Gear
    SettingsCategory.HICAR_SPEC -> Glyphs.CarLink
    SettingsCategory.KEYS -> Glyphs.Wheel
    SettingsCategory.AUDIO -> Glyphs.Speaker
    SettingsCategory.PICTURE -> Glyphs.Monitor
    SettingsCategory.EXTENSIONS -> Glyphs.CarLink
    SettingsCategory.DIAGNOSTICS -> Glyphs.Document
    SettingsCategory.CREDITS -> Glyphs.Heart
}

/** 一类设置的内容。 */
@Composable
private fun CategoryContent(
    category: SettingsCategory,
    settings: AppSettings,
    screen: ScreenSpec,
    systemBluetoothAddress: String?,
    wireless: WirelessSettingsState,
    refreshBoot: () -> Unit,
) {
    when (category) {
        SettingsCategory.CONNECTION -> SettingsGroup(stringResource(R.string.settings_group_connection)) {
            PairingRecordsSetting()
            HeadUnitAuthCheckSettingRow()
            WiredOnlySetting(wireless)
            WirelessModeSetting(wireless)
            UsbAutoConnectSettingsSection()
            val context = androidx.compose.ui.platform.LocalContext.current
            GroupRow {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    RowHeader(
                        title = stringResource(R.string.usb_approval_title),
                        help = stringResource(R.string.usb_approval_description),
                        summary = "可选：在系统无障碍中启用，只确认本应用刚请求的 USB 访问",
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    ActionButton(text = "打开 USB 自动确认设置", kind = ActionKind.NORMAL, onClick = {
                        if (!io.github.dongshull.caro.input.CaroWheelKeyService.openAccessibilitySettings(context)) {
                            android.widget.Toast.makeText(context, "请在系统设置中手动打开无障碍", android.widget.Toast.LENGTH_LONG).show()
                        }
                    })
                }
            }
            ConnectionDocuments()
            if (systemBluetoothAddress == null) {
                BluetoothAddressSection(settings, null)
            }
            // 高级折叠区仅保留低频谨慎项；比亚迪深度功能已提级至独立一级分组。
            ExpandableAdvancedSection(
                title = stringResource(R.string.settings_connection_advanced_title),
                summary = stringResource(R.string.settings_connection_advanced_summary),
            ) {
                WiredModeSetting()
                BeaconOptions()
                if (systemBluetoothAddress != null) {
                    BluetoothAddressSection(settings, systemBluetoothAddress)
                }
                RestoreWifiSetting()
            }
            SettingsGroup("HiCar 502 品牌图标与名称") {
                GroupRow {
                    BrandProfileEditor(entryPoint = "设置页连接")
                }
            }
        }
        SettingsCategory.AUTOMATION -> {
            var bootSyncKey by remember { mutableStateOf(0) }
            BootStartSettingsSection(
                autoConnect = (wireless.connectOnBluetooth || wireless.bluetoothSilentMode) && !wireless.wiredOnly,
                bootSyncKey = bootSyncKey,
                onBootEnabledChanged = {
                    wireless.syncBluetoothSilentFromPrefs()
                    refreshBoot()
                },
            ) {
                ConnectOnBluetoothSetting(wireless)
                BluetoothSilentSetting(wireless) {
                    bootSyncKey++
                    refreshBoot()
                }
            }
        }
        SettingsCategory.BYD_FEATURES -> SettingsGroup(stringResource(R.string.settings_group_byd)) {
            BydAdbCheck()
            BydCarSettings()
            BydClusterSongSetting(settings)
            BydLastResult("仪表")
            BydAmapYieldSetting(settings)
            BydLastResult("高德")
            BydCallPopupSetting(settings)
            BydLastResult("来电浮窗")
        }
        SettingsCategory.HICAR_SPEC -> HiCarSpecSettingsSection(settings)
        SettingsCategory.KEYS -> MediaKeySettingsSection()
        SettingsCategory.AUDIO -> AudioSettingsSection()
        SettingsCategory.PICTURE -> PictureSettingsSection(settings, screen)
        SettingsCategory.EXTENSIONS -> ExtensionsSettingsSection()
        SettingsCategory.DIAGNOSTICS -> Unit // 使用有界高度的独立日志视口。
        SettingsCategory.CREDITS -> CreditsPageFeature.Content()
    }
}

/** 导航项：平滑过渡的极简高光胶囊 + 左侧精致指示竖条，带微按压反馈。 */
@Composable
private fun NavItem(category: SettingsCategory, selected: Boolean, onClick: () -> Unit) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(12.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor by animateColorAsState(
        targetValue = if (selected) Palette.NavSelected else Color.Transparent,
        animationSpec = tween(160),
        label = "nav_bg",
    )
    val iconColor by animateColorAsState(
        targetValue = if (selected) Palette.Accent else Palette.Muted,
        animationSpec = tween(160),
        label = "nav_icon",
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) Palette.NavSelectedText else Palette.Text2,
        animationSpec = tween(160),
        label = "nav_text",
    )
    val indicatorHeight by animateDpAsState(
        targetValue = if (selected) 18.dp else 0.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "nav_indicator",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) 46.dp else 50.dp)
            .pressScale(interactionSource, pressedScale = 0.98f)
            .clip(shape)
            .background(bgColor)
            .dpadFocusRing(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(start = 6.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(indicatorHeight)
                .clip(CircleShape)
                .background(Palette.Accent),
        )
        Icon(
            category.glyph(),
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier.size(19.dp),
        )
        Text(
            stringResource(category.label),
            style = UiType.nav(compact).copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 竖屏 / 窄屏顶部分类胶囊标签：与左侧栏同套配色与图标，横滑切换各设置分类。 */
@Composable
private fun CompactCategoryPill(
    category: SettingsCategory,
    selected: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val shape = CircleShape
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor by animateColorAsState(
        targetValue = if (selected) Palette.NavSelected else Palette.Card,
        animationSpec = tween(160),
        label = "pill_bg",
    )
    val iconColor by animateColorAsState(
        targetValue = if (selected) Palette.Accent else Palette.Muted,
        animationSpec = tween(160),
        label = "pill_icon",
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) Palette.NavSelectedText else Palette.Text2,
        animationSpec = tween(160),
        label = "pill_text",
    )
    Row(
        Modifier
            .heightIn(min = if (compact) 36.dp else 40.dp)
            .pressScale(interactionSource, pressedScale = 0.96f)
            .clip(shape)
            .background(bgColor)
            .dpadFocusRing(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = 13.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(
            category.glyph(),
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier.size(16.dp),
        )
        Text(
            stringResource(category.label),
            style = UiType.action(compact).copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            color = textColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun DetailFooter(compact: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (compact) 16.dp else 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(Palette.Divider),
        )
        Spacer(Modifier.height(if (compact) 2.dp else 4.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Image(
                painter = painterResource(caroLogoResource()),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.settings_footer_brand),
                style = UiType.footer(compact).copy(fontWeight = FontWeight.Medium),
                color = Palette.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.settings_footer_license),
                style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Positive,
                maxLines = 1,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Palette.PositiveBackground)
                    .padding(horizontal = 8.dp, vertical = 1.dp),
            )
        }
        Text(
            text = stringResource(R.string.settings_footer_disclaimer),
            style = UiType.footer(true),
            color = Palette.Muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun NarrowVersionFooter() {
    val compact = LocalCompact.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        VersionUpdateCard(compact = compact)
        DetailFooter(compact = true)
    }
}

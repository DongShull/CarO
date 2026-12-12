package io.github.dongshull.caro.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ScreenSpec
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.update.UpdateState

/** 宽屏双栏阈值（覆盖 844×390 / 1024×600 / 1280×720 / 1920×1200 全横屏车机与平板）。 */
private val RAIL_MIN = 640.dp

/** 右侧设置内容的最大可读宽度（大平板适度舒展同时避免控件间距过远）。 */
private val DETAIL_CONTENT_MAX = 1040.dp

/**
 * 设置页（对照原型 v15 六分类双栏重排）：
 * - 左栏：无背景双弧 Logo +「设置」+「CarO · 手机与车机之间的桥」+ 返回钮、常驻「搜索设置」输入框、
 *   固定六分类彩色渐变导航（通用/连接/车辆/维护/日志/更新，选中左指示条+高亮底，更新带红点）、底部简洁版本页脚；
 * - 右栏：分类大标题+说明、语义分组标题+玻璃分组卡片（每行独立彩色渐变图标+标题+说明+右侧控件）、
 *   日志深色终端卡、更新大 Logo 版本卡；输入搜索词时即时跨分类过滤并带空态提示。
 */
@Composable
internal fun SettingsScreen(
    settings: AppSettings,
    screen: ScreenSpec,
    systemBluetoothAddress: String?,
    onBack: () -> Unit,
    protocolMode: String = settings.protocolMode,
    protocolSwitchMessage: String? = null,
    onProtocolModeChange: (String) -> Unit = {},
    initialCategory: SettingsCategory = SettingsCategory.COMMON,
    initialQuery: String = "",
    updateStateOverride: UpdateState? = null,
    previewLogLines: List<String>? = null,
    forceShowBydForPreview: Boolean = false,
) {
    val wireless = rememberWirelessSettingsState()
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp
    val hasExtensions = remember(context) { app?.projectionRegistry?.hasExtensions == true }
    val showBydCategory = remember(context, forceShowBydForPreview) {
        forceShowBydForPreview ||
            AppUpdater.isBydHeadUnit(context) ||
            io.github.dongshull.caro.byd.BydCallPopupController.isDeviceCandidate(context)
    }
    val effectiveUpdateState = updateStateOverride ?: currentUpdateState()
    val showUpdateDot = SettingsUpdateIndicator.hasUpdateDot(BuildConfig.INCLUDE_UPDATER, effectiveUpdateState)
    val updateRailSubRes = SettingsUpdateIndicator.railSubtitleRes(BuildConfig.INCLUDE_UPDATER, effectiveUpdateState)

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .cockpitBackdrop()
            .systemBarsPadding()
            .imePadding(),
    ) {
        val uiScale = UiScale.from(maxWidth.value, maxHeight.value)
        val compact = uiScale.compact
        val rail = maxWidth >= RAIL_MIN
        val narrowBack = maxWidth < 460.dp
        var selected by rememberSaveable(initialCategory) { mutableStateOf(initialCategory) }
        var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery) }
        val trimmedQuery = query.trim()
        val searching = trimmedQuery.isNotEmpty()
        val keyboard = LocalSoftwareKeyboardController.current

        val clearSearch: () -> Unit = {
            query = ""
            keyboard?.hide()
        }
        BackHandler(enabled = searching, onBack = clearSearch)

        val protocolSetting: @Composable () -> Unit = {
            UnifiedProtocolModeSetting(protocolMode, protocolSwitchMessage, onProtocolModeChange)
        }

        val categoryBody: @Composable (SettingsCategory) -> Unit = { category ->
            CompositionLocalProvider(
                LocalSettingsQuery provides trimmedQuery,
                LocalGroupTitles provides true,
            ) {
                if (!searching) {
                    CategoryContent(
                        category = category,
                        settings = settings,
                        screen = screen,
                        systemBluetoothAddress = systemBluetoothAddress,
                        wireless = wireless,
                        hasExtensions = hasExtensions,
                        showBydCategory = showBydCategory,
                        protocolSetting = protocolSetting,
                        updateStateOverride = updateStateOverride,
                    )
                } else {
                    CrossCategorySearchResults(
                        query = trimmedQuery,
                        settings = settings,
                        screen = screen,
                        systemBluetoothAddress = systemBluetoothAddress,
                        wireless = wireless,
                        hasExtensions = hasExtensions,
                        showBydCategory = showBydCategory,
                        protocolSetting = protocolSetting,
                        onClearSearch = clearSearch,
                        onJumpCategory = { target ->
                            clearSearch()
                            selected = target
                        },
                    )
                }
            }
        }

        val categoryScrollStates = remember {
            SettingsCategory.entries.associateWith { ScrollState(0) }
        }
        val searchScrollState = rememberScrollState()
        LaunchedEffect(searching) {
            if (searching) searchScrollState.scrollTo(0)
        }

        CompositionLocalProvider(
            LocalCompact provides compact,
            LocalUiScale provides uiScale,
            LocalAdvancedSettings provides false,
            LocalUpdateState provides effectiveUpdateState,
        ) {
            if (rail) {
                Row(Modifier.fillMaxSize()) {
                    SettingsSidebar(
                        selected = selected,
                        onSelect = {
                            if (searching) clearSearch()
                            selected = it
                        },
                        onBack = { if (searching) clearSearch() else onBack() },
                        query = query,
                        onQueryChange = { query = it },
                        onClearQuery = clearSearch,
                        showUpdateDot = showUpdateDot,
                        updateRailSubRes = updateRailSubRes,
                        maxHeightDp = uiScale.heightDp,
                    )
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val hPad = when (uiScale.tier) {
                            ScreenTier.ULTRA_WIDE_SHORT -> 18.dp
                            ScreenTier.COMPACT_CAR -> 26.dp
                            ScreenTier.STANDARD -> 40.dp
                            ScreenTier.LARGE_TABLET -> uiScale.dp(48f, minDp = 40f, maxDp = 64f)
                        }
                        val topPad = when (uiScale.tier) {
                            ScreenTier.ULTRA_WIDE_SHORT -> 12.dp
                            ScreenTier.COMPACT_CAR -> 18.dp
                            ScreenTier.STANDARD -> 26.dp
                            ScreenTier.LARGE_TABLET -> 34.dp
                        }
                        val headBottom = when (uiScale.tier) {
                            ScreenTier.ULTRA_WIDE_SHORT -> 10.dp
                            ScreenTier.COMPACT_CAR -> 14.dp
                            ScreenTier.STANDARD -> 20.dp
                            ScreenTier.LARGE_TABLET -> 24.dp
                        }

                        // 右栏顶部分类大标题 + 一句说明（搜索态切换为搜索结果标题）
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = hPad, end = hPad, top = topPad, bottom = headBottom),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.widthIn(max = DETAIL_CONTENT_MAX).fillMaxWidth()) {
                                PaneHeader(
                                    category = selected,
                                    searching = searching,
                                    query = trimmedQuery,
                                    onClearSearch = clearSearch,
                                )
                            }
                        }

                        // 右栏主内容（日志分类直接撑满视口；其他分类平滑滚动，每类独立滚动位置）
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                            val minDetailHeight = maxHeight
                            val bottomPad = when (uiScale.tier) {
                                ScreenTier.ULTRA_WIDE_SHORT -> 12.dp
                                ScreenTier.COMPACT_CAR -> 18.dp
                                ScreenTier.STANDARD -> 26.dp
                                ScreenTier.LARGE_TABLET -> 34.dp
                            }
                            val paneAnim = uiAnimationsEnabled()
                            AnimatedContent(
                                targetState = if (searching) null else selected,
                                modifier = Modifier.fillMaxSize(),
                                transitionSpec = {
                                    if (paneAnim) fadeIn(tween(150)) togetherWith fadeOut(tween(90))
                                    else EnterTransition.None togetherWith ExitTransition.None
                                },
                                label = "settings_category_pane",
                            ) { targetCategory ->
                                if (targetCategory == SettingsCategory.LOGS) {
                                    Box(
                                        Modifier
                                            .fillMaxSize()
                                            .padding(start = hPad, end = hPad, bottom = bottomPad),
                                        contentAlignment = Alignment.TopCenter,
                                    ) {
                                        DiagnosticsLogPage(
                                            modifier = Modifier
                                                .widthIn(max = DETAIL_CONTENT_MAX)
                                                .fillMaxSize(),
                                            previewLines = previewLogLines,
                                        )
                                    }
                                    return@AnimatedContent
                                }
                                val paneScroll = if (targetCategory == null) {
                                    searchScrollState
                                } else {
                                    categoryScrollStates.getValue(targetCategory)
                                }
                                Column(
                                    Modifier
                                        .fillMaxSize()
                                        .verticalScroll(paneScroll)
                                        .padding(start = hPad, end = hPad, bottom = bottomPad),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Column(
                                        Modifier
                                            .widthIn(max = DETAIL_CONTENT_MAX)
                                            .fillMaxWidth()
                                            .heightIn(min = (minDetailHeight - bottomPad).coerceAtLeast(0.dp)),
                                    ) {
                                        if (targetCategory == SettingsCategory.CAR) {
                                            SettingsAuthStatusBanner(
                                                wireless = wireless,
                                                onJumpAutomation = { selected = SettingsCategory.COMMON },
                                                modifier = Modifier.padding(bottom = if (compact) 10.dp else 16.dp),
                                            )
                                        }
                                        categoryBody(targetCategory ?: selected)
                                        Spacer(Modifier.weight(1f, fill = true))
                                        if (targetCategory == SettingsCategory.TOOLS) {
                                            DetailFooter(compact)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // 极窄竖屏兜底布局：顶栏 + 搜索框 + 六分类横滑胶囊 + 滚动详情
                val side = Dimens.PageSideNarrow
                val stripState = rememberLazyListState()
                LaunchedEffect(selected) {
                    val idx = SettingsCategory.entries.indexOf(selected)
                    if (idx >= 0) stripState.animateScrollToItem(idx)
                }
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = side),
                ) {
                    TopBar(
                        start = {
                            TopBarButton(
                                text = stringResource(R.string.action_back),
                                onClick = { if (searching) clearSearch() else onBack() },
                                glyph = Glyphs.Back,
                                iconOnly = narrowBack,
                            )
                            PageTitle(stringResource(R.string.settings_title))
                        },
                        end = {},
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    SettingsSearchField(
                        query = query,
                        onQueryChange = { query = it },
                        onClear = clearSearch,
                        onDone = { keyboard?.hide() },
                    )
                    LazyRow(
                        state = stripState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(SettingsCategory.entries, key = { it.name }) { category ->
                            CompactCategoryPill(
                                category = category,
                                selected = !searching && category == selected,
                                showDot = category == SettingsCategory.UPDATE && showUpdateDot,
                                onClick = {
                                    if (searching) clearSearch()
                                    selected = category
                                },
                            )
                        }
                    }
                    val narrowAnim = uiAnimationsEnabled()
                    AnimatedContent(
                        targetState = if (searching) null else selected,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        transitionSpec = {
                            if (narrowAnim) fadeIn(tween(150)) togetherWith fadeOut(tween(90))
                            else EnterTransition.None togetherWith ExitTransition.None
                        },
                        label = "settings_category_narrow",
                    ) { targetCategory ->
                        if (targetCategory == SettingsCategory.LOGS) {
                            DiagnosticsLogPage(
                                modifier = Modifier.fillMaxSize().padding(vertical = 10.dp),
                                previewLines = previewLogLines,
                            )
                            return@AnimatedContent
                        }
                        val paneScroll = if (targetCategory == null) {
                            searchScrollState
                        } else {
                            categoryScrollStates.getValue(targetCategory)
                        }
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(paneScroll)
                                .padding(top = 12.dp, bottom = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (targetCategory == SettingsCategory.CAR) {
                                SettingsAuthStatusBanner(
                                    wireless = wireless,
                                    onJumpAutomation = { selected = SettingsCategory.COMMON },
                                )
                            }
                            if (targetCategory != null) {
                                Text(
                                    text = stringResource(targetCategory.paneSubtitleRes),
                                    style = UiType.settingsPaneSub(uiScale),
                                    color = Palette.Muted,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                            }
                            categoryBody(targetCategory ?: selected)
                            if (targetCategory == SettingsCategory.TOOLS) {
                                DetailFooter(compact = true)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 左侧全高导航栏（严格对照原型 v15 `.rail`）：
 * - 顶部：无背景双弧 Logo +「设置」+「CarO · 手机与车机之间的桥」+ 返回圆钮；
 * - 搜索框：常驻可输入过滤「搜索设置」；
 * - 六分类导航（通用/连接/车辆/维护/日志/更新），在 844×390 / 1024×600 / 1280×720 / 1920×1200 全屏均完整可见零裁切；
 * - 底部：版本与开源信息。
 */
@Composable
private fun SettingsSidebar(
    selected: SettingsCategory,
    onSelect: (SettingsCategory) -> Unit,
    onBack: () -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
    showUpdateDot: Boolean,
    updateRailSubRes: Int,
    maxHeightDp: Float,
) {
    val scale = LocalUiScale.current
    val keyboard = LocalSoftwareKeyboardController.current
    val backInteraction = remember { MutableInteractionSource() }
    val ultraShort = scale.tier == ScreenTier.ULTRA_WIDE_SHORT || maxHeightDp < 440f

    val railWidth = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> scale.cqw(27.5f, minDp = 216f, maxDp = 252f)
        ScreenTier.COMPACT_CAR -> scale.cqw(26.5f, minDp = 258f, maxDp = 286f)
        ScreenTier.STANDARD -> scale.cqw(26f, minDp = 310f, maxDp = 344f)
        ScreenTier.LARGE_TABLET -> scale.cqw(24.5f, minDp = 360f, maxDp = 456f)
    }
    val padH = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 10.dp
        ScreenTier.COMPACT_CAR -> 14.dp
        ScreenTier.STANDARD -> 20.dp
        ScreenTier.LARGE_TABLET -> 26.dp
    }
    val padV = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 8.dp
        ScreenTier.COMPACT_CAR -> 14.dp
        ScreenTier.STANDARD -> 22.dp
        ScreenTier.LARGE_TABLET -> 28.dp
    }
    val logoRes = if (Palette.dark) R.drawable.ic_launcher_symbol_dark else R.drawable.ic_launcher_symbol
    val logoH = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 24.dp
        ScreenTier.COMPACT_CAR -> 32.dp
        ScreenTier.STANDARD -> 40.dp
        ScreenTier.LARGE_TABLET -> 48.dp
    }
    val logoW = logoH * (244f / 280f)
    val navGap = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 2.dp
        ScreenTier.COMPACT_CAR -> 4.dp
        ScreenTier.STANDARD -> 6.dp
        ScreenTier.LARGE_TABLET -> 8.dp
    }
    val borderColor = Palette.CardBorder

    Column(
        Modifier
            .width(railWidth)
            .fillMaxHeight()
            .background(Palette.Glass.body)
            .drawBehind {
                drawRect(
                    color = borderColor,
                    topLeft = Offset(size.width - 1.dp.toPx(), 0f),
                    size = Size(1.dp.toPx(), size.height),
                )
            }
            .padding(horizontal = padH, vertical = padV),
    ) {
        // 顶部品牌头：无背景双弧 Logo +「设置」+ 副标题 + 返回钮
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (ultraShort) 7.dp else 10.dp),
        ) {
            Image(
                painter = painterResource(logoRes),
                contentDescription = null,
                modifier = Modifier.size(width = logoW, height = logoH),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = UiType.settingsBrandTitle(scale),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.settings_brand_subtitle),
                    style = UiType.settingsBrandSub(scale),
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val backSize = if (ultraShort) 32.dp else 38.dp
            Box(
                Modifier
                    .size(backSize)
                    .pressScale(backInteraction, pressedScale = 0.93f)
                    .clip(CircleShape)
                    .background(Palette.Button)
                    .border(0.75.dp, Palette.ButtonBorder, CircleShape)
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
                    modifier = Modifier.size(if (ultraShort) 16.dp else 18.dp),
                )
            }
        }

        Spacer(Modifier.height(if (ultraShort) 6.dp else if (scale.tier == ScreenTier.COMPACT_CAR) 10.dp else 16.dp))

        // 常驻搜索框
        SettingsSearchField(
            query = query,
            onQueryChange = onQueryChange,
            onClear = onClearQuery,
            onDone = { keyboard?.hide() },
        )

        Spacer(Modifier.height(if (ultraShort) 5.dp else if (scale.tier == ScreenTier.COMPACT_CAR) 10.dp else 14.dp))

        // 六分类导航：在 844×390 / 1024×600 / 1280×720 / 1920×1200 全完整显示不裁切；仅极端 < 340dp 高时兜底滚动
        val navContainerModifier = if (maxHeightDp < 340f) {
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()
        } else {
            Modifier.weight(1f).fillMaxWidth().selectableGroup()
        }
        Column(
            modifier = navContainerModifier,
            verticalArrangement = Arrangement.spacedBy(navGap),
        ) {
            for (category in SettingsCategory.entries) {
                val isUpdate = category == SettingsCategory.UPDATE
                NavCategoryItem(
                    category = category,
                    subtitleRes = if (isUpdate) updateRailSubRes else category.railSubtitleRes,
                    selected = query.isBlank() && category == selected,
                    showRedDot = isUpdate && showUpdateDot,
                    highlightSubtitle = isUpdate && showUpdateDot,
                    ultraShort = ultraShort,
                    modifier = if (ultraShort && maxHeightDp >= 340f) Modifier.weight(1f) else Modifier,
                    onClick = { onSelect(category) },
                )
            }
        }

        // 底部简洁版本信息（对照原型 .rail .ver）
        Spacer(Modifier.height(if (ultraShort) 4.dp else 10.dp))
        val channelText = stringResource(
            when {
                !BuildConfig.INCLUDE_UPDATER -> R.string.settings_rail_ver_channel_offline
                BuildConfig.BETA_COEXIST -> R.string.settings_rail_ver_channel_beta
                else -> R.string.settings_rail_ver_channel_release
            },
        )
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_rail_ver_line, BuildConfig.VERSION_NAME, channelText),
                style = UiType.settingsBrandSub(scale),
                color = Palette.Faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!ultraShort) {
                Text(
                    text = stringResource(R.string.settings_rail_repo_line),
                    style = UiType.settingsBrandSub(scale),
                    color = Palette.Faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 左栏常驻搜索框（对照原型 `.search`）。 */
@Composable
private fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
    onDone: () -> Unit,
) {
    val scale = LocalUiScale.current
    val shape = RoundedCornerShape(Dimens.RadiusMd)
    val height = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 32.dp
        ScreenTier.COMPACT_CAR -> 38.dp
        ScreenTier.STANDARD -> 42.dp
        ScreenTier.LARGE_TABLET -> 48.dp
    }
    val textStyle = UiType.settingsRowSub(scale).copy(
        fontSize = scale.sp(1.12f, minSp = 11.5f, maxSp = 15.5f),
        color = Palette.Text,
        fontWeight = FontWeight.Medium,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(Palette.SearchFieldBg)
            .border(1.dp, Palette.SearchFieldBorder, shape)
            .padding(horizontal = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 10.dp else 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Glyphs.Search,
            contentDescription = null,
            tint = Palette.Muted,
            modifier = Modifier.size(scale.dp(20f, minDp = 14f)),
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_search),
                    style = textStyle,
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = textStyle,
                cursorBrush = SolidColor(Palette.Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onDone() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            Box(
                Modifier
                    .size(scale.dp(30f, minDp = 24f))
                    .clip(CircleShape)
                    .background(Palette.Button)
                    .dpadFocusRing(CircleShape)
                    .clickable(role = Role.Button, onClick = onClear),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Glyphs.Close,
                    contentDescription = stringResource(R.string.settings_search_clear),
                    tint = Palette.Muted,
                    modifier = Modifier.size(scale.dp(16f, minDp = 12f)),
                )
            }
        }
    }
}

/** 左栏单个分类项（对照原型 `.nav` / `.nav.on`：左侧渐变指示条 + 彩色渐变图标方块 + 标题/副标题 + 可选更新红点）。 */
@Composable
private fun NavCategoryItem(
    category: SettingsCategory,
    subtitleRes: Int,
    selected: Boolean,
    showRedDot: Boolean,
    highlightSubtitle: Boolean,
    ultraShort: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scale = LocalUiScale.current
    val radius = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.RadiusMd
        ScreenTier.LARGE_TABLET -> Dimens.CardRadius
        else -> Dimens.SubCardRadius
    }
    val shape = RoundedCornerShape(radius)
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelected else Color.Transparent,
        durationMillis = 160,
        label = "nav_bg",
    )
    val borderColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelectedBorder else Color.Transparent,
        durationMillis = 160,
        label = "nav_border",
    )
    val titleColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelectedText else Palette.Text2,
        durationMillis = 160,
        label = "nav_title",
    )
    val targetIndicatorH = when {
        !selected -> 0.dp
        ultraShort -> 20.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 26.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 36.dp
        else -> 30.dp
    }
    val indicatorHeight = uiAnimateDp(
        targetValue = targetIndicatorH,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "nav_indicator",
    )
    val iconSize = when {
        ultraShort -> 28.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 34.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 44.dp
        else -> 38.dp
    }
    val iconCorner = if (ultraShort) Dimens.RadiusXs else Dimens.RadiusSm
    val minHeight = when {
        ultraShort -> 38.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 52.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 68.dp
        else -> 58.dp
    }
    val padV = when {
        ultraShort -> 4.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 7.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 11.dp
        else -> 9.dp
    }

    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .pressScale(interactionSource, pressedScale = 0.98f)
            .clip(shape)
            .background(bgColor)
            .then(if (selected) Modifier.topEdgeSheen(radius).border(1.dp, borderColor, shape) else Modifier)
            .dpadFocusRing(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Tab,
                onClick = onClick,
            ),
    ) {
        // 左侧品牌蓝渐变竖指示条（对照原型 .nav.on::before）
        if (indicatorHeight > 0.dp) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .width(3.5.dp)
                    .height(indicatorHeight)
                    .clip(CircleShape)
                    .background(Brush.verticalGradient(listOf(Palette.BrandStart, Palette.BrandPrimary))),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.Center)
                .padding(
                    start = if (ultraShort) 9.dp else 13.dp,
                    end = if (ultraShort) 8.dp else 12.dp,
                    top = padV,
                    bottom = padV,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (ultraShort) 8.dp else 11.dp),
        ) {
            GradientIconBadge(
                glyph = category.glyph(),
                gradient = category.gradient(),
                active = true,
                size = iconSize,
                cornerRadius = iconCorner,
                modifier = Modifier.alpha(if (selected) 1f else 0.86f),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (ultraShort) 0.dp else 2.dp)) {
                Text(
                    text = stringResource(category.labelRes),
                    style = UiType.settingsNavTitle(scale).copy(
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    ),
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(subtitleRes),
                    style = UiType.settingsNavSub(scale),
                    color = when {
                        highlightSubtitle -> Palette.AccentBright
                        selected -> Palette.Text2
                        else -> Palette.Muted
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showRedDot) {
                Box(
                    Modifier
                        .size(if (ultraShort) 11.dp else 13.dp)
                        .clip(CircleShape)
                        .background(Palette.UpdateDot.copy(alpha = 0.24f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(if (ultraShort) 7.dp else 8.dp)
                            .clip(CircleShape)
                            .background(Palette.UpdateDot),
                    )
                }
            }
        }
    }
}

/** 右栏顶部标题区（对照原型 `.pane-head`：大标题 + 一句说明）。 */
@Composable
private fun PaneHeader(
    category: SettingsCategory,
    searching: Boolean,
    query: String,
    onClearSearch: () -> Unit,
) {
    val scale = LocalUiScale.current
    if (searching) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.settings_search_result_title),
                    style = UiType.settingsPaneTitle(scale),
                    color = Palette.Text,
                    maxLines = 1,
                )
                Text(
                    text = stringResource(R.string.settings_search_result_sub, query),
                    style = UiType.settingsPaneSub(scale),
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            ActionButton(
                text = stringResource(R.string.settings_search_clear),
                onClick = onClearSearch,
            )
        }
        return
    }
    val headAnim = uiAnimationsEnabled()
    AnimatedContent(
        targetState = category,
        modifier = Modifier.fillMaxWidth(),
        transitionSpec = {
            if (headAnim) fadeIn(tween(140)) togetherWith fadeOut(tween(80))
            else EnterTransition.None togetherWith ExitTransition.None
        },
        label = "settings_pane_head",
    ) { current ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(current.labelRes),
                style = UiType.settingsPaneTitle(scale),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(current.paneSubtitleRes),
                style = UiType.settingsPaneSub(scale),
                color = Palette.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 跨分类搜索结果容器：展示各分类命中的分组卡片；若全部分类零命中则呈现明确空态提示。 */
@Composable
private fun CrossCategorySearchResults(
    query: String,
    settings: AppSettings,
    screen: ScreenSpec,
    systemBluetoothAddress: String?,
    wireless: WirelessSettingsState,
    hasExtensions: Boolean,
    showBydCategory: Boolean,
    protocolSetting: @Composable () -> Unit,
    onClearSearch: () -> Unit,
    onJumpCategory: (SettingsCategory) -> Unit,
) {
    val scale = LocalUiScale.current
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            // 0: 空态卡片（仅全部结果高度为 0 时测量展示）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .cockpitGlass(RoundedCornerShape(Dimens.CardRadius))
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Palette.Button),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Glyphs.Search, contentDescription = null, tint = Palette.Muted, modifier = Modifier.size(22.dp))
                }
                Text(
                    text = stringResource(R.string.settings_search_empty_title),
                    style = UiType.settingsRowTitle(scale),
                    color = Palette.Text,
                )
                Text(
                    text = stringResource(R.string.settings_search_empty_hint),
                    style = UiType.settingsRowSub(scale),
                    color = Palette.Muted,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                ActionButton(
                    text = stringResource(R.string.settings_search_clear),
                    kind = ActionKind.PRIMARY,
                    onClick = onClearSearch,
                )
            }
            // 1: 跨六分类汇总结果
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.Top,
            ) {
                for (resultCategory in SettingsCategory.entries) {
                    androidx.compose.runtime.key(resultCategory) {
                        when (resultCategory) {
                            SettingsCategory.LOGS -> {
                                val title = stringResource(resultCategory.labelRes)
                                val sub = stringResource(resultCategory.paneSubtitleRes)
                                if (settingsMatch(
                                    SettingsItemSpec.LIVE_LOGS_PAGE, title, sub,
                                    stringResource(R.string.settings_log_privacy_note),
                                )) {
                                    SettingsGroup(title) {
                                        ActionSettingRow(
                                            title = title,
                                            summary = sub,
                                            actionText = stringResource(R.string.auth_setting_row_view),
                                            iconSpec = SettingsItemSpec.LIVE_LOGS_PAGE,
                                            extraSearchTerms = arrayOf(stringResource(R.string.settings_log_privacy_note)),
                                            onClick = { onJumpCategory(SettingsCategory.LOGS) },
                                        )
                                    }
                                }
                            }
                            SettingsCategory.UPDATE -> {
                                val title = stringResource(resultCategory.labelRes)
                                val sub = stringResource(resultCategory.paneSubtitleRes)
                                if (settingsMatch(
                                    SettingsItemSpec.VERSION_UPDATE_PAGE, title, sub,
                                    stringResource(R.string.update_channel_policy_release),
                                )) {
                                    SettingsGroup(title) {
                                        ActionSettingRow(
                                            title = title,
                                            summary = sub,
                                            actionText = stringResource(R.string.auth_setting_row_view),
                                            iconSpec = SettingsItemSpec.VERSION_UPDATE_PAGE,
                                            extraSearchTerms = arrayOf(stringResource(R.string.update_channel_policy_release)),
                                            onClick = { onJumpCategory(SettingsCategory.UPDATE) },
                                        )
                                    }
                                }
                            }
                            else -> CategoryContent(
                                category = resultCategory,
                                settings = settings,
                                screen = screen,
                                systemBluetoothAddress = systemBluetoothAddress,
                                wireless = wireless,
                                hasExtensions = hasExtensions,
                                showBydCategory = showBydCategory,
                                protocolSetting = protocolSetting,
                                updateStateOverride = null,
                            )
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val results = measurables[1].measure(loose)
        if (results.height <= 0) {
            val empty = measurables[0].measure(loose)
            layout(empty.width, constraints.constrainHeight(empty.height)) {
                empty.placeRelative(0, 0)
            }
        } else {
            layout(results.width, constraints.constrainHeight(results.height)) {
                results.placeRelative(0, 0)
            }
        }
    }
}

@Composable
internal fun SettingsFold(title: String, content: @Composable () -> Unit) {
    if (LocalSettingsQuery.current.isNotBlank()) {
        Column(Modifier.fillMaxWidth()) { content() }
    } else {
        ExpandableAdvancedSection(title = title) { content() }
    }
}

/** 六分类全部真实设置项的语义分组编排（零删减、零假开关、全保留原行为）。 */
@Composable
private fun CategoryContent(
    category: SettingsCategory,
    settings: AppSettings,
    screen: ScreenSpec,
    systemBluetoothAddress: String?,
    wireless: WirelessSettingsState,
    hasExtensions: Boolean,
    showBydCategory: Boolean,
    protocolSetting: @Composable () -> Unit,
    updateStateOverride: UpdateState?,
) {
    val scale = LocalUiScale.current
    val sectionGap = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 10.dp
        ScreenTier.COMPACT_CAR -> 14.dp
        ScreenTier.STANDARD -> 18.dp
        ScreenTier.LARGE_TABLET -> 22.dp
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = if (LocalSettingsQuery.current.isBlank()) Arrangement.spacedBy(sectionGap) else Arrangement.Top,
    ) {
        when (category) {
            SettingsCategory.COMMON -> {
                AppearanceSettingsSection(settings)
                BootStartSettingsSection(wireless)
                AudioSettingsSection()
            }
            SettingsCategory.CONNECTION -> {
                SettingsGroup(stringResource(R.string.settings_group_wireless_conn)) {
                    protocolSetting()
                    ConnectOnBluetoothSetting(wireless)
                    ProjectionRecoverySetting(wireless)
                    WirelessModeSetting(wireless)
                    UnifiedWifiBandSetting(settings)
                    if (settingsMatch(SettingsItemSpec.BLUETOOTH_ADDRESS, stringResource(R.string.settings_bt), "手动 蓝牙地址 MAC")) {
                        BluetoothAddressSection(settings, systemBluetoothAddress ?: settings.autoBluetoothAddress)
                    }
                }
                SettingsGroup(stringResource(R.string.settings_group_wired_conn)) {
                    WiredOnlySetting(wireless)
                    WiredModeSetting()
                }
                CompositionLocalProvider(LocalAdvancedSettings provides true) {
                    MultiDeviceSettingsSection()
                }
            }
            SettingsCategory.CAR -> {
                SettingsGroup(stringResource(R.string.settings_group_car_auth)) {
                    HeadUnitAuthCheckSettingRow()
                }
                if (showBydCategory) {
                    SettingsGroup(stringResource(R.string.settings_group_byd_short)) {
                        BydCallPopupSetting(settings)
                        BydClusterSongSetting(settings)
                        BydAmapYieldSetting(settings)
                    }
                }
                MediaKeySettingsSection()
                CarPictureSettingsSection(settings, screen)
            }
            SettingsCategory.TOOLS -> {
                DiagnosticsSettingsSection()
                SettingsGroup(stringResource(R.string.settings_group_repair)) {
                    AdbAuthAndSentinelSettingsSection()
                    CompositionLocalProvider(LocalAdvancedSettings provides true) {
                        RestoreWifiToolRow()
                    }
                }
                if (hasExtensions) {
                    ExtensionsSettingsSection()
                }
                if (CreditsPageFeature.ENABLED && settingsMatch(SettingsItemSpec.CREDITS_ABOUT, "关于 开源 致谢 GPL OpenHC DiPlay")) {
                    SettingsGroup(stringResource(R.string.settings_group_about)) {
                        ExpandableAdvancedSection(
                            title = stringResource(R.string.settings_fold_about),
                            iconSpec = SettingsItemSpec.CREDITS_ABOUT,
                        ) {
                            GroupRow { CreditsPageFeature.Content() }
                        }
                    }
                }
            }
            SettingsCategory.LOGS -> Unit
            SettingsCategory.UPDATE -> VersionUpdatePage(stateOverride = updateStateOverride)
        }
    }
}

/** 极窄竖屏顶部分类胶囊标签（含彩色图标与更新红点）。 */
@Composable
private fun CompactCategoryPill(
    category: SettingsCategory,
    selected: Boolean,
    showDot: Boolean,
    onClick: () -> Unit,
) {
    val compact = LocalCompact.current
    val shape = CircleShape
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelected else Palette.Card,
        durationMillis = 160,
        label = "pill_bg",
    )
    val textColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelectedText else Palette.Text2,
        durationMillis = 160,
        label = "pill_text",
    )
    Row(
        Modifier
            .heightIn(min = 44.dp)
            .pressScale(interactionSource, pressedScale = 0.96f)
            .clip(shape)
            .background(bgColor)
            .then(if (selected) Modifier.border(1.dp, Palette.NavSelectedBorder, shape) else Modifier)
            .dpadFocusRing(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        GradientIconBadge(
            glyph = category.glyph(),
            gradient = category.gradient(),
            active = true,
            size = 24.dp,
            cornerRadius = Dimens.RadiusXs,
        )
        Text(
            stringResource(category.labelRes),
            style = UiType.action(compact).copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            color = textColor,
            maxLines = 1,
        )
        if (showDot) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(Palette.UpdateDot),
            )
        }
    }
}

@Composable
private fun DetailFooter(compact: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (compact) 14.dp else 22.dp),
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
                painter = painterResource(if (Palette.dark) R.drawable.ic_launcher_symbol_dark else R.drawable.ic_launcher_symbol),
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

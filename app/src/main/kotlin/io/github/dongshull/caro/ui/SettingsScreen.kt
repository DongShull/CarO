package io.github.dongshull.caro.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight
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
    protocolMode: String = settings.protocolMode,
    protocolSwitchMessage: String? = null,
    onProtocolModeChange: (String) -> Unit = {},
) {
    val wireless = rememberWirelessSettingsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = context.applicationContext as? CaroApp
    val hasExtensions = remember(context) { app?.projectionRegistry?.hasExtensions == true }
    // 比亚迪选项仅在兼容车机上显示。
    val showBydCategory = remember(context) {
        io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(context) ||
            io.github.dongshull.caro.byd.BydCallPopupController.isDeviceCandidate(context)
    }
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
        var selected by rememberSaveable { mutableStateOf(SettingsCategory.COMMON) }
        val visibleCategories = remember(rail) {
            if (rail) SettingsCategory.entries.filterNot { it == SettingsCategory.UPDATE } else SettingsCategory.entries
        }
        val activeCategory = if (rail && selected == SettingsCategory.UPDATE) SettingsCategory.TOOLS else selected
        var query by rememberSaveable { mutableStateOf("") }
        var searchOpen by rememberSaveable { mutableStateOf(false) }
        val searching = query.isNotBlank()
        val focusRequester = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        val config = LocalConfiguration.current
        val hasIme = remember(context, config) {
            (context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.enabledInputMethodList?.isNotEmpty() == true
        }
        val closeSearch: () -> Unit = {
            query = ""
            searchOpen = false
            keyboard?.hide()
        }
        BackHandler(enabled = searchOpen, onBack = closeSearch)
        val searchButton: @Composable () -> Unit = {
            TopBarButton(
                text = stringResource(if (searchOpen) R.string.settings_search_close else R.string.settings_search),
                onClick = { if (searchOpen) closeSearch() else searchOpen = true },
                glyph = if (searchOpen) Glyphs.Back else Glyphs.Search,
                iconOnly = true,
            )
        }
        val searchControls: @Composable () -> Unit = {
            if (searchOpen) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.settings_search)) },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            TextButton(onClick = { query = "" }) {
                                Text(stringResource(R.string.settings_search_clear))
                            }
                        }
                    } else null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                )
                LaunchedEffect(Unit) {
                    focusRequester.requestFocus()
                    if (hasIme) keyboard?.show()
                }
            }
        }
        val protocolSetting: @Composable () -> Unit = {
            UnifiedProtocolModeSetting(protocolMode, protocolSwitchMessage, onProtocolModeChange)
        }
        val content: @Composable (SettingsCategory) -> Unit = { category ->
            CompositionLocalProvider(LocalSettingsQuery provides query.trim()) {
                if (query.isBlank()) {
                    CategoryContent(category, settings, screen, systemBluetoothAddress, wireless, hasExtensions, showBydCategory, protocolSetting)
                } else {
                    SettingsSearchBlock(title = stringResource(R.string.settings_search_empty), showTitleWhenEmpty = true) {
                        for (resultCategory in SettingsCategory.entries) {
                            androidx.compose.runtime.key(resultCategory) {
                                SettingsSearchBlock(title = stringResource(resultCategory.label)) {
                                    when (resultCategory) {
                                        SettingsCategory.LOGS, SettingsCategory.UPDATE -> {
                                            val keywords = if (resultCategory == SettingsCategory.LOGS) {
                                                "诊断 日志 脱敏 导出 清屏 上报 文件 下载 log"
                                            } else {
                                                "检查更新 版本 关于 下载 update"
                                            }
                                            val title = stringResource(resultCategory.label)
                                            if (settingsMatch(title, keywords)) {
                                                if (rail && resultCategory == SettingsCategory.UPDATE) {
                                                    VersionUpdateCard(compact = true)
                                                } else {
                                                    ActionButton(title, onClick = {
                                                        closeSearch()
                                                        selected = resultCategory
                                                    })
                                                }
                                            }
                                        }
                                        else -> CategoryContent(resultCategory, settings, screen, systemBluetoothAddress, wireless, hasExtensions, showBydCategory, protocolSetting)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        CompositionLocalProvider(
            LocalCompact provides compact,
            LocalUiScale provides uiScale,
            LocalAdvancedSettings provides false,
        ) {
            if (rail) {
                Row(Modifier.fillMaxSize()) {
                    SettingsSidebar(
                        selected = activeCategory,
                        onSelect = { closeSearch(); selected = it },
                        onBack = { if (searchOpen) closeSearch() else onBack() },
                        compact = compact,
                        categories = visibleCategories,
                        searchButton = searchButton,
                        searchControls = searchControls,
                    )
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val hPad = if (compact) 26.dp else 36.dp
                        val topPad = if (compact) 20.dp else 28.dp
                        // ThemeToggle 与页头固定在 AnimatedContent 之外，切分类时不闪烁，也不受正文滚动位置影响。
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = hPad, end = hPad, top = topPad, bottom = if (compact) 12.dp else 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .widthIn(max = DETAIL_CONTENT_MAX)
                                    .fillMaxWidth(),
                            ) {
                                DetailHeader(activeCategory, compact)
                            }
                        }
                        BoxWithConstraints(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            val minDetailHeight = maxHeight
                            val bottomPad = if (compact) 20.dp else 28.dp
                            // U11：每个分类在 AnimatedContent 内部持有独立 scrollState，避免切页淡出期间跳回顶部闪烁。
                            AnimatedContent(
                                targetState = activeCategory,
                                modifier = Modifier.fillMaxSize(),
                                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(90)) },
                                label = "settings_category",
                            ) { category ->
                                if (category == SettingsCategory.LOGS && !searching) {
                                    DiagnosticsLogPage(
                                        Modifier.widthIn(max = DETAIL_CONTENT_MAX)
                                            .fillMaxSize()
                                            .padding(start = hPad, end = hPad, bottom = if (compact) 8.dp else 16.dp),
                                    )
                                    return@AnimatedContent
                                }
                                val categoryScroll = rememberScrollState()
                                val searchScroll = remember(query) { ScrollState(0) }
                                Column(
                                    Modifier
                                        .fillMaxSize()
                                        .verticalScroll(if (searching) searchScroll else categoryScroll)
                                        .padding(start = hPad, end = hPad, bottom = bottomPad),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Column(
                                        Modifier
                                            .widthIn(max = DETAIL_CONTENT_MAX)
                                            .fillMaxWidth()
                                            .heightIn(min = (minDetailHeight - bottomPad).coerceAtLeast(0.dp)),
                                    ) {
                                        if (!searching && category == SettingsCategory.CAR) SettingsAuthStatusBanner(
                                            wireless = wireless,
                                            onJumpAutomation = { selected = SettingsCategory.COMMON },
                                            modifier = Modifier.padding(bottom = if (compact) 10.dp else 14.dp),
                                        )
                                        CompositionLocalProvider(LocalGroupTitles provides false) { content(category) }
                                        Spacer(Modifier.weight(1f, fill = true))
                                        if (!searching && category == SettingsCategory.TOOLS) DetailFooter(compact)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
                val stripState = rememberLazyListState()
                LaunchedEffect(selected, visibleCategories) {
                    val idx = visibleCategories.indexOf(selected)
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
                                onClick = { if (searchOpen) closeSearch() else onBack() },
                                glyph = Glyphs.Back,
                                iconOnly = narrowBack,
                            )
                            PageTitle(stringResource(R.string.settings_title))
                        },
                        end = {
                            searchButton()
                            ThemeToggle(compactSingleButton = narrowBack)
                        },
                        modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
                    )
                    searchControls()
                    LazyRow(
                        state = stripState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = if (compact) 10.dp else 14.dp)
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(visibleCategories, key = { it.name }) { category ->
                            CompactCategoryPill(
                                category = category,
                                selected = category == selected,
                                compact = compact,
                                onClick = { closeSearch(); selected = category },
                            )
                        }
                    }
                    AnimatedContent(
                        targetState = selected,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(90)) },
                        label = "settings_category_narrow",
                    ) { category ->
                        if (category == SettingsCategory.LOGS && !searching) {
                            DiagnosticsLogPage(Modifier.fillMaxSize().padding(vertical = 8.dp))
                            return@AnimatedContent
                        }
                        val categoryScroll = rememberScrollState()
                        val searchScroll = remember(query) { ScrollState(0) }
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(if (searching) searchScroll else categoryScroll)
                                .padding(top = if (compact) 12.dp else 16.dp, bottom = if (compact) 14.dp else 20.dp),
                            verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
                        ) {
                            if (!searching && category == SettingsCategory.CAR) SettingsAuthStatusBanner(
                                wireless = wireless,
                                onJumpAutomation = { selected = SettingsCategory.COMMON },
                            )
                            val subtitleText = when (category) {
                                SettingsCategory.TOOLS, SettingsCategory.LOGS, SettingsCategory.UPDATE -> stringResource(category.subtitle)
                                else -> stringResource(category.subtitle) + " · " + stringResource(R.string.settings_apply_hint)
                            }
                            Text(
                                text = subtitleText,
                                style = UiType.footer(compact),
                                color = Palette.Muted,
                                modifier = Modifier.padding(horizontal = 2.dp),
                            )
                            CompositionLocalProvider(LocalGroupTitles provides false) { content(category) }
                            if (!searching && category == SettingsCategory.TOOLS) DetailFooter(compact = true)
                        }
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
    onBack: () -> Unit,
    compact: Boolean,
    categories: List<SettingsCategory>,
    searchButton: @Composable () -> Unit,
    searchControls: @Composable () -> Unit,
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
                    .size(48.dp)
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
            Box(Modifier.weight(1f)) { PageTitle(stringResource(R.string.settings_title)) }
            searchButton()
        }

        searchControls()
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (category in categories) {
                NavItem(category, category == selected) { onSelect(category) }
            }
        }
        VersionUpdateCard(compact = true, modifier = Modifier.padding(top = 12.dp))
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
                val subtitleText = if (current == SettingsCategory.TOOLS || current == SettingsCategory.LOGS) {
                    stringResource(current.subtitle)
                } else {
                    stringResource(current.subtitle) + " · " + stringResource(R.string.settings_apply_hint)
                }
                Text(
                    subtitleText,
                    style = UiType.rowSummary(compact),
                    color = Palette.Muted,
                    maxLines = 2,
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

/** 仅在分组有匹配项时显示分组标题。 */
@Composable
private fun SettingsSearchBlock(
    title: String,
    showTitleWhenEmpty: Boolean = false,
    content: @Composable () -> Unit,
) {
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Text(title, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), color = Palette.Text2)
            Column(content = { content() })
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val rows = measurables[1].measure(loose)
        val heading = if ((rows.height == 0) == showTitleWhenEmpty) measurables[0].measure(loose) else null
        val headingHeight = heading?.height ?: 0
        layout(rows.width, constraints.constrainHeight(headingHeight + rows.height)) {
            heading?.placeRelative(0, 0)
            rows.placeRelative(0, headingHeight)
        }
    }
}

private enum class SettingsCategory(val label: Int, val subtitle: Int) {
    COMMON(R.string.settings_tab_common, R.string.settings_tab_common_summary),
    CONNECTION(R.string.settings_group_connection, R.string.settings_tab_connection_summary),
    CAR(R.string.settings_tab_car, R.string.settings_tab_car_summary),
    TOOLS(R.string.settings_tab_maintenance, R.string.settings_tab_maintenance_summary),
    LOGS(R.string.settings_diag_live, R.string.settings_log_summary),
    UPDATE(R.string.settings_update_tab, R.string.settings_update_summary),
}

private fun SettingsCategory.glyph(): ImageVector = when (this) {
    SettingsCategory.COMMON -> Glyphs.Gear
    SettingsCategory.CONNECTION -> Glyphs.Wifi
    SettingsCategory.CAR -> Glyphs.Wheel
    SettingsCategory.TOOLS -> Glyphs.Wrench
    SettingsCategory.LOGS -> Glyphs.Document
    SettingsCategory.UPDATE -> Glyphs.UpdateArrow
}

@Composable
internal fun SettingsFold(title: String, content: @Composable () -> Unit) {
    if (LocalSettingsQuery.current.isNotBlank()) {
        SettingsSearchBlock(title = title) { content() }
    } else {
        ExpandableAdvancedSection(title = title) { content() }
    }
}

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
) {
    Column(verticalArrangement = if (LocalSettingsQuery.current.isBlank()) Arrangement.spacedBy(8.dp) else Arrangement.Top) {
        when (category) {
            SettingsCategory.COMMON -> {
                PictureSettingsSection(settings, screen)
                AudioSettingsSection()
                BootStartSettingsSection(wireless)
            }
            SettingsCategory.CONNECTION -> {
                SettingsGroup(stringResource(R.string.settings_group_connection)) {
                    protocolSetting()
                    ConnectOnBluetoothSetting(wireless)
                    ProjectionRecoverySetting(wireless)
                    WiredOnlySetting(wireless)
                    SettingsFold(stringResource(R.string.settings_fold_compatibility)) {
                        if (settingsMatch(stringResource(R.string.settings_bt), "手动 蓝牙地址 MAC")) {
                            BluetoothAddressSection(settings, systemBluetoothAddress ?: settings.autoBluetoothAddress)
                        }
                        WirelessModeSetting(wireless)
                        UnifiedWifiBandSetting(settings)
                        WiredModeSetting()
                    }
                }
                SettingsFold(stringResource(R.string.settings_fold_multidevice)) {
                    CompositionLocalProvider(LocalAdvancedSettings provides true) { MultiDeviceSettingsSection() }
                }
                if (hasExtensions) {
                    SettingsFold(stringResource(R.string.settings_fold_extensions)) { ExtensionsSettingsSection() }
                }
            }
            SettingsCategory.CAR -> {
                if (settingsMatch(stringResource(R.string.auth_setting_row_title), "授权 车机 权限 无障碍")) {
                    HeadUnitAuthCheckSettingRow()
                }
                MediaKeySettingsSection()
                if (showBydCategory) {
                    SettingsFold(stringResource(R.string.settings_group_byd)) {
                        SettingsGroup(stringResource(R.string.settings_group_byd)) {
                            BydClusterSongSetting(settings)
                            BydAmapYieldSetting(settings)
                            BydCallPopupSetting(settings)
                        }
                    }
                }
            }
            SettingsCategory.LOGS -> Unit
            SettingsCategory.UPDATE -> VersionUpdateCard(compact = true)
            SettingsCategory.TOOLS -> {
                SettingsFold(stringResource(R.string.settings_fold_diagnostics)) {
                    if (settingsMatch("诊断 AAC 上次开机结果")) DiagnosticsSettingsSection()
                }
                SettingsFold(stringResource(R.string.settings_fold_repair)) {
                    SettingsGroup(stringResource(R.string.adb_settings_group_title)) {
                        if (settingsMatch("ADB 授权 配对 重配钥匙 哨兵 蓝牙 后台 保活")) AdbAuthAndSentinelSettingsSection()
                        if (settingsMatch("恢复车机 Wi-Fi WLAN 网络")) {
                            CompositionLocalProvider(LocalAdvancedSettings provides true) { RestoreWifiToolRow() }
                        }
                    }
                }
                if (CreditsPageFeature.ENABLED) {
                    SettingsFold(stringResource(R.string.settings_fold_about)) {
                        if (settingsMatch("关于 开源 致谢 GPL")) CreditsPageFeature.Content()
                    }
                }
            }
        }
    }
}

/** 导航项：平滑过渡的极简高光胶囊 + 左侧精致指示竖条，带微按压反馈。 */
@Composable
private fun NavItem(category: SettingsCategory, selected: Boolean, onClick: () -> Unit) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.RadiusMd)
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
            .heightIn(min = if (compact) 48.dp else 50.dp)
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
            .heightIn(min = 48.dp)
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

package io.github.dongshull.caro.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.SystemIntents
import io.github.dongshull.caro.diagnostics.DiagnosticsExport
import io.github.dongshull.caro.diagnostics.DiagnosticsLanShareLogic
import io.github.dongshull.caro.diagnostics.DiagnosticsLanShareServer
import io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline
import io.github.dongshull.caro.diagnostics.DiagnosticsReport
import io.github.dongshull.caro.diagnostics.LanShareState
import io.github.dongshull.caro.diagnostics.LiveLogBuffer
import io.github.dongshull.caro.diagnostics.LogRecorder
import io.github.dongshull.caro.diagnostics.SessionLogArchiver
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * 设置页「诊断」一组：合并后的单一「运行日志」卡片（实时滚动查看 + 自动按时间段落盘状态 + 下拉筛选菜单 + 扫码取日志 + 文件管理）。
 */
@Composable
internal fun DiagnosticsSettingsSection() {
    SettingsGroup(stringResource(R.string.settings_group_diagnostics)) {
        UnifiedLogCard()
    }
}

private const val LIVE_THROTTLE_MS = 350L
private val LIVE_SPLIT_TOOLBAR_MIN = 560.dp

private data class ExportNotice(
    val text: String,
    val warn: Boolean,
    val savedLocation: String? = null,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnifiedLogCard() {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val appSettings = remember(context) { AppSettings(context) }
    val archive by SessionLogArchiver.status.collectAsState()
    val registry = remember(context) { (context.applicationContext as? CaroApp)?.projectionRegistry }
    val logProfiles = remember(registry) {
        registry?.logProfiles() ?: listOf(HiCarProjectionBackend.LOG_PROFILE)
    }
    val channelTabs = remember(logProfiles) { DiagnosticsLogPipeline.channelTabs(logProfiles) }
    val buffer = remember(registry, logProfiles) {
        LiveLogBuffer(
            profiles = logProfiles,
            customTranslator = registry?.let { reg -> reg::translateProtocolLog },
        )
    }
    val wake = remember { Channel<Unit>(Channel.CONFLATED) }
    var entries by remember { mutableStateOf<List<LiveLogBuffer.Entry>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var warnOnly by remember { mutableStateOf(false) }
    var selectedChannelId by remember { mutableStateOf(DiagnosticsLogPipeline.CHANNEL_ALL) }
    var redactLogs by remember(appSettings) { mutableStateOf(appSettings.redactLogs) }
    var following by remember { mutableStateOf(true) }
    var jumpRequest by remember { mutableIntStateOf(0) }
    var exporting by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }
    var exportNote by remember { mutableStateOf<ExportNotice?>(null) }
    val listState = rememberLazyListState()
    val noFileManagerText = stringResource(R.string.update_no_file_manager, archive.directoryLabel)

    DisposableEffect(buffer) {
        var detach: (() -> Unit)? = null
        var disposed = false
        Thread({
            val d = LogRecorder.attachLive(buffer) { wake.trySend(Unit) }
            synchronized(buffer) {
                if (disposed) d() else detach = d
            }
        }, "CarO-LiveLogInit").apply {
            isDaemon = true
            start()
        }
        onDispose {
            synchronized(buffer) {
                disposed = true
                detach?.invoke()
                detach = null
            }
        }
    }

    LaunchedEffect(buffer) {
        wake.trySend(Unit)
        while (wake.receiveCatching().isSuccess) {
            val snap = withContext(Dispatchers.Default) { buffer.drainAndSnapshot() }
            entries = snap
            loaded = true
            delay(LIVE_THROTTLE_MS)
        }
    }

    LaunchedEffect(listState) {
        var wasScrolling = false
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canForward) ->
                if (scrolling || wasScrolling) {
                    following = !canForward
                }
                wasScrolling = scrolling
            }
    }

    val channelCounts = remember(entries) {
        val counts = HashMap<String, Int>()
        counts[DiagnosticsLogPipeline.CHANNEL_ALL] = entries.size
        for (entry in entries) {
            counts[entry.channelId] = (counts[entry.channelId] ?: 0) + 1
        }
        counts
    }
    val channelFiltered = remember(entries, selectedChannelId) {
        if (selectedChannelId == DiagnosticsLogPipeline.CHANNEL_ALL) {
            entries
        } else {
            entries.filter { it.channelId == selectedChannelId }
        }
    }
    val visibleEntries = remember(channelFiltered, warnOnly) {
        if (warnOnly) channelFiltered.filter { it.isWarn } else channelFiltered
    }
    val selectedChannelBadge = remember(channelTabs, selectedChannelId) {
        channelTabs.firstOrNull { it.id == selectedChannelId }?.badge ?: DiagnosticsLogPipeline.BADGE_APP
    }
    val lastVisibleId = visibleEntries.lastOrNull()?.id ?: -1L

    LaunchedEffect(jumpRequest) {
        if (jumpRequest > 0 && visibleEntries.isNotEmpty()) {
            following = true
            listState.scrollToItem(visibleEntries.lastIndex)
        }
    }

    LaunchedEffect(lastVisibleId, warnOnly, selectedChannelId) {
        if (visibleEntries.isNotEmpty() && following) {
            listState.scrollToItem(visibleEntries.lastIndex)
        }
    }

    val summary = when {
        !loaded -> stringResource(R.string.settings_diag_live_loading)
        entries.isEmpty() -> stringResource(R.string.settings_diag_live_empty_summary)
        !following -> stringResource(R.string.settings_diag_live_scrolled_up, visibleEntries.size)
        warnOnly -> stringResource(R.string.settings_diag_live_following_warn, visibleEntries.size, channelFiltered.size)
        selectedChannelId != DiagnosticsLogPipeline.CHANNEL_ALL ->
            stringResource(R.string.settings_diag_live_following_filtered, selectedChannelBadge, visibleEntries.size, entries.size)
        else -> stringResource(R.string.settings_diag_live_following, entries.size)
    }

    val onExportFallback: () -> Unit = {
        exporting = true
        exportNote = null
        val app = context.applicationContext
        val redactNow = redactLogs
        val main = Handler(Looper.getMainLooper())
        Thread({
            val result = DiagnosticsExport.export(app, redact = redactNow)
            main.post {
                exporting = false
                exportNote = when (result) {
                    is DiagnosticsExport.Result.Saved -> ExportNotice(
                        text = app.getString(R.string.settings_diag_saved, result.location),
                        warn = false,
                        savedLocation = result.location,
                    )
                    is DiagnosticsExport.Result.Failed -> ExportNotice(
                        text = app.getString(R.string.settings_diag_failed, result.reason),
                        warn = true,
                    )
                }
            }
        }, "CarO-DiagExport").start()
    }

    val filterControls: @Composable () -> Unit = {
        LogFilterDropdown(
            channelTabs = channelTabs,
            channelCounts = channelCounts,
            selectedChannelId = selectedChannelId,
            selectedChannelBadge = selectedChannelBadge,
            warnOnly = warnOnly,
            visibleCount = visibleEntries.size,
            onSelectChannel = { id ->
                if (selectedChannelId != id) {
                    selectedChannelId = id
                    following = true
                }
            },
            onToggleWarnOnly = {
                warnOnly = !warnOnly
                following = true
            },
        )
        RedactEyeToggleButton(
            redacted = redactLogs,
            onToggle = {
                val next = !redactLogs
                redactLogs = next
                appSettings.redactLogs = next
                Log.i(
                    "CarO-App",
                    "诊断日志脱敏开关：${if (next) "已开启（隐藏关键信息）" else "已关闭（显示原始日志）"}",
                )
            },
        )
    }

    val actionControls: @Composable () -> Unit = {
        ActionButton(
            text = stringResource(R.string.settings_diag_qr_button),
            kind = ActionKind.PRIMARY,
            onClick = { showQrDialog = true },
        )
        ActionButton(
            text = stringResource(R.string.settings_diag_open_files),
            onClick = {
                LogRecorder.syncArchiveNowAsync()
                if (!SystemIntents.openFileManager(context)) {
                    Toast.makeText(context, noFileManagerText, Toast.LENGTH_LONG).show()
                }
            },
        )
    }

    GroupRow(spacing = if (compact) 10.dp else 12.dp) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RowTitle(stringResource(R.string.settings_diag_live))
                if (archive.anomalyCount > 0) {
                    StatusBadge(
                        stringResource(R.string.settings_diag_archive_badge_anomaly, archive.anomalyCount),
                        BadgeTone.WARN,
                    )
                } else {
                    StatusBadge(
                        stringResource(R.string.settings_diag_archive_badge_ok),
                        BadgeTone.POSITIVE,
                    )
                }
                if (archive.envNoiseCount > 0) {
                    StatusBadge(
                        stringResource(R.string.settings_diag_archive_badge_env_noise, archive.envNoiseCount),
                        BadgeTone.NEUTRAL,
                    )
                }
            }
            RowDescription(
                text = summary,
                modifier = Modifier.padding(top = 4.dp),
                color = Palette.Text2,
            )
            RowDescription(
                text = stringResource(
                    R.string.settings_diag_archive_path,
                    archive.directoryLabel,
                    archive.currentFileName.ifEmpty { stringResource(R.string.settings_diag_fallback_filename) },
                ),
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= LIVE_SPLIT_TOOLBAR_MIN) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    filterControls()
                    Spacer(Modifier.weight(1f))
                    actionControls()
                }
            } else {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    filterControls()
                    actionControls()
                }
            }
        }

        if (exporting) {
            RowNote(stringResource(R.string.settings_diag_exporting), warn = false)
        }
        exportNote?.let { notice ->
            RowNote(notice.text, notice.warn)
        }

        val scope = rememberCoroutineScope()
        val boxShape = RoundedCornerShape(12.dp)
        val lineStyle = remember(compact) {
            UiType.value(compact).copy(
                fontSize = if (compact) 12.sp else 13.sp,
                lineHeight = 1.4.em,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(if (compact) 260.dp else 400.dp)
                .clip(boxShape)
                .background(Palette.SegmentBackground)
                .border(1.dp, Palette.Divider, boxShape)
                .dpadFocusRing(boxShape)
                .focusable(enabled = visibleEntries.isNotEmpty())
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || visibleEntries.isEmpty()) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionUp -> {
                            if (!listState.canScrollBackward) return@onPreviewKeyEvent false
                            following = false
                            val target = (listState.firstVisibleItemIndex - 4).coerceAtLeast(0)
                            scope.launch { listState.scrollToItem(target) }
                            true
                        }
                        Key.DirectionDown -> {
                            if (!listState.canScrollForward) {
                                following = true
                                return@onPreviewKeyEvent false
                            }
                            val target = (listState.firstVisibleItemIndex + 4).coerceAtMost(visibleEntries.lastIndex)
                            scope.launch {
                                listState.scrollToItem(target)
                                if (!listState.canScrollForward) following = true
                            }
                            true
                        }
                        else -> false
                    }
                },
        ) {
            if (visibleEntries.isEmpty()) {
                val emptyText = when {
                    !loaded -> stringResource(R.string.settings_diag_live_connecting)
                    entries.isEmpty() -> stringResource(R.string.settings_diag_live_empty)
                    channelFiltered.isEmpty() -> stringResource(R.string.settings_diag_live_channel_empty, selectedChannelBadge)
                    else -> stringResource(R.string.settings_diag_live_no_warn, channelFiltered.size)
                }
                Text(
                    emptyText,
                    style = UiType.rowSummary(compact),
                    color = Palette.Muted,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 16.dp),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(visibleEntries, key = { it.id }) { entry ->
                        val color = when (entry.kind) {
                            DiagnosticsReport.LineKind.WARN -> Palette.Warn
                            DiagnosticsReport.LineKind.MARKER -> Palette.Accent
                            DiagnosticsReport.LineKind.NORMAL -> Palette.Text2
                        }
                        Text(
                            text = entry.displayText(redactLogs),
                            style = lineStyle,
                            color = color,
                        )
                    }
                }
                if (!following) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(12.dp),
                    ) {
                        ActionButton(
                            text = stringResource(R.string.settings_diag_live_to_bottom),
                            kind = ActionKind.PRIMARY,
                            onClick = { jumpRequest++ },
                        )
                    }
                }
            }
        }
    }

    if (showQrDialog) {
        LanLogShareDialog(
            redact = redactLogs,
            onDismiss = { showQrDialog = false },
            onFallbackExport = {
                showQrDialog = false
                if (!exporting) onExportFallback()
            },
        )
    }
}

/** 通道与异常统一筛选下拉菜单：将分通道标签与「仅看异常」收进一个紧凑下拉按钮。 */
@Composable
private fun LogFilterDropdown(
    channelTabs: List<DiagnosticsLogPipeline.ChannelTab>,
    channelCounts: Map<String, Int>,
    selectedChannelId: String,
    selectedChannelBadge: String,
    warnOnly: Boolean,
    visibleCount: Int,
    onSelectChannel: (String) -> Unit,
    onToggleWarnOnly: () -> Unit,
) {
    val compact = LocalCompact.current
    var expanded by remember { mutableStateOf(false) }
    val filtered = selectedChannelId != DiagnosticsLogPipeline.CHANNEL_ALL || warnOnly
    val label = if (warnOnly) {
        stringResource(R.string.settings_diag_filter_warn_label, selectedChannelBadge, visibleCount)
    } else {
        stringResource(R.string.settings_diag_filter_label, selectedChannelBadge, visibleCount)
    }
    Box {
        ActionButton(
            text = "$label ▾",
            kind = if (filtered) ActionKind.ACTIVE else ActionKind.NORMAL,
            onClick = { expanded = true },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(12.dp),
            containerColor = Palette.Raised,
            border = BorderStroke(1.dp, Palette.CardBorder),
        ) {
            for (tab in channelTabs) {
                val count = channelCounts[tab.id] ?: 0
                val selected = selectedChannelId == tab.id
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_diag_channel_count, tab.badge, count),
                                style = UiType.option(compact).copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (selected) Palette.Accent else Palette.Text,
                            )
                            if (selected) {
                                Text("✓", style = UiType.option(compact), color = Palette.Accent)
                            }
                        }
                    },
                    onClick = {
                        onSelectChannel(tab.id)
                        expanded = false
                    },
                )
            }
            HorizontalDivider(color = Palette.Divider)
            DropdownMenuItem(
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_diag_live_warn_only),
                            style = UiType.option(compact).copy(
                                fontWeight = if (warnOnly) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (warnOnly) Palette.Warn else Palette.Text,
                        )
                        if (warnOnly) {
                            Text("✓", style = UiType.option(compact), color = Palette.Warn)
                        }
                    }
                },
                onClick = {
                    onToggleWarnOnly()
                    expanded = false
                },
            )
        }
    }
}

/** 密码框同款「眼睛」脱敏开关按钮：闭眼=脱敏开启（隐藏敏感信息），睁眼=原始日志（完整排障）。 */
@Composable
private fun RedactEyeToggleButton(
    redacted: Boolean,
    onToggle: () -> Unit,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.ChipRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val bg = if (redacted) Palette.Tint else Palette.Warn.copy(alpha = 0.14f)
    val fg = if (redacted) Palette.Accent else Palette.Warn
    val borderColor = if (redacted) Palette.TintBorder else Palette.Warn.copy(alpha = 0.45f)
    val label = stringResource(if (redacted) R.string.settings_diag_redact_on else R.string.settings_diag_redact_off)
    val cd = stringResource(if (redacted) R.string.settings_diag_redact_cd_on else R.string.settings_diag_redact_cd_off)
    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .pressScale(interactionSource, pressedScale = 0.96f)
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .dpadFocusRing(shape)
            .semantics { contentDescription = cd }
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Switch,
                onClick = onToggle,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = if (redacted) Glyphs.EyeOff else Glyphs.Eye,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = UiType.action(compact).copy(fontWeight = FontWeight.SemiBold),
            color = fg,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanLogShareDialog(
    redact: Boolean,
    onDismiss: () -> Unit,
    onFallbackExport: () -> Unit,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val server = remember { DiagnosticsLanShareServer() }
    val state by server.state.collectAsState()
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }

    DisposableEffect(server, redact) {
        server.startOrRefresh(context, redact = redact)
        onDispose { server.stop(context) }
    }

    val activeState = state as? LanShareState.Active
    LaunchedEffect(activeState?.expiresAtMillis) {
        if (activeState == null) return@LaunchedEffect
        while (true) {
            nowMillis = System.currentTimeMillis()
            if (nowMillis >= activeState.expiresAtMillis) break
            delay(1_000L)
        }
    }

    DialogCard(
        title = stringResource(R.string.settings_diag_qr_title),
        onDismiss = onDismiss,
        dismissOnClickOutside = true,
        buttons = {
            when (val s = state) {
                is LanShareState.Active -> {
                    ActionButton(
                        text = stringResource(R.string.settings_diag_qr_refresh),
                        onClick = { server.startOrRefresh(context, redact = redact) },
                    )
                    ActionButton(
                        text = stringResource(R.string.settings_diag_qr_close),
                        kind = ActionKind.PRIMARY,
                        onClick = onDismiss,
                    )
                }
                is LanShareState.Error -> {
                    if (s.noLan) {
                        ActionButton(
                            text = stringResource(R.string.settings_diag_qr_fallback_export),
                            onClick = onFallbackExport,
                        )
                    }
                    ActionButton(
                        text = stringResource(R.string.settings_diag_qr_retry),
                        kind = ActionKind.PRIMARY,
                        onClick = { server.startOrRefresh(context, redact = redact) },
                    )
                    ActionButton(
                        text = stringResource(R.string.settings_diag_qr_close),
                        onClick = onDismiss,
                    )
                }
                else -> {
                    ActionButton(
                        text = stringResource(R.string.settings_diag_qr_close),
                        onClick = onDismiss,
                    )
                }
            }
        },
    ) {
        when (val s = state) {
            LanShareState.Idle, LanShareState.Preparing -> {
                DialogText(stringResource(R.string.settings_diag_qr_preparing), color = Palette.Text2)
            }
            is LanShareState.Error -> {
                DialogText(s.message, color = Palette.Warn)
            }
            is LanShareState.Active -> {
                val remainSec = ((s.expiresAtMillis - nowMillis) / 1000L).coerceAtLeast(0L)
                val countdown = String.format(Locale.US, "%d:%02d", remainSec / 60L, remainSec % 60L)
                val qrBox: @Composable () -> Unit = {
                    val qrShape = RoundedCornerShape(14.dp)
                    Box(
                        Modifier
                            .size(if (compact) 168.dp else 188.dp)
                            .clip(qrShape)
                            .background(Color.White)
                            .border(1.dp, Palette.CardBorder, qrShape)
                            .padding(10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QrCodeImage(content = s.url, modifier = Modifier.fillMaxSize())
                    }
                }
                val infoColumn: @Composable (Modifier) -> Unit = { colModifier ->
                    Column(colModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.settings_diag_qr_guide),
                            style = UiType.rowSummary(compact),
                            color = Palette.Text2,
                        )
                        val sizeLine = stringResource(
                            R.string.settings_diag_qr_size_line,
                            DiagnosticsLanShareLogic.formatBytes(s.zipBytes),
                            DiagnosticsLanShareLogic.formatBytes(s.txtBytes),
                            s.warningCount,
                        )
                        Text(sizeLine, style = UiType.footer(compact), color = Palette.Muted)
                        val statusText = if (s.downloadCount > 0) {
                            stringResource(R.string.settings_diag_qr_downloaded, s.downloadCount)
                        } else {
                            stringResource(R.string.settings_diag_qr_waiting)
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = statusText,
                                style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
                                color = if (s.downloadCount > 0) Palette.Positive else Palette.Accent,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(if (s.downloadCount > 0) Palette.PositiveBackground else Palette.Tint)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                            Text(
                                text = stringResource(if (s.redacted) R.string.settings_diag_redact_on else R.string.settings_diag_redact_off),
                                style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
                                color = if (s.redacted) Palette.Accent else Palette.Warn,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(if (s.redacted) Palette.Tint else Palette.Warn.copy(alpha = 0.14f))
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                            Text(
                                text = stringResource(R.string.settings_diag_qr_countdown, countdown),
                                style = UiType.footer(compact),
                                color = Palette.Muted,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        val urlShape = RoundedCornerShape(10.dp)
                        Text(
                            text = s.url,
                            style = UiType.footer(compact).copy(fontFamily = FontFamily.Monospace),
                            color = Palette.Text,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(urlShape)
                                .background(Palette.SegmentBackground)
                                .border(1.dp, Palette.Divider, urlShape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }

                val wideDialog = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 640 && !compact
                if (wideDialog) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        qrBox()
                        infoColumn(Modifier.weight(1f))
                    }
                } else {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        qrBox()
                        infoColumn(Modifier.fillMaxWidth())
                    }
                }

                if (s.endpoints.size > 1) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.settings_diag_qr_switch_ip),
                        style = UiType.footer(compact),
                        color = Palette.Muted,
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        s.endpoints.forEachIndexed { idx, ep ->
                            ActionButton(
                                text = "${ep.label} · ${ep.ipAddress}",
                                kind = if (idx == s.selectedIndex) ActionKind.ACTIVE else ActionKind.NORMAL,
                                onClick = { server.selectEndpoint(idx) },
                            )
                        }
                    }
                }
            }
        }
    }
}

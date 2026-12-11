package io.github.dongshull.caro.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.SystemIntents
import io.github.dongshull.caro.diagnostics.DiagnosticsReporter
import io.github.dongshull.caro.diagnostics.DiagnosticsExport
import io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline
import io.github.dongshull.caro.diagnostics.DiagnosticsReport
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

private const val LIVE_THROTTLE_MS = 350L

private data class ExportNotice(
    val text: String,
    val warn: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiagnosticsLogPage(modifier: Modifier = Modifier) {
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
    var warnOnly by rememberSaveable { mutableStateOf(false) }
    var selectedChannelId by rememberSaveable { mutableStateOf(DiagnosticsLogPipeline.CHANNEL_ALL) }
    var redactLogs by remember(appSettings) { mutableStateOf(appSettings.redactLogs) }
    var following by remember { mutableStateOf(true) }
    var clearGeneration by remember { mutableIntStateOf(0) }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    var actionsOpen by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var allowReporting by remember(appSettings) { mutableStateOf(appSettings.diagnosticsReportingEnabled) }
    var reporting by remember { mutableStateOf(false) }
    var reportResult by remember { mutableStateOf<DiagnosticsReporter.Result?>(null) }
    var exportNote by remember { mutableStateOf<ExportNotice?>(null) }
    val listState = rememberLazyListState()
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    val scope = rememberCoroutineScope()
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
        while (wake.receiveCatching().isSuccess) {
            val generation = clearGeneration
            val snap = withContext(Dispatchers.Default) { buffer.drainAndSnapshot() }
            if (generation == clearGeneration) {
                entries = snap
                loaded = true
            }
            delay(LIVE_THROTTLE_MS)
        }
    }

    LaunchedEffect(listState) {
        var userScroll = false
        snapshotFlow { Triple(isDragged, listState.isScrollInProgress, listState.canScrollForward) }
            .collect { (dragged, scrolling, canForward) ->
                if (dragged) userScroll = true
                if (userScroll) {
                    following = !dragged && !canForward
                    if (!scrolling && !dragged) userScroll = false
                }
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

    LaunchedEffect(lastVisibleId, warnOnly, selectedChannelId, following) {
        if (visibleEntries.isNotEmpty() && following) {
            listState.scrollToItem(visibleEntries.lastIndex)
            // A wrapped entry can be taller than the viewport.
            val layout = listState.layoutInfo
            val tail = layout.visibleItemsInfo.lastOrNull()
            if (tail != null) {
                val overflow = tail.offset + tail.size - layout.viewportEndOffset + layout.afterContentPadding
                if (overflow > 0) listState.scrollBy(overflow.toFloat())
            }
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

    val export: () -> Unit = {
        exporting = true
        exportNote = null
        val app = context.applicationContext
        val redactNow = redactLogs
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { DiagnosticsExport.export(app, redact = redactNow) }
                exportNote = when (result) {
                    is DiagnosticsExport.Result.Saved -> ExportNotice(app.getString(R.string.settings_diag_saved, result.location), false)
                    is DiagnosticsExport.Result.Failed -> ExportNotice(app.getString(R.string.settings_diag_failed, result.reason), true)
                }
                exportNote?.let { Toast.makeText(context, it.text, Toast.LENGTH_LONG).show() }
            } finally {
                exporting = false
            }
        }
    }

    val openFiles: () -> Unit = {
        LogRecorder.syncArchiveNowAsync()
        if (!SystemIntents.openFileManager(context)) {
            Toast.makeText(context, noFileManagerText, Toast.LENGTH_LONG).show()
        }
    }

    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            LogFilterDropdown(
                channelTabs = channelTabs,
                channelCounts = channelCounts,
                selectedChannelId = selectedChannelId,
                selectedChannelBadge = selectedChannelBadge,
                warnOnly = warnOnly,
                visibleCount = visibleEntries.size,
                onSelectChannel = {
                    selectedChannelId = it
                    following = true
                },
                onToggleWarnOnly = {
                    warnOnly = !warnOnly
                    following = true
                },
            )
            Box {
                ActionButton(
                    text = stringResource(R.string.settings_log_actions),
                    onClick = { actionsOpen = true },
                )
                DropdownMenu(
                    expanded = actionsOpen,
                    onDismissRequest = { actionsOpen = false },
                    containerColor = Palette.Raised,
                ) {
                    if (compact && !following && visibleEntries.isNotEmpty()) {
                        LogAction(R.string.settings_diag_live_to_bottom) {
                            actionsOpen = false
                            following = true
                        }
                    }
                    LogAction(R.string.settings_log_copy, enabled = visibleEntries.isNotEmpty()) {
                        actionsOpen = false
                        val snapshot = visibleEntries
                        val redact = redactLogs
                        scope.launch {
                            val copied = withContext(Dispatchers.Default) {
                                snapshot.joinToString("\n") { it.displayText(redact) }
                            }
                            val success = runCatching {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                    ?: return@runCatching false
                                val clip = ClipData.newPlainText(context.getString(R.string.settings_diag_live), copied)
                                if (Build.VERSION.SDK_INT >= 33) {
                                    clip.description.extras = PersistableBundle().apply {
                                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                    }
                                }
                                clipboard.setPrimaryClip(clip)
                                true
                            }.getOrDefault(false)
                            val message = if (success) R.string.settings_log_copied else R.string.settings_log_copy_failed
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        }
                    }
                    LogAction(R.string.settings_diag_export_button, enabled = !exporting) {
                        actionsOpen = false
                        export()
                    }
                    LogAction(R.string.settings_diag_open_files) {
                        actionsOpen = false
                        openFiles()
                    }
                    LogAction(R.string.settings_diag_live_clear, enabled = loaded) {
                        actionsOpen = false
                        clearGeneration++
                        buffer.clear()
                        entries = emptyList()
                        following = true
                        wake.trySend(Unit)
                        Toast.makeText(context, R.string.settings_log_cleared, Toast.LENGTH_SHORT).show()
                    }
                    LogAction(R.string.settings_log_details) {
                        actionsOpen = false
                        showDetails = true
                    }
                }
            }
            if (!compact && !following && visibleEntries.isNotEmpty()) {
                ActionButton(
                    text = stringResource(R.string.settings_diag_live_to_bottom),
                    kind = ActionKind.PRIMARY,
                    onClick = { following = true },
                )
            }
        }

        if (!compact) RowDescription(summary, color = Palette.Text2)

        val boxShape = RoundedCornerShape(12.dp)
        val lineStyle = remember(compact) {
            UiType.value(compact).copy(
                fontSize = if (compact) 15.sp else 17.sp,
                lineHeight = 1.4.em,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(boxShape)
                .background(Palette.SegmentBackground)
                .border(1.dp, Palette.Divider, boxShape)
                .dpadFocusRing(boxShape)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || visibleEntries.isEmpty()) return@onPreviewKeyEvent false
                    val direction = when (event.key) {
                        Key.DirectionUp -> if (listState.canScrollBackward) -1 else return@onPreviewKeyEvent false
                        Key.DirectionDown -> if (listState.canScrollForward) 1 else return@onPreviewKeyEvent false
                        else -> return@onPreviewKeyEvent false
                    }
                    following = false
                    scope.launch {
                        listState.scrollBy(direction * listState.layoutInfo.viewportSize.height * 0.75f)
                        if (!listState.canScrollForward) following = true
                    }
                    true
                }
                .focusable(enabled = visibleEntries.isNotEmpty()),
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
                        val error = entry.level == 'E' || entry.level == 'F' || entry.level == 'A'
                        val color = when {
                            error -> Palette.OnDanger
                            entry.kind == DiagnosticsReport.LineKind.WARN -> Palette.Warn
                            entry.kind == DiagnosticsReport.LineKind.MARKER -> Palette.Accent
                            else -> Palette.Text2
                        }
                        val line = entry.displayText(redactLogs)
                        val metadataEnd = if (entry.level != null) line.indexOf("] ") + 1 else 0
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            if (metadataEnd > 0) {
                                Text(
                                    text = line.substring(0, metadataEnd),
                                    style = lineStyle.copy(fontWeight = FontWeight.SemiBold),
                                    color = color,
                                    modifier = if (error) {
                                        Modifier.clip(RoundedCornerShape(4.dp)).background(Palette.Danger)
                                            .padding(horizontal = 4.dp)
                                    } else Modifier,
                                )
                            }
                            Text(
                                text = if (metadataEnd > 0) line.substring(metadataEnd + 1) else line,
                                style = lineStyle,
                                color = if (metadataEnd == 0 && !error) color else Palette.Text,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showDetails) {
        DialogCard(
            title = stringResource(R.string.settings_log_details),
            onDismiss = { showDetails = false },
            buttons = {
                ActionButton(stringResource(R.string.action_close), onClick = { showDetails = false })
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RowDescription(summary)
                RowDescription(
                    stringResource(
                        R.string.settings_diag_archive_path,
                        archive.directoryLabel,
                        archive.currentFileName.ifEmpty { stringResource(R.string.settings_diag_fallback_filename) },
                    ),
                )
                if (archive.anomalyCount > 0) {
                    StatusBadge(stringResource(R.string.settings_diag_archive_badge_anomaly, archive.anomalyCount), BadgeTone.WARN)
                } else {
                    StatusBadge(stringResource(R.string.settings_diag_archive_badge_ok), BadgeTone.POSITIVE)
                }
                if (archive.envNoiseCount > 0) {
                    StatusBadge(stringResource(R.string.settings_diag_archive_badge_env_noise, archive.envNoiseCount), BadgeTone.NEUTRAL)
                }
                RedactEyeToggleButton(
                    redacted = redactLogs,
                    onToggle = {
                        redactLogs = !redactLogs
                        appSettings.redactLogs = redactLogs
                        Log.i(
                            "CarO-App",
                            "诊断日志脱敏开关：${if (redactLogs) "已开启（隐藏关键信息）" else "已关闭（显示原始日志）"}",
                        )
                    },
                )
                if (DiagnosticsReporter.enabled) {
                    SwitchRow(
                        title = "允许诊断上报",
                        description = "上报只在点击按钮后发生，发送当前运行段的脱敏日志，包含车型、版本和运行记录。",
                        checked = allowReporting,
                        enabled = !reporting,
                    ) {
                        allowReporting = it
                        appSettings.diagnosticsReportingEnabled = it
                    }
                    if (allowReporting) {
                        ActionButton(
                            text = if (reporting) "正在上报…" else "一键上报",
                            kind = ActionKind.PRIMARY,
                            enabled = !reporting,
                            onClick = {
                                reporting = true
                                scope.launch {
                                    try {
                                        reportResult = withContext(Dispatchers.IO) { DiagnosticsReporter.send(context) }
                                    } finally {
                                        reporting = false
                                    }
                                }
                            },
                        )
                    }
                    reportResult?.let { result ->
                        RowNote(result.message, warn = !result.success)
                        result.localCopy?.let { location ->
                            RowDescription(stringResource(R.string.diagnostics_local_copy_saved, location))
                            ActionButton(stringResource(R.string.settings_diag_open_files), onClick = openFiles)
                        }
                    }
                }
                if (exporting) RowNote(stringResource(R.string.settings_diag_exporting), warn = false)
                exportNote?.let { RowNote(it.text, it.warn) }
            }
        }
    }
}

@Composable
private fun LogAction(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label), style = UiType.rowTitle(LocalCompact.current)) },
        enabled = enabled,
        onClick = onClick,
    )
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

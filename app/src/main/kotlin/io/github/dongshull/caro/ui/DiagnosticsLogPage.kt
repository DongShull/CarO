package io.github.dongshull.caro.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.SystemIntents
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.diagnostics.DiagnosticsExport
import io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline
import io.github.dongshull.caro.diagnostics.DiagnosticsReport
import io.github.dongshull.caro.diagnostics.DiagnosticsReporter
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

/**
 * 设置页「日志」分类深色终端卡（对照原型 v15 `.log-card`）：
 * - 顶部深色状态栏：脉冲实时点 +「实时日志」+ 状态摘要 + 右侧快捷操作（脱敏开关 / 暂停继续 / 清空）；
 * - 等宽字体日志正文，深浅双套均保持高对比深色控制台质感；空态与暂停态均有清晰提示；
 * - 完整复用现有 [LiveLogBuffer]、脱敏规则、通道筛选、异常筛选、复制、导出、文件管理与诊断上报能力；
 * - 底部展示隐私脱敏说明文案（进 strings）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiagnosticsLogPage(
    modifier: Modifier = Modifier,
    previewLines: List<String>? = null,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val scale = LocalUiScale.current
    val appSettings = remember(context) { AppSettings(context) }
    val archive by SessionLogArchiver.status.collectAsStateWithLifecycle()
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
    var latestEntries by remember { mutableStateOf<List<LiveLogBuffer.Entry>>(emptyList()) }
    var loaded by remember { mutableStateOf(previewLines != null) }
    var paused by rememberSaveable { mutableStateOf(false) }
    var pausedPendingCount by remember { mutableIntStateOf(0) }
    var warnOnly by rememberSaveable { mutableStateOf(false) }
    var selectedChannelId by rememberSaveable { mutableStateOf(DiagnosticsLogPipeline.CHANNEL_ALL) }
    var redactLogs by remember(appSettings) { mutableStateOf(appSettings.redactLogs) }
    var following by remember { mutableStateOf(true) }
    var clearGeneration by remember { mutableIntStateOf(0) }
    var exporting by remember { mutableStateOf(false) }
    var allowReporting by remember(appSettings) { mutableStateOf(appSettings.diagnosticsReportingEnabled) }
    var reporting by remember { mutableStateOf(false) }
    var reportResult by remember { mutableStateOf<DiagnosticsReporter.Result?>(null) }
    var exportNote by remember { mutableStateOf<ExportNotice?>(null) }
    val listState = rememberLazyListState()
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    val scope = rememberCoroutineScope()
    val noFileManagerText = stringResource(R.string.update_no_file_manager, archive.directoryLabel)

    if (previewLines == null) {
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
                    latestEntries = snap
                    loaded = true
                    if (paused) {
                        val lastShownId = entries.lastOrNull()?.id ?: -1L
                        pausedPendingCount = snap.count { it.id > lastShownId }
                    } else {
                        entries = snap
                        pausedPendingCount = 0
                    }
                }
                delay(LIVE_THROTTLE_MS)
            }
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

    LaunchedEffect(lastVisibleId, warnOnly, selectedChannelId, following, paused) {
        if (!paused && visibleEntries.isNotEmpty() && following) {
            listState.scrollToItem(visibleEntries.lastIndex)
            val layout = listState.layoutInfo
            val tail = layout.visibleItemsInfo.lastOrNull()
            if (tail != null) {
                val overflow = tail.offset + tail.size - layout.viewportEndOffset + layout.afterContentPadding
                if (overflow > 0) listState.scrollBy(overflow.toFloat())
            }
        }
    }

    val statusText = when {
        previewLines != null -> stringResource(R.string.settings_diag_live_following, previewLines.size)
        !loaded -> stringResource(R.string.settings_diag_live_loading)
        paused && pausedPendingCount > 0 ->
            stringResource(R.string.settings_diag_live_paused_pending, pausedPendingCount, visibleEntries.size)
        paused -> stringResource(R.string.settings_diag_live_paused, visibleEntries.size)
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

    val togglePause: () -> Unit = {
        if (paused) {
            paused = false
            entries = latestEntries
            pausedPendingCount = 0
            following = true
        } else {
            paused = true
            pausedPendingCount = 0
            following = false
        }
    }

    val clearLogs: () -> Unit = {
        clearGeneration++
        buffer.clear()
        entries = emptyList()
        latestEntries = emptyList()
        pausedPendingCount = 0
        following = !paused
        wake.trySend(Unit)
        Toast.makeText(context, R.string.settings_log_cleared, Toast.LENGTH_SHORT).show()
    }

    val toggleRedact: () -> Unit = {
        redactLogs = !redactLogs
        appSettings.redactLogs = redactLogs
        Log.i(
            "CarO-App",
            "诊断日志脱敏开关：${if (redactLogs) "已开启（隐藏关键信息）" else "已关闭（显示原始日志）"}",
        )
    }

    val gap = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 6.dp else 10.dp
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        // 顶部精简筛选与工具操作栏（保留通道/异常筛选、复制、导出、文件管理、诊断上报全部真实能力）
        if (previewLines == null) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (tab in channelTabs) {
                    val isSelected = selectedChannelId == tab.id
                    ActionButton(
                        text = stringResource(R.string.settings_diag_channel_count, tab.badge, channelCounts[tab.id] ?: 0),
                        modifier = Modifier.widthIn(min = 48.dp).semantics { selected = isSelected },
                        kind = if (isSelected) ActionKind.ACTIVE else ActionKind.NORMAL,
                        onClick = {
                            selectedChannelId = tab.id
                            following = !paused
                        },
                    )
                }
                ActionButton(
                    text = stringResource(R.string.settings_diag_live_warn_only),
                    modifier = Modifier.semantics { selected = warnOnly },
                    kind = if (warnOnly) ActionKind.ACTIVE else ActionKind.NORMAL,
                    onClick = {
                        warnOnly = !warnOnly
                        following = !paused
                    },
                )
                if (!following && !paused && visibleEntries.isNotEmpty()) {
                    ActionButton(
                        text = stringResource(R.string.settings_diag_live_to_bottom),
                        kind = ActionKind.PRIMARY,
                        onClick = { following = true },
                    )
                }
                ActionButton(
                    text = stringResource(R.string.settings_log_copy),
                    enabled = visibleEntries.isNotEmpty(),
                    onClick = {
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
                    },
                )
                ActionButton(
                    text = stringResource(R.string.settings_diag_export_button),
                    enabled = !exporting,
                    onClick = export,
                )
                ActionButton(stringResource(R.string.settings_diag_open_files), onClick = openFiles)
                if (DiagnosticsReporter.enabled) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .alpha(if (reporting) DISABLED_ALPHA else 1f)
                            .dpadFocusRing()
                            .toggleable(
                                value = allowReporting,
                                enabled = !reporting,
                                role = Role.Switch,
                                onValueChange = {
                                    allowReporting = it
                                    appSettings.diagnosticsReportingEnabled = it
                                },
                            )
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.settings_diag_report_toggle_title),
                            style = UiType.action(compact),
                            color = Palette.Text,
                        )
                        PillSwitch(allowReporting, compactOverride = true)
                    }
                    ActionButton(
                        text = stringResource(
                            if (reporting) R.string.settings_diag_report_sending else R.string.settings_diag_report_inline_action,
                        ),
                        kind = ActionKind.PRIMARY,
                        enabled = allowReporting && !reporting,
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
            }
        }

        if (exporting) RowNote(stringResource(R.string.settings_diag_exporting), warn = false)
        exportNote?.let { RowNote(it.text, it.warn) }
        reportResult?.let { result ->
            RowNote(result.message, warn = !result.success)
            result.localCopy?.let { location ->
                RowDescription(stringResource(R.string.diagnostics_local_copy_saved, location))
            }
        }

        // 核心深色终端卡（对照原型 v15 .log-card）
        val cardRadius = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) Dimens.SubCardRadius else Dimens.CardRadius
        val cardShape = RoundedCornerShape(cardRadius)
        val livePulseEnabled = !paused && loaded && LocalDeviceProfile.current.enableUiAnimations
        val dotAlpha = if (livePulseEnabled) {
            val transition = rememberInfiniteTransition(label = "log_live_dot")
            transition.animateFloat(
                initialValue = 1f,
                targetValue = 0.25f,
                animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
                label = "log_dot_alpha",
            )
        } else {
            null
        }
        val dotColor = when {
            paused -> Palette.TerminalWarn
            !loaded -> Palette.TerminalMuted
            else -> Palette.TerminalPositive
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(cardShape)
                .background(Palette.TerminalBg)
                .topEdgeSheen(cardRadius)
                .border(1.dp, Palette.TerminalBorder, cardShape),
        ) {
            // 终端顶栏：脉冲点 + 实时日志 + 摘要 + 右侧（脱敏 / 暂停 / 清空）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Palette.TerminalHeader)
                    .padding(
                        horizontal = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 12.dp else 18.dp,
                        vertical = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 8.dp else 11.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .size(if (scale.tier == ScreenTier.LARGE_TABLET) 10.dp else 8.dp)
                        .graphicsLayer { alpha = dotAlpha?.value ?: 1f }
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = stringResource(R.string.settings_diag_live),
                        style = UiType.settingsRowTitle(scale).copy(fontWeight = FontWeight.Bold),
                        color = Palette.TerminalTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = statusText,
                        style = UiType.footer(true),
                        color = Palette.TerminalMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TerminalActionChip(
                        label = stringResource(
                            if (redactLogs) R.string.settings_log_terminal_redact_on else R.string.settings_log_terminal_redact_off,
                        ),
                        glyph = if (redactLogs) Glyphs.EyeOff else Glyphs.Eye,
                        contentDesc = stringResource(
                            if (redactLogs) R.string.settings_diag_redact_cd_on else R.string.settings_diag_redact_cd_off,
                        ),
                        tint = if (redactLogs) Palette.TerminalAccent else Palette.TerminalWarn,
                        role = Role.Switch,
                        onClick = toggleRedact,
                    )
                    TerminalActionChip(
                        label = stringResource(if (paused) R.string.settings_diag_live_resume else R.string.settings_diag_live_pause),
                        glyph = if (paused) Glyphs.Play else Glyphs.Pause,
                        contentDesc = stringResource(if (paused) R.string.settings_diag_live_resume else R.string.settings_diag_live_pause),
                        tint = if (paused) Palette.TerminalWarn else Palette.TerminalText,
                        onClick = togglePause,
                    )
                    TerminalActionChip(
                        label = stringResource(R.string.settings_log_terminal_clear),
                        glyph = Glyphs.Trash,
                        contentDesc = stringResource(R.string.settings_diag_live_clear),
                        tint = Palette.TerminalMuted,
                        enabled = loaded && previewLines == null,
                        onClick = clearLogs,
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.TerminalDivider))

            if (paused) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(Palette.TerminalWarn.copy(alpha = 0.14f))
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Glyphs.Pause, contentDescription = null, tint = Palette.TerminalWarn, modifier = Modifier.size(14.dp))
                    Text(
                        text = if (pausedPendingCount > 0) {
                            stringResource(R.string.settings_diag_live_paused_pending, pausedPendingCount, visibleEntries.size)
                        } else {
                            stringResource(R.string.settings_log_paused_banner)
                        },
                        style = UiType.footer(true).copy(fontWeight = FontWeight.Medium),
                        color = Palette.TerminalWarn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 日志正文区
            val lineStyle = UiType.settingsTerminal(scale)
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .dpadFocusRing(cardShape)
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
                            if (!listState.canScrollForward && !paused) following = true
                        }
                        true
                    }
                    .focusable(enabled = visibleEntries.isNotEmpty() || !previewLines.isNullOrEmpty()),
            ) {
                if (!previewLines.isNullOrEmpty()) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(previewLines.indices.toList(), key = { it }) { idx ->
                            val raw = previewLines[idx]
                            val lineColor = when {
                                raw.contains("投屏开始") || raw.contains("认证通过") -> Palette.TerminalPositive
                                raw.contains("警告") -> Palette.TerminalWarn
                                else -> Palette.TerminalBody
                            }
                            Text(text = raw, style = lineStyle, color = lineColor)
                        }
                    }
                } else if (visibleEntries.isEmpty()) {
                    val emptyText = when {
                        !loaded -> stringResource(R.string.settings_diag_live_connecting)
                        paused && entries.isEmpty() -> stringResource(R.string.settings_log_paused_empty)
                        entries.isEmpty() -> stringResource(R.string.settings_diag_live_empty)
                        channelFiltered.isEmpty() -> stringResource(R.string.settings_diag_live_channel_empty, selectedChannelBadge)
                        else -> stringResource(R.string.settings_diag_live_no_warn, channelFiltered.size)
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (paused) Glyphs.Pause else Glyphs.Terminal,
                            contentDescription = null,
                            tint = Palette.TerminalMuted.copy(alpha = 0.7f),
                            modifier = Modifier.size(26.dp),
                        )
                        Text(
                            text = emptyText,
                            style = UiType.settingsRowSub(scale),
                            color = Palette.TerminalMuted,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(visibleEntries, key = { it.id }) { entry ->
                            val error = entry.level == 'E' || entry.level == 'F' || entry.level == 'A'
                            val metaColor = when {
                                error -> Palette.OnDanger
                                entry.kind == DiagnosticsReport.LineKind.WARN -> Palette.TerminalWarn
                                entry.kind == DiagnosticsReport.LineKind.MARKER -> Palette.TerminalAccent
                                else -> Palette.TerminalMuted
                            }
                            val line = entry.displayText(redactLogs)
                            val metadataEnd = if (entry.level != null) line.indexOf("] ") + 1 else 0
                            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                if (metadataEnd > 0) {
                                    Text(
                                        text = line.substring(0, metadataEnd),
                                        style = lineStyle.copy(fontWeight = FontWeight.SemiBold),
                                        color = metaColor,
                                        modifier = if (error) {
                                            Modifier
                                                .clip(RoundedCornerShape(Dimens.RadiusMicro))
                                                .background(Palette.Danger)
                                                .padding(horizontal = 4.dp)
                                        } else {
                                            Modifier
                                        },
                                    )
                                }
                                Text(
                                    text = if (metadataEnd > 0) line.substring(metadataEnd + 1) else line,
                                    style = lineStyle,
                                    color = when {
                                        metadataEnd == 0 && !error -> metaColor
                                        entry.kind == DiagnosticsReport.LineKind.WARN -> Palette.TerminalWarn
                                        else -> Palette.TerminalText
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 底部脱敏隐私说明 + 归档摘要（对照原型 `.note`）
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(
                    if (redactLogs) R.string.settings_log_privacy_note else R.string.settings_log_privacy_note_raw,
                ),
                style = UiType.aux(scale),
                color = if (redactLogs) Palette.Faint else Palette.Warn,
                modifier = Modifier.weight(1f),
            )
            if (previewLines == null && archive.currentFileName.isNotEmpty()) {
                Spacer(Modifier.size(12.dp))
                Text(
                    text = stringResource(
                        R.string.settings_diag_archive_path,
                        archive.directoryLabel,
                        archive.currentFileName,
                    ),
                    style = UiType.footer(true),
                    color = Palette.Faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 终端头部深色轻巧操作胶囊（脱敏 / 暂停 / 清空），高对比、热区清晰。 */
@Composable
private fun TerminalActionChip(
    label: String,
    glyph: ImageVector,
    contentDesc: String,
    tint: Color,
    enabled: Boolean = true,
    role: Role = Role.Button,
    onClick: () -> Unit,
) {
    val scale = LocalUiScale.current
    val shape = RoundedCornerShape(Dimens.RadiusXs)
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .heightIn(min = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 32.dp else 36.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressScale(interaction, enabled = enabled, pressedScale = 0.96f)
            .clip(shape)
            .background(Palette.TerminalActionBg)
            .border(0.75.dp, Palette.TerminalDivider, shape)
            .dpadFocusRing(shape)
            .semantics { contentDescription = contentDesc }
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = role,
                onClick = onClick,
            )
            .padding(horizontal = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 8.dp else 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(glyph, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
        Text(
            text = label,
            style = UiType.footer(scale.tier == ScreenTier.ULTRA_WIDE_SHORT).copy(fontWeight = FontWeight.SemiBold),
            color = tint,
            maxLines = 1,
        )
    }
}

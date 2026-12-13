package io.github.dongshull.caro.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.R
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.AudioPreview
import io.github.dongshull.caro.platform.media.AudioStreamChoice
import io.github.dongshull.caro.platform.media.AudioTuning
import io.github.dongshull.caro.platform.media.AudioUsage
import io.github.dongshull.caro.platform.media.CallVolumePolicy
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.PcmPhoneRecord
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/**
 * 设置页「声音（实验）」一组：总开关、声音延后、导航声道和音乐声道（带试听）、已自动改用 AAC 的手机（可以恢复）。
 * 改动在下次连接时生效。
 */
@Composable
internal fun AudioSettingsSection() {
    val context = LocalContext.current
    val prefs = remember(context) { AudioPreferences(context) }
    var micPermGranted by remember(context) {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var micRequestPending by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var micRequestGeneration by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) }
    val requestGeneration = micRequestGeneration
    val micPermLauncher = androidx.compose.runtime.key(requestGeneration) {
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            micPermGranted = granted
            if (micRequestPending && requestGeneration == micRequestGeneration) {
                micRequestPending = false
                prefs.micPermissionAskedAt = System.currentTimeMillis()
                if (granted) {
                    prefs.micEnabled = true
                } else {
                    Log.w("CarO-Audio", "未取得录音权限，麦克风设置未开启")
                    android.widget.Toast.makeText(context, R.string.mic_permission_denied, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    androidx.compose.runtime.LaunchedEffect(micRequestPending) {
        if (micRequestPending) {
            kotlinx.coroutines.delay(30_000)
            micRequestGeneration++
            micRequestPending = false
            Log.w("CarO-Audio", "等待录音权限回调超时")
            android.widget.Toast.makeText(context, R.string.mic_permission_denied, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    val requestMicPermission: () -> Unit = {
        if (!micRequestPending) {
            micRequestPending = true
            try {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } catch (e: RuntimeException) {
                micRequestPending = false
                Log.w("CarO-Audio", "无法申请录音权限", e)
                android.widget.Toast.makeText(context, R.string.mic_permission_denied, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    if (LocalSettingsQuery.current.isBlank()) DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                micPermGranted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    var audioRevision by remember(prefs) { mutableIntStateOf(0) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> audioRevision++ }
        prefs.preferenceStore.registerOnSharedPreferenceChangeListener(listener)
        audioRevision++
        onDispose { prefs.preferenceStore.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val enabled = remember(prefs, audioRevision) { prefs.enabled }
    val micEnabled = remember(prefs, audioRevision) { prefs.micEnabled }
    val (dropBtMusic, dropBtCall) = remember(prefs, audioRevision) {
        prefs.dropCarBluetoothMusic to prefs.dropCarBluetoothCall
    }
    val audioMgr = remember(context) { context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val musicStreamMax = remember(audioMgr) {
        runCatching { audioMgr?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 30 }
            .onFailure { Log.w("CarO-Audio", "无法查询媒体系统音量上限", it) }
            .getOrDefault(30).coerceAtLeast(5)
    }
    val callStreamMax = remember(audioMgr) {
        runCatching { audioMgr?.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL) ?: 30 }
            .onFailure { Log.w("CarO-Audio", "无法查询通话系统音量上限", it) }
            .getOrDefault(30).coerceAtLeast(5)
    }
    val callVolManage = remember(prefs, audioRevision) { prefs.callVolumeManageEnabled }
    val savedMusicBaseline = prefs.musicVolumeBaseline
    val savedCallBaseline = prefs.callVolumeBaseline
    val savedNavigationGain = prefs.navigationGainDb
    // 滑杆拖动时保留手势草稿，结束才写偏好。外部修改已存值时丢弃旧草稿。
    var musicBaseline by remember(prefs, savedMusicBaseline, musicStreamMax) {
        mutableIntStateOf(CallVolumePolicy.clampBaseline(savedMusicBaseline, musicStreamMax))
    }
    var callBaseline by remember(prefs, savedCallBaseline, callStreamMax) {
        mutableIntStateOf(CallVolumePolicy.clampBaseline(savedCallBaseline, callStreamMax))
    }
    var navigationGain by remember(prefs, savedNavigationGain) { mutableIntStateOf(savedNavigationGain) }
    val delay = remember(prefs, audioRevision) { prefs.delayMillis }
    val navigationStream = remember(prefs, audioRevision) { prefs.navigationStream }
    val mediaStream = remember(prefs, audioRevision) { prefs.mediaStream }

    SettingsGroup(stringResource(R.string.settings_audio)) {
        SwitchRow(
            title = stringResource(R.string.settings_audio_enabled),
            summary = stringResource(R.string.settings_audio_enabled_summary),
            checked = enabled,
            description = stringResource(R.string.settings_audio_hint),
            iconSpec = SettingsItemSpec.AUDIO_ENABLED,
        ) {
            prefs.enabled = it
        }
        SwitchRow(
            title = stringResource(R.string.settings_audio_call_vol_manage),
            summary = stringResource(R.string.settings_audio_call_vol_manage_summary),
            checked = callVolManage,
            description = stringResource(R.string.settings_audio_call_vol_manage_hint),
            iconSpec = SettingsItemSpec.AUDIO_CALL_VOL_MANAGE,
        ) {
            prefs.callVolumeManageEnabled = it
        }
        if (callVolManage) {
            VolumeBaselineSliderRow(
                title = stringResource(R.string.settings_audio_music_baseline),
                summary = stringResource(R.string.settings_audio_music_baseline_summary, musicStreamMax),
                value = musicBaseline,
                max = musicStreamMax,
                iconSpec = SettingsItemSpec.AUDIO_MUSIC_BASELINE,
                onValueChange = { musicBaseline = it },
                onValueChangeFinished = { prefs.musicVolumeBaseline = musicBaseline },
            )
            VolumeBaselineSliderRow(
                title = stringResource(R.string.settings_audio_call_baseline),
                summary = stringResource(R.string.settings_audio_call_baseline_summary, callStreamMax),
                value = callBaseline,
                max = callStreamMax,
                iconSpec = SettingsItemSpec.AUDIO_CALL_BASELINE,
                onValueChange = { callBaseline = it },
                onValueChangeFinished = { prefs.callVolumeBaseline = callBaseline },
            )
        }
        SettingsFold(stringResource(R.string.settings_fold_audio)) {
            SwitchRow(
                title = stringResource(R.string.settings_mic_enabled),
                summary = stringResource(R.string.settings_mic_hint),
                checked = micEnabled,
                note = if (micEnabled) {
                    stringResource(if (micPermGranted) R.string.settings_mic_permission_granted else R.string.settings_mic_permission_missing)
                } else {
                    null
                },
                noteWarn = micEnabled && !micPermGranted,
                onNoteClick = if (micEnabled && !micPermGranted) requestMicPermission else null,
                enabled = !micRequestPending,
                iconSpec = SettingsItemSpec.AUDIO_MIC_ENABLED,
            ) {
                if (it && !micPermGranted) requestMicPermission() else prefs.micEnabled = it
            }
            SwitchRow(
                title = stringResource(R.string.settings_audio_drop_bt_music),
                summary = stringResource(R.string.settings_audio_drop_bt_music_summary),
                checked = dropBtMusic,
                description = stringResource(R.string.settings_audio_drop_bt_music_hint),
                iconSpec = SettingsItemSpec.AUDIO_DROP_BT_MUSIC,
            ) {
                prefs.dropCarBluetoothMusic = it
            }
            val delays = AudioPreferences.DELAY_CHOICES
            val autoLabel = stringResource(R.string.settings_audio_stream_auto)
            val delayLabel = if (delay == 0) stringResource(R.string.settings_audio_delay_min) else stringResource(R.string.settings_audio_delay_plus, delay)
            val navLabel = if (navigationStream == AudioStreamChoice.AUTO) autoLabel else stringResource(R.string.settings_audio_stream_channel, navigationStream)
            val mediaLabel = if (mediaStream == AudioStreamChoice.AUTO) autoLabel else stringResource(R.string.settings_audio_stream_channel, mediaStream)
            ExpandableAdvancedSection(
                title = stringResource(R.string.settings_audio_advanced_title),
                summary = stringResource(R.string.settings_audio_advanced_summary, delayLabel, navLabel, mediaLabel),
            ) {
                SwitchRow(
                    title = stringResource(R.string.settings_audio_drop_bt_call),
                    summary = stringResource(R.string.settings_audio_drop_bt_call_summary),
                    checked = dropBtMusic && dropBtCall,
                    enabled = dropBtMusic,
                    description = stringResource(R.string.settings_audio_drop_bt_call_hint),
                    iconSpec = SettingsItemSpec.AUDIO_DROP_BT_CALL,
                ) {
                    prefs.dropCarBluetoothCall = it
                }
                if (!enabled && settingsMatch("声音 音频 声道")) {
                    GroupRow {
                        DetailNote(stringResource(R.string.settings_audio_disabled_note), warn = false)
                    }
                }
                Column(Modifier.fillMaxWidth()) {
                    val delayChoices = (delays + delay).distinct()
                    ChoiceRow(
                        title = stringResource(R.string.settings_audio_delay),
                        summary = stringResource(R.string.settings_audio_delay_summary),
                        options = delayChoices.map {
                            if (it == 0) stringResource(R.string.settings_audio_delay_min) else stringResource(R.string.settings_audio_delay_plus, it)
                        },
                        selected = delayChoices.indexOf(delay),
                        description = stringResource(R.string.settings_audio_delay_hint),
                        iconSpec = SettingsItemSpec.AUDIO_DELAY,
                    ) { index ->
                        prefs.delayMillis = delayChoices[index]
                    }
                    StreamRow(
                        title = stringResource(R.string.settings_audio_navigation_stream),
                        summary = stringResource(R.string.settings_audio_navigation_stream_summary),
                        description = stringResource(R.string.settings_audio_navigation_stream_hint),
                        usage = AudioUsage.NAVIGATION,
                        selected = navigationStream,
                        lowLatency = prefs.lowLatency,
                        iconSpec = SettingsItemSpec.AUDIO_NAV_STREAM,
                    ) {
                        prefs.navigationStream = it
                    }
                    GainRow(
                        title = stringResource(R.string.settings_audio_navigation_gain),
                        summary = stringResource(R.string.settings_audio_navigation_gain_summary),
                        description = stringResource(R.string.settings_audio_navigation_gain_hint),
                        value = navigationGain,
                        iconSpec = SettingsItemSpec.AUDIO_NAV_GAIN,
                        onValueChange = { navigationGain = it },
                        onValueChangeFinished = { prefs.navigationGainDb = navigationGain },
                    )
                    StreamRow(
                        title = stringResource(R.string.settings_audio_media_stream),
                        summary = stringResource(R.string.settings_audio_media_stream_summary),
                        description = stringResource(R.string.settings_audio_media_stream_hint),
                        usage = AudioUsage.MEDIA,
                        selected = mediaStream,
                        lowLatency = prefs.lowLatency,
                        iconSpec = SettingsItemSpec.AUDIO_MEDIA_STREAM,
                    ) {
                        prefs.mediaStream = it
                    }
                }
            }
        }
    }
}

@Composable
internal fun AacFallbackDiagnostics() {
    val context = LocalContext.current
    val prefs = remember(context) { AudioPreferences(context) }
    var fallbacks by remember(prefs) { mutableStateOf(prefs.pcmFallbacks().records.filter { it.useAac }) }
    val title = stringResource(R.string.settings_audio_fallback_title)
    if (fallbacks.isNotEmpty() && settingsMatch(SettingsItemSpec.DIAG_AAC_FALLBACK, title, "AAC PCM 音频回退")) {
        IconGroupRow(iconSpec = SettingsItemSpec.DIAG_AAC_FALLBACK) {
            RowHeader(title, stringResource(R.string.settings_audio_fallback_help))
            for (record in fallbacks) {
                FallbackRow(record) {
                    prefs.forgetPcmFallback(record.key)
                    fallbacks = prefs.pcmFallbacks().records.filter { it.useAac }
                }
            }
        }
    }
}

/** 一台改用 AAC 的手机：名字、编号前 6 位、原因、记下的日期，右边「恢复 PCM」。 */
@Composable
private fun FallbackRow(record: PcmPhoneRecord, onReset: () -> Unit) {
    val name = record.name ?: stringResource(R.string.settings_audio_fallback_unnamed)
    val date = remember(record.updatedAtMillis) { DateFormat.getDateInstance(DateFormat.SHORT).format(Date(record.updatedAtMillis)) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowDescription(
            stringResource(R.string.settings_audio_fallback_item, name, record.key.take(6), record.lastFailure ?: "", date),
            Modifier.weight(1f),
            color = Palette.Text,
        )
        Spacer(Modifier.width(12.dp))
        ActionButton(stringResource(R.string.settings_audio_fallback_reset), onClick = onReset)
    }
}

/** 上次试听的结果；[warn] 为 true 时（被拒、放不出来）用提醒色。 */
private class PreviewNote(val text: String, val warn: Boolean)

/**
 * 一路声音放到哪个声道：名称 / 说明 / 上次试听的结果，右边「试听」；下面一排能左右滑的「自动 1 2 … 20」。
 * 试听和正式播放用同一个建音轨函数（[AudioPreview]），听到的就是连上以后走的路；换了声道就清掉上次的结果。
 */
@Composable
private fun StreamRow(
    title: String,
    summary: String,
    description: String,
    usage: AudioUsage,
    selected: Int,
    lowLatency: Boolean,
    iconSpec: SettingsItemSpec,
    onSelect: (Int) -> Unit,
) {
    if (!settingsMatch(iconSpec, title, summary, description)) return
    val appContext = LocalContext.current.applicationContext
    val main = remember { Handler(Looper.getMainLooper()) }
    var previewing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<PreviewNote?>(null) }
    IconGroupRow(iconSpec = iconSpec, spacing = if (LocalCompact.current) 8.dp else 10.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                RowHeader(title, description, summary = summary)
                note?.let { RowNote(it.text, warn = it.warn) }
            }
            Spacer(Modifier.width(12.dp))
            ActionButton(
                stringResource(if (previewing) R.string.settings_audio_preview_playing else R.string.settings_audio_preview),
                enabled = !previewing,
                onClick = {
                    previewing = true
                    note = null
                    AudioPreview.play(usage, selected, lowLatency) { result ->
                        Log.i(
                            PREVIEW_TAG,
                            "试听${usage.label}：声道 ${AudioStreamChoice.label(result.stream)}，" +
                                result.route.ifEmpty { "按用途建" } + (result.error?.let { "；放不出来：$it" } ?: ""),
                        )
                        main.post {
                            previewing = false
                            note = previewNote(appContext, result)
                        }
                    }
                },
            )
        }
        StreamChips(selected) {
            note = null
            onSelect(it)
        }
    }
}

/** 音乐/通话音量基线滑条：按车机对应流实际最大格数动态校准范围，松手立即保存生效。 */
@Composable
private fun VolumeBaselineSliderRow(
    title: String,
    summary: String,
    value: Int,
    max: Int,
    iconSpec: SettingsItemSpec,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    if (!settingsMatch(iconSpec, title, summary)) return
    val compact = LocalCompact.current
    val safeMax = max.coerceAtLeast(1)
    IconGroupRow(iconSpec = iconSpec) {
        RowHeader(title, help = null, summary = summary)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (compact) 4.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Slider(
                value = value.coerceIn(0, safeMax).toFloat(),
                onValueChange = { onValueChange(it.roundToInt().coerceIn(0, safeMax)) },
                valueRange = 0f..safeMax.toFloat(),
                steps = (safeMax - 1).coerceAtLeast(0),
                onValueChangeFinished = onValueChangeFinished,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = Palette.On,
                    activeTrackColor = Palette.On,
                    inactiveTrackColor = Palette.SegmentBackground,
                ),
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.settings_audio_baseline_value, value.coerceIn(0, safeMax)),
                style = UiType.option(compact),
                color = Palette.Text,
                modifier = Modifier.widthIn(min = if (compact) 56.dp else 68.dp),
            )
        }
    }
}

/** 导航播报数字增益：每 1 dB 一档滑杆（0 为关），松手才保存。 */
@Composable
private fun GainRow(
    title: String,
    summary: String,
    description: String,
    value: Int,
    iconSpec: SettingsItemSpec,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    if (!settingsMatch(iconSpec, title, summary, description)) return
    val compact = LocalCompact.current
    val max = AudioTuning.MAX_NAVIGATION_GAIN_DB
    IconGroupRow(iconSpec = iconSpec) {
        RowHeader(title, description, summary = summary)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (compact) 4.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Slider(
                value = value.toFloat(),
                onValueChange = { onValueChange(it.roundToInt().coerceIn(0, max)) },
                valueRange = 0f..max.toFloat(),
                steps = max - 1,
                onValueChangeFinished = onValueChangeFinished,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = Palette.On,
                    activeTrackColor = Palette.On,
                    inactiveTrackColor = Palette.SegmentBackground,
                ),
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = if (value == 0) {
                    stringResource(R.string.settings_audio_navigation_gain_off)
                } else {
                    stringResource(R.string.settings_audio_navigation_gain_plus, value)
                },
                style = UiType.option(compact),
                color = Palette.Text,
                modifier = Modifier.widthIn(min = if (compact) 56.dp else 68.dp),
            )
        }
    }
}

private fun previewNote(context: Context, result: AudioPreview.Result): PreviewNote = when {
    result.error != null -> PreviewNote(context.getString(R.string.settings_audio_preview_failed, result.error), warn = true)
    result.streamRejected -> PreviewNote(context.getString(R.string.settings_audio_preview_rejected, result.stream), warn = true)
    result.stream == AudioStreamChoice.AUTO -> PreviewNote(context.getString(R.string.settings_audio_preview_auto), warn = false)
    else -> PreviewNote(context.getString(R.string.settings_audio_preview_stream, result.stream), warn = false)
}

/** 一排能左右滑的声道：「自动」和 1～20 号，选中的蓝底加粗。打开时滚到选中的那个附近。 */
@Composable
private fun StreamChips(selected: Int, onSelect: (Int) -> Unit) {
    val compact = LocalCompact.current
    val choices = remember { listOf(AudioStreamChoice.AUTO) + (AudioStreamChoice.MIN..AudioStreamChoice.MAX) }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (choices.indexOf(selected) - 2).coerceAtLeast(0))
    val auto = stringResource(R.string.settings_audio_stream_auto)
    LazyRow(
        state = state,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.RadiusSm))
            .background(Palette.SegmentBackground)
            .padding(3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(choices, key = { it }) { value ->
            val on = value == selected
            val chipShape = RoundedCornerShape(Dimens.RadiusXs)
            val interactionSource = remember { MutableInteractionSource() }
            val chipBg = uiAnimateColor(
                targetValue = if (on) Palette.SegmentSelected else Color.Transparent,
                durationMillis = 150,
                label = "stream_chip_bg",
            )
            val chipFg = uiAnimateColor(
                targetValue = if (on) Palette.Text else Palette.Text2,
                durationMillis = 150,
                label = "stream_chip_fg",
            )
            Box(
                Modifier
                    .width(CHIP_WIDTH)
                    .heightIn(min = 48.dp)
                    .clip(chipShape)
                    .background(chipBg)
                    .then(if (on) Modifier.border(1.dp, Palette.SegmentSelectedBorder, chipShape) else Modifier)
                    .dpadFocusRing(chipShape)
                    .selectable(
                        selected = on,
                        interactionSource = interactionSource,
                        indication = LocalIndication.current,
                        role = Role.RadioButton,
                    ) { onSelect(value) }
                    .padding(vertical = if (compact) 5.dp else 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (value == AudioStreamChoice.AUTO) auto else value.toString(),
                    style = UiType.option(compact).copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
                    color = chipFg,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 试听结果写进声音那一路的日志（和播放同一个标签）。 */
private const val PREVIEW_TAG = "CarO-Audio"

/** 每个声道格子的宽度：「自动」两个字也放得下。 */
private val CHIP_WIDTH = 52.dp

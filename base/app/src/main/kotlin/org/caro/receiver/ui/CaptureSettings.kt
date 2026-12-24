package org.caro.receiver.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.caro.receiver.R
import org.caro.receiver.audio.MicPermission
import org.caro.receiver.core.dmsdp.audio.AudioCodec
import org.caro.receiver.settings.*
import kotlin.reflect.KMutableProperty0

internal fun requestRecording(enabled: Boolean, granted: Boolean) = enabled && !granted

@Composable
internal fun MicSetting(prefs: AudioPreferences) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(prefs.micEnabled) }
    var granted by remember { mutableStateOf(MicPermission.granted(context)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    val request = {
        prefs.micPermissionAsked = true
        launcher.launch(Manifest.permission.RECORD_AUDIO)
    }
    SwitchRow(stringResource(R.string.settings_mic_enabled), enabled, stringResource(R.string.settings_mic_hint),
        note = stringResource(if (granted) R.string.settings_mic_permission_granted else R.string.settings_mic_permission_missing),
        noteWarn = !granted, onNoteClick = if (granted) null else request) {
        enabled = it
        prefs.micEnabled = it
        granted = MicPermission.granted(context)
        if (requestRecording(it, granted)) request()
    }
}

@Composable
private fun DebugSwitch(title: Int, hint: Int, pref: KMutableProperty0<Boolean>) {
    var value by remember { mutableStateOf(pref.get()) }
    SwitchRow(stringResource(title), value, stringResource(hint)) {
        value = it
        pref.set(it)
    }
}

@Composable
internal fun AudioOptions(prefs: AudioPreferences) {
    var aac by remember { mutableStateOf(prefs.codec == AudioCodec.AAC) }
    ChoiceRow(stringResource(R.string.settings_audio_codec), listOf("PCM", "AAC"), if (aac) 1 else 0) {
        aac = it == 1
        prefs.codec = if (aac) AudioCodec.AAC else AudioCodec.PCM
    }
    DebugSwitch(R.string.settings_audio_multi_bus, R.string.settings_audio_multi_bus_hint, prefs::multiBus)
    DebugSwitch(R.string.settings_audio_low_latency, R.string.settings_audio_low_latency_hint, prefs::lowLatency)
    DebugSwitch(R.string.settings_mic_profile, R.string.settings_mic_profile_pcm, prefs::micDeclareProfile)
}

@Composable
internal fun FramePacingSetting() {
    val context = LocalContext.current
    val prefs = remember { VideoPreferences(context) }
    DebugSwitch(R.string.settings_video_frame_pacing, R.string.settings_video_frame_pacing_hint, prefs::framePacing)
    DebugSwitch(R.string.settings_wireless_buffer, R.string.settings_wireless_buffer_hint, prefs::smallWirelessBuffer)
    DebugSwitch(R.string.settings_video_jitter_buffer, R.string.settings_video_jitter_buffer_hint, prefs::jitterBuffer)
}

@Composable
internal fun BeaconOptions() {
    val context = LocalContext.current
    val prefs = remember { WirelessPreferences(context) }
    DebugSwitch(R.string.settings_wireless_gatt, R.string.settings_wireless_gatt_hint, prefs::gattServer)
    val choices = WirelessPreferences.REPUBLISH_CHOICES
    var interval by remember { mutableIntStateOf(prefs.republishSeconds) }
    ChoiceRow(stringResource(R.string.settings_wireless_republish),
        choices.map { if (it == 0) stringResource(R.string.settings_wireless_republish_off)
            else stringResource(R.string.settings_wireless_republish_seconds, it) },
        choices.indexOf(interval), stringResource(R.string.settings_wireless_republish_hint)) {
        interval = choices[it]
        prefs.republishSeconds = interval
    }
}

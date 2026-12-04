package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.host.CarOHostLocator
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.settings.MediaKeyPreferences

/**
 * 设置页「方向盘按键」一组：
 * - 切歌与播放控制（默认开）；
 * - 方向盘语音键唤醒手机语音助手（默认关，避免抢占车机原厂语音）；
 * - 方向盘接听/挂断/耳机键控制手机通话（默认关，避免抢占车机蓝牙通话）。
 */
@Composable
internal fun MediaKeySettingsSection() {
    val context = LocalContext.current
    val prefs = remember(context) { MediaKeyPreferences(context) }
    var musicEnabled by remember { mutableStateOf(prefs.enabled) }
    var voiceEnabled by remember { mutableStateOf(prefs.voiceKeysEnabled) }
    var callEnabled by remember { mutableStateOf(prefs.callKeysEnabled) }

    SettingsGroup(stringResource(R.string.settings_media_keys)) {
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_enabled),
            summary = stringResource(R.string.settings_media_keys_summary),
            checked = musicEnabled,
            description = stringResource(R.string.settings_media_keys_hint),
        ) {
            musicEnabled = it
            prefs.enabled = it
            CarOHostLocator.hostOrNull(context)?.hiCarRuntime?.syncMediaKeysPreferences()
        }
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_voice_title),
            summary = stringResource(R.string.settings_media_keys_voice_summary),
            checked = voiceEnabled,
            description = stringResource(R.string.settings_media_keys_voice_hint),
        ) {
            voiceEnabled = it
            prefs.voiceKeysEnabled = it
            CarOHostLocator.hostOrNull(context)?.hiCarRuntime?.syncMediaKeysPreferences()
        }
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_call_title),
            summary = stringResource(R.string.settings_media_keys_call_summary),
            checked = callEnabled,
            description = stringResource(R.string.settings_media_keys_call_hint),
        ) {
            callEnabled = it
            prefs.callKeysEnabled = it
            CarOHostLocator.hostOrNull(context)?.hiCarRuntime?.syncMediaKeysPreferences()
        }
    }
}

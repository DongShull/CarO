package org.caro.receiver.ui

import android.content.Context
import org.caro.receiver.audio.MicPermission
import org.caro.receiver.settings.VideoPreferences
import org.caro.receiver.settings.WiredNetworkPreferences
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.settings.AudioPreferences
import org.caro.receiver.settings.ClarityPreferences
import org.caro.receiver.settings.MediaKeyPreferences
import org.caro.receiver.settings.PendingSetting
import org.caro.receiver.settings.WirelessPreferences
import org.caro.receiver.wifi.CarHotspotAutoPreferences
import org.caro.receiver.wifi.ScanPausePreferences

/** 读出「下次连接才生效」的各项设置现在的值，进出设置页各读一次，对比看改了什么（见 [ReconnectReminder]）。 */
fun pendingSettingsSnapshot(context: Context, settings: AppSettings): Map<PendingSetting, String> {
    val audio = AudioPreferences(context)
    val wireless = WirelessPreferences(context)
    return PendingSetting.values().associateWith { key ->
        when (key) {
            PendingSetting.FPS -> settings.fps.toString()
            PendingSetting.UI_SCALE -> if (settings.desktopMode == org.caro.receiver.core.session.DesktopMode.MIRROR) {
                settings.uiScalePercent.toString()
            } else ""
            PendingSetting.FUSION_DPI -> if (settings.desktopMode != org.caro.receiver.core.session.DesktopMode.MIRROR) {
                settings.fusionDpi.toString()
            } else ""
            PendingSetting.CLARITY -> ClarityPreferences(context).clarity.key
            PendingSetting.DESKTOP_MODE -> if (settings.desktopMode == org.caro.receiver.core.session.DesktopMode.MIRROR) {
                listOf(settings.desktopMode, org.caro.receiver.startup.BootStart.canDrawOverlays(context),
                    settings.independentLayout, settings.expandIndependent).joinToString()
            } else settings.desktopMode.name
            PendingSetting.FULL_SCREEN -> settings.fullScreen.toString()
            PendingSetting.MEDIA_KEYS -> MediaKeyPreferences(context).anyEnabled.toString()
            PendingSetting.BLUETOOTH_ADDRESS -> settings.manualBluetoothAddress.orEmpty()
            PendingSetting.MODEL_ID -> settings.modelIdOverride
            PendingSetting.AUDIO_ENABLED -> audio.enabled.toString()
            PendingSetting.AUDIO_DELAY -> audio.delayMillis.toString()
            PendingSetting.NAVIGATION_STREAM -> audio.navigationStream.toString()
            PendingSetting.MEDIA_STREAM -> audio.mediaStream.toString()
            PendingSetting.NAV_GAIN -> (audio.navigationGainDb).toString()
            PendingSetting.WIRED_MODE -> (WiredNetworkPreferences(context).mode).toString()
            PendingSetting.MIC -> (audio.micEnabled to MicPermission.granted(context)).toString()
            PendingSetting.PROFILE -> (audio.micDeclareProfile).toString()
            PendingSetting.CODEC -> (audio.codec to audio.pcmFallbacks().aacPhones()).toString()
            PendingSetting.BUS -> (audio.multiBus).toString()
            PendingSetting.LATENCY -> (audio.lowLatency).toString()
            PendingSetting.PACING -> (VideoPreferences(context).framePacing).toString()
            PendingSetting.GATT -> (wireless.gattServer).toString()
            PendingSetting.BEACON -> (wireless.republishSeconds).toString()
            PendingSetting.WIRELESS_MODE -> "${wireless.wifiDirect}/${wireless.carHotspot}"
            PendingSetting.CAR_HOTSPOT_NAME -> wireless.carHotspotName
            PendingSetting.CAR_HOTSPOT_PASSWORD -> wireless.carHotspotPassword
            PendingSetting.CAR_HOTSPOT_BAND -> wireless.carHotspotFiveGhz.toString()
            PendingSetting.CAR_HOTSPOT_AUTO -> CarHotspotAutoPreferences(context).enabled.toString()
            PendingSetting.SCAN_PAUSE -> ScanPausePreferences(context).enabled.toString()
            PendingSetting.BRAND_PROFILE -> org.caro.receiver.settings.BrandProfileStore.snapshotForReconnect(context)
        }
    }
}

/** 设置页上这一项的名字。 */
private fun PendingSetting.label(): Int = when (this) {
    PendingSetting.FPS -> R.string.settings_fps
    PendingSetting.UI_SCALE -> R.string.settings_ui_scale
    PendingSetting.FUSION_DPI -> R.string.settings_fusion_dpi
    PendingSetting.CLARITY -> R.string.settings_clarity
    PendingSetting.DESKTOP_MODE -> R.string.mirror_preferences
    PendingSetting.FULL_SCREEN -> R.string.settings_full_screen
    PendingSetting.MEDIA_KEYS -> R.string.settings_media_keys
    PendingSetting.BLUETOOTH_ADDRESS -> R.string.settings_bt
    PendingSetting.MODEL_ID -> R.string.settings_model_id
    PendingSetting.AUDIO_ENABLED -> R.string.settings_audio_enabled
    PendingSetting.AUDIO_DELAY -> R.string.settings_audio_delay
    PendingSetting.NAVIGATION_STREAM -> R.string.settings_audio_navigation_stream
    PendingSetting.MEDIA_STREAM -> R.string.settings_audio_media_stream
    PendingSetting.NAV_GAIN -> R.string.settings_audio_navigation_gain
    PendingSetting.WIRED_MODE -> R.string.settings_wired_mode
    PendingSetting.MIC -> R.string.settings_mic_enabled
    PendingSetting.PROFILE -> R.string.settings_mic_profile
    PendingSetting.CODEC -> R.string.settings_audio_codec
    PendingSetting.BUS -> R.string.settings_audio_multi_bus
    PendingSetting.LATENCY -> R.string.settings_audio_low_latency
    PendingSetting.PACING -> R.string.settings_video_frame_pacing
    PendingSetting.GATT -> R.string.settings_wireless_gatt
    PendingSetting.BEACON -> R.string.settings_wireless_republish
    PendingSetting.WIRELESS_MODE -> R.string.settings_wireless_mode
    PendingSetting.CAR_HOTSPOT_NAME -> R.string.settings_car_hotspot_name
    PendingSetting.CAR_HOTSPOT_PASSWORD -> R.string.settings_car_hotspot_password
    PendingSetting.CAR_HOTSPOT_BAND -> R.string.settings_car_hotspot_band
    PendingSetting.CAR_HOTSPOT_AUTO -> R.string.settings_car_hotspot_auto
    PendingSetting.SCAN_PAUSE -> R.string.settings_scan_pause
    PendingSetting.BRAND_PROFILE -> R.string.settings_brand_profile
}

/** 从设置页回到首页时：改了的这几项，正在进行的连接用不上，要重新连接。[projecting] 为真时说「断开后重连」，否则说「停止再开始」。 */
@Composable
fun ReconnectReminderDialog(changed: List<PendingSetting>, projecting: Boolean, onDismiss: () -> Unit) {
    val names = changed.map { stringResource(it.label()) }.joinToString("、")
    DialogCard(
        title = stringResource(R.string.reconnect_reminder_title),
        onDismiss = onDismiss,
        dismissOnClickOutside = true,
        buttons = {
            ActionButton(
                stringResource(R.string.reconnect_reminder_ok),
                onClick = onDismiss,
                kind = ActionKind.PRIMARY,
            )
        },
    ) {
        DialogText(
            stringResource(if (projecting) R.string.reconnect_reminder_projecting else R.string.reconnect_reminder_waiting, names),
        )
    }
}

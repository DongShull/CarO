package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit

/**
 * 方向盘按键转发开关（单独一个 SharedPreferences 文件），任意线程可读写：
 * - [enabled]：音乐媒体键（播放/暂停/上下首/快进退），默认开；
 * - [voiceKeysEnabled]：方向盘语音键（`VOICE_ASSIST` / `ASSIST`）唤醒手机语音助手，默认关以免抢占车机自带语音；
 * - [callKeysEnabled]：方向盘接听/挂断/耳机键（`CALL` / `ENDCALL` / `HEADSETHOOK`）控制手机通话，默认关。
 *
 * 任一开关开启时，投屏协商阶段即向手机声明按键输入能力；已建立按键通道的连接里切换子开关实时生效。
 */
class MediaKeyPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    var voiceKeysEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_VOICE_ENABLED, value) }

    var callKeysEnabled: Boolean
        get() = prefs.getBoolean(KEY_CALL_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_CALL_ENABLED, value) }

    /** 只要有任意一类方向盘按键开启，连接协商时就向手机声明按键能力。 */
    val anyEnabled: Boolean
        get() = enabled || voiceKeysEnabled || callKeysEnabled

    /** 用于判断连接协商所依赖的“是否声明按键”是否发生变化。 */
    fun snapshotKey(): String = "$enabled|$voiceKeysEnabled|$callKeysEnabled"

    private companion object {
        const val FILE = "openhc-media-keys"
        const val KEY_ENABLED = "enabled"
        const val KEY_VOICE_ENABLED = "voice_keys_enabled"
        const val KEY_CALL_ENABLED = "call_keys_enabled"
    }
}

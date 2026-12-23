package io.github.dongshull.caro.settings

import android.content.Context
import androidx.core.content.edit
import io.github.dongshull.caro.platform.media.WheelAction
import io.github.dongshull.caro.platform.media.WheelKey
import io.github.dongshull.caro.platform.media.WheelKeyConfigSnapshot
import io.github.dongshull.caro.platform.media.WheelKeyPreset

/**
 * 方向盘按键转发与自定义映射配置（单独一个 SharedPreferences 文件，HiCar + CarPlay 通用），任意线程可读写：
 * - [enabled]：音乐媒体键（播放/暂停/上下首/快进退），默认开；
 * - [voiceKeysEnabled]：方向盘语音键唤醒手机语音助手（小艺 / Siri），默认开（配合双击模式，不拦截原车单按小迪）；
 * - [doublePressVoice]：语音键双击模式（默认开：单击完全不拦截交还原车小迪，快速双击 550ms 内发 Type 2 唤醒小艺）；
 * - [voiceLongPressOnly]：比亚迪语音键仅响应长按（312/328），保留短按给原车「你好小迪」；
 * - [callKeysEnabled]：方向盘接听/挂断/耳机键控制手机通话，默认关；
 * - [customBindings]：车主通过按键学习绑定的自定义物理键 → 标准动作映射。
 */
class MediaKeyPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var starGestures: Boolean
        get() = prefs.getBoolean("star_gestures", false)
        set(value) = prefs.edit { putBoolean("star_gestures", value) }

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    var voiceKeysEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_VOICE_ENABLED, value) }

    var doublePressVoice: Boolean
        get() = prefs.getBoolean(KEY_DOUBLE_PRESS_VOICE, true)
        set(value) = prefs.edit { putBoolean(KEY_DOUBLE_PRESS_VOICE, value) }

    var voiceLongPressOnly: Boolean
        get() = prefs.getBoolean(KEY_VOICE_LONG_ONLY, false)
        set(value) = prefs.edit { putBoolean(KEY_VOICE_LONG_ONLY, value) }

    /** 投屏期间屏蔽原车语音（吃掉方向盘语音键事件，避免双击/短按顺带唤醒原车「你好小迪」），默认关。 */
    var blockCarVoiceDuringProjection: Boolean
        get() = prefs.getBoolean(KEY_BLOCK_CAR_VOICE, false)
        set(value) = prefs.edit { putBoolean(KEY_BLOCK_CAR_VOICE, value) }

    var callKeysEnabled: Boolean
        get() = prefs.getBoolean(KEY_CALL_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_CALL_ENABLED, value) }

    /** 读取全部已学习的自定义方向盘物理键映射。 */
    fun customBindings(): Map<WheelAction, WheelKey> {
        val map = LinkedHashMap<WheelAction, WheelKey>()
        for (action in WheelAction.entries) {
            val key = WheelKey.parse(prefs.getString(bindingPrefKey(action), null))
            if (key != null) map[action] = key
        }
        return map
    }

    /** 保存或清除某个动作的自定义物理键；若新键与其它动作冲突，自动清掉旧占用避免冲突。 */
    fun setCustomBinding(action: WheelAction, key: WheelKey?) {
        prefs.edit {
            if (key == null) {
                remove(bindingPrefKey(action))
            } else {
                for (other in WheelAction.entries) {
                    if (other == action) continue
                    val existing = WheelKey.parse(prefs.getString(bindingPrefKey(other), null))
                    if (existing != null && existing.matches(key.keyCode, key.scanCode, key.device)) {
                        remove(bindingPrefKey(other))
                    }
                }
                putString(bindingPrefKey(action), key.serialize())
            }
        }
    }

    /** 清除全部自定义映射，恢复默认内置按键识别。 */
    fun clearAllCustomBindings() {
        prefs.edit {
            for (action in WheelAction.entries) remove(bindingPrefKey(action))
        }
    }

    /** 读取完整配置快照，用于识别当前是否匹配内置预设。 */
    fun configSnapshot(): WheelKeyConfigSnapshot = WheelKeyConfigSnapshot(
        mediaKeysEnabled = enabled,
        voiceKeysEnabled = voiceKeysEnabled,
        doublePressVoice = doublePressVoice,
        voiceLongPressOnly = voiceLongPressOnly,
        blockCarVoiceDuringProjection = blockCarVoiceDuringProjection,
        callKeysEnabled = callKeysEnabled,
        starGestures = starGestures,
        customBindings = customBindings(),
    )

    /** 套用一套方向盘预设（一次性原子写入开关与该预设的推荐绑定，套用后用户可继续自由修改或学习）。 */
    fun applyPreset(preset: WheelKeyPreset) {
        val cfg = preset.config
        prefs.edit {
            putBoolean(KEY_ENABLED, cfg.mediaKeysEnabled)
            putBoolean(KEY_VOICE_ENABLED, cfg.voiceKeysEnabled)
            putBoolean(KEY_DOUBLE_PRESS_VOICE, cfg.doublePressVoice)
            putBoolean(KEY_VOICE_LONG_ONLY, cfg.voiceLongPressOnly)
            putBoolean(KEY_BLOCK_CAR_VOICE, cfg.blockCarVoiceDuringProjection)
            putBoolean(KEY_CALL_ENABLED, cfg.callKeysEnabled)
            putBoolean("star_gestures", cfg.starGestures)
            for (action in WheelAction.entries) {
                val bound = cfg.customBindings[action]
                if (bound != null) {
                    putString(bindingPrefKey(action), bound.serialize())
                } else {
                    remove(bindingPrefKey(action))
                }
            }
        }
    }

    /** 只要有任意一类方向盘按键或自定义映射开启，连接协商时就向手机声明按键能力。 */
    val anyEnabled: Boolean
        get() = enabled || voiceKeysEnabled || callKeysEnabled || customBindings().isNotEmpty()

    /** 用于判断连接协商所依赖的“是否声明按键”是否发生变化。 */
    fun snapshotKey(): String = "$enabled|$voiceKeysEnabled|$callKeysEnabled|${customBindings().size}"

    private fun bindingPrefKey(action: WheelAction): String = "$KEY_BINDING_PREFIX${action.id}"

    private companion object {
        const val FILE = "caro-media-keys"
        const val KEY_ENABLED = "enabled"
        const val KEY_VOICE_ENABLED = "voice_keys_enabled"
        const val KEY_DOUBLE_PRESS_VOICE = "voice_double_press"
        const val KEY_VOICE_LONG_ONLY = "voice_long_press_only"
        const val KEY_BLOCK_CAR_VOICE = "voice_block_car_during_projection"
        const val KEY_CALL_ENABLED = "call_keys_enabled"
        const val KEY_BINDING_PREFIX = "custom_bind_"
    }
}

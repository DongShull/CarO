package io.github.dongshull.caro.platform.media

/**
 * 方向盘物理按键唯一标识（借鉴 DiPlay `WheelKey`）：按 `(keyCode, scanCode, device)` 区分不同硬件按键。
 * 纯 Kotlin 逻辑，不依赖安卓类，可在 JVM 单元测试中直接验证。
 */
data class WheelKey(
    val keyCode: Int,
    val scanCode: Int = 0,
    val device: String = UNKNOWN_DEVICE,
) {
    /** 持久化序列化格式：`$keyCode|$scanCode|$device`。 */
    fun serialize(): String = "$keyCode|$scanCode|${device.replace('|', '_')}"

    /** 判断某个实时按键事件是否命中当前绑定。 */
    fun matches(code: Int, scan: Int, deviceName: String): Boolean {
        if (code != keyCode) return false
        if (scanCode != 0 && scan != 0 && scan != scanCode) return false
        if (device != UNKNOWN_DEVICE && deviceName != UNKNOWN_DEVICE && device != deviceName) return false
        return true
    }

    /** 面向车主的中文展示名。 */
    fun displayLabel(): String {
        val base = MediaKeyForwarder.label(keyCode)
        val scanPart = if (scanCode > 0) " · 扫描码 $scanCode" else ""
        return "$base$scanPart"
    }

    companion object {
        const val UNKNOWN_DEVICE = "?"

        fun parse(raw: String?): WheelKey? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('|', limit = 3)
            val code = parts.getOrNull(0)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val scan = parts.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val device = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: UNKNOWN_DEVICE
            return WheelKey(code, scan, device)
        }
    }
}

/**
 * CarO 通用方向盘映射动作（华为 HiCar + 苹果 CarPlay 共用同一套映射）：
 * 将车机可控的全部功能（投屏 550 导航、音乐媒体、语音助手、手机通话、HiCar 509 快捷直达）
 * 统一开放给自定义按键学习，不写死具体物理键位，由车主自由选择绑定。
 */
enum class WheelAction(
    val id: String,
    val targetKeyCode: Int,
    val title: String,
    val summary: String,
    val category: Category,
) {
    NAV_BACK(
        id = "nav_back",
        targetKeyCode = MediaKeyForwarder.KEYCODE_BACK,
        title = "返回上一级",
        summary = "HiCar 优先发 550 返回虚拟键（超时补 UIBC），CarPlay 返回",
        category = Category.NAV,
    ),
    NAV_HOME(
        id = "nav_home",
        targetKeyCode = MediaKeyForwarder.KEYCODE_HOME,
        title = "返回主页 / 融合桌面",
        summary = "融合模式直回 CarO 融合桌面，经典模式发 550 主页 / CarPlay 主页",
        category = Category.NAV,
    ),
    NAV_RECENT(
        id = "nav_recent",
        targetKeyCode = MediaKeyForwarder.KEYCODE_APP_SWITCH,
        title = "多任务 / 最近应用",
        summary = "HiCar 发 550 多任务虚拟键（virtualkey_recent_app）",
        category = Category.NAV,
    ),
    NAV_QUICK_SETTINGS(
        id = "nav_quick_settings",
        targetKeyCode = MediaKeyForwarder.KEYCODE_QUICK_SETTINGS,
        title = "快捷设置（控制中心）",
        summary = "HiCar 发 550 快捷设置虚拟键（virtualkey_quick_setting）",
        category = Category.NAV,
    ),
    NAV_SELECT(
        id = "nav_select",
        targetKeyCode = MediaKeyForwarder.KEYCODE_DPAD_CENTER,
        title = "确认 / 选中",
        summary = "发送确认键（HiCar 方向确认 / CarPlay 旋钮按压）",
        category = Category.NAV,
    ),
    NAV_PREV_FOCUS(
        id = "nav_prev_focus",
        targetKeyCode = MediaKeyForwarder.KEYCODE_DPAD_LEFT,
        title = "焦点左移 / 上一项",
        summary = "切换上一个焦点（HiCar 左移 / CarPlay 旋钮左转）",
        category = Category.NAV,
    ),
    NAV_NEXT_FOCUS(
        id = "nav_next_focus",
        targetKeyCode = MediaKeyForwarder.KEYCODE_DPAD_RIGHT,
        title = "焦点右移 / 下一项",
        summary = "切换下一个焦点（HiCar 右移 / CarPlay 旋钮右转）",
        category = Category.NAV,
    ),
    PLAY_PAUSE(
        id = "play_pause",
        targetKeyCode = MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE,
        title = "播放 / 暂停",
        summary = "切换手机音乐播放或暂停（支持后台切歌）",
        category = Category.MEDIA,
    ),
    NEXT(
        id = "next",
        targetKeyCode = MediaKeyForwarder.KEYCODE_MEDIA_NEXT,
        title = "下一首",
        summary = "切换到下一首曲目",
        category = Category.MEDIA,
    ),
    PREVIOUS(
        id = "previous",
        targetKeyCode = MediaKeyForwarder.KEYCODE_MEDIA_PREVIOUS,
        title = "上一首",
        summary = "切换到上一首曲目",
        category = Category.MEDIA,
    ),
    FAST_FORWARD(
        id = "fast_forward",
        targetKeyCode = MediaKeyForwarder.KEYCODE_MEDIA_FAST_FORWARD,
        title = "快进",
        summary = "快进当前播放曲目",
        category = Category.MEDIA,
    ),
    REWIND(
        id = "rewind",
        targetKeyCode = MediaKeyForwarder.KEYCODE_MEDIA_REWIND,
        title = "快退",
        summary = "快退当前播放曲目",
        category = Category.MEDIA,
    ),
    VOICE_ASSIST(
        id = "voice_assist",
        targetKeyCode = MediaKeyForwarder.KEYCODE_VOICE_ASSIST,
        title = "语音助手（小艺 / Siri）",
        summary = "HiCar 发专用 Type 2 唤醒小艺，CarPlay 唤醒 Siri",
        category = Category.VOICE,
    ),
    ANSWER_CALL(
        id = "answer_call",
        targetKeyCode = MediaKeyForwarder.KEYCODE_CALL,
        title = "接听电话",
        summary = "接听手机来电",
        category = Category.CALL,
    ),
    END_CALL(
        id = "end_call",
        targetKeyCode = MediaKeyForwarder.KEYCODE_ENDCALL,
        title = "挂断电话",
        summary = "拒接或挂断手机通话",
        category = Category.CALL,
    ),
    SHORTCUT_NAV(
        id = "shortcut_nav",
        targetKeyCode = MediaKeyForwarder.KEYCODE_SHORTCUT_NAV,
        title = "打开手机地图 / 导航",
        summary = "发送 HiCar 509 NAVIGATION 快捷键直达上次地图",
        category = Category.SHORTCUT,
    ),
    SHORTCUT_MEDIA(
        id = "shortcut_media",
        targetKeyCode = MediaKeyForwarder.KEYCODE_SHORTCUT_MEDIA,
        title = "打开手机音乐",
        summary = "发送 HiCar 509 MEDIA 快捷键直达上次音乐应用",
        category = Category.SHORTCUT,
    ),
    SHORTCUT_TEL(
        id = "shortcut_tel",
        targetKeyCode = MediaKeyForwarder.KEYCODE_SHORTCUT_TEL,
        title = "打开手机电话 / 联系人",
        summary = "发送 HiCar 509 TEL 快捷键直达电话应用",
        category = Category.SHORTCUT,
    ),
    ;

    enum class Category(val label: String) {
        NAV("导航 550"),
        MEDIA("音乐媒体"),
        VOICE("语音助手"),
        CALL("手机通话"),
        SHORTCUT("直达 509"),
    }

    companion object {
        fun fromId(id: String): WheelAction? = entries.firstOrNull { it.id == id }
    }
}

/** 方向盘按键完整配置快照，用于预设套用与自动识别当前是否匹配某个内置预设。 */
data class WheelKeyConfigSnapshot(
    val mediaKeysEnabled: Boolean,
    val voiceKeysEnabled: Boolean,
    val doublePressVoice: Boolean,
    val voiceLongPressOnly: Boolean,
    val blockCarVoiceDuringProjection: Boolean,
    val callKeysEnabled: Boolean,
    val starGestures: Boolean,
    val customBindings: Map<WheelAction, WheelKey>,
)

/**
 * 方向盘场景预设：不写死单一按键方案，提供几套常见开箱配置；
 * 套用后仍可在下方自定义学习列表里把任意功能改绑到方向盘上的任意空闲键。
 */
enum class WheelKeyPreset(
    val id: String,
    val title: String,
    val summary: String,
    val detail: String,
    val tag: String? = null,
    val tagHighlight: Boolean = false,
    val config: WheelKeyConfigSnapshot,
) {
    STANDARD(
        id = "standard",
        title = "标准默认",
        summary = "音乐切歌 + 双击小艺，不占用其他键",
        detail = "仅启用内置标准与比亚迪基础键识别（切歌、331/353 播放、双击唤小艺、单按留小迪），不写死额外方向盘映射。",
        config = WheelKeyConfigSnapshot(
            mediaKeysEnabled = true,
            voiceKeysEnabled = true,
            doublePressVoice = true,
            voiceLongPressOnly = false,
            blockCarVoiceDuringProjection = false,
            callKeysEnabled = false,
            starGestures = false,
            customBindings = emptyMap(),
        ),
    ),
    BYD_NAV(
        id = "byd_nav",
        title = "比亚迪投屏导航",
        summary = "音乐/双击小艺/通话 + 返回/模式键控 550",
        detail = "投屏前台时返回键(4)发 550 返回、模式键(289)回融合桌面/主页，单按语音留小迪、双击唤小艺；可随时在下方重学替换。",
        tag = "推荐",
        tagHighlight = true,
        config = WheelKeyConfigSnapshot(
            mediaKeysEnabled = true,
            voiceKeysEnabled = true,
            doublePressVoice = true,
            voiceLongPressOnly = false,
            blockCarVoiceDuringProjection = false,
            callKeysEnabled = true,
            starGestures = false,
            customBindings = mapOf(
                WheelAction.NAV_BACK to WheelKey(MediaKeyForwarder.KEYCODE_BACK),
                WheelAction.NAV_HOME to WheelKey(MediaKeyForwarder.KEYCODE_AUTO_MODE),
            ),
        ),
    ),
    PHONE_FIRST(
        id = "phone_first",
        title = "手机优先全控",
        summary = "屏蔽小迪直唤小艺 + 返回/模式/确认全控",
        detail = "投屏期间语音单按直唤小艺/Siri 并屏蔽原车小迪，接听挂断转手机，返回(4)/模式(289)/确认(23)控制投屏，离屏自动还给车机。",
        config = WheelKeyConfigSnapshot(
            mediaKeysEnabled = true,
            voiceKeysEnabled = true,
            doublePressVoice = false,
            voiceLongPressOnly = false,
            blockCarVoiceDuringProjection = true,
            callKeysEnabled = true,
            starGestures = false,
            customBindings = mapOf(
                WheelAction.NAV_BACK to WheelKey(MediaKeyForwarder.KEYCODE_BACK),
                WheelAction.NAV_HOME to WheelKey(MediaKeyForwarder.KEYCODE_AUTO_MODE),
                WheelAction.NAV_SELECT to WheelKey(MediaKeyForwarder.KEYCODE_DPAD_CENTER),
            ),
        ),
    ),
    MEDIA_ONLY(
        id = "media_only",
        title = "仅控音乐",
        summary = "只转发切歌播放，语音通话全留原车",
        detail = "极简防冲突模式：仅接管上下首与播放暂停，原车语音、蓝牙通话及其他方向盘按键完全不拦截。",
        config = WheelKeyConfigSnapshot(
            mediaKeysEnabled = true,
            voiceKeysEnabled = false,
            doublePressVoice = true,
            voiceLongPressOnly = false,
            blockCarVoiceDuringProjection = false,
            callKeysEnabled = false,
            starGestures = false,
            customBindings = emptyMap(),
        ),
    ),
    ;

    companion object {
        fun fromId(id: String?): WheelKeyPreset? = entries.firstOrNull { it.id == id }

        /** 返回与当前完整配置完全一致的预设；只要用户改过任一开关或学过自定义键位即返回 null（自定义）。 */
        fun match(snapshot: WheelKeyConfigSnapshot): WheelKeyPreset? =
            entries.firstOrNull { it.config == snapshot }
    }
}

/**
 * 方向盘按键学习保护规则与冲突检测（纯逻辑，可单测）。
 */
object WheelKeyPolicy {
    private const val KEYCODE_HOME = 3
    private const val KEYCODE_BACK = 4
    private const val KEYCODE_VOLUME_UP = 24
    private const val KEYCODE_VOLUME_DOWN = 25
    private const val KEYCODE_POWER = 26
    private const val KEYCODE_APP_SWITCH = 187

    /** 禁止绑定为自定义动作的系统保命键（防止把音量键/主页键/电源键误绑死导致车机失控）。 */
    fun isProtectedKey(keyCode: Int, targetAction: WheelAction): Boolean {
        if (keyCode <= 0) return true
        return when (keyCode) {
            KEYCODE_HOME,
            KEYCODE_VOLUME_UP,
            KEYCODE_VOLUME_DOWN,
            KEYCODE_POWER,
            -> true
            KEYCODE_BACK -> targetAction != WheelAction.NAV_BACK
            KEYCODE_APP_SWITCH -> targetAction != WheelAction.NAV_RECENT
            else -> false
        }
    }

    /** 查找 [key] 是否已被其他动作占用（返回冲突的动作；无冲突返回 null）。 */
    fun conflictFor(
        bindings: Map<WheelAction, WheelKey>,
        targetAction: WheelAction,
        key: WheelKey,
    ): WheelAction? = bindings.entries.firstOrNull { (action, bound) ->
        action != targetAction && bound.matches(key.keyCode, key.scanCode, key.device)
    }?.key
}

/**
 * 双击方向盘语音键检测器（单击小迪 / 双击小艺，同时适用于 CarPlay Siri）：
 * - 第 1 下不拦截原车小迪，只记录时间戳并进入 [windowMillis] 判定窗口；
 * - 窗口内等到第 2 下则命中双击、拦截第 2 下并立即唤醒手机小艺 / Siri。
 */
class DoubleVoiceDetector(
    private val windowMillis: Long = DEFAULT_WINDOW_MS,
    private val cooldownMillis: Long = DEFAULT_COOLDOWN_MS,
) {
    data class Decision(
        val hit: Boolean,
        val gapMs: Long?,
        val reason: String,
    )

    private var firstDownAt = Long.MIN_VALUE
    private var lastTriggerAt = Long.MIN_VALUE

    fun reset() {
        firstDownAt = Long.MIN_VALUE
        lastTriggerAt = Long.MIN_VALUE
    }

    /** 记录一次语音键按下时间并返回详细判定结论（含间隔毫秒与原因，供全链路日志记录）。 */
    fun evaluate(eventTimeMs: Long): Decision {
        if (lastTriggerAt != Long.MIN_VALUE) {
            val sinceLast = eventTimeMs - lastTriggerAt
            if (sinceLast in 0L until cooldownMillis) {
                return Decision(false, sinceLast, "双击冷却期内(${sinceLast}ms<${cooldownMillis}ms)")
            }
        }
        val prev = firstDownAt
        if (prev != Long.MIN_VALUE) {
            val gap = eventTimeMs - prev
            if (gap in MIN_TAP_GAP_MS..windowMillis) {
                firstDownAt = Long.MIN_VALUE
                lastTriggerAt = eventTimeMs
                return Decision(true, gap, "双击命中(间隔=${gap}ms<=窗口${windowMillis}ms)")
            }
            if (gap in 0L until MIN_TAP_GAP_MS) {
                return Decision(false, gap, "防抖忽略(间隔=${gap}ms<${MIN_TAP_GAP_MS}ms)")
            }
            firstDownAt = eventTimeMs
            return Decision(false, gap, "超过双击窗口(间隔=${gap}ms>${windowMillis}ms)，记为新首击")
        }
        firstDownAt = eventTimeMs
        return Decision(false, null, "首击记录(窗口=${windowMillis}ms)")
    }

    /** 记录一次语音键按下时间；返回 true 表示命中双击，调用方应立即唤醒手机语音助手。 */
    fun onVoiceDown(eventTimeMs: Long): Boolean = evaluate(eventTimeMs).hit

    companion object {
        const val MIN_TAP_GAP_MS = 40L
        const val DEFAULT_WINDOW_MS = 550L
        const val DEFAULT_COOLDOWN_MS = 1_500L
        const val TRIGGER_DELAY_MS = 300L
    }
}

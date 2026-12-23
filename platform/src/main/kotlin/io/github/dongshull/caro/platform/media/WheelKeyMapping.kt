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
 * 每个动作对应一个标准 Android KeyCode，发往 HiCar UIBC 或 CarPlay HID。
 */
enum class WheelAction(
    val id: String,
    val targetKeyCode: Int,
    val title: String,
    val category: Category,
) {
    PLAY_PAUSE("play_pause", MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE, "播放 / 暂停", Category.MEDIA),
    NEXT("next", MediaKeyForwarder.KEYCODE_MEDIA_NEXT, "下一首", Category.MEDIA),
    PREVIOUS("previous", MediaKeyForwarder.KEYCODE_MEDIA_PREVIOUS, "上一首", Category.MEDIA),
    VOICE_ASSIST("voice_assist", MediaKeyForwarder.KEYCODE_VOICE_ASSIST, "语音助手（小艺 / Siri）", Category.VOICE),
    ANSWER_CALL("answer_call", MediaKeyForwarder.KEYCODE_CALL, "接听电话", Category.CALL),
    END_CALL("end_call", MediaKeyForwarder.KEYCODE_ENDCALL, "挂断电话", Category.CALL),
    NAV_BACK("nav_back", MediaKeyForwarder.KEYCODE_BACK, "返回上一级", Category.NAV),
    NAV_HOME("nav_home", MediaKeyForwarder.KEYCODE_HOME, "返回主页 / 融合桌面", Category.NAV),
    NAV_SELECT("nav_select", MediaKeyForwarder.KEYCODE_DPAD_CENTER, "确认 / 选中", Category.NAV),
    ;

    enum class Category { MEDIA, VOICE, CALL, NAV }

    companion object {
        fun fromId(id: String): WheelAction? = entries.firstOrNull { it.id == id }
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
            KEYCODE_APP_SWITCH,
            -> true
            KEYCODE_BACK -> targetAction != WheelAction.NAV_BACK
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

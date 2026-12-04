package io.github.gcbond.openhc.platform.media

import io.github.gcbond.openhc.projection.api.ProjectionInput

/**
 * 车机媒体键（方向盘、媒体按钮）→ 发给手机的按键。纯逻辑，不引用安卓类，可在电脑上测。
 *
 * 发给手机的是投屏回控连接上的按键包（安卓键码，修饰位 0），按下、抬起各一个包，手机照普通媒体键处理。
 * 车机这边有两个入口，都交到这里：
 * - 按键事件（[onKey]）：前台窗口收到的、媒体按钮会话收到的，带真实的按下和抬起；
 * - 播放控制命令（[onCommand]）：媒体按钮会话的「播放、暂停、下一首……」，没有按下抬起之分，合成一对。
 *
 * 规则：
 * - 只管 [KEY_CODES] 里的媒体键，别的键不处理（交还系统）。
 * - 没有能发键的连接（[ready] 为 false）时不处理，车机自己的媒体照常。
 * - 按下照转；自动重复的按下不转，但算处理过（不让系统再派一次）。同一个键还没抬起又来一次按下：先补抬起再按下。
 * - 抬起只在转过它的按下时才转；孤立的抬起（它的按下给了系统）交还系统，让系统那边的按下、抬起配成对。
 * - 同一个按键事件（键码、动作、事件时间都相同）从两个入口各到一次时只转一次。
 * - 播放控制命令合成「按下 + 抬起」；这个键正按着时不合成（按键事件那边会发）。
 *
 * 不是线程安全的：调用方在同一个线程上串行调用。
 */
class MediaKeyForwarder {

    /** 收到按键的入口（只用于日志）。 */
    enum class Source(val label: String) {
        WINDOW("前台窗口"),
        SESSION("媒体会话"),
    }

    /** 媒体按钮会话的播放控制命令，以及它对应的安卓键码。 */
    enum class Command(val keyCode: Int) {
        PLAY(KEYCODE_MEDIA_PLAY),
        PAUSE(KEYCODE_MEDIA_PAUSE),
        PLAY_PAUSE(KEYCODE_MEDIA_PLAY_PAUSE),
        NEXT(KEYCODE_MEDIA_NEXT),
        PREVIOUS(KEYCODE_MEDIA_PREVIOUS),
        STOP(KEYCODE_MEDIA_STOP),
    }

    /**
     * 处理结果：[handled] 为 true 时调用方要把这个事件吃掉（不再交给系统）；[keys] 按顺序发给手机；
     * [note] 是给日志的一句说明。
     */
    class Result(val handled: Boolean, val keys: List<ProjectionInput.Key>, val note: String)

    /** 现在有没有能发键的连接。变成 false 时清掉按下状态（连接收尾时会自己抬起还按着的键）。 */
    var ready: Boolean = false
        set(value) {
            field = value
            if (!value) {
                pressed.clear()
                recent.clear()
                lastBydVoiceDownAt = Long.MIN_VALUE
            }
        }

    /** 是否转发音乐媒体键（播放/暂停/上下首/快进退），默认开。 */
    var mediaKeysEnabled: Boolean = true

    /** 是否转发方向盘语音助手键（含标准 VOICE_ASSIST / ASSIST 及比亚迪私有语音键码），默认关以免抢占车机自带语音。 */
    var voiceKeysEnabled: Boolean = false

    /** 是否转发方向盘接听/挂断/耳机通话键（含标准 CALL / ENDCALL / HEADSETHOOK 及比亚迪私有通话键码），默认关以免抢占车机原厂蓝牙通话。 */
    var callKeysEnabled: Boolean = false

    private val pressed = LinkedHashSet<Int>()

    /** 最近处理过的按键事件，用来认出从两个入口各来一次的同一个事件。 */
    private val recent = ArrayDeque<Triple<Int, Boolean, Long>>()

    /** 比亚迪方向盘按一次语音键可能先后下发配对私有键码（如 327+304 / 328+312），1.5 秒内去重避免双击。 */
    private var lastBydVoiceDownAt: Long = Long.MIN_VALUE

    /** 当前配置下是否应该转发 [rawKeyCode]（自动归一化比亚迪等车机私有键码）。 */
    fun accepts(rawKeyCode: Int): Boolean = when (normalizeKeyCode(rawKeyCode)) {
        in KEY_CODES -> mediaKeysEnabled
        in VOICE_KEY_CODES -> voiceKeysEnabled
        in CALL_KEY_CODES -> callKeysEnabled
        else -> false
    }

    /** 一个按键事件：[down] 按下或抬起，[repeatCount] 自动重复次数，[eventTime] 事件时间（同一事件两个入口相同）。 */
    fun onKey(rawKeyCode: Int, down: Boolean, repeatCount: Int, eventTime: Long): Result {
        val keyCode = normalizeKeyCode(rawKeyCode)
        if (keyCode !in ALL_SUPPORTED_KEY_CODES) return Result(false, emptyList(), "不是支持转发的方向盘按键")
        if (!accepts(keyCode) && keyCode !in pressed) return Result(false, emptyList(), "该类方向盘按键开关未开启，交还车机")
        if (!ready) return Result(false, emptyList(), "没有能发键的连接，交还系统")
        val id = Triple(keyCode, down, eventTime)
        if (id in recent) return Result(true, emptyList(), "同一事件已从另一个入口处理过")
        recent.addLast(id)
        while (recent.size > RECENT_EVENTS) recent.removeFirst()
        if (down) {
            if (repeatCount > 0) return Result(true, emptyList(), "自动重复，不转")
            if (rawKeyCode in BYD_VOICE_KEY_CODES) {
                val delta = eventTime - lastBydVoiceDownAt
                if (lastBydVoiceDownAt != Long.MIN_VALUE && delta in 0L until BYD_VOICE_DEDUP_MS) {
                    return Result(true, emptyList(), "比亚迪配对语音键去重，不重复转发")
                }
                lastBydVoiceDownAt = eventTime
            }
            val keys = ArrayList<ProjectionInput.Key>(2)
            if (keyCode in pressed) keys += key(ProjectionInput.Key.Action.UP, keyCode)
            keys += key(ProjectionInput.Key.Action.DOWN, keyCode)
            pressed += keyCode
            return Result(true, keys, if (keys.size == 2) "上一次没抬起，先补抬起" else "转发")
        }
        if (!pressed.remove(keyCode)) return Result(false, emptyList(), "没转过它的按下，交还系统")
        return Result(true, listOf(key(ProjectionInput.Key.Action.UP, keyCode)), "转发")
    }

    /** 系统广播等无按下/抬起配对的方向盘事件（如比亚迪挂断广播）：按开关合成一次「按下 + 抬起」。 */
    fun onSyntheticPress(rawKeyCode: Int): Result {
        val keyCode = normalizeKeyCode(rawKeyCode)
        if (keyCode !in ALL_SUPPORTED_KEY_CODES) return Result(false, emptyList(), "不是支持转发的方向盘按键")
        if (!accepts(keyCode)) return Result(false, emptyList(), "该类方向盘按键开关未开启，交还车机")
        if (!ready) return Result(false, emptyList(), "没有能发键的连接")
        if (keyCode in pressed) return Result(true, emptyList(), "这个键正按着，不再合成")
        return Result(true, listOf(key(ProjectionInput.Key.Action.DOWN, keyCode), key(ProjectionInput.Key.Action.UP, keyCode)), "广播合成按下 + 抬起")
    }

    /** 一个播放控制命令：合成「按下 + 抬起」。 */
    fun onCommand(command: Command): Result {
        if (!ready) return Result(false, emptyList(), "没有能发键的连接")
        if (!mediaKeysEnabled) return Result(false, emptyList(), "音乐媒体键开关未开启")
        val code = command.keyCode
        if (code in pressed) return Result(true, emptyList(), "这个键正按着，不再合成")
        return Result(true, listOf(key(ProjectionInput.Key.Action.DOWN, code), key(ProjectionInput.Key.Action.UP, code)), "合成按下 + 抬起")
    }

    private fun key(action: ProjectionInput.Key.Action, keyCode: Int) = ProjectionInput.Key(action, keyCode, 0)

    companion object {
        const val KEYCODE_CALL = 5
        const val KEYCODE_ENDCALL = 6
        const val KEYCODE_HEADSETHOOK = 79
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
        const val KEYCODE_MEDIA_STOP = 86
        const val KEYCODE_MEDIA_NEXT = 87
        const val KEYCODE_MEDIA_PREVIOUS = 88
        const val KEYCODE_MEDIA_REWIND = 89
        const val KEYCODE_MEDIA_FAST_FORWARD = 90
        const val KEYCODE_MEDIA_PLAY = 126
        const val KEYCODE_MEDIA_PAUSE = 127
        const val KEYCODE_ASSIST = 219
        const val KEYCODE_VOICE_ASSIST = 231

        // 比亚迪 DiLink 3.0 方向盘私有键码（归一化后以标准安卓键码发给手机 UIBC / CarPlay HID）。
        const val KEYCODE_BYD_VOICE = 304
        const val KEYCODE_BYD_MULTIPLEXING = 309
        const val KEYCODE_BYD_VOICE_LONG = 312
        const val KEYCODE_BYD_DIAL_ANSWER = 313
        const val KEYCODE_BYD_HANG_UP = 314
        const val KEYCODE_BYD_CARPLAY_VOICE = 327
        const val KEYCODE_BYD_CARPLAY_VOICE_LONG = 328

        val BYD_VOICE_KEY_CODES: Set<Int> = setOf(
            KEYCODE_BYD_VOICE, KEYCODE_BYD_VOICE_LONG, KEYCODE_BYD_CARPLAY_VOICE, KEYCODE_BYD_CARPLAY_VOICE_LONG,
        )

        /** 将比亚迪等车机私有方向盘键码归一化为标准安卓键码；其余键码原样返回。 */
        fun normalizeKeyCode(rawKeyCode: Int): Int = when (rawKeyCode) {
            KEYCODE_BYD_VOICE,
            KEYCODE_BYD_VOICE_LONG,
            KEYCODE_BYD_CARPLAY_VOICE,
            KEYCODE_BYD_CARPLAY_VOICE_LONG,
            -> KEYCODE_VOICE_ASSIST
            KEYCODE_BYD_DIAL_ANSWER -> KEYCODE_CALL
            KEYCODE_BYD_HANG_UP,
            KEYCODE_BYD_MULTIPLEXING,
            -> KEYCODE_ENDCALL
            else -> rawKeyCode
        }

        /** 转给手机的音乐媒体键（安卓键码）。 */
        val KEY_CODES: Set<Int> = setOf(
            KEYCODE_MEDIA_PLAY_PAUSE, KEYCODE_STOP_ALIAS, KEYCODE_MEDIA_NEXT, KEYCODE_MEDIA_PREVIOUS,
            KEYCODE_MEDIA_REWIND, KEYCODE_MEDIA_FAST_FORWARD, KEYCODE_MEDIA_PLAY, KEYCODE_MEDIA_PAUSE,
        )

        /** 方向盘语音助手键（标准安卓键码）。 */
        val VOICE_KEY_CODES: Set<Int> = setOf(
            KEYCODE_VOICE_ASSIST, KEYCODE_ASSIST,
        )

        /** 方向盘通话接听/挂断/耳机复用键（标准安卓键码）。 */
        val CALL_KEY_CODES: Set<Int> = setOf(
            KEYCODE_CALL, KEYCODE_ENDCALL, KEYCODE_HEADSETHOOK,
        )

        /** 本转发器可识别的全部标准方向盘/媒体键集合。 */
        val ALL_SUPPORTED_KEY_CODES: Set<Int> = KEY_CODES + VOICE_KEY_CODES + CALL_KEY_CODES

        private const val KEYCODE_STOP_ALIAS = KEYCODE_MEDIA_STOP
        private const val RECENT_EVENTS = 8
        private const val BYD_VOICE_DEDUP_MS = 1_500L

        /** 日志里的键名，例如「下一首(87)」「语音助手(231)」。 */
        fun label(keyCode: Int): String {
            val name = when (keyCode) {
                KEYCODE_CALL -> "接听电话"
                KEYCODE_ENDCALL -> "挂断电话"
                KEYCODE_HEADSETHOOK -> "通话/耳机键"
                KEYCODE_MEDIA_PLAY_PAUSE -> "播放暂停"
                KEYCODE_MEDIA_STOP -> "停止"
                KEYCODE_MEDIA_NEXT -> "下一首"
                KEYCODE_MEDIA_PREVIOUS -> "上一首"
                KEYCODE_MEDIA_REWIND -> "快退"
                KEYCODE_MEDIA_FAST_FORWARD -> "快进"
                KEYCODE_MEDIA_PLAY -> "播放"
                KEYCODE_MEDIA_PAUSE -> "暂停"
                KEYCODE_ASSIST -> "快捷助手"
                KEYCODE_VOICE_ASSIST -> "语音助手"
                KEYCODE_BYD_VOICE, KEYCODE_BYD_VOICE_LONG, KEYCODE_BYD_CARPLAY_VOICE, KEYCODE_BYD_CARPLAY_VOICE_LONG -> "比亚迪语音键"
                KEYCODE_BYD_DIAL_ANSWER -> "比亚迪接听键"
                KEYCODE_BYD_HANG_UP, KEYCODE_BYD_MULTIPLEXING -> "比亚迪挂断键"
                else -> "键"
            }
            return "$name($keyCode)"
        }
    }
}

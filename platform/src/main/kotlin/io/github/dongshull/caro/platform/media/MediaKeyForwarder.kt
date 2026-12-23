package io.github.dongshull.caro.platform.media

import io.github.dongshull.caro.core.hisight.HiSightInput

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
        ACCESSIBILITY("全局按键服务"),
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
     * [note] 是给日志的一句说明；[deferredVoiceTrigger] 为 true 时表示命中双击语音键，调用方应短暂延迟后补发语音键。
     */
    class Result(
        val handled: Boolean,
        val keys: List<HiSightInput.Key>,
        val note: String,
        val deferredVoiceTrigger: Boolean = false,
        /** 非 0 表示双击语音模式下第 1 下被拦截暂存，若单击判定窗口超时无第 2 下应放行该原始键码给原车小迪。 */
        val singleVoicePendingRawKey: Int = 0,
    )

    /** 现在有没有能发键的连接。变成 false 时清掉按下状态（连接收尾时会自己抬起还按着的键）。 */
    var ready: Boolean = false
        set(value) {
            field = value
            if (!value) {
                pressed.clear()
                lastDownAt.clear()
                recent.clear()
                lastBydVoiceDownAt = Long.MIN_VALUE
                doubleVoice.reset()
            }
        }

    /** 是否转发音乐媒体键（播放/暂停/上下首/快进退），默认开。 */
    var mediaKeysEnabled: Boolean = true

    /** 是否转发方向盘语音助手键（含标准 VOICE_ASSIST / ASSIST 及比亚迪私有语音键码），默认关以免抢占车机自带语音。 */
    var voiceKeysEnabled: Boolean = false

    /** 语音助手键是否采用双击模式（不拦截原车单按，快速连按两下关闭原车语音并唤醒手机小艺 / Siri）。 */
    var doublePressVoice: Boolean = false
        set(value) {
            field = value
            doubleVoice.reset()
        }

    /** 比亚迪语音键是否仅响应长按键码（312 / 328），保留短按给原车「你好小迪」。 */
    var voiceLongPressOnly: Boolean = false

    /**
     * 投屏期间屏蔽原车语音（默认关）：开启且处于活跃投屏（[ready] = true）时，
     * 语音键（含比亚迪 304/327 短按、312/328 长按及标准 231/219）的每一次按下/抬起一律吃掉（handled=true），
     * 不再把第 1 下或短按交还车机，彻底避免双击/按键时顺带唤醒原车「你好小迪」。无投屏时不拦截。
     */
    var blockCarVoiceDuringProjection: Boolean = false

    /** 手机侧 505 语音助手当前是否已唤醒（voiceState=1）：为 true 时拦截语音键防止同时唤醒原车小迪。 */
    @Volatile
    var phoneVoiceActive: Boolean = false

    /** 是否转发方向盘接听/挂断/耳机通话键（含标准 CALL / ENDCALL / HEADSETHOOK 及比亚迪私有通话键码），默认关以免抢占车机原厂蓝牙通话。 */
    var callKeysEnabled: Boolean = false

    /** 车主自定义学习的物理按键映射（HiCar 与 CarPlay 共用，优先级高于默认键码归一化）。 */
    var customBindings: Map<WheelAction, WheelKey> = emptyMap()

    /**
     * 当前是否处于可接管方向盘导航键（返回 / 主页 / 多任务 / 快捷设置 / 焦点确认）的投屏画面前台；
     * 默认 true（纯逻辑单测默认生效），主界面按页面与前后台生命周期实时同步，避免在融合网格、设置页或原车应用里误吞导航键。
     */
    var navigationKeysActive: Boolean = true

    /**
     * 当前是否处于可接管 HiCar 509 应用直达快捷键（打开地图 / 音乐 / 电话）的 CarO 前台（非设置页）；
     * 默认 true（纯逻辑单测默认生效），切到其他车机应用或设置页时自动交还车机。
     */
    var shortcutKeysActive: Boolean = true

    /**
     * 同一键在未收到配对 ACTION_UP 的情况下，短时间内（默认 [DEFAULT_REPEAT_SUPPRESS_MS]）再次收到 repeatCount=0
     * 的 ACTION_DOWN 视为长按自动重复（比亚迪等车机长按物理键不产生 KEY_REPEAT，而是连发 repeatCount=0 的按下）。
     * 设为 0 可关闭该抑制。
     */
    var repeatSuppressMillis: Long = DEFAULT_REPEAT_SUPPRESS_MS

    private val pressed = LinkedHashSet<Int>()
    /** 因「投屏期间屏蔽原车语音」吃掉 DOWN 的键集合，保证配对 UP 对称吃掉，彻底避免孤立 DOWN/UP。 */
    private val blockedDown = LinkedHashSet<Int>()
    private val lastDownAt = HashMap<Int, Long>()
    private val doubleVoice = DoubleVoiceDetector()

    /** 最近处理过的按键事件，用来认出从两个入口各来一次的同一个事件。 */
    private val recent = ArrayDeque<Triple<Int, Boolean, Long>>()

    /** 比亚迪方向盘按一次语音键可能先后下发配对私有键码（如 327+304 / 328+312），1.5 秒内去重避免双击。 */
    private var lastBydVoiceDownAt: Long = Long.MIN_VALUE

    /** 当前配置下是否应该转发 [rawKeyCode]（自动归一化比亚迪等车机私有键码）。 */
    @Volatile var vendorLongPress: Map<Int, Int> = emptyMap()
    private fun mapped(code: Int) = vendorLongPress[code] ?: normalizeKeyCode(code)

    fun accepts(rawKeyCode: Int): Boolean = when (mapped(rawKeyCode)) {
        in KEY_CODES -> mediaKeysEnabled
        in VOICE_KEY_CODES -> voiceKeysEnabled && (!voiceLongPressOnly || rawKeyCode !in BYD_SHORT_VOICE_KEY_CODES)
        in CALL_KEY_CODES -> callKeysEnabled
        else -> false
    }

    /** 解析某个物理按键（先查车主自定义映射，再查内置标准/比亚迪键码），返回目标标准 Android 键码（0 表示不处理）。 */
    fun resolveTargetKeyCode(rawKeyCode: Int, scanCode: Int = 0, deviceName: String = WheelKey.UNKNOWN_DEVICE): Int {
        for ((action, bound) in customBindings) {
            if (bound.matches(rawKeyCode, scanCode, deviceName)) {
                return action.targetKeyCode
            }
        }
        return mapped(rawKeyCode)
    }

    private fun isCustomMapped(rawKeyCode: Int, scanCode: Int, deviceName: String): WheelAction? =
        customBindings.entries.firstOrNull { (_, bound) -> bound.matches(rawKeyCode, scanCode, deviceName) }?.key

    private fun categoryEnabled(action: WheelAction): Boolean = when (action.category) {
        WheelAction.Category.MEDIA -> mediaKeysEnabled
        WheelAction.Category.VOICE -> voiceKeysEnabled
        WheelAction.Category.CALL -> callKeysEnabled
        WheelAction.Category.NAV -> navigationKeysActive
        WheelAction.Category.SHORTCUT -> shortcutKeysActive
    }

    /** 兼容四参旧签名（供单元测试与无扫描码入口调用）。 */
    fun onKey(rawKeyCode: Int, down: Boolean, repeatCount: Int, eventTime: Long): Result =
        onKey(rawKeyCode, 0, WheelKey.UNKNOWN_DEVICE, down, repeatCount, eventTime)

    /** 一个按键事件：[down] 按下或抬起，[repeatCount] 自动重复次数，[eventTime] 事件时间（同一事件多入口相同）。 */
    fun onKey(
        rawKeyCode: Int,
        scanCode: Int,
        deviceName: String,
        down: Boolean,
        repeatCount: Int,
        eventTime: Long,
    ): Result = forward(rawKeyCode, scanCode, deviceName, down, repeatCount, eventTime)

    private fun forward(
        rawKeyCode: Int, scanCode: Int, deviceName: String, down: Boolean, repeatCount: Int, eventTime: Long,
    ): Result {
        val customAction = isCustomMapped(rawKeyCode, scanCode, deviceName)
        if (customAction == null && rawKeyCode == KEYCODE_AUTO_VIDEO) {
            return Result(false, emptyList(), "判定=全景放行、未消费、未发媒体键")
        }
        val keyCode = customAction?.targetKeyCode ?: mapped(rawKeyCode)
        val supported = customAction != null || keyCode in ALL_SUPPORTED_KEY_CODES
        if (!supported) return Result(false, emptyList(), "未映射放行（不是支持转发的方向盘按键）")
        // 对称处置：凡是 DOWN 被「屏蔽原车语音」吃掉的键，其配对 UP 无论中途开关/连接如何变化一律吃掉并清理；
        // 反之若 DOWN 未被吃掉且未转发（交还车机），配对 UP 也绝不因中途开屏蔽而被吞，避免系统残留孤立 DOWN。
        if (!down && blockedDown.remove(keyCode)) {
            return Result(true, emptyList(), "已屏蔽原车语音")
        }
        val suppressByVoice505 = ready && phoneVoiceActive && keyCode in VOICE_KEY_CODES
        val blockCarVoice = ready && (blockCarVoiceDuringProjection || phoneVoiceActive) && keyCode in VOICE_KEY_CODES
        val allowed = if (customAction != null) categoryEnabled(customAction) else accepts(rawKeyCode)
        if (!allowed && keyCode !in pressed) {
            if (down && blockCarVoice) {
                blockedDown += keyCode
                val msg = if (suppressByVoice505 && !blockCarVoiceDuringProjection) "505 语音已唤醒，拦截原车小迪去重" else "已屏蔽原车语音"
                return Result(true, emptyList(), msg)
            }
            val reason = when (customAction?.category) {
                WheelAction.Category.NAV -> "当前不在投屏画面，方向盘导航键交还车机"
                WheelAction.Category.SHORTCUT -> "当前不在 CarO 前台或正处于设置页，应用快捷键交还车机"
                else -> "该类方向盘按键开关未开启，交还车机"
            }
            return Result(false, emptyList(), reason)
        }
        if (!ready) return Result(false, emptyList(), "没有能发键的连接，交还系统")

        // 双击语音键模式（单击不拦截小迪 / 双击发 Type 2 唤小艺）：
        // - 未开屏蔽原车语音且 505 未激活时：第 1 下直接放行（handled=false）给车机原生小迪，不吞键、不模拟启动小迪设置页；
        // - 550ms 判定窗口内收到第 2 下时命中双击，拦截第 2 下（handled=true）并触发 Type 2 唤醒小艺；
        // - 开启「屏蔽原车语音」或 505 已激活时，仍吃掉全部语音键防双助手互抢。
        if (keyCode in VOICE_KEY_CODES && doublePressVoice) {
            if (!down) {
                return if (blockCarVoice) {
                    Result(true, emptyList(), "双击语音模式：已屏蔽原车语音（抬起）")
                } else {
                    Result(false, emptyList(), "双击语音模式：单击抬起放行原车小迪")
                }
            }
            if (repeatCount > 0) {
                return Result(blockCarVoice, emptyList(), "双击语音模式：忽略自动重复(repeat=$repeatCount)")
            }
            val id = Triple(keyCode, true, eventTime)
            if (id in recent) {
                val alreadyConsumed = blockCarVoice || keyCode in blockedDown
                return Result(
                    handled = alreadyConsumed,
                    keys = emptyList(),
                    note = if (alreadyConsumed) {
                        if (blockCarVoice) "双击语音模式：同事件已观测，已屏蔽原车语音" else "双击语音模式：同事件已观测，已拦截"
                    } else {
                        "双击语音模式：同事件已观测，单击继续放行原车小迪"
                    },
                )
            }
            recent.addLast(id)
            while (recent.size > RECENT_EVENTS) recent.removeFirst()
            val decision = doubleVoice.evaluate(eventTime)
            val hit = decision.hit
            val consume = hit || blockCarVoice
            if (consume) blockedDown += keyCode
            val note = when {
                hit && blockCarVoice -> "命中双击语音键(${decision.reason}，t=$eventTime)，已屏蔽原车语音并唤醒手机语音助手"
                hit -> "双击判定=双击命中(${decision.reason}，t=$eventTime)，拦截第2下并发送Type2唤醒小艺"
                suppressByVoice505 && !blockCarVoiceDuringProjection -> "505 语音已唤醒(voiceState=1)：拦截单次语音键防止重复唤醒原车小迪(t=$eventTime)"
                blockCarVoice -> "双击语音模式：记录第 1 下(${decision.reason}，t=$eventTime)，已屏蔽原车语音"
                else -> "双击判定=单击放行原车小迪(${decision.reason}，t=$eventTime，不拦截)"
            }
            return Result(
                handled = consume,
                keys = emptyList(),
                note = note,
                deferredVoiceTrigger = hit,
                singleVoicePendingRawKey = 0,
            )
        }

        val id = Triple(keyCode, down, eventTime)
        if (id in recent) return Result(true, emptyList(), "同一事件已从另一个入口处理过")
        recent.addLast(id)
        while (recent.size > RECENT_EVENTS) recent.removeFirst()
        if (down) {
            if (repeatCount > 0) return Result(true, emptyList(), "自动重复，不转")
            if (repeatSuppressMillis > 0L && keyCode in pressed) {
                val prevDown = lastDownAt[keyCode]
                if (prevDown != null) {
                    val delta = eventTime - prevDown
                    if (delta in 0L until repeatSuppressMillis) {
                        lastDownAt[keyCode] = eventTime
                        return Result(true, emptyList(), "短间隔重复按下（${delta}ms），按自动重复忽略")
                    }
                }
            }
            if (customAction == null && rawKeyCode in BYD_VOICE_KEY_CODES) {
                val delta = eventTime - lastBydVoiceDownAt
                if (lastBydVoiceDownAt != Long.MIN_VALUE && delta in 0L until BYD_VOICE_DEDUP_MS) {
                    return Result(true, emptyList(), "比亚迪配对语音键去重，不重复转发")
                }
                lastBydVoiceDownAt = eventTime
            }
            val keys = ArrayList<HiSightInput.Key>(2)
            if (keyCode in pressed) keys += key(HiSightInput.Key.Action.UP, keyCode)
            keys += key(HiSightInput.Key.Action.DOWN, keyCode)
            pressed += keyCode
            lastDownAt[keyCode] = eventTime
            val suffix = if (customAction != null) "（自定义映射→${customAction.title}）" else ""
            return Result(true, keys, (if (keys.size == 2) "上一次没抬起，先补抬起" else "转发") + suffix)
        }
        lastDownAt.remove(keyCode)
        if (!pressed.remove(keyCode)) {
            return Result(false, emptyList(), "没转过它的按下，交还系统")
        }
        return Result(true, listOf(key(HiSightInput.Key.Action.UP, keyCode)), "转发")
    }

    /** 系统广播等无按下/抬起配对的方向盘事件（如比亚迪挂断广播）：按开关合成一次「按下 + 抬起」。 */
    fun onSyntheticPress(rawKeyCode: Int): Result {
        val keyCode = mapped(rawKeyCode)
        if (keyCode !in ALL_SUPPORTED_KEY_CODES) return Result(false, emptyList(), "不是支持转发的方向盘按键")
        if (!accepts(keyCode)) return Result(false, emptyList(), "该类方向盘按键开关未开启，交还车机")
        if (!ready) return Result(false, emptyList(), "没有能发键的连接")
        if (keyCode in pressed) return Result(true, emptyList(), "这个键正按着，不再合成")
        return Result(true, listOf(key(HiSightInput.Key.Action.DOWN, keyCode), key(HiSightInput.Key.Action.UP, keyCode)), "广播合成按下 + 抬起")
    }

    /** 一个播放控制命令：合成「按下 + 抬起」。 */
    fun onCommand(command: Command): Result {
        if (!ready) return Result(false, emptyList(), "没有能发键的连接")
        if (!mediaKeysEnabled) return Result(false, emptyList(), "音乐媒体键开关未开启")
        val code = command.keyCode
        if (code in pressed) return Result(true, emptyList(), "这个键正按着，不再合成")
        return Result(true, listOf(key(HiSightInput.Key.Action.DOWN, code), key(HiSightInput.Key.Action.UP, code)), "合成按下 + 抬起")
    }

    private fun key(action: HiSightInput.Key.Action, keyCode: Int) = HiSightInput.Key(action, keyCode, 0)

    companion object {
        const val KEYCODE_HOME = 3
        const val KEYCODE_BACK = 4
        const val KEYCODE_CALL = 5
        const val KEYCODE_ENDCALL = 6
        const val KEYCODE_DPAD_LEFT = 21
        const val KEYCODE_DPAD_RIGHT = 22
        const val KEYCODE_DPAD_CENTER = 23
        const val KEYCODE_HEADSETHOOK = 79
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
        const val KEYCODE_MEDIA_STOP = 86
        const val KEYCODE_MEDIA_NEXT = 87
        const val KEYCODE_MEDIA_PREVIOUS = 88
        const val KEYCODE_MEDIA_REWIND = 89
        const val KEYCODE_MEDIA_FAST_FORWARD = 90
        const val KEYCODE_MEDIA_PLAY = 126
        const val KEYCODE_MEDIA_PAUSE = 127
        const val KEYCODE_QUICK_SETTINGS = 176
        const val KEYCODE_APP_SWITCH = 187
        const val KEYCODE_ASSIST = 219
        const val KEYCODE_VOICE_ASSIST = 231

        // 仅用于自定义学习触发 HiCar 509 物理快捷键的内部动作码（绝不作为普通 UIBC 键码发出）。
        const val KEYCODE_SHORTCUT_NAV = 0x1001
        const val KEYCODE_SHORTCUT_MEDIA = 0x1002
        const val KEYCODE_SHORTCUT_TEL = 0x1003

        // 比亚迪 DiLink 3/4/5 方向盘私有键码（归一化后以标准安卓键码发给手机 UIBC / CarPlay HID）。
        // 比亚迪 DiLink5 固件键码表 + 2026-12-15 DiLink3 实车核对：
        // 294 = KEYCODE_AUTO_VIDEO（全景 360 键，非模式键），不映射播放/暂停、不消费，直接放行给原车全景；
        // 289 = KEYCODE_AUTO_MODE（模式键），默认内置不拦截，仅在预设或车主自定义学习绑定后按需接管。
        const val KEYCODE_AUTO_MODE = 289
        const val KEYCODE_AUTO_VIDEO = 294
        const val KEYCODE_BYD_VOICE = 304
        const val KEYCODE_BYD_MULTIPLEXING = 309
        const val KEYCODE_BYD_VOICE_LONG = 312
        const val KEYCODE_BYD_DIAL_ANSWER = 313
        const val KEYCODE_BYD_HANG_UP = 314
        const val KEYCODE_BYD_CARPLAY_VOICE = 327
        const val KEYCODE_BYD_CARPLAY_VOICE_LONG = 328
        const val KEYCODE_BYD_PLAY_PAUSE_DILINK3 = 331
        const val KEYCODE_BYD_PLAY_PAUSE = 353

        val BYD_VOICE_KEY_CODES: Set<Int> = setOf(
            KEYCODE_BYD_VOICE, KEYCODE_BYD_VOICE_LONG, KEYCODE_BYD_CARPLAY_VOICE, KEYCODE_BYD_CARPLAY_VOICE_LONG,
        )

        val BYD_SHORT_VOICE_KEY_CODES: Set<Int> = setOf(
            KEYCODE_BYD_VOICE, KEYCODE_BYD_CARPLAY_VOICE,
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
            KEYCODE_BYD_PLAY_PAUSE,
            KEYCODE_BYD_PLAY_PAUSE_DILINK3,
            -> KEYCODE_MEDIA_PLAY_PAUSE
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

        /** 无 KEY_REPEAT 车机长按重复按下抑制默认阈值（毫秒），与 [BYD_VOICE_DEDUP_MS] 并列。 */
        const val DEFAULT_REPEAT_SUPPRESS_MS = 180L

        /** 日志里的键名，例如「下一首(87)」「语音助手(231)」。 */
        fun label(keyCode: Int): String {
            val name = when (keyCode) {
                KEYCODE_AUTO_MODE -> "模式键"
                KEYCODE_AUTO_VIDEO -> "全景360键"
                KEYCODE_HOME -> "主页"
                KEYCODE_BACK -> "返回"
                KEYCODE_CALL -> "接听电话"
                KEYCODE_ENDCALL -> "挂断电话"
                KEYCODE_DPAD_LEFT -> "左移/上一项"
                KEYCODE_DPAD_RIGHT -> "右移/下一项"
                KEYCODE_DPAD_CENTER -> "确认"
                KEYCODE_HEADSETHOOK -> "通话/耳机键"
                KEYCODE_MEDIA_PLAY_PAUSE -> "播放暂停"
                KEYCODE_MEDIA_STOP -> "停止"
                KEYCODE_MEDIA_NEXT -> "下一首"
                KEYCODE_MEDIA_PREVIOUS -> "上一首"
                KEYCODE_MEDIA_REWIND -> "快退"
                KEYCODE_MEDIA_FAST_FORWARD -> "快进"
                KEYCODE_MEDIA_PLAY -> "播放"
                KEYCODE_MEDIA_PAUSE -> "暂停"
                KEYCODE_QUICK_SETTINGS -> "快捷设置"
                KEYCODE_APP_SWITCH -> "多任务"
                KEYCODE_ASSIST -> "快捷助手"
                KEYCODE_VOICE_ASSIST -> "语音助手"
                KEYCODE_SHORTCUT_NAV -> "打开地图(509)"
                KEYCODE_SHORTCUT_MEDIA -> "打开音乐(509)"
                KEYCODE_SHORTCUT_TEL -> "打开电话(509)"
                KEYCODE_BYD_VOICE, KEYCODE_BYD_VOICE_LONG, KEYCODE_BYD_CARPLAY_VOICE, KEYCODE_BYD_CARPLAY_VOICE_LONG -> "比亚迪语音键"
                KEYCODE_BYD_DIAL_ANSWER -> "比亚迪接听键"
                KEYCODE_BYD_HANG_UP, KEYCODE_BYD_MULTIPLEXING -> "比亚迪挂断键"
                KEYCODE_BYD_PLAY_PAUSE, KEYCODE_BYD_PLAY_PAUSE_DILINK3 -> "比亚迪播放键"
                else -> "键"
            }
            return "$name($keyCode)"
        }
    }
}

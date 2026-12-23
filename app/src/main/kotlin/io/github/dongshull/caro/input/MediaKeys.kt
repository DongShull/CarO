package io.github.dongshull.caro.input

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.core.session.SessionAction
import io.github.dongshull.caro.core.session.SessionOutput
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.MediaKeyForwarder
import io.github.dongshull.caro.platform.media.MediaKeySession
import io.github.dongshull.caro.platform.media.WheelAction
import io.github.dongshull.caro.platform.media.WheelKey
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.settings.MediaKeyPreferences

/**
 * 车机方向盘与硬件媒体键总控（全进程唯一，HiCar 有线/无线 + CarPlay 等全部扩展协议共用）。日志标签 `CarO-Keys`。
 *
 * 四个入口共用同一个 [MediaKeyForwarder]（自定义物理键映射 + 内置比亚迪键码归一化 + 配对按下抬起 + 多入口去重）：
 * 1. **全局无障碍按键服务**（[onAccessibilityKey]，可选）：捕获比亚迪等原车在系统层拦截的特殊键及后台物理键；
 * 2. **前台窗口**（[onWindowKey]）：零权限兜底，主界面收到物理键时即刻转发；
 * 3. **媒体按钮会话**（[MediaKeySession]）：切回桌面时只要当前协议拿着媒体焦点就照常切歌；
 * 4. **系统广播**（[onBroadcastKey]）：进程级监听比亚迪挂断广播 `CLOSE_BLUETOOTHSETTING`，后台通话也能一键挂断。
 */
object MediaKeys {
    private const val TAG = "CarO-Keys"

    /**
     * 一次投屏连接：[label] 用于日志，[send] 把通用按键投给当前活跃协议（主线程上调用，不阻塞）；
     * [wakeVoice] 非空时（HiCar 通道）语音助手唤醒改走协议专用语音指令，为空时（CarPlay 通道）保留 231 按键包。
     */
    class Target(
        val label: String,
        val wakeVoice: (() -> Unit)? = null,
        /** 导航键（返回 / 主页 / 多任务 / 快捷设置）专用通道（HiCar 走 550 虚拟键及融合桌面本地返回，CarPlay 为空则沿用通用按键包）。 */
        val sendNavigationKey: ((keyCode: Int) -> Boolean)? = null,
        /** 车主自定义学习的 HiCar 509 直达快捷键（NAVIGATION / MEDIA / TEL）专用发送通道。 */
        val sendShortcutKey: ((rawKeyCode: Int, resolvedKeyCode: Int, keyCode509: String) -> Boolean)? = null,
        /** 并行通道钩子（仅 HiCar 509/555 在各自规范页插头插通时使用；默认拔出时无副作用，绝不动 UIBC）。 */
        val onHiCarParallelKey: ((rawKeyCode: Int, resolvedKeyCode: Int) -> Unit)? = null,
        val send: (HiSightInput.Key) -> Unit,
    ) {
        internal var keysReady = false
        internal var mediaFocus = false
        internal var retired = false

        companion object {
            /** 为 CarPlay 等通用 [ProjectionInput.Key] 扩展后端创建统一目标。 */
            fun forProjection(label: String, send: (ProjectionInput.Key) -> Unit): Target =
                Target(label) { key ->
                    val action = if (key.action == HiSightInput.Key.Action.DOWN) {
                        ProjectionInput.Key.Action.DOWN
                    } else {
                        ProjectionInput.Key.Action.UP
                    }
                    send(ProjectionInput.Key(action = action, keyCode = key.keyCode, metaState = key.metaState))
                }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    // 以下只在主线程上访问。
    private val forwarder = MediaKeyForwarder().apply {
        navigationKeysActive = false
        shortcutKeysActive = false
    }
    private var navigationActive = false
    private var shortcutActive = false
    /** DiPlay CarPlayMediaButton: BYD LP names vary by firmware, never assume numeric codes. */
    fun probeLongPress() {
        val names = mapOf(
            "KEYCODE_AUTO_MEDIA_NEXT_LP" to MediaKeyForwarder.KEYCODE_MEDIA_FAST_FORWARD,
            "KEYCODE_AUTO_MEDIA_PREVIOUS_LP" to MediaKeyForwarder.KEYCODE_MEDIA_REWIND,
        )
        val found = mutableMapOf<Int, Int>()
        names.forEach { (name, target) ->
            val code = runCatching { KeyEvent.keyCodeFromString(name) }.getOrDefault(0)
            if (code > 0) found[code] = target
        }
        if (found.size < names.size) {
            for (code in 1..1023) {
                val name = runCatching { KeyEvent.keyCodeToString(code) }.getOrNull() ?: continue
                names[name]?.let { found[code] = it }
            }
        }
        forwarder.vendorLongPress = found.toMap()
        Log.i(TAG, "比亚迪长按键 LP 映射=$found，内置播放 331、语音 304/312")
    }

    private var appContext: Context? = null
    private var target: Target? = null
    private var session: MediaKeySession? = null
    private var pendingVoiceRunnable: Runnable? = null
    private var starEnabled = false
    private var starDown = false
    private var pendingStar: Runnable? = null

    private fun resetStar() {
        pendingStar?.let { main.removeCallbacks(it) }
        pendingStar = null
        starDown = false
    }

    // Only the driver's learned play/pause button. Never infer a wheel key from dial-pad STAR.
    private fun starGesture(event: KeyEvent, device: String): Boolean {
        if (!starEnabled || !forwarder.ready || !forwarder.mediaKeysEnabled) return false
        val binding = forwarder.customBindings[WheelAction.PLAY_PAUSE] ?: return false
        if (!binding.matches(event.keyCode, event.scanCode, device)) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            starDown = true
            return true
        }
        if (!starDown) return false
        starDown = false
        if (event.isCanceled) return true
        val twice = pendingStar != null
        resetStar()
        val held = event.eventTime - event.downTime >= android.view.ViewConfiguration.getLongPressTimeout()
        if (held || twice) {
            val key = if (held) MediaKeyForwarder.KEYCODE_MEDIA_PREVIOUS else MediaKeyForwarder.KEYCODE_MEDIA_NEXT
            onBroadcastKey(key, "星键手势")
        } else {
            val single = Runnable {
                pendingStar = null
                onBroadcastKey(MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE, "星键单击")
            }
            pendingStar = single
            main.postDelayed(single, android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
        }
        return true
    }


    /** 当前按键学习监听（非空时，窗口与无障碍服务同时捕获下一个物理键按下并回传给设置页）。 */
    private var learningCallback: ((WheelKey) -> Unit)? = null
    private var learningTimeout: Runnable? = null

    /** 启动一次方向盘物理按键学习（默认 10 秒超时；同时监听前台窗口与全局无障碍服务，先到者胜出）。 */
    fun startLearning(timeoutMs: Long = 10_000L, onCaptured: (WheelKey) -> Unit, onTimeout: () -> Unit = {}) {
        main.post {
            cancelLearningLocked()
            learningCallback = onCaptured
            val timeout = Runnable {
                if (learningCallback === onCaptured) {
                    learningCallback = null
                    learningTimeout = null
                    onTimeout()
                }
            }
            learningTimeout = timeout
            main.postDelayed(timeout, timeoutMs)
        }
    }

    /** 取消当前按键学习。 */
    fun cancelLearning() {
        main.post { cancelLearningLocked() }
    }

    private fun cancelLearningLocked() {
        learningCallback = null
        learningTimeout?.let(main::removeCallbacks)
        learningTimeout = null
    }

    /** 这次连接可以发键了（HiCar 接受 PLAY，或 CarPlay 进入投屏态）。 */
    fun ready(context: Context, target: Target) {
        val app = context.applicationContext ?: context
        main.post {
            if (target.retired) return@post
            appContext = app
            this.target?.takeIf { it !== target }?.let {
                Log.w(TAG, "上一个连接（${it.label}）没报结束，按已结束处理")
                cancelPendingVoice()
                forwarder.ready = false
            }
            val prefs = MediaKeyPreferences(app)
            resetStar()
            starEnabled = prefs.starGestures
            val musicOn = prefs.enabled
            val voiceOn = prefs.voiceKeysEnabled
            val doubleVoice = prefs.doublePressVoice
            val voiceLongOnly = prefs.voiceLongPressOnly
            val blockCarVoice = prefs.blockCarVoiceDuringProjection
            val callOn = prefs.callKeysEnabled
            val bindings = prefs.customBindings()
            this.target = target
            target.keysReady = true
            applyForwarderSettings(musicOn, voiceOn, doubleVoice, voiceLongOnly, blockCarVoice, callOn, bindings)
            forwarder.ready = true
            Log.i(
                TAG,
                "按键已就绪（${target.label}）：切歌=${yesNo(musicOn)}，语音键=${yesNo(voiceOn)}" +
                    "${if (doubleVoice) "(双击)" else ""}${if (voiceLongOnly) "(仅长按)" else ""}${if (blockCarVoice) "(屏蔽原车语音)" else ""}，" +
                    "通话键=${yesNo(callOn)}，自定义映射=${bindings.size}项；替手机拿着媒体焦点：${yesNo(target.mediaFocus)}",
            )
            updateSession("按键就绪")
        }
    }

    /** 设置页实时切换开关或学习新按键后同步给当前转发器（立即生效，无需重连）。 */
    fun syncPreferences(context: Context) {
        val app = context.applicationContext ?: context
        main.post {
            val prefs = MediaKeyPreferences(app)
            resetStar()
            starEnabled = prefs.starGestures
            val musicOn = prefs.enabled
            val voiceOn = prefs.voiceKeysEnabled
            val doubleVoice = prefs.doublePressVoice
            val voiceLongOnly = prefs.voiceLongPressOnly
            val blockCarVoice = prefs.blockCarVoiceDuringProjection
            val callOn = prefs.callKeysEnabled
            val bindings = prefs.customBindings()
            applyForwarderSettings(musicOn, voiceOn, doubleVoice, voiceLongOnly, blockCarVoice, callOn, bindings)
            Log.i(
                TAG,
                "已更新方向盘按键配置：切歌=${yesNo(musicOn)}，语音键=${yesNo(voiceOn)}" +
                    "${if (doubleVoice) "(双击)" else ""}${if (voiceLongOnly) "(仅长按)" else ""}${if (blockCarVoice) "(屏蔽原车语音)" else ""}，" +
                    "通话键=${yesNo(callOn)}，自定义映射=${bindings.size}项",
            )
            updateSession("配置更新")
        }
    }

    private fun applyForwarderSettings(
        musicOn: Boolean,
        voiceOn: Boolean,
        doubleVoice: Boolean,
        voiceLongOnly: Boolean,
        blockCarVoice: Boolean,
        callOn: Boolean,
        bindings: Map<WheelAction, WheelKey>,
    ) {
        if (!voiceOn || !doubleVoice) cancelPendingVoice()
        forwarder.mediaKeysEnabled = musicOn
        forwarder.voiceKeysEnabled = voiceOn
        forwarder.doublePressVoice = doubleVoice
        forwarder.voiceLongPressOnly = voiceLongOnly
        forwarder.blockCarVoiceDuringProjection = blockCarVoice
        forwarder.callKeysEnabled = callOn
        forwarder.customBindings = bindings
        forwarder.navigationKeysActive = navigationActive
        forwarder.shortcutKeysActive = shortcutActive
    }

    /** 同步主界面是否正处于可接管方向盘导航键（返回 / 主页 / 多任务 / 快捷设置 / 焦点确认）的投屏画面前台。 */
    fun setNavigationActive(active: Boolean) {
        main.post {
            if (navigationActive == active && forwarder.navigationKeysActive == active) return@post
            navigationActive = active
            forwarder.navigationKeysActive = active
            Log.i(TAG, "方向盘导航键接管状态：active=$active")
        }
    }

    /** 同步主界面是否正处于可接管 HiCar 509 应用直达快捷键的 CarO 前台（融合桌面或投屏，非设置页）。 */
    fun setShortcutActive(active: Boolean) {
        main.post {
            if (shortcutActive == active && forwarder.shortcutKeysActive == active) return@post
            shortcutActive = active
            forwarder.shortcutKeysActive = active
            Log.i(TAG, "方向盘应用快捷键接管状态：active=$active")
        }
    }

    private fun cancelPendingVoice() {
        pendingVoiceRunnable?.let(main::removeCallbacks)
        pendingVoiceRunnable = null
    }

    /** 连接收尾：不再转键，关掉媒体按钮会话。可重复调用。 */
    fun gone(target: Target) {
        main.post {
            target.retired = true
            target.keysReady = false
            target.mediaFocus = false
            if (this.target !== target) return@post
            resetStar()
            this.target = null
            cancelPendingVoice()
            forwarder.phoneVoiceActive = false
            forwarder.ready = false
            Log.i(TAG, "按键停用（${target.label}）：连接结束，媒体键交还车机")
            updateSession("连接结束")
        }
    }

    /** 同步 HiCar 505 语音助手唤醒状态给方向盘转发器，用于双击/单击小迪去重。 */
    fun onPhoneVoiceState(active: Boolean) {
        main.post {
            if (forwarder.phoneVoiceActive == active) return@post
            forwarder.phoneVoiceActive = active
            if (active) cancelPendingVoice()
            Log.i(TAG, "505 语音状态同步至方向盘去重：phoneVoiceActive=$active")
        }
    }

    /** 我们是不是在替手机拿着媒体焦点（HiCar 音频焦点或 CarPlay 媒体流状态变化）。 */
    fun mediaFocus(target: Target, held: Boolean) {
        main.post {
            if (target.retired || target.mediaFocus == held) return@post
            target.mediaFocus = held
            if (this.target !== target) return@post
            Log.i(TAG, "替手机拿着媒体焦点：${yesNo(held)}（${target.label}）")
            updateSession(if (held) "拿到媒体焦点" else "媒体焦点放掉了")
        }
    }

    /** 投屏参数协商完了（任意线程）：记一行这次能不能转键。 */
    fun negotiated(target: Target, declared: Boolean, keyInput: Boolean) {
        when {
            !declared -> Log.i(TAG, "（${target.label}）设置里关了方向盘按键，这次没声明按键")
            keyInput -> Log.i(TAG, "（${target.label}）手机选回了按键事件，手机接受 PLAY 后开始转键")
            else -> Log.w(TAG, "（${target.label}）手机没选回按键事件或没给回控端口：这次方向盘按键不可用，投屏照常")
        }
    }

    /** 协议线程上把一个按键交给 HiCar 会话，写一行发出了多少字节。 */
    fun sendNow(label: String, key: HiSightInput.Key, send: (HiSightInput) -> List<SessionOutput>): List<SessionOutput> {
        val what = "${if (key.action == HiSightInput.Key.Action.DOWN) "按下" else "抬起"} ${MediaKeyForwarder.label(key.keyCode)}"
        return try {
            val outputs = send(key)
            val bytes = outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 }
            if (bytes > 0) {
                Log.i(TAG, "（$label）回控连接写出按键包：$what，$bytes 字节")
            } else {
                Log.w(TAG, "（$label）$what 没发出：回控连接还没就绪或会话已结束")
            }
            outputs
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "（$label）$what 没发出：${e.message}")
            emptyList()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "（$label）$what 没发出：${e.message}")
            emptyList()
        }
    }

    /** 协议线程上向 HiCar 发送专用语音唤醒指令（DMSDP module=1 / type=2），并记录写出字节数。 */
    fun sendVoiceWakeupNow(label: String, send: () -> List<SessionOutput>): List<SessionOutput> {
        return try {
            val outputs = send()
            val bytes = outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 }
            if (bytes > 0) {
                Log.i(TAG, "（$label）HiCar 专用语音指令写出成功（DMSDP module=1/type=2 唤醒小艺），$bytes 字节")
                io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                    2,
                    io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                    "SEND module=1 type=2 唤醒小艺($bytes 字节)",
                    missingSignal = "无缺失（语音唤醒已打通）",
                )
            } else if (!io.github.dongshull.caro.byd.HiCarCapabilityRegistry.isPlugged(2)) {
                Log.i(TAG, "（$label）HiCar 专用语音指令已阻断：规范页 Type 2 插头已拔出")
                io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                    2,
                    io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                    "BLOCKED(插头已拔出) module=1 type=2 未发出（$label）",
                    stepSend = "已阻断（插头已拔出，未发给手机）",
                    stepAck = "未发送（插头断开）",
                )
            } else {
                Log.w(TAG, "（$label）HiCar 专用语音指令未发出：DMSDP 控制通道未加密或会话已结束")
                io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                    2,
                    io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                    "SEND 失败：控制通道未加密或会话已结束（$label）",
                    stepSend = "发送失败（控制通道未加密或会话已结束）",
                    stepAck = "未送达",
                )
            }
            outputs
        } catch (e: RuntimeException) {
            Log.w(TAG, "（$label）HiCar 专用语音指令发送失败：${e.message}")
            emptyList()
        }
    }

    /** 主界面收到的按键（主线程，在交给界面之前）。学习模式或命中转发时吃掉事件。 */
    fun onWindowKey(event: KeyEvent): Boolean {
        if (tryCaptureForLearning(event)) return true
        return handle(event, MediaKeyForwarder.Source.WINDOW)
    }

    /** 全局无障碍按键服务收到的物理键（主线程）。学习模式或命中转发时吃掉事件。 */
    fun onAccessibilityKey(event: KeyEvent): Boolean {
        if (tryCaptureForLearning(event)) return true
        return handle(event, MediaKeyForwarder.Source.ACCESSIBILITY)
    }

    /** 系统广播收到的方向盘键（例如比亚迪挂断广播 CLOSE_BLUETOOTHSETTING），主线程调用。 */
    fun onBroadcastKey(rawKeyCode: Int, sourceLabel: String): Boolean {
        val result = forwarder.onSyntheticPress(rawKeyCode)
        Log.i(
            TAG,
            "收到系统广播 ${MediaKeyForwarder.label(rawKeyCode)}（$sourceLabel）：${result.note}",
        )
        deliver(result, rawKeyCode)
        return result.handled
    }

    // ---------------- 主线程 ----------------

    private fun tryCaptureForLearning(event: KeyEvent): Boolean {
        val cb = learningCallback ?: return false
        if (event.action == KeyEvent.ACTION_UP) return true
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val key = WheelKey(
            keyCode = event.keyCode,
            scanCode = event.scanCode,
            device = deviceName(event),
        )
        cancelLearningLocked()
        Log.i(TAG, "按键学习捕获：${key.displayLabel()}（device=${key.device}）")
        cb(key)
        return true
    }

    private fun handle(event: KeyEvent, source: MediaKeyForwarder.Source): Boolean {
        val down = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        val device = deviceName(event)
        if (starGesture(event, device)) return true
        val resolved = forwarder.resolveTargetKeyCode(event.keyCode, event.scanCode, device)
        val isVoiceKey = resolved in MediaKeyForwarder.VOICE_KEY_CODES || event.keyCode in MediaKeyForwarder.BYD_VOICE_KEY_CODES
        if (isVoiceKey && target?.wakeVoice != null && !io.github.dongshull.caro.byd.HiCarCapabilityRegistry.isPlugged(2)) {
            if (down && event.repeatCount == 0) {
                Log.i(
                    TAG,
                    "BLOCKED(插头已拔出) Type 2 已断开，方向盘语音键不拦截直接放行原车小迪(raw=${event.keyCode} src=${source.label} t=${event.eventTime})",
                )
                io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                    2,
                    io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                    "插头已拔出：语音键已放行原车小迪",
                    stepRaw = "方向盘语音键(raw=${event.keyCode} src=${source.label})",
                    stepTranslated = "Type 2 熔断断开，不吞键",
                    stepSend = "已阻断（插头已拔出，未发给手机）",
                    stepAck = "未发送（已放行原车语音）",
                )
            }
            return false
        }
        val result = forwarder.onKey(
            rawKeyCode = event.keyCode,
            scanCode = event.scanCode,
            deviceName = device,
            down = down,
            repeatCount = event.repeatCount,
            eventTime = event.eventTime,
        )
        if (event.repeatCount == 0 && (isVoiceKey || result.handled || result.deferredVoiceTrigger || isMappedOrKnown(event.keyCode, event.scanCode, device) || event.keyCode >= 200)) {
            val plug2 = io.github.dongshull.caro.byd.HiCarCapabilityRegistry.isPlugged(2)
            Log.i(
                TAG,
                "方向盘按键 raw=${MediaKeyForwarder.label(event.keyCode)}(code=${event.keyCode},scan=${event.scanCode},dev=$device) " +
                    "-> resolved=${MediaKeyForwarder.label(resolved)} action=${if (down) "DOWN" else "UP"} " +
                    "src=${source.label} t=${event.eventTime} ready=${forwarder.ready} " +
                    "voiceOn=${forwarder.voiceKeysEnabled} doubleVoice=${forwarder.doublePressVoice} " +
                    "blockCar=${forwarder.blockCarVoiceDuringProjection} voice505=${forwarder.phoneVoiceActive} plug2=$plug2 " +
                    "-> handled=${result.handled} sent=${result.keys.size} triggerVoice=${result.deferredVoiceTrigger} 结论=${result.note}",
            )
        }
        deliver(result, event.keyCode)
        if (result.deferredVoiceTrigger) {
            cancelPendingVoice()
            triggerPhoneVoiceNow(event.keyCode, event.eventTime, source)
        }
        return result.handled
    }

    private fun isMappedOrKnown(code: Int, scan: Int, device: String): Boolean {
        val resolved = forwarder.resolveTargetKeyCode(code, scan, device)
        return resolved in MediaKeyForwarder.ALL_SUPPORTED_KEY_CODES ||
            forwarder.customBindings.values.any { it.matches(code, scan, device) }
    }

    private fun triggerPhoneVoiceNow(rawKeyCode: Int, eventTime: Long, source: MediaKeyForwarder.Source) {
        val current = target
        if (current == null || !forwarder.ready || !forwarder.voiceKeysEnabled || !forwarder.doublePressVoice) {
            Log.w(
                TAG,
                "双击语音触发跳过：target=${current?.label ?: "无"} ready=${forwarder.ready} " +
                    "voiceOn=${forwarder.voiceKeysEnabled} doubleVoice=${forwarder.doublePressVoice} raw=$rawKeyCode t=$eventTime",
            )
            return
        }
        val dedicatedWake = current.wakeVoice
        if (dedicatedWake != null) {
            val plugged = io.github.dongshull.caro.byd.HiCarCapabilityRegistry.isPlugged(2)
            if (!plugged) {
                Log.i(TAG, "BLOCKED(插头已拔出) module=1 type=2 方向盘双击语音键已拦截，未唤醒小艺（${current.label} raw=$rawKeyCode src=${source.label} t=$eventTime）")
                io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                    2,
                    io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                    "插头已拔出：方向盘双击未发给手机 (${current.label})",
                    stepRaw = "方向盘语音键双击(raw=$rawKeyCode src=${source.label} t=$eventTime)",
                    stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
                    stepSend = "已阻断（插头已拔出，未发给手机）",
                    stepAck = "未发送（插头断开）",
                )
                return
            }
            Log.i(TAG, "双击语音键命中，发送 HiCar Type 2 唤醒小艺（${current.label} raw=$rawKeyCode src=${source.label} t=$eventTime plug2=true）")
            io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                2,
                io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                "SEND module=1 type=2 wakeType=buttonPress intent=startVoiceRecognize (${current.label})",
                missingSignal = "无缺失（方向盘双击已触发小艺唤醒）",
                stepRaw = "方向盘语音键双击(raw=$rawKeyCode src=${source.label} t=$eventTime)",
                stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
                stepSend = "已提交发送 module=1 type=2 唤醒小艺",
                stepAck = "等待手机 505 voiceState=1",
            )
            dedicatedWake.invoke()
        } else {
            Log.i(TAG, "双击语音键命中，发送 CarPlay 按键包唤醒 Siri（${current.label}，231 DOWN/UP）")
            current.send(HiSightInput.Key(HiSightInput.Key.Action.DOWN, MediaKeyForwarder.KEYCODE_VOICE_ASSIST, 0))
            current.send(HiSightInput.Key(HiSightInput.Key.Action.UP, MediaKeyForwarder.KEYCODE_VOICE_ASSIST, 0))
        }
    }

    private fun deliver(result: MediaKeyForwarder.Result, rawKeyCode: Int = 0) {
        if (result.keys.isEmpty()) return
        val current = target ?: return
        val dedicatedWake = current.wakeVoice
        for (key in result.keys) {
            if (key.keyCode in MediaKeyForwarder.VOICE_KEY_CODES && dedicatedWake != null) {
                if (key.action == HiSightInput.Key.Action.DOWN) {
                    val plugged = io.github.dongshull.caro.byd.HiCarCapabilityRegistry.isPlugged(2)
                    if (!plugged) {
                        Log.i(TAG, "BLOCKED(插头已拔出) module=1 type=2 方向盘双击语音键已拦截，未唤醒小艺")
                        io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                            2,
                            io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                            "插头已拔出：方向盘双击未发给手机 (${current.label})",
                            stepRaw = "方向盘语音键双击(keyCode=${key.keyCode})",
                            stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
                            stepSend = "已阻断（插头已拔出，未发给手机）",
                            stepAck = "未发送（插头断开）",
                        )
                        continue
                    }
                    Log.i(TAG, "发给手机（${current.label}）：HiCar 专用语音指令（唤醒小艺，替代通用 231 按键包）")
                    io.github.dongshull.caro.byd.HiCarCapabilityRegistry.update(
                        2,
                        io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability.AVAILABLE,
                        "SEND module=1 type=2 wakeType=buttonPress intent=startVoiceRecognize (${current.label})",
                        missingSignal = "无缺失（方向盘双击已触发小艺唤醒）",
                        stepRaw = "方向盘语音键双击(keyCode=${key.keyCode})",
                        stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
                        stepSend = "已发送 module=1 type=2 唤醒小艺",
                        stepAck = "等待手机 505 voiceState=1",
                    )
                    dedicatedWake.invoke()
                }
                continue
            }
            val explicit509 = io.github.dongshull.caro.byd.HiCarMediaChannelHelper.mapExplicitShortcutTo509(key.keyCode)
            if (explicit509 != null) {
                if (key.action == HiSightInput.Key.Action.DOWN) {
                    val shortcutSend = current.sendShortcutKey
                    if (shortcutSend != null) {
                        val ok = shortcutSend(rawKeyCode.takeIf { it > 0 } ?: key.keyCode, key.keyCode, explicit509)
                        Log.i(
                            TAG,
                            "发给手机（${current.label}）：方向盘自定义快捷键走 509（$explicit509，submitted=$ok）",
                        )
                    } else {
                        Log.i(TAG, "忽略 HiCar 509 快捷键 $explicit509：当前协议（${current.label}）不支持")
                    }
                }
                continue
            }
            val action550 = io.github.dongshull.caro.byd.HiCarMediaChannelHelper.mapKeyCodeTo550Action(key.keyCode)
            val navSend = current.sendNavigationKey
            if (action550 != null && navSend != null) {
                if (key.action == HiSightInput.Key.Action.DOWN) {
                    val ok = navSend(key.keyCode)
                    Log.i(
                        TAG,
                        "发给手机（${current.label}）：方向盘导航键走 550（${MediaKeyForwarder.label(key.keyCode)}，action=$action550，submitted=$ok）",
                    )
                    current.onHiCarParallelKey?.invoke(rawKeyCode.takeIf { it > 0 } ?: key.keyCode, key.keyCode)
                }
                continue
            }
            if (navSend == null &&
                (key.keyCode == MediaKeyForwarder.KEYCODE_APP_SWITCH || key.keyCode == MediaKeyForwarder.KEYCODE_QUICK_SETTINGS)
            ) {
                if (key.action == HiSightInput.Key.Action.DOWN) {
                    Log.i(TAG, "忽略 550 专属虚拟键 ${MediaKeyForwarder.label(key.keyCode)}：当前协议（${current.label}）不支持")
                }
                continue
            }
            val channelTag = if (dedicatedWake == null) "CarPlay 按键包" else "通用按键包"
            Log.i(
                TAG,
                "发给手机（${current.label}）：$channelTag（${if (key.action == HiSightInput.Key.Action.DOWN) "按下" else "抬起"} " +
                    "${MediaKeyForwarder.label(key.keyCode)}）",
            )
            current.send(key)
            if (key.action == HiSightInput.Key.Action.DOWN) {
                current.onHiCarParallelKey?.invoke(rawKeyCode.takeIf { it > 0 } ?: key.keyCode, key.keyCode)
            }
        }
    }

    private fun deviceName(event: KeyEvent): String =
        runCatching { InputDevice.getDevice(event.deviceId)?.name }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: WheelKey.UNKNOWN_DEVICE

    /** 投屏期间只要按键就绪且开启了媒体键转发，就持续保持媒体按钮会话活跃（暂停或未开歌时按方向盘也能直接起播/切歌）。 */
    private fun updateSession(why: String) {
        val current = target
        val want = current != null && current.keysReady && forwarder.mediaKeysEnabled
        val open = session
        if (want && open == null) {
            val context = appContext ?: return
            session = try {
                MediaKeySession(context, SESSION_TAG, SessionListener)
            } catch (e: RuntimeException) {
                Log.w(TAG, "建媒体按钮会话失败（${e.javaClass.simpleName}：${e.message}），只能在投屏页前台时转键")
                null
            }
            if (session != null) Log.i(TAG, "建媒体按钮会话（$why）：投屏期间暂停或退到后台时按方向盘也转给手机")
        } else if (!want && open != null) {
            open.close()
            session = null
            Log.i(TAG, "关媒体按钮会话（$why）：投屏结束或关闭媒体键，方向盘键交还车机")
        }
    }

    private object SessionListener : MediaKeySession.Listener {
        override fun onMediaKey(event: KeyEvent): Boolean = handle(event, MediaKeyForwarder.Source.SESSION)

        override fun onCommand(command: MediaKeyForwarder.Command) {
            val result = forwarder.onCommand(command)
            Log.i(TAG, "收到播放控制命令 ${MediaKeyForwarder.label(command.keyCode)}，来自媒体会话：${result.note}")
            deliver(result)
        }
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    private const val SESSION_TAG = "CarO"
}

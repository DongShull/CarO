package org.caro.receiver.audio

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.caro.receiver.protocolhost.ProtocolCapabilityRegistry
import org.caro.receiver.core.dmsdp.audio.AudioBus
import org.caro.receiver.core.dmsdp.audio.AudioCodec
import org.caro.receiver.core.dmsdp.audio.AudioEndReason
import org.caro.receiver.core.dmsdp.audio.AudioEvent
import org.caro.receiver.core.dmsdp.audio.AudioPacket
import org.caro.receiver.core.dmsdp.audio.AudioRoute
import org.caro.receiver.core.dmsdp.audio.AudioStreamInfo
import org.caro.receiver.core.dmsdp.audio.AudioStreamListener
import org.caro.receiver.core.dmsdp.audio.CarAudioFocus
import org.caro.receiver.core.dmsdp.audio.ControlAudioSupersede
import org.caro.receiver.core.dmsdp.audio.LaneRouteStickiness
import org.caro.receiver.core.dmsdp.audio.PcmByteOrder
import org.caro.receiver.core.dmsdp.audio.PhoneAudioFocus
import org.caro.receiver.core.dmsdp.audio.PhoneCallPhase
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.media.AudioFocusController
import org.caro.receiver.platform.media.AudioFocusPolicy
import org.caro.receiver.platform.media.AudioPlayer
import org.caro.receiver.platform.media.AudioTuning
import org.caro.receiver.platform.media.AudioUsage
import org.caro.receiver.settings.AudioPreferences
import java.io.Closeable
import java.util.EnumMap

/**
 * 一次连接的声音出口：接会话的音频回调（都在协议线程上），按数据会话里的每一路（SSRC）和它该放的通道各建一个
 * [AudioPlayer]：媒体、导航、提示与语音、通话各用各的音轨用途，导航放完不影响音乐。调试构建顺带把原始字节和识别结果
 * 写进抓包文件（[AudioCapture]）。日志标签 `CarO-Audio`。
 *
 * - 播放器在这一路第一包音频到来时才建（采样参数取自那次数据会话，编码按载荷判断的实际编码），数据会话结束或数据连接断开就关。
 *   识别时判为「不像声音」的载荷不放，免得放出噪声。缓冲参数在连接开始时读一次设置。
 * - 音频焦点（[AudioFocusController]）：手机的焦点消息、各路开始和停止出声、手机的通话状态（来电 / 通话中 / 挂断）和
 *   语音助手状态交给它，它决定申请和放弃；车机别的应用抢走焦点时它让我们压低或静音，并经 [tellPhone] 告诉手机暂停或恢复；
 *   来电和通话中媒体在本地静音，挂断后恢复。
 * - 声明 PCM 时的判定（[AudioEvent.CodecVerdict]）按手机记进设置（[AudioPreferences.recordPcmVerdict]），
 *   「不出声」的手机下次连接改声明 AAC。
 * - 每一路每 [STATS_EVERY] 包记一行统计，带我们这边的延迟拆分。
 */
private const val PROFILE_HEADSET_CLIENT = 16

class AudioOutput(
    context: Context,
    private val attemptId: Int,
    /** 无线连接：音乐和导航多垫 [WIRELESS_CUSHION_MILLIS]（[AudioTuning.withCushion]），电话、提示与语音、铃声不垫。 */
    private val wireless: Boolean = false,
    private val restartMic: () -> Unit,
    /** 我们是不是在替手机拿着媒体焦点，变化时在焦点线程上回调（媒体按钮会话跟着它建和关）。 */
    private val mediaFocusChanged: (Boolean) -> Unit = {},
    /** 手机 505 语音助手状态变化回调，供方向盘语音键去重（拦截小迪）。 */
    private val voiceStateChanged: (Boolean) -> Unit = {},
    /** 把车机的焦点变化告诉手机（实现方投到协议线程上发）。 */
    private val tellPhone: (CarAudioFocus) -> Unit,
) : AudioStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val lock = Any()
    private val prefs = AudioPreferences(app)
    private val tuning: AudioTuning = prefs.playbackTuning()

    /**
     * 播视频时的音乐参数（音画同步模式）：兼顾音画同步与 AVM 全景 1～2 秒高负载抖动抗欠载，
     * 保持中等起播水位并把削峰上限保持在 2000ms，温和追赶（上限 1.08x），不申请低延迟输出避免抢占视频解码 CPU。
     */
    private val videoTuning: AudioTuning = prefs.playbackTuning().let {
        AudioTuning(
            startMillis = 320,
            targetMillis = 480,
            maxMillis = 2_000,
            trackMillis = 200,
            startWindowMillis = 0,
            trimHoldMillis = 600_000,
            extraDelayMillis = it.extraDelayMillis,
            catchUpToleranceMillis = if (wireless) 320 else it.catchUpToleranceMillis,
            lowLatency = false,
            mediaStream = it.mediaStream,
            navigationStream = it.navigationStream,
            navigationGainDb = it.navigationGainDb,
            maxCatchUpRate = VIDEO_SYNC_MAX_CATCH_UP,
        )
    }

    /**
     * 纯听歌/静态画面时的音乐深缓冲参数（无音画同步约束）：
     * 上限放大到 9000ms，将 Wi-Fi 周期性 1～3 秒断流+补包洪峰全部吸收进缓冲、彻底消除削峰丢音；
     * 积压超过 3000ms（target 800ms + tolerance 2200ms）后启用最高 1.10x 追赶平滑消化。
     */
    private val audioOnlyDeepTuning: AudioTuning = prefs.playbackTuning().let {
        AudioTuning(
            startMillis = 480,
            targetMillis = 800,
            maxMillis = AUDIO_ONLY_MAX_MILLIS,
            trackMillis = 200,
            startWindowMillis = 0,
            trimHoldMillis = 600_000,
            extraDelayMillis = it.extraDelayMillis,
            catchUpToleranceMillis = AUDIO_ONLY_CATCH_UP_TOLERANCE_MILLIS,
            lowLatency = false,
            mediaStream = it.mediaStream,
            navigationStream = it.navigationStream,
            navigationGainDb = it.navigationGainDb,
            maxCatchUpRate = AUDIO_ONLY_MAX_CATCH_UP,
        )
    }

    /** 抓包到第一次有音频回调时才建（没声明扬声器、手机没要声音的连接不用开线程和文件）。 */
    private var capture: AudioCapture? = null

    /** 一路一个播放器：键是（数据会话、路号），route 只用于标注当前声道，不参与查表。 */
    private val streams = LinkedHashMap<StreamKey, Stream>()
    private var fastStream0: Stream? = null
    private var fastStream1: Stream? = null
    private val unsupportedSessions = HashSet<String>()

    /** 焦点决定的各用途音量（新建的播放器也照这个设）。 */
    private val volumes = EnumMap<AudioUsage, Float>(AudioUsage::class.java)

    /** 最近一次收到控制连接上的声音的时间（elapsedRealtime）；在 [lock] 里读写。 */
    private var lastControlAudioAt = Long.MIN_VALUE / 2

    /** 最近一次收到数据连接上声音的时间（elapsedRealtime），用于丢弃控制连接重复音频。 */
    private var lastDataAudioAt = ControlAudioSupersede.NEVER
    private var supersededPackets = 0L

    /** 手机当前通话状态；挂断后关掉通话/铃声播放器并忽略延迟残留包，防止车机持续被当成通话中静音。 */
    private var callPhase = PhoneCallPhase.IDLE
    @Volatile
    private var voiceAssistantActive = false
    @Volatile
    private var micSessionActive = false
    private var lastCallAudioAt = Long.MIN_VALUE / 2
    /** 本通电话（当前 ACTIVE 段）是否真的收到过通话下行音频；从未收到时看门狗静默兜底不生效，防止把音频走 HFP 的真通话误判成卡死。 */
    private var callAudioSeenInPhase = false
    private var lastHangupAt = Long.MIN_VALUE / 2
    private var droppedCallPackets = 0L
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val callHandler = Handler(Looper.getMainLooper())
    private var inferredCallUntil = 0L
    private var callTimeoutScheduled = false
    private var callWatchdogScheduled = false
    private var voiceTimeoutScheduled = false
    private var voiceAssistantActivatedAt = 0L
    private val modeSession = modeGeneration.incrementAndGet()
    private val modeRetry = ModeRestoreRetry { delay, task ->
        callHandler.postDelayed({ synchronized(lock) { task() } }, delay)
    }

    private fun verifyModeAfterHangup() {
        modeRetry.schedule(
            eligible = { modeGeneration.get() == modeSession && !shouldUseCommunicationMode() && callPhase == PhoneCallPhase.IDLE },
            restore = {
                updateCommunicationMode(false, "挂断延迟复核", notifyMicRestart = false, retry = true)
                runCatching { audioManager?.mode }.getOrNull() == AudioManager.MODE_IN_COMMUNICATION
            },
        )
    }

    private var previousAudioMode: Int? = null
    private var restoreRoute: (() -> Unit)? = null
    private val plugListener: (Int, Boolean) -> Unit = { type, plugged ->
        if (!plugged) {
            if (type == 504) resetCallOnUnplug()
            else if (type == 505) resetVoiceOnUnplug()
        }
    }

    init {
        ProtocolCapabilityRegistry.addPlugListener(plugListener)
        synchronized(lock) { ensureNormalModeForMediaIfStale("音频会话初始化") }
    }

    /** 504 插头在通话中途被拔出时立即归零，防止残留 MODE_IN_COMMUNICATION 与媒体静音锁死。 */
    private fun resetCallOnUnplug() {
        val (stale, wasActive) = synchronized(lock) {
            if (closed) return
            val active = callPhase != PhoneCallPhase.IDLE || callTimeoutScheduled
            if (!active) return
            Log.w(TAG, "[$attemptId] 504 插头在通话期间被拔出，立即归零退出 MODE_IN_COMMUNICATION 并恢复媒体焦点")
            callPhase = PhoneCallPhase.IDLE
            callAudioSeenInPhase = false
            lastHangupAt = SystemClock.elapsedRealtime()
            clearInferredCall()
            cancelCallWatchdog()
            refreshCommunicationMode("504插头拔出安全复位")
            removeCallStreams() to true
        }
        stale.forEach { it.finish() }
        if (wasActive) focusController()?.callStateChanged(AudioFocusPolicy.CallPhase.IDLE)
    }

    /** 505 插头在语音助手唤醒中途被拔出时立即归零，防止永久卡死 MODE_IN_COMMUNICATION。 */
    private fun resetVoiceOnUnplug() {
        val wasActive = synchronized(lock) {
            if (closed || !voiceAssistantActive) return
            Log.w(TAG, "[$attemptId] 505 插头在语音激活期间被拔出，立即归零退出 MODE_IN_COMMUNICATION")
            voiceAssistantActive = false
            cancelVoiceAssistantTimeout()
            refreshCommunicationMode("505插头拔出安全复位")
            true
        }
        if (wasActive) {
            voiceStateChanged(false)
            focusController()?.assistantStateChanged(false, false)
        }
    }
    /** 通话/语音下行最近 PCM 峰值与时间戳（无锁读取，供 MicCapture 做下行感知回声抑制）。 */
    @Volatile
    private var farEndPeakValue = 0
    @Volatile
    private var farEndPeakAtMs = Long.MIN_VALUE / 2
    private val callTimeout = object : Runnable {
        override fun run() {
            val expired = synchronized(lock) {
                if (!callTimeoutScheduled) return
                val remaining = callGraceRemaining(inferredCallUntil, SystemClock.elapsedRealtime())
                if (remaining > 0) {
                    callHandler.postDelayed(this, remaining)
                    return
                }
                callTimeoutScheduled = false
                Log.i(TAG, "[$attemptId] 推断通话无包超时且宽限期结束，释放通话音轨")
                refreshCommunicationMode("推断通话超时")
                removeCallStreams()
            }
            expired.forEach { it.finish() }
        }
    }
    /**
     * 独立通话看门狗：只要通话状态非空闲就周期检查，不依赖麦克风启停那一刻是否排上定时。
     * 恢复判定和媒体音量恢复由 [AudioFocusPolicy.stuckCallWatchdog] 完成；触发后经
     * [FocusListener.onStuckCallRecovered] 退出通话模式、移除通话/铃声播放器并打印完整恢复日志。
     */
    private val callWatchdog = object : Runnable {
        override fun run() {
            val check = synchronized(lock) {
                if (closed) {
                    callWatchdogScheduled = false
                    return
                }
                val delayMs = nextCallWatchdogDelayMs(callPhase)
                if (delayMs == null) {
                    callWatchdogScheduled = false
                    return
                }
                callWatchdogScheduled = true
                callHandler.postDelayed(this, delayMs)
                Triple(micSessionActive, lastCallAudioAt, callAudioSeenInPhase)
            }
            focusController()?.stuckCallWatchdog(check.first, check.second, check.third)
        }
    }

    /** 当前是否处于通话音频态（含下行通话音频推断出的临时通话），供车机麦克风强回声门控使用。 */
    fun isCallAudioActive(): Boolean = synchronized(lock) {
        !closed && (callPhase.isActiveCall || callTimeoutScheduled)
    }

    /** 供 MicCapture 实时读取下行扬声器（通话/语音助手）当前发声峰值，超过回声尾音保持期自动归零。 */
    fun activeFarEndPeak(): Int {
        val peak = farEndPeakValue
        if (peak <= 0) return 0
        val age = SystemClock.elapsedRealtime() - farEndPeakAtMs
        return if (age in 0..FAR_END_HOLD_MS) peak else 0
    }

    /** 返回当前音频模式、扬声器路由、系统媒体/通话音量与通话/语音状态摘要，用于全链路无声与回声诊断日志。 */
    fun audioRouteSummary(): String {
        val manager = audioManager
        val mode = runCatching { manager?.mode }.getOrNull()
        val speaker = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                manager?.communicationDevice?.let { "${it.type}:${it.productName}" }
            } else {
                @Suppress("DEPRECATION")
                "speakerphone=${manager?.isSpeakerphoneOn}"
            }
        }.getOrNull()
        val musicVol = runCatching {
            manager?.let { "${it.getStreamVolume(AudioManager.STREAM_MUSIC)}/${it.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}" }
        }.getOrNull()
        val callVol = runCatching {
            manager?.let { "${it.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/${it.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}" }
        }.getOrNull()
        val mediaTrackVol = volumes[AudioUsage.MEDIA] ?: 1f
        return "audioMode=$mode route=$speaker musicVol=$musicVol callVol=$callVol mediaTrackVol=$mediaTrackVol " +
            "callPhase=$callPhase voice=$voiceAssistantActive mic=$micSessionActive farEndPeak=${activeFarEndPeak()}"
    }

    /** MicInput 在麦克风会话开始/结束时回调，提前进入或退出 MODE_IN_COMMUNICATION，保证 HAL AEC 参考建立在录音之前（且不反调 restartMic 造成双开）。 */
    fun onMicActive(active: Boolean) {
        synchronized(lock) {
            if (closed || micSessionActive == active) return
            micSessionActive = active
            Log.i(TAG, "[$attemptId] 麦克风会话状态变化：active=$active | ${audioRouteSummary()}")
            refreshCommunicationMode(if (active) "麦克风启动" else "麦克风停止", notifyMicRestart = false)
            if (callPhase != PhoneCallPhase.IDLE) scheduleCallWatchdog()
        }
    }

    /** 兜底防 505 语音状态丢结束包导致永久卡在 MODE_IN_COMMUNICATION。 */
    private val voiceAssistantTimeout = object : Runnable {
        override fun run() {
            val reset = synchronized(lock) {
                if (!voiceTimeoutScheduled || closed) {
                    voiceTimeoutScheduled = false
                    return
                }
                if (!voiceAssistantActive) {
                    voiceTimeoutScheduled = false
                    return
                }
                if (micSessionActive) {
                    callHandler.postDelayed(this, VOICE_ASSISTANT_RECHECK_MS)
                    return
                }
                val elapsed = SystemClock.elapsedRealtime() - voiceAssistantActivatedAt
                if (elapsed < VOICE_ASSISTANT_TIMEOUT_MS) {
                    callHandler.postDelayed(this, VOICE_ASSISTANT_TIMEOUT_MS - elapsed)
                    return
                }
                voiceTimeoutScheduled = false
                voiceAssistantActive = false
                Log.w(TAG, "[$attemptId] 505 语音助手已持续 ${elapsed}ms 未收到结束包(voiceState=0)且麦克风已停，自动复位退出通话模式")
                refreshCommunicationMode("505语音超时兜底恢复")
                true
            }
            if (reset) {
                voiceStateChanged(false)
                focusController()?.assistantStateChanged(false, false)
            }
        }
    }

    private fun scheduleVoiceAssistantTimeout() {
        voiceAssistantActivatedAt = SystemClock.elapsedRealtime()
        if (voiceTimeoutScheduled) callHandler.removeCallbacks(voiceAssistantTimeout)
        voiceTimeoutScheduled = true
        callHandler.postDelayed(voiceAssistantTimeout, VOICE_ASSISTANT_TIMEOUT_MS)
    }

    private fun cancelVoiceAssistantTimeout() {
        voiceTimeoutScheduled = false
        callHandler.removeCallbacks(voiceAssistantTimeout)
    }

    private fun scheduleCallWatchdog() {
        if (callWatchdogScheduled) return
        callWatchdogScheduled = true
        callHandler.postDelayed(callWatchdog, AudioFocusPolicy.STUCK_CALL_WATCHDOG_INTERVAL_MS)
    }

    private fun cancelCallWatchdog() {
        callWatchdogScheduled = false
        callHandler.removeCallbacks(callWatchdog)
    }

    private fun shouldUseCommunicationMode(): Boolean =
        callPhase.isActiveCall || callTimeoutScheduled || voiceAssistantActive || micSessionActive

    /**
     * 兜底清理残留的 MODE_IN_COMMUNICATION（如上次异常退出、原车语音或蓝牙残留）：
     * 在非通话/非语音/非麦克风场景启动媒体播放时若系统仍卡在 mode=3，高通/比亚迪车机会静音或错路由 STREAM_MUSIC。
     * 由 [lock] 串行化调用。
     */
    private fun ensureNormalModeForMediaIfStale(reason: String) {
        if (shouldUseCommunicationMode()) return
        val manager = audioManager ?: return
        val current = runCatching { manager.mode }.getOrNull() ?: return
        if (current != AudioManager.MODE_IN_COMMUNICATION) return
        Log.w(TAG, "[$attemptId] 检测到残留通话音频模式 MODE_IN_COMMUNICATION($current)（原因=$reason），主动切回 MODE_NORMAL | ${audioRouteSummary()}")
        try {
            releaseRoute()
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                runCatching { manager.clearCommunicationDevice() }
            } else {
                @Suppress("DEPRECATION")
                runCatching { manager.isSpeakerphoneOn = false }
            }
            manager.mode = AudioManager.MODE_NORMAL
            previousAudioMode = null
            val actual = runCatching { manager.mode }.getOrNull()
            Log.i(TAG, "[$attemptId] 残留通话音频模式恢复结果：$current → $actual（原因=$reason）| ${audioRouteSummary()}")
        } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 恢复残留通话音频模式失败（原因=$reason）：${e.message}")
        }
    }

    private fun refreshCommunicationMode(reason: String, notifyMicRestart: Boolean = true) {
        updateCommunicationMode(shouldUseCommunicationMode(), reason, notifyMicRestart)
    }

    // 由播放器锁串行化。仅恢复本会话实际切换过的系统模式，且绝不把 MODE_IN_COMMUNICATION 当成恢复目标。
    private fun updateCommunicationMode(active: Boolean, reason: String = "", notifyMicRestart: Boolean = true, retry: Boolean = false) {
        if (active) modeRetry.cancel()
        val manager = audioManager ?: return
        val reasonSuffix = if (reason.isNotEmpty()) "（原因=$reason）" else ""
        if (active && previousAudioMode != null) {
            val current = runCatching { manager.mode }.getOrNull()
            if (current == AudioManager.MODE_IN_COMMUNICATION) return
            Log.w(TAG, "[$attemptId] 检测到系统将音频模式改离通话模式（当前 $current），重新拉回 MODE_IN_COMMUNICATION$reasonSuffix")
        }
        val restore = previousAudioMode
        if (!active && restore == null) {
            ensureNormalModeForMediaIfStale(reason.ifEmpty { "退出通话模式复核" })
            return
        }
        try {
            val current = manager.mode

            if (!active && current != AudioManager.MODE_IN_COMMUNICATION) {
                previousAudioMode = null
                routeAndRestart(manager, false, notifyMicRestart)
                Log.i(TAG, "[$attemptId] 退出通话音频模式时当前已非 MODE_IN_COMMUNICATION（current=$current）$reasonSuffix")
                return
            }
            val requested = if (active) AudioManager.MODE_IN_COMMUNICATION else sanitizeRestoreAudioMode(checkNotNull(restore))
            if (active && previousAudioMode == null) previousAudioMode = sanitizeRestoreAudioMode(current)
            if (!active) releaseRoute()
            if (current != requested) manager.mode = requested
            val actual = manager.mode
            if (confirmedMode(requested, actual, { routeAndRestart(manager, active, notifyMicRestart) })) {
                if (!active) previousAudioMode = null
                Log.i(TAG, "[$attemptId] 通话音频模式已确认：$current → $actual$reasonSuffix | ${audioRouteSummary()}")
            } else {
                if (!active && !retry) verifyModeAfterHangup()
                Log.w(TAG, "[$attemptId] 通话音频模式读回不符：请求 $requested，实际 $actual$reasonSuffix")
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 设置通话音频模式失败$reasonSuffix：${e.message}")
        }
    }

    private fun releaseRoute() {
        try { restoreRoute?.invoke() } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 恢复路由失败：${e.message}")
        } finally { restoreRoute = null }
    }

    private fun routeAndRestart(manager: AudioManager, active: Boolean, notifyMicRestart: Boolean = true) {
        try {
            if (!active) {
                releaseRoute()
            } else if (android.os.Build.VERSION.SDK_INT >= 31) {
                val speaker = manager.availableCommunicationDevices.firstOrNull {
                    it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                check(speaker != null && manager.setCommunicationDevice(speaker)) { "扬声器不可用或请求被拒" }
                if (restoreRoute == null) restoreRoute = { manager.clearCommunicationDevice() }
            } else {
                val old = manager.isSpeakerphoneOn
                manager.isSpeakerphoneOn = true
                if (restoreRoute == null) restoreRoute = { manager.isSpeakerphoneOn = old }
                check(manager.isSpeakerphoneOn) { "扬声器读回关闭" }
            }
            Log.i(TAG, "[$attemptId] 通话扬声器路由请求完成 active=$active")
        } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 通话路由失败 active=$active：${e.message}")
        }
        if (notifyMicRestart) restartMic()
    }

    private fun observeCallAudio(now: Long) {
        lastCallAudioAt = now
        callAudioSeenInPhase = true
        if (callPhase.isActiveCall) return
        inferredCallUntil = now + CALL_AUDIO_TIMEOUT_MS
        if (!callTimeoutScheduled) {
            callTimeoutScheduled = true
            refreshCommunicationMode("收到通话下行音频")
            callHandler.postDelayed(callTimeout, CALL_AUDIO_TIMEOUT_MS)
        }
    }

    private fun clearInferredCall() {
        inferredCallUntil = 0L
        callTimeoutScheduled = false
        callHandler.removeCallbacks(callTimeout)
    }

    /** 当前是否正在投屏视频画面（无线/有线视频就绪时置 true，让音乐改走中等厚度 [videoTuning] 保证音画同步）。 */
    @Volatile
    private var videoActive = false

    private var focus: AudioFocusController? = null
    private var closed = false
    private var muted = 0L

    /**
     * 视频流活跃或进入静态/后台纯听歌时动态切换音乐缓冲档位：
     * - [active] == true：切至音画同步模式（上限 2000ms）；
     * - [active] == false：切至纯听歌深缓冲模式（上限 9000ms，超 3 秒才启用最高 1.10x 追赶）。
     * 对已建的 MEDIA 播放器就地渐变更新阈值，不重建 AudioTrack、不整段丢弃既有音频。
     */
    private val deactivateVideo = Runnable { applyVideoMode(false) }

    fun onVideoActive(active: Boolean) {
        callHandler.removeCallbacks(deactivateVideo)
        if (active) applyVideoMode(true) else callHandler.postDelayed(deactivateVideo, 2500L)
    }

    private fun applyVideoMode(active: Boolean) {
        val prev = videoActive
        videoActive = active
        if (prev == active) return
        val updated = synchronized(lock) {
            if (closed) return
            streams.values.filter { it.usage == AudioUsage.MEDIA }.onEach { it.player.updateTuning(mediaTuningFor(active)) }.size
        }
        val modeLabel = when {
            prefs.audioPriority -> "纯听歌深缓冲（音频优先，上限 ${AUDIO_ONLY_MAX_MILLIS}ms）"
            active -> "音画同步（上限 2000ms）"
            else -> "纯听歌深缓冲（上限 ${AUDIO_ONLY_MAX_MILLIS}ms）"
        }
        Log.i(
            TAG,
            "[$attemptId] 音乐缓冲模式渐变切换：$modeLabel（已平滑更新 $updated 路活跃播放器）",
        )
    }

    /** 音乐路的缓冲档位：「音频优先」开着时不看视频活跃度，一律用纯听歌深缓冲（拿音画同步换连续性）。 */
    private fun mediaTuningFor(activeVideo: Boolean): AudioTuning =
        when {
            prefs.audioPriority -> audioOnlyDeepTuning
            wireless && activeVideo -> videoTuning.withCushion(sharedDelayMs - videoTuning.startMillis)
            wireless -> audioOnlyDeepTuning.withCushion(sharedDelayMs - audioOnlyDeepTuning.startMillis)
            activeVideo -> videoTuning
            else -> audioOnlyDeepTuning
        }

    @Volatile var sharedDelayMs = 700
        private set

    @Volatile private var measuredMediaDelay = 700
    @Volatile private var mediaSampleAt = 0L

    private val playingMedia = java.util.concurrent.atomic.AtomicInteger()

    fun videoDelayMs(classic: Boolean): Int = alignmentDelay(
        classic, playingMedia.get(), prefs.audioPriority,
        if (SystemClock.elapsedRealtime() - mediaSampleAt < 1500L) measuredMediaDelay else sharedDelayMs,
    )

    private data class StreamKey(val dataSessionId: String, val lane: Long, val route: AudioRoute = AudioRoute.MEDIA)

    /** 一路声音。[sounding] 跟着播放器的「开始出声 / 放空」走，焦点按它算这个用途还在不在响。 */
    private inner class Stream(val key: StreamKey, val usage: AudioUsage) : AudioPlayer.Listener {
        val bornAt = SystemClock.elapsedRealtime()
        lateinit var player: AudioPlayer
        var packets = 0L
        private var lastPacket = 0L
        private var meanGap = 0.0
        private var variance = 0.0
        private var samples = 0

        var maxCallGap = 0L
        var callBursts = 0
        fun observeCall(now: Long) {
            if (lastPacket != 0L) {
                val gap = now - lastPacket
                maxCallGap = maxOf(maxCallGap, gap)
                if (gap <= 5) callBursts++
            }
            lastPacket = now
        }

        fun observeMedia(now: Long) {
            val latency = player.latency
            val measured = latency?.let { it.totalMillis ?: (it.queueMillis + it.trackMillis + it.decoderMillis) }
            if (measured != null && now - mediaSampleAt >= 100L) {
                val desired = (measured - player.tuning.extraDelayMillis).coerceIn(600L, 900L).toInt()
                measuredMediaDelay += (desired - measuredMediaDelay).coerceIn(-8, 8)
                mediaSampleAt = now
            }
            val gap = now - lastPacket
            lastPacket = now
            if (gap !in 0L..1500L) return
            samples++
            val delta = gap - meanGap
            meanGap += delta / samples
            variance += delta * (gap - meanGap)
            if (samples < 128) return
            val deviation = kotlin.math.sqrt(variance / samples)
            val next = (600 + deviation * 8).toInt().coerceIn(600, 900)
            samples = 0
            meanGap = 0.0
            variance = 0.0
            if (kotlin.math.abs(next - sharedDelayMs) < 50) return
            val old = sharedDelayMs
            sharedDelayMs += (next - old).coerceIn(-50, 50)
            player.updateTuning(mediaTuningFor(videoActive))
            Log.i(TAG, "[$attemptId] MEDIA 间隔标准差=$deviation ms 音画缓冲 $old → $sharedDelayMs ms 生效=${player.tuning}")
        }
        private var sounding = false
        private var finished = false

        /** TCP 声音积压型卡顿的 UDP 建议只提示一次，免得每 5ms 一包的日志刷屏。 */
        private var udpHintEmitted = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            Log.i(TAG, "[$attemptId] ${label()}播放器：$event")
            if (event is AudioPlayer.Event.Starved || event is AudioPlayer.Event.Dropped) {
                val detail = runCatching {
                    // 打印播放器「当前生效」的 tuning：外层的 base tuning 在模式切换后是过时值，排障会误导。
                    "droppedMillis=${player.droppedMillis} starvations=${player.starvations} " +
                        "trackUnderruns=${player.trackUnderruns} latency=${player.latency} tuning=${player.tuning}"
                }.getOrNull()
                if (detail != null) {
                    Log.w(TAG, "[$attemptId] ${label()}音频异常诊断：$event | $detail")
                }
                if (usage == AudioUsage.MEDIA && !udpHintEmitted && player.droppedMillis >= UDP_HINT_DROPPED_MILLIS) {
                    udpHintEmitted = true
                    Log.w(
                        TAG,
                        "[$attemptId] ${label()}TCP 声音累计丢 ${player.droppedMillis}ms：发送侧持续超发或链路秒级停顿；" +
                            "若此手机支持 UDP 声音（老鸿蒙名单机制），加入 UDP 名单可消除积压型卡顿",
                    )
                }
            }
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> sound(true)
                is AudioPlayer.Event.Starved -> sound(false)
                is AudioPlayer.Event.Failed -> if (event.fatal) sound(false)
                else -> Unit
            }
        }

        /**
         * 播放器线程和关闭它的线程都会调：在这一路的锁里翻状态并交给焦点控制（它只是投递，不阻塞），保证同一路的
         * 开始、停止按顺序到。锁的先后固定是「这一路 → [lock]」，持有 [lock] 时不碰这一路的锁。关掉之后不再算出声。
         */
        @Synchronized
        fun sound(on: Boolean) {
            if (on == sounding || (on && finished)) return
            sounding = on
            if (usage == AudioUsage.MEDIA) playingMedia.addAndGet(if (on) 1 else -1)
            val controller = focusController() ?: return
            if (on) controller.soundStarted(usage) else controller.soundStopped(usage)
        }

        /** 关掉这一路。不要在持有 [lock] 时调用。 */
        fun finish() {
            synchronized(this) { finished = true }
            sound(false)
            player.close()
        }

        fun label(): String = "${key.route.label}（${AudioBus.laneLabel(key.lane)}）"
    }

    override fun onAudioEvent(event: AudioEvent) {
        if (event is AudioEvent.Ended) Log.i(TAG, "523 常规音频下行 packets=${event.summary.packets}")
        Log.i(TAG, "[$attemptId] $event")
        capture()?.onEvent(event)
        when (event) {
            is AudioEvent.PhoneFocus -> onPhoneFocus(event.message)
            is AudioEvent.PhoneCallState -> {
                val rawPhase = event.phase
                val hfp = runCatching {
                    app.getSystemService(android.bluetooth.BluetoothManager::class.java)
                        ?.adapter?.getProfileConnectionState(PROFILE_HEADSET_CLIENT)
                }.getOrNull()
                Log.i(TAG, "523 504=${event.state} HFP_CLIENT=${hfp ?: "未知"} wallMs=${System.currentTimeMillis()}")
                val plugged = ProtocolCapabilityRegistry.isPlugged(504)
                Log.i(TAG, "[$attemptId] RECV module=${event.module} type=504 callState=${event.state} -> 翻译 phase=${rawPhase?.name ?: "未知"} plug=$plugged | ${audioRouteSummary()}")
                ProtocolCapabilityRegistry.update(
                    type = 504,
                    state = ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    evidence = "RECV 504 callState=${event.state} -> ${rawPhase?.label ?: "未知"}${if (!plugged) "（插头已拔出拦截）" else ""}",
                    missingSignal = "无缺失（手机已推送 504 通话状态）",
                    stepRaw = "RECV 504 callState=${event.state} (module=${event.module})",
                    stepTranslated = "PhoneCallPhase=${rawPhase?.name ?: "未知"}(${rawPhase?.label ?: "-"})",
                    stepSend = if (plugged) "已联动车机通话音频模式/焦点" else "已阻断（插头已拔出，未切换通话模式）",
                    stepAck = "单向状态推送（官方无 ACK）",
                )
                if (!plugged) {
                    // 若在通话期间才拔出 504，仍放行 IDLE(0) 复位包防止音频模式卡死。
                    if (rawPhase == PhoneCallPhase.IDLE && synchronized(lock) { callPhase != PhoneCallPhase.IDLE || callTimeoutScheduled }) {
                        Log.w(TAG, "[$attemptId] 504 插头已拔出，但当前仍处通话态，放行 callState=0 安全复位防卡死")
                        handleCallPhase(PhoneCallPhase.IDLE)
                        focusController()?.callStateChanged(AudioFocusPolicy.CallPhase.IDLE)
                    }
                    return
                }
                val phase = when (rawPhase) {
                    PhoneCallPhase.IDLE -> AudioFocusPolicy.CallPhase.IDLE
                    PhoneCallPhase.RINGING -> AudioFocusPolicy.CallPhase.RINGING
                    PhoneCallPhase.ACTIVE, PhoneCallPhase.WECHAT_ACTIVE -> AudioFocusPolicy.CallPhase.ACTIVE
                    null -> null
                }
                if (phase != null) {
                    handleCallPhase(rawPhase)
                    focusController()?.callStateChanged(phase)
                    if (phase == AudioFocusPolicy.CallPhase.IDLE) {
                        synchronized(lock) { verifyModeAfterHangup() }
                        callHandler.postDelayed({
                            Log.i(TAG, "523 挂断后+1s 音量恢复核对 ${audioRouteSummary()}")
                        }, 1000L)
                    }
                }
            }
            is AudioEvent.PhoneVoiceState -> {
                val plugged = ProtocolCapabilityRegistry.isPlugged(505)
                Log.i(TAG, "[$attemptId] RECV module=${event.module} type=505 voiceState=${event.state} -> active=${event.active} plug=$plugged | ${audioRouteSummary()}")
                ProtocolCapabilityRegistry.update(
                    type = 505,
                    state = ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    evidence = "RECV 505 voiceState=${event.state} -> active=${event.active}${if (!plugged) "（插头已拔出拦截）" else ""}",
                    missingSignal = "无缺失（手机已推送 505 语音状态）",
                    stepRaw = "RECV 505 voiceState=${event.state} (module=${event.module})",
                    stepTranslated = "小艺语音助手 active=${event.active}",
                    stepSend = if (plugged) "已联动车机语音焦点与 MODE_IN_COMMUNICATION" else "已阻断（插头已拔出，未联动语音模式）",
                    stepAck = "单向状态推送（官方无 ACK）",
                )
                if (!plugged) {
                    // 若在语音激活期间才拔出 505，仍放行 voiceState=0 复位包防止音频模式卡死。
                    if (!event.active && voiceAssistantActive) {
                        Log.w(TAG, "[$attemptId] 505 插头已拔出，但当前仍处语音激活态，放行 voiceState=0 安全复位防卡死")
                        resetVoiceOnUnplug()
                    }
                    return
                }
                val voiceChanged = synchronized(lock) {
                    if (!closed) {
                        if (event.active) {
                            scheduleVoiceAssistantTimeout()
                        } else {
                            cancelVoiceAssistantTimeout()
                        }
                        if (voiceAssistantActive != event.active) {
                            voiceAssistantActive = event.active
                            refreshCommunicationMode(if (event.active) "505语音助手唤醒" else "505语音助手结束")
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                }
                if (voiceChanged) voiceStateChanged(event.active)
                focusController()?.assistantStateChanged(event.active, voiceIsSeparate())
            }
            is AudioEvent.StreamRouted ->
                if (event.unknownUsage) Log.w(TAG, "[$attemptId] SSRC ${event.ssrc} 带的用途 ${event.usage} 不认识，按媒体放")
            is AudioEvent.CodecVerdict -> onVerdict(event)
            is AudioEvent.TransportFallback -> event.phone?.let { phone ->
                prefs.addUdpPhone(phone)
                Log.i(TAG, "[$attemptId] $event；记下这台手机，下次连接直接用 UDP")
            }
            is AudioEvent.Ended -> {
                stopSession(event.stream.dataSessionId, "数据会话结束（${event.reason.label}）")
                // 手机拆掉数据会话就是不放了：焦点一并放掉（通话中的通话焦点除外），它重新出声时会再要；被新的替换时不放。
                // 例外：声音正在走控制连接时（老鸿蒙），手机每隔几秒就拆一次没连上的数据会话，声音却一直在放，这时不放焦点，
                // 焦点跟着控制连接那一路的出声、停声走。只看最近 [CONTROL_AUDIO_ACTIVE_MS] 内有没有收到：纯血鸿蒙只在数据连接
                // 连上前从控制连接送一点，之后照常放焦点。
                if (event.reason == AudioEndReason.PEER_TEARDOWN || event.reason == AudioEndReason.LISTEN_FAILED) {
                    val since = SystemClock.elapsedRealtime() - synchronized(lock) { lastControlAudioAt }
                    if (since > CONTROL_AUDIO_ACTIVE_MS) synchronized(lock) { focus }?.dataSessionEnded()
                }
            }
            is AudioEvent.PeerClosed -> stopSession(event.stream.dataSessionId, "数据连接断开")
            else -> Unit
        }
    }

    override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
        capture()?.onRawData(stream, data, offset, length)
    }

    private data class DeliverOutcome(
        val stale: List<Stream>? = null,
        val statsLine: String? = null,
        val notifyAssistantSeparate: Boolean = false,
    )

    override fun onAudioPacket(packet: AudioPacket) {
        val outcome = deliver(packet)
        outcome.statsLine?.let { Log.i(TAG, it) }
        outcome.stale?.forEach { it.finish() }
        if (outcome.notifyAssistantSeparate) {
            focusController()?.assistantStateChanged(true, separate = true)
        }
    }

    /** 在 [lock] 里找到（或建好）这一路、送进播放器；若有被替换/清理的旧播放器或统计日志，返回给调用方在锁外处理。 */
    private fun deliver(packet: AudioPacket): DeliverOutcome {
        var stale: MutableList<Stream>? = null
        var statsLine: String? = null
        var notifyAssistantSeparate = false
        synchronized(lock) {
            if (closed) return DeliverOutcome()
            if (!packet.playable) {
                muted++
                if (muted == 1L) Log.w(TAG, "[$attemptId] 载荷不像声音（多半还有一层没解开），静音不放；看分帧识别的日志和抓包")
                return DeliverOutcome()
            }
            val now = SystemClock.elapsedRealtime()
            // 挂断后的残留通话/铃声包短时拦截；未挂断时来电铃声若略早于 504 到达应放行播放。
            if (callPhase == PhoneCallPhase.IDLE &&
                (packet.route == AudioRoute.RINGTONE || packet.route == AudioRoute.CALL) &&
                now - lastHangupAt < HANGUP_TAIL_MS
            ) {
                droppedCallPackets++
                if (droppedCallPackets == 1L) {
                    Log.i(TAG, "[$attemptId] 挂断后${packet.route.label}那一路还在送数据，不再播放")
                }
                return DeliverOutcome()
            }
            val info = packet.stream
            val control = info.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)
            if (control) {
                lastControlAudioAt = now
            } else {
                lastDataAudioAt = now
            }
            // 数据连接已经在送声音时，控制连接那一路送的是同一份声音，丢弃避免双播放器同播/糊闷。
            if (ControlAudioSupersede.drop(control, now, lastDataAudioAt)) {
                supersededPackets++
                if (supersededPackets == 1L) {
                    val dup = streams.values.filter { it.key.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID) }
                    for (s in dup) {
                        streams.remove(StreamKey(s.key.dataSessionId, s.key.lane))
                        clearFastStream(s)
                    }
                    if (dup.isNotEmpty()) stale = dup.toMutableList()
                    Log.i(
                        TAG,
                        "[$attemptId] 数据连接已经在送声音，控制连接那一路是重复的，丢掉不放" +
                            if (dup.isEmpty()) "（累计在统计里）" else "（关掉控制连接的 ${dup.size} 个播放器）",
                    )
                }
                return DeliverOutcome(stale = stale)
            }
            val expectedEncoding = encodingOf(packet.codec)
            val laneKey = StreamKey(info.dataSessionId, packet.lane)
            var stream = matchFastStream(info.dataSessionId, packet.lane) ?: streams[laneKey]
            val route = stream?.let {
                LaneRouteStickiness.route(it.key.route, packet.route, packet.usage, now - it.bornAt)
            } ?: packet.route
            if (route == AudioRoute.CALL) observeCallAudio(now)
            if (stream != null && (stream.player.format.encoding != expectedEncoding || route != stream.key.route)) {
                streams.remove(laneKey)
                clearFastStream(stream)
                (stale ?: ArrayList<Stream>(1).also { stale = it }).add(stream)
                stream = null
            }
            val createdNew = stream == null
            stream = stream ?: streamFor(packet, expectedEncoding, route) ?: return DeliverOutcome(stale = stale)
            if (createdNew && stream.usage == AudioUsage.ASSISTANT && voiceAssistantActive) {
                notifyAssistantSeparate = true
            }
            promoteFastStream(stream)
            val target = stream.player
            when (packet.codec) {
                AudioCodec.PCM -> target.queuePcm(
                    packet.data, packet.offset, packet.length, packet.byteOrder == PcmByteOrder.BIG_ENDIAN,
                )
                AudioCodec.AAC -> target.queueAac(packet.data, packet.offset, packet.length)
            }
            if (wireless && !prefs.audioPriority && stream.usage == AudioUsage.MEDIA) stream.observeMedia(now)
            if (stream.usage == AudioUsage.CALL) stream.observeCall(now)
            stream.packets++
            if (stream.packets == 1L) {
                statsLine = "[$attemptId] ${stream.label()}首包已送进播放器（codec=${packet.codec.label} len=${packet.length}B " +
                    "appliedVol=${volumes[stream.usage] ?: 1f}）| ${audioRouteSummary()}"
            } else if (stream.packets % STATS_EVERY == 0L) {
                val underruns = target.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
                val dup = if (supersededPackets > 0) "，控制连接重复丢 $supersededPackets 包" else ""
                val speed = if (target.catchUpRate > 1.0) "，快放 ${"%.2f".format(target.catchUpRate)}x" else ""
                statsLine =
                    "[$attemptId] ${stream.label()}已送进播放器 ${stream.packets} 包（静音 $muted$dup）；${target.latency ?: "延迟还没测到"}；" +
                    "突发超限丢 ${target.droppedMillis}ms，放空 ${target.starvations} 次$speed$underruns"
                if (stream.usage == AudioUsage.MEDIA) {
                    recordHealthSummary(target, videoActive)
                } else if (stream.usage == AudioUsage.CALL) {
                    statsLine += "，窗口最大到达间隔=${stream.maxCallGap}ms，间隔≤5ms=${stream.callBursts}次"
                    stream.maxCallGap = 0
                    stream.callBursts = 0
                }
            }
            return DeliverOutcome(stale = stale, statsLine = statsLine, notifyAssistantSeparate = notifyAssistantSeparate)
        }
    }

    /** 连接结束：停掉播放、放掉焦点、写完抓包。只在调度线程上调用（执行器已经停了，不会再有回调）。 */
    override fun close() {
        ProtocolCapabilityRegistry.removePlugListener(plugListener)
        val wasVoiceActive = voiceAssistantActive
        val all = synchronized(lock) {
            if (closed) return
            closed = true
            voiceAssistantActive = false
            micSessionActive = false
            callPhase = PhoneCallPhase.IDLE
            clearInferredCall()
            cancelCallWatchdog()
            cancelVoiceAssistantTimeout()
            updateCommunicationMode(false, "连接关闭", notifyMicRestart = false)
            fastStream0 = null
            fastStream1 = null
            streams.values.toList().also { streams.clear() }
        }
        if (wasVoiceActive) voiceStateChanged(false)
        org.caro.receiver.platform.host.HostRuntimeCallbacks.onCallStateChanged?.invoke(false, "HiCar")
        for (stream in all) {
            if (stream.usage == AudioUsage.MEDIA) {
                recordHealthSummary(stream.player, videoActive)
            }
            stream.finish()
        }
        // 各路的「停止出声」已经投给焦点控制；它在这些之后放掉全部焦点、停线程。
        synchronized(lock) { focus.also { focus = null } }?.close()
        synchronized(lock) { capture }?.close()
    }

    // ---------------- 内部 ----------------

    private fun capture(): AudioCapture? = synchronized(lock) {
        if (closed) return null
        capture ?: AudioCaptureFactory.create(app, attemptId).also { capture = it }
    }

    /** 焦点控制在第一次用到时才建（没有声音的连接不开线程）。连接关掉之后为 null。 */
    private fun focusController(): AudioFocusController? = synchronized(lock) {
        focus ?: if (closed) null else AudioFocusController(app, FocusListener()).also { focus = it }
    }

    private inner class FocusListener : AudioFocusController.Listener {
        override fun onVolume(usage: AudioUsage, volume: Float) {
            val (prev, affected, summary) = synchronized(lock) {
                val old = volumes[usage] ?: 1f
                volumes[usage] = volume
                var count = 0
                for (stream in streams.values) {
                    if (stream.usage == usage) {
                        stream.player.setVolume(volume)
                        count++
                    }
                }
                Triple(old, count, audioRouteSummary())
            }
            Log.i(TAG, "[$attemptId] 应用音轨音量：${usage.label} $prev → $volume（生效播放器=$affected）| $summary")
        }

        override fun onPhoneChange(change: AudioFocusPolicy.PhoneChange) {
            val message = when (change) {
                AudioFocusPolicy.PhoneChange.GAINED -> CarAudioFocus.GAINED
                AudioFocusPolicy.PhoneChange.LOST -> CarAudioFocus.LOST
                AudioFocusPolicy.PhoneChange.LOST_TRANSIENT -> CarAudioFocus.LOST_TRANSIENT
                AudioFocusPolicy.PhoneChange.DUCK -> CarAudioFocus.DUCK
            }
            if (synchronized(lock) { closed }) return
            tellPhone(message)
        }

        override fun onLog(message: String) {
            Log.i(TAG, "[$attemptId] $message")
        }

        override fun onMediaFocus(held: Boolean) {
            mediaFocusChanged(held)
        }

        override fun onStuckCallRecovered(detail: String) {
            val (stale, afterSummary) = synchronized(lock) {
                if (closed) return
                val before = audioRouteSummary()
                Log.w(TAG, "[$attemptId] 通话看门狗恢复判定：$detail | 原始状态：$before")
                callPhase = PhoneCallPhase.IDLE
                callAudioSeenInPhase = false
                lastHangupAt = SystemClock.elapsedRealtime()
                clearInferredCall()
                cancelCallWatchdog()
                refreshCommunicationMode("504看门狗恢复")
                removeCallStreams() to audioRouteSummary()
            }
            for (stream in stale) {
                Log.i(TAG, "[$attemptId] 看门狗恢复，关掉${stream.label()}")
                stream.finish()
            }
            Log.w(
                TAG,
                "[$attemptId] 通话看门狗恢复动作：callPhase=IDLE、退出通话音频模式、移除通话/铃声播放器 ${stale.size} 路、" +
                    "媒体音量已恢复 1.0 | 恢复后：$afterSummary",
            )
        }
    }

    /**
     * 手机的焦点消息交给焦点控制，带着手机要的焦点类型（不分流的手机播报导航时要的是「短暂、压低别人」，
     * 不能因此长期拿走车机收音机的焦点）。分流消息按它的用途。老式消息（type 1～5）：通话、铃声按各自的用途
     * （它们本来就是单独一路）；别的用途手机不分流时混在媒体里，一律当媒体——只有说的确实是媒体（或用途不明）的放弃
     * 才放媒体焦点，免得别的用途的放弃把音乐的焦点放掉。
     */
    private fun onPhoneFocus(message: PhoneAudioFocus) {
        val route = message.route
        val usage = when {
            message.split -> route?.let { usageOf(it) } ?: return
            route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> usageOf(route)
            else -> AudioUsage.MEDIA
        }
        val controller = focusController() ?: return
        when (message.action) {
            PhoneAudioFocus.Action.REQUEST -> {
                if (usage == AudioUsage.CALL || usage == AudioUsage.RINGTONE) {
                    org.caro.receiver.platform.host.HostRuntimeCallbacks.onCallStateChanged?.invoke(true, "HiCar")
                }
                controller.phoneRequested(usage, AudioFocusPolicy.Gain.ofPhoneFocusType(message.focusType))
            }
            PhoneAudioFocus.Action.ABANDON -> {
                val transientOnly = !message.split && usage == AudioUsage.MEDIA && route != null && route != AudioRoute.MEDIA
                controller.phoneAbandoned(usage, transientOnly = transientOnly)
            }
            PhoneAudioFocus.Action.ABANDON_ALL -> controller.phoneAbandonedAll()
            PhoneAudioFocus.Action.POLICY, PhoneAudioFocus.Action.OTHER -> Unit
        }
    }

    private fun onVerdict(event: AudioEvent.CodecVerdict) {
        val phone = event.phone ?: return
        val record = prefs.recordPcmVerdict(phone.key, phone.name, event.verdict, System.currentTimeMillis())
        val outcome = when {
            record.useAac -> "这台手机下次连接改声明 AAC（设置页「声音」里能看到、能恢复）"
            event.verdict.failure -> "连续不出声 ${record.failures} 次，出过声的手机要连续 2 次才改用 AAC"
            else -> "记下：这台手机能用 PCM"
        }
        Log.i(TAG, "[$attemptId] $phone：${event.verdict.label}；$outcome")
    }

    /** 手机是否把语音助手单独分流成独立一路（只有建出过 ASSISTANT 播放器才算分流，否则不压媒体避免把助手自己压小）。 */
    private fun voiceIsSeparate(): Boolean = synchronized(lock) {
        streams.values.any { it.usage == AudioUsage.ASSISTANT }
    }

    /** 挂断时关掉通话/铃声播放器，避免残留 voice communication 音轨导致车机一直处于通话静音状态。 */
    private fun handleCallPhase(phase: PhoneCallPhase?) {
        val stale = synchronized(lock) {
            if (closed) return
            val wasInCall = callPhase != PhoneCallPhase.IDLE || callTimeoutScheduled
            callPhase = phase ?: callPhase
            if (phase != null && phase != PhoneCallPhase.IDLE) {
                if (phase.isActiveCall) {
                    lastCallAudioAt = SystemClock.elapsedRealtime()
                    callAudioSeenInPhase = false
                    clearInferredCall()
                    refreshCommunicationMode("504通话接通(${phase.code})")
                }
                scheduleCallWatchdog()
                droppedCallPackets = 0L
                null
            } else if (phase == null) {
                return
            } else {
                if (wasInCall) lastHangupAt = SystemClock.elapsedRealtime()
                callAudioSeenInPhase = false
                clearInferredCall()
                cancelCallWatchdog()
                refreshCommunicationMode("504通话挂断")
                removeCallStreams()
            }
        }
        if (stale == null) {
            org.caro.receiver.platform.host.HostRuntimeCallbacks.onCallStateChanged?.invoke(true, "HiCar")
            return
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.onCallStateChanged?.invoke(false, "HiCar")
        for (stream in stale) {
            Log.i(TAG, "[$attemptId] 挂断，关掉${stream.label()}")
            stream.finish()
        }
    }

    private fun removeCallStreams(): List<Stream> {
        val matched = streams.entries.filter {
            it.value.key.route == AudioRoute.CALL || it.value.key.route == AudioRoute.RINGTONE
        }
        return matched.map { (key, stream) ->
            streams.remove(key)
            clearFastStream(stream)
            stream
        }
    }

    private fun matchFastStream(sessionId: String, lane: Long): Stream? {
        val s0 = fastStream0
        if (s0 != null && s0.key.lane == lane && s0.key.dataSessionId == sessionId) {
            return s0
        }
        val s1 = fastStream1
        if (s1 != null && s1.key.lane == lane && s1.key.dataSessionId == sessionId) {
            fastStream1 = s0
            fastStream0 = s1
            return s1
        }
        return null
    }

    private fun promoteFastStream(stream: Stream) {
        if (fastStream0 === stream) return
        fastStream1 = fastStream0
        fastStream0 = stream
    }

    private fun clearFastStream(stream: Stream) {
        if (fastStream0 === stream) fastStream0 = null
        if (fastStream1 === stream) fastStream1 = null
    }

    /**
     * 这一路的播放器：没有就建（格式取自数据会话，编码按载荷判断）。放不了的数据会话返回 null。
     */
    private fun streamFor(packet: AudioPacket, encoding: AudioPlayer.Encoding, route: AudioRoute): Stream? {
        val info = packet.stream
        val laneKey = StreamKey(info.dataSessionId, packet.lane)
        if (info.dataSessionId in unsupportedSessions) return null
        if (encoding == AudioPlayer.Encoding.PCM_16 && info.bitsPerSample != 16) {
            return unsupported(info, "只支持 16 位 PCM，手机给的是 ${info.bitsPerSample} 位")
        }
        val format = try {
            AudioPlayer.Format(info.sampleRate, info.channels, encoding)
        } catch (e: IllegalArgumentException) {
            return unsupported(info, e.message ?: "格式不支持")
        }
        val usage = usageOf(route)
        if (usage == AudioUsage.MEDIA) ensureNormalModeForMediaIfStale("新建媒体播放器")
        val stream = Stream(laneKey.copy(route = route), usage)
        val cushioned = wireless && usage == AudioUsage.NAVIGATION
        val effectiveTuning = when {
            usage == AudioUsage.CALL -> if (wireless) WIRELESS_CALL_TUNING else CALL_TUNING
            usage == AudioUsage.ASSISTANT -> assistantTuning(tuning)
            usage == AudioUsage.MEDIA -> mediaTuningFor(videoActive)
            cushioned -> tuning.withCushion(WIRELESS_CUSHION_MILLIS, WIRELESS_EXTRA_HEADROOM_MILLIS)
            else -> tuning
        }
        val peakCallback: ((Int) -> Unit)? = when (usage) {
            AudioUsage.CALL, AudioUsage.ASSISTANT -> { blockPeak -> recordFarEndPeak(blockPeak) }
            // 未分轨的语音助手播报混在 MEDIA 路里，仅在语音/麦克风活跃时采样下行峰值，确保回声抑制参考不为 0。
            AudioUsage.MEDIA -> { blockPeak -> if (voiceAssistantActive || micSessionActive) recordFarEndPeak(blockPeak) }
            else -> null
        }
        stream.player = AudioPlayer(format, stream, effectiveTuning, usage, effectiveTuning.gainFor(usage), onPcmPeak = peakCallback)
        volumes[usage]?.let { stream.player.setVolume(it) }
        streams[laneKey] = stream
        Log.i(
            TAG,
            "[$attemptId] 建播放器：${stream.label()}，$format，音轨用途 ${usage.label}" +
                "（按载荷判断是 ${packet.codec.label}，声明的是 ${info.codec.label}）；${stream.player.tuning} | ${audioRouteSummary()}",
        )
        return stream
    }

    private fun recordFarEndPeak(blockPeak: Int) {
        if (blockPeak <= 0) return
        val now = SystemClock.elapsedRealtime()
        val prevAge = now - farEndPeakAtMs
        val prev = if (prevAge in 0..FAR_END_HOLD_MS) farEndPeakValue else 0
        farEndPeakValue = maxOf(blockPeak, (prev * 3) / 4)
        farEndPeakAtMs = now
    }

    private fun unsupported(stream: AudioStreamInfo, why: String): Stream? {
        unsupportedSessions += stream.dataSessionId
        Log.w(TAG, "[$attemptId] 放不了这次的声音：$why")
        return null
    }

    private fun stopSession(dataSessionId: String, why: String) {
        val stopped = synchronized(lock) {
            val gone = streams.entries.filter { it.value.key.dataSessionId == dataSessionId }
            for ((k, stream) in gone) {
                streams.remove(k)
                clearFastStream(stream)
            }
            gone.map { it.value }
        }
        for (stream in stopped) {
            stream.finish()
            Log.i(TAG, "[$attemptId] 关播放器：${stream.label()}，$why")
        }
    }

    companion object {
        private val modeGeneration = java.util.concurrent.atomic.AtomicLong()
        private const val TAG = "CarO-Audio"

        /** 退出通话模式时的目标模式校正：绝不把残留的 MODE_IN_COMMUNICATION(3) 当作恢复目标。 */
        fun sanitizeRestoreAudioMode(mode: Int): Int =
            if (mode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else mode
        private const val HANGUP_TAIL_MS = 2_000L
        private const val CALL_AUDIO_TIMEOUT_MS = 10_000L
        private const val VOICE_ASSISTANT_TIMEOUT_MS = 35_000L
        private const val VOICE_ASSISTANT_RECHECK_MS = 5_000L
        /** 下行回声参考保持窗（ms）：覆盖 AudioTrack 播放延迟（~80ms）与车厢声学混响尾音（~180ms）。 */
        private const val FAR_END_HOLD_MS = 260L

        /** 语音助手走主混音器（lowLatency=false）与 AEC 安全追赶上限，避免低延迟通路绕过 HAL AEC 参考。 */
        private fun assistantTuning(base: AudioTuning): AudioTuning = AudioTuning(
            startMillis = base.startMillis,
            targetMillis = base.targetMillis,
            maxMillis = base.maxMillis,
            trimHoldMillis = base.trimHoldMillis,
            trimSpacingMillis = base.trimSpacingMillis,
            trimStepMillis = base.trimStepMillis,
            startWindowMillis = base.startWindowMillis,
            trackMillis = base.trackMillis,
            extraDelayMillis = base.extraDelayMillis,
            catchUpToleranceMillis = maxOf(base.catchUpToleranceMillis, 50),
            lowLatency = false,
            mediaStream = base.mediaStream,
            navigationStream = base.navigationStream,
            navigationGainDb = base.navigationGainDb,
            maxCatchUpRate = minOf(base.maxCatchUpRate, 1.04),
        )
        // 走标准主混音器（lowLatency=false）以确保 Qualcomm Fluence HAL AEC 能采集到稳定下行回声参考，
        // 同时给无线通话留出抗抖裕量与更宽追赶容差，避免 100ms 频繁变调与丢包破坏 AEC 自适应收敛。
        private val CALL_TUNING = AudioTuning(
            startMillis = 35, targetMillis = 55, maxMillis = 180, trackMillis = 25,
            trimHoldMillis = 250, catchUpToleranceMillis = 50, lowLatency = false, maxCatchUpRate = 1.04,
        )
        private val WIRELESS_CALL_TUNING = AudioTuning(
            startMillis = 50, targetMillis = 75, maxMillis = 280, trackMillis = 30,
            trimHoldMillis = 300, catchUpToleranceMillis = 80, lowLatency = false, maxCatchUpRate = 1.04,
        )

        /** 最近一次活跃媒体播放器的抗抖动健康汇总，供诊断报告页/导出摘要直接展示。 */
        @Volatile
        var lastAudioHealthSummary: String? = null
            private set

        private fun recordHealthSummary(player: AudioPlayer, videoActive: Boolean) {
            val mode = if (videoActive) "音画同步 2000ms" else "纯听歌深缓冲 ${AUDIO_ONLY_MAX_MILLIS}ms"
            val underruns = player.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
            lastAudioHealthSummary =
                "突发超限丢 ${player.droppedMillis}ms，放空 ${player.starvations} 次$underruns（$mode）"
        }

        /** 每一路每这么多包记一行统计（媒体 AAC 约 10 秒）。 */
        private const val STATS_EVERY = 500L

        /** 纯听歌/静态画面无音画同步约束时的音乐深缓冲上限（9 秒）。 */
        private const val AUDIO_ONLY_MAX_MILLIS = 9_000

        /** 纯听歌深缓冲的追赶容差：target(800ms) + 2200ms = 3000ms，积压超 3 秒才启用快放追赶。 */
        private const val AUDIO_ONLY_CATCH_UP_TOLERANCE_MILLIS = 2_200

        /** 纯听歌深缓冲快放追赶上限（1.10x）。 */
        private const val AUDIO_ONLY_MAX_CATCH_UP = 1.10

        /** 视频同步模式快放追赶上限（1.08x，兼顾同步与音高自然）。 */
        private const val VIDEO_SYNC_MAX_CATCH_UP = 1.08

        /** 无线时导航多攒的毫秒数：吸收车机扫描 WiFi 与全景/高负载瞬时抖动。 */
        private const val WIRELESS_CUSHION_MILLIS = 350

        /** 无线时额外增加的硬上限突发裕量（不超过 AudioTuning.MAX_EXTRA_DELAY_MILLIS = 1000ms）。 */
        private const val WIRELESS_EXTRA_HEADROOM_MILLIS = 900

        /** 媒体路 TCP 声音累计丢到这个毫秒数，提示一次「可尝试 UDP 名单」。 */
        private const val UDP_HINT_DROPPED_MILLIS = 5_000L

        /** 控制连接上的声音这么久之内收到过，就算还在放。 */
        private const val CONTROL_AUDIO_ACTIVE_MS = 1_500L

        private fun encodingOf(codec: AudioCodec): AudioPlayer.Encoding =
            if (codec == AudioCodec.PCM) AudioPlayer.Encoding.PCM_16 else AudioPlayer.Encoding.AAC

        private fun usageOf(route: AudioRoute): AudioUsage = when (route) {
            AudioRoute.MEDIA -> AudioUsage.MEDIA
            AudioRoute.NAVIGATION -> AudioUsage.NAVIGATION
            AudioRoute.VOICE -> AudioUsage.ASSISTANT
            AudioRoute.CALL -> AudioUsage.CALL
            AudioRoute.RINGTONE -> AudioUsage.RINGTONE
        }
    }
}

fun confirmedMode(requested: Int, actual: Int, restart: () -> Unit): Boolean {
    if (actual != requested) return false
    restart()
    return true
}

fun callGraceRemaining(deadline: Long, now: Long, grace: Long = 2000L) =
    deadline + grace - now

/** 通话看门狗下一次检查延迟：通话非空闲时按固定周期持续检查，空闲时停止。 */
fun nextCallWatchdogDelayMs(
    callPhase: PhoneCallPhase,
    intervalMs: Long = AudioFocusPolicy.STUCK_CALL_WATCHDOG_INTERVAL_MS,
): Long? = if (callPhase == PhoneCallPhase.IDLE) null else intervalMs

fun alignmentDelay(classic: Boolean, playingMedia: Int, audioPriority: Boolean, delay: Int): Int =
    if (classic && playingMedia > 0 && !audioPriority) delay else 0

/** 调用和延时回调都在播放器锁内。新通话取消旧任务，同轮重复核对共用三次预算。 */
internal class ModeRestoreRetry(private val post: (Long, () -> Unit) -> Unit) {
    private var pending: Any? = null

    fun cancel() { pending = null }

    fun schedule(eligible: () -> Boolean, restore: () -> Boolean) {
        if (pending != null) return
        val token = Any()
        pending = token
        fun check(remaining: Int) {
            post(750L) {
                if (pending === token) {
                    if (eligible() && restore() && remaining > 1) check(remaining - 1)
                    else pending = null
                }
            }
        }
        check(3)
    }
}

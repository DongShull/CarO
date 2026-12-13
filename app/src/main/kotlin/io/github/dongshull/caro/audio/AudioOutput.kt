package io.github.dongshull.caro.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.dongshull.caro.core.dmsdp.audio.AudioBus
import io.github.dongshull.caro.core.dmsdp.audio.AudioCodec
import io.github.dongshull.caro.core.dmsdp.audio.AudioEndReason
import io.github.dongshull.caro.core.dmsdp.audio.AudioEvent
import io.github.dongshull.caro.core.dmsdp.audio.AudioPacket
import io.github.dongshull.caro.core.dmsdp.audio.AudioRoute
import io.github.dongshull.caro.core.dmsdp.audio.AudioStreamInfo
import io.github.dongshull.caro.core.dmsdp.audio.AudioStreamListener
import io.github.dongshull.caro.core.dmsdp.audio.CarAudioFocus
import io.github.dongshull.caro.core.dmsdp.audio.ControlAudioSupersede
import io.github.dongshull.caro.core.dmsdp.audio.LaneRouteStickiness
import io.github.dongshull.caro.core.dmsdp.audio.PcmByteOrder
import io.github.dongshull.caro.core.dmsdp.audio.PhoneAudioFocus
import io.github.dongshull.caro.core.dmsdp.audio.PhoneCallPhase
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.AudioFocusController
import io.github.dongshull.caro.platform.media.AudioFocusPolicy
import io.github.dongshull.caro.platform.media.AudioPlayer
import io.github.dongshull.caro.platform.media.AudioTuning
import io.github.dongshull.caro.platform.media.AudioUsage
import io.github.dongshull.caro.settings.AudioPreferences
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
internal class AudioOutput(
    context: Context,
    private val attemptId: Int,
    /** 无线连接为导航保留突发补包容量。 */
    private val wireless: Boolean = false,
    /** 我们是不是在替手机拿着媒体焦点，变化时在焦点线程上回调（媒体按钮会话跟着它建和关）。 */
    private val mediaFocusChanged: (Boolean) -> Unit = {},
    /** 把车机的焦点变化告诉手机（实现方投到协议线程上发）。 */
    private val callActiveChanged: (Boolean) -> Unit = {},
    private val modemAudioReady: () -> Unit = {},
    private val tellPhone: (CarAudioFocus) -> Unit,
) : AudioStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val lock = Any()
    private val prefs = AudioPreferences(app)
    private val tuning: AudioTuning = prefs.playbackTuning()

    /**
     * 按当前动态性能档位生成「音画同步」与「纯听歌深缓冲」两套音乐参数（0.3.50 DeviceProfile）：
     * - LOW 档音画同步加宽缓冲抗抖动、纯音频上限封顶 5.5s（防视频恢复切回时整段砍过长音频积压）；
     * - MID / HIGH 档按性能表取标准或全量深缓冲；
     * - 运行时 `onTrimMemory` 触发内存收紧时自动温和收缩上限释放内存。
     */
    private fun buildMediaTuning(activeVideo: Boolean): AudioTuning {
        val base = prefs.playbackTuning()
        val tier = io.github.dongshull.caro.platform.device.ActiveDeviceTier.effectiveTier
        val trimmed = io.github.dongshull.caro.platform.device.ActiveDeviceTier.memoryPressureTrimmed
        return AudioTuning.forTier(
            tier = tier,
            audioOnly = !activeVideo,
            memoryTrimmed = trimmed,
            base = base,
            wireless = wireless,
        )
    }

    private val dynamicTierListener: () -> Unit = {
        synchronized(lock) {
            if (!closed) {
                val nextTuning = mediaTuningFor(videoActive)
                val updated = updateMediaTuningLocked(nextTuning)
                if (updated > 0) {
                    Log.i(TAG, "[$attemptId] 动态档位更新 $updated 路活跃音乐缓冲（上限 ${nextTuning.maxMillis}ms）")
                }
            }
        }
    }

    /** 抓包到第一次有音频回调时才建（没声明扬声器、手机没要声音的连接不用开线程和文件）。 */
    private var capture: AudioCapture? = null

    /** 一路一个播放器：键是（数据会话、路号），route 只用于标注当前声道，不参与查表。 */
    private val streams = LinkedHashMap<StreamKey, Stream>()
    private var fastStream0: Stream? = null
    private var fastStream1: Stream? = null
    private data class CallPlayerRetry(val failures: Int, val retryAt: Long)

    private val callPlayerRetries = LinkedHashMap<StreamKey, CallPlayerRetry>()
    private val unsupportedSessions = BoundedSessionSet(MAX_UNSUPPORTED_SESSIONS)

    /** 焦点决定的各用途音量（新建的播放器也照这个设）。 */
    private val volumes = EnumMap<AudioUsage, Float>(AudioUsage::class.java)

    /** 0.3.54 改进 5：通话/音乐双向渐进爬升的增益乘子（仅覆盖 MEDIA 与 CALL，绝不触碰 NAVIGATION）。 */
    private val rampGains = EnumMap<AudioUsage, Float>(AudioUsage::class.java)

    /** 0.3.54 改进 5：四层动态双基线音量与双向平滑爬升管理器。 */
    private val callVolumeManager = CallVolumeManager(app, attemptId) { usage, gain ->
        synchronized(lock) {
            if (closed) return@CallVolumeManager
            rampGains[usage] = gain.coerceIn(0f, 1f)
            applyEffectiveVolumeLocked(usage)
        }
    }

    /** 最近一次收到控制连接上的声音的时间（elapsedRealtime）；在 [lock] 里读写。 */
    private var lastControlAudioAt = Long.MIN_VALUE / 2

    /** 最近一次收到数据连接上声音的时间（elapsedRealtime），用于丢弃控制连接重复音频。 */
    private var lastDataAudioAt = ControlAudioSupersede.NEVER
    private var supersededPackets = 0L

    /** 手机当前通话状态；挂断后关掉通话/铃声播放器并忽略延迟残留包，防止车机持续被当成通话中静音。 */
    private var callPhase = PhoneCallPhase.IDLE
    @Volatile
    internal var modemCallAudioReady = false
        private set
    @Volatile
    internal var callActive = false
        private set
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var previousAudioMode: Int? = null
    private var previousSpeakerphoneOn: Boolean? = null
    private var lastModeLogAt = 0L
    private var selectedCommunicationDevice: AudioDeviceInfo? = null

    // 只在 lock 下变更模式，系统电话占用模式时不发起新的通信模式请求。
    private fun updateCallModeLocked(active: Boolean) {
        setCallAudioModeLocked(active)
        if (callActive != active) {
            callActive = active
            // 蓝牙隔离使用自己的锁与工作线程，避免在音频锁里调用它。
            callHandler.post { callActiveChanged(active) }
            if (active) {
                callHandler.postDelayed(checkCommunicationMode, MODE_CHECK_MILLIS)
            } else {
                callHandler.removeCallbacks(checkCommunicationMode)
            }
        }
    }

    // HFP 可能在入通话时仍持有系统模式，等它释放后补申请通信模式。
    private val checkCommunicationMode = Runnable { refreshCommunicationMode() }

    private fun refreshCommunicationMode() {
        synchronized(lock) {
            if (closed || !callActive) return
            setCallAudioModeLocked(true, reportSystemCall = false)
            callHandler.postDelayed(checkCommunicationMode, MODE_CHECK_MILLIS)
        }
    }

    private fun setCallAudioModeLocked(active: Boolean, reportSystemCall: Boolean = true) {
        val manager = audioManager ?: return
        try {
            if (active) {
                val previous = manager.mode
                if (previous == AudioManager.MODE_IN_CALL) {
                    if (reportSystemCall) Log.w(TAG, "[$attemptId] 系统电话占用通话模式，当前 mode=$previous")
                    return
                }
                if (previous == AudioManager.MODE_IN_COMMUNICATION) return
                if (previousAudioMode == null) previousAudioMode = previous
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                val actual = manager.mode
                // HAL 拒绝时每秒刷新都会走到这里；日志限频 10s，避免整通电话刷屏，但模式仍每秒重试。
                val now = SystemClock.elapsedRealtime()
                if (now - lastModeLogAt >= 10_000L) {
                    lastModeLogAt = now
                    Log.i(TAG, "[$attemptId] 申请通话模式：原 mode=$previous，当前 mode=$actual")
                }
                selectCallSpeakerLocked(manager)
            } else {
                releaseCallSpeakerLocked(manager)
                val previous = previousAudioMode ?: return
                // 只在自己仍持有通信模式时恢复；通话期间系统/原车电话切到 MODE_IN_CALL 时不能踩回去。
                if (manager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                    Log.i(TAG, "[$attemptId] 系统已接管音频模式（当前 mode=${manager.mode}），不恢复旧 mode=$previous")
                    previousAudioMode = null
                    return
                }
                manager.mode = previous
                previousAudioMode = null
                Log.i(TAG, "[$attemptId] 释放通话模式，当前 mode=${manager.mode}")
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 切换通话模式失败：${e.message}")
        }
    }

    /**
     * 通话音频固定走车机扬声器（通信设备）。API 31+ 用 setCommunicationDevice，
     * 老系统回退 isSpeakerphoneOn；退出通话时恢复系统原选择，避免影响原车电话。
     */
    private fun selectCallSpeakerLocked(manager: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (selectedCommunicationDevice != null) return
                val speaker = manager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?: return
                if (manager.setCommunicationDevice(speaker)) {
                    selectedCommunicationDevice = speaker
                    Log.i(TAG, "[$attemptId] 通话音频输出切到车机扬声器（通信设备）")
                }
            } else {
                if (previousSpeakerphoneOn == null) previousSpeakerphoneOn = manager.isSpeakerphoneOn
                if (!manager.isSpeakerphoneOn) manager.isSpeakerphoneOn = true
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 选择通话扬声器失败：${e.message}")
        }
    }

    private fun releaseCallSpeakerLocked(manager: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (selectedCommunicationDevice != null) {
                    manager.clearCommunicationDevice()
                    selectedCommunicationDevice = null
                }
            } else {
                previousSpeakerphoneOn?.let { manager.isSpeakerphoneOn = it }
                previousSpeakerphoneOn = null
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 恢复通话音频设备失败：${e.message}")
        }
    }

    private val callHandler = Handler(Looper.getMainLooper())
    private var inferredCall = false
    private var lastCallEvidenceAt = Long.MIN_VALUE / 2
    private var voiceFocusRequested = false
    private var suppressCallTail = false
    // 抑制窗从“挂断/放弃焦点”那一刻起算，绝不被持续到达的迟到包刷新，否则整通新通话会被静默吞掉。
    private var suppressCallTailAt = 0L
    private val inferredCallTimeout = Runnable { checkInferredCallTimeout() }

    private fun callTailSuppressed(now: Long): Boolean =
        suppressCallTail && now - suppressCallTailAt < VOIP_TIMEOUT_MILLIS

    private fun noteCallEvidenceLocked(now: Long, reason: String) {
        lastCallEvidenceAt = now
        if (inferredCall || callPhase == PhoneCallPhase.ACTIVE) return
        inferredCall = true
        updateCallModeLocked(true)
        focusController()?.callStateChanged(AudioFocusPolicy.CallPhase.ACTIVE)
        callHandler.postDelayed(inferredCallTimeout, voipTimeoutMillis())
        Log.i(TAG, "[$attemptId] 推断 VoIP 通话：$reason")
    }

    private fun voipTimeoutMillis(): Long =
        if (voiceFocusRequested) VOIP_FOCUS_TIMEOUT_MILLIS else VOIP_TIMEOUT_MILLIS

    private fun checkInferredCallTimeout() {
        val old = synchronized(lock) {
            if (closed || !inferredCall) return
            val remaining = voipTimeoutMillis() - (SystemClock.elapsedRealtime() - lastCallEvidenceAt)
            if (remaining > 0) {
                callHandler.postDelayed(inferredCallTimeout, remaining)
                return
            }
            endInferredCallLocked("通话音频超时")
        }
        callVolumeManager.onCallEnded("VoIP 通话音频超时")
        old.forEach { it.finish() }
    }

    private fun endInferredCallLocked(reason: String): List<Stream> {
        if (!inferredCall) return emptyList()
        inferredCall = false
        voiceFocusRequested = false
        // 本次 Modem 通话已结束：下次通话必须重新看到真实下行包才算就绪，不能粘滞到下一通。
        modemCallAudioReady = false
        callHandler.removeCallbacks(inferredCallTimeout)
        updateCallModeLocked(false)
        focusController()?.callStateChanged(focusPhase(callPhase))
        Log.i(TAG, "[$attemptId] VoIP 通话结束：$reason")
        return removeCallStreamsLocked()
    }

    private fun removeCallStreamsLocked(): List<Stream> {
        callPlayerRetries.clear()
        val matched = streams.entries.filter { it.value.usage == AudioUsage.CALL || it.value.usage == AudioUsage.RINGTONE }
        for ((key, stream) in matched) {
            streams.remove(key)
            clearFastStream(stream)
        }
        return matched.map { it.value }
    }

    /** 当前是否正在投屏视频画面（无线/有线视频就绪时置 true，让音乐改走中等厚度 [videoTuning] 保证音画同步）。 */
    @Volatile
    private var videoActive = false

    private var focus: AudioFocusController? = null
    private var closed = false
    private var muted = 0L

    init {
        // 必须在 streams / videoActive / closed 等全部成员初始化完成后再注册动态档位监听，避免并发初始化竞态 NPE。
        io.github.dongshull.caro.device.DeviceProfile.addDynamicTierListener(dynamicTierListener)
        synchronized(activeRouteLock) {
            activeInstance = this
            activeSoundingRoute = null
        }
        callVolumeManager.onSessionStart()
    }

    /**
     * 视频流活跃或进入静态/后台纯听歌时动态切换音乐缓冲档位：
     * - [active] == true：切至音画同步模式（上限 2000ms）；
     * - [active] == false：切至纯听歌深缓冲模式（上限 9000ms，超 3 秒才启用最高 1.10x 追赶）。
     * 对已建的 MEDIA 播放器就地渐变更新阈值，不重建 AudioTrack、不整段丢弃既有音频。
     */
    fun onVideoActive(active: Boolean) {
        synchronized(lock) {
            if (closed || videoActive == active) return
            videoActive = active
            val nextTuning = mediaTuningFor(active)
            val updated = updateMediaTuningLocked(nextTuning)
            val mode = if (active) "音画同步" else "纯听歌深缓冲"
            Log.i(TAG, "[$attemptId] 音乐缓冲切换为$mode（上限 ${nextTuning.maxMillis}ms），更新 $updated 路播放器")
        }
    }

    private fun updateMediaTuningLocked(tuning: AudioTuning): Int =
        streams.values.count {
            if (it.usage != AudioUsage.MEDIA) false else {
                it.player.updateTuning(tuning)
                true
            }
        }

    private fun mediaTuningFor(activeVideo: Boolean): AudioTuning = buildMediaTuning(activeVideo)

    private data class StreamKey(val dataSessionId: String, val lane: Long, val route: AudioRoute = AudioRoute.MEDIA)

    /** 一路声音。[sounding] 跟着播放器的「开始出声 / 放空」走，焦点按它算这个用途还在不在响。 */
    private inner class Stream(val key: StreamKey, val usage: AudioUsage) : AudioPlayer.Listener {
        val bornAt = SystemClock.elapsedRealtime()
        var lastActiveAt = bornAt
        lateinit var player: AudioPlayer
        var packets = 0L
        var reportedDroppedMillis = 0L
        var reportedUnderruns = 0
        private var sounding = false
        private var finished = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            val message = "[$attemptId] ${label()}播放器：$event"
            when (event) {
                is AudioPlayer.Event.Starved -> Log.w(TAG, "$message（触发阈值：播放缓冲放空）")
                is AudioPlayer.Event.Failed -> Log.w(TAG, message)
                else -> Log.i(TAG, message)
            }
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> sound(true)
                is AudioPlayer.Event.Starved -> sound(false)
                is AudioPlayer.Event.Failed -> if (event.fatal) detachFailedStream()
                else -> Unit
            }
        }

        private fun detachFailedStream() {
            sound(false)
            synchronized(lock) {
                // 播放线程可能在构造完成前就报错。等注册结束，只摘除仍指向自己的条目。
                val laneKey = StreamKey(key.dataSessionId, key.lane)
                if (streams[laneKey] === this) {
                    streams.remove(laneKey)
                    if (!closed && usage == AudioUsage.CALL) {
                        val now = SystemClock.elapsedRealtime()
                        val failures = if (now - bornAt >= 5_000L) 1 else (callPlayerRetries[laneKey]?.failures ?: 0) + 1
                        val delay = 100L shl (failures - 1).coerceAtMost(4)
                        callPlayerRetries.remove(laneKey)
                        callPlayerRetries[laneKey] = CallPlayerRetry(failures, now + delay)
                        if (callPlayerRetries.size > MAX_ACTIVE_STREAMS) {
                            callPlayerRetries.remove(callPlayerRetries.keys.first())
                        }
                        Log.w(TAG, "[$attemptId] ${label()}播放器致命错误，${delay}ms 后有新包即重建（连续失败 $failures 次）")
                    }
                }
                clearFastStream(this)
            }
            finish()
        }

        /**
         * 播放器线程和关闭它的线程都会调：在这一路的锁里翻状态并交给焦点控制（它只是投递，不阻塞），保证同一路的
         * 开始、停止按顺序到。锁的先后固定是「这一路 → [lock]」，持有 [lock] 时不碰这一路的锁。关掉之后不再算出声。
         */
        @Synchronized
        fun sound(on: Boolean) {
            if (on == sounding || (on && finished)) return
            sounding = on
            updateActiveSoundingRoute(this, on)
            val controller = focusController() ?: return
            if (on) controller.soundStarted(usage) else controller.soundStopped(usage)
        }

        /** 关掉这一路。不要在持有 [lock] 时调用。 */
        fun finish() {
            synchronized(this) {
                if (finished) return
                finished = true
            }
            sound(false)
            if (!::player.isInitialized) return
            if (usage == AudioUsage.CALL) {
                Log.i(TAG, "[$attemptId] ${label()}结束统计：丢 ${player.droppedMillis}ms，" +
                    "放空 ${player.starvations} 次，音轨欠载 ${player.trackUnderruns ?: "未知"} 次")
            }
            player.close()
        }

        fun awaitReleased(timeoutMillis: Long): Boolean =
            !::player.isInitialized || player.awaitReleased(timeoutMillis)

        fun label(): String = "${key.route.label}（${AudioBus.laneLabel(key.lane)}）"
    }

    override fun onAudioEvent(event: AudioEvent) {
        Log.i(TAG, "[$attemptId] $event")
        capture()?.onEvent(event)
        when (event) {
            AudioEvent.ModemCallAudioReady -> {
                modemCallAudioReady = true
                modemAudioReady()
            }
            is AudioEvent.PhoneFocus -> onPhoneFocus(event.message)
            is AudioEvent.PhoneCallState -> {
                event.phase?.let(::handleCallPhase)
            }
            is AudioEvent.PhoneVoiceState -> focusController()?.assistantStateChanged(event.active, voiceIsSeparate())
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
            is AudioEvent.ParametersChanged -> {
                event.previous?.dataSessionId?.takeIf { it != event.stream.dataSessionId }
                    ?.let { stopSession(it, "音频参数变更") }
                stopSession(event.stream.dataSessionId, "音频参数变更")
            }
            is AudioEvent.PeerClosed -> stopSession(event.stream.dataSessionId, "数据连接断开")
            else -> Unit
        }
    }

    override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
        capture()?.onRawData(stream, data, offset, length)
    }

    private var creatingStream = false
    private var pendingRelease: List<Stream> = emptyList()
    private var sessionGeneration = 0L

    private sealed class DeliverResult {
        class Done(val statsLine: String?, val enteredCallRoute: AudioRoute?) : DeliverResult()
        class NeedCreate(
            val route: AudioRoute,
            val format: AudioPlayer.Format,
            val usage: AudioUsage,
            val nowMillis: Long,
            val generation: Long,
        ) : DeliverResult()
    }

    override fun onAudioPacket(packet: AudioPacket) {
        var stale: MutableList<Stream>? = null
        val onStale: (Stream) -> Unit = { old ->
            (stale ?: ArrayList<Stream>(1).also { stale = it }).add(old)
        }
        val result = try {
            when (val prepared = prepareDeliver(packet, onStale)) {
                is DeliverResult.Done -> prepared
                is DeliverResult.NeedCreate -> try {
                    pendingRelease = pendingRelease + stale.orEmpty()
                    stale = null
                    if (finishAll(pendingRelease, awaitReleaseMillis = EVICT_RELEASE_TIMEOUT_MS)) {
                        pendingRelease = emptyList()
                        createAndDeliver(packet, prepared)
                    } else {
                        DELIVER_DONE_EMPTY
                    }
                } finally {
                    synchronized(lock) { creatingStream = false }
                }
            }
        } finally {
            finishAll(stale)
        }
        val statsLine = result.statsLine
        val enteredCallRoute = result.enteredCallRoute
        statsLine?.let { Log.i(TAG, it) }
        enteredCallRoute?.let { callVolumeManager.onCallEntering(it, "首次收到${it.label}音频包") }
    }

    private fun finishAll(list: List<Stream>?, awaitReleaseMillis: Long = 0L): Boolean {
        if (list.isNullOrEmpty()) return true
        var firstError: Throwable? = null
        for (stream in list) {
            try {
                stream.finish()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else if (firstError !== t) firstError.addSuppressed(t)
            }
        }
        if (firstError != null) throw firstError
        if (awaitReleaseMillis > 0L) {
            val deadline = SystemClock.elapsedRealtime() + awaitReleaseMillis
            for (stream in list) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (!stream.awaitReleased(left.coerceAtLeast(1L))) {
                    Log.w(TAG, "[$attemptId] 旧音轨尚未释放，稍后重试建轨")
                    return false
                }
            }
        }
        return true
    }

    /** 在 [lock] 里找到已有流并入队，或完成格式校验与超限淘汰后返回 [DeliverResult.NeedCreate] 交由调用方先关旧流再建新播放器。 */
    private inline fun prepareDeliver(
        packet: AudioPacket,
        onStale: (Stream) -> Unit,
    ): DeliverResult {
        synchronized(lock) {
            if (closed) return DELIVER_DONE_EMPTY
            if (!packet.playable) {
                muted++
                if (muted == 1L) Log.w(TAG, "[$attemptId] 载荷不像声音（多半还有一层没解开），静音不放；看分帧识别的日志和抓包")
                return DELIVER_DONE_EMPTY
            }
            val info = packet.stream
            val control = info.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)
            val now = SystemClock.elapsedRealtime()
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
                        onStale(s)
                    }
                    Log.i(
                        TAG,
                        "[$attemptId] 数据连接已经在送声音，控制连接那一路是重复的，丢掉不放" +
                            if (dup.isEmpty()) "（累计在统计里）" else "（关掉控制连接的 ${dup.size} 个播放器）",
                    )
                }
                return DELIVER_DONE_EMPTY
            }
            val existing = matchFastStream(info.dataSessionId, packet.lane)
            val route = if (packet.usage == 0 && existing?.usage == AudioUsage.CALL) {
                AudioRoute.CALL
            } else {
                callPlaybackRoute(packet.route, info.sampleRate, info.channels, voiceFocusRequested)
            }
            if (route == AudioRoute.CALL) {
                if (callTailSuppressed(now)) return DELIVER_DONE_EMPTY
                suppressCallTail = false
                noteCallEvidenceLocked(now, "音频包 ${info.sampleRate}Hz/${info.channels}ch")
            } else if (route == AudioRoute.RINGTONE && callTailSuppressed(now)) {
                return DELIVER_DONE_EMPTY
            }
            if (creatingStream) return DELIVER_DONE_EMPTY
            val expectedEncoding = encodingOf(packet.codec)
            var stream = existing
            if (stream != null) {
                val sameFormat = stream.player.format.matches(info, expectedEncoding)
                val stickyRoute = LaneRouteStickiness.route(
                    currentRoute = stream.key.route,
                    packetRoute = route,
                    usage = packet.usage,
                    ageMillis = now - stream.bornAt,
                )
                if (!sameFormat || stickyRoute != stream.key.route || (route == AudioRoute.CALL && stream.usage != AudioUsage.CALL)) {
                    streams.remove(StreamKey(info.dataSessionId, packet.lane))
                    clearFastStream(stream)
                    onStale(stream)
                    stream = null
                }
            }
            if (stream == null) {
                val laneKey = StreamKey(info.dataSessionId, packet.lane)
                streams[laneKey]?.let { found ->
                    val sameFormat = found.player.format.matches(info, expectedEncoding)
                    val stickyRoute = LaneRouteStickiness.route(
                        currentRoute = found.key.route,
                        packetRoute = route,
                        usage = packet.usage,
                        ageMillis = now - found.bornAt,
                    )
                    if (sameFormat && stickyRoute == found.key.route && (route != AudioRoute.CALL || found.usage == AudioUsage.CALL)) {
                        promoteFastStream(found)
                        stream = found
                    } else {
                        streams.remove(laneKey)
                        clearFastStream(found)
                        onStale(found)
                    }
                }
            }
            if (stream != null) {
                val statsLine = queuePacketLocked(stream!!, packet, now)
                return if (statsLine == null) DELIVER_DONE_EMPTY else DeliverResult.Done(statsLine, null)
            }
            if (route == AudioRoute.CALL && callPlayerRetries[StreamKey(info.dataSessionId, packet.lane)]?.let { now < it.retryAt } == true) {
                return DELIVER_DONE_EMPTY
            }
            if (unsupportedKey(info, expectedEncoding) in unsupportedSessions) return DELIVER_DONE_EMPTY
            if (expectedEncoding == AudioPlayer.Encoding.PCM_16 && info.bitsPerSample != 16) {
                unsupported(info, expectedEncoding, "只支持 16 位 PCM，手机给的是 ${info.bitsPerSample} 位")
                return DELIVER_DONE_EMPTY
            }
            val format = try {
                AudioPlayer.Format(info.sampleRate, info.channels, expectedEncoding)
            } catch (e: IllegalArgumentException) {
                unsupported(info, expectedEncoding, e.message ?: "格式不支持")
                return DELIVER_DONE_EMPTY
            }
            evictOverflowStreamsLocked(onStale)
            val plan = DeliverResult.NeedCreate(
                route = route,
                format = format,
                usage = usageOf(route),
                nowMillis = now,
                generation = sessionGeneration,
            )
            creatingStream = true
            return plan
        }
    }

    private fun createAndDeliver(packet: AudioPacket, plan: DeliverResult.NeedCreate): DeliverResult.Done {
        synchronized(lock) {
            if (closed || plan.generation != sessionGeneration) return DELIVER_DONE_EMPTY
            if ((plan.route == AudioRoute.CALL || plan.route == AudioRoute.RINGTONE) &&
                callTailSuppressed(SystemClock.elapsedRealtime())
            ) {
                return DELIVER_DONE_EMPTY
            }
            val info = packet.stream
            val laneKey = StreamKey(info.dataSessionId, packet.lane)
            val usage = plan.usage
            val stream = Stream(laneKey.copy(route = plan.route), usage)
            val cushioned = wireless && usage == AudioUsage.NAVIGATION
            val effectiveTuning = when {
                usage == AudioUsage.MEDIA -> mediaTuningFor(videoActive)
                usage == AudioUsage.CALL -> CALL_TUNING
                cushioned -> tuning.withCushion(0, WIRELESS_EXTRA_HEADROOM_MILLIS)
                else -> tuning
            }
            stream.player = AudioPlayer(plan.format, stream, effectiveTuning, usage, effectiveTuning.gainFor(usage))
            val focusVol = volumes[usage] ?: 1f
            val rampVol = rampGains[usage] ?: callVolumeManager.currentGainFor(usage)
            val combinedVol = (focusVol * rampVol).coerceIn(0f, 1f)
            if (combinedVol != 1f || volumes.containsKey(usage)) {
                stream.player.setVolume(combinedVol)
            }
            streams[laneKey] = stream
            promoteFastStream(stream)
            Log.i(
                TAG,
                "[$attemptId] 建播放器：${stream.label()}，${plan.format}，音轨用途 ${usage.label}" +
                    "（按载荷判断是 ${packet.codec.label}，声明的是 ${info.codec.label}）；${stream.player.tuning}",
            )
            val enteredCallRoute = if (usage == AudioUsage.CALL || usage == AudioUsage.RINGTONE) plan.route else null
            val statsLine = queuePacketLocked(stream, packet, plan.nowMillis)
            return if (statsLine == null && enteredCallRoute == null) {
                DELIVER_DONE_EMPTY
            } else {
                DeliverResult.Done(statsLine, enteredCallRoute)
            }
        }
    }

    private inline fun evictOverflowStreamsLocked(onEvicted: (Stream) -> Unit) {
        while (streams.size >= MAX_ACTIVE_STREAMS) {
            val victimKey = selectStreamToEvict(streams, { it.lastActiveAt }, { it.bornAt }) ?: break
            val victim = streams.remove(victimKey) ?: break
            clearFastStream(victim)
            onEvicted(victim)
            Log.w(
                TAG,
                "[$attemptId] 活跃音频路数已达上限 $MAX_ACTIVE_STREAMS，淘汰最久未活跃的一路：${victim.label()}（会话 ${victim.key.dataSessionId}）",
            )
        }
    }

    private fun queuePacketLocked(stream: Stream, packet: AudioPacket, now: Long): String? {
        val target = stream.player
        when (packet.codec) {
            AudioCodec.PCM -> target.queuePcm(
                packet.data, packet.offset, packet.length, packet.byteOrder == PcmByteOrder.BIG_ENDIAN,
            )
            AudioCodec.AAC -> target.queueAac(packet.data, packet.offset, packet.length)
        }
        stream.lastActiveAt = now
        stream.packets++
        if (stream.packets % (if (stream.usage == AudioUsage.CALL) 100L else STATS_EVERY) == 0L) {
            val underruns = target.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
            val newlyDropped = target.droppedMillis - stream.reportedDroppedMillis
            val currentUnderruns = target.trackUnderruns
            val newUnderruns = (currentUnderruns ?: stream.reportedUnderruns) - stream.reportedUnderruns
            if (newlyDropped >= 40 || newUnderruns > 0) {
                Log.w(TAG, "[$attemptId] ${stream.label()}音频健康：新增丢弃 ${newlyDropped.coerceAtLeast(0)}ms" +
                    "（阈值 40ms），音轨新增欠载 ${newUnderruns.coerceAtLeast(0)} 次（阈值 1 次）")
            }
            if (newlyDropped >= 40 || newlyDropped < 0) stream.reportedDroppedMillis = target.droppedMillis
            if (currentUnderruns != null) stream.reportedUnderruns = currentUnderruns
            val dup = if (supersededPackets > 0) "，控制连接重复丢 $supersededPackets 包" else ""
            val speed = if (target.catchUpRate > 1.0) "，快放 ${"%.2f".format(target.catchUpRate)}x" else ""
            if (stream.usage == AudioUsage.MEDIA) {
                recordHealthSummary(target, videoActive)
            }
            return "[$attemptId] ${stream.label()}已送进播放器 ${stream.packets} 包（静音 $muted$dup）；${target.latency ?: "延迟还没测到"}；" +
                "突发超限丢 ${target.droppedMillis}ms，放空 ${target.starvations} 次$speed$underruns"
        }
        return null
    }

    /** 连接结束：停掉播放、放掉焦点、写完抓包。只在调度线程上调用（执行器已经停了，不会再有回调）。 */
    override fun close() {
        io.github.dongshull.caro.device.DeviceProfile.removeDynamicTierListener(dynamicTierListener)
        synchronized(activeRouteLock) {
            if (activeInstance === this) {
                activeInstance = null
                activeSoundingRoute = null
            }
        }
        val all = synchronized(lock) {
            if (closed) return
            closed = true
            callHandler.removeCallbacks(inferredCallTimeout)
            updateCallModeLocked(false)
            fastStream0 = null
            fastStream1 = null
            unsupportedSessions.clear()
            callPlayerRetries.clear()
            streams.values.toList().also { streams.clear() }
        }
        callVolumeManager.close()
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
            synchronized(lock) {
                volumes[usage] = volume
                applyEffectiveVolumeLocked(usage)
            }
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
        val retired = synchronized(lock) {
            if (closed) return
            when {
                usage == AudioUsage.CALL && message.action == PhoneAudioFocus.Action.REQUEST -> {
                    suppressCallTail = false
                    voiceFocusRequested = true
                    noteCallEvidenceLocked(SystemClock.elapsedRealtime(), "手机语音通信焦点")
                    emptyList()
                }
                message.action == PhoneAudioFocus.Action.ABANDON_ALL ||
                    (usage == AudioUsage.CALL && message.action == PhoneAudioFocus.Action.ABANDON) -> {
                    voiceFocusRequested = false
                    if (inferredCall) {
                        suppressCallTail = true
                        suppressCallTailAt = SystemClock.elapsedRealtime()
                    }
                    endInferredCallLocked("手机放弃音频焦点")
                }
                else -> emptyList()
            }
        }
        retired.forEach { it.finish() }
        when (message.action) {
            PhoneAudioFocus.Action.REQUEST -> {
                if (usage == AudioUsage.CALL || usage == AudioUsage.RINGTONE) {
                    callVolumeManager.onCallEntering(route ?: AudioRoute.CALL, "手机申请通话焦点")
                }
                controller.phoneRequested(usage, AudioFocusPolicy.Gain.ofPhoneFocusType(message.focusType))
            }
            PhoneAudioFocus.Action.ABANDON -> {
                val callStillActive = synchronized(lock) { callPhase == PhoneCallPhase.ACTIVE }
                if (usage == AudioUsage.CALL || (usage == AudioUsage.RINGTONE && !callStillActive)) {
                    callVolumeManager.onCallEnded("手机放弃通话焦点（focusType=${message.focusType}）")
                }
                val transientOnly = !message.split && usage == AudioUsage.MEDIA && route != null && route != AudioRoute.MEDIA
                controller.phoneAbandoned(usage, transientOnly = transientOnly)
            }
            PhoneAudioFocus.Action.ABANDON_ALL -> {
                callVolumeManager.onCallEnded("手机放弃全部音频焦点")
                controller.phoneAbandonedAll()
            }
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
    private fun handleCallPhase(phase: PhoneCallPhase) {
        val stale = synchronized(lock) {
            if (closed) return
            if (phase == callPhase && (phase != PhoneCallPhase.IDLE || !inferredCall)) return
            val wasActive = callActive || callPhase == PhoneCallPhase.RINGING
            if (phase == PhoneCallPhase.IDLE) {
                voiceFocusRequested = false
                modemCallAudioReady = false
            }
            callPhase = phase
            inferredCall = false
            callHandler.removeCallbacks(inferredCallTimeout)
            suppressCallTail = phase == PhoneCallPhase.IDLE && wasActive
            if (suppressCallTail) suppressCallTailAt = SystemClock.elapsedRealtime()
            updateCallModeLocked(phase == PhoneCallPhase.ACTIVE)
            focusController()?.callStateChanged(focusPhase(phase))
            if (phase == PhoneCallPhase.IDLE) removeCallStreamsLocked() else emptyList()
        }
        if (phase == PhoneCallPhase.ACTIVE || phase == PhoneCallPhase.RINGING) {
            callVolumeManager.onCallEntering(
                if (phase == PhoneCallPhase.RINGING) AudioRoute.RINGTONE else AudioRoute.CALL,
                "手机通话状态=${phase.name}",
            )
            return
        }
        if (phase == PhoneCallPhase.IDLE) {
            callVolumeManager.onCallEnded("手机通话状态挂断")
        }
        for (stream in stale) {
            Log.i(TAG, "[$attemptId] 挂断，关掉${stream.label()}")
            stream.finish()
        }
    }

    private fun focusPhase(phase: PhoneCallPhase): AudioFocusPolicy.CallPhase = when (phase) {
        PhoneCallPhase.IDLE -> AudioFocusPolicy.CallPhase.IDLE
        PhoneCallPhase.RINGING -> AudioFocusPolicy.CallPhase.RINGING
        PhoneCallPhase.ACTIVE -> AudioFocusPolicy.CallPhase.ACTIVE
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
     * 编码或真实声道变了的旧播放器从表里拿掉并经 [onReplaced] 交给调用方在锁外关闭。
     */
    private fun AudioPlayer.Format.matches(info: AudioStreamInfo, encoding: AudioPlayer.Encoding): Boolean =
        this.encoding == encoding && sampleRate == info.sampleRate && channels == info.channels &&
            (encoding != AudioPlayer.Encoding.PCM_16 || info.bitsPerSample == 16)

    private fun unsupported(stream: AudioStreamInfo, encoding: AudioPlayer.Encoding, why: String): Stream? {
        unsupportedSessions.add(unsupportedKey(stream, encoding))
        Log.w(TAG, "[$attemptId] 放不了这次的声音：$why")
        return null
    }

    private fun stopSession(dataSessionId: String, why: String) {
        val stopped = synchronized(lock) {
            sessionGeneration++
            unsupportedSessions.removeWithPrefix("$dataSessionId|")
            callPlayerRetries.keys.removeAll { it.dataSessionId == dataSessionId }
            val gone = streams.entries.filter { it.value.key.dataSessionId == dataSessionId }
            for ((k, stream) in gone) {
                streams.remove(k)
                clearFastStream(stream)
            }
            gone.map { it.value }
        }
        var stoppedCall = false
        for (stream in stopped) {
            if (stream.usage == AudioUsage.CALL || stream.usage == AudioUsage.RINGTONE) {
                stoppedCall = true
            }
            stream.finish()
            Log.i(TAG, "[$attemptId] 关播放器：${stream.label()}，$why")
        }
        if (stoppedCall) {
            val ended = synchronized(lock) {
                val anyCallLeft = streams.values.any { it.usage == AudioUsage.CALL || it.usage == AudioUsage.RINGTONE }
                if (!anyCallLeft) endInferredCallLocked(why)
                !anyCallLeft && !callActive
            }
            if (ended) {
                callVolumeManager.onCallEnded("通话音频数据会话结束（$why）")
            }
        }
    }

    /** 必须在持有 [lock] 时调用：将焦点音量与通话双向爬升增益乘子合成后下发到该用途的全部活跃播放器。 */
    private fun applyEffectiveVolumeLocked(usage: AudioUsage) {
        val focusVol = volumes[usage] ?: 1f
        val rampVol = if (usage == AudioUsage.NAVIGATION) 1f else (rampGains[usage] ?: 1f)
        val effective = (focusVol * rampVol).coerceIn(0f, 1f)
        for (stream in streams.values) {
            if (stream.usage == usage) stream.player.setVolume(effective)
        }
    }

    private val soundingStreams = LinkedHashMap<Stream, AudioRoute>()

    private fun updateActiveSoundingRoute(stream: Stream, on: Boolean) {
        synchronized(activeRouteLock) {
            if (on) soundingStreams[stream] = stream.key.route else soundingStreams.remove(stream)
            if (activeInstance === this) {
                activeSoundingRoute = soundingStreams.values
                    .fold<AudioRoute, AudioRoute?>(null) { best, route ->
                        if (best == null || routePriority(route) >= routePriority(best)) route else best
                    }
            }
        }
    }

    private fun routePriority(route: AudioRoute): Int = when (route) {
        AudioRoute.CALL, AudioRoute.RINGTONE -> 3
        AudioRoute.NAVIGATION -> 2
        AudioRoute.VOICE -> 2
        AudioRoute.MEDIA -> 1
    }

    companion object {
        private const val TAG = "CarO-Audio"
        private const val MODE_CHECK_MILLIS = 1_000L
        private const val VOIP_TIMEOUT_MILLIS = 2_000L
        private const val VOIP_FOCUS_TIMEOUT_MILLIS = 15_000L
        private const val EVICT_RELEASE_TIMEOUT_MS = 100L
        private val DELIVER_DONE_EMPTY = DeliverResult.Done(null, null)
        internal val CALL_TUNING = AudioTuning(
            startMillis = 60,
            targetMillis = 80,
            maxMillis = 140,
            trackMillis = 40,
            trimHoldMillis = 150,
            trimSpacingMillis = 60,
            maxCatchUpRate = 1.0,
            excessTrimMillis = 10,
        )

        internal fun callPlaybackRoute(
            route: AudioRoute,
            sampleRate: Int,
            channels: Int,
            voiceFocus: Boolean = false,
        ): AudioRoute {
            // 8 kHz 单声道几乎只可能是通话；16 kHz 单声道也可能是微信语音条/播客/录音回放，
            // 只有手机明确申请了语音通信焦点时才按通话处理，避免把媒体误切到通话路由与通话音量。
            val speechFormat = channels == 1 &&
                (sampleRate == 8_000 || (voiceFocus && sampleRate <= 32_000))
            return if (route == AudioRoute.MEDIA && speechFormat) AudioRoute.CALL else route
        }

        private val activeRouteLock = Any()

        @Volatile
        private var activeInstance: AudioOutput? = null

        /** 当前正在出声的最高优先级音频路（供投屏前台按音量键时 Toast 反馈正在调节哪一路）。 */
        @Volatile
        internal var activeSoundingRoute: AudioRoute? = null
            private set

        internal fun isCallActiveForVolumeKey(): Boolean = activeInstance?.callActive == true

        /** 投屏前台用户按下音量键时通知当前音频出口：立即中止爬升并触发稳态基线学习。 */
        internal fun notifyUserVolumeKey(route: AudioRoute?) {
            if (route != AudioRoute.NAVIGATION) {
                activeInstance?.callVolumeManager?.onUserVolumeKeyPressed(learnVolume = route != AudioRoute.RINGTONE)
            }
        }

        /** 最近一次活跃媒体播放器的抗抖动健康汇总，供诊断报告页/导出摘要直接展示。 */
        @Volatile
        internal var lastAudioHealthSummary: String? = null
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

        /** 视频同步模式快放追赶上限（1.08x，兼顾同步与音高自然）。 */

        /** 无线时额外增加的硬上限突发裕量（不超过 AudioTuning.MAX_EXTRA_DELAY_MILLIS = 1000ms）。 */
        private const val WIRELESS_EXTRA_HEADROOM_MILLIS = 900

        /** 控制连接上的声音这么久之内收到过，就算还在放。 */
        private const val CONTROL_AUDIO_ACTIVE_MS = 1_500L

        /** 同时允许的活跃播放器路数硬上限（防止异常手机反复建会话/换 SSRC 耗尽线程与 AudioTrack）。 */
        internal const val MAX_ACTIVE_STREAMS = 8

        /** 不可播放数据会话记录的 LRU 上限，避免无上限增长。 */
        internal const val MAX_UNSUPPORTED_SESSIONS = 16

        internal fun unsupportedKey(info: AudioStreamInfo, encoding: AudioPlayer.Encoding): String =
            "${info.dataSessionId}|${info.sampleRate}|${info.channels}|${info.bitsPerSample}|${encoding.name}"

        private fun encodingOf(codec: AudioCodec): AudioPlayer.Encoding =
            if (codec == AudioCodec.PCM) AudioPlayer.Encoding.PCM_16 else AudioPlayer.Encoding.AAC

        private fun usageOf(route: AudioRoute): AudioUsage = when (route) {
            AudioRoute.MEDIA -> AudioUsage.MEDIA
            AudioRoute.NAVIGATION -> AudioUsage.NAVIGATION
            AudioRoute.VOICE -> AudioUsage.ASSISTANT
            AudioRoute.CALL -> AudioUsage.CALL
            AudioRoute.RINGTONE -> AudioUsage.RINGTONE
        }

        /**
         * 从活跃音频路表里挑选要淘汰的一路：优先淘汰最久未收到音频包的一路（僵尸/孤儿流），
         * 活跃时间相同时淘汰最早创建的一路，保护正在播放的主流不被异常新建流挤掉。
         */
        internal fun <K, V> selectStreamToEvict(
            streams: LinkedHashMap<K, V>,
            lastActiveAt: (V) -> Long,
            bornAt: (V) -> Long,
        ): K? {
            var victimKey: K? = null
            var victimActiveAt = Long.MAX_VALUE
            var victimBornAt = Long.MAX_VALUE
            for ((key, value) in streams) {
                val activeAt = lastActiveAt(value)
                val createdAt = bornAt(value)
                if (victimKey == null ||
                    activeAt < victimActiveAt ||
                    (activeAt == victimActiveAt && createdAt < victimBornAt)
                ) {
                    victimKey = key
                    victimActiveAt = activeAt
                    victimBornAt = createdAt
                }
            }
            return victimKey
        }
    }
}

/** 有界 LRU 会话 ID 集合（基于访问序 [LinkedHashMap]，API 1 可用），防止异常会话 ID 长期堆积。 */
internal class BoundedSessionSet(private val maxSize: Int) {
    init {
        require(maxSize >= 1) { "maxSize 必须至少为 1: $maxSize" }
    }

    private val entries = LinkedHashMap<String, Unit>(maxSize + 1, 0.75f, true)

    val size: Int get() = entries.size

    operator fun contains(sessionId: String): Boolean = entries[sessionId] != null

    fun add(sessionId: String) {
        entries[sessionId] = Unit
        while (entries.size > maxSize) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    fun remove(sessionId: String) {
        entries.remove(sessionId)
    }

    fun removeWithPrefix(prefix: String) {
        entries.keys.removeAll { it.startsWith(prefix) }
    }

    fun clear() {
        entries.clear()
    }
}

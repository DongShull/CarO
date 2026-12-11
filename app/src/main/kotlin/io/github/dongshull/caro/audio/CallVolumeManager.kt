package io.github.dongshull.caro.audio

import android.content.Context
import android.media.AudioManager
import io.github.dongshull.caro.core.dmsdp.audio.AudioRoute
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.AudioUsage
import io.github.dongshull.caro.platform.media.CallVolumePolicy
import io.github.dongshull.caro.settings.AudioPreferences
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 车机通话 / 音乐四层动态双基线音量与双向平滑过渡管理器（0.3.54 改进 5）：
 * - **层 0 诊断探测**：会话开始及首次通话音频进入时记录实际 `STREAM_MUSIC` / `STREAM_VOICE_CALL` 音量、最大格数与音频模式；
 * - **层 1 等响度补偿**：会话建立时按设置对过低的通话音量档做一次温和补偿，写明补偿前后数值；
 * - **层 2 双基线记忆**：读取用户设置的「音乐基线 / 通话基线」，并在开启「记住我手动调节的值」时学习用户稳态手动微调；
 * - **层 3 双向渐进爬升**：
 *   - 来电/通话进入：音乐压低让位 + 通话播放器前快后缓（1000ms）渐亮 + 通话流平滑爬升至通话基线；
 *   - 挂断回音乐：立即将媒体流落至「音乐基线 − 3」防音爆，保持音乐不断声并在 450ms 内平滑爬升至音乐基线；
 *   - 爬升期间一旦检测到用户按音量键或系统音量偏离预期写入值，立即中止爬升并交还控制权。
 * - **严守边界**：绝不干涉导航播报（[AudioUsage.NAVIGATION]）。
 */
internal class CallVolumeManager(
    context: Context,
    private val attemptId: Int,
    private val applyPlayerRampGain: (AudioUsage, Float) -> Unit,
) : Closeable {
    private val app = context.applicationContext ?: context
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val prefs = AudioPreferences(app)
    private val lock = Any()
    private val closed = AtomicBoolean(false)

    private var scheduler: ScheduledExecutorService? = null
    private var activeRamp: ScheduledFuture<*>? = null
    private var activeStreamRamp: ActiveStreamRamp? = null
    private var rampGeneration = 0L
    private var activeLearnTask: ScheduledFuture<*>? = null
    private var pendingVolumeStream: Int? = null
    private var learnGeneration = 0L

    @Volatile
    private var inCall = false
    @Volatile
    private var ramping = false
    private var callProbeLogged = false
    private var initialCompensated = false

    /** 会话启动（层 0 初始探测 + 层 1 一次性等响度补偿）。 */
    fun onSessionStart() {
        val am = audioManager ?: return
        val musicVol = safeStreamVolume(am, AudioManager.STREAM_MUSIC)
        val musicMax = safeStreamMaxVolume(am, AudioManager.STREAM_MUSIC)
        val callVol = safeStreamVolume(am, AudioManager.STREAM_VOICE_CALL)
        val callMax = safeStreamMaxVolume(am, AudioManager.STREAM_VOICE_CALL)
        Log.i(
            TAG,
            "[$attemptId] 层0音量探测（会话建立）：STREAM_MUSIC=$musicVol/$musicMax，" +
                "STREAM_VOICE_CALL=$callVol/$callMax，mode=${am.mode}，" +
                "双基线开关=${prefs.callVolumeManageEnabled}（音乐基线=${prefs.musicVolumeBaseline}，通话基线=${prefs.callVolumeBaseline}）",
        )
        if (!prefs.callVolumeManageEnabled || initialCompensated) return
        initialCompensated = true
        val target = CallVolumePolicy.computeInitialCallCompensation(
            musicVolume = musicVol,
            musicMax = musicMax,
            callVolume = callVol,
            callMax = callMax,
            configuredCallBaseline = prefs.callVolumeBaseline,
        ) ?: return
        if (safeSetStreamVolume(am, AudioManager.STREAM_VOICE_CALL, target)) {
            Log.i(
                TAG,
                "[$attemptId] 层1通话音量等响度补偿：STREAM_VOICE_CALL $callVol -> $target（上限 $callMax，用户通话基线 ${prefs.callVolumeBaseline}）",
            )
        }
    }

    /** 检测到通话/铃声路音频或通话焦点进入（层 0 通话探测 + 层 3 来电方向渐亮爬升）。 */
    fun onCallEntering(route: AudioRoute, reason: String) {
        synchronized(lock) {
            if (closed.get()) return
            val am = audioManager
            if (am != null && !callProbeLogged) {
                callProbeLogged = true
                val musicVol = safeStreamVolume(am, AudioManager.STREAM_MUSIC)
                val musicMax = safeStreamMaxVolume(am, AudioManager.STREAM_MUSIC)
                val callVol = safeStreamVolume(am, AudioManager.STREAM_VOICE_CALL)
                val callMax = safeStreamMaxVolume(am, AudioManager.STREAM_VOICE_CALL)
                Log.i(
                    TAG,
                    "[$attemptId] 层0通话流探测（${route.label}/$reason）：音频通道走 ${if (route == AudioRoute.RINGTONE) "STREAM_RING" else "STREAM_VOICE_CALL"}，" +
                        "当前 STREAM_MUSIC=$musicVol/$musicMax，STREAM_VOICE_CALL=$callVol/$callMax，mode=${am.mode}",
                )
            }
            if (inCall) return
            learnPendingVolumeLocked()
            inCall = true
            cancelRampLocked()
            if (!prefs.callVolumeManageEnabled) {
                applyCallRampGain(1.0f)
                applyPlayerRampGain(AudioUsage.MEDIA, 1.0f)
                return
            }

            // 来电方向：音乐轻微压低让位 + 新建通话播放器从低增益前快后缓 1000ms 渐亮至 1.0
            applyPlayerRampGain(AudioUsage.MEDIA, CallVolumePolicy.MEDIA_DUCK_GAIN)
            applyCallRampGain(CallVolumePolicy.CALL_ENTRY_INITIAL_GAIN)

            val stepsCount = (CallVolumePolicy.CALL_ENTRY_RAMP_MS / CallVolumePolicy.STEP_INTERVAL_MS).toInt().coerceAtLeast(1)
            val callMax = if (am != null) safeStreamMaxVolume(am, AudioManager.STREAM_VOICE_CALL) else 0
            val callStart = if (am != null) safeStreamVolume(am, AudioManager.STREAM_VOICE_CALL) else 0
            val callTarget = if (callMax > 0) CallVolumePolicy.clampBaseline(prefs.callVolumeBaseline, callMax) else 0
            val streamSteps = if (am != null && callMax > 0 && callStart < callTarget) {
                CallVolumePolicy.buildRampSteps(callStart, callTarget, stepsCount, callMax)
            } else {
                emptyList()
            }

            Log.i(
                TAG,
                "[$attemptId] 层3通话渐亮启动（$reason）：通话增益 ${"%.2f".format(java.util.Locale.ROOT, CallVolumePolicy.CALL_ENTRY_INITIAL_GAIN)}->1.00" +
                    if (streamSteps.isNotEmpty()) "，STREAM_VOICE_CALL $callStart->$callTarget（${CallVolumePolicy.CALL_ENTRY_RAMP_MS}ms 前快后缓）" else "",
            )

            var stepIdx = 0
            var lastWrittenCall = callStart
            var streamAborted = false
            ramping = true
            scheduleRamp {
                if (closed.get() || !inCall) {
                    finishRampLocked()
                    return@scheduleRamp
                }
                stepIdx++
                val progress = (stepIdx.toFloat() / stepsCount.toFloat()).coerceIn(0f, 1f)
                applyCallRampGain(CallVolumePolicy.callEntryGain(progress))

                if (!streamAborted && am != null && stepIdx <= streamSteps.size) {
                    val actual = safeStreamVolume(am, AudioManager.STREAM_VOICE_CALL)
                    if (CallVolumePolicy.isManualIntervention(actual, lastWrittenCall)) {
                        streamAborted = true
                        Log.i(TAG, "[$attemptId] 检测到通话渐亮期间用户手动调音量（$actual != $lastWrittenCall），立即中止流音量爬升并交还控制权")
                        applyCallRampGain(1.0f)
                        finishRampLocked()
                        return@scheduleRamp
                    }
                    val nextVol = streamSteps[stepIdx - 1]
                    if (nextVol != actual && safeSetStreamVolume(am, AudioManager.STREAM_VOICE_CALL, nextVol)) {
                        lastWrittenCall = nextVol
                        activeStreamRamp = ActiveStreamRamp(
                            stream = AudioManager.STREAM_VOICE_CALL,
                            targetVolume = callTarget,
                            lastWrittenVolume = lastWrittenCall,
                        )
                    } else {
                        lastWrittenCall = actual
                        activeStreamRamp = activeStreamRamp?.withLastWritten(lastWrittenCall)
                    }
                }
                if (stepIdx >= stepsCount) {
                    applyCallRampGain(1.0f)
                    finishRampLocked()
                }
            }
        }
    }

    /** 检测到通话结束/挂断/焦点放弃（层 3 挂断低起点防爆音 + 连续渐进爬升至音乐基线）。 */
    fun onCallEnded(reason: String) {
        synchronized(lock) {
            if (closed.get() || !inCall) return
            learnPendingVolumeLocked()
            inCall = false
            cancelRampLocked()
            if (!prefs.callVolumeManageEnabled) {
                applyCallRampGain(1.0f)
                applyPlayerRampGain(AudioUsage.MEDIA, 1.0f)
                return
            }

            val am = audioManager
            val musicMax = if (am != null) safeStreamMaxVolume(am, AudioManager.STREAM_MUSIC) else 0
            val musicTarget = if (musicMax > 0) CallVolumePolicy.clampBaseline(prefs.musicVolumeBaseline, musicMax) else 0
            val lowStart = if (musicMax > 0) CallVolumePolicy.hangupLowStartVolume(musicTarget, musicMax) else 0

            // 1. 挂断瞬间先将媒体流音量落至「音乐基线 - 3」（如 13 -> 10），从数学上杜绝 24 格直灌爆音；
            //    同时保持音乐播放连续（不归零静音），从柔和增益 0.72 渐升至 1.0。
            var lastWrittenMusic = lowStart
            if (am != null && musicMax > 0) {
                val beforeMusic = safeStreamVolume(am, AudioManager.STREAM_MUSIC)
                safeSetStreamVolume(am, AudioManager.STREAM_MUSIC, lowStart)
                lastWrittenMusic = safeStreamVolume(am, AudioManager.STREAM_MUSIC)
                if (lastWrittenMusic < musicTarget) {
                    activeStreamRamp = ActiveStreamRamp(
                        stream = AudioManager.STREAM_MUSIC,
                        targetVolume = musicTarget,
                        lastWrittenVolume = lastWrittenMusic,
                    )
                }
                Log.i(
                    TAG,
                    "[$attemptId] 层3挂断防音爆启动（$reason）：STREAM_MUSIC $beforeMusic -> 低起点 $lowStart，" +
                        "将在 ${CallVolumePolicy.HANGUP_RAMP_MS}ms 内连续渐进爬升至音乐基线 $musicTarget",
                )
            }
            applyCallRampGain(1.0f)
            applyPlayerRampGain(AudioUsage.MEDIA, CallVolumePolicy.HANGUP_INITIAL_GAIN)

            val stepsCount = (CallVolumePolicy.HANGUP_RAMP_MS / CallVolumePolicy.STEP_INTERVAL_MS).toInt().coerceAtLeast(1)
            val streamSteps = if (am != null && musicMax > 0 && lastWrittenMusic < musicTarget) {
                CallVolumePolicy.buildRampSteps(lastWrittenMusic, musicTarget, stepsCount, musicMax)
            } else {
                emptyList()
            }

            var stepIdx = 0
            ramping = true
            scheduleRamp {
                if (closed.get() || inCall) {
                    finishRampLocked()
                    return@scheduleRamp
                }
                stepIdx++
                val progress = (stepIdx.toFloat() / stepsCount.toFloat()).coerceIn(0f, 1f)
                applyPlayerRampGain(AudioUsage.MEDIA, CallVolumePolicy.hangupMediaGain(progress))

                if (am != null && stepIdx <= streamSteps.size) {
                    val actual = safeStreamVolume(am, AudioManager.STREAM_MUSIC)
                    if (CallVolumePolicy.isManualIntervention(actual, lastWrittenMusic)) {
                        Log.i(TAG, "[$attemptId] 检测到挂断回升期间用户手动调音量（$actual != $lastWrittenMusic），立即中止爬升并尊重用户值")
                        applyPlayerRampGain(AudioUsage.MEDIA, 1.0f)
                        finishRampLocked()
                        return@scheduleRamp
                    }
                    val nextVol = streamSteps[stepIdx - 1]
                    if (nextVol != actual && safeSetStreamVolume(am, AudioManager.STREAM_MUSIC, nextVol)) {
                        lastWrittenMusic = nextVol
                    } else {
                        lastWrittenMusic = actual
                    }
                    activeStreamRamp = activeStreamRamp?.withLastWritten(lastWrittenMusic)
                }
                if (stepIdx >= stepsCount) {
                    applyPlayerRampGain(AudioUsage.MEDIA, 1.0f)
                    finishRampLocked()
                }
            }
        }
    }

    /**
     * 用户按下车机/方向盘音量键时由 `MainActivity` 通知：
     * 1. 若正处于双向爬升中，立即中止爬升并交还满增益控制权；
     * 2. 延迟 600ms 待系统完成步进后将最新格数回写对应基线。
     */
    fun onUserVolumeKeyPressed(learnVolume: Boolean) {
        synchronized(lock) {
            if (closed.get()) return
            val wasRamping = ramping
            if (wasRamping) cancelRampLocked()
            if (wasRamping) {
                applyCallRampGain(1.0f)
                applyPlayerRampGain(AudioUsage.MEDIA, 1.0f)
                Log.i(TAG, "[$attemptId] 收到用户音量键操作，已立即中止自动爬升并交还音量控制权")
            }
            if (!learnVolume || !prefs.callVolumeManageEnabled || audioManager == null) return
            activeLearnTask?.cancel(false)
            val stream = if (inCall) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            pendingVolumeStream = stream
            val generation = ++learnGeneration
            activeLearnTask = ensureSchedulerLocked().schedule(
                {
                    synchronized(lock) {
                        if (!closed.get() && generation == learnGeneration) learnPendingVolumeLocked()
                    }
                },
                LEARN_DEBOUNCE_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun learnPendingVolumeLocked() {
        learnGeneration++
        activeLearnTask?.cancel(false)
        activeLearnTask = null
        val stream = pendingVolumeStream ?: return
        pendingVolumeStream = null
        if (ramping || !prefs.callVolumeManageEnabled) return
        val am = audioManager ?: return
        val volume = safeStreamVolume(am, stream)
        when (stream) {
            AudioManager.STREAM_VOICE_CALL -> prefs.callVolumeBaseline = volume
            AudioManager.STREAM_MUSIC -> prefs.musicVolumeBaseline = volume
        }
    }

    /** 新建通话播放器时返回当前应继承的爬升增益，避免爬升中途新建音轨瞬跳满音。 */
    fun currentGainFor(usage: AudioUsage): Float = when {
        !prefs.callVolumeManageEnabled -> 1.0f
        usage == AudioUsage.MEDIA && inCall -> CallVolumePolicy.MEDIA_DUCK_GAIN
        (usage == AudioUsage.CALL || usage == AudioUsage.RINGTONE) && inCall && ramping -> CallVolumePolicy.CALL_ENTRY_INITIAL_GAIN
        else -> 1.0f
    }

    private fun applyCallRampGain(gain: Float) {
        applyPlayerRampGain(AudioUsage.CALL, gain)
        applyPlayerRampGain(AudioUsage.RINGTONE, gain)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            val pendingRamp = activeStreamRamp
            val wasRamping = ramping
            cancelRampLocked()
            activeLearnTask?.cancel(false)
            activeLearnTask = null
            pendingVolumeStream = null
            if (wasRamping && pendingRamp != null) {
                val am = audioManager
                if (am != null) {
                    val actual = safeStreamVolume(am, pendingRamp.stream)
                    val restoreTo = pendingRamp.restoreVolumeIfUnmodified(actual)
                    if (restoreTo != null && safeSetStreamVolume(am, pendingRamp.stream, restoreTo)) {
                        Log.i(
                            TAG,
                            "[$attemptId] 会话关闭时中止未完成的音量爬升，恢复 ${streamLabel(pendingRamp.stream)} 音量 $actual -> $restoreTo",
                        )
                    }
                }
            }
            scheduler?.shutdownNow()
            scheduler = null
        }
    }

    private fun scheduleRamp(stepAction: () -> Unit) {
        val generation = rampGeneration
        activeRamp = ensureSchedulerLocked().scheduleAtFixedRate(
            {
                synchronized(lock) {
                    if (!closed.get() && generation == rampGeneration) {
                        runCatching { stepAction() }.onFailure {
                            cancelRampLocked()
                            Log.w(TAG, "[$attemptId] 音量渐变中止：${it.javaClass.simpleName}")
                        }
                    }
                }
            },
            CallVolumePolicy.STEP_INTERVAL_MS,
            CallVolumePolicy.STEP_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun finishRampLocked() = cancelRampLocked()

    private fun cancelRampLocked() {
        rampGeneration++
        activeRamp?.cancel(false)
        activeRamp = null
        activeStreamRamp = null
        ramping = false
    }

    private fun streamLabel(stream: Int): String = when (stream) {
        AudioManager.STREAM_MUSIC -> "STREAM_MUSIC"
        AudioManager.STREAM_VOICE_CALL -> "STREAM_VOICE_CALL"
        else -> "stream#$stream"
    }

    private fun ensureSchedulerLocked(): ScheduledExecutorService =
        scheduler ?: Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "CarO-CallVolume-$attemptId").apply { isDaemon = true }
        }.also { scheduler = it }

    private fun safeStreamVolume(am: AudioManager, stream: Int): Int =
        runCatching { am.getStreamVolume(stream) }.getOrDefault(0)

    private fun safeStreamMaxVolume(am: AudioManager, stream: Int): Int =
        runCatching { am.getStreamMaxVolume(stream) }.getOrDefault(0)

    private fun safeSetStreamVolume(am: AudioManager, stream: Int, index: Int): Boolean =
        runCatching {
            am.setStreamVolume(stream, index, 0)
            true
        }.getOrDefault(false)

    private companion object {
        const val TAG = "CarO-Audio"
        const val LEARN_DEBOUNCE_MS = 650L
    }
}

/**
 * 正在进行中的系统流音量爬升记录：保存流类型、目标基线与最后一次写入的系统音量值。
 * 若在爬升中途断连（[CallVolumeManager.close]），只要用户未手动改过音量（当前值等于最后写入值），
 * 就把该流恢复回目标基线，防止车机音量被永久留在低起点或中间值。
 */
internal data class ActiveStreamRamp(
    val stream: Int,
    val targetVolume: Int,
    val lastWrittenVolume: Int,
) {
    fun withLastWritten(volume: Int): ActiveStreamRamp = copy(lastWrittenVolume = volume)

    fun restoreVolumeIfUnmodified(actualVolume: Int): Int? {
        if (CallVolumePolicy.isManualIntervention(actualVolume, lastWrittenVolume)) return null
        if (actualVolume == targetVolume) return null
        return targetVolume
    }
}

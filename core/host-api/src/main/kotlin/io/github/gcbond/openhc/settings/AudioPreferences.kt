package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.media.AudioTuning

/**
 * 声音相关的设置（单独一个 SharedPreferences 文件，零 HiCar 协议类型依赖）。
 * 协议专属的 `AudioSettings` / `MicSettings` 转换由 `:patches:hicar` 中的扩展函数完成。
 */
class AudioPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 把手机的声音放到车机上（向手机声明扬声器）。默认开。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /** 向手机要的编码标识（[VALUE_PCM] 或 [VALUE_AAC]）。 */
    var codecId: String
        get() = if (prefs.getString(KEY_CODEC, null) == VALUE_AAC) VALUE_AAC else VALUE_PCM
        set(value) = prefs.edit { putString(KEY_CODEC, if (value == VALUE_AAC) VALUE_AAC else VALUE_PCM) }

    /** 调试：SETUP 里提议的传输方式标识（[VALUE_TCP] 或 [VALUE_UDP]）。 */
    var transportId: String
        get() = if (prefs.getString(KEY_TRANSPORT, null) == VALUE_UDP) VALUE_UDP else VALUE_TCP
        set(value) = prefs.edit { putString(KEY_TRANSPORT, if (value == VALUE_UDP) VALUE_UDP else VALUE_TCP) }

    /** 调试：声明多音频总线（导航语音单独一路、走导航声道）。默认开。 */
    var multiBus: Boolean
        get() = prefs.getBoolean(KEY_MULTI_BUS, true)
        set(value) = prefs.edit { putBoolean(KEY_MULTI_BUS, value) }

    /** 声音延后（毫秒）：在最低缓冲之上多攒这么多，默认 0。 */
    var delayMillis: Int
        get() = prefs.getInt(KEY_DELAY, 0).takeIf { it in DELAY_CHOICES } ?: 0
        set(value) = prefs.edit { putInt(KEY_DELAY, if (value in DELAY_CHOICES) value else 0) }

    /** 调试：安卓 8.0 起向系统要低延迟的输出路径。默认开。 */
    var lowLatency: Boolean
        get() = prefs.getBoolean(KEY_LOW_LATENCY, true)
        set(value) = prefs.edit { putBoolean(KEY_LOW_LATENCY, value) }

    /** 音乐（媒体那一路）放到车机的哪个声道：自动（默认）或 1～20 号。 */
    var mediaStream: Int
        get() = AudioStreamChoice.normalize(prefs.getInt(KEY_MEDIA_STREAM, AudioStreamChoice.AUTO))
        set(value) = prefs.edit { putInt(KEY_MEDIA_STREAM, AudioStreamChoice.normalize(value)) }

    /** 导航播报那一路放到车机的哪个声道：自动（默认）或 1～20 号。 */
    var navigationStream: Int
        get() = AudioStreamChoice.normalize(prefs.getInt(KEY_NAVIGATION_STREAM, AudioStreamChoice.AUTO))
        set(value) = prefs.edit { putInt(KEY_NAVIGATION_STREAM, AudioStreamChoice.normalize(value)) }

    /** 车机麦克风交给手机（打电话、语音助手）。默认开。 */
    var micEnabled: Boolean
        get() = prefs.getBoolean(KEY_MIC_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_MIC_ENABLED, value) }

    /** 调试：向手机声明麦克风能力（16kHz 单声道 PCM）。默认开。 */
    var micDeclareProfile: Boolean
        get() = prefs.getBoolean(KEY_MIC_PROFILE, true)
        set(value) = prefs.edit { putBoolean(KEY_MIC_PROFILE, value) }

    /** 开始连接前是否已经自动申请过一次录音权限。 */
    var micPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_MIC_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_MIC_ASKED, value) }

    /** 按手机记下的 PCM 结果（读的是当前快照）。 */
    fun pcmFallbacks(): PcmFallbackBook = synchronized(LOCK) { PcmFallbackBook.decode(prefs.getString(KEY_PCM_BOOK, null)) }

    /** 记一次 PCM 判定（协议线程上调用），返回这台手机更新后的记录。 */
    fun recordPcmVerdictRaw(
        key: String,
        name: String?,
        failure: Boolean,
        cautiousThreshold: Boolean,
        label: String?,
        nowMillis: Long,
    ): PcmPhoneRecord = synchronized(LOCK) {
        val book = PcmFallbackBook.decode(prefs.getString(KEY_PCM_BOOK, null))
        val record = book.recordRaw(key, name, failure, cautiousThreshold, label, nowMillis)
        prefs.edit { putString(KEY_PCM_BOOK, book.encode()) }
        record
    }

    /** 设置页「恢复 PCM」：忘掉这台手机的记录。 */
    fun forgetPcmFallback(key: String) = synchronized(LOCK) {
        val book = PcmFallbackBook.decode(prefs.getString(KEY_PCM_BOOK, null))
        book.forget(key)
        prefs.edit { putString(KEY_PCM_BOOK, book.encode()) }
    }

    /** 要用 UDP 传声音的手机条目集合。 */
    fun udpPhones(): Set<String> = synchronized(LOCK) { prefs.getStringSet(KEY_UDP_PHONES, null)?.toSet() ?: emptySet() }

    /** 记下一台要用 UDP 的手机（协议线程上调用）。 */
    fun addUdpPhoneEntry(entryMatcher: (String) -> Boolean, listEntry: String) = synchronized(LOCK) {
        val now = prefs.getStringSet(KEY_UDP_PHONES, null)?.toMutableSet() ?: HashSet()
        now.removeAll(entryMatcher)
        if (now.size >= MAX_UDP_PHONES) now.clear()
        now += listEntry
        prefs.edit { putStringSet(KEY_UDP_PHONES, now) }
    }

    /** 下一次连接的播放参数。 */
    fun playbackTuning(): AudioTuning = AudioTuning(
        extraDelayMillis = delayMillis,
        lowLatency = lowLatency,
        mediaStream = mediaStream,
        navigationStream = navigationStream,
    )

    companion object {
        val DELAY_CHOICES = listOf(0, 50, 100, 150, 200, 300)
        const val VALUE_PCM = "pcm"
        const val VALUE_AAC = "aac"
        const val VALUE_TCP = "tcp"
        const val VALUE_UDP = "udp"

        private val LOCK = Any()

        private const val FILE = "openhc-audio"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_CODEC = "debug_codec"
        private const val KEY_TRANSPORT = "debug_transport"
        private const val KEY_UDP_PHONES = "udp_phones"
        private const val MAX_UDP_PHONES = 32
        private const val KEY_MULTI_BUS = "debug_multi_bus"
        private const val KEY_DELAY = "delay_millis"
        private const val KEY_LOW_LATENCY = "debug_low_latency"
        private const val KEY_MEDIA_STREAM = "media_stream"
        private const val KEY_NAVIGATION_STREAM = "navigation_stream"
        private const val KEY_MIC_ENABLED = "mic_enabled"
        private const val KEY_MIC_PROFILE = "debug_mic_profile"
        private const val KEY_MIC_ASKED = "mic_permission_asked"
        private const val KEY_PCM_BOOK = "pcm_fallback_v1"
    }
}

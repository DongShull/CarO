package io.github.dongshull.caro.platform.media

import android.os.Process
import io.github.dongshull.caro.platform.log.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 投屏关键线程优先级分层与大核拓扑探测（纯 Kotlin/Android API，不依赖 JNI）：
 *
 * 比亚迪车机在开门触发 AVM 全景时 8 核负载飙升至 12～17、sys+irq 占 35%。若所有线程均设为同一档
 * `URGENT_AUDIO`（-19），内核 CFS 会在它们之间均分时间片，非关键控制/发包/麦克风线程反而会与
 * 视频解码、音视频接收抢占大核导致 0.3 秒顿挫。现改为两级分层：
 * - 第一梯队（`URGENT_AUDIO` -19）：视频解码、音视频接收、USB 收包与 `AudioPlayer` 播放线程；
 * - 第二梯队（`THREAD_PRIORITY_AUDIO` -16）：USB/网络发送、协议控制/保活、麦克风采集线程。
 */
object ThreadBoost {
    private const val TAG = "OpenHC-Boost"
    private val loggedSummary = AtomicBoolean(false)

    @Volatile
    private var cachedBigCores: IntArray? = null

    /** 判断该线程标签是否属于最高优先梯队（视频解码、音视频接收、USB 接收、音频播放）。 */
    fun isTopTierLabel(label: String): Boolean {
        val lower = label.lowercase()
        return "videodecoder" in lower ||
            "audioplayer" in lower ||
            "video" in lower ||
            "audio" in lower ||
            "recv" in lower ||
            "receive" in lower ||
            "rx" in lower
    }

    /**
     * 按线程标签自动分级提权（保留既有调用点签名）：
     * 视频/音频/接收/解码走第一梯队（-19），其余控制/保活/协议/发送走第二梯队（-16）。
     */
    fun boostNetworkThread(label: String) {
        if (isTopTierLabel(label)) boostTopTier(label) else boostSecondaryTier(label)
    }

    /** 第一梯队提权（`URGENT_AUDIO` -19，受限时降级 `AUDIO` -16）：视频解码、音视频与 USB 接收、音频播放。 */
    fun boostTopTier(label: String) {
        applyTier(label, targetNice = Process.THREAD_PRIORITY_URGENT_AUDIO, fallbackNice = Process.THREAD_PRIORITY_AUDIO, tierName = "高优梯队")
    }

    /** 第二梯队提权（`AUDIO` -16，受限时降级 `URGENT_DISPLAY` -8）：发送线程、控制/保活通道、麦克风采集。 */
    fun boostSecondaryTier(label: String) {
        applyTier(label, targetNice = Process.THREAD_PRIORITY_AUDIO, fallbackNice = Process.THREAD_PRIORITY_URGENT_DISPLAY, tierName = "次优梯队")
    }

    private fun applyTier(label: String, targetNice: Int, fallbackNice: Int, tierName: String) {
        val current = Thread.currentThread()
        runCatching { current.priority = if (targetNice <= Process.THREAD_PRIORITY_URGENT_AUDIO) Thread.MAX_PRIORITY else Thread.NORM_PRIORITY + 3 }
        val appliedNice = try {
            Process.setThreadPriority(targetNice)
            targetNice
        } catch (_: Throwable) {
            try {
                Process.setThreadPriority(fallbackNice)
                fallbackNice
            } catch (_: Throwable) {
                Int.MIN_VALUE
            }
        }
        val bigCores = detectBigCores()
        if (loggedSummary.compareAndSet(false, true)) {
            val niceDesc = if (appliedNice == Int.MIN_VALUE) "默认（系统未授予提权）" else "nice=$appliedNice"
            val coreDesc = if (bigCores.isEmpty()) "未读到频点" else "大核 CPU ${bigCores.joinToString(",")}"
            Log.i(TAG, "投屏线程分级提权已启用（首个线程 $label[$tierName]：$niceDesc，$coreDesc）")
        }
    }

    /** 读取各核心最大主频并识别大核索引（只探测一次，失败返回空数组）。 */
    fun detectBigCores(): IntArray {
        cachedBigCores?.let { return it }
        val detected = runCatching {
            val freqs = LinkedHashMap<Int, Long>()
            val cpuDir = File("/sys/devices/system/cpu")
            val entries = cpuDir.listFiles() ?: emptyArray()
            for (entry in entries) {
                val name = entry.name
                if (!name.startsWith("cpu")) continue
                val index = name.substring(3).toIntOrNull() ?: continue
                val maxFreqFile = File(entry, "cpufreq/cpuinfo_max_freq")
                if (!maxFreqFile.isFile || !maxFreqFile.canRead()) continue
                val khz = maxFreqFile.readText().trim().toLongOrNull() ?: continue
                if (khz > 0L) freqs[index] = khz
            }
            if (freqs.isEmpty()) return@runCatching IntArray(0)
            val maxFreq = freqs.values.maxOrNull() ?: return@runCatching IntArray(0)
            val minFreq = freqs.values.minOrNull() ?: maxFreq
            val threshold = if (maxFreq > minFreq) maxFreq - (maxFreq - minFreq) / 4L else maxFreq
            freqs.entries.filter { it.value >= threshold }.map { it.key }.sorted().toIntArray()
        }.getOrElse { IntArray(0) }
        cachedBigCores = detected
        return detected
    }
}

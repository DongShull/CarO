package io.github.gcbond.openhc.platform.media

import android.os.Process
import io.github.gcbond.openhc.platform.log.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 投屏网络接收与协议线程提权与大核拓扑探测（纯 Kotlin/Android API，不依赖 JNI）。
 *
 * 比亚迪车机在开门触发 AVM 全景时 8 核负载飙升至 12～17、sys+irq 占 35%，默认 Java 线程优先级
 * （即便是 `Thread.MAX_PRIORITY` 对应 nice -8）仍会被内核调度饿死，导致视频接收线程读不出包、
 * 手机侧触发 TCP ZeroWindow 断流。这里将网络接收/协议线程提升到 `THREAD_PRIORITY_URGENT_AUDIO`
 * （nice -19，失败时降级到 `THREAD_PRIORITY_AUDIO` nice -16），并探测大核集群供诊断与未来亲和性调度。
 */
object ThreadBoost {
    private const val TAG = "OpenHC-Boost"
    private val loggedSummary = AtomicBoolean(false)

    @Volatile
    private var cachedBigCores: IntArray? = null

    /**
     * 提升当前线程的调度优先级（用于投屏视频/音频接收、协议编排、USB NCM 读写线程）。
     * 任何权限或平台限制均静默降级，绝不抛异常影响业务线程启动。
     */
    fun boostNetworkThread(label: String) {
        val current = Thread.currentThread()
        runCatching { current.priority = Thread.MAX_PRIORITY }
        val appliedNice = try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            Process.THREAD_PRIORITY_URGENT_AUDIO
        } catch (_: Throwable) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                Process.THREAD_PRIORITY_AUDIO
            } catch (_: Throwable) {
                Int.MIN_VALUE
            }
        }
        val bigCores = detectBigCores()
        if (loggedSummary.compareAndSet(false, true)) {
            val niceDesc = if (appliedNice == Int.MIN_VALUE) "默认（系统未授予提权）" else "nice=$appliedNice"
            val coreDesc = if (bigCores.isEmpty()) "未读到频点" else "大核 CPU ${bigCores.joinToString(",")}"
            Log.i(TAG, "投屏网络/协议线程提权已启用（首个线程 $label：$niceDesc，$coreDesc）")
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

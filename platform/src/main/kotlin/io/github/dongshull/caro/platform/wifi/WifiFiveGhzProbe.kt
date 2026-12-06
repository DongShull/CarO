package io.github.dongshull.caro.platform.wifi

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.api.ProjectionWifiBand

/**
 * 统一 Wi-Fi 5 GHz 能力探测与频段决策纯逻辑（HiCar 与 CarPlay 共用，改进 8）。
 */
object WifiFiveGhzPolicy {
    data class BandResolution(
        val band: WifiBand,
        val fallbackTo24Reason: String? = null,
    )

    /**
     * 根据用户频段设置、车机硬件 5 GHz 支持状态与当前会话 5 GHz 劣化/失败状态，决定本次实际使用的频段。
     * - [ProjectionWifiBand.BAND_2_4_GHZ]：固定 2.4 GHz；
     * - [ProjectionWifiBand.BAND_5_GHZ]：若硬件明确不支持则回退 2.4 GHz 并给出原因，否则请求 5 GHz；
     * - [ProjectionWifiBand.AUTO]：5 GHz 可用且当前未发生劣化/失败时优先 5 GHz，否则自动回退 2.4 GHz。
     */
    fun resolve(
        preference: Int,
        fiveGhzSupported: Boolean?,
        fiveGhzDegraded: Boolean,
        degradedReason: String? = null,
    ): BandResolution = when (ProjectionWifiBand.sanitize(preference)) {
        ProjectionWifiBand.BAND_2_4_GHZ -> BandResolution(WifiBand.GHZ_2)
        ProjectionWifiBand.BAND_5_GHZ -> when {
            fiveGhzSupported == false -> BandResolution(
                band = WifiBand.GHZ_2,
                fallbackTo24Reason = "车机 Wi-Fi 芯片不支持 5 GHz，已自动回退 2.4 GHz",
            )
            fiveGhzDegraded -> BandResolution(
                band = WifiBand.GHZ_2,
                fallbackTo24Reason = degradedReason ?: "5 GHz 建链失败，已自动回退 2.4 GHz",
            )
            else -> BandResolution(WifiBand.GHZ_5)
        }
        else -> when {
            fiveGhzSupported == false -> BandResolution(
                band = WifiBand.GHZ_2,
                fallbackTo24Reason = "自动频段：车机不支持 5 GHz，使用 2.4 GHz",
            )
            fiveGhzDegraded -> BandResolution(
                band = WifiBand.GHZ_2,
                fallbackTo24Reason = degradedReason ?: "自动频段：检测到 5 GHz 链路劣化或建链失败，回退 2.4 GHz",
            )
            else -> BandResolution(WifiBand.GHZ_5)
        }
    }
}

/**
 * 车机 5 GHz 能力统一探测与缓存（HiCar 与 CarPlay 共用一份探测缓存与劣化回退态）：
 * - 解决车机热点模式下 Wi-Fi station 关闭导致 `is5GHzBandSupported` 读不到的问题：
 *   若当前 Wi-Fi station 未开且尚无缓存，尝试短暂拉起 station 读取一次能力报告并落盘缓存；
 * - 若 5 GHz 建链失败或投屏期间发生持续严重抖动/降码率，自动标记劣化使下一轮自动回退 2.4 GHz。
 */
object WifiFiveGhzProbe {
    private const val TAG = "CarO-Wifi5G"
    private const val PREFS = "caro-wifi-5g-probe"
    private const val KEY_SUPPORTED = "five_ghz_supported"
    private const val STATION_WAIT_MS = 2_500L
    private const val STATION_POLL_MS = 150L

    private val lock = Any()
    @Volatile
    private var cachedSupported: Boolean? = null
    @Volatile
    private var fiveGhzDegraded: Boolean = false
    @Volatile
    private var degradedReason: String? = null

    /** 读取已缓存的 5 GHz 能力（未探测过返回 null）。 */
    fun cached(context: Context): Boolean? {
        cachedSupported?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_SUPPORTED)) return null
        val saved = prefs.getBoolean(KEY_SUPPORTED, true)
        cachedSupported = saved
        return saved
    }

    /**
     * 探测车机 Wi-Fi 是否支持 5 GHz（供 HiCar 与 CarPlay 在建热点/直连前共用）：
     * 若 Wi-Fi station 关闭，先短暂尝试拉起读取一次 `is5GHzBandSupported` 再继续后续建热点流程。
     */
    fun probe(context: Context, forceRefresh: Boolean = false): Boolean {
        if (!forceRefresh) {
            cached(context)?.let { return it }
        }
        synchronized(lock) {
            if (!forceRefresh) {
                cached(context)?.let { return it }
            }
            val app = context.applicationContext
            val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifi == null) {
                Log.w(TAG, "无法获取 WifiManager，默认按支持 5 GHz 处理")
                return true
            }
            val wasEnabled = runCatching { wifi.isWifiEnabled }.getOrDefault(false)
            if (!wasEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                val enabled = runCatching { wifi.setWifiEnabled(true) }.getOrDefault(false)
                if (enabled) {
                    val deadline = System.currentTimeMillis() + STATION_WAIT_MS
                    while (System.currentTimeMillis() < deadline) {
                        if (runCatching { wifi.isWifiEnabled }.getOrDefault(false)) break
                        runCatching { Thread.sleep(STATION_POLL_MS) }
                    }
                }
            }
            val supported = runCatching { wifi.is5GHzBandSupported }.getOrDefault(true)
            val nowEnabled = runCatching { wifi.isWifiEnabled }.getOrDefault(false)
            // 仅当 station 处于开启状态（或明确返回 true）时才落盘持久化缓存，避免热点关 station 误判为不支持 5G。
            if (nowEnabled || supported) {
                cachedSupported = supported
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SUPPORTED, supported)
                    .apply()
                Log.i(TAG, "完成车机 Wi-Fi 5 GHz 能力探测：supported=$supported（stationOn=$nowEnabled，已缓存供 HiCar/CarPlay 共用）")
            } else {
                Log.i(TAG, "车机 Wi-Fi station 当前关闭（热点模式），本次暂不固化 5 GHz=false，待 station 开启后再探测")
                return true
            }
            return supported
        }
    }

    /** 标记本轮 5 GHz 建链失败或链路严重劣化，下一轮自动模式下回退 2.4 GHz。 */
    fun noteFiveGhzFailedOrDegraded(reason: String) {
        fiveGhzDegraded = true
        degradedReason = reason
        Log.w(TAG, "记录 5 GHz 不可用/劣化状态，下一轮将自动回退 2.4 GHz：$reason")
    }

    /** 清除会话级 5 GHz 劣化标记（用户手动切换频段设置或重新开启 5 GHz 时调用）。 */
    fun clearDegradation() {
        fiveGhzDegraded = false
        degradedReason = null
    }

    /** 综合用户偏好、硬件探测缓存与劣化态，返回本次应使用的频段与回退原因。 */
    fun resolveBand(context: Context, preference: Int): WifiFiveGhzPolicy.BandResolution {
        val supported = if (ProjectionWifiBand.sanitize(preference) == ProjectionWifiBand.BAND_2_4_GHZ) {
            cached(context)
        } else {
            probe(context)
        }
        val resolution = WifiFiveGhzPolicy.resolve(
            preference = preference,
            fiveGhzSupported = supported,
            fiveGhzDegraded = fiveGhzDegraded,
            degradedReason = degradedReason,
        )
        resolution.fallbackTo24Reason?.let { Log.i(TAG, it) }
        return resolution
    }
}

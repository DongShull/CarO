package io.github.dongshull.caro.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.provider.Settings
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.wifi.CarHotspotPreparation
import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.WifiBand
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 宿主机系统热点七路探测、决策与缓存器：
 * - 应用启动后由后台线程调用 [preProbe] 提前完成七路探测与复用/自动设置决策并写入 [HostHotspotCache]；
 * - 手机接入进入车机自带热点路径时，[prepare] 先轻量快查本机 AP 状态并优先命中缓存（零等待），
 *   仅在无缓存、缓存过期、偏好/开关变化或 AP 状态变化时才触发七路重探；不会进入临时热点或直连路径。
 */
internal class HostHotspotProvisioner(private val app: Context) {
    private val adb = HostHotspotAdb(app)
    private val cache = HostHotspotCache()
    private var lastReport: List<String>? = null
    private var lastCacheHitLog: String? = null

    /** 启动后台预探测：提前跑完七路探测与决策并缓存，不阻塞冷启动首帧。 */
    @Synchronized
    fun preProbe(
        preferredBand: WifiBand,
        canOpen: () -> String?,
        allowAutoOpen: Boolean,
        manualFallback: CarHotspotSettings? = null,
    ): CarHotspotPreparation {
        Log.i(TAG, "设备热点探测：启动预探测开始（期望频段=${preferredBand.label}，自动打开=$allowAutoOpen）")
        return probeAndCache(
            trigger = "启动预探测",
            preferredBand = preferredBand,
            canOpen = canOpen,
            allowAutoOpen = allowAutoOpen,
            cancelled = { false },
            manualFallback = manualFallback,
        )
    }

    /** 设置页修改热点相关选项时主动失效缓存，确保下次连接重新验证。 */
    @Synchronized
    fun invalidate(reason: String) {
        if (cache.invalidate(HotspotCacheInvalidation.MANUAL_INVALIDATED)) {
            lastCacheHitLog = null
            Log.i(TAG, "设备热点探测：缓存已主动失效（$reason）")
        }
    }

    @Synchronized
    fun prepare(
        preferredBand: WifiBand,
        canOpen: () -> String?,
        allowAutoOpen: Boolean,
        cancelled: () -> Boolean,
        manualFallback: CarHotspotSettings? = null,
    ): CarHotspotPreparation {
        val started = SystemClock.elapsedRealtime()
        val key = HotspotCacheKey(preferredBand, allowAutoOpen, HostHotspotCache.manualFingerprint(manualFallback))
        val quickActive = quickApActive()
        when (val lookup = cache.lookup(key, quickActive, started)) {
            is HotspotCacheLookup.Hit -> {
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                val summary = describePreparation(lookup.preparation)
                val cacheSignature = "$summary|quick=$quickActive|autoCfg=${lookup.autoConfigured}"
                if (lastCacheHitLog != cacheSignature) {
                    lastCacheHitLog = cacheSignature
                    Log.i(
                        TAG,
                        "设备热点探测：命中预探测缓存（缓存龄 ${lookup.ageMillis} ms，耗时 $elapsed ms，$summary），直接使用不等待重探",
                    )
                }
                return if (cancelled()) CarHotspotPreparation.Blocked("已取消热点准备") else lookup.preparation
            }
            is HotspotCacheLookup.Miss -> {
                lastCacheHitLog = null
                Log.i(TAG, "设备热点探测：未命中缓存（${lookup.reason.label}），触发七路重探")
                return probeAndCache(
                    trigger = "接入重探",
                    preferredBand = preferredBand,
                    canOpen = canOpen,
                    allowAutoOpen = allowAutoOpen,
                    cancelled = cancelled,
                    manualFallback = manualFallback,
                )
            }
        }
    }

    private fun probeAndCache(
        trigger: String,
        preferredBand: WifiBand,
        canOpen: () -> String?,
        allowAutoOpen: Boolean,
        cancelled: () -> Boolean,
        manualFallback: CarHotspotSettings?,
    ): CarHotspotPreparation {
        val started = SystemClock.elapsedRealtime()
        val readings = readAll()
        val decision = HostHotspotPolicy.decide(readings, preferredBand)
        val notes = readings.map { it.toString() }.toMutableList()
        notes += summarize(readings)
        var autoConfigured = false
        val result = when (decision) {
            is HostHotspotDecision.Reuse -> {
                val why = if (decision.votes > 1) "多路一致" else "单路合法配置"
                notes += "结论=复用系统热点（$why，${decision.votes} 票，SSID=${HostHotspotPolicy.displayName(decision.settings.networkName)}，" +
                    "热点${if (decision.active) "已开启，直接沿用不重复开关" else "未开启"}）" +
                    if (decision.settings.networkName == "AndroidAP") "，默认名称有合法密码，作为已保存配置处理" else ""
                when {
                    cancelled() -> CarHotspotPreparation.Blocked("已取消热点准备")
                    !decision.active && !allowAutoOpen ->
                        CarHotspotPreparation.Blocked("已验证系统热点配置，请先打开热点，或启用「自动打开车机热点」")
                    else -> CarHotspotPreparation.Ready(decision.settings, decision.active)
                }
            }
            is HostHotspotDecision.Blocked -> {
                val fallback = HostHotspotPolicy.fallbackToManual(decision, manualFallback)
                if (fallback != null && !cancelled()) {
                    val active = readings.any { it.active == true }
                    notes += "结论=系统探测受限，保留系统配置不覆盖；回退使用设置页手动填写配置（SSID=${HostHotspotPolicy.displayName(fallback.networkName)}）"
                    CarHotspotPreparation.Ready(fallback, alreadyOn = active, strictOpen = false)
                } else {
                    notes += "结论=不确定，保留系统配置；${decision.reason}"
                    CarHotspotPreparation.Blocked(decision.reason)
                }
            }
            is HostHotspotDecision.Configure -> {
                notes += "结论=确认没有保存配置且热点已关闭，可以自动设置"
                val blocked = when {
                    !allowAutoOpen -> "请启用「自动打开车机热点」并授权，或先在系统设置中配置热点"
                    cancelled() -> "已取消热点准备"
                    else -> canOpen()
                }
                if (blocked != null || cancelled()) {
                    notes += "自动设置未执行：${blocked ?: "已取消热点准备"}"
                    CarHotspotPreparation.Blocked(blocked ?: "已取消热点准备")
                } else {
                    val readback = adb.configure()
                    notes += readback.toString()
                    val after = readAll()
                    notes += after.map { "回读 $it" }
                    notes += "回读 ${summarize(after)}"
                    // 只认写入命令自己返回的回读以及独立复查，避免把拒绝写入误报为成功。
                    val written = HostHotspotPolicy.verify(listOf(readback), decision.settings)
                    val verified = HostHotspotPolicy.verify(after, decision.settings)
                    if (written != null && verified != null && !cancelled()) {
                        autoConfigured = true
                        notes += "自动设置回读通过：SSID=CarO，已设置默认密码"
                        CarHotspotPreparation.Ready(verified.settings, verified.active, strictOpen = true)
                    } else {
                        notes += "自动设置回读未通过或已取消，不发布连接信息"
                        CarHotspotPreparation.Blocked("系统热点写入未通过回读验证，请检查系统热点设置")
                    }
                }
            }
        }
        if (result is CarHotspotPreparation.Blocked) notes += "本次未准备热点：${result.reason}"
        val finishedAt = SystemClock.elapsedRealtime()
        val elapsed = (finishedAt - started).coerceAtLeast(0L)
        if (!cancelled()) {
            val key = HotspotCacheKey(preferredBand, allowAutoOpen, HostHotspotCache.manualFingerprint(manualFallback))
            val apSnapshot = quickApActive() ?: readings.firstOrNull { it.authoritativeState }?.active
            cache.store(key, result, apSnapshot, autoConfigured, finishedAt)
            lastCacheHitLog = null
        }
        if (lastReport != notes) {
            lastReport = notes.toList()
            notes.forEach { Log.i(TAG, "设备热点探测：$it") }
            Log.i(TAG, "设备热点探测：$trigger 完成（${describePreparation(result)}），耗时 $elapsed ms")
        } else {
            Log.i(TAG, "设备热点探测：$trigger 证据未变化（${describePreparation(result)}），耗时 $elapsed ms")
        }
        return result
    }

    /** 接入瞬间的本地轻量 AP 状态快查（仅本地反射与网卡，绝不走 ADB，耗时毫秒级）。 */
    private fun quickApActive(): Boolean? {
        val wifi = app.getSystemService(WifiManager::class.java)
        val fromWifi = wifi?.let { runCatching { SystemHotspotConfig.active(it) }.getOrNull() }
        if (fromWifi != null) return fromWifi
        val apIfaceUp = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { iface ->
                looksLikeAp(iface.name) && iface.isUp &&
                    iface.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
            }
        }.getOrDefault(false)
        return if (apIfaceUp) true else null
    }

    private fun describePreparation(preparation: CarHotspotPreparation): String = when (preparation) {
        is CarHotspotPreparation.Ready ->
            "就绪（SSID=${HostHotspotPolicy.displayName(preparation.settings.networkName)}，频段=${preparation.settings.band.label}，" +
                "已开启=${preparation.alreadyOn}，严格开启=${preparation.strictOpen}）"
        is CarHotspotPreparation.Blocked -> "中止（${preparation.reason}）"
    }

    private fun readAll(): List<HotspotReading> = buildList {
        val wifi = app.getSystemService(WifiManager::class.java)
        add(tryRead(1, "WifiManager 系统热点配置") {
            if (wifi == null) return@tryRead unsupported(1, "WifiManager 系统热点配置")
            val saved = SystemHotspotConfig.read(wifi)
            if (saved == null) HotspotReading(1, "WifiManager 系统热点配置", HotspotReadStatus.EMPTY)
            else HotspotReading(1, "WifiManager 系统热点配置", HotspotReadStatus.FOUND,
                saved.ssid, saved.passphrase, saved.secured, saved.band, trustedPassword = true)
        })
        add(tryRead(1, "WifiManager 热点状态") {
            val active = wifi?.let(SystemHotspotConfig::active)
            HotspotReading(1, "WifiManager 热点状态", if (active == null) HotspotReadStatus.EMPTY else HotspotReadStatus.FOUND,
                active = active, authoritativeState = true)
        })
        add(tryRead(2, "ConnectivityManager 共享接口") {
            val manager = app.getSystemService(ConnectivityManager::class.java)
                ?: return@tryRead unsupported(2, "ConnectivityManager 共享接口")
            val values = manager.javaClass.getMethod("getTetheredIfaces").invoke(manager) as? Array<*>
            val ap = values.orEmpty().filterIsInstance<String>().any(::looksLikeAp)
            HotspotReading(2, "ConnectivityManager 共享接口", if (ap) HotspotReadStatus.FOUND else HotspotReadStatus.EMPTY,
                active = true.takeIf { ap }, detail = "共享接口仅作状态旁证，接口不提供热点密码")
        })
        for ((scope, lookup) in listOf<Pair<String, (String) -> String?>>(
            "Global" to { Settings.Global.getString(app.contentResolver, it) },
            "Secure" to { Settings.Secure.getString(app.contentResolver, it) },
        )) {
            for (key in listOf("soft_ap_ssid", "wifi_ap_ssid", "tether_ssid")) {
                val source = "Settings.$scope $key"
                add(tryRead(3, source) { nameReading(3, source, lookup(key)) })
            }
            val source = "Settings.$scope wifi_ap_enabled"
            add(tryRead(3, source) {
                val value = lookup("wifi_ap_enabled")
                // 厂商键没有统一时效，不用它证明热点已经关闭或配置为空。
                HotspotReading(3, source, if (value in listOf("0", "1")) HotspotReadStatus.FOUND else HotspotReadStatus.EMPTY,
                    active = true.takeIf { value == "1" }, detail = "厂商状态旁证")
            })
        }
        for (key in listOf("persist.vendor.wifi.softap.ssid", "persist.sys.wifi.ap.ssid",
            "persist.wifi.softap.ssid", "persist.xgimi.hotspot.ssid", "persist.vendor.hotspot.ssid")
        ) {
            add(tryRead(4, "getprop $key") { nameReading(4, "getprop $key", property(key)) })
        }
        for (path in listOf("/data/misc/wifi/SoftAp.conf", "/data/misc/apexdata/com.android.wifi/SoftAp.conf",
            "/data/misc/wifi/hostapd.conf", "/data/vendor/wifi/hostapd/hostapd.conf")
        ) {
            add(tryRead(5, path) { readConfigFile(path) })
        }
        addAll(adb.read())
        add(tryRead(7, "AP 网卡 IPv4") {
            val ap = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { iface ->
                looksLikeAp(iface.name) && iface.isUp &&
                    iface.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
            }
            HotspotReading(7, "AP 网卡 IPv4", if (ap) HotspotReadStatus.FOUND else HotspotReadStatus.EMPTY,
                active = true.takeIf { ap }, detail = "仅检查 AP 命名接口及私网地址，客户端数不可用")
        })
    }

    private fun nameReading(route: Int, source: String, name: String?) = HotspotReading(
        route, source, if (name.isNullOrBlank()) HotspotReadStatus.EMPTY else HotspotReadStatus.FOUND, ssid = name,
    )

    private fun looksLikeAp(name: String): Boolean =
        name.matches(Regex("(?:ap|softap|swlan)\\d+")) // wlan1 也可能是客户端，不凭名称把它认作热点。

    @android.annotation.SuppressLint("PrivateApi")
    private fun property(key: String): String? = Class.forName("android.os.SystemProperties")
        .getMethod("get", String::class.java).invoke(null, key) as? String

    private fun readConfigFile(path: String): HotspotReading {
        val file = File(path)
        // 用实际打开结果区分读权限和文件不存在；不执行 su，不扫整个配置目录。
        val content = file.inputStream().buffered().use { input -> input.readBytesBounded() }
        if (content.any { it == 0.toByte() }) return unsupported(5, path)
        val entries = content.toString(Charsets.UTF_8).lineSequence().map(String::trim).toList()
        val ssid = entries.firstOrNull { it.startsWith("ssid=") }?.substringAfter('=')
        val password = entries.firstOrNull { it.startsWith("wpa_passphrase=") }?.substringAfter('=')
        if (ssid == null && password == null) return HotspotReading(5, path, HotspotReadStatus.EMPTY)
        // hostapd 文件可能是遗留副本，只作为 SSID 和安全状态旁证。
        return HotspotReading(5, path, HotspotReadStatus.FOUND, ssid, secured = true.takeIf { password != null },
            detail = "文件副本不单独作为复用凭据")
    }

    private fun java.io.InputStream.readBytesBounded(): ByteArray {
        val data = ByteArray(32 * 1024)
        var size = 0
        while (size < data.size) {
            val count = read(data, size, data.size - size)
            if (count < 0) return data.copyOf(size)
            if (count == 0) break
            size += count
        }
        throw java.io.IOException("配置文件过大")
    }

    private fun unsupported(route: Int, source: String) = HotspotReading(route, source, HotspotReadStatus.UNSUPPORTED)

    private inline fun tryRead(route: Int, source: String, read: () -> HotspotReading): HotspotReading = try {
        read()
    } catch (error: Exception) {
        val cause = (error as? InvocationTargetException)?.targetException ?: error
        val status = when (cause) {
            is SecurityException -> HotspotReadStatus.DENIED
            is FileNotFoundException -> if (cause.message.orEmpty().contains("EACCES")) HotspotReadStatus.DENIED else HotspotReadStatus.EMPTY
            is NoSuchMethodException, is ClassNotFoundException -> HotspotReadStatus.UNSUPPORTED
            else -> HotspotReadStatus.FAILED
        }
        HotspotReading(route, source, status)
    } catch (_: LinkageError) {
        unsupported(route, source)
    }

    private fun summarize(readings: List<HotspotReading>): String {
        val candidates = readings.filter { it.ssid?.let(HostHotspotPolicy::validSsid) == true }.groupBy { it.ssid.orEmpty() }
        val votes = candidates.entries.joinToString("；") { (ssid, group) ->
            "${HostHotspotPolicy.displayName(ssid)} ${group.map { it.route }.distinct().size} 票" +
                "［${group.joinToString("、") { "第${it.route}路 ${it.source}" }}］"
        }
        val excluded = readings.filter { it.ssid?.let { name -> !HostHotspotPolicy.validSsid(name) } == true }
            .joinToString("、") { it.source }
        return "交叉验证：候选=${votes.ifBlank { "无" }}；占位或无效名称=${excluded.ifBlank { "无" }}"
    }

    private companion object {
        const val TAG = "CarO-HostHotspot"
    }
}

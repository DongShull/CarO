package io.github.dongshull.caro.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import io.github.dongshull.caro.diagnostics.RetryCounter
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.wifi.CarHotspotPreparation
import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.MacText
import io.github.dongshull.caro.platform.wifi.WifiBand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 给设置页展示的热点预探测摘要（不含明文密码）。 */
internal data class HotspotProbeUiNotice(
    val state: HostHotspotState,
    val message: String,
    val warn: Boolean,
)

/**
 * 宿主机系统热点七路探测、四态决策、缓存与写后回读校验器：
 * - 七路探测严格对齐设计：
 *   1. WifiManager 反射 getWifiApConfiguration；
 *   2. WifiManager 反射 getWifiApState/isWifiApEnabled + ConnectivityManager 共享接口；
 *   3. Settings.Global（兼容 Secure）soft_ap_ssid / soft_ap_passphrase / wifi_ap_* 键；
 *   4. Android 11+ SoftApConfiguration；
 *   5. 特权 ADB dumpsys wifi / IWifiManager；
 *   6. 特权 ADB cmd wifi；
 *   7. 网络接口 ap0/softap/swlan/wlan1 + IPv4 旁证。
 * - 单路超时 300ms、总预算 2s，超时路记「超时」绝不拖死整体；
 * - 写入失败走统一 [RetryCounter] 退避与上限熔断，写后必须独立回读 SSID+密码一致才算成功，失败如实报错并提示手动设置。
 */
internal class HostHotspotProvisioner(private val app: Context) {
    private val adb = HostHotspotAdb(app)
    private val cache = HostHotspotCache()
    private val writeRetryCounter = RetryCounter(
        name = "热点自动配置",
        maxRetries = WRITE_MAX_RETRIES,
        baseDelayMillis = WRITE_RETRY_BASE_MS,
        maxDelayMillis = WRITE_RETRY_MAX_MS,
    )
    private val mutableUiNotice = MutableStateFlow<HotspotProbeUiNotice?>(null)
    val uiNotice: StateFlow<HotspotProbeUiNotice?> = mutableUiNotice.asStateFlow()

    private var lastReport: List<String>? = null
    private var lastCacheHitLog: String? = null

    /** 启动后台预探测：提前跑完七路探测与四态决策并缓存，不阻塞冷启动首帧。 */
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

    /** 设置页修改热点相关选项或系统 WiFi/AP 状态变化时主动失效缓存。 */
    @Synchronized
    fun invalidate(reason: String) {
        if (cache.invalidate(HotspotCacheInvalidation.MANUAL_INVALIDATED)) {
            lastCacheHitLog = null
            Log.i(TAG, "设备热点探测：缓存已主动失效（$reason）")
        }
    }

    /** 手动重试或切回后重置写入重试熔断。 */
    @Synchronized
    fun resetWriteRetries() {
        writeRetryCounter.reset()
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
        val readings = readAll(deadlineMillis = started + TOTAL_PROBE_TIMEOUT_MS)
        val decision = HostHotspotPolicy.decide(readings, preferredBand)
        val notes = readings.map { it.toString() }.toMutableList()
        notes += summarize(readings, decision.state)
        var autoConfigured = false
        val result = when (decision) {
            is HostHotspotDecision.Reuse -> {
                val why = if (decision.votes > 1) "多路一致" else "单路权威配置"
                val isAlreadyCarO = decision.settings.networkName == HostHotspotPolicy.DEFAULT_SSID &&
                    decision.settings.passphrase == HostHotspotPolicy.DEFAULT_PASSWORD
                notes += "决策=复用系统已有热点（状态=${decision.state.label}，$why，${decision.votes} 票，" +
                    "${HostHotspotPolicy.formatCredentials(decision.settings, openNetwork = decision.openNetwork)}，" +
                    "热点${if (decision.active) "已开启，直接沿用不重复开关" else "未开启"}" +
                    (if (isAlreadyCarO) "，已是 CarO 默认配置直接幂等复用" else "") + "）"
                mutableUiNotice.value = HotspotProbeUiNotice(
                    state = HostHotspotState.REUSABLE,
                    message = "已探测到可复用系统热点：${HostHotspotPolicy.displayName(decision.settings.networkName)}（不改写原配置）",
                    warn = false,
                )
                when {
                    cancelled() -> CarHotspotPreparation.Blocked("已取消热点准备")
                    !decision.active && !allowAutoOpen ->
                        CarHotspotPreparation.Blocked("已验证系统热点配置，请先在系统设置中打开热点，或启用「自动打开车机热点」")
                    else -> CarHotspotPreparation.Ready(decision.settings, decision.active)
                }
            }
            is HostHotspotDecision.Blocked -> {
                val fallback = HostHotspotPolicy.fallbackToManual(decision, manualFallback)
                mutableUiNotice.value = HotspotProbeUiNotice(
                    state = decision.state,
                    message = decision.reason,
                    warn = true,
                )
                if (fallback != null && !cancelled()) {
                    val active = readings.any { it.active == true }
                    notes += "决策=不覆盖系统配置（状态=${decision.state.label}，${decision.reason}）；" +
                        "回退使用设置页手动填写配置（${HostHotspotPolicy.formatCredentials(fallback)}）"
                    CarHotspotPreparation.Ready(fallback, alreadyOn = active, strictOpen = false)
                } else {
                    notes += "决策=不动系统配置，提示手动设置（状态=${decision.state.label}，理由=${decision.reason}）"
                    CarHotspotPreparation.Blocked(decision.reason)
                }
            }
            is HostHotspotDecision.Configure -> {
                notes += "决策=确证无配置且无 AP 运行，尝试自动设置热点（目标 ${HostHotspotPolicy.formatCredentials(decision.settings)}）"
                val nowMs = SystemClock.elapsedRealtime()
                val writeGate = writeRetryCounter.canAttempt(nowMs)
                val blocked = when {
                    !allowAutoOpen -> "系统热点无配置；请启用「自动打开车机热点」并授权，或到系统设置手动配置并开启热点"
                    cancelled() -> "已取消热点准备"
                    writeGate is RetryCounter.Gate.Exhausted ->
                        "自动设置热点连续失败已达上限（${writeGate.failures} 次），请到系统设置手动设置并开启热点"
                    writeGate is RetryCounter.Gate.Backoff ->
                        "自动设置热点退避中（剩余 ${writeGate.remainingMillis}ms），请稍后重试或手动设置热点"
                    else -> canOpen()
                }
                if (blocked != null || cancelled()) {
                    notes += "自动设置未执行：${blocked ?: "已取消热点准备"}"
                    mutableUiNotice.value = HotspotProbeUiNotice(
                        state = HostHotspotState.CONFIRMED_ABSENT,
                        message = blocked ?: "已取消热点准备",
                        warn = true,
                    )
                    CarHotspotPreparation.Blocked(blocked ?: "已取消热点准备")
                } else {
                    val writeAttempt = writeDefaultConfig()
                    notes += writeAttempt.note
                    if (!writeAttempt.succeeded) {
                        val retryDecision = writeRetryCounter.onFailure(
                            reason = writeAttempt.reason,
                            nowMillis = SystemClock.elapsedRealtime(),
                            retryable = writeAttempt.retryable,
                        )
                        notes += describeRetry(retryDecision)
                        val manualMsg = "自动设置系统热点失败（${writeAttempt.reason}），请到系统设置手动配置并开启热点"
                        mutableUiNotice.value = HotspotProbeUiNotice(HostHotspotState.CONFIRMED_ABSENT, manualMsg, warn = true)
                        CarHotspotPreparation.Blocked(manualMsg)
                    } else {
                        val after = readAll(deadlineMillis = SystemClock.elapsedRealtime() + TOTAL_PROBE_TIMEOUT_MS)
                        notes += after.map { "回读 $it" }
                        notes += "回读 ${summarize(after, HostHotspotPolicy.decide(after, preferredBand).state)}"
                        val verified = HostHotspotPolicy.verify(after, decision.settings)
                        val adbOk = writeAttempt.readback == null ||
                            HostHotspotPolicy.verify(listOf(writeAttempt.readback), decision.settings) != null
                        if (adbOk && verified != null && !cancelled()) {
                            autoConfigured = true
                            val cleared = writeRetryCounter.onSuccess()
                            notes += "自动设置回读校验通过：${HostHotspotPolicy.formatCredentials(verified.settings)}" +
                                (if (cleared > 0) "（历史写入失败计数 $cleared 已清零）" else "")
                            mutableUiNotice.value = HotspotProbeUiNotice(
                                state = HostHotspotState.REUSABLE,
                                message = "已自动配置系统热点：CarO（回读校验通过）",
                                warn = false,
                            )
                            CarHotspotPreparation.Ready(verified.settings, verified.active, strictOpen = true)
                        } else {
                            val retryDecision = writeRetryCounter.onFailure(
                                reason = "回读未匹配 CarO 配置",
                                nowMillis = SystemClock.elapsedRealtime(),
                                retryable = true,
                            )
                            notes += "自动设置回读校验失败（目标 ${HostHotspotPolicy.formatCredentials(decision.settings)}），绝不假装成功；${describeRetry(retryDecision)}"
                            val manualMsg = "系统热点写入未通过回读验证，请到系统设置手动配置并开启热点（或在此手动填写）"
                            mutableUiNotice.value = HotspotProbeUiNotice(HostHotspotState.UNKNOWN_OR_CONFLICT, manualMsg, warn = true)
                            CarHotspotPreparation.Blocked(manualMsg)
                        }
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
            Log.i(TAG, "设备热点探测：$trigger 完成（状态=${decision.state.label}，${describePreparation(result)}），耗时 $elapsed ms")
        } else {
            Log.i(TAG, "设备热点探测：$trigger 证据未变化（状态=${decision.state.label}，${describePreparation(result)}），耗时 $elapsed ms")
        }
        return result
    }

    private data class WriteAttempt(
        val succeeded: Boolean,
        val retryable: Boolean,
        val reason: String,
        val note: String,
        val readback: HotspotReading? = null,
    )

    /** 写入走当时可用的最高权限路：先试已授权 ADB（shell UID 2000），不可用时试 app 侧 WifiManager 反射。 */
    private fun writeDefaultConfig(): WriteAttempt {
        val adbReadback = adb.configure()
        if (adbReadback.status == HotspotReadStatus.FOUND) {
            return WriteAttempt(true, retryable = true, reason = "ok", note = "写入路[ADB shell]：$adbReadback", readback = adbReadback)
        }
        // ADB 不可用或未授权时尝试应用内 WifiManager 反射写入（仅系统/特权 ROM 可成功，无权限立即报 DENIED 不假装成功）。
        val wifi = app.getSystemService(WifiManager::class.java)
        if (wifi != null) {
            try {
                val ok = SystemHotspotConfig.writeDefaultIfAbsent(wifi)
                if (ok) {
                    return WriteAttempt(true, retryable = true, reason = "ok", note = "写入路[WifiManager 反射]：返回成功，待独立回读验证")
                }
            } catch (e: Exception) {
                val cause = (e as? InvocationTargetException)?.targetException ?: e
                if (cause is SecurityException) {
                    return WriteAttempt(
                        succeeded = false,
                        retryable = false,
                        reason = "无系统热点写入权限（ADB=${adbReadback.status.label}，WifiManager=无权限）",
                        note = "写入路[ADB=${adbReadback.status.label}，WifiManager=无权限]：无写入权限，改提示手动设置",
                    )
                }
            }
        }
        val nonRetryable = adbReadback.status in setOf(
            HotspotReadStatus.DENIED,
            HotspotReadStatus.UNSUPPORTED,
            HotspotReadStatus.SKIPPED,
        )
        return WriteAttempt(
            succeeded = false,
            retryable = !nonRetryable,
            reason = "ADB=${adbReadback.status.label}",
            note = "写入路[ADB]：$adbReadback；应用侧 WifiManager 不可写",
        )
    }

    /** 七路独立探测：每路单次超时 300ms、总预算 2s，超时路记「超时」不拖垮其他路。 */
    private fun readAll(deadlineMillis: Long): List<HotspotReading> = buildList {
        val wifi = app.getSystemService(WifiManager::class.java)

        // 第 1 路：WifiManager 反射 getWifiApConfiguration
        add(readRouteBounded(1, "WifiManager.getWifiApConfiguration", deadlineMillis) {
            if (wifi == null) return@readRouteBounded unsupported(1, "WifiManager.getWifiApConfiguration")
            val saved = SystemHotspotConfig.readLegacyWifiApConfiguration(wifi)
            if (saved == null) {
                HotspotReading(
                    1, "WifiManager.getWifiApConfiguration", HotspotReadStatus.EMPTY,
                    confirmsAbsent = true, detail = "返回空配置",
                )
            } else {
                HotspotReading(
                    route = 1,
                    source = "WifiManager.getWifiApConfiguration",
                    status = HotspotReadStatus.FOUND,
                    ssid = saved.ssid,
                    password = saved.passphrase,
                    secured = saved.secured,
                    band = saved.band,
                    trustedPassword = true,
                    securityType = saved.securityType,
                    bssid = saved.bssid,
                    channel = saved.channel,
                )
            }
        })

        // 第 2 路：WifiManager getWifiApState/isWifiApEnabled + ConnectivityManager 共享接口
        add(readRouteBounded(2, "WifiManager 热点状态", deadlineMillis) {
            if (wifi == null) return@readRouteBounded unsupported(2, "WifiManager 热点状态")
            val active = SystemHotspotConfig.active(wifi)
            HotspotReading(
                2, "WifiManager 热点状态",
                if (active == null) HotspotReadStatus.EMPTY else HotspotReadStatus.FOUND,
                active = active, authoritativeState = true,
            )
        })
        add(readRouteBounded(2, "ConnectivityManager 共享接口", deadlineMillis) {
            val manager = app.getSystemService(ConnectivityManager::class.java)
                ?: return@readRouteBounded unsupported(2, "ConnectivityManager 共享接口")
            val values = manager.javaClass.getMethod("getTetheredIfaces").invoke(manager) as? Array<*>
            val apIfaces = values.orEmpty().filterIsInstance<String>().filter(::looksLikeAp)
            val ap = apIfaces.isNotEmpty()
            HotspotReading(
                route = 2,
                source = "ConnectivityManager 共享接口",
                status = if (ap) HotspotReadStatus.FOUND else HotspotReadStatus.EMPTY,
                active = true.takeIf { ap },
                interfaceName = apIfaces.firstOrNull(),
                detail = "共享接口状态旁证",
            )
        })

        // 第 3 路：Settings.Global（兼容 Secure）soft_ap_ssid / soft_ap_passphrase / wifi_ap_*
        addAll(readSettingsRoute(deadlineMillis))

        // 第 4 路：Android 11+ SoftApConfiguration
        add(readRouteBounded(4, "SoftApConfiguration(Android 11+)", deadlineMillis) {
            if (wifi == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                return@readRouteBounded unsupported(4, "SoftApConfiguration(Android 11+)")
            }
            val saved = SystemHotspotConfig.readModernSoftApConfiguration(wifi)
            if (saved == null) {
                HotspotReading(
                    4, "SoftApConfiguration(Android 11+)", HotspotReadStatus.EMPTY,
                    confirmsAbsent = true, detail = "返回空配置",
                )
            } else {
                HotspotReading(
                    route = 4,
                    source = "SoftApConfiguration(Android 11+)",
                    status = HotspotReadStatus.FOUND,
                    ssid = saved.ssid,
                    password = saved.passphrase,
                    secured = saved.secured,
                    band = saved.band,
                    trustedPassword = true,
                    securityType = saved.securityType,
                    bssid = saved.bssid,
                    channel = saved.channel,
                )
            }
        })

        // 第 5 路（ADB dumpsys wifi / IWifiManager）与 第 6 路（ADB cmd wifi）
        val remainingForAdb = (deadlineMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        if (remainingForAdb < 50L) {
            add(HotspotReading(5, "ADB dumpsys wifi", HotspotReadStatus.TIMEOUT, detail = "总探测时限已到"))
            add(HotspotReading(6, "ADB cmd wifi", HotspotReadStatus.TIMEOUT, detail = "总探测时限已到"))
        } else {
            val adbBudget = remainingForAdb.coerceAtMost(ADB_ROUTE_TIMEOUT_MS)
            val adbReadings = runBounded(adbBudget) { adb.read() }
            if (adbReadings != null) {
                addAll(adbReadings)
            } else {
                add(HotspotReading(5, "ADB dumpsys wifi", HotspotReadStatus.TIMEOUT, detail = "超过 ${adbBudget}ms 超时"))
                add(HotspotReading(6, "ADB cmd wifi", HotspotReadStatus.TIMEOUT, detail = "超过 ${adbBudget}ms 超时"))
            }
        }

        // 第 7 路：网络接口 ap0/softap/swlan/wlan1 + IPv4 旁证
        add(readRouteBounded(7, "AP 网卡与 IPv4", deadlineMillis) {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val matched = ifaces.firstOrNull { iface ->
                looksLikeAp(iface.name) && iface.isUp &&
                    iface.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
            }
            if (matched != null) {
                val addrs = matched.inetAddresses.toList()
                val ipv4 = addrs.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
                val hwMac = runCatching { MacText.of(matched.hardwareAddress) }.getOrNull()
                val linkLocalMac = addrs.firstNotNullOfOrNull { addr ->
                    (addr as? Inet6Address)?.address?.let(MacText::fromLinkLocal)
                }
                val bssid = (hwMac ?: linkLocalMac)?.uppercase(Locale.ROOT)
                HotspotReading(
                    route = 7,
                    source = "AP 网卡与 IPv4",
                    status = HotspotReadStatus.FOUND,
                    active = true,
                    bssid = bssid,
                    ipAddress = ipv4,
                    interfaceName = matched.name,
                    detail = "活跃 AP 网卡运行态旁证",
                )
            } else {
                HotspotReading(
                    7, "AP 网卡与 IPv4", HotspotReadStatus.EMPTY,
                    confirmsAbsent = false, detail = "未发现活跃 AP 网卡（仅运行态旁证）",
                )
            }
        })
    }

    private fun readSettingsRoute(deadlineMillis: Long): List<HotspotReading> {
        val out = mutableListOf<HotspotReading>()
        val result = runBounded(remainingBudget(deadlineMillis)) {
            var anyReadOk = false
            var foundSsid: String? = null
            var foundPass: String? = null
            var enabledFlag: String? = null
            var hitKey: String? = null

            val ssidKeys = listOf("soft_ap_ssid", "wifi_ap_ssid", "tether_ssid")
            val passKeys = listOf("soft_ap_passphrase", "wifi_ap_passphrase", "wifi_ap_passwd")

            for ((scope, lookup) in listOf<Pair<String, (String) -> String?>>(
                "Global" to { Settings.Global.getString(app.contentResolver, it) },
                "Secure" to { Settings.Secure.getString(app.contentResolver, it) },
            )) {
                for (key in ssidKeys) {
                    runCatching { lookup(key) }.onSuccess { value ->
                        anyReadOk = true
                        if (foundSsid == null && !value.isNullOrBlank()) {
                            foundSsid = value.trim()
                            hitKey = "Settings.$scope $key"
                        }
                    }
                }
                for (key in passKeys) {
                    runCatching { lookup(key) }.onSuccess { value ->
                        anyReadOk = true
                        if (foundPass == null && !value.isNullOrBlank()) {
                            foundPass = value
                        }
                    }
                }
                if (enabledFlag == null) {
                    runCatching { lookup("wifi_ap_enabled") }.onSuccess { value ->
                        anyReadOk = true
                        if (value in listOf("0", "1")) enabledFlag = value
                    }
                }
            }

            if (foundSsid != null || foundPass != null) {
                HotspotReading(
                    route = 3,
                    source = hitKey ?: "Settings.Global/Secure",
                    status = HotspotReadStatus.FOUND,
                    ssid = foundSsid,
                    password = foundPass,
                    secured = if (foundPass != null) true else null,
                    active = true.takeIf { enabledFlag == "1" },
                    trustedPassword = false,
                    detail = "Settings 键值（不单独作为密码权威来源）",
                )
            } else if (anyReadOk) {
                HotspotReading(
                    route = 3,
                    source = "Settings.Global/Secure soft_ap_*/wifi_ap_*",
                    status = HotspotReadStatus.EMPTY,
                    active = true.takeIf { enabledFlag == "1" },
                    confirmsAbsent = enabledFlag != "1",
                    detail = "热点相关 Settings 键均为空",
                )
            } else {
                HotspotReading(3, "Settings.Global/Secure", HotspotReadStatus.DENIED)
            }
        }
        out += result ?: HotspotReading(3, "Settings.Global/Secure", HotspotReadStatus.TIMEOUT, detail = "单路超过 ${ROUTE_TIMEOUT_MS}ms")
        return out
    }

    private fun remainingBudget(deadlineMillis: Long): Long =
        (deadlineMillis - SystemClock.elapsedRealtime()).coerceIn(0L, ROUTE_TIMEOUT_MS)

    private fun readRouteBounded(
        route: Int,
        source: String,
        deadlineMillis: Long,
        read: () -> HotspotReading,
    ): HotspotReading {
        val budget = remainingBudget(deadlineMillis)
        if (budget <= 0L) {
            return HotspotReading(route, source, HotspotReadStatus.TIMEOUT, detail = "总探测超时")
        }
        return runBounded(budget) { tryRead(route, source, read) }
            ?: HotspotReading(route, source, HotspotReadStatus.TIMEOUT, detail = "单路超过 ${budget}ms")
    }

    private fun <T> runBounded(timeoutMs: Long, task: () -> T): T? {
        if (timeoutMs <= 0L) return null
        val future = probeExecutor.submit(Callable { task() })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: Exception) {
            null
        }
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

    private fun describePreparation(preparation: CarHotspotPreparation): String =
        HostHotspotPolicy.formatPreparationSummary(preparation)

    private fun describeRetry(decision: RetryCounter.Decision): String = when (decision) {
        is RetryCounter.Decision.Retry -> decision.describe()
        is RetryCounter.Decision.Exhausted -> decision.describe()
    }

    private fun looksLikeAp(name: String): Boolean =
        name.matches(Regex("(?:ap|softap|swlan)\\d+")) // wlan1 也可能是客户端，不凭名称直接认定。

    private fun unsupported(route: Int, source: String) = HotspotReading(route, source, HotspotReadStatus.UNSUPPORTED)

    private inline fun tryRead(route: Int, source: String, read: () -> HotspotReading): HotspotReading = try {
        read()
    } catch (error: Exception) {
        val cause = (error as? InvocationTargetException)?.targetException ?: error
        val status = when (cause) {
            is SecurityException -> HotspotReadStatus.DENIED
            is SocketTimeoutException -> HotspotReadStatus.TIMEOUT
            is FileNotFoundException -> if (cause.message.orEmpty().contains("EACCES")) HotspotReadStatus.DENIED else HotspotReadStatus.EMPTY
            is NoSuchMethodException, is ClassNotFoundException -> HotspotReadStatus.UNSUPPORTED
            else -> HotspotReadStatus.FAILED
        }
        HotspotReading(route, source, status)
    } catch (_: LinkageError) {
        unsupported(route, source)
    }

    private fun summarize(readings: List<HotspotReading>, state: HostHotspotState): String {
        val candidates = readings.filter { it.ssid?.let(HostHotspotPolicy::validSsid) == true }.groupBy { it.ssid.orEmpty() }
        val votes = candidates.entries.joinToString("；") { (ssid, group) ->
            "SSID=${HostHotspotPolicy.formatLogValue(ssid)} ${group.map { it.route }.distinct().size} 票" +
                "［${group.joinToString("、") { "第${it.route}路 ${it.source}" }}］"
        }
        val excluded = readings.filter { it.ssid?.let { name -> !HostHotspotPolicy.validSsid(name) } == true }
            .joinToString("、") { it.source }
        val absent = readings.filter { it.confirmsAbsent }.map { "第${it.route}路" }.distinct().joinToString("、")
        return "四态判定=${state.label}；候选=${votes.ifBlank { "无" }}；空配置证据=${absent.ifBlank { "无" }}；无效名称=${excluded.ifBlank { "无" }}"
    }

    private companion object {
        const val TAG = "CarO-HostHotspot"
        const val ROUTE_TIMEOUT_MS = 300L
        const val ADB_ROUTE_TIMEOUT_MS = 1_200L
        const val TOTAL_PROBE_TIMEOUT_MS = 2_000L
        const val WRITE_MAX_RETRIES = 2
        const val WRITE_RETRY_BASE_MS = 3_000L
        const val WRITE_RETRY_MAX_MS = 10_000L

        val probeExecutor = Executors.newCachedThreadPool { r ->
            Thread(r, "CarO-HotspotRouteProbe").apply { isDaemon = true }
        }
    }
}

package io.github.dongshull.caro.connection

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import io.github.dongshull.caro.core.common.adb.AdbClient
import io.github.dongshull.caro.core.common.identity.BluetoothAddress
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.wifi.LocalAdbRunner
import java.io.BufferedInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * WiFi MAC 多路探测（与蓝牙 MAC 同一套思路，但不做本地管理位降档）：
 * - T0（100 分）：厂商/系统属性真值；
 * - T0'（100 分）：已授权本机 ADB 特权通道；
 * - T1（60 分）：WifiInfo、NetworkInterface、sysfs 等运行时/内核来源。
 *
 * 占位 02:00:00:00:00:00、全 0、全 F、组播地址一律排除；单路合法真值即可采用，多路一致时加权更高。
 * 诊断日志保留完整 MAC，脱敏由诊断管线统一处理，不在源头预脱敏。
 */
internal enum class WifiMacTrustTier(val weight: Int, val code: String) {
    T0(100, "T0"),
    T0_PRIVILEGED(100, "T0'"),
    T1(60, "T1"),
}

internal enum class WifiMacEvidence(val tier: WifiMacTrustTier, val route: Int) {
    CONTROLLER(WifiMacTrustTier.T1, 1),
    NETWORK_INTERFACE(WifiMacTrustTier.T1, 2),
    SYSFS(WifiMacTrustTier.T1, 3),
    PROPERTY(WifiMacTrustTier.T0, 4),
    ADB(WifiMacTrustTier.T0_PRIVILEGED, 5),
}

internal enum class WifiMacProbeStatus {
    VERIFIED,
    CONFLICT,
    EMPTY,
}

internal data class WifiMacSnapshot(
    val address: String? = null,
    val status: WifiMacProbeStatus = WifiMacProbeStatus.EMPTY,
    val score: Int = 0,
    val topTier: WifiMacTrustTier? = null,
    val sources: List<String> = emptyList(),
    val warningMessage: String? = null,
    val probedAtMillis: Long = Long.MIN_VALUE,
) {
    val isVerified: Boolean get() = status == WifiMacProbeStatus.VERIFIED && address != null
}

internal data class WifiMacReading(
    val source: String,
    val evidence: WifiMacEvidence,
    val raw: String?,
)

internal data class WifiMacPath(
    val source: String,
    val evidence: WifiMacEvidence,
    val read: () -> String?,
)

internal class WifiMacSkip(val reason: String) : Exception(reason)

internal object WifiMacPolicy {
    private const val WIN_THRESHOLD = 60

    private val PLACEHOLDERS = setOf(
        "02:00:00:00:00:00",
        "00:00:00:00:00:00",
        "FF:FF:FF:FF:FF:FF",
    )

    private val TOKEN = Regex(
        """(?:[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}|[0-9a-f]{12})""",
        RegexOption.IGNORE_CASE,
    )

    /** 常见车机/芯片平台的 WiFi MAC 属性；本机没有时逐路记空，不影响 sysfs/网卡路。 */
    val SYSTEM_PROPERTY_KEYS = listOf(
        "persist.xgimi.wifi.mac",
        "persist.sys.wifi.mac",
        "persist.wifi.mac",
        "persist.vendor.wifi.mac",
        "vendor.wifi.mac",
        "ro.wifi.mac",
        "ro.boot.wifimacaddr",
        "ro.boot.wifi_mac",
        "ro.boot.wlanmac",
        "persist.sys.wifiaddr",
        "persist.vendor.wlan.mac",
        "ro.wlan.mac",
    )

    /** 整理成 `AA:BB:CC:DD:EE:FF`；支持从命令/属性文本里提取唯一 MAC。 */
    fun normalize(text: String?): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val direct = canonical(trimmed)
        val candidates = if (direct != null) {
            listOf(direct)
        } else {
            TOKEN.findAll(trimmed)
                .filter { match -> match.hasMacBoundary(trimmed) }
                .mapNotNull { canonical(it.value) }
                .distinct()
                .toList()
        }
        return candidates.filter(::isUsable).singleOrNull()
    }

    private fun MatchResult.hasMacBoundary(text: String): Boolean {
        val before = text.getOrNull(range.first - 1)
        val after = text.getOrNull(range.last + 1)
        return (before == null || !before.isHexOrColon()) && (after == null || !after.isHexOrColon())
    }

    private fun canonical(text: String): String? {
        val withSeparators = if (text.length == 12 && text.all { it.isAsciiHex() }) {
            text.chunked(2).joinToString(":")
        } else {
            text
        }
        val bytes = runCatching { BluetoothAddress.parse(withSeparators) }.getOrNull() ?: return null
        return BluetoothAddress.format(bytes)
    }

    /** 占位/全 0/全 F/组播排除；本地管理地址可能是系统随机化后的真实接口地址，保留。 */
    private fun isUsable(address: String): Boolean {
        if (address in PLACEHOLDERS) return false
        val bytes = runCatching { BluetoothAddress.parse(address) }.getOrNull() ?: return false
        if (bytes.all { it == bytes[0] }) return false
        if (bytes[0].toInt() and 0x01 != 0) return false
        return true
    }

    fun resolve(readings: List<WifiMacReading>): WifiMacSnapshot {
        val valid = readings.mapNotNull { reading -> normalize(reading.raw)?.let { reading to it } }
        if (valid.isEmpty()) return WifiMacSnapshot()

        val scored = valid.groupBy({ it.second }, { it.first })
            .map { (address, hits) ->
                val unique = hits.groupBy { it.evidence }.values
                    .map { group -> group.maxBy { it.evidence.tier.weight } }
                Scored(
                    address = address,
                    hits = unique,
                    score = unique.sumOf { it.evidence.tier.weight },
                    topTier = unique.maxBy { it.evidence.tier.weight }.evidence.tier,
                    hasT0 = unique.any {
                        it.evidence.tier == WifiMacTrustTier.T0 || it.evidence.tier == WifiMacTrustTier.T0_PRIVILEGED
                    },
                )
            }
            .sortedWith(
                compareByDescending<Scored> { it.score }
                    .thenByDescending { it.topTier.weight },
            )

        val t0Groups = scored.filter { it.hasT0 }
        val eligible = scored.filter { it.score >= WIN_THRESHOLD }
        val top = eligible.firstOrNull()
        val runnerUp = eligible.getOrNull(1)
        val t0Conflict = t0Groups.size > 1
        val topTie = !t0Conflict && top != null && runnerUp != null && runnerUp.score == top.score

        return when {
            t0Conflict || topTie -> WifiMacSnapshot(
                status = WifiMacProbeStatus.CONFLICT,
                score = scored.maxOf { it.score },
                topTier = top?.topTier,
                sources = scored.flatMap { it.hits }.map { it.source }.distinct(),
                warningMessage = "WiFi MAC 多路冲突，暂不显示（请开关 WiFi 后复测）",
            )
            top != null -> WifiMacSnapshot(
                address = top.address,
                status = WifiMacProbeStatus.VERIFIED,
                score = top.score,
                topTier = top.topTier,
                sources = top.hits.map { "第${it.evidence.route}路 ${it.source}(${it.evidence.tier.code}=${it.evidence.tier.weight})" },
            )
            else -> WifiMacSnapshot()
        }
    }

    private data class Scored(
        val address: String,
        val hits: List<WifiMacReading>,
        val score: Int,
        val topTier: WifiMacTrustTier,
        val hasT0: Boolean,
    )
}

internal class WifiMacProbe(
    private val now: () -> Long,
    private val retryMillis: Long,
    private val verifiedTtlMillis: Long = DEFAULT_VERIFIED_TTL_MS,
    private val report: (String, String) -> Unit,
) {
    private var cached = WifiMacSnapshot()
    private var retryAt = Long.MIN_VALUE

    @Synchronized
    fun snapshot(): WifiMacSnapshot = cached

    @Synchronized
    fun read(paths: () -> Sequence<WifiMacPath>): String? {
        val current = cached
        if (current.isVerified && now() - current.probedAtMillis < verifiedTtlMillis) return current.address
        if (now() < retryAt) return null
        val snapshot = probe(paths)
        cached = snapshot
        if (!snapshot.isVerified) retryAt = now() + retryMillis
        return snapshot.address
    }

    internal fun probe(paths: () -> Sequence<WifiMacPath>): WifiMacSnapshot {
        val readings = paths().mapIndexed { index, path ->
            var failure: String? = null
            val raw = try {
                path.read()
            } catch (e: WifiMacSkip) {
                failure = "跳过：${e.reason}"
                null
            } catch (e: Exception) {
                failure = "读取失败：${e.javaClass.simpleName}"
                null
            }
            if (failure != null) {
                report("${index + 1} ${path.source}", failure)
            } else {
                val normalized = WifiMacPolicy.normalize(raw)
                val result = when {
                    raw.isNullOrBlank() -> "空"
                    normalized == null -> "排除（${raw.take(80)}）"
                    else -> "MAC=$normalized（${path.evidence.tier.code}=${path.evidence.tier.weight}）"
                }
                report("${index + 1} ${path.source}", result)
            }
            WifiMacReading(path.source, path.evidence, raw)
        }.toList()

        val snapshot = WifiMacPolicy.resolve(readings).copy(probedAtMillis = now())
        val decision = if (snapshot.isVerified) {
            "采用 MAC=${snapshot.address}，总分=${snapshot.score}，命中=${snapshot.sources.joinToString("；")}"
        } else {
            "未采用：${snapshot.status.name}，最高 ${snapshot.score} 分${snapshot.warningMessage?.let { "，$it" } ?: ""}"
        }
        report("定案", decision)
        return snapshot
    }

    companion object {
        /** 已验证 MAC 的缓存时长；网卡 MAC 不常变，5 分钟够用。 */
        const val DEFAULT_VERIFIED_TTL_MS = 300_000L
    }
}

/** 只读本机 WiFi MAC。每路独立失败，单路合法真值即可显示；诊断日志记录每路结果与定案依据。 */
internal object HostWifiMac {
    private const val TAG = "CarO-WifiMac"
    private const val MAX_FILE_BYTES = 128
    private const val ADB_TIMEOUT_MS = 1_500
    private val WLAN_NAME = Regex("wlan\\d+")

    private val probe = WifiMacProbe(SystemClock::elapsedRealtime, 60_000L) { source, result ->
        Log.i(TAG, "$source：$result")
    }

    @SuppressLint("PrivateApi")
    private fun findPropertyReader() = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
    }

    private val getProperty by lazy { findPropertyReader() }

    fun read(context: Context): String? {
        val app = context.applicationContext ?: context
        return try {
            probe.read { paths(app) }
        } catch (e: Throwable) {
            Log.e(TAG, "WiFi MAC 探测异常", e)
            null
        }
    }

    fun snapshot(): WifiMacSnapshot = probe.snapshot()

    private fun paths(app: Context): Sequence<WifiMacPath> = sequence {
        val wifi = app.getSystemService(WifiManager::class.java)
        yield(
            WifiMacPath("WifiInfo.getMacAddress", WifiMacEvidence.CONTROLLER) {
                runCatching { wifi?.connectionInfo?.macAddress }.getOrNull()
            },
        )
        yield(
            WifiMacPath("NetworkInterface wlan0/wlan*", WifiMacEvidence.NETWORK_INTERFACE) {
                readInterfaceMac()
            },
        )
        yield(
            WifiMacPath("sysfs /sys/class/net/wlan0/address", WifiMacEvidence.SYSFS) {
                readSysfsMac()
            },
        )
        for (key in WifiMacPolicy.SYSTEM_PROPERTY_KEYS) {
            yield(WifiMacPath("系统属性 $key", WifiMacEvidence.PROPERTY) { property(key) })
        }
        val adbKeyPresent = runCatching { LocalAdbRunner.loadExistingKeys(app) }.getOrNull() != null
        if (adbKeyPresent) {
            yield(
                WifiMacPath("ADB ip -o link show wlan0", WifiMacEvidence.ADB) {
                    readAdbMac(app)
                },
            )
        } else {
            Log.i(TAG, "ADB ip -o link show wlan0：跳过（没有既有 ADB 钥匙）")
        }
    }

    private fun readInterfaceMac(): String? {
        val direct = runCatching { NetworkInterface.getByName("wlan0")?.hardwareAddress }.getOrNull()
            ?.let(BluetoothAddress::format)
            ?.takeIf { WifiMacPolicy.normalize(it) != null }
        if (direct != null) return direct
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { WLAN_NAME.matches(it.name) }
                .sortedBy { it.name }
        }.getOrDefault(emptyList())
        return interfaces.firstNotNullOfOrNull { iface ->
            runCatching { iface.hardwareAddress }.getOrNull()
                ?.let(BluetoothAddress::format)
                ?.takeIf { WifiMacPolicy.normalize(it) != null }
        }
    }

    private fun readSysfsMac(): String? {
        readSmallFile(File("/sys/class/net/wlan0/address"))
            ?.takeIf { WifiMacPolicy.normalize(it) != null }
            ?.let { return it }
        val candidates = runCatching {
            File("/sys/class/net").listFiles { file -> WLAN_NAME.matches(file.name) }
                ?.sortedBy { it.name }
                .orEmpty()
        }.getOrDefault(emptyList())
        return candidates.firstNotNullOfOrNull { dir ->
            readSmallFile(File(dir, "address"))?.takeIf { WifiMacPolicy.normalize(it) != null }
        }
    }

    private fun readSmallFile(file: File): String? = runCatching {
        if (!file.isFile) return null
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(MAX_FILE_BYTES)
            val size = input.read(bytes)
            if (size <= 0) null else String(bytes, 0, size, Charsets.US_ASCII).trim()
        }
    }.getOrNull()

    private fun property(key: String): String? = runCatching {
        getProperty.getOrThrow().invoke(null, key) as? String
    }.getOrNull()

    private fun readAdbMac(app: Context): String? {
        val keys = LocalAdbRunner.loadExistingKeys(app) ?: throw WifiMacSkip("没有既有 ADB 钥匙")
        Socket().use { socket ->
            socket.connect(InetSocketAddress(LocalAdbRunner.LOCALHOST, LocalAdbRunner.PORT), 500)
            socket.soTimeout = ADB_TIMEOUT_MS
            socket.tcpNoDelay = true
            val client = AdbClient(
                BufferedInputStream(socket.getInputStream()),
                socket.getOutputStream(),
                keys,
                LocalAdbRunner.KEY_COMMENT,
            )
            if (client.connect(false) != AdbClient.Access.READY) {
                throw WifiMacSkip("ADB 未授权或不可用")
            }
            return client.shell("ip -o link show wlan0")
        }
    }
}

private fun Char.isAsciiHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun Char.isHexOrColon(): Boolean = isAsciiHex() || this == ':'

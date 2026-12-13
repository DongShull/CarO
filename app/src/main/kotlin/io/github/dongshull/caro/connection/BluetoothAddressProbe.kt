package io.github.dongshull.caro.connection

import io.github.dongshull.caro.core.common.identity.BluetoothAddress
import java.lang.reflect.InvocationTargetException
import java.net.SocketTimeoutException

/** 同一方法下的多个键或命令，至多为同一地址贡献一票；七路各自可信度严格唯一，避免不同路径各 1 票误判平局。 */
internal enum class BluetoothEvidence(val trust: Int, val route: Int) {
    ADAPTER(45, 1), SECURE(60, 2), PROPERTY(50, 3), REFLECTION(30, 4),
    SYSFS(20, 5), ADB(70, 6), COMMAND(40, 7), CONFIG(0, 5),
}

internal enum class BluetoothProbeSkip(val label: String) {
    NO_ADB_KEY("没有既有 ADB 钥匙"),
    ADB_NOT_APPROVED("ADB 未授权"),
    ADB_UNSUPPORTED("当前 ADB 通道不可用"),
    ADB_INTERRUPTED("前一条 ADB 查询中断"),
}

internal class BluetoothProbeSkipped(val reason: BluetoothProbeSkip) : Exception()

internal class BluetoothAddressProbe(
    private val now: () -> Long,
    private val retryMillis: Long,
    private val report: (String, String) -> Unit,
) {
    data class Path(val source: String, val evidence: BluetoothEvidence, val read: () -> String?)
    private data class Candidate(val address: String, val path: Path)
    private data class Reading(
        val path: Path,
        val status: String,
        val candidate: Candidate? = null,
        val rejected: String? = null,
    )

    private var cached: String? = null
    private var retryAt = Long.MIN_VALUE
    private var lastAllowed: Boolean? = null
    private var lastReport: Pair<List<String>, List<String>>? = null

    @Synchronized
    fun read(allowed: Boolean, paths: () -> Sequence<Path>): String? {
        cached?.let { return it }
        if (allowed == lastAllowed && now() < retryAt) return null
        lastAllowed = allowed
        val started = now()
        val readings = paths().map(::readPath).toList()
        val candidates = readings.mapNotNull { it.candidate }
        val ranked = candidates.filter { it.path.evidence != BluetoothEvidence.CONFIG }
            .groupBy { it.address }
            .values
            .map { it.distinctBy { hit -> hit.path.evidence }.sortedByDescending { hit -> hit.path.evidence.trust } }
            .sortedWith { a, b ->
                val votes = b.size.compareTo(a.size)
                if (votes != 0) votes
                else a.indices.firstNotNullOfOrNull { i ->
                    b[i].path.evidence.trust.compareTo(a[i].path.evidence.trust).takeIf { it != 0 }
                } ?: 0
            }
        val first = ranked.firstOrNull()
        val runnerUp = ranked.getOrNull(1)
        val tied = first != null && runnerUp?.map { it.path.evidence.trust } == first.map { it.path.evidence.trust }
        val winner = first?.takeUnless { tied }
        val address = winner?.first()?.address
        if (address != null) cached = address else retryAt = now() + retryMillis
        writeReport(readings, candidates, ranked, winner, tied, now() - started)
        return address
    }

    private fun readPath(path: Path): Reading {
        val raw = try {
            path.read()
        } catch (e: Exception) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            val status = when (cause) {
                is BluetoothProbeSkipped -> "未尝试（${cause.reason.label}）"
                is SecurityException -> "无权限"
                is SocketTimeoutException -> "超时"
                else -> "读取失败（${cause.javaClass.simpleName}）"
            }
            return Reading(path, status)
        } catch (e: LinkageError) {
            return Reading(path, "接口不可用（${e.javaClass.simpleName}）")
        }
        val parsed = BluetoothAddressPolicy.canonical(raw)
        val address = BluetoothAddressPolicy.normalize(raw)
        if (address != null) return Reading(path, "拿到候选 ${masked(address)}", Candidate(address, path))
        if (parsed == null) return Reading(path, if (raw.isNullOrBlank()) "空或不可读" else "格式无效")
        val bytes = BluetoothAddress.parse(parsed)
        val why = when {
            parsed == BluetoothAddress.UNAVAILABLE -> "系统占位"
            bytes.all { it == bytes[0] } -> "全同字节"
            else -> "组播地址"
        }
        val rejected = "${masked(parsed)}（$why）"
        return Reading(path, "假地址 $rejected", rejected = rejected)
    }

    private fun writeReport(
        readings: List<Reading>,
        candidates: List<Candidate>,
        ranked: List<List<Candidate>>,
        winner: List<Candidate>?,
        tied: Boolean,
        elapsed: Long,
    ) {
        val votes = ranked.flatten().toSet()
        val rows = ROUTES.mapIndexed { index, label ->
            val group = readings.filter { it.path.evidence.route == index + 1 }
            val data = group.joinToString("；") { reading ->
                val disposition = when {
                    reading.candidate?.let { it in votes } == true -> "计票"
                    reading.path.evidence == BluetoothEvidence.CONFIG && reading.candidate != null -> "不计票（配置文件仅供比对）"
                    reading.candidate != null -> "不计票（同路重复）"
                    else -> "不计票"
                }
                "${reading.path.source}=${reading.status}，$disposition"
            }
            "${index + 1} $label：${data.ifEmpty { "未尝试（未配置子路径），不计票" }}"
        }

        val winningAddress = winner?.first()?.address
        val tallies = candidates.groupBy { it.address }.map { (address, hits) ->
            val counted = ranked.firstOrNull { it.first().address == address }.orEmpty()
            val sources = hits.map { "第${it.path.evidence.route}路 ${it.path.source}" }.distinct().joinToString("、")
            val reason = when {
                address == winningAddress -> "采用"
                counted.isEmpty() -> "排除，仅配置文件"
                tied && counted.map { it.path.evidence.trust } == ranked.first().map { it.path.evidence.trust } ->
                    "排除，同票且可信度相同"
                counted.size < ranked.first().size -> "排除，票数落败"
                else -> "排除，同票时可信度落败"
            }
            "${masked(address)} ${counted.size} 票［$sources］（$reason）"
        }
        val rejected = readings.mapNotNull { it.rejected?.let { address -> "${it.path.source} $address" } }
        val decision = when {
            winner == null && tied -> "同票且可信度相同，无法判定，返回空"
            winner == null -> "无可信候选，返回空"
            winner.size == 1 && ranked.size == 1 -> "单路合法采用 ${masked(winner.first().address)}"
            winner.size == 1 -> "同票按来源可信度采用 ${masked(winner.first().address)}（1 票）"
            else -> "多路一致采用 ${masked(winner.first().address)}（${winner.size} 票）" +
                if (ranked.getOrNull(1)?.size == winner.size) "，同票按来源可信度胜出" else ""
        }
        val conclusion = "候选=${tallies.joinToString("；").ifEmpty { "无" }}；" +
            "假地址=${rejected.joinToString("；").ifEmpty { "无" }}；结论=$decision"
        val signature = (rows + conclusion) to candidates.map { it.address }
        if (lastReport == signature) return
        lastReport = signature
        rows.forEach { report("蓝牙MAC探测", it) }
        report("蓝牙MAC探测", "交叉验证：$conclusion；耗时 ${elapsed.coerceAtLeast(0)} ms")
    }

    private fun masked(address: String): String = "${address.take(5)}:**:**:**:${address.takeLast(2)}"

    private companion object {
        val ROUTES = listOf(
            "BluetoothAdapter.getAddress", "Settings.Secure bluetooth_address", "系统属性 getprop",
            "隐藏 API 反射 IBluetooth", "sysfs 与配置文件", "已授权 ADB dumpsys",
            "其它命令 Settings.Global/cmd/hciconfig",
        )
    }
}

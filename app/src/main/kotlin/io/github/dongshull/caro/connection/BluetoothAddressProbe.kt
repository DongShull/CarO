package io.github.dongshull.caro.connection

import java.lang.reflect.InvocationTargetException

/** 同一方法下的多个键或命令，至多为同一地址贡献一票。 */
internal enum class BluetoothEvidence(val trust: Int) {
    ADAPTER(40), SECURE(60), PROPERTY(50), REFLECTION(30),
    SYSFS(20), ADB(70), COMMAND(40), CONFIG(0),
}

internal class BluetoothAddressProbe(
    private val now: () -> Long,
    private val retryMillis: Long,
    private val report: (String, String) -> Unit,
) {
    data class Path(val source: String, val evidence: BluetoothEvidence, val read: () -> String?)
    private data class Candidate(val address: String, val path: Path)

    private var cached: String? = null
    private var retryAt = Long.MIN_VALUE
    private var lastAllowed: Boolean? = null

    @Synchronized
    fun read(allowed: Boolean, paths: () -> Sequence<Path>): String? {
        cached?.let { return it }
        if (allowed == lastAllowed && now() < retryAt) return null
        lastAllowed = allowed
        val candidates = paths().mapNotNull(::readCandidate).toList()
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
        val winner = ranked.firstOrNull()
        if (winner != null && ranked.drop(1).firstOrNull()?.map { it.path.evidence.trust } !=
            winner.map { it.path.evidence.trust }
        ) {
            val address = winner.first().address
            val sources = winner.joinToString("、") { it.path.source }
            cached = address
            report("本机蓝牙地址", "选定 ${masked(address)}，${winner.size} 票（$sources）")
            return address
        }
        retryAt = now() + retryMillis
        report("本机蓝牙地址", when {
            winner != null -> "候选票数和可信度相同，暂不采用"
            candidates.isNotEmpty() -> "只有配置文件候选，暂不采用"
            else -> "所有候选均不可用"
        })
        return null
    }

    private fun readCandidate(path: Path): Candidate? {
        val raw = try {
            path.read()
        } catch (e: Exception) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            report(path.source, if (cause is SecurityException) "无权限" else "异常（${cause.javaClass.simpleName}）")
            return null
        } catch (e: LinkageError) {
            report(path.source, "接口不可用（${e.javaClass.simpleName}）")
            return null
        }
        val parsed = BluetoothAddressPolicy.canonical(raw)
        val address = BluetoothAddressPolicy.normalize(raw)
        report(path.source, when {
            address != null -> "合法候选 ${masked(address)}" +
                if (path.evidence == BluetoothEvidence.CONFIG) "（低可信，仅供比对）" else ""
            raw.isNullOrBlank() -> "空或不可读"
            parsed != null -> "假地址或保留地址 ${masked(parsed)}"
            else -> "格式无效"
        })
        return address?.let { Candidate(it, path) }
    }

    private fun masked(address: String): String = "${address.take(5)}:**:**:**:${address.takeLast(2)}"
}

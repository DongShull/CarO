package org.caro.receiver.connection

import org.caro.receiver.core.common.identity.BluetoothAddress
import java.lang.reflect.InvocationTargetException
import java.net.SocketTimeoutException

/**
 * 蓝牙 MAC 可信度分级权重（严格按设计定案，不做一人一票）：
 * - T0（100 分）：系统运行时真值（Settings.Secure、厂商 persist 属性）；
 * - T0'（100 分）：已授权本机 ADB 特权通道（dumpsys / DeviceAdbReadMain / service call）；
 * - T1（60 分）：运行时公开/反射 API（BluetoothAdapter.getAddress、IBluetooth、命令）；
 * - T2（10 分）：静态文件与本地管理地址降档（ro.bt.bdaddr_path 文件、bt_config.conf、/sys 节点、bit1=1 本地管理地址），
 *   只作旁证，永不单独定案。
 */
enum class BluetoothTrustTier(val weight: Int, val code: String, val label: String) {
    T0(100, "T0", "系统运行时真值"),
    T0_PRIVILEGED(100, "T0'", "特权通道"),
    T1(60, "T1", "运行时 API"),
    T2(10, "T2", "静态文件/本地管理降档"),
}

/** 同一来源下的多个键或命令，至多为同一地址贡献一次权重。 */
enum class BluetoothEvidence(val tier: BluetoothTrustTier, val route: Int) {
    ADAPTER(BluetoothTrustTier.T1, 1),
    SECURE(BluetoothTrustTier.T0, 2),
    PROPERTY(BluetoothTrustTier.T0, 3),
    REFLECTION(BluetoothTrustTier.T1, 4),
    SYSFS(BluetoothTrustTier.T2, 5),
    STATIC_FILE(BluetoothTrustTier.T2, 5),
    CONFIG(BluetoothTrustTier.T2, 5),
    ADB(BluetoothTrustTier.T0_PRIVILEGED, 6),
    COMMAND(BluetoothTrustTier.T1, 7),

    /** 本机磁盘上曾验证过的地址（全部活路被锁死时的兜底，见 [resolveT0Conflict]）。 */
    CACHE(BluetoothTrustTier.T0, 8),
}

enum class BluetoothProbeStatus {
    /** 通过分级加权定案（总分 >= 60 且至少有一路非降档 T0/T0'/T1）。 */
    VERIFIED,

    /** 仅拿到 T2 静态文件或本地管理地址（总分 < 60 或无权威路），不用于连接。 */
    UNVERIFIED,

    /** 多路 T0/T0' 给出不同全局地址（或最高分平局），不猜测，需蓝牙状态变化后复测。 */
    CONFLICT,

    /** 无任何合法候选。 */
    EMPTY,
}

/** 对外只读快照（供首页硬件面板、设置页提示与诊断日志使用）。 */
data class BluetoothProbeSnapshot(
    val address: String? = null,
    val status: BluetoothProbeStatus = BluetoothProbeStatus.EMPTY,
    val score: Int = 0,
    val topTier: BluetoothTrustTier? = null,
    val sources: List<String> = emptyList(),
    val warningMessage: String? = null,
    val probedAtMillis: Long = Long.MIN_VALUE,
    val conflictRetested: Boolean = false,
) {
    val isVerified: Boolean get() = status == BluetoothProbeStatus.VERIFIED && address != null

    /** 启动预探测汇总文案（原始日志保留完整 MAC，脱敏开时由脱敏管线统一遮掩）。 */
    fun formatPreProbeSummary(): String = when {
        isVerified -> "已验证(MAC=$address,${score}分,${topTier?.code})"
        else -> "${status.name}(未采用)"
    }
}

enum class BluetoothProbeSkip(val label: String) {
    NO_ADB_KEY("没有既有 ADB 钥匙"),
    ADB_NOT_APPROVED("ADB 未授权"),
    ADB_UNSUPPORTED("当前 ADB 通道不可用"),
    ADB_INTERRUPTED("前一条 ADB 查询中断"),
}

class BluetoothProbeSkipped(val reason: BluetoothProbeSkip) : Exception()

class BluetoothAddressProbe(
    private val now: () -> Long,
    private val retryMillis: Long,
    private val verifiedTtlMillis: Long = DEFAULT_VERIFIED_TTL_MS,
    private val report: (String, String) -> Unit,
) {
    data class Path(val source: String, val evidence: BluetoothEvidence, val read: () -> String?)

    private data class Candidate(
        val address: String,
        val path: Path,
        val effectiveTier: BluetoothTrustTier,
        val demotedLocal: Boolean,
    )

    private data class Reading(
        val path: Path,
        val status: String,
        val candidate: Candidate? = null,
        val rejected: String? = null,
    )

    private data class ScoredCandidate(
        val address: String,
        val hits: List<Candidate>,
        val score: Int,
        val topTier: BluetoothTrustTier,
        val hasAuthoritativeTier: Boolean,
        val hasT0: Boolean,
    )

    private var cachedSnapshot: BluetoothProbeSnapshot = BluetoothProbeSnapshot()
    private var retryAt = Long.MIN_VALUE
    private var lastAllowed: Boolean? = null
    private var lastReport: Pair<List<String>, List<String>>? = null

    /** 返回最近一次探测快照（不触发新探测）。 */
    @Synchronized
    fun snapshot(): BluetoothProbeSnapshot = cachedSnapshot

    /** 当前已验证缓存是否超过 5 分钟有效期或冲突等待复测。 */
    @Synchronized
    fun needsBackgroundRefresh(): Boolean {
        val snap = cachedSnapshot
        if (snap.probedAtMillis == Long.MIN_VALUE) return true
        if (snap.status == BluetoothProbeStatus.CONFLICT && !snap.conflictRetested) return true
        return now() - snap.probedAtMillis >= verifiedTtlMillis
    }

    private var running: java.util.concurrent.FutureTask<BluetoothProbeSnapshot>? = null

    fun read(allowed: Boolean, paths: () -> Sequence<Path>): String? =
        probe(allowed, "按需探测", false, paths).address

    fun refresh(allowed: Boolean, reason: String, paths: () -> Sequence<Path>): BluetoothProbeSnapshot =
        probe(allowed, reason, true, paths)

    // 仅后台线程等待同一次探测。锁内不执行路径读取、日志回调或等待。
    private fun probe(
        allowed: Boolean, reason: String, refresh: Boolean, paths: () -> Sequence<Path>,
    ): BluetoothProbeSnapshot {
        val task = synchronized(this) {
            if (!refresh && (cachedSnapshot.isVerified || (allowed == lastAllowed && now() < retryAt))) {
                return cachedSnapshot
            }
            running ?: java.util.concurrent.FutureTask {
                executeProbe(allowed, reason, refresh, paths)
            }.also { running = it }
        }
        try {
            task.run()
            return task.get()
        } finally {
            synchronized(this) { if (task.isDone && running === task) running = null }
        }
    }

    private fun executeProbe(
        allowed: Boolean,
        reason: String,
        isRefresh: Boolean,
        paths: () -> Sequence<Path>,
    ): BluetoothProbeSnapshot {
        val started = now()
        val readings = paths().map(::readPath).toList()
        val candidates = readings.mapNotNull { it.candidate }

        val scored = candidates
            .groupBy { it.address }
            .map { (address, rawHits) ->
                val uniqueHits = rawHits
                    .groupBy { it.path.evidence }
                    .values
                    .map { group -> group.maxBy { it.effectiveTier.weight } }
                    .sortedBy { -it.effectiveTier.weight }
                val score = uniqueHits.sumOf { it.effectiveTier.weight }
                val topTier = uniqueHits.maxBy { it.effectiveTier.weight }.effectiveTier
                val hasAuthoritative = uniqueHits.any { it.effectiveTier != BluetoothTrustTier.T2 }
                val hasT0 = uniqueHits.any {
                    it.effectiveTier == BluetoothTrustTier.T0 || it.effectiveTier == BluetoothTrustTier.T0_PRIVILEGED
                }
                ScoredCandidate(address, uniqueHits, score, topTier, hasAuthoritative, hasT0)
            }
            .sortedWith(
                compareBy<ScoredCandidate> { it.hasAuthoritativeTier }
                    .thenBy { it.score }
                    .thenBy { it.topTier.weight }
                    .reversed(),
            )

        val t0GlobalCandidates = scored.filter { it.hasT0 }
        val eligible = scored.filter { it.hasAuthoritativeTier && it.score >= WIN_THRESHOLD }
        val top = eligible.firstOrNull()
        val runnerUp = eligible.getOrNull(1)

        val t0Conflict = t0GlobalCandidates.size > 1
        val t0Resolved = if (t0Conflict) resolveT0Conflict(t0GlobalCandidates) else null
        val conflictNote = when {
            !t0Conflict || t0Resolved == null -> null
            t0Resolved.hits.any { it.path.evidence == BluetoothEvidence.SECURE } ->
                "多路 T0 冲突经裁决：Settings.Secure 是蓝牙协议栈自己写的运行时真值，优先于可能过期的厂商 persist 拷贝"
            else -> "多路 T0 冲突经裁决：新鲜权威来源优先于磁盘上曾验证的旧缓存"
        }
        val topTie = !t0Conflict && top != null && runnerUp != null && runnerUp.score == top.score

        val finishedAt = now()
        val freshSnapshot = when {
            t0Conflict && t0Resolved != null -> BluetoothProbeSnapshot(
                address = t0Resolved.address,
                status = BluetoothProbeStatus.VERIFIED,
                score = t0Resolved.score,
                topTier = t0Resolved.topTier,
                sources = t0Resolved.hits.map { "第${it.path.evidence.route}路 ${it.path.source}(${it.effectiveTier.code}=${it.effectiveTier.weight})" },
                warningMessage = null,
                probedAtMillis = finishedAt,
                conflictRetested = false,
            )
            t0Conflict -> {
                val pairDesc = t0GlobalCandidates.joinToString(" vs ") { "${masked(it.address)}(${it.score}分)" }
                BluetoothProbeSnapshot(
                    address = null,
                    status = BluetoothProbeStatus.CONFLICT,
                    score = t0GlobalCandidates.maxOf { it.score },
                    topTier = BluetoothTrustTier.T0,
                    sources = t0GlobalCandidates.flatMap { c -> c.hits.map { it.path.source } }.distinct(),
                    warningMessage = "蓝牙 MAC 多路 T0 冲突（$pairDesc），请开关蓝牙或手动核对",
                    probedAtMillis = finishedAt,
                    conflictRetested = isRefresh && cachedSnapshot.status == BluetoothProbeStatus.CONFLICT,
                )
            }
            topTie -> {
                val tiedList = eligible.filter { it.score == top!!.score }
                val pairDesc = tiedList.joinToString(" vs ") { "${masked(it.address)}(${it.score}分)" }
                BluetoothProbeSnapshot(
                    address = null,
                    status = BluetoothProbeStatus.CONFLICT,
                    score = top!!.score,
                    topTier = top.topTier,
                    sources = tiedList.flatMap { c -> c.hits.map { it.path.source } }.distinct(),
                    warningMessage = "蓝牙 MAC 候选同分冲突（$pairDesc），请核对或手动填写",
                    probedAtMillis = finishedAt,
                    conflictRetested = isRefresh && cachedSnapshot.status == BluetoothProbeStatus.CONFLICT,
                )
            }
            top != null -> BluetoothProbeSnapshot(
                address = top.address,
                status = BluetoothProbeStatus.VERIFIED,
                score = top.score,
                topTier = top.topTier,
                sources = top.hits.map { "第${it.path.evidence.route}路 ${it.path.source}(${it.effectiveTier.code}=${it.effectiveTier.weight})" },
                warningMessage = null,
                probedAtMillis = finishedAt,
                conflictRetested = false,
            )
            scored.isNotEmpty() -> BluetoothProbeSnapshot(
                address = null,
                status = BluetoothProbeStatus.UNVERIFIED,
                score = scored.maxOf { it.score },
                topTier = BluetoothTrustTier.T2,
                sources = scored.flatMap { c -> c.hits.map { it.path.source } }.distinct(),
                warningMessage = "蓝牙 MAC 未验证（仅静态文件或本地管理地址，最高 ${scored.maxOf { it.score }} 分 < $WIN_THRESHOLD），不用于连接",
                probedAtMillis = finishedAt,
                conflictRetested = false,
            )
            else -> BluetoothProbeSnapshot(
                address = null,
                status = BluetoothProbeStatus.EMPTY,
                score = 0,
                topTier = null,
                sources = emptyList(),
                warningMessage = null,
                probedAtMillis = finishedAt,
                conflictRetested = false,
            )
        }

        val previous = cachedSnapshot
        val cachePreserved = isRefresh && previous.isVerified && when {
            freshSnapshot.isVerified && freshSnapshot.address == previous.address -> false
            freshSnapshot.isVerified &&
                (freshSnapshot.topTier == BluetoothTrustTier.T0 || freshSnapshot.topTier == BluetoothTrustTier.T0_PRIVILEGED) -> false
            else -> true
        }

        val effective = if (cachePreserved) {
            previous.copy(probedAtMillis = finishedAt)
        } else {
            freshSnapshot
        }
        synchronized(this) {
            lastAllowed = allowed
            cachedSnapshot = effective
            retryAt = if (effective.isVerified) Long.MIN_VALUE else finishedAt + retryMillis
        }

        writeReport(
            reason = reason,
            readings = readings,
            scored = scored,
            fresh = freshSnapshot,
            effective = effective,
            cachePreserved = cachePreserved,
            elapsed = (finishedAt - started).coerceAtLeast(0L),
            conflictNote = conflictNote,
        )
        return effective
    }

    /**
     * T0 冲突裁决（vivo/BYD10 上"老是自动拿不到、回退手填"的教训）：
     * - [BluetoothEvidence.SECURE]（`Settings.Secure.bluetooth_address` 及其 ADB 读取）由蓝牙协议栈自己写入，
     *   是运行时真值；厂商 persist 属性是可能过期、可能从未初始化的拷贝。两者打架时采信 SECURE。
     * - [BluetoothEvidence.CACHE] 只是"曾验证过"的磁盘旧值，任何新鲜权威来源都比它可信。
     * - 其余组合（SECURE vs SECURE、PROPERTY vs PROPERTY、多缓存混战）维持不猜测，等蓝牙状态变化后复测。
     */
    private fun resolveT0Conflict(candidates: List<ScoredCandidate>): ScoredCandidate? {
        val secure = candidates.filter { c -> c.hits.any { it.path.evidence == BluetoothEvidence.SECURE } }
        if (secure.size == 1) return secure.single()
        val fresh = candidates.filter { c -> c.hits.any { it.path.evidence != BluetoothEvidence.CACHE } }
        if (fresh.size == 1) return fresh.single()
        return null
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
        if (address != null) {
            val local = BluetoothAddressPolicy.isLocallyAdministered(address)
            val effectiveTier = if (local) BluetoothTrustTier.T2 else path.evidence.tier
            val demoted = local && path.evidence.tier != BluetoothTrustTier.T2
            val tag = if (local) {
                "拿到候选 MAC=$address（本地管理地址降档 ${effectiveTier.code}=${effectiveTier.weight}）"
            } else {
                "拿到候选 MAC=$address（${effectiveTier.code}=${effectiveTier.weight}）"
            }
            return Reading(path, tag, Candidate(address, path, effectiveTier, demoted))
        }
        if (parsed == null) return Reading(path, if (raw.isNullOrBlank()) "空或不可读" else "格式无效")
        val bytes = BluetoothAddress.parse(parsed)
        val why = when {
            parsed == BluetoothAddress.UNAVAILABLE -> "系统占位"
            bytes.all { it == bytes[0] } -> "全同字节"
            else -> "组播地址"
        }
        val rejected = "MAC=$parsed（$why）"
        return Reading(path, "硬排除 $rejected", rejected = rejected)
    }

    private fun writeReport(
        reason: String,
        readings: List<Reading>,
        scored: List<ScoredCandidate>,
        fresh: BluetoothProbeSnapshot,
        effective: BluetoothProbeSnapshot,
        cachePreserved: Boolean,
        elapsed: Long,
        conflictNote: String? = null,
    ) {
        val countedSet = scored.flatMap { it.hits }.toSet()
        val rows = ROUTES.mapIndexed { index, label ->
            val group = readings.filter { it.path.evidence.route == index + 1 }
            val data = group.joinToString("；") { reading ->
                val disposition = when {
                    reading.candidate == null -> "不计分"
                    reading.candidate in countedSet -> "计分 ${reading.candidate.effectiveTier.code}=+${reading.candidate.effectiveTier.weight}"
                    else -> "同路重复不叠加"
                }
                "${reading.path.source}=${reading.status}，$disposition"
            }
            "${index + 1} $label：${data.ifEmpty { "未尝试（未配置子路径），不计分" }}"
        }

        val tallies = scored.map { c ->
            val sources = c.hits.joinToString("、") {
                "第${it.path.evidence.route}路 ${it.path.source}(${it.effectiveTier.code}=${it.effectiveTier.weight})"
            }
            val verdict = when {
                fresh.status == BluetoothProbeStatus.VERIFIED && fresh.address == c.address -> "采用"
                fresh.status == BluetoothProbeStatus.CONFLICT && c.hasT0 -> "T0 冲突未定案"
                fresh.status == BluetoothProbeStatus.CONFLICT && c.score == fresh.score -> "同分冲突未定案"
                !c.hasAuthoritativeTier -> "未验证，仅 T2 旁证不可单独定案"
                c.score < WIN_THRESHOLD -> "未达门槛($WIN_THRESHOLD)"
                else -> "总分落败"
            }
            "MAC=${c.address} 总分=${c.score}［$sources］（$verdict）"
        }
        val rejected = readings.mapNotNull { it.rejected?.let { address -> "${it.path.source} $address" } }
        val decision = when {
            cachePreserved ->
                "复核未出现新的 T0 真值，保留既有缓存 MAC=${effective.address!!}（原总分=${effective.score}，本轮状态=${fresh.status}）"
            effective.status == BluetoothProbeStatus.VERIFIED ->
                "加权定案采用 MAC=${effective.address!!}（总分=${effective.score}，最高档=${effective.topTier?.code}）"
            effective.status == BluetoothProbeStatus.CONFLICT ->
                if (effective.conflictRetested) "复测仍冲突，判空并提示核对" else "多路冲突不猜测，判空待蓝牙状态变化后复测"
            effective.status == BluetoothProbeStatus.UNVERIFIED ->
                "仅有 T2 静态文件或本地管理地址（最高=${effective.score} < $WIN_THRESHOLD），判未验证返回空"
            else -> "无可信候选，返回空"
        }
        val conclusion = "触发=$reason；候选=${tallies.joinToString("；").ifEmpty { "无" }}；" +
            "硬排除=${rejected.joinToString("；").ifEmpty { "无" }}；结论=$decision" +
            (conflictNote?.let { "；$it" } ?: "")
        val signature = (rows + conclusion) to scored.map { it.address }
        if (lastReport == signature) return
        lastReport = signature
        rows.forEach { report("蓝牙MAC探测", it) }
        report("蓝牙MAC探测", "交叉加权：$conclusion；耗时 ${elapsed} ms")
    }

    /** 仅用于首页硬件面板 UI 冲突提示，不用于探测日志。 */
    private fun masked(address: String): String = "${address.take(5)}:**:**:**:${address.takeLast(2)}"

    companion object {
        const val WIN_THRESHOLD = 60
        const val DEFAULT_VERIFIED_TTL_MS = 5 * 60_000L

        private val ROUTES = listOf(
            "BluetoothAdapter.getAddress",
            "Settings.Secure bluetooth_address",
            "系统属性 getprop",
            "隐藏 API 反射 IBluetooth",
            "静态文件与 sysfs（T2 旁证）",
            "已授权 ADB dumpsys/helper",
            "其它命令 Settings.Global/cmd/hciconfig",
            "磁盘缓存（曾验证兜底）",
        )
    }
}

package io.github.dongshull.caro.wifi

import io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline
import io.github.dongshull.caro.platform.wifi.CarHotspotPreparation
import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.WifiBand

internal enum class HotspotReadStatus(val label: String) {
    FOUND("有候选或状态"),
    EMPTY("空"),
    DENIED("无权限"),
    UNSUPPORTED("不支持"),
    TIMEOUT("超时"),
    FAILED("读取失败"),
    SKIPPED("未尝试"),
}

/** 宿主机热点四态判定（宁可不动，绝不乱覆盖用户已有热点）。 */
internal enum class HostHotspotState(val label: String) {
    /** 权威路读到非空合法 SSID 且密码明文可读（或确认为开放网络）→ 复用原样不改写。 */
    REUSABLE("已有配置可复用"),

    /** 已读到 SSID 但密码被系统遮蔽/不可读 → 不覆盖、不自动设置，黄色提示用户查看或手动填写。 */
    EXISTING_UNREADABLE_PASSWORD("已有配置但密码不可读"),

    /** 至少两路独立证据确证无配置且无 AP 接口运行 → 允许自动设置 CarO / CarO_DongShull。 */
    CONFIRMED_ABSENT("确证无配置"),

    /** 证据冲突、全无权限、或仅有单路空证据 → 状态未知，绝不写入，提示用户手动设置。 */
    UNKNOWN_OR_CONFLICT("证据冲突或无权限（状态未知）"),
}

/** 热点探测单路读数；[describe] 按结构化字段输出完整探测值，由诊断日志脱敏管线按开关控制显示或遮掩。 */
internal class HotspotReading(
    val route: Int,
    val source: String,
    val status: HotspotReadStatus,
    val ssid: String? = null,
    val password: String? = null,
    val secured: Boolean? = null,
    val band: WifiBand? = null,
    val active: Boolean? = null,
    val confirmsAbsent: Boolean = false,
    val trustedPassword: Boolean = false,
    val authoritativeState: Boolean = false,
    val detail: String? = null,
    val securityType: String? = null,
    val bssid: String? = null,
    val ipAddress: String? = null,
    val interfaceName: String? = null,
    val channel: Int? = null,
    val frequencyMhz: Int? = null,
) {
    fun describe(): String = buildString {
        append(status.label)
        ssid?.let { append("，SSID=").append(HostHotspotPolicy.formatLogValue(it)) }
        append("，")
        append(
            when {
                !password.isNullOrEmpty() -> "密码=${HostHotspotPolicy.formatLogValue(password)}"
                password != null && secured == false -> "开放网络（无密码）"
                password != null -> "密码为空"
                secured == true -> "已设密码（未取得明文）"
                secured == false -> "开放网络（无密码）"
                else -> "密码状态未知"
            },
        )
        securityType?.takeIf { it.isNotBlank() }?.let { append("，安全类型=").append(it) }
        active?.let { append(if (it) "，热点开启或正在开启" else "，热点已关闭") }
        band?.let { append("，频段=").append(it.label) }
        frequencyMhz?.takeIf { it > 0 }?.let { append("，频率=").append(it).append("MHz") }
        channel?.takeIf { it > 0 }?.let { append("，信道=").append(it) }
        bssid?.takeIf { it.isNotBlank() }?.let { append("，BSSID=").append(it) }
        ipAddress?.takeIf { it.isNotBlank() }?.let { append("，IP=").append(it) }
        interfaceName?.takeIf { it.isNotBlank() }?.let { append("，接口=").append(it) }
        detail?.let { append("，").append(it) }
    }

    override fun toString(): String = "第${route}路 $source：${describe()}"
}

internal sealed interface HostHotspotDecision {
    val state: HostHotspotState

    data class Reuse(
        val settings: CarHotspotSettings,
        val active: Boolean,
        val votes: Int,
        val openNetwork: Boolean = false,
    ) : HostHotspotDecision {
        override val state: HostHotspotState = HostHotspotState.REUSABLE
    }

    data class Configure(val settings: CarHotspotSettings) : HostHotspotDecision {
        override val state: HostHotspotState = HostHotspotState.CONFIRMED_ABSENT
    }

    data class Blocked(
        val reason: String,
        override val state: HostHotspotState = HostHotspotState.UNKNOWN_OR_CONFLICT,
        val allowManualFallback: Boolean = false,
    ) : HostHotspotDecision
}

internal object HostHotspotPolicy {
    internal const val DEFAULT_SSID = "CarO"
    internal const val DEFAULT_PASSWORD = "CarO_DongShull"
    internal const val MIN_ABSENT_ROUTES = 2

    fun validSsid(text: String): Boolean = text.isNotBlank() &&
        text.toByteArray(Charsets.UTF_8).size in 1..32 &&
        text.none { Character.isISOControl(it) } &&
        text.lowercase(java.util.Locale.ROOT) !in setOf("<unknown ssid>", "unknown", "null", "none", "<unknown>", "—")

    fun validPassword(text: String): Boolean = text.length in 8..63 &&
        text.all { it in ' '..'~' } && text.isNotBlank() && text.any { it != '*' }

    fun displayName(text: String): String = text.filterNot { Character.isISOControl(it) }.take(32)
        .ifBlank { "〈无效名称〉" }

    /** 用于探测日志的结构化加引号值（自动转义引号/反斜杠/换行），确保脱敏开时整段遮掩、关时完整可见。 */
    fun formatLogValue(text: String): String = DiagnosticsLogPipeline.quoteFieldValue(text)

    /** 热点凭据日志摘要（原始版保留完整 SSID 与密码，脱敏开时由脱敏管线整段遮掩）。 */
    fun formatCredentials(settings: CarHotspotSettings, openNetwork: Boolean = settings.passphrase.isEmpty()): String {
        val ssidPart = "SSID=${formatLogValue(settings.networkName)}"
        val passPart = if (openNetwork || settings.passphrase.isEmpty()) {
            "开放网络（无密码）"
        } else {
            "密码=${formatLogValue(settings.passphrase)}"
        }
        return "$ssidPart，$passPart，频段=${settings.band.label}"
    }

    /** 热点准备/预探测汇总日志文案（与脱敏管线结构化字段对齐）。 */
    fun formatPreparationSummary(preparation: CarHotspotPreparation): String = when (preparation) {
        is CarHotspotPreparation.Ready ->
            "就绪（${formatCredentials(preparation.settings)}，已开启=${preparation.alreadyOn}，严格开启=${preparation.strictOpen}）"
        is CarHotspotPreparation.Blocked -> "中止（${preparation.reason}）"
    }

    fun decide(readings: List<HotspotReading>, preferredBand: WifiBand): HostHotspotDecision {
        val observations = readings.filter { it.status == HotspotReadStatus.FOUND }
        val names = observations.mapNotNull { it.ssid?.takeIf(::validSsid) }.distinct()
        val active = readings.any { it.active == true }
        val radioStates = readings.filter { it.authoritativeState }.mapNotNull { it.active }.distinct()

        if (names.size > 1) {
            return HostHotspotDecision.Blocked(
                reason = "多路热点名称冲突，不修改系统配置，请在系统设置中核对或手动填写",
                state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                allowManualFallback = false,
            )
        }
        if (radioStates.size > 1) {
            return HostHotspotDecision.Blocked(
                reason = "系统热点开启状态冲突，不修改系统配置，请稍后重试或手动设置",
                state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                allowManualFallback = false,
            )
        }

        val name = names.singleOrNull()
        if (name != null) {
            // 若某路声称有配置、同时另有路明确确认无配置，视为证据冲突，绝不冒险操作。
            val hasContradictingAbsence = readings.any { it.confirmsAbsent && it.route in setOf(1, 4, 5) }
            if (hasContradictingAbsence) {
                return HostHotspotDecision.Blocked(
                    reason = "多路热点配置状态冲突（一路有配置、一路为空），不修改系统配置，请手动核对",
                    state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                    allowManualFallback = false,
                )
            }
            val matching = observations.filter { it.ssid == name }
            val passwords = matching.filter { it.trustedPassword }.mapNotNull { it.password?.takeIf(::validPassword) }.distinct()
            if (passwords.size > 1 || (passwords.isNotEmpty() && matching.any { it.secured == false })) {
                return HostHotspotDecision.Blocked(
                    reason = "多路热点安全配置冲突，不修改系统配置，请在系统设置中核对",
                    state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                    allowManualFallback = false,
                )
            }
            val password = passwords.singleOrNull()
            if (password != null) {
                val bands = matching.filter { it.trustedPassword && it.password == password }.mapNotNull { it.band }.distinct()
                if (bands.size > 1) {
                    return HostHotspotDecision.Blocked(
                        reason = "多路热点频段冲突，不修改系统配置，请在系统设置中核对",
                        state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                        allowManualFallback = false,
                    )
                }
                val votes = matching.map { it.route }.distinct().size
                return HostHotspotDecision.Reuse(
                    settings = CarHotspotSettings(name, password, bands.singleOrNull() ?: preferredBand),
                    active = active,
                    votes = votes,
                    openNetwork = false,
                )
            }
            // 权威路明确为开放网络（无密码）且无其他路报告已加密，允许按原样复用。
            val trustedOpen = matching.any { it.trustedPassword && it.secured == false } && matching.none { it.secured == true }
            if (trustedOpen) {
                val bands = matching.filter { it.trustedPassword }.mapNotNull { it.band }.distinct()
                if (bands.size > 1) {
                    return HostHotspotDecision.Blocked(
                        reason = "多路热点频段冲突，不修改系统配置，请在系统设置中核对",
                        state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                        allowManualFallback = false,
                    )
                }
                val votes = matching.map { it.route }.distinct().size
                return HostHotspotDecision.Reuse(
                    settings = CarHotspotSettings(name, "", bands.singleOrNull() ?: preferredBand),
                    active = active,
                    votes = votes,
                    openNetwork = true,
                )
            }
            return HostHotspotDecision.Blocked(
                reason = "已发现系统热点（SSID=${formatLogValue(name)}），但无法读取明文密码；不覆盖原配置，请到系统设置查看或手动填写热点名和密码",
                state = HostHotspotState.EXISTING_UNREADABLE_PASSWORD,
                allowManualFallback = true,
            )
        }

        if (observations.any { !it.confirmsAbsent && (it.ssid != null || it.secured == true || it.password != null) }) {
            return HostHotspotDecision.Blocked(
                reason = "热点配置不完整或名称为占位值，状态未知，不覆盖系统配置，请手动设置热点",
                state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                allowManualFallback = false,
            )
        }

        val absentRoutes = readings.filter { it.confirmsAbsent }.map { it.route }.distinct()
        val hasAuthoritativeEmpty = readings.any { it.confirmsAbsent && it.route in setOf(1, 4, 5) }
        val confirmedOff = !active && (radioStates.isEmpty() || radioStates.singleOrNull() == false)
        if (!confirmedOff || absentRoutes.size < MIN_ABSENT_ROUTES || !hasAuthoritativeEmpty) {
            val allUnreadable = observations.isEmpty() && radioStates.isEmpty()
            return HostHotspotDecision.Blocked(
                reason = "无法多路确证系统热点无配置且已关闭（独立空证据 ${absentRoutes.size}/$MIN_ABSENT_ROUTES），不写入任何配置，请在系统设置中手动配置或填写热点",
                state = HostHotspotState.UNKNOWN_OR_CONFLICT,
                allowManualFallback = allUnreadable || (!active && radioStates.size <= 1),
            )
        }
        return HostHotspotDecision.Configure(CarHotspotSettings(DEFAULT_SSID, DEFAULT_PASSWORD, preferredBand))
    }

    /** 探测因密码不可读或权限受限而中止（且无多路冲突）时，才允许回退到用户手动填写的配置；绝不覆盖系统热点。 */
    fun fallbackToManual(decision: HostHotspotDecision.Blocked, manual: CarHotspotSettings?): CarHotspotSettings? =
        manual?.takeIf { decision.allowManualFallback }

    /** 必须回读到预期凭据，且重新走一遍冲突检查，才可把配置交给手机；频段以系统实际回读为准（未返回时沿用期望频段）。 */
    fun verify(readings: List<HotspotReading>, expected: CarHotspotSettings): HostHotspotDecision.Reuse? =
        (decide(readings, expected.band) as? HostHotspotDecision.Reuse)?.takeIf {
            it.settings.networkName == expected.networkName && it.settings.passphrase == expected.passphrase
        }
}

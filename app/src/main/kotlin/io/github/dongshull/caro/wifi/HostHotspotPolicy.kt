package io.github.dongshull.caro.wifi

import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.WifiBand

internal enum class HotspotReadStatus(val label: String) {
    FOUND("有候选或状态"), EMPTY("空"), DENIED("无权限"), UNSUPPORTED("不支持"),
    FAILED("读取失败"), SKIPPED("未尝试"),
}

/** 密码只在内存里用于验证与连接；诊断只能访问 [describe]。 */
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
) {
    fun describe(): String = buildString {
        append(status.label)
        ssid?.let { append("，SSID=").append(HostHotspotPolicy.displayName(it)) }
        append("，")
        append(when {
            password != null -> "取得密码（${password.length} 字符）"
            secured == true -> "已设密码，未取得明文"
            secured == false -> "未设置密码"
            else -> "密码状态未知"
        })
        active?.let { append(if (it) "，热点开启或正在开启" else "，热点已关闭") }
        band?.let { append("，").append(it.label) }
        detail?.let { append("，").append(it) }
    }

    override fun toString(): String = "第${route}路 $source：${describe()}"
}

internal sealed interface HostHotspotDecision {
    data class Reuse(val settings: CarHotspotSettings, val active: Boolean, val votes: Int) : HostHotspotDecision
    data class Configure(val settings: CarHotspotSettings) : HostHotspotDecision
    data class Blocked(val reason: String, val allowManualFallback: Boolean = false) : HostHotspotDecision
}

internal object HostHotspotPolicy {
    private const val DEFAULT_SSID = "CarO"
    internal const val DEFAULT_PASSWORD = "CarO_DongShull"

    fun validSsid(text: String): Boolean = text.isNotBlank() &&
        text.toByteArray(Charsets.UTF_8).size in 1..32 &&
        text.none { Character.isISOControl(it) } &&
        text.lowercase(java.util.Locale.ROOT) !in setOf("<unknown ssid>", "unknown", "null", "none", "<unknown>", "—")

    fun validPassword(text: String): Boolean = text.length in 8..63 &&
        text.all { it in ' '..'~' } && text.isNotBlank() && text.any { it != '*' }

    fun displayName(text: String): String = text.filterNot { Character.isISOControl(it) }.take(32)
        .ifBlank { "〈无效名称〉" }

    fun decide(readings: List<HotspotReading>, preferredBand: WifiBand): HostHotspotDecision {
        val observations = readings.filter { it.status == HotspotReadStatus.FOUND }
        val names = observations.mapNotNull { it.ssid?.takeIf(::validSsid) }.distinct()
        val active = readings.any { it.active == true }
        val radioStates = readings.filter { it.authoritativeState }.mapNotNull { it.active }.distinct()
        if (names.size > 1) return HostHotspotDecision.Blocked("多路热点名称冲突，请在系统设置中核对")
        if (radioStates.size > 1) return HostHotspotDecision.Blocked("系统热点开启状态冲突，请稍后重试")
        val name = names.singleOrNull()
        if (name != null) {
            val matching = observations.filter { it.ssid == name }
            val passwords = matching.filter { it.trustedPassword }.mapNotNull { it.password?.takeIf(::validPassword) }.distinct()
            if (passwords.size > 1 || (passwords.isNotEmpty() && matching.any { it.secured == false })) {
                return HostHotspotDecision.Blocked("多路热点安全配置冲突，请在系统设置中核对")
            }
            val password = passwords.singleOrNull()
                ?: return HostHotspotDecision.Blocked(
                    "已发现系统热点，但无法确认可用的 WPA 明文密码，请在系统设置中检查热点密码",
                    allowManualFallback = true,
                )
            val bands = matching.filter { it.trustedPassword && it.password == password }.mapNotNull { it.band }.distinct()
            if (bands.size > 1) return HostHotspotDecision.Blocked("多路热点频段冲突，请在系统设置中核对")
            val votes = matching.map { it.route }.distinct().size
            return HostHotspotDecision.Reuse(CarHotspotSettings(name, password, bands.singleOrNull() ?: preferredBand), active, votes)
        }
        if (observations.any { !it.confirmsAbsent && (it.ssid != null || it.secured == true || it.password != null) }) {
            return HostHotspotDecision.Blocked("热点配置不完整或名称为占位值，无法确认可安全设置")
        }
        if (active || radioStates.singleOrNull() != false || readings.none { it.confirmsAbsent }) {
            val allUnreadable = observations.isEmpty() && radioStates.isEmpty()
            return HostHotspotDecision.Blocked(
                "无法确认系统热点已关闭且没有保存配置，请检查权限或在系统设置中配置热点",
                allowManualFallback = allUnreadable || (!active && radioStates.size <= 1),
            )
        }
        return HostHotspotDecision.Configure(CarHotspotSettings(DEFAULT_SSID, DEFAULT_PASSWORD, preferredBand))
    }

    /** 探测因权限受限或无法读取明文而中止（且无多路冲突）时，才允许回退到用户手动填写的配置；绝不覆盖系统热点。 */
    fun fallbackToManual(decision: HostHotspotDecision.Blocked, manual: CarHotspotSettings?): CarHotspotSettings? =
        manual?.takeIf { decision.allowManualFallback }

    /** 必须回读到预期凭据，且重新走一遍冲突检查，才可把配置交给手机；频段以系统实际回读为准（未返回时沿用期望频段）。 */
    fun verify(readings: List<HotspotReading>, expected: CarHotspotSettings): HostHotspotDecision.Reuse? =
        (decide(readings, expected.band) as? HostHotspotDecision.Reuse)?.takeIf {
            it.settings.networkName == expected.networkName && it.settings.passphrase == expected.passphrase
        }
}

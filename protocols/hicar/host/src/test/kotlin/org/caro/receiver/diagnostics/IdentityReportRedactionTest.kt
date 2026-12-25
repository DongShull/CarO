package org.caro.receiver.diagnostics

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 回归：一键上报脱敏把 32 位十六进制长 ID 里连续 11 位数字误认成手机号，约 1% 的长 ID 会被打码；
 * 脱敏后的上报头必须完整保留短 ID 与长 ID，同时普通手机号仍要打码。
 */
class IdentityReportRedactionTest {
    private val shortId = "K7QX-3M9P"

    // 含 11 位手机号形态（13800138000）的合成长 ID，32 位小写十六进制；不得被 CN_MOBILE 误伤。
    private val phoneLikeLongId = "13800138000abcdef0123456789abcde"

    // 全数字合成长 ID 同样是合法十六进制，也不能被从中间截出手机号打码。
    private val allDigitsLongId = "13800138000138001380013800138000"

    @Test
    fun reportHeaderRedactionKeepsShortAndLongIdsIntact() {
        for (longId in listOf(phoneLikeLongId, allDigitsLongId)) {
            val header = IdentityReportCatalog.header(
                vehicleId = "byd-dilink3",
                vehicleClass = "dilink/vendor/dilink4",
                shortId = shortId,
                longId = longId,
                androidRelease = "13",
                sdkInt = 33,
                resolution = "1920x1080",
                appVersion = "0.3.100（3100，release）",
                protocol = "HiCar",
                reportedAt = "2026-12-25 10:00:00",
                layers = "序列号",
                degraded = false,
            )
            val redacted = SessionLogArchiver
                .redactReportContent(header.toByteArray(Charsets.UTF_8))
                .toString(Charsets.UTF_8)
            assertTrue(redacted.contains("短ID=$shortId"), redacted)
            assertTrue(redacted.contains("长ID=$longId"), redacted)
            assertTrue(redacted.contains("车型标识：byd-dilink3"), redacted)
        }
    }

    @Test
    fun redactedDiagnosticsHeaderKeepsIdentityFactsAndStillMasksPhoneNumbers() {
        val facts = listOf(
            "设备身份码" to "短ID=$shortId 长ID=$phoneLikeLongId",
            "联系电话" to "13812345678",
        )
        val rendered = DiagnosticsReport.header(facts, redacted = true)
        assertTrue(rendered.contains("短ID=$shortId"), rendered)
        assertTrue(rendered.contains("长ID=$phoneLikeLongId"), rendered)
        assertFalse(rendered.contains("13812345678"), rendered)
        assertTrue(rendered.contains("138****5678"), rendered)
    }

    @Test
    fun phoneNumberRedactionStillWorksAtNormalBoundaries() {
        val masked = DiagnosticsLogPipeline.redactSensitive("手机号=13812345678，tel:+8613800138000，结束")
        assertFalse(masked.contains("13812345678"), masked)
        assertFalse(masked.contains("13800138000"), masked)
        assertTrue(masked.contains("138****5678"), masked)
        assertTrue(masked.contains("138****8000"), masked)
    }
}

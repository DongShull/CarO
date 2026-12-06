package io.github.dongshull.caro.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 投屏期间车机高德避让纯规则测试：默认仅高德、硬禁原车语音、pm 列表幂等判定、30s 退避。 */
class BydAppYieldPolicyTest {

    @Test
    fun defaultContainsOnlyAmapAndStrictlyBlocksBydAutoVoice() {
        assertEquals(listOf("com.autonavi.amapauto"), BydAppYieldPolicy.DEFAULT_PACKAGES)
        val sanitized = BydAppYieldPolicy.sanitizePackages(
            listOf(
                "com.autonavi.amapauto",
                "com.byd.autovoice",
                "COM.BYD.AUTOVOICE",
                "com.autonavi.amapauto",
                "bad;rm -rf /",
                "",
            ),
        )
        assertEquals(listOf("com.autonavi.amapauto"), sanitized)
        assertEquals(
            listOf("com.autonavi.amapauto"),
            BydAppYieldPolicy.parsePackageList("com.byd.autovoice"),
            "仅配置被硬禁的包时必须安全回退至默认高德",
        )
    }

    @Test
    fun pmListExactPackageMatching() {
        val output = """
            package:com.autonavi.amapauto.helper
            package:com.autonavi.amapauto
            package:com.example.other
        """.trimIndent()
        assertTrue(BydAppYieldPolicy.isPackageInPmList(output, "com.autonavi.amapauto"))
        assertFalse(BydAppYieldPolicy.isPackageInPmList(output, "com.autonavi.amap"))
        assertFalse(BydAppYieldPolicy.isPackageInPmList(output, "com.byd.autovoice"))
    }

    @Test
    fun backoffSkipsOnlyInsideWindow() {
        assertTrue(BydAppYieldPolicy.shouldSkipDueToBackoff(nowMs = 10_000L, nextRetryAtMs = 30_000L))
        assertFalse(BydAppYieldPolicy.shouldSkipDueToBackoff(nowMs = 30_000L, nextRetryAtMs = 30_000L))
        assertFalse(BydAppYieldPolicy.shouldSkipDueToBackoff(nowMs = 45_000L, nextRetryAtMs = 30_000L))
    }
}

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

    @Test
    fun yieldAndRestoreDecisionsDistinguishExplicitUserIntentFromAutoRestore() {
        val all = "package:com.autonavi.amapauto\npackage:com.example.other"
        val disabled = "package:com.autonavi.amapauto"
        val noneDisabled = ""

        assertEquals(
            BydAppYieldPolicy.YieldAction.DISABLE,
            BydAppYieldPolicy.decideYieldAction("com.autonavi.amapauto", all, noneDisabled, emptySet()),
        )
        assertEquals(
            BydAppYieldPolicy.YieldAction.SKIP_ALREADY_DISABLED_BY_CARO,
            BydAppYieldPolicy.decideYieldAction("com.autonavi.amapauto", all, disabled, setOf("com.autonavi.amapauto")),
        )
        assertEquals(
            BydAppYieldPolicy.YieldAction.SKIP_DISABLED_BY_USER,
            BydAppYieldPolicy.decideYieldAction("com.autonavi.amapauto", all, disabled, emptySet()),
        )
        assertEquals(
            BydAppYieldPolicy.YieldAction.SKIP_NOT_INSTALLED,
            BydAppYieldPolicy.decideYieldAction("com.missing.app", all, noneDisabled, emptySet()),
        )

        // 自动恢复：非 CarO 停用时保留原状
        assertEquals(
            BydAppYieldPolicy.RestoreAction.SKIP_NOT_DISABLED_BY_CARO,
            BydAppYieldPolicy.decideRestoreAction("com.autonavi.amapauto", all, disabled, emptySet(), explicitUserIntent = false),
        )
        // 手动恢复：车主显式点击「恢复车机高德」覆盖来源判定，直接执行 pm enable
        assertEquals(
            BydAppYieldPolicy.RestoreAction.ENABLE,
            BydAppYieldPolicy.decideRestoreAction("com.autonavi.amapauto", all, disabled, emptySet(), explicitUserIntent = true),
        )
        assertEquals(
            BydAppYieldPolicy.RestoreAction.ALREADY_ENABLED,
            BydAppYieldPolicy.decideRestoreAction("com.autonavi.amapauto", all, noneDisabled, emptySet(), explicitUserIntent = true),
        )
    }
}

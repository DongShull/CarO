package io.github.dongshull.caro.identity

import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.identity.IdentityFixtures.ROOT
import io.github.dongshull.caro.identity.IdentityFixtures.assertNoKeyText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** 安装包里的身份参数：能用、没有、不能用。值都是合成的。 */
class IdentityResolutionTest {
    private val bundled = StoredText.Present(IdentityFixtures.json(modelId = "222222"))
    private val broken = StoredText.Present(IdentityFixtures.json().replace("\"format\": 1", "\"format\": 9"))

    @Test
    fun bundledCopyIsLoaded() {
        val loaded = assertIs<IdentityLoader.Result.Loaded>(IdentityResolution.resolve(bundled))
        assertEquals("222222", loaded.assets.host.modelId)
    }

    @Test
    fun missingWhenTheFileIsAbsent() {
        assertSame(IdentityLoader.Result.Missing, IdentityResolution.resolve(StoredText.Absent))
    }

    @Test
    fun brokenOrUnreadableFileIsReported() {
        assertIs<IdentityLoader.Result.Invalid>(IdentityResolution.resolve(broken))
        val unreadable = assertIs<IdentityLoader.Result.Invalid>(IdentityResolution.resolve(StoredText.Unreadable("读出错")))
        assertEquals("读出错", unreadable.reason)
    }

    @Test
    fun invalidReasonNeverContainsKeyMaterial() {
        // JSON 在密钥后面断掉：解析器的内部异常里可能带原文，交出来的说明里不能有。
        val json = IdentityFixtures.json()
        val truncated = json.substring(0, json.indexOf("constA"))
        val invalid = assertIs<IdentityLoader.Result.Invalid>(IdentityResolution.resolve(StoredText.Present(truncated)))
        assertNoKeyText(invalid.reason, ROOT)
        assertNoKeyText(StoredText.Present(json).toString(), ROOT)
    }

    @Test
    fun bundledReadIsSkippedWhenDisabled() {
        var called = false
        val result = IdentityResolution.resolveBundled(allowBundled = false) {
            called = true
            bundled
        }
        assertSame(IdentityLoader.Result.Missing, result)
        assertEquals(false, called)
    }

    @Test
    fun bundledReadLoadsWhenEnabled() {
        val loaded = assertIs<IdentityLoader.Result.Loaded>(
            IdentityResolution.resolveBundled(allowBundled = true) { bundled },
        )
        assertEquals("222222", loaded.assets.host.modelId)
    }

    @Test
    fun debugFallsBackToBundleUntilAValidExternalSelection() {
        val logs = mutableListOf<String>()
        val session = IdentitySession(debug = true) { logs += it }
        val initial = assertIs<IdentityLoader.Result.Loaded>(session.load { bundled })
        assertEquals(false, session.select(broken))
        assertSame(initial, session.load { error("must use cached bundle") })
        assertEquals(true, session.select(StoredText.Present(IdentityFixtures.json())))
        val selected = session.load { error("must not reload bundled asset") }
        assertIs<IdentityLoader.Result.Loaded>(selected)
        assertEquals(false, initial === selected)
        assertEquals(listOf(
            "HiCar 身份来源=debug 内置测试身份 加载成功",
            "HiCar 身份来源=外部文件 加载失败，解析失败",
            "HiCar 身份来源=外部文件 加载成功",
        ), logs)
    }

    @Test
    fun externalSelectionBeforeStartupSkipsBundleInBothVariants() {
        for (debug in listOf(true, false)) {
            val session = IdentitySession(debug) {}
            assertEquals(true, session.select(bundled))
            assertIs<IdentityLoader.Result.Loaded>(session.load { error("unexpected asset read") })
        }
    }

    @Test
    fun releaseLoadsBundledIdentityAndAllowsExternalOverride() {
        val logs = mutableListOf<String>()
        val session = IdentitySession(debug = false) { logs += it }
        val initial = assertIs<IdentityLoader.Result.Loaded>(session.load { bundled })
        assertEquals("222222", initial.assets.host.modelId)
        assertEquals(false, session.select(broken))
        assertSame(initial, session.load { error("must use cached bundle") })
        assertEquals(true, session.select(StoredText.Present(IdentityFixtures.json())))
        val selected = assertIs<IdentityLoader.Result.Loaded>(session.load { error("must not reload bundled asset") })
        assertEquals(false, initial === selected)
        assertEquals(listOf(
            "HiCar 身份来源=安装包内置身份 加载成功",
            "HiCar 身份来源=外部文件 加载失败，解析失败",
            "HiCar 身份来源=外部文件 加载成功",
        ), logs)
    }

    @Test
    fun missingBundledAssetStillAllowsExternalSelectionInBothVariants() {
        for (debug in listOf(true, false)) {
            val logs = mutableListOf<String>()
            val session = IdentitySession(debug) { logs += it }
            assertSame(IdentityLoader.Result.Missing, session.load { StoredText.Absent })
            assertEquals(true, session.select(bundled))
            assertIs<IdentityLoader.Result.Loaded>(session.load { error("must use selection") })
            val expectedSource = if (debug) "debug 内置测试身份" else "安装包内置身份"
            assertEquals(listOf(
                "HiCar 身份来源=$expectedSource 加载失败，缺文件",
                "HiCar 身份来源=外部文件 加载成功",
            ), logs)
        }
    }

    @Test
    fun diagnosticsExposeOnlySourceStatusAndKnownFieldNames() {
        val logs = mutableListOf<String>()
        val session = IdentitySession(true) { logs += it }
        session.load { StoredText.Absent }
        session.select(StoredText.Present("{}"))
        session.select(StoredText.Unreadable("untrusted exception details"))
        assertEquals(listOf(
            "HiCar 身份来源=debug 内置测试身份 加载失败，缺文件",
            "HiCar 身份来源=外部文件 加载失败，缺少字段 format",
            "HiCar 身份来源=外部文件 加载失败，解析失败",
        ), logs)
    }
}

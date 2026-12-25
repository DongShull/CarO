package org.caro.receiver.identity

import org.caro.receiver.platform.identity.CaroIdentityCode
import org.caro.receiver.platform.identity.ResolvedIdentityMaterials
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val PERSISTED_FALLBACK = "6f1a2b3c-1111-2222-3333-444455556666"

/**
 * 车机身份码的兜底决策（[resolveIdentityCode]）。值全是合成的，不是任何真实设备的取值。
 *
 * 回归的问题：旧实现在「读取原料失败」「计算失败」两条异常路径上各自 `UUID.randomUUID()` 现生成降级 ID，
 * 每次启动身份码都不一样，违背「重装/覆盖升级不变、按短 ID 拎日志」。
 * 现在：异常兜底一律用已持久化的随机降级 ID；连它都拿不到才现生成，并且必须被标记出来、由调用方打降级日志。
 */
class DeviceIdentityFallbackTest {

    private companion object {
        /** 模拟 `UUID.randomUUID()`：全局递增，任意两次现生成给出的 ID 都不同，哪怕发生在不同的启动里。 */
        var ephemeralSequence = 0
    }

    /** 一次「启动」：数得清各个读取动作被调了几次，而且现生成的临时随机 ID 每次都不一样。 */
    private class Startup(
        private val readMaterials: () -> ResolvedIdentityMaterials,
        private val readPersistedFallbackId: () -> String = { PERSISTED_FALLBACK },
        private val rememberedLayer: CaroIdentityCode.Layer? = null,
    ) {
        var persistedReads = 0
            private set
        var ephemeralGenerations = 0
            private set

        /** 本次启动现生成的临时随机 ID；没有现生成过时为 null。 */
        var ephemeralId: String? = null
            private set

        fun run(): DeviceIdentityResolution = resolveIdentityCode(
            readMaterials = readMaterials,
            readPersistedFallbackId = {
                persistedReads++
                readPersistedFallbackId()
            },
            ephemeralFallbackId = {
                val generated = "c0ffee00-0000-4000-8000-" + ephemeralSequence++.toString().padStart(12, '0')
                ephemeralGenerations++
                ephemeralId = generated
                generated
            },
            rememberedLayer = rememberedLayer,
        )
    }

    private fun failingRead(error: Exception): () -> ResolvedIdentityMaterials = { throw error }

    private fun assertDegradedOn(
        result: DeviceIdentityResolution,
        fallbackId: String,
    ) {
        assertTrue(result.code.degraded)
        assertEquals(listOf(CaroIdentityCode.Layer.RANDOM_FALLBACK), result.code.layers)
        assertEquals(CaroIdentityCode.compute(CaroIdentityCode.Materials(), fallbackId), result.code)
    }

    @Test
    fun normalPathUsesTheMaterialsAndTouchesNoFallbackStorage() {
        val materials = CaroIdentityCode.Materials(serial = "SN-ABC-123", androidId = "abcdef0123456789")
        val startup = Startup(readMaterials = { ResolvedIdentityMaterials(materials, PERSISTED_FALLBACK) })
        val result = startup.run()

        assertEquals(CaroIdentityCode.compute(materials, PERSISTED_FALLBACK), result.code)
        assertEquals(listOf(CaroIdentityCode.Layer.SERIAL), result.code.layers)
        assertFalse(result.code.degraded)
        assertFalse(result.usedEphemeralFallback)
        assertEquals(emptyList<String>(), result.failures)
        assertEquals(0, startup.persistedReads) // 正常路径不额外读写一次降级 ID
        assertEquals(0, startup.ephemeralGenerations)
    }

    @Test
    fun materialReadFailureUsesThePersistedFallbackIdOnEveryStartup() {
        // 回归：读原料抛异常。两次启动都落到同一个已持久化降级 ID，一次都不许现生成。
        val first = Startup(failingRead(IllegalStateException("合成故障：原料读取失败")))
        val second = Startup(failingRead(IllegalStateException("合成故障：原料读取失败")))
        val firstResult = first.run()
        val secondResult = second.run()

        for (result in listOf(firstResult, secondResult)) {
            assertDegradedOn(result, PERSISTED_FALLBACK)
            assertFalse(result.usedEphemeralFallback)
        }
        assertEquals(firstResult.code, secondResult.code)
        assertEquals(0, first.ephemeralGenerations)
        assertEquals(0, second.ephemeralGenerations)
        assertEquals(listOf("读取安卓身份原料失败（IllegalStateException），改用随机降级身份"), firstResult.failures)
    }

    @Test
    fun computeFailureFallsBackToThePersistedIdInsteadOfGeneratingANewOne() {
        // 回归点：旧实现在「计算失败」这里 UUID.randomUUID() 现生成，两次启动的身份码不同。
        // 计算是纯函数，现实中只可能因为降级 ID 是坏值而失败：这里让原料读取带回一个全 0 的降级 ID。
        val first = Startup(readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(), "0000") })
        val second = Startup(readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(), "0000") })
        val firstResult = first.run()
        val secondResult = second.run()

        for (result in listOf(firstResult, secondResult)) {
            assertDegradedOn(result, PERSISTED_FALLBACK)
            assertFalse(result.usedEphemeralFallback)
        }
        assertEquals(firstResult.code, secondResult.code)
        assertEquals(1, first.persistedReads) // 计算失败后确实去取了已持久化的降级 ID
        assertEquals(0, first.ephemeralGenerations)
        assertEquals(listOf("身份码计算失败（IllegalArgumentException），退回随机降级身份"), firstResult.failures)
    }

    @Test
    fun ephemeralIdIsUsedOnlyWhenEvenThePersistedFallbackIsUnavailable() {
        // 连已持久化的降级 ID 都拿不到：允许现生成，但必须被标记，由调用方打「不保证跨启动一致」的降级日志。
        fun startup() = Startup(
            readMaterials = failingRead(IllegalStateException("合成故障：原料读取失败")),
            readPersistedFallbackId = { throw RuntimeException("合成故障：降级 ID 存储不可用") },
        )
        val first = startup()
        val second = startup()
        val firstResult = first.run()
        val secondResult = second.run()

        assertTrue(firstResult.usedEphemeralFallback)
        assertTrue(secondResult.usedEphemeralFallback)
        assertDegradedOn(firstResult, assertNotNull(first.ephemeralId))
        assertDegradedOn(secondResult, assertNotNull(second.ephemeralId))
        assertNotEquals(first.ephemeralId, second.ephemeralId)
        // 如实固定：这种情况下两次启动的身份码确实不一样，所以上面那个标记和对应的降级日志不能少。
        assertNotEquals(firstResult.code.longId, secondResult.code.longId)
        assertEquals(
            listOf(
                "读取安卓身份原料失败（IllegalStateException），改用随机降级身份",
                "读取已持久化的随机降级 ID 失败（RuntimeException）",
            ),
            firstResult.failures,
        )
    }

    @Test
    fun blankPersistedFallbackIdCountsAsUnavailable() {
        for (blank in listOf("", "   ")) {
            val startup = Startup(
                readMaterials = failingRead(IllegalStateException("合成故障：原料读取失败")),
                readPersistedFallbackId = { blank },
            )
            val result = startup.run()
            assertTrue(result.usedEphemeralFallback, "空白降级 ID 应视为拿不到：'$blank'")
            assertDegradedOn(result, assertNotNull(startup.ephemeralId))
            // 空白值不该被拿去算，所以不该多出一条「身份码计算失败」。
            assertEquals(listOf("读取安卓身份原料失败（IllegalStateException），改用随机降级身份"), result.failures)
        }
    }

    @Test
    fun badPersistedFallbackIdIsNeverUsedAsTheIdentity() {
        // 存储里的降级 ID 自己就是坏值（全 0）：不许拿它算完事，退到临时随机 ID 并标记。
        val startup = Startup(
            readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(), "0000") },
            readPersistedFallbackId = { "00000000" },
        )
        val result = startup.run()
        assertTrue(result.usedEphemeralFallback)
        assertDegradedOn(result, assertNotNull(startup.ephemeralId))
        assertEquals(
            listOf(
                "身份码计算失败（IllegalArgumentException），退回随机降级身份",
                "身份码计算失败（IllegalArgumentException），退回随机降级身份",
            ),
            result.failures,
        )
    }

    @Test
    fun failureNotesCarryOnlyTheExceptionClassNeverItsMessageOrAnyRawValue() {
        // 系统 API 的异常消息可能带着原料原文。失败原因只许有环节名和异常类名，日志拿它去记是安全的。
        val result = Startup(
            readMaterials = failingRead(IllegalStateException("synthetic raw serial=SN-LEAK-MARKER-4T9 android=ff00ff00ff00ff00")),
            readPersistedFallbackId = { throw UnsupportedOperationException("synthetic path=/synthetic/store/fallback-id.txt") },
        ).run()
        val notes = result.failures.joinToString("\n")
        assertEquals(2, result.failures.size)
        assertTrue(notes.contains("IllegalStateException"))
        assertTrue(notes.contains("UnsupportedOperationException"))
        for (rawText in listOf("SN-LEAK-MARKER-4T9", "ff00ff00ff00ff00", "/synthetic/store", "fallback-id.txt", "synthetic")) {
            assertFalse(notes.contains(rawText), "失败原因里不该出现异常消息或原始值")
        }
    }

    @Test
    fun resolutionNeverCarriesRawMaterialValues() {
        val marker = "SYNTHETIC-RAW-SERIAL-7Q2X"
        val byMaterials = Startup(
            readMaterials = {
                ResolvedIdentityMaterials(CaroIdentityCode.Materials(serial = marker), PERSISTED_FALLBACK)
            },
        ).run()
        val byFallback = Startup(
            readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(), PERSISTED_FALLBACK) },
        ).run()
        for (result in listOf(byMaterials, byFallback)) {
            val visible = result.toString() + result.code.layersSummary
            assertFalse(visible.contains(marker))
            assertFalse(visible.contains(marker.lowercase()))
            assertFalse(visible.contains(PERSISTED_FALLBACK))
        }
    }

    // ---- 层级记忆：记住的层优先；读不到才降级；降级存储出问题不丢主原料 ----

    private val everyLayer = CaroIdentityCode.Materials(
        serial = "SN-ABC-123",
        androidId = "abcdef0123456789",
        widevineId = "widevine-device-id",
    )

    @Test
    fun rememberedLayerIsPreferredOnLaterStartups() {
        // 回归：首启时序列号读不到、选中 Widevine 并记住；后来序列号读得到了，也不该换层、不该换 ID。
        val startup = Startup(
            readMaterials = { ResolvedIdentityMaterials(everyLayer, PERSISTED_FALLBACK) },
            rememberedLayer = CaroIdentityCode.Layer.WIDEVINE,
        )
        val result = startup.run()
        assertEquals(listOf(CaroIdentityCode.Layer.WIDEVINE), result.code.layers)
        assertEquals(CaroIdentityCode.Layer.WIDEVINE, result.rememberedLayer)
        assertFalse(result.rememberedMissed)
        assertFalse(result.code.degraded)
        assertEquals(CaroIdentityCode.compute(CaroIdentityCode.Materials(widevineId = "widevine-device-id")), result.code)
    }

    @Test
    fun rememberedLayerThatWentUnreadableFallsBackToTheNextLayerAndSaysSo() {
        val startup = Startup(
            readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(androidId = "abcdef0123456789"), PERSISTED_FALLBACK) },
            rememberedLayer = CaroIdentityCode.Layer.WIDEVINE,
        )
        val result = startup.run()
        assertTrue(result.rememberedMissed)
        assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), result.code.layers)
        assertFalse(result.code.degraded)
        // 下次启动带着新层当记忆：沿用，不再报失效。
        val next = Startup(
            readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(androidId = "abcdef0123456789"), PERSISTED_FALLBACK) },
            rememberedLayer = CaroIdentityCode.Layer.ANDROID_ID,
        ).run()
        assertFalse(next.rememberedMissed)
        assertEquals(result.code, next.code)
    }

    @Test
    fun unreadableRememberedLayerDegradesWhenNothingElseIsReadable() {
        val startup = Startup(
            readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(), PERSISTED_FALLBACK) },
            rememberedLayer = CaroIdentityCode.Layer.WIDEVINE,
        )
        val result = startup.run()
        assertTrue(result.rememberedMissed)
        assertDegradedOn(result, PERSISTED_FALLBACK)
        assertEquals(0, startup.ephemeralGenerations)
    }

    @Test
    fun materialReadFailureNeverClaimsTheRememberedLayerWasMissed() {
        // 原料根本没读到，无从判断记住的层还在不在：不能谎报「记住的层失效」。
        val result = Startup(
            readMaterials = failingRead(IllegalStateException("合成故障：原料读取失败")),
            rememberedLayer = CaroIdentityCode.Layer.WIDEVINE,
        ).run()
        assertFalse(result.rememberedMissed)
        assertEquals(CaroIdentityCode.Layer.WIDEVINE, result.rememberedLayer)
        assertDegradedOn(result, PERSISTED_FALLBACK)
    }

    @Test
    fun randomFallbackIsNeverTreatedAsARememberedLayer() {
        val result = Startup(
            readMaterials = { ResolvedIdentityMaterials(everyLayer, PERSISTED_FALLBACK) },
            rememberedLayer = CaroIdentityCode.Layer.RANDOM_FALLBACK,
        ).run()
        assertEquals(null, result.rememberedLayer)
        assertFalse(result.rememberedMissed)
        assertEquals(listOf(CaroIdentityCode.Layer.SERIAL), result.code.layers)
    }

    @Test
    fun fallbackIdStorageFailureDoesNotDiscardGoodMaterials() {
        // 回归：降级 ID 的存储出问题时，读取层把降级 ID 留空交上来；已经读到的有效主原料必须照常生效，
        // 不能因为降级 ID 没拿到就整份原料作废、变成降级身份。
        val materials = CaroIdentityCode.Materials(serial = "SN-ABC-123", androidId = "abcdef0123456789")
        val startup = Startup(readMaterials = { ResolvedIdentityMaterials(materials, "") })
        val result = startup.run()

        assertEquals(CaroIdentityCode.compute(materials), result.code)
        assertEquals(listOf(CaroIdentityCode.Layer.SERIAL), result.code.layers)
        assertFalse(result.code.degraded)
        assertFalse(result.usedEphemeralFallback)
        assertEquals(emptyList<String>(), result.failures)
        assertEquals(0, startup.persistedReads)
        assertEquals(0, startup.ephemeralGenerations)
    }

    @Test
    fun blankFallbackIdWithNoGoodMaterialsStillDegradesOnThePersistedId() {
        val startup = Startup(readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(), "") })
        val result = startup.run()
        assertDegradedOn(result, PERSISTED_FALLBACK)
        assertFalse(result.usedEphemeralFallback)
        assertEquals(1, startup.persistedReads)
        assertEquals(0, startup.ephemeralGenerations)
        // 降级 ID 留空不是「计算失败」，不该多出一条计算失败的记录。
        assertEquals(emptyList<String>(), result.failures)
    }

    @Test
    fun rememberedLayerCountsAsMissedWhenMaterialsWereReadButNothingWasUsable() {
        // 原料读到了、主原料全缺、降级 ID 又留空：算法这一步抛了异常，拿不到它的判定，
        // 但「主原料全缺」本身就说明记住的层没读到，必须如实标成失效。
        val result = Startup(
            readMaterials = { ResolvedIdentityMaterials(CaroIdentityCode.Materials(), "") },
            rememberedLayer = CaroIdentityCode.Layer.WIDEVINE,
        ).run()
        assertTrue(result.rememberedMissed)
        assertEquals(CaroIdentityCode.Layer.WIDEVINE, result.rememberedLayer)
        assertDegradedOn(result, PERSISTED_FALLBACK)
    }
}

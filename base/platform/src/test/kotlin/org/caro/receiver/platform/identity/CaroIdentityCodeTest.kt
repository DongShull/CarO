package org.caro.receiver.platform.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 身份码算法（caro-id-v2，层级择一）。原料全是合成值，不是任何真实设备的取值。
 *
 * 回归的问题：v1 把序列号 / Android ID / Widevine / 主板·硬件·型号全部拼进哈希，
 * 任一原料这次读得到、下次读不到（系统升级后没权限读序列号、Widevine 偶发失败、型号字符串变化），
 * 长 ID 和短 ID 整体都变，违背「重装/覆盖升级不变、按短 ID 拎日志」；坏值不过滤，多台车读到同一个坏值会撞号。
 */
class CaroIdentityCodeTest {

    private val syntheticSerial = "SN-ABC-123"
    private val syntheticAndroidId = "abcdef0123456789"
    private val syntheticWidevineId = "widevine-device-id"
    private val persistedFallback = "6f1a2b3c-1111-2222-3333-444455556666"
    private val otherPersistedFallback = "7a8b9c0d-1111-2222-3333-444455556666"

    private val everyLayer = CaroIdentityCode.Materials(
        serial = syntheticSerial,
        androidId = syntheticAndroidId,
        widevineId = syntheticWidevineId,
        board = "dilink",
        hardware = "vendor",
        model = "DiLink4",
    )

    private fun assertId(result: CaroIdentityCode.Result, longId: String, shortId: String) {
        assertEquals(longId, result.longId)
        assertEquals(shortId, result.shortId)
    }

    // ---- 格式、确定性、规范化、期望向量 ----

    @Test
    fun sameMaterialsAlwaysProduceSameLongAndShortId() {
        val a = CaroIdentityCode.compute(everyLayer)
        val b = CaroIdentityCode.compute(everyLayer)
        assertEquals(a, b)
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a.longId), a.longId)
        assertTrue(Regex("^[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}$").matches(a.shortId), a.shortId)
    }

    @Test
    fun normalizationIgnoresCaseAndWhitespace() {
        val a = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(
                serial = "  sn-abc-123 ",
                androidId = "ABCDEF0123456789",
                widevineId = "widevine-device-id",
                board = "  DiLink ",
                hardware = "VENDOR ",
                model = " dilink4 ",
            ),
        )
        val b = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(
                serial = "SN-ABC-123",
                androidId = "abcdef0123456789",
                widevineId = "Widevine-Device-Id",
                board = "dilink",
                hardware = "vendor",
                model = "DiLink4",
            ),
        )
        assertEquals(a, b)
    }

    @Test
    fun normalizationFoldsInnerWhitespaceAndKeepsItDistinctFromNoWhitespace() {
        // 规范化规则从 v1 起没变，ID 稳定靠它：连续空白（含制表符）折叠成一个空格，`|` 归一为 `/`；
        // 但内部空白不会被删掉，和没有空白的值仍是两个不同的身份。期望值同样由独立实现算出。
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = "SN  ABC \t 123")), "0e13a02838610f98bb29ddf5f80a23e1", "ZX4H-9DCB")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = "sn abc 123")), "0e13a02838610f98bb29ddf5f80a23e1", "ZX4H-9DCB")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = "SN|ABC-123")), "9ef4663567698b7b510fecde63767cb6", "ACFA-DBXA")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = "SN/ABC-123")), "9ef4663567698b7b510fecde63767cb6", "ACFA-DBXA")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = "SNABC123")), "b161503394692a7051a369bf57202cf7", "76QD-PPQ7")
    }

    @Test
    fun knownAnswersUnderV2Prefix() {
        // 期望值由独立实现（Python hashlib）按规范算出，并用 sha256sum 交叉核对过，不是拿本函数的输出回填。
        // 以后谁动了前缀、择一顺序、键名、规范化或长/短 ID 的取法，这里都会变红。
        assertEquals("caro-id-v2|", CaroIdentityCode.VERSION_PREFIX)
        assertId(CaroIdentityCode.compute(everyLayer), "7670df9eb9c7d937303b8e5336aa2660", "KUCL-G3Y5")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(widevineId = syntheticWidevineId)), "bbf9e6e5ccfdcc083c534ae3469ea209", "NFYU-9V3B")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(androidId = syntheticAndroidId)), "a55af22602f93303c53d48609f143169", "YF4Y-56TA")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(), persistedFallback), "755d9165b7db3f8fc15dd1e58879e4d7", "V6Z4-GBTV")
        assertId(CaroIdentityCode.compute(CaroIdentityCode.Materials(), otherPersistedFallback), "f8f3ace56789061a7766dca2147b8b6b", "KG9E-DZM9")
    }

    // ---- 层级择一 ----

    @Test
    fun serialWinsWhenEveryLayerIsReadable() {
        val result = CaroIdentityCode.compute(everyLayer)
        assertEquals(listOf(CaroIdentityCode.Layer.SERIAL), result.layers)
        assertEquals("序列号", result.layersSummary)
        assertFalse(result.degraded)
        assertEquals(CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = syntheticSerial)), result)
    }

    @Test
    fun otherLayersAppearingOrDisappearingNeverChangesASerialBasedId() {
        // 回归：选中序列号这一层后，Widevine 偶发失败、Android ID 读不读得到、读成坏值，都不该动 ID。
        val reference = CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = syntheticSerial))
        assertEquals(reference, CaroIdentityCode.compute(everyLayer))
        assertEquals(reference, CaroIdentityCode.compute(everyLayer.copy(widevineId = null)))
        assertEquals(reference, CaroIdentityCode.compute(everyLayer.copy(androidId = null)))
        assertEquals(reference, CaroIdentityCode.compute(everyLayer.copy(widevineId = "0000000000000000", androidId = "9774d56d682e549c")))
        assertEquals(
            reference,
            CaroIdentityCode.compute(everyLayer.copy(widevineId = null, androidId = null, board = null, hardware = null, model = null)),
        )
    }

    @Test
    fun widevineIsChosenWhenSerialIsMissing() {
        val withWidevine = CaroIdentityCode.Materials(
            androidId = syntheticAndroidId,
            widevineId = syntheticWidevineId,
            board = "b",
            hardware = "h",
            model = "m",
        )
        val result = CaroIdentityCode.compute(withWidevine)
        assertEquals(listOf(CaroIdentityCode.Layer.WIDEVINE), result.layers)
        assertFalse(result.degraded)
        // 回归：落到 Widevine 这一层后，Android ID 消失、Build 字段变化，ID 都不变。
        assertEquals(result, CaroIdentityCode.compute(CaroIdentityCode.Materials(widevineId = syntheticWidevineId)))
        assertEquals(result, CaroIdentityCode.compute(withWidevine.copy(androidId = null, model = "OtherModel")))
    }

    @Test
    fun androidIdAloneGivesAStableId() {
        val first = CaroIdentityCode.compute(CaroIdentityCode.Materials(androidId = syntheticAndroidId))
        val second = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(androidId = syntheticAndroidId, board = "x", hardware = "y", model = "z"),
            fallbackId = persistedFallback,
        )
        assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), first.layers)
        assertFalse(first.degraded)
        assertEquals(first, second)
    }

    @Test
    fun eachLayerYieldsADifferentId() {
        // 层级择一的固有特性，如实固定：同一台车如果「选中的那一层」变了，ID 就会变。
        val bySerial = CaroIdentityCode.compute(everyLayer)
        val byWidevine = CaroIdentityCode.compute(CaroIdentityCode.Materials(androidId = syntheticAndroidId, widevineId = syntheticWidevineId))
        val byAndroid = CaroIdentityCode.compute(CaroIdentityCode.Materials(androidId = syntheticAndroidId))
        val byFallback = CaroIdentityCode.compute(CaroIdentityCode.Materials(), persistedFallback)
        val longIds = listOf(bySerial, byWidevine, byAndroid, byFallback).map { it.longId }
        val shortIds = listOf(bySerial, byWidevine, byAndroid, byFallback).map { it.shortId }
        assertEquals(4, longIds.distinct().size)
        assertEquals(4, shortIds.distinct().size)
    }

    // ---- 坏原料：命中即跳到下一层 ----

    @Test
    fun allZeroSerialFallsThroughToTheNextLayer() {
        for (zeros in listOf("0", "00000000", "0000000000000000", "0".repeat(64), "0 0 0 0")) {
            val result = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(serial = zeros, widevineId = syntheticWidevineId, androidId = syntheticAndroidId),
            )
            assertEquals(listOf(CaroIdentityCode.Layer.WIDEVINE), result.layers, "全 0 序列号应跳过：$zeros")
        }
    }

    @Test
    fun allFWidevineFallsThroughToTheNextLayer() {
        for (fs in listOf("ffff", "FFFFFFFF", "ffffffffffffffff", "f".repeat(64), "ff ff ff ff")) {
            val result = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(widevineId = fs, androidId = syntheticAndroidId),
            )
            assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), result.layers, "全 f 的 Widevine 应跳过：$fs")
        }
    }

    @Test
    fun knownBadAndroidIdIsSkipped() {
        for (bad in listOf("9774d56d682e549c", "9774D56D682E549C")) {
            val result = CaroIdentityCode.compute(CaroIdentityCode.Materials(androidId = bad), persistedFallback)
            assertTrue(result.degraded, "已知坏 Android ID 应跳过：$bad")
            assertEquals(listOf(CaroIdentityCode.Layer.RANDOM_FALLBACK), result.layers)
        }
    }

    @Test
    fun placeholderStringsAreSkipped() {
        for (placeholder in listOf("unknown", "UNKNOWN", "Unknown", "null", "NULL", " null ")) {
            val result = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(serial = placeholder, widevineId = placeholder, androidId = syntheticAndroidId),
            )
            assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), result.layers, "占位串应跳过：'$placeholder'")
        }
    }

    @Test
    fun tooShortValuesAreSkipped() {
        for (shortRaw in listOf("a", "ab", "abc", "12", "a b", "", "   ")) {
            val result = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(serial = shortRaw, widevineId = shortRaw, androidId = syntheticAndroidId),
            )
            assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), result.layers, "过短值应跳过：'$shortRaw'")
        }
        // 去掉空白后刚好 4 个字符是可用下限。
        assertEquals(
            listOf(CaroIdentityCode.Layer.SERIAL),
            CaroIdentityCode.compute(CaroIdentityCode.Materials(serial = "AB CD", androidId = syntheticAndroidId)).layers,
        )
    }

    @Test
    fun allPrimaryIdsBadUsesPersistedRandomFallbackAndMarksDegraded() {
        val allBad = CaroIdentityCode.Materials(
            serial = "0000000000000000",
            androidId = "9774d56d682e549c",
            widevineId = "f".repeat(64),
            board = "b",
            hardware = "h",
            model = "m",
        )
        val a = CaroIdentityCode.compute(allBad, persistedFallback)
        val b = CaroIdentityCode.compute(CaroIdentityCode.Materials(), persistedFallback)
        val other = CaroIdentityCode.compute(allBad, otherPersistedFallback)
        assertTrue(a.degraded)
        assertEquals(listOf(CaroIdentityCode.Layer.RANDOM_FALLBACK), a.layers)
        assertEquals("随机降级", a.layersSummary)
        assertEquals(a, b) // 坏值与缺失等价
        assertNotEquals(a.longId, other.longId) // 两台车各自的持久化降级 ID 不同，不撞号
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a.longId))
        assertTrue(Regex("^[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}$").matches(a.shortId))
    }

    @Test
    fun missingOrBadFallbackWhenAllPrimaryAreBadFailsLoudly() {
        for (bad in listOf("", " ", "00000000", "unknown", "abc")) {
            val error = assertFailsWith<IllegalArgumentException> {
                CaroIdentityCode.compute(CaroIdentityCode.Materials(), fallbackId = bad)
            }
            assertEquals("主标识原料全缺且没有可用的随机降级 ID", error.message)
        }
    }

    @Test
    fun badFallbackDoesNotMatterWhenAPrimaryLayerIsUsable() {
        assertEquals(CaroIdentityCode.compute(everyLayer), CaroIdentityCode.compute(everyLayer, "0000"))
    }

    @Test
    fun twoHeadUnitsThatOnlyShareBadValuesDoNotCollide() {
        // 回归：两台同型号车序列号都读成全 0、Widevine 都是全 f、Android ID 都是同一个已知坏值。
        // v1 把这些坏值连同主板/硬件/型号一起拼进哈希，两台车的原料一模一样，撞号；
        // v2 跳过坏值，各用各的持久化降级 ID。
        val shared = CaroIdentityCode.Materials(
            serial = "0000000000000000",
            widevineId = "f".repeat(64),
            androidId = "9774d56d682e549c",
            board = "dilink",
            hardware = "vendor",
            model = "DiLink4",
        )
        val headUnitA = CaroIdentityCode.compute(shared, persistedFallback)
        val headUnitB = CaroIdentityCode.compute(shared, otherPersistedFallback)
        assertTrue(headUnitA.degraded && headUnitB.degraded)
        assertNotEquals(headUnitA.longId, headUnitB.longId)
        assertNotEquals(headUnitA.shortId, headUnitB.shortId)
    }

    @Test
    fun twoHeadUnitsSharingABadSerialUseTheirOwnNextLayer() {
        // 两台车序列号都是全 0：一台读得到 Widevine、一台只有 Android ID，各取各的下一层，不会算成同一台车。
        val headUnitA = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(serial = "0000000000000000", widevineId = "widevine-unit-a", androidId = "android-unit-a"),
        )
        val headUnitB = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(serial = "0000000000000000", androidId = "android-unit-b"),
        )
        assertEquals(listOf(CaroIdentityCode.Layer.WIDEVINE), headUnitA.layers)
        assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), headUnitB.layers)
        assertNotEquals(headUnitA.longId, headUnitB.longId)
        assertNotEquals(headUnitA.shortId, headUnitB.shortId)
    }

    // ---- 主板/硬件/型号、车型标签不进哈希 ----

    @Test
    fun boardHardwareAndModelNeverAffectTheId() {
        // 回归：v1 把 Build 主板/硬件/型号拼进哈希，系统升级后型号字符串一变 ID 就跟着变，同型号的车还共用一段原料。
        val reference = CaroIdentityCode.compute(everyLayer)
        for (other in listOf(
            everyLayer.copy(board = "other-board"),
            everyLayer.copy(hardware = "other-hardware"),
            everyLayer.copy(model = "OtherModel"),
            everyLayer.copy(board = null, hardware = null, model = null),
            everyLayer.copy(board = "", hardware = "  ", model = "unknown"),
        )) {
            assertEquals(reference, CaroIdentityCode.compute(other))
        }
        // 主原料全缺、只剩 Build 字段时也不拿它们凑身份，照样降级，且与「什么都没有」相同。
        val buildOnly = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(board = "dilink", hardware = "vendor", model = "DiLink4"),
            persistedFallback,
        )
        assertTrue(buildOnly.degraded)
        assertEquals(CaroIdentityCode.compute(CaroIdentityCode.Materials(), persistedFallback), buildOnly)
        for (layer in CaroIdentityCode.Layer.entries) {
            assertFalse(layer.label.contains("主板"), "Build 字段不该再有对应的身份层级：${layer.label}")
        }
    }

    // ---- 层级记忆：记住的层优先沿用；读不到才回到默认优先级 ----

    @Test
    fun rememberedLayerWinsEvenWhenAHigherLayerBecomesReadable() {
        // 回归：首启时序列号读不到、选中 Widevine 并记住；后来系统升级后序列号读得到了，也不该换层。
        val result = CaroIdentityCode.resolve(everyLayer, persistedFallback, CaroIdentityCode.Layer.WIDEVINE)
        assertEquals(listOf(CaroIdentityCode.Layer.WIDEVINE), result.code.layers)
        assertEquals(CaroIdentityCode.compute(CaroIdentityCode.Materials(widevineId = syntheticWidevineId)), result.code)
        assertFalse(result.rememberedMissed)
        assertEquals(CaroIdentityCode.Layer.WIDEVINE, result.selected)
    }

    @Test
    fun rememberedLayerKeepsTheIdWhenOtherLayersDisappear() {
        // 回归：记住 Widevine 后，Android ID 这次读得到、下次读不到，都不该动 ID。
        val result = CaroIdentityCode.resolve(everyLayer, persistedFallback, CaroIdentityCode.Layer.WIDEVINE)
        assertEquals(result.code, CaroIdentityCode.resolve(everyLayer.copy(androidId = null), persistedFallback, CaroIdentityCode.Layer.WIDEVINE).code)
        assertEquals(result.code, CaroIdentityCode.resolve(everyLayer.copy(serial = null), persistedFallback, CaroIdentityCode.Layer.WIDEVINE).code)
        assertEquals(result.code, CaroIdentityCode.resolve(everyLayer.copy(widevineId = syntheticWidevineId.uppercase()), persistedFallback, CaroIdentityCode.Layer.WIDEVINE).code)
    }

    @Test
    fun unreadableRememberedLayerFallsBackToTheHighestReadableLayerAndIsMarked() {
        // 记住 Widevine，这次读不到：回到默认优先级，从最高的可用层重新选，并标出来让上层记日志、更新记忆。
        val serialStillThere = CaroIdentityCode.resolve(everyLayer.copy(widevineId = null), persistedFallback, CaroIdentityCode.Layer.WIDEVINE)
        assertTrue(serialStillThere.rememberedMissed)
        assertEquals(listOf(CaroIdentityCode.Layer.SERIAL), serialStillThere.code.layers)
        assertEquals(CaroIdentityCode.Layer.SERIAL, serialStillThere.selected)

        val onlyAndroidLeft = CaroIdentityCode.resolve(
            CaroIdentityCode.Materials(widevineId = "f".repeat(64), androidId = syntheticAndroidId),
            persistedFallback,
            CaroIdentityCode.Layer.WIDEVINE,
        )
        assertTrue(onlyAndroidLeft.rememberedMissed)
        assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), onlyAndroidLeft.code.layers)
        assertEquals(CaroIdentityCode.Layer.ANDROID_ID, onlyAndroidLeft.selected)
    }

    @Test
    fun unreadableRememberedLayerWithNothingLeftDegradesAndIsMarked() {
        val result = CaroIdentityCode.resolve(CaroIdentityCode.Materials(), persistedFallback, CaroIdentityCode.Layer.ANDROID_ID)
        assertTrue(result.code.degraded)
        assertTrue(result.rememberedMissed)
        assertEquals(CaroIdentityCode.Layer.RANDOM_FALLBACK, result.selected)
        assertEquals(CaroIdentityCode.compute(CaroIdentityCode.Materials(), persistedFallback), result.code)
    }

    @Test
    fun withoutMemoryResolveIsExactlyTheDefaultChoice() {
        val cases = listOf(
            everyLayer,
            everyLayer.copy(serial = null),
            CaroIdentityCode.Materials(androidId = syntheticAndroidId),
            CaroIdentityCode.Materials(),
        )
        for (materials in cases) {
            val expected = CaroIdentityCode.compute(materials, persistedFallback)
            assertEquals(expected, CaroIdentityCode.resolve(materials, persistedFallback).code)
            assertEquals(expected, CaroIdentityCode.resolve(materials, persistedFallback, null).code)
            // 随机降级不是主原料层，拿它当记忆等于没有记忆。
            assertEquals(expected, CaroIdentityCode.compute(materials, persistedFallback, CaroIdentityCode.Layer.RANDOM_FALLBACK))
            assertFalse(CaroIdentityCode.resolve(materials, persistedFallback, CaroIdentityCode.Layer.RANDOM_FALLBACK).rememberedMissed)
        }
    }

    @Test
    fun memoryNeverChangesTheIdOfAnUnchangedDevice() {
        // 同一台车、各层都读得到：首启选中序列号，之后每次带着记忆算，ID 都与首启相同。
        val first = CaroIdentityCode.compute(everyLayer)
        val remembered = CaroIdentityCode.resolve(everyLayer).selected
        assertEquals(CaroIdentityCode.Layer.SERIAL, remembered)
        repeat(5) { assertEquals(first, CaroIdentityCode.resolve(everyLayer, remembered = remembered).code) }
    }

    @Test
    fun layerNameRoundTripsAndUnknownNamesMeanNoMemory() {
        val primaries = listOf(CaroIdentityCode.Layer.SERIAL, CaroIdentityCode.Layer.WIDEVINE, CaroIdentityCode.Layer.ANDROID_ID)
        for (layer in primaries) assertEquals(layer, CaroIdentityCode.layerOf(layer.name))
        assertEquals(CaroIdentityCode.Layer.SERIAL, CaroIdentityCode.layerOf(" SERIAL "))
        // 存了个不认识的名字（比如以后删了某个层）：当作没有记忆，不抛异常。
        for (name in listOf(null, "", "  ", "BOARD_HARDWARE_MODEL", "serial", "Widevine", "随机降级")) {
            assertNull(CaroIdentityCode.layerOf(name), "不认识的层级名应视为没有记忆：'$name'")
        }
    }

    @Test
    fun resultNeverCarriesRawMaterialValues() {
        // 车型标签不在本函数的输入里（算完后才由底座附加），所以不存在「车型标签进哈希」；
        // 这里再固定一条：结果对象连同层级摘要里不出现任何原料值，日志拿它去记是安全的。
        val marker = "SYNTHETIC-RAW-SERIAL-7Q2X"
        val result = CaroIdentityCode.compute(everyLayer.copy(serial = marker))
        val visible = result.layersSummary + result.toString()
        for (raw in listOf(marker, marker.lowercase(), syntheticAndroidId, syntheticWidevineId, "dilink", "DiLink4")) {
            assertFalse(visible.contains(raw), "结果里不该出现原料值")
        }
    }

    // ---- 短 ID 字母表 ----

    @Test
    fun shortAlphabetHasNoConfusingCharactersAndShortIdUsesOnlyAlphabet() {
        assertEquals(32, CaroIdentityCode.SHORT_ALPHABET.length)
        for (c in listOf('0', 'O', '1', 'I')) {
            assertFalse(c in CaroIdentityCode.SHORT_ALPHABET, "字母表不应包含易混字符 $c")
        }
        for (i in 1..200) {
            val r = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(serial = "serial-$i", androidId = "android-$i"),
            )
            val letters = r.shortId.replace("-", "")
            assertEquals(8, letters.length)
            assertTrue(letters.all { it in CaroIdentityCode.SHORT_ALPHABET })
            assertEquals(4, r.shortId.indexOf('-'))
            assertTrue(Regex("^[0-9a-f]{32}$").matches(r.longId))
        }
    }

    // ---- 坏原料判定函数本身：逐条覆盖 ----

    @Test
    fun badValueRuleCoversEveryListedCase() {
        fun usable(raw: String?) = CaroIdentityCode.isUsableMaterial(CaroIdentityCode.normalize(raw))

        // 空
        assertFalse(usable(null))
        assertFalse(usable(""))
        assertFalse(usable("   "))
        // unknown / null：不分大小写与首尾空白，但只认整个值，不冤枉前缀相同的值
        for (placeholder in listOf("unknown", "UNKNOWN", "Unknown", "null", "NULL", " null ")) {
            assertFalse(usable(placeholder), "占位串应判为坏值：'$placeholder'")
        }
        assertTrue(usable("nullifier"))
        // 全 0
        for (zeros in listOf("0", "0000", "00000000", "0000000000000000", "0".repeat(64))) {
            assertFalse(usable(zeros), "全 0 应判为坏值：$zeros")
        }
        // 全 f
        for (fs in listOf("ffff", "ffffffff", "FFFFFFFF", "f".repeat(64))) {
            assertFalse(usable(fs), "全 f 应判为坏值：$fs")
        }
        // 已知坏 Android ID
        assertFalse(usable("9774d56d682e549c"))
        assertFalse(usable("9774D56D682E549C"))
        // 去空白后长度小于 4
        for (shortRaw in listOf("a", "ab", "abc", "12", "a b", "a-b")) {
            assertFalse(usable(shortRaw), "过短值应判为坏值：'$shortRaw'")
        }
        // 可用下限，以及含 0、含 f 但不全是的值不该被误杀
        for (good in listOf("abcd", "0001", "000f", "f000", "0f0f", "ffff0000", "0000000000000001", "0 0 0 1")) {
            assertTrue(usable(good), "可用值不该被误判：'$good'")
        }
        // 判定前先去掉空白：夹着空格的坏值一样拦得住，夹着空格但凑够 4 个字符的值照常可用
        for (spaced in listOf("0 0 0 0", "0 0", "f f f f", "a b c", "un kn own")) {
            assertFalse(usable(spaced), "带空白的坏值应判为坏值：'$spaced'")
        }
        assertTrue(usable("0 0 0 1"))
        assertTrue(usable("ab cd"))
    }

    @Test
    fun androidReaderUsesTheSameBadValueRuleAsTheAlgorithm() {
        // 读取层读到坏值当没读到（null），判断必须与算法跳层是同一个口径，否则两层会各说各话。
        val badValues = listOf(
            "", "  ", "unknown", "NULL", "0", "00000000", "0000000000000000", "f".repeat(64), "F".repeat(64),
            "9774d56d682e549c", "abc", "a b",
        )
        val goodValues = listOf(syntheticSerial, syntheticAndroidId, syntheticWidevineId, persistedFallback, "0001", "AB CD")
        for (bad in badValues) {
            assertFalse(AndroidIdentityMaterials.isUsableRaw(bad), "读取层应把坏值当没读到：'$bad'")
        }
        for (good in goodValues) {
            assertTrue(AndroidIdentityMaterials.isUsableRaw(good), "读取层不该丢掉可用值：'$good'")
        }
        // 与算法逐值对照：同一个值放序列号位，读取层说坏，算法就一定跳过它。
        for (bad in badValues) {
            val layers = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(serial = bad, androidId = syntheticAndroidId),
            ).layers
            assertEquals(listOf(CaroIdentityCode.Layer.ANDROID_ID), layers, "算法应跳过读取层判为坏的值：'$bad'")
        }
        for (good in goodValues) {
            val layers = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(serial = good, androidId = syntheticAndroidId),
            ).layers
            assertEquals(listOf(CaroIdentityCode.Layer.SERIAL), layers, "算法应采用读取层判为可用的值：'$good'")
        }
    }
}

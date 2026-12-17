package io.github.dongshull.caro.settings

import io.github.dongshull.caro.core.common.identity.AuthServiceIdentity
import io.github.dongshull.caro.core.common.identity.HostIdentity
import io.github.dongshull.caro.core.common.identity.IdentityAssets
import io.github.dongshull.caro.core.common.identity.NearbyKeyMaterial
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BrandProfileStoreTest {

    private fun sampleIdentity(): IdentityAssets = IdentityAssets(
        host = HostIdentity(
            modelId = "000102",
            subModelId = "03",
            brand = "car",
            deviceName = "CarO",
        ),
        nearbyKeys = NearbyKeyMaterial(
            rootKey = ByteArray(16) { 1 },
            constA = ByteArray(16) { 2 },
            constB = ByteArray(16) { 3 },
        ),
        authService = AuthServiceIdentity("com.huawei.hicar", "HiCar"),
        authEnvelopeVersion = "1.0",
    )

    @Test
    fun resolveHostIdentityFollowsTwoLayerPriority() {
        val base = sampleIdentity()

        // 第 2 层：未设置时，占位 brand="car" 默认回退到 CarO（source=default）
        val (defId, defSrc) = BrandProfileStore.resolveHostIdentity(base, null)
        assertEquals(BrandProfileStore.SOURCE_DEFAULT, defSrc)
        assertEquals(BrandProfileStore.DEFAULT_BRAND_NAME, defId.host.brand)
        assertEquals(BrandProfileStore.DEFAULT_BRAND_NAME, defId.host.deviceName)

        val (blankId, blankSrc) = BrandProfileStore.resolveHostIdentity(base, "   \r\n  ")
        assertEquals(BrandProfileStore.SOURCE_DEFAULT, blankSrc)
        assertEquals(BrandProfileStore.DEFAULT_BRAND_NAME, blankId.host.brand)

        // 若身份文件已指定具体品牌（非占位 car），默认层保留原品牌名
        val oemBase = IdentityAssets(
            host = HostIdentity(
                modelId = base.host.modelId,
                subModelId = base.host.subModelId,
                brand = "BYD",
                deviceName = "BYD-DiLink",
            ),
            nearbyKeys = base.nearbyKeys,
            authService = base.authService,
            authEnvelopeVersion = base.authEnvelopeVersion,
        )
        val (oemId, oemSrc) = BrandProfileStore.resolveHostIdentity(oemBase, null)
        assertEquals(BrandProfileStore.SOURCE_DEFAULT, oemSrc)
        assertEquals("BYD", oemId.host.brand)
        assertEquals("BYD-DiLink", oemId.host.deviceName)

        // 第 1 层：用户设置后优先使用（source=user）
        val (userId, userSrc) = BrandProfileStore.resolveHostIdentity(base, "  比亚迪汉\n ")
        assertEquals(BrandProfileStore.SOURCE_USER, userSrc)
        assertEquals("比亚迪汉", userId.host.brand)
        assertEquals("比亚迪汉", userId.host.deviceName)
    }

    @Test
    fun brandNameValidationEnforces64Utf8BytesLimit() {
        val ok = BrandProfileStore.validateBrandName("BYD-Han")
        assertIs<BrandProfileStore.BrandNameValidation.Valid>(ok)
        assertEquals("BYD-Han", ok.cleaned)
        assertEquals(7, ok.utf8Bytes)

        // 21 个中文字符 = 63 UTF-8 字节（通过）；22 个中文字符 = 66 字节（拒绝）
        assertIs<BrandProfileStore.BrandNameValidation.Valid>(BrandProfileStore.validateBrandName("汉".repeat(21)))
        assertIs<BrandProfileStore.BrandNameValidation.Invalid>(BrandProfileStore.validateBrandName("汉".repeat(22)))
        assertIs<BrandProfileStore.BrandNameValidation.Invalid>(BrandProfileStore.validateBrandName("  \t\r\n  "))
    }

    @Test
    fun builtInPresetsContainDefaultAndFiveBydBrandsWithUniqueIds() {
        val presets = BrandProfileStore.BUILT_IN_PRESETS
        assertEquals(
            listOf("default", "byd_dynasty", "byd_ocean", "byd_fangchengbao", "byd_denza", "byd_yangwang"),
            presets.map { it.id },
        )
        assertEquals(
            listOf("CarO 默认", "王朝", "海洋", "方程豹", "腾势", "仰望"),
            presets.map { it.label },
        )
        assertEquals(presets.size, presets.map { it.id }.distinct().size)
        assertTrue(presets.all { it.rawRes != 0 }, "每个内置预设都必须绑定打包 raw 资源")

        assertEquals(null, BrandProfileStore.normalizePresetId(null))
        assertEquals(null, BrandProfileStore.normalizePresetId(""))
        assertEquals(null, BrandProfileStore.normalizePresetId(BrandProfileStore.DEFAULT_PRESET_ID))
        assertEquals(null, BrandProfileStore.normalizePresetId("not_a_preset"))
        assertEquals("byd_dynasty", BrandProfileStore.normalizePresetId("byd_dynasty"))
        assertEquals(null, BrandProfileStore.findPreset("not_a_preset"))
    }

    @Test
    fun iconSourcePrefersUserThenPresetThenDefault() {
        val defaultState = BrandProfileStore.State()
        assertEquals(BrandProfileStore.SOURCE_DEFAULT, defaultState.iconSource)
        assertFalse(defaultState.hasAnyCustom)

        val presetState = BrandProfileStore.State(selectedPresetId = "byd_ocean")
        assertEquals(BrandProfileStore.SOURCE_PRESET, presetState.iconSource)
        assertEquals("海洋", presetState.selectedPresetLabel)
        assertTrue(presetState.hasAnyCustom)

        val customState = BrandProfileStore.State(hasCustomIcon = true, selectedPresetId = "byd_ocean")
        assertEquals(BrandProfileStore.SOURCE_USER, customState.iconSource)
    }

    @Test
    fun pngMagicAndSizeValidation() {
        val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        assertTrue(BrandProfileStore.isValidPng(validPng))
        assertFalse(BrandProfileStore.isValidPng(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertFalse(BrandProfileStore.isValidPng("{\"brandIconData\":\"PNG\"}".toByteArray()))
        val tooLarge = ByteArray(BrandProfileStore.HARD_ICON_MAX_BYTES + 1).apply {
            validPng.copyInto(this)
        }
        assertFalse(BrandProfileStore.isValidPng(tooLarge))
    }

    @Test
    fun requestFormatIsCaseInsensitiveAndUsableIconEnforcesSquareUnder4000Bytes() {
        assertTrue(BrandProfileStore.isSupportedRequestFormat("PNG"))
        assertTrue(BrandProfileStore.isSupportedRequestFormat("png"))
        assertTrue(BrandProfileStore.isSupportedRequestFormat("Png"))
        assertFalse(BrandProfileStore.isSupportedRequestFormat("JPG"))
        assertFalse(BrandProfileStore.isSupportedRequestFormat(null))

        fun fakePng(width: Int, height: Int, size: Int = 64): ByteArray {
            val out = ByteArray(size)
            val magic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            magic.copyInto(out)
            java.nio.ByteBuffer.wrap(out, 16, 8).putInt(width).putInt(height)
            return out
        }

        assertEquals(1_380, BrandProfileStore.TARGET_ICON_MAX_BYTES)
        assertTrue(BrandProfileStore.isUsableIcon(fakePng(192, 192)))
        assertTrue(BrandProfileStore.isUsableIcon(fakePng(128, 128)))
        assertTrue(BrandProfileStore.isUsableIcon(fakePng(256, 256)))
        assertTrue(BrandProfileStore.isUsableIcon(fakePng(96, 96)))
        assertTrue(BrandProfileStore.isUsableIcon(fakePng(64, 64)))
        assertFalse(BrandProfileStore.isUsableIcon(fakePng(192, 128)), "非方形 PNG 必须拒绝")
        assertFalse(BrandProfileStore.isUsableIcon(fakePng(100, 100)), "非允许尺寸必须拒绝")
        assertFalse(BrandProfileStore.isUsableIcon(fakePng(192, 192, BrandProfileStore.HARD_ICON_MAX_BYTES + 1)), "超过 1380B 必须拒绝")
    }

    @Test
    fun allBundled502PresetPngsStayWithin4000BytesAndPassUsableCheck() {
        val rawDir = java.io.File("src/main/res/raw")
        val expectedFiles = listOf(
            "caro_brand_icon_default.png",
            "caro_brand_icon_byd_dynasty.png",
            "caro_brand_icon_byd_ocean.png",
            "caro_brand_icon_byd_fangchengbao.png",
            "caro_brand_icon_byd_denza.png",
            "caro_brand_icon_byd_yangwang.png",
        )
        for (name in expectedFiles) {
            val file = java.io.File(rawDir, name)
            assertTrue(file.isFile, "缺少内置 502 图标文件：$name")
            val bytes = file.readBytes()
            assertTrue(
                bytes.size <= BrandProfileStore.TARGET_ICON_MAX_BYTES,
                "$name 体积 ${bytes.size}B 超过控制帧安全上限 ${BrandProfileStore.TARGET_ICON_MAX_BYTES}B",
            )
            assertTrue(BrandProfileStore.isUsableIcon(bytes), "$name 未通过 isUsableIcon 校验")
        }
    }

    @Test
    fun encodeIndexedPngProducesValidDecodableSquarePngUnderLimit() {
        val dim = 192
        val pixels = IntArray(dim * dim) { idx ->
            val x = idx % dim
            val y = idx / dim
            when {
                x < 12 && y < 12 -> 0x00000000 // 透明圆角测试 tRNS
                (x - 96) * (x - 96) + (y - 96) * (y - 96) < 40 * 40 -> 0xFFFFFFFF.toInt()
                else -> 0xFFBA1A1A.toInt()
            }
        }
        val png = BrandProfileStore.encodeIndexedPng(pixels, dim, dim, maxColors = 32)
        assertTrue(BrandProfileStore.isUsableIcon(png), "编码出的索引 PNG 必须通过 isUsableIcon 校验")
        assertTrue(png.size <= BrandProfileStore.TARGET_ICON_MAX_BYTES, "简单图标索引 PNG 应 ≤4000B，实际 ${png.size}B")
        assertEquals(3, png[25].toInt() and 0xFF, "IHDR colorType 应为 3 (indexed colormap)")
        assertEquals(dim to dim, BrandProfileStore.readPngDimensions(png))

        // 逐块校验 PNG 结构与 CRC32，并验证 IDAT 解压后的 scanline 字节数完全正确
        var pos = 8
        val chunkTypes = mutableListOf<String>()
        val idatStream = java.io.ByteArrayOutputStream()
        while (pos < png.size) {
            val len = java.nio.ByteBuffer.wrap(png, pos, 4).int
            val type = String(png, pos + 4, 4, Charsets.US_ASCII)
            val dataStart = pos + 8
            val crcOffset = dataStart + len
            val expectedCrc = java.nio.ByteBuffer.wrap(png, crcOffset, 4).int
            val actualCrc = java.util.zip.CRC32().apply {
                update(png, pos + 4, 4 + len)
            }.value.toInt()
            assertEquals(expectedCrc, actualCrc, "PNG chunk $type 的 CRC32 必须匹配")
            chunkTypes += type
            if (type == "IDAT") idatStream.write(png, dataStart, len)
            pos = crcOffset + 4
        }
        assertEquals(listOf("IHDR", "PLTE", "tRNS", "IDAT", "IEND"), chunkTypes)
        val rawScanlines = java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(idatStream.toByteArray())).use { it.readBytes() }
        assertEquals(dim * (1 + dim), rawScanlines.size, "解压后的 scanline 字节数应为 height*(1+width)")
    }
}

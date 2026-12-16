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
    fun requestFormatIsCaseInsensitiveAndUsableIconEnforcesSquare192Or256Under48KiB() {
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

        assertTrue(BrandProfileStore.isUsableIcon(fakePng(192, 192)))
        assertTrue(BrandProfileStore.isUsableIcon(fakePng(256, 256)))
        assertFalse(BrandProfileStore.isUsableIcon(fakePng(192, 128)), "非方形 PNG 必须拒绝")
        assertFalse(BrandProfileStore.isUsableIcon(fakePng(128, 128)), "非 192/256 尺寸必须拒绝")
        assertFalse(BrandProfileStore.isUsableIcon(fakePng(256, 256, BrandProfileStore.HARD_ICON_MAX_BYTES + 1)), "超过 48KiB 必须拒绝")
    }
}

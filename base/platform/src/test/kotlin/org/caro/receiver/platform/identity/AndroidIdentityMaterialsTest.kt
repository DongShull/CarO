package org.caro.receiver.platform.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 通用安卓原料读取里能脱离安卓类单测的部分（Widevine 原始字节 → 身份原料）。字节全是合成值。
 *
 * 回归的问题：v1 的读取层只过滤空串、unknown、null 和单个 "0"。Widevine 读回全 0 / 全 f 的字节数组，
 * 照样被当成原料送进哈希，多台车读到同一个坏值会撞号。
 */
class AndroidIdentityMaterialsTest {

    @Test
    fun widevineBytesBecomeLowercaseHexWithLeadingZerosKept() {
        val bytes = byteArrayOf(0x00, 0x0A, 0x1F, 0x7F, 0xFF.toByte(), 0x80.toByte(), 0x12, 0x34)
        assertEquals("000a1f7fff801234", AndroidIdentityMaterials.widevineIdOf(bytes))
    }

    @Test
    fun absentWidevineBytesGiveNull() {
        assertNull(AndroidIdentityMaterials.widevineIdOf(null))
        assertNull(AndroidIdentityMaterials.widevineIdOf(byteArrayOf()))
    }

    @Test
    fun allZeroWidevineBytesGiveNull() {
        // 回归：32 字节全 0（64 个十六进制 0）以前会当成原料进哈希。
        assertNull(AndroidIdentityMaterials.widevineIdOf(ByteArray(32)))
        assertNull(AndroidIdentityMaterials.widevineIdOf(ByteArray(16)))
    }

    @Test
    fun allFWidevineBytesGiveNull() {
        assertNull(AndroidIdentityMaterials.widevineIdOf(ByteArray(32) { 0xFF.toByte() }))
    }

    @Test
    fun tooShortWidevineBytesGiveNull() {
        assertNull(AndroidIdentityMaterials.widevineIdOf(byteArrayOf(0x7F))) // 只有 "7f" 两个字符
        // 两个字节刚好 4 个字符，是可用下限。
        assertEquals("007f", AndroidIdentityMaterials.widevineIdOf(byteArrayOf(0x00, 0x7F)))
    }

    @Test
    fun usableWidevineBytesReachTheAlgorithmAsTheWidevineLayer() {
        // 读出来的值原样交给算法：选中 Widevine 这一层；大小写不同的同一个值结果相同。
        val id = assertNotNull(AndroidIdentityMaterials.widevineIdOf(ByteArray(32) { (it * 3 + 5).toByte() }))
        assertEquals(64, id.length)
        val result = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(androidId = "abcdef0123456789", widevineId = id),
        )
        assertEquals(listOf(CaroIdentityCode.Layer.WIDEVINE), result.layers)
        assertEquals(
            result,
            CaroIdentityCode.compute(CaroIdentityCode.Materials(androidId = "abcdef0123456789", widevineId = id.uppercase())),
        )
    }
}

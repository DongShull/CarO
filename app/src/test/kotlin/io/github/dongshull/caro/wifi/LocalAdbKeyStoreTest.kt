package io.github.dongshull.caro.wifi

import io.github.dongshull.caro.core.common.adb.AdbAuth
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LocalAdbKeyStoreTest {
    private val dir = Files.createTempDirectory("caro-adb-keys").toFile()

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun generateRsaPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(AdbAuth.KEY_BITS) }.generateKeyPair()

    @Test
    fun generatesAtomicBundleAndLegacyMirrorsAndReusesSameKeyPair() {
        val first = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = {})
        assertTrue(LocalAdbRunner.isMatchingKeyPair(first))
        assertTrue(File(dir, "keypair").isFile)
        assertTrue(File(dir, "key").isFile)
        assertTrue(File(dir, "key.pub").isFile)
        assertTrue(dir.listFiles().orEmpty().none { ".tmp." in it.name })

        val second = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = {})
        assertContentEquals(first.private.encoded, second.private.encoded)
        assertContentEquals(first.public.encoded, second.public.encoded)
    }

    @Test
    fun detectsMismatchedLegacyKeyPairAndRegeneratesMatchingKeys() {
        val pairA = generateRsaPair()
        val pairB = generateRsaPair()
        assertFalse(LocalAdbRunner.isMatchingKeyPair(KeyPair(pairB.public, pairA.private)))

        // 模拟旧版本重配中途断电：私钥 A + 公钥 B（两者皆可解析，但无法互相验签）
        File(dir, "key").writeBytes(pairA.private.encoded)
        File(dir, "key.pub").writeBytes(pairB.public.encoded)

        val warnings = mutableListOf<String>()
        val loaded = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = { warnings += it })

        assertTrue(LocalAdbRunner.isMatchingKeyPair(loaded), "加载结果必须是匹配的新钥匙对")
        assertNotEquals(
            LocalAdbRunner.keyFingerprint(pairB),
            LocalAdbRunner.keyFingerprint(loaded),
            "不匹配的旧公钥 B 应被新生成的配对钥匙替换",
        )
        assertContentEquals(loaded.private.encoded, File(dir, "key").readBytes())
        assertContentEquals(loaded.public.encoded, File(dir, "key.pub").readBytes())
        assertTrue(File(dir, "keypair").isFile)
        assertTrue(warnings.any { "不匹配" in it })
    }

    @Test
    fun healsStaleLegacyKeyFilesAfterMidRekeyPowerLoss() {
        val oldPair = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = {})
        val newPair = LocalAdbRunner.regenerateKeysInDir(dir, reason = "测试重配", onInfo = {})
        assertNotEquals(LocalAdbRunner.keyFingerprint(oldPair), LocalAdbRunner.keyFingerprint(newPair))

        // 模拟原子写入 keypair 成功后、同步 key.pub 前断电：key.pub 仍残留旧公钥
        File(dir, "key.pub").writeBytes(oldPair.public.encoded)

        val loaded = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = {})
        assertContentEquals(newPair.private.encoded, loaded.private.encoded)
        assertContentEquals(newPair.public.encoded, loaded.public.encoded)
        // 旧路径 key / key.pub 应已被 keypair 自动修复，确保 CarPlay 扩展也读到一致的钥匙对
        assertContentEquals(newPair.private.encoded, File(dir, "key").readBytes())
        assertContentEquals(newPair.public.encoded, File(dir, "key.pub").readBytes())
    }

    @Test
    fun preservesValidLegacyKeyPairWithoutRegeneratingAndBackfillsAtomicBundle() {
        val legacy = generateRsaPair()
        File(dir, "key").writeBytes(legacy.private.encoded)
        File(dir, "key.pub").writeBytes(legacy.public.encoded)

        val loaded = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = {})
        assertEquals(LocalAdbRunner.keyFingerprint(legacy), LocalAdbRunner.keyFingerprint(loaded))
        assertContentEquals(legacy.private.encoded, loaded.private.encoded)
        assertContentEquals(legacy.public.encoded, loaded.public.encoded)
        assertTrue(File(dir, "keypair").isFile, "升级后应自动回填原子单文件 keypair")
    }

    @Test
    fun corruptedBundleFallsBackToValidLegacyPairOrRegeneratesIfLegacyAlsoMismatched() {
        val legacy = generateRsaPair()
        File(dir, "keypair").writeBytes("BAD!".toByteArray())
        File(dir, "key").writeBytes(legacy.private.encoded)
        File(dir, "key.pub").writeBytes(legacy.public.encoded)

        val recovered = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = {})
        assertContentEquals(legacy.private.encoded, recovered.private.encoded)
        assertContentEquals(legacy.public.encoded, recovered.public.encoded)

        // 若 keypair 损坏且 legacy 公私钥也不匹配，则自愈重配
        val other = generateRsaPair()
        File(dir, "keypair").writeBytes("CKP1\u0000\u0000\u0000\u0001".toByteArray())
        File(dir, "key.pub").writeBytes(other.public.encoded)

        val regenerated = LocalAdbRunner.loadKeysFromDir(dir, onInfo = {}, onWarn = {})
        assertTrue(LocalAdbRunner.isMatchingKeyPair(regenerated))
        assertNotEquals(LocalAdbRunner.keyFingerprint(other), LocalAdbRunner.keyFingerprint(regenerated))
    }
}

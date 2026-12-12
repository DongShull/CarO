package io.github.dongshull.caro.trust

import io.github.dongshull.caro.core.auth.LocalIdentity
import io.github.dongshull.caro.core.auth.ServiceId
import io.github.dongshull.caro.core.auth.TrustStoreCodec
import io.github.dongshull.caro.core.auth.TrustedPeer
import io.github.dongshull.caro.core.common.identity.AuthServiceIdentity
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 落盘的信任库：读写、原子替换、损坏处理。身份、密钥都是合成值。 */
class FileTrustStoreTest {
    private val root: File = Files.createTempDirectory("caro-app-trust").toFile()
    private val dir = File(root, "trust")
    private val service = ServiceId.of(AuthServiceIdentity("org.example.auth", "EXAMPLE"))
    private val carId = "0123456789ABCDEF".toByteArray(Charsets.US_ASCII)
    private val phoneA = "FEDCBA9876543210".toByteArray(Charsets.US_ASCII)
    private val phoneB = "AAAABBBBCCCCDDDD".toByteArray(Charsets.US_ASCII)

    @AfterTest
    fun cleanUp() {
        root.walkTopDown().forEach { it.setWritable(true) }
        root.walkBottomUp().forEach { it.delete() }
    }

    /** 目录真的写不进去（以 root 身份运行时只读权限不起作用）。 */
    private fun cannotWrite(directory: File): Boolean = try {
        val probe = File(directory, "probe")
        val created = probe.createNewFile()
        if (created) probe.delete()
        !created
    } catch (e: IOException) {
        true
    }

    private fun identity() = LocalIdentity(service, carId, ByteArray(32) { it.toByte() })
    private fun peer(id: ByteArray, seed: Int = 0xA0) = TrustedPeer(service, id, ByteArray(32) { (seed + it).toByte() })
    private fun names(): List<String> = dir.list()!!.sorted()

    @Test
    fun wiredAndWirelessShareReservedIdentityAndObserveReset() {
        val wired = FileTrustStore.openShared(dir)
        val wireless = FileTrustStore.openShared(dir)
        val reserved = wired.getOrCreateLocalIdentity(service, carId, ::identity)
        val reused = wireless.getOrCreateLocalIdentity(service, carId) { error("本机身份已经保留") }
        assertContentEquals(reserved.publicKey, reused.publicKey)
        wireless.commitPairing(reused, peer(phoneA))
        assertNotNull(wired.findPeer(service, phoneA))

        assertNotNull(FileTrustStore.setAside(dir, wallClockMillis = 1_000))
        assertNull(wired.findPeer(service, phoneA))
        assertFailsWith<IllegalStateException> {
            wired.getOrCreateLocalIdentity(service, carId) { error("已清空的实例不应再生成身份") }
        }
        assertFailsWith<IOException> { wireless.commitPairing(reused, peer(phoneB)) }
        assertEquals(0, FileTrustStore.openShared(dir).peerCount)
    }

    @Test
    fun reservedIdentitySurvivesReopenWithoutExternalStrongReference() {
        val reservedKey = FileTrustStore.openShared(dir)
            .getOrCreateLocalIdentity(service, carId, ::identity)
            .publicKey
        System.gc()
        val reused = FileTrustStore.openShared(dir)
            .getOrCreateLocalIdentity(service, carId) { error("应沿用已保留的本机身份") }
        assertContentEquals(reservedKey, reused.publicKey)
    }

    @Test
    fun missingDirectoryAndFileMeanAnEmptyStore() {
        val store = FileTrustStore.open(dir)
        assertTrue(dir.isDirectory)
        assertEquals(0, store.peerCount)
        assertNull(store.findPeer(service, phoneA))
        assertNull(store.findLocalIdentity(service, carId))
        assertEquals(emptyList(), names(), "只读不写，不建文件")
    }

    @Test
    fun pairingIsPersistedAndSurvivesReopen() {
        FileTrustStore.open(dir).commitPairing(identity(), peer(phoneA))
        assertEquals(listOf(FileTrustStore.FILE_NAME), names(), "临时文件已改名，没有残留")

        val reopened = FileTrustStore.open(dir)
        assertEquals(1, reopened.peerCount)
        assertContentEquals(peer(phoneA).publicKey, assertNotNull(reopened.findPeer(service, phoneA)).publicKey)
        assertContentEquals(identity().privateKey, assertNotNull(reopened.findLocalIdentity(service, carId)).privateKey)
    }

    @Test
    fun laterPairingsReplaceTheWholeFile() {
        val store = FileTrustStore.open(dir)
        store.commitPairing(identity(), peer(phoneA))
        store.commitPairing(identity(), peer(phoneB))
        // 同一台手机重新配对：旧记录被新公钥覆盖。
        store.commitPairing(identity(), peer(phoneA, seed = 0x10))
        assertEquals(listOf(FileTrustStore.FILE_NAME), names())

        val reopened = FileTrustStore.open(dir)
        assertEquals(2, reopened.peerCount)
        assertContentEquals(peer(phoneA, seed = 0x10).publicKey, assertNotNull(reopened.findPeer(service, phoneA)).publicKey)
        assertNotNull(reopened.findPeer(service, phoneB))
    }

    @Test
    fun leftoverTempFilesFromInterruptedWritesAreCleanedOnColdOpen() {
        dir.mkdirs()
        val temp = File(dir, ".${FileTrustStore.FILE_NAME}.tmp.other")
        val legacyTemp = File(dir, ".${FileTrustStore.FILE_NAME}.tmp")
        temp.writeBytes(byteArrayOf(1, 2, 3))
        legacyTemp.writeBytes(byteArrayOf(4, 5, 6))

        assertEquals(0, FileTrustStore.open(dir).peerCount)
        assertFalse(temp.exists(), "冷打开应清理崩溃残留的临时文件")
        assertFalse(legacyTemp.exists(), "冷打开应清理旧格式临时文件")
    }

    @Test
    fun concurrentOpenAndCommitShareOneStoreAndPersistBothPairings() {
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<FileTrustStore> {
                val store = FileTrustStore.open(dir)
                check(start.await(5, TimeUnit.SECONDS))
                store.commitPairing(identity(), peer(phoneA))
                store
            }
            val second = executor.submit<FileTrustStore> {
                check(start.await(5, TimeUnit.SECONDS))
                val store = FileTrustStore.open(File(dir, "."))
                store.commitPairing(identity(), peer(phoneB))
                store
            }
            start.countDown()
            val store = first.get(5, TimeUnit.SECONDS)
            assertSame(store, second.get(5, TimeUnit.SECONDS))
            val persisted = TrustStoreCodec.decode(store.file.readBytes())
            assertEquals(2, persisted.peers.size)
            assertContentEquals(identity().privateKey, persisted.identities.single().privateKey)
            assertNotNull(store.findPeer(service, phoneA))
            assertNotNull(store.findPeer(service, phoneB))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun failedRenamePreservesExistingTrustFile() {
        val store = FileTrustStore.open(dir)
        store.commitPairing(identity(), peer(phoneA))
        val before = store.file.readBytes()

        assertFailsWith<IOException> {
            FileTrustStore.writeAtomically(store.file, byteArrayOf(9)) { _, _ -> false }
        }

        assertContentEquals(before, store.file.readBytes())
        assertEquals(listOf(FileTrustStore.FILE_NAME), names())
    }

    @Test
    fun failedWriteLeavesMemoryAndFileUnchanged() {
        val store = FileTrustStore.open(dir)
        store.commitPairing(identity(), peer(phoneA))
        val before = File(dir, FileTrustStore.FILE_NAME).readBytes()

        // 目标位置被一个非空目录占着，改名一定失败（同样适用于以 root 身份运行的测试）。
        val occupied = File(root, "occupied")
        val target = File(occupied, FileTrustStore.FILE_NAME)
        assertTrue(File(target, "keep").mkdirs())
        assertFailsWith<IOException> { FileTrustStore.writeAtomically(target, byteArrayOf(9)) }
        assertEquals(listOf(FileTrustStore.FILE_NAME), occupied.list()!!.toList(), "失败时临时文件已删掉")

        // 写不进去（目录只读）：配对按失败处理，内存和文件都保持原样。
        if (dir.setWritable(false) && cannotWrite(dir)) {
            assertFailsWith<IOException> { store.commitPairing(identity(), peer(phoneB)) }
            assertNull(store.findPeer(service, phoneB))
            assertEquals(1, store.peerCount)
            assertContentEquals(before, File(dir, FileTrustStore.FILE_NAME).readBytes())
        }
        dir.setWritable(true)
    }

    @Test
    fun corruptFileIsAnErrorNotAnEmptyStore() {
        dir.mkdirs()
        File(dir, FileTrustStore.FILE_NAME).writeBytes(byteArrayOf(1, 2, 3))
        val e = assertFailsWith<TrustStoreCorruptException> { FileTrustStore.open(dir) }
        assertTrue(e.message!!.contains("无法解析"), e.message)
        assertTrue(File(dir, FileTrustStore.FILE_NAME).exists(), "不擅自删掉")
    }

    @Test
    fun unknownVersionIsAnError() {
        dir.mkdirs()
        // 魔数对、版本是以后的版本 2。
        File(dir, FileTrustStore.FILE_NAME).writeBytes(byteArrayOf('O'.code.toByte(), 'H'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte(), 0, 2, 0, 0, 0, 0))
        val e = assertFailsWith<TrustStoreCorruptException> { FileTrustStore.open(dir) }
        assertTrue(e.message!!.contains("版本"), e.message)
    }

    @Test
    fun userConfirmedResetSetsTheBadFileAside() {
        dir.mkdirs()
        val bad = byteArrayOf(1, 2, 3)
        File(dir, FileTrustStore.FILE_NAME).writeBytes(bad)

        val kept = assertNotNull(FileTrustStore.setAside(dir, wallClockMillis = 1_000))
        assertFalse(File(dir, FileTrustStore.FILE_NAME).exists())
        assertContentEquals(bad, kept.readBytes(), "坏文件原样留存，排查用")
        assertEquals(0, FileTrustStore.open(dir).peerCount)

        // 同一时刻再留存一次也不覆盖之前留下的。
        File(dir, FileTrustStore.FILE_NAME).writeBytes(byteArrayOf(4))
        val second = assertNotNull(FileTrustStore.setAside(dir, wallClockMillis = 1_000))
        assertFalse(second == kept)
        assertContentEquals(bad, kept.readBytes())
        assertNull(FileTrustStore.setAside(dir, wallClockMillis = 2_000), "没有文件时什么都不做")

        // 连续归档超过上限时，只保留最新的 MAX_SET_ASIDE_BACKUPS 份，避免 .bad-* 无限累积。
        for (ts in 3_000L..6_000L step 1_000L) {
            File(dir, FileTrustStore.FILE_NAME).writeBytes(byteArrayOf(ts.toByte()))
            assertNotNull(FileTrustStore.setAside(dir, wallClockMillis = ts))
        }
        val badFiles = names().filter { it.startsWith("${FileTrustStore.FILE_NAME}.bad-") }
        assertEquals(FileTrustStore.MAX_SET_ASIDE_BACKUPS, badFiles.size)
        assertTrue(badFiles.contains("${FileTrustStore.FILE_NAME}.bad-6000"))
        assertFalse(kept.exists(), "最早的归档备份应被清理")
    }

    @Test
    fun aPathThatIsNotAFileIsAnIoError() {
        assertTrue(File(dir, FileTrustStore.FILE_NAME).mkdirs())
        val e = assertFailsWith<IOException> { FileTrustStore.open(dir) }
        assertFalse(e is TrustStoreCorruptException)
    }
}

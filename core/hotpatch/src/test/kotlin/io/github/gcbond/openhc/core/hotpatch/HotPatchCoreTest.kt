package io.github.gcbond.openhc.core.hotpatch

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HotPatchCoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun sampleManifest(
        patchId: String = "carplay-v331",
        module: String = "carplay",
        version: Int = 331,
        sha256: String = "0".repeat(64),
        keyId: String = "k2026a",
        shellMinVersion: Int = 300,
        moduleProtoVersion: Int = 1,
        shellMaxModuleProto: Int = 1,
        deps: List<ModuleDependency> = emptyList(),
        blacklisted: Boolean = false,
        moduleDisable: Boolean = false,
        revokedKeys: List<String> = emptyList(),
        grayConfig: GrayConfig? = null,
        encrypted: Boolean = false,
        encryptionSalt: String? = null,
    ) = HotPatchManifest(
        patchId = patchId,
        module = module,
        patchVersion = version,
        sha256 = sha256,
        sig = "",
        keyId = keyId,
        shellMinVersion = shellMinVersion,
        shellMaxModuleProto = shellMaxModuleProto,
        moduleProtoVersion = moduleProtoVersion,
        deps = deps,
        blacklisted = blacklisted,
        moduleDisable = moduleDisable,
        revokedKeys = revokedKeys,
        breakCache = "v$version",
        grayConfig = grayConfig,
        downloadUrl = "https://github.com/DongShull/OpenHC/releases/download/v0.3.31/$patchId.hcp",
        giteeUrl = "https://gitee.com/DongShul/openhc-releases/raw/main/patches/$patchId.hcp",
        encrypted = encrypted,
        encryptionSalt = encryptionSalt,
        summary = "CarPlay 模块热更测试包",
    )

    @Test
    fun ed25519SignatureDetectsTamperingAndHonorsKeyRotationAndRevocation() {
        val kpA = HotPatchCrypto.generateEd25519KeyPair()
        val kpB = HotPatchCrypto.generateEd25519KeyPair()
        val keys = mapOf("k2026a" to kpA.publicKey, "k2026b" to kpB.publicKey)

        val unsigned = sampleManifest(keyId = "k2026a", version = 331)
        val sig = HotPatchCrypto.signManifest(unsigned, kpA.privateKey)
        val signed = unsigned.copy(sig = sig)

        assertTrue(HotPatchCrypto.verifyManifestSignature(signed, keys) is HotPatchCrypto.VerifyResult.Valid)

        // 篡改任一安全字段都必须验签失败
        assertTrue(HotPatchCrypto.verifyManifestSignature(signed.copy(patchVersion = 332), keys) is HotPatchCrypto.VerifyResult.Invalid)
        assertTrue(HotPatchCrypto.verifyManifestSignature(signed.copy(sha256 = "f".repeat(64)), keys) is HotPatchCrypto.VerifyResult.Invalid)
        assertTrue(HotPatchCrypto.verifyManifestSignature(signed.copy(moduleDisable = true), keys) is HotPatchCrypto.VerifyResult.Invalid)

        // 密钥吊销必须拒绝
        assertTrue(
            HotPatchCrypto.verifyManifestSignature(signed, keys, extraRevokedKeys = setOf("k2026a")) is HotPatchCrypto.VerifyResult.Invalid,
        )

        // 轮换到备用密钥 k2026b 验签通过
        val rotatedUnsigned = sampleManifest(keyId = "k2026b", version = 332)
        val rotated = rotatedUnsigned.copy(sig = HotPatchCrypto.signManifest(rotatedUnsigned, kpB.privateKey))
        assertTrue(HotPatchCrypto.verifyManifestSignature(rotated, keys, extraRevokedKeys = setOf("k2026a")) is HotPatchCrypto.VerifyResult.Valid)
    }

    @Test
    fun archivePacksEncryptsUnpacksInMemoryAndBlocksNativeSoAndZipSlip() {
        val dexPayload = "dex\n035\u0000FAKE_DEX_CONTENT".toByteArray(Charsets.UTF_8)
        val manifest = PatchArchiveManifest(
            module = "carplay",
            patchVersion = 331,
            moduleProtoVersion = 1,
            shellMinVersion = 300,
            entryProviders = listOf("io.github.gcbond.openhc.ext.carplay.CarPlayExtensionProvider"),
            summary = "CarPlay 热更包",
        )
        val aesKey = HotPatchCrypto.deriveAesKey("shell-secret-frag".toByteArray(), "salt-v331")
        val archive = HotPatchArchive.pack(
            manifest = manifest,
            dexFiles = mapOf("classes.dex" to dexPayload),
            configFiles = mapOf("vehicle.json" to "{\"byd\":true}"),
            resources = mapOf("icon.bin" to byteArrayOf(1, 2, 3)),
            aesKey32 = aesKey,
        )
        assertTrue(HotPatchArchive.hasValidHeader(archive))
        // 加密包中绝不能包含明文 dex 字样
        assertFalse(String(archive, Charsets.ISO_8859_1).contains("FAKE_DEX_CONTENT"))

        val unpacked = HotPatchArchive.unpackInMemory(archive, expectedModule = "carplay", aesKey32 = aesKey)
        assertEquals("carplay", unpacked.manifest.module)
        assertEquals(331, unpacked.manifest.patchVersion)
        assertContentEquals(dexPayload, unpacked.dexFiles["dex/classes.dex"])
        assertEquals("{\"byd\":true}", unpacked.configFiles["vehicle.json"])
        assertContentEquals(byteArrayOf(1, 2, 3), unpacked.resources["icon.bin"])

        // 错密钥解密必须报错
        val wrongKey = HotPatchCrypto.deriveAesKey("wrong-secret".toByteArray(), "salt-v331")
        assertFailsWith<Exception> {
            HotPatchArchive.unpackInMemory(archive, expectedModule = "carplay", aesKey32 = wrongKey)
        }

        // 强约束：禁止 .so 与路径穿越
        assertFailsWith<IllegalArgumentException> {
            HotPatchArchive.pack(
                manifest = manifest,
                dexFiles = mapOf("classes.dex" to dexPayload),
                resources = mapOf("libevil.so" to byteArrayOf(0x7f, 'E'.code.toByte())),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            HotPatchArchive.pack(
                manifest = manifest,
                dexFiles = mapOf("../escape.dex" to dexPayload),
            )
        }
    }

    @Test
    fun binaryDeltaProducesSmallerPatchAndValidatesChecksums() {
        val rng = Random(42L)
        val base = ByteArray(16_384).also { rng.nextBytes(it) }
        val target = base.copyOf()
        // 修改中间一小段并追加 256 字节
        for (i in 4096 until 4352) target[i] = (target[i].toInt() xor 0x5A).toByte()
        val extended = target + ByteArray(256) { it.toByte() }

        val delta = HotPatchDelta.createDelta(base, extended)
        assertTrue(delta.size < extended.size / 2, "差分包应远小于全量包（delta=${delta.size}, full=${extended.size}）")

        val rebuilt = HotPatchDelta.applyDelta(base, delta)
        assertContentEquals(extended, rebuilt)

        // 基线不匹配必须拒绝，触发上层回退全量下载
        val wrongBase = base.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertFailsWith<IllegalArgumentException> {
            HotPatchDelta.applyDelta(wrongBase, delta)
        }
    }

    @Test
    fun slotStoreSupportsAbDualSlotsPendingActivationWatchdogRollbackAndResidualRepair() {
        val root = File(temp.root, "hotpatch")
        val store = HotPatchSlotStore(root, freeSpaceProvider = { 100L * 1024L * 1024L })

        val v1Bytes = HotPatchArchive.pack(
            PatchArchiveManifest("carplay", 100, 1, 300),
            mapOf("classes.dex" to "dex1".toByteArray()),
        )
        val v1Manifest = sampleManifest(patchId = "cp-100", version = 100, sha256 = HotPatchCrypto.sha256Hex(v1Bytes))

        val s1 = store.stagePatch(v1Manifest, v1Bytes, activateImmediately = true)
        assertEquals(HotPatchSlotStore.Slot.A, s1.activeSlot)
        assertEquals(100, s1.activeRecord?.patchVersion)

        // 正常启动并标记健康
        val load1 = store.beginModuleLoad("carplay")
        assertEquals(HotPatchSlotStore.Slot.A, load1.slotToLoad)
        store.markModuleHealthy("carplay")
        assertEquals(0, store.readState("carplay").consecutiveLoadFailures)

        // 模拟投屏进行中下载 v2：写入非活动槽 B，不切激活指针，等冷启动生效
        val v2Bytes = HotPatchArchive.pack(
            PatchArchiveManifest("carplay", 101, 1, 300),
            mapOf("classes.dex" to "dex2".toByteArray()),
        )
        val v2Manifest = sampleManifest(patchId = "cp-101", version = 101, sha256 = HotPatchCrypto.sha256Hex(v2Bytes))
        val s2 = store.stagePatch(v2Manifest, v2Bytes, activateImmediately = false)
        assertEquals(HotPatchSlotStore.Slot.A, s2.activeSlot, "投屏中不能切激活槽")
        assertEquals(HotPatchSlotStore.Slot.B, s2.pendingSlot)

        // 模拟下次冷启动自检：自动将 pendingSlot B 切为激活槽
        val notes = store.verifyAndRepairAll()
        assertTrue(notes.any { "冷启动生效" in it && "slot_b" in it })
        assertEquals(HotPatchSlotStore.Slot.B, store.readState("carplay").activeSlot)

        // 看门狗测试：v101 连续 2 次启动未调 markModuleHealthy（模拟崩溃），第 3 次自动回滚到稳定槽 A（v100）并拉黑 v101
        assertEquals(HotPatchSlotStore.Slot.B, store.beginModuleLoad("carplay").slotToLoad)
        assertEquals(HotPatchSlotStore.Slot.B, store.beginModuleLoad("carplay").slotToLoad)
        val rollback = store.beginModuleLoad("carplay")
        assertEquals(HotPatchSlotStore.Slot.A, rollback.slotToLoad)
        assertEquals(100, rollback.record?.patchVersion)
        assertEquals(101, rollback.rolledBackFromVersion)
        assertTrue(101 in store.readState("carplay").failedVersions)

        // 卸载重装残留修复：删掉磁盘上激活槽与备槽补丁文件，重启自检应清空指针回到纯净内置壳
        store.slotPatchFile("carplay", HotPatchSlotStore.Slot.A).delete()
        store.slotPatchFile("carplay", HotPatchSlotStore.Slot.B).delete()
        val repairNotes = store.verifyAndRepairAll()
        assertTrue(repairNotes.any { "重置为初始内置壳状态" in it })
        assertNull(store.readState("carplay").activeSlot)

        // 分区空间不足拦截
        val lowSpaceStore = HotPatchSlotStore(File(temp.root, "low"), freeSpaceProvider = { 1024L })
        assertFailsWith<HotPatchSlotStore.InsufficientSpaceException> {
            lowSpaceStore.stagePatch(v1Manifest, v1Bytes, activateImmediately = true)
        }
    }

    @Test
    fun policyEnforcesVersionMatrixKillSwitchGrayRolloutAndDependencyOrder() {
        val env = HotPatchPolicy.ShellEnvironment(
            shellVersionCode = 330,
            shellMaxModuleProto = 2,
            boardId = "DiLink3.0",
            deviceFingerprintHash = "byd-device-hash-001",
        )
        val baseCatalog = HotPatchCatalog(
            schemaVersion = 1,
            generatedAt = "2026-12-04T09:00:00Z",
            patches = listOf(
                sampleManifest(patchId = "cp-base", module = "carplay-base", version = 500),
                sampleManifest(
                    patchId = "cp-byd",
                    module = "carplay-byd",
                    version = 501,
                    deps = listOf(ModuleDependency("carplay-base", 500)),
                ),
            ),
        )

        // 1. 双向兼容矩阵
        assertTrue(
            HotPatchPolicy.evaluate(sampleManifest(shellMinVersion = 400), baseCatalog, env, 0)
                .let { it is HotPatchPolicy.Eligibility.Blocked && it.requiresShellUpgrade },
        )
        assertTrue(
            HotPatchPolicy.evaluate(sampleManifest(moduleProtoVersion = 3), baseCatalog, env, 0)
                .let { it is HotPatchPolicy.Eligibility.Blocked && it.requiresShellUpgrade },
        )

        // 2. 全局总开关与黑名单
        assertTrue(
            HotPatchPolicy.evaluate(sampleManifest(moduleDisable = true), baseCatalog, env, 330)
                .let { it is HotPatchPolicy.Eligibility.Blocked && it.mustDisableLocal },
        )
        assertTrue(
            HotPatchPolicy.evaluate(sampleManifest(version = 330, blacklisted = true), baseCatalog, env, 330)
                .let { it is HotPatchPolicy.Eligibility.Blocked && it.mustDisableLocal },
        )

        // 3. 普通更新禁止降级，仅应急救砖放行
        assertTrue(HotPatchPolicy.evaluate(sampleManifest(version = 320), baseCatalog, env, 330) is HotPatchPolicy.Eligibility.Blocked)
        assertTrue(HotPatchPolicy.evaluate(sampleManifest(version = 320), baseCatalog, env, 330, allowDowngrade = true) is HotPatchPolicy.Eligibility.Eligible)

        // 4. 灰度白名单优先
        val grayWhitelist = GrayConfig(enableGray = true, percent = 0, whiteListBoard = listOf("dilink3.0"))
        assertTrue(HotPatchPolicy.isEligibleForGray(grayWhitelist, "DiLink3.0", "any-device"))
        assertFalse(HotPatchPolicy.isEligibleForGray(grayWhitelist, "OtherBoard", "any-device"))

        // 5. 依赖拓扑串行排序（先装 carplay-base，再装 carplay-byd）
        val plan = HotPatchPolicy.resolveInstallOrder("carplay-byd", baseCatalog, installedVersions = emptyMap())
        assertTrue(plan is HotPatchPolicy.DependencyPlan.Ready)
        assertEquals(listOf("carplay-base", "carplay-byd"), plan.orderedModules.map { it.module })

        // 6. 依赖缺失禁止安装
        val missingCatalog = HotPatchCatalog(
            patches = listOf(
                sampleManifest(
                    patchId = "cp-byd",
                    module = "carplay-byd",
                    version = 501,
                    deps = listOf(ModuleDependency("missing-base", 100)),
                ),
            ),
        )
        assertTrue(HotPatchPolicy.resolveInstallOrder("carplay-byd", missingCatalog, emptyMap()) is HotPatchPolicy.DependencyPlan.Missing)

        // 7. 清单 JSON 往返编解码一致性
        val encoded = HotPatchJson.encodeCatalog(baseCatalog)
        val decoded = HotPatchJson.parseCatalog(encoded)
        assertEquals(2, decoded.patches.size)
        assertEquals("carplay-byd", decoded.patches[1].module)
        assertEquals(500, decoded.patches[1].deps.single().minVersion)
    }
}

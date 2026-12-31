package org.caro.receiver.connection

import org.caro.receiver.diagnostics.DiagnosticsLogPipeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BluetoothAddressProbeTest {
    @Test fun slowPathDoesNotLockSnapshotAndMissIsCached() {
        val probe = BluetoothAddressProbe({ 100L }, 60000) { _, _ -> }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            probe.read(true) {
                pool.submit<BluetoothProbeSnapshot> { probe.snapshot() }.get(2, java.util.concurrent.TimeUnit.SECONDS)
                emptySequence()
            }
            assertNull(probe.read(true) { error("重复探测") })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun embeddedBoundaries() {
        assertEquals(real, BluetoothAddressParsers.embeddedAddress("text=[$real]"))
        for (c in "aF9:") {
            assertNull(BluetoothAddressParsers.embeddedAddress("$c$real"))
            assertNull(BluetoothAddressParsers.embeddedAddress("$real$c"))
        }
    }
    /** 全局 OUI 真地址（bit0=0 单播, bit1=0 全局唯一）。 */
    private val real = "8C:11:22:33:44:55"
    private val secondGlobal = "00:11:22:33:44:66"

    /** 本地管理地址（bit1=1，如投影仪 bdaddr_path 错值 22:22:...），应降档至 T2=10。 */
    private val localWrong = "22:22:33:44:55:66"

    private fun probeWith(vararg readings: Pair<BluetoothEvidence, String?>): Pair<BluetoothAddressProbe, List<Pair<String, String>>> {
        val reports = mutableListOf<Pair<String, String>>()
        val probe = BluetoothAddressProbe({ 1_000L }, 60_000L) { source, result -> reports += source to result }
        probe.read(true) {
            readings.asSequence().mapIndexed { index, (source, address) ->
                BluetoothAddressProbe.Path("路径 $index", source) { address }
            }
        }
        return probe to reports
    }

    private fun select(vararg readings: Pair<BluetoothEvidence, String?>): String? =
        probeWith(*readings).first.snapshot().address

    @Test
    fun projectorScenarioPropertyT0BeatsStaticFileAndLocalAdministeredT2() {
        val reports = mutableListOf<Pair<String, String>>()
        val probe = BluetoothAddressProbe({ 1_000L }, 60_000L) { source, result -> reports += source to result }
        val address = probe.read(true) {
            sequenceOf(
                BluetoothAddressProbe.Path("BluetoothAdapter.getAddress", BluetoothEvidence.ADAPTER) { "02:00:00:00:00:00" },
                BluetoothAddressProbe.Path("反射 IBluetooth", BluetoothEvidence.REFLECTION) { throw SecurityException() },
                BluetoothAddressProbe.Path("系统属性 persist.xgimi.bt.mac", BluetoothEvidence.PROPERTY) { real },
                BluetoothAddressProbe.Path("静态地址文件 ro.bt.bdaddr_path", BluetoothEvidence.STATIC_FILE) { localWrong },
            )
        }
        assertEquals(real, address, "T0=100 厂商属性真值应战胜 T2=10 静态文件错值，不再平票判空")
        val snap = probe.snapshot()
        assertEquals(BluetoothProbeStatus.VERIFIED, snap.status)
        assertEquals(100, snap.score)
        assertEquals(BluetoothTrustTier.T0, snap.topTier)
        assertNull(snap.warningMessage)
        assertEquals(9, reports.size)
        assertTrue(reports.all { it.first == "蓝牙MAC探测" })
        assertTrue(reports.take(8).withIndex().all { (i, row) -> row.second.startsWith("${i + 1} ") })
        assertTrue(reports[0].second.contains("硬排除 MAC=02:00:00:00:00:00（系统占位）"))
        assertTrue(reports[2].second.contains("MAC=$real"))
        assertTrue(reports[2].second.contains("T0=+100"))
        assertTrue(reports[4].second.contains("MAC=$localWrong"))
        assertTrue(reports[4].second.contains("本地管理地址降档 T2=10"))
        assertTrue(reports.last().second.contains("加权定案采用 MAC=$real"))
        assertTrue(reports.last().second.contains("总分=100"))
        assertTrue(reports.last().second.contains("耗时"))
        // 原始日志保留完整 MAC 供关脱敏排障；经脱敏管线后全部非占位 MAC 必须遮掩，占位地址保留
        for ((source, body) in reports) {
            val redacted = DiagnosticsLogPipeline.redactSensitive("$source：$body")
            assertFalse(real in redacted, "脱敏开时不得泄露完整真 MAC：$redacted")
            assertFalse(localWrong in redacted, "脱敏开时不得泄露完整本地管理 MAC：$redacted")
        }
        assertTrue("02:00:00:00:00:00" in DiagnosticsLogPipeline.redactSensitive(reports[0].second))
        assertTrue("8C:**:**:**:44:55" in DiagnosticsLogPipeline.redactSensitive(reports[2].second))
        assertTrue("22:**:**:**:55:66" in DiagnosticsLogPipeline.redactSensitive(reports[4].second))
        assertEquals(real, probe.read(false) { error("已验证缓存应直接复用") })
        assertEquals(9, reports.size)
    }

    @Test
    fun preProbeSummaryAndCachePreservedLogIncludeFullMacAndRedactCleanly() {
        var now = 1_000L
        val reports = mutableListOf<String>()
        val probe = BluetoothAddressProbe({ now }, 60_000L, verifiedTtlMillis = 300_000L) { source, body ->
            reports += "$source：$body"
        }
        assertEquals(real, probe.read(true) { sequenceOf(BluetoothAddressProbe.Path("属性", BluetoothEvidence.PROPERTY) { real }) })
        val summary = probe.snapshot().formatPreProbeSummary()
        assertTrue("MAC=$real" in summary)
        val redactedSummary = DiagnosticsLogPipeline.redactSensitive("启动预探测全部完成：蓝牙MAC=$summary")
        assertFalse(real in redactedSummary)
        assertTrue("MAC=8C:**:**:**:44:55" in redactedSummary)

        now += 300_000L
        reports.clear()
        probe.refresh(true, "定时复核") {
            sequenceOf(BluetoothAddressProbe.Path("静态文件", BluetoothEvidence.STATIC_FILE) { secondGlobal })
        }
        assertTrue(reports.last().contains("保留既有缓存 MAC=$real"))
        for (line in reports) {
            val redacted = DiagnosticsLogPipeline.redactSensitive(line)
            assertFalse(real in redacted)
            assertFalse(secondGlobal in redacted)
        }
    }

    @Test
    fun onlyT2StaticFilesOrLocalAdministeredNeverWinAloneAndMarkUnverified() {
        val (probeStatic, _) = probeWith(
            BluetoothEvidence.STATIC_FILE to real,
            BluetoothEvidence.SYSFS to real,
            BluetoothEvidence.CONFIG to real,
        )
        assertNull(probeStatic.snapshot().address, "仅 T2 静态文件（总分 30 < 60 且无权威路）绝不单独定案")
        assertEquals(BluetoothProbeStatus.UNVERIFIED, probeStatic.snapshot().status)
        assertNotNull(probeStatic.snapshot().warningMessage)

        // 即使 T0 路返回本地管理地址（bit1=1），也会自动降档到 T2=10，不能单独定案
        val (probeLocalOnly, _) = probeWith(BluetoothEvidence.PROPERTY to localWrong)
        assertNull(probeLocalOnly.snapshot().address)
        assertEquals(BluetoothProbeStatus.UNVERIFIED, probeLocalOnly.snapshot().status)
        assertEquals(10, probeLocalOnly.snapshot().score)
    }

    @Test
    fun globalT1BeatsDemotedLocalAdministeredEvenWhenLocalCameFromT0() {
        val address = select(
            BluetoothEvidence.PROPERTY to localWrong,
            BluetoothEvidence.ADAPTER to real,
        )
        assertEquals(real, address, "全局地址 T1=60 应战胜降档本地管理地址 T2=10")
    }

    @Test
    fun secureRuntimeTruthBeatsStaleVendorPropertyOnT0Conflict() {
        // 回归：vivo/BYD10 上厂商 persist 属性残留过期地址、Settings.Secure 是蓝牙协议栈写的运行时真值，
        // 旧逻辑整轮判空 → 回退手填（手填还常抄错）。新逻辑裁决采信 SECURE，不再判空。
        val reports = mutableListOf<String>()
        val probe = BluetoothAddressProbe({ 1_000L }, 60_000L) { _, result -> reports += result }
        val address = probe.read(true) {
            sequenceOf(
                BluetoothAddressProbe.Path("Secure", BluetoothEvidence.SECURE) { real },
                BluetoothAddressProbe.Path("属性", BluetoothEvidence.PROPERTY) { secondGlobal },
            )
        }
        assertEquals(real, address, "Settings.Secure 运行时真值应裁决战胜可能过期的厂商 persist 拷贝")
        assertEquals(BluetoothProbeStatus.VERIFIED, probe.snapshot().status)
        assertNull(probe.snapshot().warningMessage)
        assertTrue(reports.last().contains("裁决"))
        assertTrue(reports.last().contains("运行时真值"))
    }

    @Test
    fun conflictingSameEvidenceRoutesStillDoNotGuessAndRetestOnRefresh() {
        var now = 1_000L
        val reports = mutableListOf<String>()
        val probe = BluetoothAddressProbe({ now }, 60_000L) { _, result -> reports += result }

        // 同级真冲突（两路 persist 属性各执一词）：维持不猜测，判空待复测
        val first = probe.read(true) {
            sequenceOf(
                BluetoothAddressProbe.Path("属性A", BluetoothEvidence.PROPERTY) { real },
                BluetoothAddressProbe.Path("属性B", BluetoothEvidence.PROPERTY) { secondGlobal },
            )
        }
        assertNull(first, "同级 T0 各执一词绝不能猜测")
        assertEquals(BluetoothProbeStatus.CONFLICT, probe.snapshot().status)
        assertFalse(probe.snapshot().conflictRetested)
        assertNotNull(probe.snapshot().warningMessage)
        assertTrue(reports.last().contains("T0 冲突"))

        // 蓝牙状态变化触发异步复测：仍冲突则标记已复测并维持判空
        now += 5_000L
        val retested = probe.refresh(true, "蓝牙状态变化") {
            sequenceOf(
                BluetoothAddressProbe.Path("属性A", BluetoothEvidence.PROPERTY) { real },
                BluetoothAddressProbe.Path("属性B", BluetoothEvidence.PROPERTY) { secondGlobal },
            )
        }
        assertNull(retested.address)
        assertEquals(BluetoothProbeStatus.CONFLICT, retested.status)
        assertTrue(retested.conflictRetested)
    }

    @Test
    fun diskCacheAloneVerifiesWhenAllLiveRoutesBlocked() {
        // 回归：vivo 把属性/sysfs/设置表全锁死（SECURE 对三方 App 返回空），活路只剩 ADB 且未授权时，
        // 冷启动靠磁盘上「曾验证过」的地址兜底，不再退回手填身份。
        val probe = BluetoothAddressProbe({ 1_000L }, 60_000L) { _, _ -> }
        val address = probe.read(true) {
            sequenceOf(
                BluetoothAddressProbe.Path("磁盘缓存（曾验证兜底）", BluetoothEvidence.CACHE) { real },
                BluetoothAddressProbe.Path("Secure", BluetoothEvidence.SECURE) { null },
                BluetoothAddressProbe.Path("属性", BluetoothEvidence.PROPERTY) { null },
            )
        }
        assertEquals(real, address, "磁盘缓存曾验证地址应在全部活路失败时兜底定案")
        assertEquals(BluetoothProbeStatus.VERIFIED, probe.snapshot().status)
        assertEquals(100, probe.snapshot().score)
        assertEquals(BluetoothTrustTier.T0, probe.snapshot().topTier)
    }

    @Test
    fun freshAuthoritativeBeatsStaleDiskCacheOnT0Conflict() {
        // 回归：磁盘缓存只是「曾验证」的旧值，新鲜权威来源（哪怕只是厂商属性）出现不同地址时必须让位，
        // 且新值回写缓存（写入侧在 HostBluetoothAddress，此处验证裁决方向）。
        val probe = BluetoothAddressProbe({ 1_000L }, 60_000L) { _, _ -> }
        val address = probe.read(true) {
            sequenceOf(
                BluetoothAddressProbe.Path("磁盘缓存（曾验证兜底）", BluetoothEvidence.CACHE) { secondGlobal },
                BluetoothAddressProbe.Path("属性", BluetoothEvidence.PROPERTY) { real },
            )
        }
        assertEquals(real, address, "新鲜权威来源必须战胜磁盘缓存旧值")
        assertEquals(BluetoothProbeStatus.VERIFIED, probe.snapshot().status)
    }

    @Test
    fun refreshOnlyUpdatesVerifiedCacheOnNewT0AndNeverOverturnsOnT2() {
        var now = 1_000L
        val probe = BluetoothAddressProbe({ now }, 60_000L, verifiedTtlMillis = 300_000L) { _, _ -> }
        assertEquals(real, probe.read(true) { sequenceOf(BluetoothAddressProbe.Path("属性", BluetoothEvidence.PROPERTY) { real }) })
        assertFalse(probe.needsBackgroundRefresh())

        // 仅 T2 给出不同地址：绝不推翻既有 T0 缓存
        now += 300_000L
        assertTrue(probe.needsBackgroundRefresh())
        val afterT2 = probe.refresh(true, "定时复核") {
            sequenceOf(BluetoothAddressProbe.Path("静态文件", BluetoothEvidence.STATIC_FILE) { secondGlobal })
        }
        assertEquals(real, afterT2.address, "T2 差异绝不能推翻已验证缓存")
        assertEquals(BluetoothProbeStatus.VERIFIED, afterT2.status)

        // 仅 T1 给出不同地址：也不推翻既有 T0 缓存
        now += 300_000L
        val afterT1 = probe.refresh(true, "蓝牙状态变化") {
            sequenceOf(BluetoothAddressProbe.Path("Adapter", BluetoothEvidence.ADAPTER) { secondGlobal })
        }
        assertEquals(real, afterT1.address)

        // 新 T0 给出不同全局地址：更新缓存
        now += 300_000L
        val afterNewT0 = probe.refresh(true, "蓝牙状态变化") {
            sequenceOf(BluetoothAddressProbe.Path("ADB", BluetoothEvidence.ADB) { secondGlobal })
        }
        assertEquals(secondGlobal, afterNewT0.address, "新的 T0/T0' 真值应更新缓存")
        assertEquals(100, afterNewT0.score)
    }

    @Test
    fun duplicateAliasesInSameEvidenceDoNotStackScore() {
        val (probe, reports) = probeWith(
            BluetoothEvidence.PROPERTY to real,
            BluetoothEvidence.PROPERTY to real,
            BluetoothEvidence.SECURE to real,
        )
        assertEquals(real, probe.snapshot().address)
        assertEquals(200, probe.snapshot().score, "PROPERTY 重复别名只计一次 100，加 SECURE=100 共 200")
        assertTrue(reports[2].second.contains("同路重复不叠加"))
    }

    @Test
    fun rejectsPlaceholderBroadcastRepeatedBytesAndMulticast() {
        val invalid = listOf(
            "02:00:00:00:00:00",
            "00:00:00:00:00:00",
            "FF:FF:FF:FF:FF:FF",
            "22:22:22:22:22:22",
            "01:11:22:33:44:55",
            "invalid",
        )
        for (address in invalid) assertNull(BluetoothAddressPolicy.normalize(address), "应过滤无效候选")
        assertNull(select(*invalid.map { BluetoothEvidence.ADAPTER to it }.toTypedArray()))
    }

    @Test
    fun parsesOnlyExplicitOrUnambiguousHardwareAddresses() {
        assertEquals(real, BluetoothAddressParsers.embeddedAddress("BT address=$real; version=1"))
        assertNull(BluetoothAddressParsers.embeddedAddress("one=$real other=$secondGlobal"))
        assertEquals(real, BluetoothAddressParsers.commandAddress("Address: $real"))
        assertEquals(real, BluetoothAddressParsers.hciAddress("hci0: Type: Primary\n BD Address: $real ACL MTU: 1021:8"))
        assertEquals(real, BluetoothAddressParsers.helperAddress("CARO_DEV_READ|BT|$real"))
    }

    @Test
    fun cachesMissesUntilCooldownOrPermissionChange() {
        var now = 100L
        var scans = 0
        val probe = BluetoothAddressProbe({ now }, 60_000L) { _, _ -> }
        val paths = {
            scans++
            sequenceOf(
                BluetoothAddressProbe.Path("invalid", BluetoothEvidence.ADAPTER) { "wrong" },
                BluetoothAddressProbe.Path("zero", BluetoothEvidence.SECURE) { "00:00:00:00:00:00" },
                BluetoothAddressProbe.Path("broadcast", BluetoothEvidence.PROPERTY) { "FF:FF:FF:FF:FF:FF" },
            )
        }
        assertNull(probe.read(false, paths))
        now += 5_000
        assertNull(probe.read(false, paths))
        assertEquals(1, scans)
        assertNull(probe.read(true, paths))
        assertEquals(2, scans)
        now += 60_000
        assertNull(probe.read(true, paths))
        assertEquals(3, scans)
    }

    @Test
    fun configAndDumpParsersExtractOnlyHostAdapterAddress() {
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            BluetoothAddressParsers.adapterConfig(
                "[Peer]\nAddress=00:11:22:33:44:55\n[Adapter]\nAddress = AA:BB:CC:DD:EE:FF\n",
            ),
        )
        assertNull(BluetoothAddressParsers.adapterConfig("[Adapter]\nName=Host\n[Peer]\nAddress=00:11:22:33:44:55"))
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            BluetoothAddressParsers.managerDump(
                "Bluetooth Status\n  enabled: true\n  Address: AA:BB:CC:DD:EE:FF\n\nBonded devices\nAddress: 00:11:22:33:44:55",
            ),
        )
        assertNull(BluetoothAddressParsers.managerDump("Bluetooth Status\n  enabled: true\n\nBonded devices\nAddress: 00:11:22:33:44:55"))
    }
}

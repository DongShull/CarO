package io.github.dongshull.caro.multidevice

import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.wireless.WirelessPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiDeviceLogicTest {

    private val huawei = SavedPhoneProfile(
        id = "AA:BB:CC:DD:EE:01",
        displayName = "主驾华为 Mate 60",
        protocolId = MultiDeviceLogic.PROTOCOL_HICAR,
        bluetoothAddress = "AA:BB:CC:DD:EE:01",
    )
    private val iphone = SavedPhoneProfile(
        id = "AA:BB:CC:DD:EE:02",
        displayName = "副驾 iPhone 16 Pro",
        protocolId = MultiDeviceLogic.PROTOCOL_CARPLAY,
        bluetoothAddress = "AA:BB:CC:DD:EE:02",
    )
    private val workPhone = SavedPhoneProfile(
        id = "AA:BB:CC:DD:EE:03",
        displayName = "备用荣耀",
        protocolId = MultiDeviceLogic.PROTOCOL_HICAR,
        bluetoothAddress = "AA:BB:CC:DD:EE:03",
    )

    @Test
    fun bluetoothAclHonorsWiredOnlyAndUnavailableOrDisabledProfiles() {
        val ignore = MultiDeviceLogic.BluetoothAclRoute.IGNORE
        val available = setOf("hicar", "carplay")
        assertEquals(ignore, MultiDeviceLogic.bluetoothAclRoute(true, true, iphone, available, true))
        assertEquals(ignore, MultiDeviceLogic.bluetoothAclRoute(true, false, null, available, true))
        assertEquals(ignore, MultiDeviceLogic.bluetoothAclRoute(false, true, iphone.copy(enabled = false), available, true))
        assertEquals(ignore, MultiDeviceLogic.bluetoothAclRoute(false, false, iphone, setOf("hicar"), true))
    }

    @Test
    fun bluetoothAclRequiresGeneralTriggerUnlessAnOptedInProfileMatches() {
        val available = setOf("hicar", "carplay")
        assertEquals(
            MultiDeviceLogic.BluetoothAclRoute.IGNORE,
            MultiDeviceLogic.bluetoothAclRoute(false, true, null, available, false),
        )
        assertEquals(
            MultiDeviceLogic.BluetoothAclRoute.PRIORITY,
            MultiDeviceLogic.bluetoothAclRoute(false, true, iphone, available, false),
        )
        assertEquals(
            MultiDeviceLogic.BluetoothAclRoute.FALLBACK,
            MultiDeviceLogic.bluetoothAclRoute(false, false, null, available, true),
        )
    }

    @Test
    fun buildsStrictPriorityOrderWhenPreferConnectedIsOff() {
        val queue = MultiDeviceLogic.buildCandidateQueue(
            profiles = listOf(huawei, iphone, workPhone),
            availableProtocols = setOf("hicar", "carplay"),
            connectedBtMacs = setOf(iphone.bluetoothAddress),
            preferConnectedBluetooth = false,
        )
        assertEquals(listOf(huawei.id, iphone.id, workPhone.id), queue.map { it.id })
    }

    @Test
    fun prioritizesConnectedBluetoothPhonesWhilePreservingRelativeRank() {
        // #1 不在车内，#2 和 #3 蓝牙在线：优先试 #2 → #3，最后再试 #1。
        val queue = MultiDeviceLogic.buildCandidateQueue(
            profiles = listOf(huawei, iphone, workPhone),
            availableProtocols = setOf("hicar", "carplay"),
            connectedBtMacs = setOf(workPhone.bluetoothAddress, iphone.bluetoothAddress),
            preferConnectedBluetooth = true,
        )
        assertEquals(listOf(iphone.id, workPhone.id, huawei.id), queue.map { it.id })
    }

    @Test
    fun filtersDisabledProfilesAndUnavailableProtocols() {
        val disabledIphone = iphone.copy(enabled = false)
        val queue = MultiDeviceLogic.buildCandidateQueue(
            profiles = listOf(huawei, disabledIphone, workPhone),
            availableProtocols = setOf("hicar"),
            connectedBtMacs = emptySet(),
            preferConnectedBluetooth = true,
        )
        assertEquals(listOf(huawei.id, workPhone.id), queue.map { it.id })
    }

    @Test
    fun moveAndPromoteAdjustPriorityCleanly() {
        val list = listOf(huawei, iphone, workPhone)
        val moved = MultiDeviceLogic.movePriority(list, iphone.id, -1)
        assertEquals(listOf(iphone.id, huawei.id, workPhone.id), moved.map { it.id })

        val promoted = MultiDeviceLogic.promoteToFirst(list, workPhone.id)
        assertEquals(listOf(workPhone.id, huawei.id, iphone.id), promoted.map { it.id })
    }

    @Test
    fun guessesProtocolFromDeviceName() {
        val both = setOf("hicar", "carplay")
        assertEquals("carplay", MultiDeviceLogic.guessProtocolId("Zhang's iPhone 15", both))
        assertEquals("hicar", MultiDeviceLogic.guessProtocolId("HUAWEI Mate 60 Pro", both))
        assertEquals("hicar", MultiDeviceLogic.guessProtocolId("Zhang's iPhone 15", setOf("hicar")))
    }

    @Test
    fun jsonRoundTripPreservesOrderAndValidatesMacs() {
        val encoded = MultiDeviceLogic.encodeProfilesJson(listOf(huawei, iphone))
        val decoded = MultiDeviceLogic.decodeProfilesJson(encoded)
        assertEquals(listOf(huawei, iphone), decoded)
        assertNull(MultiDeviceLogic.normalizeMac("02:00:00:00:00:00"))
        assertEquals("AA:BB:**:**:EE:01", MultiDeviceLogic.maskMac("aa:bb:cc:dd:ee:01"))
    }

    @Test
    fun upsertLearnedPhonePreservesExistingRank() {
        val list = listOf(huawei, iphone)
        val updated = MultiDeviceLogic.upsertLearnedPhone(list, "carplay", iphone.bluetoothAddress, "New Name", 999L)
        assertEquals(listOf(huawei.id, iphone.id), updated.map { it.id })
        assertEquals(999L, updated[1].lastConnectedAtMs)
        assertEquals(iphone.displayName, updated[1].displayName)

        val appended = MultiDeviceLogic.upsertLearnedPhone(list, "hicar", workPhone.bluetoothAddress, "荣耀手机", 1000L)
        assertEquals(3, appended.size)
        assertTrue(appended.last().bluetoothAddress == workPhone.bluetoothAddress)
    }

    @Test
    fun upsertLearnedPhonePreservesProtocolAndThrottlesWithinOneHour() {
        val base = listOf(huawei.copy(lastConnectedAtMs = 10_000L))
        // 1 小时内且已有协议：跳过写入，返回原列表，且不覆盖原有 protocolId
        val withinHour = MultiDeviceLogic.upsertLearnedPhone(
            profiles = base,
            protocolId = "carplay",
            bluetoothAddress = huawei.bluetoothAddress,
            displayName = "Other Name",
            nowMs = 10_000L + MultiDeviceLogic.LEARN_TOUCH_MIN_INTERVAL_MS - 1L,
        )
        assertEquals(base, withinHour)
        assertEquals("hicar", withinHour[0].protocolId)

        // 超过 1 小时：更新 lastConnectedAtMs，但仍保留原有 protocolId
        val afterHour = MultiDeviceLogic.upsertLearnedPhone(
            profiles = base,
            protocolId = "carplay",
            bluetoothAddress = huawei.bluetoothAddress,
            displayName = "Other Name",
            nowMs = 10_000L + MultiDeviceLogic.LEARN_TOUCH_MIN_INTERVAL_MS,
        )
        assertEquals("hicar", afterHour[0].protocolId)
        assertEquals(10_000L + MultiDeviceLogic.LEARN_TOUCH_MIN_INTERVAL_MS, afterHour[0].lastConnectedAtMs)
    }

    @Test
    fun idleWaitNeverLaunchesWhilePreviousProtocolIsStillBusyOrStopping() {
        assertEquals(15_000L, MultiDeviceLogic.MAX_IDLE_WAIT_RETRIES * MultiDeviceLogic.IDLE_POLL_INTERVAL_MS)
        assertEquals(
            MultiDeviceLogic.IdleWaitDecision.KEEP_WAITING,
            MultiDeviceLogic.evaluateIdleWait(anyProtocolBusyOrStopping = true, retriesSoFar = 0),
        )
        assertEquals(
            MultiDeviceLogic.IdleWaitDecision.KEEP_WAITING,
            MultiDeviceLogic.evaluateIdleWait(anyProtocolBusyOrStopping = true, retriesSoFar = MultiDeviceLogic.MAX_IDLE_WAIT_RETRIES - 1),
        )
        assertEquals(
            MultiDeviceLogic.IdleWaitDecision.EXHAUST_BUSY_TIMEOUT,
            MultiDeviceLogic.evaluateIdleWait(anyProtocolBusyOrStopping = true, retriesSoFar = MultiDeviceLogic.MAX_IDLE_WAIT_RETRIES),
        )
        assertEquals(
            MultiDeviceLogic.IdleWaitDecision.LAUNCH,
            MultiDeviceLogic.evaluateIdleWait(anyProtocolBusyOrStopping = false, retriesSoFar = MultiDeviceLogic.MAX_IDLE_WAIT_RETRIES),
        )
    }

    @Test
    fun wirelessTrackerIgnoresOldAttemptStatesAndTracksOnlyNewAttempt() {
        val tracker = CandidateAttemptTracker(
            launchGeneration = 1L,
            protocolId = MultiDeviceLogic.PROTOCOL_HICAR,
            baselineAttempt = 5,
        )
        // 旧尝试 #5 的活跃、收尾、空闲转换必须全部忽略，不能误判新候选失败烧穿队列。
        assertEquals(CandidateAttemptTracker.Outcome.IGNORE, tracker.onWirelessState(WirelessPhase.CONNECTING, active = true, attempt = 5))
        assertEquals(CandidateAttemptTracker.Outcome.IGNORE, tracker.onWirelessState(WirelessPhase.STOPPING, active = true, attempt = 5))
        assertEquals(CandidateAttemptTracker.Outcome.IGNORE, tracker.onWirelessState(WirelessPhase.IDLE, active = false, attempt = 5))
        assertFalse(tracker.becameActive)

        // 新尝试 #6 真正启动并失败回 IDLE，才触发降级。
        assertEquals(CandidateAttemptTracker.Outcome.ACTIVE, tracker.onWirelessState(WirelessPhase.PREPARING, active = true, attempt = 6))
        assertTrue(tracker.becameActive)
        assertEquals(CandidateAttemptTracker.Outcome.IGNORE, tracker.onWirelessState(WirelessPhase.STOPPING, active = true, attempt = 6))
        assertEquals(CandidateAttemptTracker.Outcome.ENDED, tracker.onWirelessState(WirelessPhase.IDLE, active = false, attempt = 6))
    }

    @Test
    fun wirelessTrackerHandlesConflatedImmediateEndAndProjectionForNewAttempt() {
        val conflated = CandidateAttemptTracker(2L, MultiDeviceLogic.PROTOCOL_HICAR, baselineAttempt = 5)
        assertEquals(CandidateAttemptTracker.Outcome.ENDED, conflated.onWirelessState(WirelessPhase.IDLE, active = false, attempt = 6))

        val projecting = CandidateAttemptTracker(3L, MultiDeviceLogic.PROTOCOL_HICAR, baselineAttempt = 6)
        assertEquals(CandidateAttemptTracker.Outcome.IGNORE, projecting.onWirelessState(WirelessPhase.PROJECTING, active = true, attempt = 6))
        assertEquals(CandidateAttemptTracker.Outcome.PROJECTING, projecting.onWirelessState(WirelessPhase.PROJECTING, active = true, attempt = 7))
        assertTrue(projecting.becameActive)
    }

    @Test
    fun extensionTrackerIgnoresStaleStoppingAndTracksNewLaunchOrPresenceWait() {
        val tracker = CandidateAttemptTracker(
            launchGeneration = 4L,
            protocolId = MultiDeviceLogic.PROTOCOL_CARPLAY,
            baselineAttempt = 2,
        )
        // 旧会话 STOPPING → IDLE 不应置位 becameActive，也不能提前降级。
        assertEquals(CandidateAttemptTracker.Outcome.IGNORE, tracker.onExtensionState(ProjectionPhase.STOPPING, attempt = 2))
        assertFalse(tracker.becameActive)
        assertEquals(CandidateAttemptTracker.Outcome.IGNORE, tracker.onExtensionState(ProjectionPhase.IDLE, attempt = 2))

        // CarPlay 蓝牙在场门控等待（不递增 attempt）进入 WAITING 后回到 IDLE 应正常判定结束。
        assertEquals(CandidateAttemptTracker.Outcome.ACTIVE, tracker.onExtensionState(ProjectionPhase.WAITING, attempt = 2))
        assertTrue(tracker.becameActive)
        assertEquals(CandidateAttemptTracker.Outcome.ENDED, tracker.onExtensionState(ProjectionPhase.IDLE, attempt = 2))

        // 新 attempt 直接被 StateFlow 合并到 IDLE 也能识别结束。
        val conflated = CandidateAttemptTracker(5L, MultiDeviceLogic.PROTOCOL_CARPLAY, baselineAttempt = 2)
        assertEquals(CandidateAttemptTracker.Outcome.ENDED, conflated.onExtensionState(ProjectionPhase.IDLE, attempt = 3))
    }
}

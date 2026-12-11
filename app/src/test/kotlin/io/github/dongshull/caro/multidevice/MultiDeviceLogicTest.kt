package io.github.dongshull.caro.multidevice

import kotlin.test.Test
import kotlin.test.assertEquals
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
}

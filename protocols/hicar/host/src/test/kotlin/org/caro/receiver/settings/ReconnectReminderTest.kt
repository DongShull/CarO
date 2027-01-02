package org.caro.receiver.settings

import org.caro.receiver.connection.Phase
import org.caro.receiver.wireless.WirelessPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReconnectReminderTest {
    @Test fun sharedDpiRemindsBothTransportsWithoutExtraItemsOnMirrorSwitch() {
        val dpi = PendingSetting.FUSION_DPI
        val scale = PendingSetting.UI_SCALE
        val before = mapOf(dpi to "170", scale to "")
        val after = before + (dpi to "180")
        assertEquals(listOf(dpi), ReconnectReminder.changed(before, after, true, false))
        assertEquals(listOf(dpi), ReconnectReminder.changed(before, after, false, true))
        val mirror = mapOf(dpi to "", scale to "85")
        assertTrue(ReconnectReminder.changed(before, mirror, true, true).isEmpty())
        assertTrue(ReconnectReminder.changed(mirror, before, true, true).isEmpty())
    }

    @Test fun audioAndWiredMode() {
        val keys = listOf(PendingSetting.AUDIO_ENABLED, PendingSetting.NAV_GAIN, PendingSetting.WIRED_MODE)
        val updated = keys.associateWith { "changed" }
        assertEquals(keys, ReconnectReminder.changed(emptyMap(), updated, true, false))
        assertEquals(keys.dropLast(1), ReconnectReminder.changed(emptyMap(), updated, false, true))
    }
    private val base = mapOf(
        PendingSetting.CLARITY to "standard",
        PendingSetting.UI_SCALE to "100",
        PendingSetting.WIRELESS_MODE to "direct",
        PendingSetting.SCAN_PAUSE to "false",
    )

    private fun after(vararg changes: Pair<PendingSetting, String>) = base + changes

    @Test
    fun nothingToSayWhenNoConnectionIsRunning() {
        val changed = ReconnectReminder.changed(base, after(PendingSetting.CLARITY to "high"), wiredActive = false, wirelessActive = false)
        assertTrue(changed.isEmpty())
    }

    @Test
    fun listsChangedItemsInPageOrder() {
        val changed = ReconnectReminder.changed(
            base,
            after(PendingSetting.UI_SCALE to "85", PendingSetting.CLARITY to "high"),
            wiredActive = true,
            wirelessActive = false,
        )
        assertEquals(listOf(PendingSetting.UI_SCALE, PendingSetting.CLARITY), changed)
    }

    @Test
    fun changedBackToTheSameValueIsNotAChange() {
        assertTrue(ReconnectReminder.changed(base, after(), wiredActive = true, wirelessActive = true).isEmpty())
    }

    @Test
    fun wirelessOnlyItemsMatterOnlyForAWirelessConnection() {
        val modeChanged = after(PendingSetting.WIRELESS_MODE to "hotspot")
        assertTrue(ReconnectReminder.changed(base, modeChanged, wiredActive = true, wirelessActive = false).isEmpty())
        assertEquals(
            listOf(PendingSetting.WIRELESS_MODE),
            ReconnectReminder.changed(base, modeChanged, wiredActive = false, wirelessActive = true),
        )
    }

    @Test
    fun turningScanPauseOffIsImmediateButTurningItOnWaits() {
        val on = after(PendingSetting.SCAN_PAUSE to "true")
        assertEquals(listOf(PendingSetting.SCAN_PAUSE), ReconnectReminder.changed(base, on, wiredActive = false, wirelessActive = true))
        assertTrue(ReconnectReminder.changed(on, base, wiredActive = false, wirelessActive = true).isEmpty())
    }

    @Test
    fun whichPhasesHaveAlreadyReadTheSettings() {
        for (phase in listOf(Phase.WAITING_FOR_PHONE, Phase.CONNECTING, Phase.PAIRING, Phase.PROJECTING)) {
            assertTrue(ReconnectReminder.wiredUsesOldSettings(phase), "$phase")
        }
        for (phase in listOf(Phase.IDLE, Phase.STOPPING, Phase.REPLUG_REQUIRED)) {
            assertFalse(ReconnectReminder.wiredUsesOldSettings(phase), "$phase")
        }
        assertTrue(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.WAITING_FOR_SCAN))
        assertTrue(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.PROJECTING))
        assertFalse(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.IDLE))
        assertFalse(ReconnectReminder.wirelessUsesOldSettings(WirelessPhase.STOPPING))
    }
}

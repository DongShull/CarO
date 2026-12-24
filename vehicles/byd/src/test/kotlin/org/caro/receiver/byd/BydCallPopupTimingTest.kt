package org.caro.receiver.byd

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BydCallPopupTimingTest {
    @Test
    fun repeatedDialogDuringCallSetupMustBypassDebounceAndRetryWithinFirstFrame() {
        assertTrue(BydCallPopupController.shouldSignalPopup(true, true, 5))
        assertTrue(BydCallPopupController.popupRetryDelays(true).first() in 1L..15L)
        assertTrue(BydCallPopupController.popupRetryDelays(true).last() >= 450L)
    }

    @Test
    fun duplicate504MustNotReplacePendingFastDialogRetry() {
        assertFalse(BydCallPopupController.shouldSignalPopup(false, true, 6))
        assertTrue(BydCallPopupController.shouldSignalPopup(false, false, 0))
        assertTrue(BydCallPopupController.shouldSignalPopup(false, true, 100))
    }
}

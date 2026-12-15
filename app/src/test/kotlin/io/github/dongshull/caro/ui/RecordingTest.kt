package io.github.dongshull.caro.ui

import kotlin.test.*

class RecordingTest {
    @Test fun permissionRetry() {
        assertTrue(requestRecording(true, false))
        assertFalse(requestRecording(false, false))
        assertFalse(requestRecording(true, true))
    }
}

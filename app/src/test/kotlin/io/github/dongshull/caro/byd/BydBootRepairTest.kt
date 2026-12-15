package io.github.dongshull.caro.byd

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BydBootRepairTest {
    @Test fun requireExactReadback() {
        val op = "RUN_IN_BACKGROUND"
        fun allowed(text: String) = BydBootRepairController.appOpAllowed(text, op)
        assertTrue(allowed("Uid mode: $op: allow; time=1"))
        assertFalse(allowed("No operations."))
        assertFalse(allowed("OTHER: allow"))
        assertFalse(allowed("$op: ignore\nOTHER: allow"))
        assertFalse(allowed("Uid mode: $op: deny\n$op: allow"))
    }
}

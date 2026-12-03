package io.github.juwanhwang.autoqqpet.hook

import org.junit.Assert.*
import org.junit.Test

class ShareTraceWindowTest {
    @Test fun captureIsOptInAndExpiresEvenIfUsbDisconnects() {
        var now = 100L
        val w = ShareTraceWindow { now }
        assertFalse(w.active())
        w.start()
        now += 179_999
        assertTrue(w.active())
        now++
        assertFalse(w.active())
        assertEquals(0, w.operation("page", "example"))
    }

    @Test fun identifiersAreLocalToOneLayerAndCapture() {
        val w = ShareTraceWindow { 200L }
        w.start()
        assertEquals(1, w.operation("page", "example"))
        assertEquals(1, w.operation("page", "example"))
        assertEquals(2, w.operation("request", "example"))
        assertEquals(0, w.operation("page", null))
        w.stop()
        assertFalse(w.active())
        w.start()
        assertEquals(1, w.operation("request", "example"))
    }
}

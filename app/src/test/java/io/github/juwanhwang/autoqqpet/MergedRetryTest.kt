package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.TickStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MergedRetryTest {
    @Test fun queuedWakePreservesFutureNetworkRetry() {
        assertTrue(TickStatus.awaitingRetry(TickStatus.netRetry("回调超时"), 60_000, 4_000))
        assertTrue(TickStatus.awaitingRetry("not-ready", 60_000, 4_000))
    }

    @Test fun dueOrMissingAlarmCanBeReplaced() {
        val result = TickStatus.netRetry("回调超时")
        assertFalse(TickStatus.awaitingRetry(result, 60_000, 60_000))
        assertFalse(TickStatus.awaitingRetry(result, 60_000, 61_000))
        assertFalse(TickStatus.awaitingRetry(result, 0, 4_000))
    }

    @Test fun ordinaryRoundStillAllowsMergedWake() {
        assertFalse(TickStatus.awaitingRetry("busy:story", 60_000, 4_000))
    }
}

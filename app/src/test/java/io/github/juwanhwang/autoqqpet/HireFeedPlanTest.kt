package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.pet.HireFeedPlan
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.store.MapPrefs
import io.github.juwanhwang.autoqqpet.store.SettingKeys as K
import org.junit.Assert.*
import org.junit.Test

class HireFeedPlanTest {
    @Test fun defaultsAndInvalidSettingsNeverSpend() {
        assertEquals(HireFeedPlan(), RunnerConfig.fromPrefs(MapPrefs(emptyMap())).hireFeed)
        assertEquals(listOf("off", "fixed", "target"), K.def("hire_feed_mode")?.choices)
        assertNull(K.coerce(K.HIRE_FEED_MODE, "unknown"))
        assertNull(K.coerce(K.HIRE_FEED_COUNT, 11))
        assertNull(K.coerce(K.HIRE_FEED_TARGET, 101))
        for (plan in listOf(HireFeedPlan(), HireFeedPlan("bad"), HireFeedPlan("fixed", 0),
            HireFeedPlan("target", target = 101))) {
            assertEquals(0, plan.run({ error("read") }, { error("stock") }, { error("feed") }).confirmed)
        }
    }

    @Test fun fixedCountRestartsForEachHireAndStopsAtFull() {
        var value = 55.0
        var writes = 0
        fun hire(n: Int) = HireFeedPlan("fixed", n).run({ value }, { 10L }) {
            writes++
            value = (value + 10).coerceAtMost(100.0)
            PetResult.Ok("")
        }.confirmed
        assertEquals(1, hire(1))
        assertEquals(1, hire(1))
        assertEquals(2, hire(2))
        assertEquals(1, hire(5))
        assertEquals(0, hire(1))
        assertEquals(5, writes)
    }

    @Test fun targetUsesActualReadingsIncludingOvershootAndSkipsIfAlreadyThere() {
        for (goal in listOf(70, 80, 90, 100)) {
            val plan = HireFeedPlan("target", target = goal)
            var value = goal - 12.5
            val result = plan.run({ value }, { 10L }) {
                value = (value + 10).coerceAtMost(100.0)
                PetResult.Ok("")
            }
            assertEquals(2, result.confirmed)
            assertTrue(value >= goal)
            assertEquals(0, plan.run({ value }, { error("stock") }, { error("feed") }).confirmed)
        }
    }

    @Test fun stockAndSingleHireLimitBoundConsumption() {
        for (amount in listOf(null, 0L, 2L, 1000L)) {
            var writes = 0
            val result = HireFeedPlan("target").run({ writes.toDouble() }, { amount }) {
                writes++
                PetResult.Ok("")
            }
            assertEquals(minOf(amount ?: 0, 10L).toInt(), writes)
            assertEquals(writes, result.confirmed)
        }
    }

    @Test fun missingOrInvalidHungerDoesNotMeanHungry() {
        assertNull(Parsers.hungerOrNull(emptyMap()))
        for (bad in listOf(null, Double.NaN, -1.0, 101.0)) {
            assertEquals(0, HireFeedPlan("fixed").run({ bad }, { error("stock") }, { error("feed") }).confirmed)
        }
    }

    @Test fun rejectionOrUnconfirmedProgressStopsAfterOneWrite() {
        for (reply in listOf(PetResult.Ok(""), PetResult.Unverified("timeout"), PetResult.Rejected(1, "拒绝"))) {
            for (after in listOf(null, 45.0, 50.0)) {
                var writes = 0
                val result = HireFeedPlan("target").run({ if (writes == 0) 50.0 else after }, { 8L }) {
                    writes++
                    reply
                }
                assertEquals(0, result.confirmed)
                assertEquals(1, writes)
            }
        }
    }
}

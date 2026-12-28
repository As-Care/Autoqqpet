package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.store.Store
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 防清空保护（2026-10-19 真机事故）：同一天的日账本，有内容的一侧永远不能被空的一侧盖掉。
 * 判定点两处共用 [Store.dailyEmptyOverwriteBlocked]：主存收 QQ 上交（saveBackup）、
 * QQ 启动恢复本地（DailyStore.adoptFromStore）。
 */
class StoreDailyGuardTest {

    private val counts = "done_work:3;pk:2"
    private val ledger = "08:00:00|work|45m|6400_abc"

    @Test fun sameDayEmptyOverFullBlocked() {
        assertTrue(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = 100, incomingCounts = "", incomingLedger = "",
                localDay = 100, localCounts = counts, localLedger = ledger,
            )
        )
        // 来件 counts/ledger 键整个缺失（解析成 null）同样算空
        assertTrue(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = 100, incomingCounts = null, incomingLedger = null,
                localDay = 100, localCounts = counts, localLedger = "",
            )
        )
        // 本地只要有台账（计数还没记上）也算有内容，照样拦
        assertTrue(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = 100, incomingCounts = "", incomingLedger = "",
                localDay = 100, localCounts = "", localLedger = ledger,
            )
        )
    }

    @Test fun sameDayNonEmptyIncomingPasses() {
        assertFalse(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = 100, incomingCounts = counts, incomingLedger = ledger,
                localDay = 100, localCounts = counts, localLedger = ledger,
            )
        )
        // 来件只有计数没台账也不算空，正常收下
        assertFalse(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = 100, incomingCounts = counts, incomingLedger = "",
                localDay = 100, localCounts = "", localLedger = ledger,
            )
        )
    }

    @Test fun crossDayEmptyNotBlocked() {
        // 跨天：新一天账本为空是正常的，不得拦（清零归档走 DailyStore 自己的跨天逻辑）
        assertFalse(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = 101, incomingCounts = "", incomingLedger = "",
                localDay = 100, localCounts = counts, localLedger = ledger,
            )
        )
    }

    @Test fun bothEmptyNotBlocked() {
        // 两边都空（首次安装、都还没记数）：收下无害，不拦
        assertFalse(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = 100, incomingCounts = "", incomingLedger = "",
                localDay = 100, localCounts = "", localLedger = "",
            )
        )
    }

    @Test fun missingDayNotBlocked() {
        // 来件没带日号：证不出同日，不拦（走原有行为）
        assertFalse(
            Store.dailyEmptyOverwriteBlocked(
                incomingDay = -1, incomingCounts = "", incomingLedger = "",
                localDay = -1, localCounts = counts, localLedger = ledger,
            )
        )
    }

    @Test fun jsonEntryPoints() {
        val full = """{"day":100,"counts":"done_work:3","ledger":"08:00:00|work|45m|6400_abc"}"""
        val empty = """{"day":100,"schema":2}"""
        assertTrue(Store.dailyOverwriteBlocked(empty, full))
        assertFalse(Store.dailyOverwriteBlocked(full, empty))
        assertFalse(Store.dailyOverwriteBlocked(empty, """{"day":99,"counts":"done_work:9","ledger":"x"}"""))
        assertFalse(Store.dailyOverwriteBlocked(empty, null))
        assertFalse(Store.dailyOverwriteBlocked("not json", full))
    }

    @Test fun guardKeepsUnlockChangesEvenIfLedgerIsEmptyOrDeliveryIsReordered() {
        val key = "job_unlock_pending:100:pet"
        val spent = "job_unlock_spent:100:pet"
        val old = JSONObject().put("day", 100).put("ledger", ledger)
            .put(key, """{"5_100":{"at":300,"cost":100}}""")
        val confirmed = JSONObject().put("day", 100).put(spent, 100L)
            .put(key, """{"5_100":{"at":300,"closed":true}}""")
        val accepted = Store.mergeDailyBackup(confirmed.toString(), old.toString())
        val replayed = JSONObject(Store.mergeDailyBackup(old.toString(), accepted))
        assertEquals(ledger, replayed.getString("ledger"))
        assertEquals(100L, replayed.getLong(spent))
        assertTrue(JSONObject(replayed.getString(key)).getJSONObject("5_100").getBoolean("closed"))
        val nextDay = Store.mergeDailyBackup("""{"day":101}""", accepted)
        val late = JSONObject(Store.mergeDailyBackup(old.toString(), nextDay))
        assertEquals(101, late.getInt("day"))
        assertFalse(late.has(spent))
        assertTrue(JSONObject(late.getString(key)).getJSONObject("5_100").getBoolean("closed"))
    }

    @Test fun sameDaySparseIncomingDoesNotWipeRichLocalBackup() {
        val rich = JSONObject()
            .put("__uin", "235703780")
            .put("day", 20815)
            .put("counts", "coinbag:8;friend_care:5")
            .put("settled", "6400_a,6400_b,6400_c")
            .put("started_ids", "6400_a,6400_b,6400_c")
            .put(
                "ledger",
                "00:05:18|work|45m|6400_a|结|赏=金币:484,工分:54\n00:50:44|work|45m|6400_b|结|赏=金币:484,工分:54",
            )
            .put("gold_curve", "100:82000;200:83000")
        val sparse = JSONObject()
            .put("__uin", "235703780")
            .put("day", 20815)
            .put("counts", "coinbag:2;hourglass_used:10")
            .put("settled", "6400_a")
            .put("started_ids", "6400_a,6400_d")
            .put("ledger", "00:05:18|work|45m|6400_a\n12:35:45|work|240m|6400_d")
            .put("gold_curve", "300:89000")

        val merged = JSONObject(Store.mergeDailyBackup(sparse.toString(), rich.toString()))
        val mergedLedger = merged.getString("ledger")
        assertTrue(mergedLedger.contains("6400_a"))
        assertTrue(mergedLedger.contains("赏=金币:484,工分:54"))
        assertTrue(mergedLedger.contains("6400_b"))
        assertTrue(mergedLedger.contains("6400_d"))
        assertTrue(merged.getString("settled").contains("6400_c"))
        assertTrue(merged.getString("started_ids").contains("6400_b"))
        assertTrue(merged.getString("started_ids").contains("6400_d"))
        val countMap = merged.getString("counts").split(";").associate { it.substringBefore(':') to it.substringAfter(':').toInt() }
        assertEquals(8, countMap["coinbag"])
        assertEquals(5, countMap["friend_care"])
        assertEquals(10, countMap["hourglass_used"])
        assertEquals("100:82000;200:83000;300:89000", merged.getString("gold_curve"))
    }
}

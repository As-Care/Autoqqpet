package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkEntry
import io.github.juwanhwang.autoqqpet.pet.SparkPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkStage
import io.github.juwanhwang.autoqqpet.pet.service.FriendApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SparkReliabilityTest {

    private lateinit var ctx: Context

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun buildPkPageBytes(uins: List<Long>, nextCursor: Long?, hasMore: Boolean): ByteArray = pb {
        for (u in uins) {
            msg(1) {
                msg(1) {
                    str(1, "友$u")
                    str(8, "pet_$u")
                }
                msg(2) {
                    num(1, u)
                    str(2, "友$u")
                }
            }
        }
        if (nextCursor != null) num(2, nextCursor)
        num(3, if (hasMore) 1 else 0)
    }

    @Test fun poolWithStatusRetriesTransientPageErrorsAndCompletes250Friends() {
        val totalPages = 25
        val failCounts = mutableMapOf(11L to 2, 20L to 2)
        val res = FriendApi.paginatePool(
            readPage = { reqBody ->
                val cursor = ProtoBuf.firstVarint(ProtoBuf.parseMessage(reqBody), 1)
                val pageNo = cursor + 1
                val left = failCounts[pageNo] ?: 0
                if (left > 0) {
                    failCounts[pageNo] = left - 1
                    error("transient timeout on page $pageNo")
                }
                val start = (pageNo - 1) * 10 + 1
                val uins = (start until start + 10).map { 100_000L + it }
                val hasMore = pageNo < totalPages
                buildPkPageBytes(uins, if (hasMore) pageNo else null, hasMore)
            },
            maxPages = 300,
            pageRetries = 3,
            retryDelayMs = 0L,
        )

        assertTrue(res.complete)
        assertEquals(250, res.friends.size)
    }

    @Test fun poolWithStatusMarksIncompleteWhenPageHardFailsAfterRetries() {
        val res = FriendApi.paginatePool(
            readPage = { reqBody ->
                val pageNo = ProtoBuf.firstVarint(ProtoBuf.parseMessage(reqBody), 1) + 1
                if (pageNo == 11L) error("hard fail on page 11")
                val start = (pageNo - 1) * 10 + 1
                val uins = (start until start + 10).map { 200_000L + it }
                buildPkPageBytes(uins, pageNo, true)
            },
            maxPages = 300,
            pageRetries = 3,
            retryDelayMs = 0L,
        )

        assertFalse(res.complete)
        assertEquals(100, res.friends.size)
    }

    @Test fun poolWithStatusSurvivesSingleOverlappingDuplicatePage() {
        val res = FriendApi.paginatePool(
            readPage = { reqBody ->
                val pageNo = ProtoBuf.firstVarint(ProtoBuf.parseMessage(reqBody), 1) + 1
                when (pageNo) {
                    1L -> buildPkPageBytes((1L..10L).toList(), 1L, true)
                    // 第 2 页恰好与第 1 页完全重叠（服务端排序微调），但 cursor 仍在推进且 hasMore=true
                    2L -> buildPkPageBytes((1L..10L).toList(), 2L, true)
                    3L -> buildPkPageBytes((11L..20L).toList(), null, false)
                    else -> error("unexpected page $pageNo")
                }
            },
            maxPages = 300,
            pageRetries = 2,
            retryDelayMs = 0L,
        )

        assertTrue(res.complete)
        assertEquals(20, res.friends.size)
    }

    @Test fun incompleteRosterMergeNeverShrinksFull500FriendCache() {
        val policy = FriendPolicy(ctx)

        val full500 = (1..500).map { "${300_000 + it}" to "友$it" }
        policy.rememberRoster(full500, full = true)
        val fullAtBefore = policy.fullRosterAt()
        assertEquals(500, policy.roster().size)
        assertTrue(fullAtBefore > 0L)

        // 模拟翻页残缺只读到前 100 人（full=false）：不得覆盖缩小为 100 人，且不刷新 fullRosterAt
        policy.rememberRoster(full500.take(100), full = false)
        assertEquals(500, policy.roster().size)
        assertEquals(fullAtBefore, policy.fullRosterAt())
    }

    @Test fun yesterdaySparkSnapshotResetsPokedTodayAfterMidnight() {
        val policy = FriendPolicy(ctx)

        val entries = listOf(
            SparkEntry("1001", "A", "p1", SparkStage.LIT, 10, pokedToday = true),
            SparkEntry("1002", "B", "p2", SparkStage.LIT, 8, pokedToday = true),
        )
        val yesterdayMs = System.currentTimeMillis() - 36 * 3600_000L
        policy.rememberSparks(entries, at = yesterdayMs)

        // 跨天后旧快照里的 pokedToday 必须归零，避免把昨天互踩的好友误跳过今天
        val read = policy.sparks()
        assertEquals(2, read.size)
        assertTrue(read.all { !it.pokedToday })

        // 当天快照保持 pokedToday=true
        policy.rememberSparks(entries, at = System.currentTimeMillis())
        assertTrue(policy.sparks().all { it.pokedToday })
    }

    @Test fun whitelistTargetsIncludeWhitelistUinsMissingFromPool() {
        val targets = SparkPolicy.manualTargets(
            roster = listOf("1001", "1002"),
            sparks = emptyList(),
            mode = FriendPolicy.MODE_WL,
            list = setOf("1002", "99999"),
            self = "1000",
            poked = emptySet(),
            skipped = emptySet(),
            lastDays = emptyMap(),
        )
        assertEquals(listOf("1002", "99999"), targets)
    }
}

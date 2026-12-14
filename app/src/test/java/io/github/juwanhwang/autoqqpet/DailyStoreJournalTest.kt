package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Reward
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 统一账本（2.1.13）：台账是唯一账本——步进度、今日计数、疲劳、实收全部从台账行现算。
 * 覆盖 2026-11-07 群友 Mormont 实报的形态：登记丢失的那节结算补行后步进度自动对齐；
 * 结算被拒的行不计完成与步进度、但墙钟仍进疲劳；实收记在行上、与场外存量不双计。
 */
@RunWith(RobolectricTestRunner::class)
class DailyStoreJournalTest {

    private fun freshStore(): DailyStore {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        return DailyStore(ctx)
    }

    private fun todayAt(minuteOfDay: Int): Long =
        java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() + minuteOfDay * 60_000L

    /** Mormont 形态：11 节学习全结算，步上原本只记 10 节——丢登记的那节补行并补归属后，步进度必须与台账一致。 */
    @Test fun lostRegistrationSessionReconcilesStepProgress() {
        val s = freshStore()
        for (i in 0 until 10) {
            s.noteSettledUncounted("6100_s$i", "study", todayAt(i * 60), 1800, stepId = "t2")
        }
        // 第 11 节：开工登记丢了，结算时先进台账（无归属），认出是未确认开工后补归属
        s.noteSettledUncounted("6100_lost", "study", todayAt(600), 1800)
        assertEquals(10 to 300, s.stepProgress("t2"))
        assertTrue(s.retagLedgerStep("6100_lost", "t2"))
        assertEquals(11 to 330, s.stepProgress("t2"))
        // 今日口径同源：已开工与已完成都应是 11
        assertEquals(11, s.counts()["study"])
        assertEquals(11, s.doneTally(Long.MAX_VALUE).study)
        assertEquals(330 * 60, s.doneTally(Long.MAX_VALUE).studyWorkSec)
    }

    /** 结算被拒：完成数与步进度不认，疲劳按墙钟照算（与被拒分支“耗时与奖励分开”的口径一致）。 */
    /** 哨兵高水位与步归属一览：高水位按轮次＋步位存取；归属一览按 stepProgress 同口径汇总每个步 id 名下的账。 */
    @Test fun stepPeakAndTagSummary() {
        val s = freshStore()
        assertNull(s.stepPeak(0, 1))
        s.noteStepPeak(0, 1, "s_old", 7, 187)
        assertEquals(Triple("s_old", 7, 187), s.stepPeak(0, 1))
        assertNull(s.stepPeak(0, 2))          // 步位不同互不干扰
        assertNull(s.stepPeak(1, 1))          // 轮次不同互不干扰
        s.noteStepPeak(0, 1, "s_new", 0, 0)   // 覆盖同一格
        assertEquals(Triple("s_new", 0, 0), s.stepPeak(0, 1))

        s.noteSettledUncounted("idA", "adventure", todayAt(60), 45 * 60L, stepId = "s1")   // 跑满 45 分钟
        s.noteSettledUncounted("idB", "adventure", todayAt(120), 45 * 60L, stepId = "s1")
        s.noteSettledUncounted("idC", "gold", todayAt(180), 12 * 60L, stepId = "s2")
        val sum = s.stepTagSummary()
        assertTrue(sum, sum.contains("s1=2次/90分钟"))
        assertTrue(sum, sum.contains("s2=1次/12分钟"))
    }

    @Test fun rejectedSessionExcludedFromProgressButCountsFatigue() {
        val s = freshStore()
        s.countTaskOnce("6100_r", "study", 30, seconds = 1800, stepId = "a")
        assertEquals(1 to 0, s.stepProgress("a"))                       // 进行中未结算：分钟不提前领先「今天」
        assertEquals(1 to 30, s.stepProgress("a", nowMs = Long.MAX_VALUE))
        s.markLedgerRejected("6100_r")
        assertEquals(0 to 0, s.stepProgress("a", nowMs = Long.MAX_VALUE))
        assertEquals(0, s.counts()["study"])
        assertEquals(0, s.doneTally(Long.MAX_VALUE).study)
        assertEquals(30, s.fatigueMinutes())
    }

    /** 实收记在台账行上：先到（行未落账走缓冲）与后到（直接写行）都只算一次；场外存量另算、不双计。 */
    @Test fun rewardsLiveOnLedgerRows() {
        val s = freshStore()
        s.attachRewards("6400_a", listOf(Reward("金币", 324), Reward("工分", 54)))   // 行还没落账 → 缓冲
        s.noteSettledUncounted("6400_a", "work", todayAt(60), 2700)                  // 落行时并入缓冲
        s.noteSettledUncounted("6400_b", "work", todayAt(180), 2700)
        s.attachRewards("6400_b", listOf(Reward("金币", 100)))                       // 行已在 → 直接写行
        s.addRewards(listOf(Reward("金币", 7)))                                      // 场外来源（照顾等）
        val r = s.rewards()
        assertEquals(324 + 100 + 7, r["金币"])
        assertEquals(54, r["工分"])
        // 再读一次不翻倍（现算是幂等的）
        assertEquals(324 + 100 + 7, s.rewards()["金币"])
    }

    /** 疲劳与今日计数都从同一批行出现算：混排一天后几本账必须互相一致。 */
    @Test fun allViewsDeriveFromSameRows() {
        val s = freshStore()
        s.noteSettledUncounted("6100_1", "study", todayAt(0), 1800, stepId = "a")
        s.noteSettledUncounted("6100_2", "study", todayAt(60), 1800, stepId = "a")
        s.noteSettledUncounted("6400_1", "work", todayAt(120), 2700, stepId = "b")
        s.noteSettledUncounted("6700_1", "adventure", todayAt(240), 45, stepId = "c")
        assertEquals(2 to 60, s.stepProgress("a"))
        assertEquals(1 to 45, s.stepProgress("b"))
        assertEquals(1 to 0, s.stepProgress("c"))   // 冒险 45 秒：精确秒累除 60 为 0 分钟（与 TodayTally 同口径）
        assertEquals(105, s.fatigueMinutes())       // 30+30+45，冒险不进疲劳
        assertEquals(0, s.adventureMinutes())       // 45 秒精确累加整除 60 为 0 分钟（与 tally.adventureMin 同口径）
        val t = s.doneTally(Long.MAX_VALUE)
        assertEquals(2, t.study); assertEquals(1, t.work); assertEquals(1, t.adventure)
        assertEquals((1800 + 1800 + 2700), t.studyWorkSec)
        assertEquals(45, t.adventureSec)
        val c = s.counts()
        assertEquals(2, c["study"]); assertEquals(1, c["work"]); assertEquals(1, c["adventure"])
    }

    /** 界面读的每步进度（sch_steps）：统一账本后必须由台账现算回填，否则排班页卡片永远是 0（2.1.13 实报）。 */
    @Test fun schStepsDerivedFromJournalForUi() {
        val s = freshStore()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE)
        // 冒险步结算：45s + 8s = 53s → 0 分钟；再加 45s = 98s → 1 分钟（精确秒累加整除 60，不再逐条向上取整）
        s.noteSettledUncounted("6700_a", "adventure", todayAt(60), 45, stepId = "s1")
        s.noteSettledUncounted("6700_b", "adventure", todayAt(120), 8, stepId = "s1")
        assertEquals("0:s1:2:0", prefs.getString("sch_steps", null))
        assertEquals(2 to 0, s.stepProgress("s1"))
        s.noteSettledUncounted("6700_c", "adventure", todayAt(180), 45, stepId = "s1")
        assertEquals("0:s1:3:1", prefs.getString("sch_steps", null))
        assertEquals(3 to 1, s.stepProgress("s1"))
    }

    /**
     * 启动 3 次 4h 打工、每次都被用户手动召回：台账必须改写为实际秒数并打「提前召回」标，
     * 绝不能按 3×4h = 12h 虚算进今日打工时长、疲劳或排班步进度。
     */
    @Test fun earlyRecalledFourHourWorksDoNotAccumulateTwelveHours() {
        val s = freshStore()
        s.countTaskOnce("6400_r1", "work", 240, seconds = 14400, stepId = "g3")
        assertEquals(240, s.fatigueMinutes())
        assertTrue(s.markEarlyRecalled("6400_r1", actualSeconds = 30L, markAborted = true))

        s.countTaskOnce("6400_r2", "work", 240, seconds = 14400, stepId = "g3")
        assertTrue(s.markEarlyRecalled("6400_r2", actualSeconds = 45L, markAborted = true))

        s.countTaskOnce("6400_r3", "work", 240, seconds = 14400, stepId = "g3")
        assertTrue(s.markEarlyRecalled("6400_r3", actualSeconds = 90L, markAborted = true))

        // 30s(0m) + 45s(0m) + 90s(1m) = 1 分钟，绝不是 720 分钟（12 小时）
        assertEquals(1, s.fatigueMinutes())
        assertEquals(0 to 0, s.stepProgress("g3"))
        assertEquals(0, s.counts()["work"])
        val tally = s.doneTally(Long.MAX_VALUE)
        assertEquals(0, tally.work)
        assertEquals(0, tally.studyWorkSec)
        val parsed = io.github.juwanhwang.autoqqpet.ui.data.LedgerParser.parse(s.ledger(), 30)
        assertTrue("提前召回行在时间线应标记隐藏，与「今天」口径一致", parsed.all { it.duplicate })
    }

    @Test fun resolveSettleDurationHandlesEarlyRecallAndNormalCompletion() {
        val start = 1_700_000_000_000L
        val fourHoursSec = 14400L
        val pendEnd = start + fourHoursSec * 1000L

        // 正常到期（允许 60s 内的时钟抖动）
        val normal = io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.resolveSettleDuration(
            fourHoursSec, pendEnd, start, pendEnd - 15_000L, isPending = true,
        )
        assertEquals(fourHoursSec, normal.actualSec)
        assertEquals(false, normal.earlyEnd)
        assertEquals(false, normal.abortedEarly)

        // 开工 40 秒后被手动召回 → 判为提前召回，实际时长 40s
        val quickRecall = io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.resolveSettleDuration(
            fourHoursSec, pendEnd, start, start + 40_000L, isPending = true,
        )
        assertEquals(40L, quickRecall.actualSec)
        assertEquals(true, quickRecall.earlyEnd)
        assertEquals(true, quickRecall.abortedEarly)

        // 跑了 2.5 小时后提前召回（超过一半）→ 按实际 9000s 记账而非 14400s
        val lateRecall = io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.resolveSettleDuration(
            fourHoursSec, pendEnd, start, start + 9_000_000L, isPending = true,
        )
        assertEquals(9000L, lateRecall.actualSec)
        assertEquals(true, lateRecall.earlyEnd)
        assertEquals(false, lateRecall.abortedEarly)

        // startMs 缺失时仍能从 pendEnd - nominal 反推实际耗时
        val inferredStart = io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.resolveSettleDuration(
            fourHoursSec, pendEnd, 0L, start + 120_000L, isPending = true,
        )
        assertEquals(120L, inferredStart.actualSec)
        assertEquals(true, inferredStart.earlyEnd)
        assertEquals(true, inferredStart.abortedEarly)
    }

    /** 20 页短池（200 人）不得覆盖 550 人的全量好友名册，且不得刷新 fullRosterAt 导致火花永久卡在 200 人。 */
    @Test fun partialFriendPoolDoesNotTruncateFullRosterFor500PlusFriends() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        val fp = io.github.juwanhwang.autoqqpet.pet.FriendPolicy(ctx)

        // 先落盘一次 200 人短池：fullRosterAt 必须保持为 0，这样火花仍会去拉全量 2000 人
        val short200 = (1..200).map { "1000$it" to "好友$it" }
        fp.rememberRoster(short200, full = false)
        assertEquals(200, fp.roster().size)
        assertEquals(0L, fp.fullRosterAt())

        // 拉取全量 550 人名册后，fullRosterAt 生效
        val full550 = (1..550).map { "1000$it" to "好友$it" }
        fp.rememberRoster(full550, full = true)
        assertEquals(550, fp.roster().size)
        val fullAt = fp.fullRosterAt()
        assertTrue(fullAt > 0L)

        // 随后 PK/福袋再次写 200 人短池（更新部分昵称），名册仍保持 550 人，不截断、不改写 fullRosterAt
        val refreshed200 = (1..200).map { "1000$it" to "新昵称$it" }
        fp.rememberRoster(refreshed200, full = false)
        assertEquals(550, fp.roster().size)
        assertEquals("新昵称1", fp.roster().first().second)
        assertEquals("好友550", fp.roster().last().second)
        assertEquals(fullAt, fp.fullRosterAt())
    }

    /** 对齐当日疲劳值：自动对齐清理历史被拒 240m 虚算行并归零偏移；手动校准可设任意值（含归零与大于台账）。 */
    @Test fun alignFatigueCleansRejectedRowsAndSupportsManualTarget() {
        val s = freshStore()
        // 模拟真机现场：30m 学习 + 240m 正常打工 + 2 条不同时刻的历史 240m|被拒（未带提前召回标）= 750m
        s.noteSettledUncounted("6100_ok", "study", todayAt(60), 1800)
        s.noteSettledUncounted("6400_ok", "work", todayAt(120), 14400)
        s.noteSettledUncounted("6400_rej1", "work", todayAt(380), 14400)
        s.markLedgerRejected("6400_rej1")
        s.noteSettledUncounted("6400_rej2", "work", todayAt(400), 14400)
        s.markLedgerRejected("6400_rej2")
        assertEquals(750, s.fatigueMinutes())

        // 一键按今日实际自动对齐 → 两条 240m|被拒被清理，回到真实 270m（4h30m）
        val (before, after) = s.alignFatigue(-1)
        assertEquals(750, before)
        assertEquals(270, after)
        assertEquals(270, s.fatigueMinutes())

        // 手动校准到 480m（满 8h）
        val (b2, a2) = s.alignFatigue(480)
        assertEquals(270, b2)
        assertEquals(480, a2)
        assertEquals(480, s.fatigueMinutes())

        // 手动归零（0m）
        val (b3, a3) = s.alignFatigue(0)
        assertEquals(480, b3)
        assertEquals(0, a3)
        assertEquals(0, s.fatigueMinutes())

        // 再次自动对齐 → 清除人工偏移，恢复实际台账 270m
        val (b4, a4) = s.alignFatigue(-1)
        assertEquals(0, b4)
        assertEquals(270, a4)
        assertEquals(270, s.fatigueMinutes())
    }

    /** A/B 双号切换踩踩：按当前 QQ 号隔离今日已踩与跳过记录，A 号踩过的好友不得挡住 B 号。 */
    @Test fun sparkPokedAndSkipAreIsolatedPerAccountUin() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        val fp = io.github.juwanhwang.autoqqpet.pet.FriendPolicy(ctx)

        val acctA = "235703780"
        val acctB = "1603088717"
        fp.markPoked("10001", acctA)
        fp.markPoked("10002", acctA)
        fp.markSparkSkip("10003", acctA)

        assertEquals(setOf("10001", "10002"), fp.pokedToday(acctA))
        assertEquals(setOf("10003"), fp.sparkSkipToday(acctA))
        // B 号完全不受 A 号已踩/跳过记录影响
        assertEquals(emptySet<String>(), fp.pokedToday(acctB))
        assertEquals(emptySet<String>(), fp.sparkSkipToday(acctB))

        fp.markPoked("10001", acctB)
        assertEquals(setOf("10001"), fp.pokedToday(acctB))
        assertEquals(setOf("10001", "10002"), fp.pokedToday(acctA))
    }
}

package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.AlarmScheduler
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.CatalogReader
import io.github.juwanhwang.autoqqpet.optimizer.RankPlanner
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.SideTasks
import io.github.juwanhwang.autoqqpet.pet.CareManager
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RankSpeedOptTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var daily: DailyStore

    interface DummyCb {
        fun onResult(code: Int, data: ByteArray?, extras: android.os.Bundle?)
    }

    class ScriptedDelegate {
        companion object {
            @Volatile var handler: ((ByteArray, String, Int, Int) -> Pair<Int, ByteArray>)? = null
        }

        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: DummyCb) {
            val h = handler ?: run { cb.onResult(-1, null, null); return }
            val (code, resp) = h(body, oidbName, cmd, sub)
            cb.onResult(code, resp, null)
        }
    }

    private class RecordingScheduler : Scheduler {
        val scheduled = ArrayList<Pair<Long, String>>()
        override fun scheduleAt(wallMillis: Long, tag: String) {
            scheduled += wallMillis to tag
        }
        override fun scheduleAfter(delayMillis: Long, tag: String) {
            scheduled += (System.currentTimeMillis() + delayMillis) to tag
        }
        override fun cancel() = Unit
    }

    private fun scriptedService(handler: (ByteArray, String, Int, Int) -> Pair<Int, ByteArray>): QQPetService {
        ScriptedDelegate.handler = handler
        val cl = object : ClassLoader(RankSpeedOptTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") ScriptedDelegate::class.java
                else super.loadClass(name, resolve)
        }
        return QQPetService(QQPetBridge(cl))
    }

    private fun f32(field: Int, v: Float): ByteArray {
        val bits = v.toRawBits()
        return byteArrayOf(((field shl 3) or 5).toByte(), bits.toByte(), (bits shr 8).toByte(), (bits shr 16).toByte(), (bits shr 24).toByte())
    }

    private fun ownProfileResp() = pb {
        msg(1) { str(1, "团子"); str(5, "10001"); str(8, "pet_self") }
    }

    private fun valuesResp(hunger: Float, clean: Float, gold: Float = 80_000f) = pb {
        msg(1) {
            msg(1) { raw(f32(3, 90f)) }
            msg(2) { raw(f32(3, hunger)) }
            msg(3) { raw(f32(3, clean)) }
            msg(4) { raw(f32(3, 90f)) }
            msg(5) { raw(f32(3, gold)) }
        }
    }

    private fun storyStatusResp(storyId: String, remainingSec: Long, durationSec: Long, startedAtSec: Long) = pb {
        msg(1) {
            num(1, if (remainingSec > 0) 51L else 0L)
            num(2, remainingSec)
            num(3, durationSec)
            num(4, startedAtSec)
            num(5, 1L)
        }
        str(2, storyId)
    }

    private fun workSceneResp() = pb {
        msg(1) {
            str(1, "商演短工")
            str(6, "体力-15 清洁-12")
            str(7, "45分钟")
            str(8, "工分+50 金币+300")
            num(50, 1L)
            num(52, 6401L)
        }
    }

    private fun careersResp() = pb {
        msg(1) { str(1, "大明星"); num(4, 1L); str(5, "已解锁"); num(20, 7L) }
    }

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        SideTasks.resetDueForTest()
        AutoRunner.resetHistorySyncForTest()
        CatalogReader.invalidate("test-setup")
        daily = DailyStore(app)
        ScriptedDelegate.handler = null
    }

    @After
    fun tearDown() {
        ScriptedDelegate.handler = null
    }

    @Test
    fun alarmSchedulerUpgradesRankCriticalTagsAndTrimsGraceTo1s() {
        assertTrue(AlarmScheduler.isRankCriticalTag("rank-exact"))
        assertTrue(AlarmScheduler.isRankCriticalTag("rank-settle"))
        assertTrue(AlarmScheduler.isRankCriticalTag("rank-settle+mode-return"))
        assertFalse(AlarmScheduler.isRankCriticalTag("settle"))
        assertFalse(AlarmScheduler.isRankCriticalTag("recheck"))
        assertFalse(AlarmScheduler.isRankCriticalTag("coinbag"))

        assertEquals(AlarmScheduler.FAST_GRACE_RANK_MS, AlarmScheduler.fastGraceForTag("rank-exact"))
        assertEquals(AlarmScheduler.FAST_GRACE_RANK_MS, AlarmScheduler.fastGraceForTag("rank-settle"))
        assertEquals(AlarmScheduler.FAST_GRACE_MS, AlarmScheduler.fastGraceForTag("settle"))

        assertTrue(AlarmScheduler.shouldUseAlarmClock(alarmClockEnabled = false, tag = "rank-settle"))
        assertTrue(AlarmScheduler.shouldUseAlarmClock(alarmClockEnabled = false, tag = "rank-exact"))
        assertFalse(AlarmScheduler.shouldUseAlarmClock(alarmClockEnabled = false, tag = "settle"))
        assertTrue(AlarmScheduler.shouldUseAlarmClock(alarmClockEnabled = true, tag = "settle"))
    }

    @Test
    fun rankCareTargetsAndPreSettleAndDozeGuardsBehaveCorrectly() {
        val dailyCfg = RunnerConfig(rankMode = false, staminaFloor = 30, cleanFloor = 30)
        assertEquals(30 to 30, AutoRunner.initialCareTargets(dailyCfg))
        assertEquals(100 to 30, AutoRunner.initialCareTargets(dailyCfg.copy(feedFullOn = true)))

        val rankNormalCfg = RunnerConfig(rankMode = true, rankTurboOn = false, staminaFloor = 30, cleanFloor = 30)
        assertEquals(60 to 60, AutoRunner.initialCareTargets(rankNormalCfg))

        val rankCfg = RunnerConfig(rankMode = true, rankTurboOn = true, staminaFloor = 30, cleanFloor = 30)
        assertEquals(AutoRunner.RANK_CARE_STAMINA_TARGET to AutoRunner.RANK_CARE_CLEAN_TARGET, AutoRunner.initialCareTargets(rankCfg))
        assertEquals(85 to 72, AutoRunner.initialCareTargets(rankCfg.copy(staminaFloor = 85)))
        assertEquals(100 to 72, AutoRunner.initialCareTargets(rankCfg.copy(feedFullOn = true)))

        assertTrue(AutoRunner.shouldSuppressBusyAuxInRank(rankMode = true, remainToSettleMs = 89_000L))
        assertFalse(AutoRunner.shouldSuppressBusyAuxInRank(rankMode = true, remainToSettleMs = 95_000L))
        assertFalse(AutoRunner.shouldSuppressBusyAuxInRank(rankMode = false, remainToSettleMs = 10_000L))

        val settleAt = 1_000_000L
        assertTrue(AutoRunner.shouldSkipIntermediateWakeForDoze(true, true, settleAt, settleAt - 5 * 60_000L, "recheck"))
        assertTrue(AutoRunner.shouldSkipIntermediateWakeForDoze(true, true, settleAt, settleAt - 9 * 60_000L, "coinbag"))
        assertFalse(AutoRunner.shouldSkipIntermediateWakeForDoze(true, true, settleAt, settleAt - 12 * 60_000L, "recheck"))
        assertFalse(AutoRunner.shouldSkipIntermediateWakeForDoze(true, false, settleAt, settleAt - 2 * 60_000L, "recheck"))
        assertFalse(AutoRunner.shouldSkipIntermediateWakeForDoze(true, true, settleAt, settleAt - 2 * 60_000L, "encourage"))
        assertFalse(AutoRunner.shouldSkipIntermediateWakeForDoze(false, true, settleAt, settleAt - 2 * 60_000L, "recheck"))

        assertEquals("rank-settle", AutoRunner.settleWakeTag(true))
        assertEquals("settle", AutoRunner.settleWakeTag(false))
    }

    @Test
    fun careManagerBatchFeedAndBathAvoidRedundantInventoryAndValuesReads() {
        var hunger = 50f
        var clean = 50f
        val biscuitReads = AtomicInteger(0)
        val soapReads = AtomicInteger(0)
        val displayReads = AtomicInteger(0)
        val sleeps = ArrayList<Long>()

        val svc = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.FEED_TIMES.command -> {
                    biscuitReads.incrementAndGet()
                    0 to pb { msg(4) { num(1, 20L); str(3, "饼干"); str(4, Proto.BISCUIT_FOOD_ID) } }
                }
                Commands.FEED.command -> {
                    hunger += 10f
                    0 to ByteArray(0)
                }
                Commands.DISPLAY.command -> {
                    displayReads.incrementAndGet()
                    0 to valuesResp(hunger = hunger, clean = clean)
                }
                Commands.BATH_INVENTORY.command -> {
                    soapReads.incrementAndGet()
                    0 to pb { msg(1) { msg(1) { str(1, Proto.SOAP_ITEM_ID); num(2, 20L) } } }
                }
                Commands.DO_BATH.command -> {
                    clean += 10f
                    0 to pb { num(1, clean.toLong()) }
                }
                else -> 0 to ByteArray(0)
            }
        }

        val fastCare = CareManager(svc, daily, autoBuy = true, fastSettle = true, sleeper = { sleeps += it })
        val fr = fastCare.feedToTarget(startHunger = 50.0, target = 75.0)
        assertTrue(fr.ok)
        assertEquals(80.0, fr.value, 0.01)
        assertEquals(3, fr.actions)
        assertEquals("连喂 3 颗饼干只应读 1 次饼干库存", 1, biscuitReads.get())
        assertEquals("每颗饼干仅 1 次 values(withGold=false)", 3, displayReads.get())
        assertTrue("fastSettle 休眠应在 350ms 档位", sleeps.all { it in 250L..500L })

        val displayBeforeBath = displayReads.get()
        val br = fastCare.bathToTarget(startClean = 50.0, target = 72.0)
        assertTrue(br.ok)
        assertEquals(80.0, br.value, 0.01)
        assertEquals(3, br.actions)
        assertEquals("连洗 3 次香皂只应读 1 次香皂库存", 1, soapReads.get())
        assertEquals("洗澡回包自带新清洁度，不应再发 values() 包", displayBeforeBath, displayReads.get())
    }

    @Test
    fun rankModeDefersChoresAndAuxReadsUntilAfterStartAndRetries135004Once() {
        val callLog = CopyOnWriteArrayList<String>()
        val settleAttempts = AtomicInteger(0)
        val startedFlag = AtomicInteger(0)
        val nowSec = System.currentTimeMillis() / 1000L
        val prevStartSec = nowSec - 2705L // 已到期 5s（非提前结束）

        // 锁定冲榜周为今天所在周一（保证周中连轴冲榜）
        val today = LocalDate.now()
        val thisMonday = today.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).toEpochDay().toInt()
        // 若恰好在周日 21:58 后运行测试，改用下周一前一日也无影响；此处只要确保处于连轴期，用周中日期或直接验证：
        // 为避免在周日尾盘不足 45 分钟窗口内（21:08..22:00）跑单测时无法开 45m 短工，留足 50 分钟缓冲
        val zdt = java.time.ZonedDateTime.now()
        val inRankRushWindow = !(zdt.dayOfWeek == java.time.DayOfWeek.SUNDAY && (zdt.hour * 60 + zdt.minute) >= RankPlanner.FINAL_END_MIN - 50)

        daily.setPending("6400_prev", "work", (prevStartSec + 2700L) * 1000L, 45, name = "商演短工", durationSec = 2700L, dispatchedAtMs = prevStartSec * 1000L)
        daily.noteStarted("6400_prev")

        val svc = scriptedService { body, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.STORY_STATUS.command -> {
                    callLog += "status"
                    if (startedFlag.get() > 0) {
                        0 to storyStatusResp("6400_new", remainingSec = 2700L, durationSec = 2700L, startedAtSec = nowSec)
                    } else {
                        0 to storyStatusResp("6400_prev", remainingSec = 0L, durationSec = 2700L, startedAtSec = prevStartSec)
                    }
                }
                Commands.STORY_SETTLE.command -> {
                    val n = settleAttempts.incrementAndGet()
                    callLog += "settle#$n"
                    if (n == 1) 135004 to ByteArray(0) // 第 1 次模拟时钟偏斜 135004
                    else 0 to pb { msg(1) { str(7, "商演短工") } } // 重试 1 次成功
                }
                Commands.OUTING_HISTORY.command -> {
                    callLog += "history"
                    0 to pb { num(99, 1L) }
                }
                Commands.CHECKIN_FOOD.command -> {
                    callLog += "chore_checkin"
                    0 to ByteArray(0)
                }
                Commands.DISPLAY.command -> {
                    callLog += "values"
                    0 to valuesResp(hunger = 90f, clean = 90f, gold = 80_000f)
                }
                Commands.OUTDOOR_OVERVIEW.command -> {
                    val f1 = ProtoBuf.firstVarint(ProtoBuf.parseMessage(body), 1)
                    if (f1 == Proto.SCENE_SCHOOL) 0 to pb { num(4, 1L) } else 0 to careersResp()
                }
                Commands.SCENE_CATALOG.command -> {
                    val f1 = ProtoBuf.firstVarint(ProtoBuf.parseMessage(body), 1)
                    when (f1) {
                        Proto.SCENE_ADVENTURE -> {
                            callLog += "adventures"
                            0 to pb { num(99, 1L) }
                        }
                        Proto.SCENE_WORK -> 0 to workSceneResp()
                        else -> 0 to pb { num(99, 1L) }
                    }
                }
                Commands.FEED_TIMES.command -> {
                    callLog += "biscuits"
                    0 to pb { msg(4) { num(1, 20L); str(3, "饼干"); str(4, Proto.BISCUIT_FOOD_ID) } }
                }
                Commands.BATH_INVENTORY.command -> {
                    callLog += "soap"
                    0 to pb { msg(1) { msg(1) { str(1, Proto.SOAP_ITEM_ID); num(2, 20L) } } }
                }
                Commands.STORY_START.command -> {
                    startedFlag.incrementAndGet()
                    callLog += "start_work"
                    0 to pb {
                        str(1, "6400_new")
                        msg(4) { num(1, 51L); num(2, 2700L); num(3, 2700L); num(4, nowSec) }
                    }
                }
                else -> 0 to pb { num(99, 1L) }
            }
        }

        val sched = RecordingScheduler()
        val retrySleeps = ArrayList<Long>()
        val cfg = RunnerConfig(
            rankMode = true,
            rankTurboOn = true,
            rankTrack = RankPlanner.Track.WORK,
            rankTargetWeekMonday = thisMonday,
            autoBuySupplies = true,
            adCoinOn = true,
            checkinFoodOn = true,
            settleClaimOn = true,
            settleViewOn = false,
            mailClaimOn = false,
            attrReadOn = false,
            expReadOn = false,
            hiredPollOn = false,
            sparkOn = false,
            sparkRemindOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            workItemOn = false,
            encourageTimes = 0,
        )
        val runner = AutoRunner(
            service = svc, daily = daily, friends = null, policy = null,
            scheduler = sched, config = cfg, log = {}, view = RunnerView(),
        ).apply {
            settleRetrySleep = { ms -> retrySleeps += ms }
        }

        val res = runner.tick()

        // 135004 重试一次成功
        assertEquals("135004 非早退应精确重试一次", 2, settleAttempts.get())
        assertEquals(listOf(AutoRunner.SETTLE_135004_RETRY_MS), retrySleeps)

        if (inRankRushWindow) {
            assertEquals("started:work:商演短工", res)
            // 冲榜模式自动补货开启时：不读冒险、不读饼干/香皂库存
            assertFalse("冲榜不应拉冒险目录", "adventures" in callLog)
            assertFalse("冲榜自动补货开启时不应在 buildSnapshot 多读饼干库存", "biscuits" in callLog)
            assertFalse("冲榜自动补货开启时不应在 buildSnapshot 多读香皂库存", "soap" in callLog)
            // 杂事与历史对账后置到 start_work 之后执行，绝不阻塞开工黄金路径
            val startIdx = callLog.indexOf("start_work")
            val historyIdx = callLog.indexOf("history")
            val choreIdx = callLog.indexOf("chore_checkin")
            assertTrue("应成功开工", startIdx >= 0)
            assertTrue("history 应在 start_work 之后执行: $callLog", historyIdx > startIdx)
            assertTrue("chore 应在 start_work 之后执行: $callLog", choreIdx > startIdx)
            // 唤醒标签为 rank-settle
            assertEquals("rank-settle", sched.scheduled.last().second)
        }
    }

    @Test
    fun busyInLast90sAndLast10MinProtectsRankSettlement() {
        val nowSec = System.currentTimeMillis() / 1000L
        val choreCalls = AtomicInteger(0)

        fun runBusyWithRemaining(remSec: Long): Pair<String, RecordingScheduler> {
            SideTasks.resetDueForTest()
            choreCalls.set(0)
            val svc = scriptedService { _, _, cmd, _ ->
                when (cmd) {
                    Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                    Commands.STORY_STATUS.command -> 0 to storyStatusResp("6400_run", remainingSec = remSec, durationSec = 2700L, startedAtSec = nowSec - (2700L - remSec))
                    Commands.CHECKIN_FOOD.command -> { choreCalls.incrementAndGet(); 0 to ByteArray(0) }
                    Commands.DISPLAY.command -> 0 to valuesResp(90f, 90f)
                    else -> 0 to ByteArray(0)
                }
            }
            val d = DailyStore(app).apply {
                noteStarted("6400_run")
                setPending("6400_run", "work", (nowSec + remSec) * 1000L, 45, name = "商演", durationSec = 2700L, dispatchedAtMs = (nowSec - (2700L - remSec)) * 1000L)
            }
            val sched = RecordingScheduler()
            val cfg = RunnerConfig(
                rankMode = true,
                rankTurboOn = true,
                rankTrack = RankPlanner.Track.WORK,
                checkinFoodOn = true,
                progressOn = false,
                mailClaimOn = false,
                attrReadOn = false,
                expReadOn = false,
                hiredPollOn = false,
                sparkOn = false,
                sparkRemindOn = false,
                sparkTonightOn = false,
                coinBagOn = false,
            )
            val runner = AutoRunner(svc, d, null, null, sched, cfg, {}, view = RunnerView())
            return runner.tick() to sched
        }

        // 剩 60s（≤90s 禁区）：不跑杂事，直接排 rank-settle
        val (_, sched90) = runBusyWithRemaining(60L)
        assertEquals("最后 90s 禁区不得跑杂事", 0, choreCalls.get())
        assertEquals("rank-settle", sched90.scheduled.last().second)

        // 剩 480s（8 分钟，≤10m Doze 保护窗口）：虽然 >5m（原会排 recheck），现在跳过中间唤醒直排 rank-settle
        val (_, sched8m) = runBusyWithRemaining(480L)
        assertEquals("最后 10 分钟应跳过 recheck 直连 rank-settle 保全 Doze 配额", "rank-settle", sched8m.scheduled.last().second)

        // 关闭极致冲榜（默认）：最后 90s 不拦截杂事，唤醒标签保持普通 settle
        SideTasks.resetDueForTest()
        choreCalls.set(0)
        val normalSvc = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.STORY_STATUS.command -> 0 to storyStatusResp("6400_run", remainingSec = 60L, durationSec = 2700L, startedAtSec = nowSec - 2640L)
                Commands.CHECKIN_FOOD.command -> { choreCalls.incrementAndGet(); 0 to ByteArray(0) }
                Commands.DISPLAY.command -> 0 to valuesResp(90f, 90f)
                else -> 0 to ByteArray(0)
            }
        }
        val dNormal = DailyStore(app).apply {
            noteStarted("6400_run")
            setPending("6400_run", "work", (nowSec + 60L) * 1000L, 45, name = "商演", durationSec = 2700L, dispatchedAtMs = (nowSec - 2640L) * 1000L)
        }
        val normalSched = RecordingScheduler()
        val normalCfg = RunnerConfig(
            rankMode = true,
            rankTurboOn = false,
            rankTrack = RankPlanner.Track.WORK,
            checkinFoodOn = true,
            progressOn = false,
            mailClaimOn = false,
            attrReadOn = false,
            expReadOn = false,
            hiredPollOn = false,
            sparkOn = false,
            sparkRemindOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
        )
        AutoRunner(normalSvc, dNormal, null, null, normalSched, normalCfg, {}, view = RunnerView()).tick()
        assertEquals("未开极致冲榜时应保持普通 settle 唤醒标签", "settle", normalSched.scheduled.last().second)
    }
}

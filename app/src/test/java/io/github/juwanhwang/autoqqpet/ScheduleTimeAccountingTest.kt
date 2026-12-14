package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.BlockReason
import io.github.juwanhwang.autoqqpet.optimizer.DayPlanner
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.SchedulePlanner
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.pet.AdventureInfo
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.Rule
import io.github.juwanhwang.autoqqpet.pet.RuleThen
import io.github.juwanhwang.autoqqpet.pet.RuleWhen
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.pet.TodayTally
import io.github.juwanhwang.autoqqpet.pet.Wrap
import io.github.juwanhwang.autoqqpet.ui.data.LedgerParser
import io.github.juwanhwang.autoqqpet.ui.screens.isScheduleFinishedForDay
import io.github.juwanhwang.autoqqpet.ui.screens.parseScheduleProgress
import io.github.juwanhwang.autoqqpet.ui.screens.stepTitle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.time.ZoneId

/**
 * 排班时间/进度精确对账回归测试（Bug 2：「排班的时间和学习的时间也对不上」）：
 *  1. 截图场景精确复现：Step 1 学习 720m 学了 11×45m=495m 后遇疲劳规则改派 225 趟短冒险 →
 *     Step 1 进度必须保持 495/720（绝不虚增到 720/720），改派冒险 `stepId == ""`，Step 1 不误判完成；
 *  2. 225 趟短冒险（45s/8s 混合共 5715s）归属到冒险 MINUTES 步时计 `5715/60 = 95 分钟`（与 TodayTally 一致），而非 `225 分钟`；
 *  3. 单趟 45s / 8s 冒险在 115 分钟步上显示 `0/115 分钟`，2×45s=90s 显示 `1/115 分钟`；
 *  4. `expectedTag` 纵深防御：历史台账里即使混有归属到学习步 id 的冒险行，`stepProgress(..., expectedTag="study")` 仍忽略之；
 *  5. 午夜截断改派短冒险时 `activeStep` 必须清空为 `null`；
 *  6. 天气召回 `durationSeconds == 0` / `elapsedSeconds == 0` 时兜底 `>= 1s` 并正常打 `|结`；
 *  7. `LedgerParser.parse` 过滤 `"被拒"` 行，与 `TodayTally` 一致；
 *  8. 预设模板克隆生成全新唯一步骤 ID（不再沿用静态 `t1/t2/t3` 撞号）；
 *  9. 排班页 `parseScheduleProgress` 跨天校验、台账现算、`Wrap.STOP` 完成展示与步骤标题去冗余。
 */
@RunWith(RobolectricTestRunner::class)
class ScheduleTimeAccountingTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun freshStore(): DailyStore {
        app.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        return DailyStore(app)
    }

    private fun todayAtSec(secOfDay: Int): Long =
        LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() + secOfDay * 1000L

    private val intelCourse = CourseInfo("智力特训", 6142001, Attr.INTEL, 32, 162, 15, 6, 45, 2700, true)
    private val work45 = JobInfo("修补破碎梦境", 6, 6463202, 389, true, 54, 10, 4, 45, 2700, 54, true)
    private val shortAdv = AdventureInfo("附近走走", 0, 0, false, Attr.NONE, 0, 0, 0, 0, 1, 45, true)

    interface DummyCb {
        fun onResult(code: Int, data: ByteArray?, extras: android.os.Bundle?)
    }

    class DummyDelegate {
        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: DummyCb) = Unit
    }

    private fun testService(): QQPetService {
        val cl = object : ClassLoader(ScheduleTimeAccountingTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") DummyDelegate::class.java
                else super.loadClass(name, resolve)
        }
        return QQPetService(QQPetBridge(cl))
    }

    private class NoOpScheduler : Scheduler {
        override fun scheduleAt(wallMillis: Long, tag: String) = Unit
        override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        override fun cancel() = Unit
    }

    // ── 1. 截图场景精确复现：11×45m 学习 + 疲劳规则改派 225 趟短冒险 ──────────────

    @Test fun screenshotScenarioRedirectedAdventuresNeverCreditBlockedStudyStep() {
        val daily = freshStore()
        val step1 = Step("st_intel", StepKind.STUDY, attr = "智力", goal = GoalType.MINUTES, n = 720)
        val step2 = Step("st_adv_cnt", StepKind.ADVENTURE, goal = GoalType.COUNT, n = 99, enabled = false)
        val step4 = Step("st_adv_min", StepKind.ADVENTURE, goal = GoalType.MINUTES, n = 115)
        val schedule = Schedule(
            wrap = Wrap.STOP,
            steps = listOf(step1, step2, step4),
            rules = listOf(Rule("r_tired", RuleWhen.PAY_TIRED, then = RuleThen.ADVENTURE)),
        )

        // 先跑完 11 节 45 分钟学习（共 495 分钟，跨过 480m 疲劳线）
        for (i in 0 until 11) {
            assertTrue(daily.noteSettledUncounted("6100_s$i", "study", todayAtSec(i * 3000), 2700L, stepId = step1.id))
        }
        assertEquals(11 to 495, daily.stepProgress(step1.id, expectedTag = step1.kind.ledgerTag))

        // 疲劳后 SchedulePlanner 命中 PAY_TIRED -> ADVENTURE：必须标记 redirected = true，且保留 step = step1 供日志使用
        val fatiguedSnap = Snapshot(
            gold = 2000, stamina = 80, clean = 80, fatigueMin = 495,
            courses = listOf(intelCourse), jobs = listOf(work45),
            biscuits = 10, soap = 10, adventures = listOf(shortAdv),
            adventureLeft = 300, studyWorkTired = true,
        )
        val planner = SchedulePlanner(DayPlanner(Attr.INTEL))
        val res = planner.decide(schedule, 0, { st -> daily.stepProgress(st.id, expectedTag = st.kind.ledgerTag) }, fatiguedSnap)
        assertEquals(Kind.ADVENTURE, res.decision.kind)
        assertEquals(BlockReason.PAY_TIRED, res.blocked)
        assertEquals(step1, res.step)
        assertTrue("规则改派必须标记 redirected=true", res.redirected)

        // AutoRunner.decide() 必须把 activeStep 置空（不得归属给 step1）
        val runner = AutoRunner(
            service = testService(),
            daily = daily,
            friends = null,
            policy = null,
            scheduler = NoOpScheduler(),
            config = RunnerConfig(scheduleJson = Schedule.encode(schedule), scheduleMode = true),
            log = {},
            alerts = Alerts(),
            view = RunnerView(),
        )
        val (dec, activeStep) = runner.decideForTest(fatiguedSnap)
        assertEquals(Kind.ADVENTURE, dec.kind)
        assertNull("规则改派冒险时 activeStep 必须为 null，绝不能记到 Step 1", activeStep)

        // 连续跑 225 趟改派短冒险（105 趟 45s + 120 趟 8s = 5685s），按 activeStep?.id ?: "" 落账
        val creditStepId = activeStep?.id ?: ""
        assertEquals("", creditStepId)
        for (i in 0 until 225) {
            val sec = if (i < 105) 45L else 8L
            val startSec = 11 * 3000 + i * 50
            assertTrue(daily.noteSettledUncounted("6700_r$i", "adventure", todayAtSec(startSec), sec, stepId = creditStepId))
        }

        // Step 1 进度必须仍为 495/720（绝不是 720/720！），游标仍留在 Step 1（未被误判完成）
        assertEquals(11 to 495, daily.stepProgress(step1.id, expectedTag = step1.kind.ledgerTag))
        assertEquals(0, daily.scheduleCursor())
        val afterRes = planner.decide(schedule, 0, { st -> daily.stepProgress(st.id, expectedTag = st.kind.ledgerTag) }, fatiguedSnap)
        assertEquals(0, afterRes.cursor)
        assertEquals(step1.id, afterRes.step?.id)
        assertTrue(afterRes.redirected)
        assertFalse(afterRes.finishedRound)

        // 且排班 Step 1 的学习分钟与 TodayTally 的学习分钟 100% 一致（495 == 495）
        val tally = daily.doneTally(Long.MAX_VALUE)
        assertEquals(11, tally.study)
        assertEquals(495, tally.studyWorkMin)
        assertEquals(225, tally.adventure)
        assertEquals(5685 / 60, tally.adventureMin)
    }

    // ── 2. 225 趟短冒险精确秒累加（5715s → 95 分钟，而非 225 分钟） ───────────────

    @Test fun shortAdventuresAccumulateExactSecondsMatchingTodayTally() {
        val daily = freshStore()
        // 105 × 45s + 120 × 8s = 4725 + 960 = 5685s；再调 1 趟为 38s -> 总计 5715s（5715 / 60 = 95 分钟）
        // 精确构造 225 趟之和 = 5715s：106 × 45s (4770s) + 118 × 8s (944s) + 1 × 1s = 5715s
        var totalSec = 0L
        for (i in 0 until 225) {
            val sec = when {
                i < 106 -> 45L
                i < 224 -> 8L
                else -> 1L
            }
            totalSec += sec
            assertTrue(daily.noteSettledUncounted("6700_a$i", "adventure", todayAtSec(i * 60), sec, stepId = "adv_step"))
        }
        assertEquals(5715L, totalSec)

        val tally = daily.doneTally(Long.MAX_VALUE)
        assertEquals(225, tally.adventure)
        assertEquals(95, tally.adventureMin)

        // stepProgress / adventureMinutes / stepTagSummary 必须全部给出 95 分钟（与 TodayTally 一致，绝不是 225 分钟）
        assertEquals(225 to 95, daily.stepProgress("adv_step", expectedTag = StepKind.ADVENTURE.ledgerTag))
        assertEquals(95, daily.adventureMinutes())
        assertTrue(daily.stepTagSummary(), daily.stepTagSummary().contains("adv_step=225次/95分钟"))
    }

    // ── 3. 单趟 45s/8s 冒险计 0/115 分钟，2×45s=90s 计 1/115 分钟 ─────────────────

    @Test fun singleShortAdventureCountsZeroMinutesUntilSixtySecondsReached() {
        val daily = freshStore()
        val step4 = Step("s4", StepKind.ADVENTURE, goal = GoalType.MINUTES, n = 115)

        // 1 趟 45s 冒险 -> 0/115 分钟（与 TodayTally 一致）
        assertTrue(daily.noteSettledUncounted("6700_1", "adventure", todayAtSec(60), 45L, stepId = step4.id))
        assertEquals(1 to 0, daily.stepProgress(step4.id, expectedTag = step4.kind.ledgerTag))
        assertEquals("0/115 分钟", step4.progressText(1, 0))
        assertEquals(0, daily.doneTally(Long.MAX_VALUE).adventureMin)

        // 第 2 趟 8s 天色不对召回 -> 累计 53s -> 仍为 0/115 分钟
        assertTrue(daily.noteSettledUncounted("6700_2", "adventure", todayAtSec(180), 8L, stepId = step4.id))
        assertEquals(2 to 0, daily.stepProgress(step4.id, expectedTag = step4.kind.ledgerTag))
        assertEquals(0, daily.doneTally(Long.MAX_VALUE).adventureMin)

        // 第 3 趟 45s -> 累计 98s -> 1/115 分钟
        assertTrue(daily.noteSettledUncounted("6700_3", "adventure", todayAtSec(300), 45L, stepId = step4.id))
        assertEquals(3 to 1, daily.stepProgress(step4.id, expectedTag = step4.kind.ledgerTag))
        assertEquals(1, daily.doneTally(Long.MAX_VALUE).adventureMin)

        // 另测纯粹 2 × 45s = 90s -> 1/115 分钟
        val daily2 = freshStore()
        assertTrue(daily2.noteSettledUncounted("6700_x1", "adventure", todayAtSec(60), 45L, stepId = step4.id))
        assertEquals(1 to 0, daily2.stepProgress(step4.id, expectedTag = step4.kind.ledgerTag))
        assertTrue(daily2.noteSettledUncounted("6700_x2", "adventure", todayAtSec(180), 45L, stepId = step4.id))
        assertEquals(2 to 1, daily2.stepProgress(step4.id, expectedTag = step4.kind.ledgerTag))
        assertEquals(1, daily2.doneTally(Long.MAX_VALUE).adventureMin)
    }

    // ── 4. 纵深防御 expectedTag：历史脏台账里跨类条目不得混入学习步 ──────────────

    @Test fun expectedTagFiltersOutCrossKindLegacyEntries() {
        val daily = freshStore()
        // 模拟旧版遗留台账：同一步 id "s1" 名下既有 2 节 45m 学习，又被旧版误记了 10 趟 120s 冒险和 1 趟 45m 打工
        assertTrue(daily.noteSettledUncounted("6100_1", "study", todayAtSec(0), 2700L, stepId = "s1"))
        assertTrue(daily.noteSettledUncounted("6100_2", "study", todayAtSec(3600), 2700L, stepId = "s1"))
        for (i in 0 until 10) {
            assertTrue(daily.noteSettledUncounted("6700_leak$i", "adventure", todayAtSec(7200 + i * 200), 120L, stepId = "s1"))
        }
        assertTrue(daily.noteSettledUncounted("6400_leak", "work", todayAtSec(12000), 2700L, stepId = "s1"))

        // 传入 expectedTag = "study" 时只认 2 节学习（90 分钟），彻底免疫冒险与打工串账
        assertEquals(2 to 90, daily.stepProgress("s1", expectedTag = StepKind.STUDY.ledgerTag))
        assertEquals(10 to 20, daily.stepProgress("s1", expectedTag = StepKind.ADVENTURE.ledgerTag))
        assertEquals(1 to 45, daily.stepProgress("s1", expectedTag = StepKind.WORK.ledgerTag))
    }

    // ── 5. 午夜截断改派短冒险时必须清空 activeStep = null ────────────────────────

    @Test fun midnightTruncationShortAdventureRedirectClearsActiveStep() {
        val daily = freshStore()
        val runner = AutoRunner(
            service = testService(),
            daily = daily,
            friends = null,
            policy = null,
            scheduler = NoOpScheduler(),
            config = RunnerConfig(
                presetMode = true,
                presetSchedule = Schedule.PRESET_WORK_4H,
            ),
            log = {},
            alerts = Alerts(),
            view = RunnerView(),
        )
        // 23:52 仅剩 3 分钟（remainingMinutesToMidnight = 24*60 - 1432 - 5 = 3 < 10）：
        // 4h/45m/10m 打工全部超过剩余时间 -> SchedulePlanner 返回 IDLE + NO_SUCH_SUB（带 step = u1），
        // AutoRunner 午夜截断分支改派 45s 短冒险，此时 activeStep 必须被显式清空为 null！
        val snap = Snapshot(
            gold = 2000, stamina = 80, clean = 80, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(work45),
            biscuits = 10, soap = 10, adventures = listOf(shortAdv),
            adventureLeft = 10,
        )
        val (dec, activeStep) = runner.decideForTest(snap, minuteOfDayOverride = 23 * 60 + 52)
        assertEquals(Kind.ADVENTURE, dec.kind)
        assertEquals("附近走走", dec.detail)
        assertNull("午夜截断改派短冒险不得归属到打工步", activeStep)
    }

    // ── 6. 天气召回 durationSeconds=0 / elapsedSeconds=0 兜底 >=1s 并打 |结 ──────

    @Test fun weatherRecallZeroDurationFallsBackToAtLeastOneSecondAndMarksFinished() {
        val now = 1_700_000_010_000L
        // 服务端 durationSeconds = 0 -> 回退 (now - dispatchedAt) / 1000 = 8s
        assertEquals(
            8L,
            AutoRunner.resolveWeatherRecallSeconds(durationSeconds = 0L, elapsedSeconds = 0L, dispatchedAtMs = now - 8_000L, nowMs = now),
        )
        // 服务端 durationSeconds = 0 且 dispatchedAt 缺失 -> 至少 1s（绝不传 0 给 attachOutcome）
        assertEquals(
            1L,
            AutoRunner.resolveWeatherRecallSeconds(durationSeconds = 0L, elapsedSeconds = 0L, dispatchedAtMs = 0L, nowMs = now),
        )
        // 服务端 durationSeconds = 45 但 elapsedSeconds = 0 -> 回退时钟或 1s
        assertEquals(
            1L,
            AutoRunner.resolveWeatherRecallSeconds(durationSeconds = 45L, elapsedSeconds = 0L, dispatchedAtMs = now - 300L, nowMs = now),
        )
        // 服务端正常返回 elapsedSeconds = 9s -> 直接采用 9s
        assertEquals(
            9L,
            AutoRunner.resolveWeatherRecallSeconds(durationSeconds = 45L, elapsedSeconds = 9L, dispatchedAtMs = now - 12_000L, nowMs = now),
        )

        // 端到端验证：countTaskOnce 后调 noteDone(..., recallSec) 成功改写时长并打上 |结
        val daily = freshStore()
        daily.countTaskOnce("6700_w0", "adventure", 1, adventureMinutes = true, seconds = 45L, stepId = "adv")
        val sec = AutoRunner.resolveWeatherRecallSeconds(durationSeconds = 0L, elapsedSeconds = 0L, dispatchedAtMs = 0L, nowMs = now)
        assertTrue(daily.noteDone("6700_w0", "adventure", sec))
        val entry = TodayTally.parse(daily.ledger().single(), LocalDate.now())!!
        assertTrue("天气召回必须打上「结」标记", entry.finished)
        assertEquals(1L, entry.seconds)
    }

    // ── 7. LedgerParser 过滤「被拒」行（与 TodayTally 一致） ─────────────────────

    @Test fun ledgerParserExcludesRejectedEntriesJustLikeTodayTally() {
        val lines = listOf(
            "08:00:00|study|45m|6100_ok|结",
            "09:00:00|study|45m|6100_rej|被拒",
            "10:00:00|work|45m|6400_aborted|提前召回",
            "11:00:00|adventure|45s|6700_dup|重复进账",
        )
        val parsed = LedgerParser.parse(lines, 30)
        val visible = parsed.filter { !it.duplicate }
        assertEquals(1, visible.size)
        assertEquals("08:00", visible.single().clock)

        val tally = TodayTally.tally(lines, Long.MAX_VALUE, LocalDate.now())
        assertEquals(1, tally.study)
        assertEquals(0, tally.work)
        assertEquals(0, tally.adventure)
    }

    // ── 8. 预设模板克隆生成全新唯一 ID（不撞 t1/t2/t3） ─────────────────────────

    @Test fun templateCloneGeneratesFreshUniqueStepIdsWithoutStaticCollisions() {
        val specs = Schedule.templateSpecs()
        val workTpl = specs.first { it.name == "打工为主" }.schedule
        val studyTpl = specs.first { it.name == "学习为主" }.schedule
        val mixTpl = specs.first { it.name == "学工与冒险轮换" }.schedule

        val staticIds = setOf("t1", "t2", "t3")
        val cloned1 = workTpl.cloneWithFreshIds()
        val cloned2 = studyTpl.cloneWithFreshIds(cloned1.steps.map { it.id }.toSet())
        val cloned3 = mixTpl.cloneWithFreshIds((cloned1.steps + cloned2.steps).map { it.id }.toSet())

        val allIds = (cloned1.steps + cloned2.steps + cloned3.steps).map { it.id }
        assertEquals("克隆后所有步骤 ID 必须全局唯一", allIds.size, allIds.toSet().size)
        assertTrue("克隆后不得沿用静态 t1/t2/t3", allIds.none { it in staticIds })
        // 规则 ID 也必须唯一且步骤内容保持不变
        assertEquals(workTpl.steps.map { it.kind to it.n }, cloned1.steps.map { it.kind to it.n })
        assertEquals(studyTpl.steps.map { it.kind to it.n }, cloned2.steps.map { it.kind to it.n })
        assertEquals(mixTpl.steps.map { it.kind to it.n }, cloned3.steps.map { it.kind to it.n })
    }

    // ── 9. ScheduleScreen UI 进度解析、跨天校验、Wrap.STOP 完成态与标题去冗余 ──────

    @Test fun scheduleScreenProgressValidatesDayUsesExactLedgerAndDetectsStopCompletion() {
        val today = LocalDate.now()
        val step1 = Step("st1", StepKind.STUDY, attr = "智力", goal = GoalType.MINUTES, n = 90)
        val step2 = Step("st2", StepKind.ADVENTURE, goal = GoalType.MINUTES, n = 10)
        val schedule = Schedule(wrap = Wrap.STOP, steps = listOf(step1, step2))

        // 昨天快照：跨零点必须返回 0/空，绝不残留昨天进度
        val yesterdayJson = JSONObject()
            .put("day", today.minusDays(1).toEpochDay())
            .put("sch_state", "${today.minusDays(1).toEpochDay()};0;1")
            .put("sch_steps", "0:st1:2:90")
            .put("ledger", "08:00:00|study|45m|6100_y|步=st1@0|结")
            .toString()
        assertEquals(0 to emptyMap<String, Pair<Int, Int>>(), parseScheduleProgress(yesterdayJson, schedule.steps, today, Long.MAX_VALUE))

        // 今日快照：st1 有 2 节 45m 学习 + 5 趟历史错绑的 45s 冒险；st2 有 1 趟 45s 冒险；sch_steps 故意放旧脏值
        val todayLedger = listOf(
            "08:00:00|study|45m|6100_1|步=st1@0|结",
            "09:00:00|study|45m|6100_2|步=st1@0|结",
            "10:00:00|adventure|45s|6700_leak1|步=st1@0|结",
            "10:02:00|adventure|45s|6700_leak2|步=st1@0|结",
            "10:04:00|adventure|45s|6700_s2|步=st2@0|结",
        ).joinToString("\n")
        val todayJson = JSONObject()
            .put("day", today.toEpochDay())
            .put("sch_state", "${today.toEpochDay()};0;1")
            .put("sch_steps", "0:st1:7:95;0:st2:1:1")
            .put("ledger", todayLedger)
            .toString()

        val (cursor, progress) = parseScheduleProgress(todayJson, schedule.steps, today, Long.MAX_VALUE)
        assertEquals(1, cursor)
        assertEquals(2 to 90, progress["st1"])
        assertEquals(1 to 0, progress["st2"])
        assertFalse(isScheduleFinishedForDay(schedule, cursor, progress))

        // 当 Wrap.STOP 末步也达标后，必须判定今日已完成（不再假显示进行中）
        val doneProgress = mapOf("st1" to (2 to 90), "st2" to (15 to 10))
        assertTrue(isScheduleFinishedForDay(schedule, 1, doneProgress))
        // Wrap.LOOP 永远不判「今日已完成」
        assertFalse(isScheduleFinishedForDay(schedule.copy(wrap = Wrap.LOOP), 1, doneProgress))

        // 步骤标题：冒险步不再重复显示「冒险 · 冒险」
        assertEquals("冒险", stepTitle(step2))
        assertEquals("学习 · 智力", stepTitle(step1))
        assertNotEquals("冒险 · 冒险", stepTitle(step2))

        // DailyStore.setSchedule 换轮后立即刷新 sch_steps，不留旧轮残留
        val store = freshStore()
        store.noteSettledUncounted("6100_r0", "study", todayAtSec(60), 2700L, stepId = "st1")
        val prefs = app.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE)
        assertEquals("0:st1:1:45", prefs.getString("sch_steps", null))
        store.setSchedule(0, 1)
        assertNull("换轮后 sch_steps 应立即刷新清空旧轮数据", prefs.getString("sch_steps", null))
    }
}

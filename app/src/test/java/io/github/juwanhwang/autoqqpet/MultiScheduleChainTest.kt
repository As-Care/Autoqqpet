package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.optimizer.DayPlanner
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.SchedulePlanner
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.NamedSchedule
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.pet.Wrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MultiScheduleChainTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences(DailyStore.LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun legacySingleScheduleMigratesSeamlesslyToLibrary() {
        val legacy = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(Step("s1", StepKind.STUDY, attr = "力量", goal = GoalType.COUNT, n = 2)),
        )
        val raw = Schedule.encode(legacy)
        val lib = ScheduleLibrary.parse(raw)
        assertEquals(1, lib.plans.size)
        assertEquals(ScheduleLibrary.DEFAULT_ID, lib.startId)
        assertEquals(ScheduleLibrary.DEFAULT_NAME, lib.startPlan.name)
        assertEquals(1, lib.startPlan.schedule.steps.size)
        assertEquals("力量", lib.startPlan.schedule.steps.single().attr)
    }

    @Test
    fun libraryEncodeParseAndSanitizeCleanupBrokenLinks() {
        val p1 = NamedSchedule(
            id = "p1",
            name = "上午冲属性",
            schedule = Schedule(
                wrap = Wrap.NEXT_SCHEDULE,
                nextScheduleId = "p2",
                steps = listOf(Step("a1", StepKind.STUDY, attr = "力量", goal = GoalType.COUNT, n = 1)),
            ),
        )
        val p2 = NamedSchedule(
            id = "p2",
            name = "下午打工",
            schedule = Schedule(
                wrap = Wrap.LOOP,
                steps = listOf(Step("b1", StepKind.WORK, goal = GoalType.FOREVER)),
            ),
        )
        val encoded = ScheduleLibrary.encode(ScheduleLibrary("p1", listOf(p1, p2)))
        val decoded = ScheduleLibrary.parse(encoded)
        assertEquals(2, decoded.plans.size)
        assertEquals("p1", decoded.startId)
        assertEquals(Wrap.NEXT_SCHEDULE, decoded.planById("p1")!!.schedule.wrap)
        assertEquals("p2", decoded.planById("p1")!!.schedule.nextScheduleId)

        // 删除 p2 后，p1 的 nextScheduleId 自动清空，不留悬空引用
        val afterDelete = decoded.deletePlan("p2")
        assertEquals(1, afterDelete.plans.size)
        assertEquals("", afterDelete.planById("p1")!!.schedule.nextScheduleId)
    }

    @Test
    fun schedulePlannerSignalsChainNextWhenRoundFinishes() {
        val snap = Snapshot(
            stamina = 90,
            clean = 90,
            gold = 5000,
            fatigueMin = 0,
            biscuits = 5,
            soap = 5,
            courses = listOf(
                CourseInfo(
                    name = "格斗训练", subEventType = 6101, attr = Attr.STRENGTH, attrGain = 18,
                    fee = 50, staminaCost = 10, cleanCost = 10, durationMin = 45, canDo = true,
                ),
            ),
            jobs = listOf(
                JobInfo(
                    name = "练习室加练", careerType = 1, subEventType = 6401, income = 100,
                    incomeKnown = true, points = 12, staminaCost = 10, cleanCost = 10,
                    durationMin = 45, credit = 12, canDo = true,
                ),
            ),
        )
        val sch1 = Schedule(
            wrap = Wrap.NEXT_SCHEDULE,
            nextScheduleId = "p2",
            steps = listOf(Step("a1", StepKind.STUDY, attr = "力量", goal = GoalType.COUNT, n = 1)),
        )
        val sp = SchedulePlanner(DayPlanner(targetAttr = Attr.STRENGTH))

        // 未完成前先执行步骤
        val r0 = sp.decide(sch1, 0, { 0 to 0 }, snap)
        assertEquals(Kind.STUDY, r0.decision.kind)
        assertFalse(r0.chainNext)

        // 步骤达标后返回 finishedRound + chainNext
        val r1 = sp.decide(sch1, 0, { 1 to 45 }, snap)
        assertTrue(r1.finishedRound)
        assertTrue(r1.chainNext)
    }

    @Test
    fun dailyStoreSwitchSchedulePlanAdvancesRoundResetsCursorAndNextDayResetsToStart() {
        val daily = DailyStore(app)
        val p1 = NamedSchedule("p1", "排班A", Schedule(steps = listOf(Step("s1", StepKind.STUDY))))
        val p2 = NamedSchedule("p2", "排班B", Schedule(steps = listOf(Step("s2", StepKind.WORK))))
        val lib = ScheduleLibrary("p1", listOf(p1, p2))

        assertEquals("p1", lib.resolveActivePlan(daily.schedulePlanId()).id)
        daily.setSchedule(cursor = 1, round = 0)

        daily.switchSchedulePlan("p2")
        assertEquals("p2", daily.schedulePlanId())
        assertEquals(0, daily.scheduleCursor())
        assertEquals(1, daily.scheduleRound())
        assertEquals(1, daily.scheduleHops())
        assertEquals("p2", lib.resolveActivePlan(daily.schedulePlanId()).id)

        // 重置（或跨天清 sch_state）后自动回到起始排班 p1
        daily.setSchedule(0, 0, planId = "", hops = 0)
        assertEquals("p1", lib.resolveActivePlan(daily.schedulePlanId()).id)
    }
}

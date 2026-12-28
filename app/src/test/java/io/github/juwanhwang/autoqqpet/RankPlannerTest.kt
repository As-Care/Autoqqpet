package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.RankPlanner
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.PetValues
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.AlertActions
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.Phase
import io.github.juwanhwang.autoqqpet.ui.data.RankSnap
import io.github.juwanhwang.autoqqpet.ui.screens.EarningsHero
import io.github.juwanhwang.autoqqpet.ui.screens.earningsHero
import io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec
import io.github.juwanhwang.autoqqpet.ui.screens.rankPhaseLabel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RankPlannerTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    // 2026-12-13 是周日，2026-12-14 是周一，2026-12-20 是冲榜周周日，2026-12-21 是下周一
    private val prepSun = LocalDate.of(2026, 12, 13)
    private val targetMon = LocalDate.of(2026, 12, 14)
    private val targetWed = LocalDate.of(2026, 12, 16)
    private val targetSun = LocalDate.of(2026, 12, 20)
    private val afterMon = LocalDate.of(2026, 12, 21)
    private val targetWeekMonday = targetMon.toEpochDay().toInt()

    private fun ms(date: LocalDate, hour: Int, minute: Int): Long =
        LocalDateTime.of(date.year, date.monthValue, date.dayOfMonth, hour, minute)
            .atZone(zone).toInstant().toEpochMilli()

    private val sampleJobs = listOf(
        JobInfo("快递员10分", careerType = 1, subEventType = 101, income = 50, incomeKnown = true, points = 1, staminaCost = 5, cleanCost = 5, durationMin = 10, durationSec = 600, credit = 0, canDo = true),
        JobInfo("快递员45分", careerType = 1, subEventType = 102, income = 200, incomeKnown = true, points = 54, staminaCost = 15, cleanCost = 12, durationMin = 45, durationSec = 2700, credit = 0, canDo = true),
        JobInfo("大厨45分", careerType = 2, subEventType = 202, income = 260, incomeKnown = true, points = 60, staminaCost = 15, cleanCost = 12, durationMin = 45, durationSec = 2700, credit = 0, canDo = true),
        JobInfo("大厨2小时", careerType = 2, subEventType = 203, income = 400, incomeKnown = true, points = 96, staminaCost = 25, cleanCost = 20, durationMin = 120, durationSec = 7200, credit = 0, canDo = true),
        JobInfo("大厨4小时", careerType = 2, subEventType = 204, income = 700, incomeKnown = true, points = 156, staminaCost = 35, cleanCost = 28, durationMin = 240, durationSec = 14400, credit = 0, canDo = true),
    )

    private val sampleCourses = listOf(
        CourseInfo("力量45分", subEventType = 301, attr = Attr.STRENGTH, attrGain = 45, fee = 120, staminaCost = 15, cleanCost = 12, durationMin = 45, durationSec = 2700, canDo = true),
        CourseInfo("智力45分", subEventType = 302, attr = Attr.INTEL, attrGain = 45, fee = 120, staminaCost = 15, cleanCost = 12, durationMin = 45, durationSec = 2700, canDo = true),
        CourseInfo("魅力45分", subEventType = 303, attr = Attr.CHARM, attrGain = 45, fee = 120, staminaCost = 15, cleanCost = 12, durationMin = 45, durationSec = 2700, canDo = true),
        CourseInfo("智力135分", subEventType = 304, attr = Attr.INTEL, attrGain = 115, fee = 300, staminaCost = 30, cleanCost = 25, durationMin = 135, durationSec = 8100, canDo = true),
        CourseInfo("力量120分", subEventType = 305, attr = Attr.STRENGTH, attrGain = 100, fee = 260, staminaCost = 28, cleanCost = 22, durationMin = 120, durationSec = 7200, canDo = true),
    )

    @Before
    fun setUp() {
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).clearBroadcastIntents()
        HostRuntime.testContextOverride = app
        HostRuntime.settings()?.edit()?.clear()?.commit()
        HostRuntime.alerts.clear(Alerts.RANK_DONE)
        HostRuntime.alerts.clear(Alerts.CAREER_DONE)
        HostRuntime.view.rankSnapshot = null
    }

    @After
    fun tearDown() {
        HostRuntime.testContextOverride = null
    }

    @Test
    fun defaultTargetWeekMondayRoutesSundayToNextWeekAndMonSatToThisWeek() {
        assertEquals(targetWeekMonday, RankPlanner.defaultTargetWeekMonday(ms(prepSun, 9, 0), zone))
        assertEquals(targetWeekMonday, RankPlanner.defaultTargetWeekMonday(ms(prepSun, 22, 30), zone))
        assertEquals(targetWeekMonday, RankPlanner.defaultTargetWeekMonday(ms(targetMon, 0, 5), zone))
        assertEquals(targetWeekMonday, RankPlanner.defaultTargetWeekMonday(ms(targetWed, 15, 0), zone))
        assertEquals(afterMon.toEpochDay().toInt(), RankPlanner.defaultTargetWeekMonday(ms(targetSun, 10, 0), zone))
        // 时钟倒拨超过 7 天时自动回退当前周
        assertEquals(
            targetWeekMonday,
            RankPlanner.resolveTargetWeekMonday(targetWeekMonday + 30, ms(targetMon, 8, 0), zone),
        )
    }

    @Test
    fun crossMidnightLaunchMinAdaptsDynamicallyToDurationWithSafetyBuffer() {
        assertEquals(20 * 60 + 2, RankPlanner.crossMidnightLaunchMin(240))
        assertEquals(21 * 60 + 47, RankPlanner.crossMidnightLaunchMin(135))
        assertEquals(22 * 60 + 2, RankPlanner.crossMidnightLaunchMin(120))
        assertEquals(23 * 60 + 17, RankPlanner.crossMidnightLaunchMin(45))
    }

    @Test
    fun prepSundayWorkWaitsUntil2002ThenLaunches4hCrossMidnightAndAdaptsIfStartedLate() {
        // 周日 14:00：蓄力等待 20:02，每 5 分钟防被雇巡检
        val early = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(prepSun, 14, 0),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                jobs = sampleJobs,
            ),
        )
        val wait = early.decision as RankPlanner.RankDecision.WaitUntil
        assertEquals(ms(prepSun, 20, 2), wait.untilMs)
        assertEquals(RankPlanner.PREP_POLL_MS, wait.checkEveryMs)
        assertEquals(RankPlanner.Phase.PREP_WAIT.key, early.snapshot.phase)
        assertFalse(early.snapshot.goldWarning)

        // 周日 20:02：精准派出 4 小时跨零点打工
        val launch = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(prepSun, 20, 2),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                jobs = sampleJobs,
            ),
        )
        val work = launch.decision as RankPlanner.RankDecision.DispatchWork
        assertTrue(work.isCrossMidnight)
        assertEquals(240, work.job.durationMin)
        assertEquals("大厨4小时", work.job.name)
        assertEquals(RankPlanner.Phase.CROSS_MIDNIGHT.key, launch.snapshot.phase)

        // 周日深夜 22:30 才开冲榜：4h 会反噬周一 2.5h（超过一半），自动改选 2h 档（仅溢 30m 到周一）
        val late = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(prepSun, 22, 30),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                jobs = sampleJobs,
            ),
        )
        val lateWork = late.decision as RankPlanner.RankDecision.DispatchWork
        assertTrue(lateWork.isCrossMidnight)
        assertEquals(120, lateWork.job.durationMin)

        // 周日 23:56：距零点不足 5 分钟，直接等周一 00:00:05 起跑
        val nearZero = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(prepSun, 23, 56),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                jobs = sampleJobs,
            ),
        )
        val waitZero = nearZero.decision as RankPlanner.RankDecision.WaitUntil
        assertEquals(ms(targetMon, 0, 0) + 5_000L, waitZero.untilMs)
    }

    @Test
    fun prepSundayStudyComputesLaunchTimeFromCatalogDuration() {
        // 目录含 135m 课 → 等 21:47 开跑
        val wait135 = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.STUDY,
                nowMs = ms(prepSun, 20, 30),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                targetAttr = Attr.INTEL,
                courses = sampleCourses,
            ),
        )
        assertEquals(ms(prepSun, 21, 47), (wait135.decision as RankPlanner.RankDecision.WaitUntil).untilMs)

        // 21:47 到点派出 135m 课
        val go135 = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.STUDY,
                nowMs = ms(prepSun, 21, 47),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                targetAttr = Attr.INTEL,
                courses = sampleCourses,
            ),
        )
        val study = go135.decision as RankPlanner.RankDecision.DispatchStudy
        assertTrue(study.isCrossMidnight)
        assertEquals(135, study.course.durationMin)

        // 若目录最长只有 120m 课 → 21:47 仍等待到 22:02 再派，绝不提前在周日 23:47 结算翻车
        val only120 = sampleCourses.filter { it.durationMin <= 120 }
        val wait120 = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.STUDY,
                nowMs = ms(prepSun, 21, 47),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                targetAttr = Attr.STRENGTH,
                courses = only120,
            ),
        )
        assertEquals(ms(prepSun, 22, 2), (wait120.decision as RankPlanner.RankDecision.WaitUntil).untilMs)
    }

    @Test
    fun monToSatRushes45mContinuouslyIgnoringMidnightAndRespectingPreferences() {
        // 周三 23:40 工分榜：不截断午夜、不切 4h、选最高工分 45m（大厨45分）
        val wedWork = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(targetWed, 23, 40),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 40_000,
                jobs = sampleJobs,
                todayRounds = 31,
            ),
        )
        val w = wedWork.decision as RankPlanner.RankDecision.DispatchWork
        assertFalse(w.isCrossMidnight)
        assertEquals("大厨45分", w.job.name)
        assertEquals(3, wedWork.snapshot.dayIndex)
        assertTrue(wedWork.snapshot.goldWarning)

        // 指定职业 type=1 时尊重用户偏好
        val pinned = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(targetWed, 10, 0),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                jobs = sampleJobs,
                preferredCareerType = 1L,
            ),
        )
        assertEquals("快递员45分", (pinned.decision as RankPlanner.RankDecision.DispatchWork).job.name)

        // 学分榜按目标属性挑 45m 课
        val wedStudy = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.STUDY,
                nowMs = ms(targetWed, 23, 45),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                targetAttr = Attr.CHARM,
                courses = sampleCourses,
            ),
        )
        assertEquals("魅力45分", (wedStudy.decision as RankPlanner.RankDecision.DispatchStudy).course.name)
    }

    private fun finale(track: RankPlanner.Track, hour: Int, minute: Int) = RankPlanner.Input(
        track = track,
        nowMs = ms(targetSun, hour, minute),
        zone = zone,
        targetWeekMonday = targetWeekMonday,
        gold = 60_000,
        jobs = sampleJobs,
        courses = sampleCourses,
    )

    @Test
    fun finaleSundayUsesFull45MinutesWhenTheyStillFitThenRechecksShorterTasks() {
        val work = finale(RankPlanner.Track.WORK, 21, 12)
        val normal = RankPlanner.decide(work).decision as RankPlanner.RankDecision.DispatchWork
        assertEquals(45, normal.job.durationMin)
        assertFalse(normal.isTailFinisher)
        val study = finale(RankPlanner.Track.STUDY, 21, 13)
        assertEquals(45, (RankPlanner.decide(study).decision as RankPlanner.RankDecision.DispatchStudy).course.durationMin)
        assertTrue(RankPlanner.decide(study.copy(nowMs = study.nowMs + 1)).decision is RankPlanner.RankDecision.WaitUntil)

        val ten = sampleJobs.first().copy(points = 3)
        val five = ten.copy(name = "短工", subEventType = 105L, durationMin = 5, durationSec = 300, points = 1)
        val twenty = ten.copy(name = "中档", subEventType = 120L, durationMin = 20, durationSec = 1200, points = 8)
        val jobs = sampleJobs.drop(1) + ten + five + twenty + twenty.copy(points = 15, canDo = false)
        fun pick(at: Long) = RankPlanner.decide(work.copy(nowMs = at, jobs = jobs))
        val earlier = pick(ms(targetSun, 21, 35))
        assertEquals(twenty, (earlier.decision as RankPlanner.RankDecision.DispatchWork).job)
        assertEquals(RankPlanner.Phase.TAIL_FINISHER.key, earlier.snapshot.phase)
        val latestTen = ms(targetSun, 21, 48)
        val tail = pick(latestTen).decision as RankPlanner.RankDecision.DispatchWork
        assertTrue(tail.isTailFinisher)
        assertEquals(ten, tail.job)
        // 同工分优先更短的任务，给下一轮留出时间。
        val tied = work.copy(nowMs = latestTen, jobs = sampleJobs + five)
        assertEquals(five, (RankPlanner.decide(tied).decision as RankPlanner.RankDecision.DispatchWork).job)
        assertEquals(five, (pick(latestTen + 1).decision as RankPlanner.RankDecision.DispatchWork).job)
        assertEquals(RankPlanner.Phase.WAIT_LOCK.key, pick(ms(targetSun, 21, 53) + 1).snapshot.phase)
        val pinned = work.copy(nowMs = latestTen, jobs = jobs, preferredCareerType = 2L)
        assertTrue(RankPlanner.decide(pinned).decision is RankPlanner.RankDecision.WaitUntil)
    }

    @Test
    fun finaleSundayShortCoursesUseExactSecondsAndRespectAvailabilityAndFees() {
        val study = finale(RankPlanner.Track.STUDY, 21, 49)
        val short = sampleCourses.first().copy(durationSec = 485, durationMin = 9, fee = 80)
        val courses = sampleCourses + listOf(
            short.copy(durationSec = 540, canDo = false),
            short.copy(durationSec = 540, fee = 100),
            short,
            short.copy(durationMin = 5, durationSec = 0),
        )
        fun pick(at: Long) = RankPlanner.decide(study.copy(nowMs = at, courses = courses, gold = 90))
        val lastStart = ms(targetSun, 21, 49) + 55_000L
        val tail = pick(lastStart).decision as RankPlanner.RankDecision.DispatchStudy
        assertTrue(tail.isTailFinisher)
        assertEquals(short, tail.course)
        assertEquals(5, (pick(lastStart + 1).decision as RankPlanner.RankDecision.DispatchStudy).course.durationMin)
        assertTrue(pick(ms(targetSun, 21, 53) + 1).decision is RankPlanner.RankDecision.WaitUntil)
        assertTrue(RankPlanner.decide(study.copy(courses = emptyList())).decision is RankPlanner.RankDecision.Blocked)
        assertTrue(RankPlanner.decide(study.copy(courses = listOf(short), gold = 0)).decision is RankPlanner.RankDecision.Blocked)
    }

    @Test
    fun delayedWriteCannotOverrunFinaleOrBlockPreparationForNextWeek() {
        val start = ms(targetSun, 21, 48)
        assertTrue(RankPlanner.canStillStart(start, targetWeekMonday, 10, 600, zone))
        assertFalse(RankPlanner.canStillStart(start + 1L, targetWeekMonday, 10, 600, zone))
        assertFalse(RankPlanner.canStillStart(start + 1L, targetWeekMonday, 10, 0, zone))
        assertFalse(RankPlanner.canStillStart(start, targetWeekMonday, 0, 0, zone))
        assertTrue(RankPlanner.canStillStart(start, afterMon.toEpochDay().toInt(), 240, 14400, zone))
        assertFalse(RankPlanner.canStillStart(ms(afterMon, 8, 0), targetWeekMonday, 10, 600, zone))
    }

    @Test
    fun bothTracksLockAt2200AndWaitUntil2201ToExecuteConfiguredAction() {
        for (track in RankPlanner.Track.entries) {
            val input = finale(track, 21, 55)
            val wait = RankPlanner.decide(input)
            assertEquals(ms(targetSun, 22, 0), (wait.decision as RankPlanner.RankDecision.WaitUntil).untilMs)
            assertEquals(RankPlanner.Phase.WAIT_LOCK.key, wait.snapshot.phase)
            assertTrue(wait.snapshot.nextMilestoneText.contains("22:00"))
            for (at in listOf(ms(targetSun, 21, 58), ms(targetSun, 22, 0) - 1, ms(targetSun, 22, 0), ms(targetSun, 22, 1) - 1)) {
                val result = RankPlanner.decide(input.copy(nowMs = at))
                val preview = RankPlanner.buildPreviewSnapshot(track, at, targetWeekMonday, input.gold, zone = zone)
                assertEquals(preview, result.snapshot)
                val locked = at >= ms(targetSun, 22, 0)
                assertEquals(if (locked) RankPlanner.Phase.DONE.key else RankPlanner.Phase.WAIT_LOCK.key, preview.phase)
                assertEquals(ms(targetSun, 22, if (locked) 1 else 0), (result.decision as RankPlanner.RankDecision.WaitUntil).untilMs)
                assertFalse(preview.reason.contains("自动切回"))
            }
            for (at in listOf(ms(targetSun, 22, 1), ms(afterMon, 8, 0))) {
                val result = RankPlanner.decide(input.copy(nowMs = at))
                assertTrue(result.decision is RankPlanner.RankDecision.Done)
                assertEquals(RankPlanner.Phase.DONE.key, result.snapshot.phase)
            }
        }
    }

    @Test
    fun goldShortageAndPreCareHandleUnblockableSuppliesWithoutLooping() {
        // 学费不足 → Blocked
        val poor = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.STUDY,
                nowMs = ms(targetWed, 10, 0),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 50,
                courses = sampleCourses,
            ),
        )
        val poorBlock = poor.decision as RankPlanner.RankDecision.Blocked
        assertTrue(poorBlock.reason.contains("金币不足"))

        // 体力不足且可喂食 → NeedPreCare
        val tiredJobs = sampleJobs.map { it.copy(canDo = false) }
        val needCare = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(targetWed, 10, 0),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                stamina = 5,
                clean = 80,
                canFeed = true,
                canBath = true,
                jobs = tiredJobs,
            ),
        )
        assertTrue(needCare.decision is RankPlanner.RankDecision.NeedPreCare)

        // 体力不足且无法喂食（无饼干/被禁）→ Blocked（60s 退避，绝不 5s 死循环）
        val cantCare = RankPlanner.decide(
            RankPlanner.Input(
                track = RankPlanner.Track.WORK,
                nowMs = ms(targetWed, 10, 0),
                zone = zone,
                targetWeekMonday = targetWeekMonday,
                gold = 60_000,
                stamina = 5,
                clean = 80,
                canFeed = false,
                canBath = true,
                jobs = tiredJobs,
            ),
        )
        val blocked = cantCare.decision as RankPlanner.RankDecision.Blocked
        assertEquals(RankPlanner.BLOCKED_WAIT_MS, blocked.waitMs)
    }

    @Test
    fun runnerConfigEffectiveGuardrailsOverrideOnlyInRankModeWithoutMutatingDailySettings() {
        val daily = RunnerConfig(
            rankMode = false,
            staminaFloor = 30,
            cleanFloor = 30,
            screenPauseOn = true,
            nightPauseOn = true,
            recallEnabled = false,
            recallMode = "best_split",
            autoHireFriend = true,
            pkOn = true,
            adCoinOn = true,
            alarmClockOn = false,
            settleBufferMs = 8_000L,
            taskGapSec = 15,
            workItemOn = false,
            studyItemOn = false,
            hiredPollOn = false,
            rankPkOn = false,
        )
        assertEquals(30, daily.effectiveStaminaFloor)
        assertEquals(30, daily.effectiveCleanFloor)
        assertTrue(daily.effectiveScreenPauseOn)
        assertTrue(daily.effectiveNightPauseOn)
        assertFalse(daily.effectiveRecallEnabled)
        assertEquals("best_split", daily.effectiveRecallMode)
        assertTrue(daily.effectiveAutoHireFriend)
        assertTrue(daily.effectivePkOn)
        assertTrue(daily.effectiveAdCoinOn)
        assertFalse(daily.effectiveAlarmClockOn)
        assertEquals(8_000L, daily.effectiveSettleBufferMs)
        assertEquals(15, daily.effectiveTaskGapSec)
        assertFalse(daily.effectiveWorkItemOn)
        assertFalse(daily.effectiveHiredPollOn)

        val rankWork = daily.copy(rankMode = true, rankTrack = RankPlanner.Track.WORK)
        assertEquals("rank", rankWork.mode)
        assertFalse(rankWork.effectiveRankTurbo)
        assertEquals(60, rankWork.effectiveStaminaFloor)
        assertEquals(60, rankWork.effectiveCleanFloor)
        assertEquals(75, rankWork.copy(staminaFloor = 75).effectiveStaminaFloor)
        assertFalse(rankWork.effectiveScreenPauseOn)
        assertFalse(rankWork.effectiveNightPauseOn)
        assertTrue(rankWork.effectiveRecallEnabled)
        assertEquals("immediate", rankWork.effectiveRecallMode)
        assertFalse(rankWork.effectiveAutoHireFriend)
        assertFalse(rankWork.effectivePkOn)
        assertTrue(rankWork.effectiveAdCoinOn)
        assertFalse(rankWork.effectiveAlarmClockOn)
        assertEquals(RunnerConfig.RANK_SETTLE_BUFFER_MS, rankWork.effectiveSettleBufferMs)
        assertEquals(0, rankWork.effectiveTaskGapSec)
        assertTrue(rankWork.effectiveWorkItemOn)
        assertFalse(rankWork.effectiveStudyItemOn)
        assertTrue(rankWork.effectiveHiredPollOn)

        val rankTurboWork = rankWork.copy(rankTurboOn = true)
        assertTrue(rankTurboWork.effectiveRankTurbo)
        assertFalse(rankTurboWork.effectiveAdCoinOn)
        assertTrue(rankTurboWork.effectiveAlarmClockOn)
        assertEquals(RunnerConfig.RANK_TURBO_SETTLE_BUFFER_MS, rankTurboWork.effectiveSettleBufferMs)

        val rankStudyWithPk = daily.copy(rankMode = true, rankTrack = RankPlanner.Track.STUDY, rankPkOn = true)
        assertTrue(rankStudyWithPk.effectivePkOn)
        assertTrue(rankStudyWithPk.effectiveStudyItemOn)
        assertFalse(rankStudyWithPk.effectiveWorkItemOn)
        assertEquals("auto", AutoRunner.resolveAfterDoneMode("prev", "rank"))
    }

    @Test
    fun hostRuntimeModeSwitchAutoSwitchAndSnapshotRoundTripWorkEndToEnd() {
        val sp = HostRuntime.settings()!!
        sp.edit().putString(SettingKeys.ADV_MODE.key, "preset").commit()

        assertTrue(HostRuntime.setManualAdvMode("rank", stamp = 100L, previousMode = "preset"))
        assertEquals("rank", SettingKeys.string(sp, SettingKeys.ADV_MODE))
        assertEquals("preset", SettingKeys.string(sp, SettingKeys.RANK_PREV_MODE))
        assertTrue(SettingKeys.int(sp, SettingKeys.RANK_TARGET_WEEK) > 0)

        val epoch = HostRuntime.modeEpoch.get()
        // 过期 epoch 被安全拦截
        assertFalse(HostRuntime.autoSwitchFromRank("preset", expectedEpoch = epoch - 1, reason = "本周工分榜已定榜"))
        assertEquals("rank", SettingKeys.string(sp, SettingKeys.ADV_MODE))

        // 正确 epoch 触发定榜切回并清零目标周 + 发提醒
        assertTrue(HostRuntime.autoSwitchFromRank("preset", expectedEpoch = epoch, reason = "本周工分榜已定榜"))
        assertEquals("preset", SettingKeys.string(sp, SettingKeys.ADV_MODE))
        assertEquals(0, SettingKeys.int(sp, SettingKeys.RANK_TARGET_WEEK))
        val alert = HostRuntime.alerts.get(Alerts.RANK_DONE)
        assertNotNull(alert)
        assertTrue(alert!!.incident.startsWith("switched_preset_"))

        // StatusSnapshot.buildRankJson -> FullSnapshot.parse 往返 + forRankTrack 隔离
        val cfg = RunnerConfig(rankMode = true, rankTrack = RankPlanner.Track.WORK, rankTargetWeekMonday = targetWeekMonday)
        val view = RunnerView().apply {
            noteValues(PetValues(hunger = 90.0, clean = 90.0, feel = 90.0, total = 90.0, gold = 38_000.0))
        }
        val rankJson = StatusSnapshot.buildRankJson(cfg, view, null, now = ms(targetWed, 12, 0))
        assertNotNull(rankJson)
        val rawSnap = JSONObject()
            .put("v", 2)
            .put("at", ms(targetWed, 12, 0))
            .put("rank", rankJson)
            .put("alerts", JSONArray().put(JSONObject().put("id", Alerts.RANK_DONE).put("level", "info").put("text", alert.text).put("at", 1234L)))
            .toString()
        val parsed = FullSnapshot.parse(rawSnap)
        val parsedRank = parsed?.rank
        assertNotNull(parsedRank)
        assertEquals("work", parsedRank!!.track)
        assertEquals(3, parsedRank.dayIndex)
        assertTrue(parsedRank.goldWarning)
        assertEquals(38_000, parsedRank.currentGold)

        // 切换赛道时隔离旧赛道快照与提醒
        val switchedTrack = parsed.forRankTrack("study")
        assertNull(switchedTrack.rank)
        assertTrue(switchedTrack.alerts.none { it.id == Alerts.RANK_DONE })

        val lockAt = ms(targetSun, 22, 0)
        val waiting = parsed.copy(rank = parsedRank.copy(dayIndex = 7, phase = "wait_lock", nextMilestoneAt = lockAt))
        assertNotNull(waiting.forRankTrack("work", targetWeekMonday, lockAt - 1).rank)
        assertNull(waiting.forRankTrack("work", targetWeekMonday, lockAt).rank)
        val nextWeek = waiting.forRankTrack("work", targetWeekMonday + 7, lockAt - 1)
        assertNull(nextWeek.rank)
        assertTrue(nextWeek.alerts.none { it.id == Alerts.RANK_DONE })

        // KeepAliveService 能识别 rank_done 提醒
        val extracted = KeepAliveService.extractCareerAlert(rawSnap)
        assertNotNull(extracted)
        assertTrue(KeepAliveService.careerNotificationTitle(extracted!!.second).contains("冲榜"))
    }

    @Test
    fun uiHelpersBackendAndCopySupportRankModeCleanly() {
        val backend = Backend(app)
        backend.setMode("preset")
        backend.setMode("rank")
        assertEquals("rank", backend.mode)
        assertEquals("preset", backend.rankPrevMode)
        assertTrue(backend.rankTargetWeek > 0)

        assertTrue(Copy.homeModes.any { it.key == "rank" && it.label == "冲榜" })
        assertEquals("切回原模式（最优排班）", Copy.rankAfterDoneLabel("prev", "preset"))
        assertEquals(EarningsHero.POINTS, earningsHero("rank", "attr", "gold_safe", "work"))
        assertEquals(EarningsHero.ATTR, earningsHero("rank", "attr", "gold_safe", "study"))
        assertTrue(AlertActions.forId("rank_done").any { it.act == AlertActions.Act.DISMISS })

        val prepSnap = PetSnapshot.EMPTY.copy(
            mode = "rank",
            phase = Phase.IDLE,
            rank = RankSnap(phase = RankPlanner.Phase.PREP_WAIT.key, dayIndex = 0, reason = "周日蓄力不出门保留满状态，20:02 自动卡分"),
        )
        val (title, sub, _) = idleStageLookSpec(prepSnap, 1_000L)
        assertEquals("周日蓄力等卡分", title)
        assertTrue(sub.contains("20:02"))
        assertEquals("周日蓄力等卡分", rankPhaseLabel(prepSnap.rank!!))
    }
}

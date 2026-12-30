package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.AutoGoal
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner.CareerDecision
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner.CareerTarget
import io.github.juwanhwang.autoqqpet.optimizer.DayPlanner
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.OptimalPlanner
import io.github.juwanhwang.autoqqpet.optimizer.RankPlanner
import io.github.juwanhwang.autoqqpet.optimizer.SchedulePlanner
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.pet.V2701CostItem
import io.github.juwanhwang.autoqqpet.pet.V2701RewardItem
import io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 常规模式（最优排班 / 最优调度 / 开职业 / 冲榜 / 自定义排班普通学习步）的「未结课课程自动顺延优先」回归单测。
 *
 * 复现真机场景：高级学园 1 年级力量页第 1 门已结课、第 2 门「跨栏进阶训练」未结课（0/5）、
 * 第 3 门「基础蛋糕烘焙」锁定——验证学完第 1 门后自动切去学第 2 门，学完第 2 门后自动顺延学刚解锁的第 3 门。
 */
class RegularStudyUnfinishedPriorityTest {

    private fun studyOffer(
        eventId: String,
        name: String,
        attrName: String = "力量",
        attrGain: Long = 22L,
        credit: Long = 30L,
        durationSec: Long = 1800L,
        goldCost: Long = 128L,
        staminaCost: Long = 15L,
        cleanCost: Long = 6L,
        completed: Int = 0,
        total: Int = 5,
        isCompleted: Boolean = false,
        locked: Boolean = false,
        buttonText: String = if (isCompleted) "进阶学习" else "去学习",
    ): V2701StudyOffer = V2701StudyOffer(
        eventId = eventId,
        name = name,
        locked = locked,
        attrTagIds = listOf(when (attrName) { "智力" -> 1; "魅力" -> 3; else -> 2 }),
        durationSec = durationSec,
        costs = listOf(
            V2701CostItem("金币", goldCost),
            V2701CostItem("体力", staminaCost),
            V2701CostItem("清洁", cleanCost),
        ),
        rewards = listOf(
            V2701RewardItem(code = "attr", name = attrName, totalAmount = attrGain),
            V2701RewardItem(code = "study_credit", name = "学分", totalAmount = credit),
        ),
        completedLessons = completed,
        totalLessons = total,
        isCompleted = isCompleted,
        canDo = !locked,
        buttonText = buttonText,
    )

    @Test
    fun v2701OfferMapsCompletionBonusFieldsAndAutoAdvancesToUnlockedNextCourse() {
        val firstDone = studyOffer("c1", "植物培育", completed = 5, total = 5, isCompleted = true)
        val secondUnfinished = studyOffer("c2", "跨栏进阶训练", completed = 0, total = 5, isCompleted = false)
        val thirdLocked = studyOffer("c3", "基础蛋糕烘焙", completed = 0, total = 3, isCompleted = false, locked = true, buttonText = "未解锁")

        val info1 = firstDone.toCourseInfo()
        val info2 = secondUnfinished.toCourseInfo()
        assertFalse(info1.hasCompletionBonus)
        assertEquals(0, info1.remainingLessons)
        assertTrue(info2.hasCompletionBonus)
        assertEquals(5, info2.remainingLessons)

        val dp = DayPlanner(targetAttr = Attr.STRENGTH, goldReserve = 300)
        val snapPhase1 = Snapshot(
            gold = 2000, stamina = 80, clean = 80, fatigueMin = 60,
            courses = listOf(info1, info2, thirdLocked.toCourseInfo()),
            jobs = emptyList(), biscuits = 10, soap = 10,
        )
        val d1 = dp.decide(snapPhase1)
        assertEquals(Kind.STUDY, d1.kind)
        assertEquals("跨栏进阶训练", d1.detail)

        // 第 2 门结课后，第 3 门解锁变成 0/3 → 自动顺延学第 3 门
        val secondDone = secondUnfinished.copy(completedLessons = 5, isCompleted = true, buttonText = "进阶学习")
        val thirdUnlocked = thirdLocked.copy(locked = false, canDo = true, buttonText = "去学习")
        val snapPhase2 = snapPhase1.copy(
            courses = listOf(info1, secondDone.toCourseInfo(), thirdUnlocked.toCourseInfo()),
        )
        val d2 = dp.decide(snapPhase2)
        assertEquals(Kind.STUDY, d2.kind)
        assertEquals("基础蛋糕烘焙", d2.detail)
    }

    @Test
    fun dayPlannerPrefersUnfinishedEvenWhenShorterCompletedCourseHasSlightlyHigherRawCourseRate() {
        // 第 1 门 15m (+11, 耗体8, 已结课) 与 第 2 门 30m (+22, 耗体15, 未结课) 纯属性时薪均为 44/h，
        // 之前因 DayPlanner.courseRate 扣单次消耗会把 30m 未结课压在后面，优化后应优先选未结课的第 2 门
        val shortDone = studyOffer("c1", "短课已结课", durationSec = 900L, attrGain = 11L, goldCost = 64L, staminaCost = 8L, cleanCost = 3L, isCompleted = true).toCourseInfo()
        val medUnfinished = studyOffer("c2", "跨栏进阶训练", durationSec = 1800L, attrGain = 22L, goldCost = 128L, staminaCost = 15L, cleanCost = 6L, completed = 0, total = 5, isCompleted = false).toCourseInfo()
        val dp = DayPlanner(targetAttr = Attr.STRENGTH, goldReserve = 300)
        val snap = Snapshot(
            gold = 2000, stamina = 80, clean = 80, fatigueMin = 0,
            courses = listOf(shortDone, medUnfinished),
            jobs = emptyList(), biscuits = 10, soap = 10,
        )
        val d = dp.decide(snap)
        assertEquals(Kind.STUDY, d.kind)
        assertEquals("跨栏进阶训练", d.detail)
    }

    @Test
    fun optimalPlannerPrefersUnfinishedCourseInSameTierAndWhenSlightlyMoreExpensive() {
        val inp = OptimalPlanner.Input(
            goal = AutoGoal.ATTR,
            nowMin = 600,
            fatigueMin = 0,
            gold = 3000,
            stamina = 100,
            clean = 100,
            dayStartGold = 1000,
            reserveGold = 300,
            lossBudget = 1000,
            courses = listOf(
                // 排在前面的已结课课程，学费还便宜 8 金币
                OptimalPlanner.CourseIn("植物培育", 1L, targetGain = 22.0, fee = 120, staminaCost = 15, cleanCost = 6, durationMin = 30, hasCompletionBonus = false, remainingLessons = 0),
                // 排在后面的未结课课程，同属性同效率
                OptimalPlanner.CourseIn("跨栏进阶训练", 2L, targetGain = 22.0, fee = 128, staminaCost = 15, cleanCost = 6, durationMin = 30, hasCompletionBonus = true, remainingLessons = 5),
                // 另一门更接近结课（差 1 节）的同效率未结课课程
                OptimalPlanner.CourseIn("冲刺结课课", 3L, targetGain = 22.0, fee = 128, staminaCost = 15, cleanCost = 6, durationMin = 30, hasCompletionBonus = true, remainingLessons = 1),
            ),
            jobs = emptyList(),
            adventures = emptyList(),
            advPoolLeft = 0.0,
            biscuitPrice = 10,
            soapPrice = 10,
            endMin = 720,
        )
        val plan = OptimalPlanner.solve(inp)
        assertNotNull(plan)
        assertEquals(OptimalPlanner.ActKind.STUDY, plan!!.first?.kind)
        assertEquals("冲刺结课课", plan.first?.name)
    }

    @Test
    fun careerPlannerPrefersUnfinishedCourseAndCloserToGraduation() {
        val tree = JobTree(
            title = "职业树",
            attrs = Attributes(strength = 300, intel = 100, charm = 100),
            columns = listOf(
                CareerColumn(
                    careerType = 5,
                    careerName = "武术家",
                    nodes = listOf(
                        CareerNode(careerType = 5, careerName = "武术家", name = "武术家", level = 100, unlocked = false, canUnlock = false),
                    ),
                ),
                CareerColumn(
                    careerType = 6,
                    careerName = "梦境旅人",
                    nodes = listOf(
                        CareerNode(careerType = 6, careerName = "梦境旅人", name = "梦境旅人", level = 100, unlocked = false, canUnlock = false),
                    ),
                ),
                CareerColumn(
                    careerType = 7,
                    careerName = "大明星",
                    nodes = listOf(
                        CareerNode(careerType = 7, careerName = "大明星", name = "大明星", level = 100, unlocked = false, canUnlock = false),
                    ),
                ),
            ),
        )
        val c1 = studyOffer("c1", "植物培育", attrGain = 22L, durationSec = 1800L, isCompleted = true).toCourseInfo()
        val c2 = studyOffer("c2", "跨栏进阶训练", attrGain = 22L, durationSec = 1800L, completed = 0, total = 5, isCompleted = false).toCourseInfo()
        val c3 = studyOffer("c3", "快结课力量课", attrGain = 22L, durationSec = 1800L, completed = 4, total = 5, isCompleted = false).toCourseInfo()

        val result = CareerPlanner.decide(
            CareerPlanner.Input(
                target = CareerTarget.HIDDEN,
                tree = tree,
                courses = listOf(c1, c2, c3),
                gold = 3000,
                goldReserve = 300,
                fatigueMin = 60,
                studyBrake = "no10",
            ),
        )
        assertTrue(result.decision is CareerDecision.Study)
        assertEquals("快结课力量课", (result.decision as CareerDecision.Study).course.name)
    }

    @Test
    fun rankPlannerPrefersUnfinishedOnlyWhenCreditPerHourTiesAndNeverSacrificesTopCreditRate() {
        // 场景 A：学分时薪并列（都是 60/h），应优先未结课的「跨栏进阶训练」而非排前面的已结课课
        val done60 = studyOffer("c1", "植物培育", credit = 30L, durationSec = 1800L, isCompleted = true).toCourseInfo()
        val unfinished60 = studyOffer("c2", "跨栏进阶训练", credit = 30L, durationSec = 1800L, completed = 0, total = 5, isCompleted = false).toCourseInfo()
        val pickedTie = RankPlanner.pickStudy45(listOf(done60, unfinished60), targetAttr = Attr.STRENGTH)
        assertEquals("跨栏进阶训练", pickedTie?.name)

        // 场景 B：已结课课程学分时薪显著更高（90/h > 60/h），冲榜模式绝不为了未结课牺牲学分速度
        val done90 = studyOffer("c3", "高学分已结课", credit = 45L, durationSec = 1800L, isCompleted = true).toCourseInfo()
        val pickedFaster = RankPlanner.pickStudy45(listOf(done90, unfinished60), targetAttr = Attr.STRENGTH)
        assertEquals("高学分已结课", pickedFaster?.name)
    }

    @Test
    fun schedulePlannerOrdinaryStudyStepPrefersUnfinishedWhenNotPinnedToSpecificCourse() {
        val done = studyOffer("c1", "植物培育", isCompleted = true).toCourseInfo()
        val unfinished = studyOffer("c2", "跨栏进阶训练", completed = 0, total = 5, isCompleted = false).toCourseInfo()
        val snap = Snapshot(
            gold = 2000, stamina = 80, clean = 80, fatigueMin = 0,
            courses = listOf(done, unfinished),
            jobs = emptyList(), biscuits = 10, soap = 10,
        )
        val planner = SchedulePlanner(DayPlanner(targetAttr = Attr.STRENGTH, goldReserve = 300))
        val step = Step(id = "s1", kind = StepKind.STUDY, attr = "力量", goal = GoalType.COUNT, n = 5)
        val out = planner.decide(
            Schedule(steps = listOf(step)),
            0,
            { 0 to 0 },
            snap,
        )
        assertEquals(Kind.STUDY, out.decision.kind)
        assertEquals("跨栏进阶训练", out.decision.detail)
    }

    @Test
    fun studyOfferPolicySelectBestPrefersUnfinishedInBothDailyAndRankTie() {
        val done = studyOffer("c1", "植物培育", credit = 30L, attrGain = 22L, durationSec = 1800L, isCompleted = true)
        val unfinished = studyOffer("c2", "跨栏进阶训练", credit = 30L, attrGain = 22L, durationSec = 1800L, completed = 0, total = 5, isCompleted = false)

        val dailySel = StudyOfferPolicy.selectBest(
            listOf(done, unfinished),
            StudyOfferPolicy.Context(preferredAttr = "力量", strictAttr = true, goldAvailable = 1000),
        )
        assertEquals("跨栏进阶训练", dailySel.offer?.name)

        val rankSel = StudyOfferPolicy.selectBest(
            listOf(done, unfinished),
            StudyOfferPolicy.Context(inRankMode = true, goldAvailable = 1000),
        )
        assertEquals("跨栏进阶训练", rankSel.offer?.name)
    }
}

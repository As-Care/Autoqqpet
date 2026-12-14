package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner.CareerDecision
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner.CareerTarget
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner.Input
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner.Stage
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CareerNodeDetail
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.JobTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CareerPlannerTest {

    private fun node(
        type: Int,
        level: Int = 100,
        name: String = CareerNode.defaultCareerName(type),
        owned: Boolean = false,
        canUnlock: Boolean = false,
        cost: Long = 0L,
        condition: String = "",
        isBlank: Boolean = false,
    ): CareerNode = CareerNode(
        careerType = type,
        careerName = CareerNode.defaultCareerName(type),
        name = name,
        level = level,
        unlocked = owned,
        promoted = owned,
        detail = CareerNodeDetail(conditionText = condition),
        isBlank = isBlank,
        canUnlock = canUnlock,
        unlockCost = cost,
    )

    private fun course(
        name: String,
        sub: Long,
        attr: Attr,
        gain: Int,
        dur: Int,
        fee: Int = 50,
        canDo: Boolean = true,
    ): CourseInfo = CourseInfo(
        name = name,
        subEventType = sub,
        attr = attr,
        attrGain = gain,
        fee = fee,
        staminaCost = 10,
        cleanCost = 10,
        durationMin = dur,
        durationSec = dur * 60L,
        canDo = canDo,
    )

    private fun sampleTree(
        s: Long = 1000,
        i: Long = 1000,
        c: Long = 1000,
        h5Owned: Boolean = false,
        h6Owned: Boolean = false,
        h7Owned: Boolean = false,
        h5Unlockable: Boolean = false,
        masterOwned: Boolean = false,
        masterUnlockable: Boolean = false,
        masterCost: Long = 80000L,
        includeMaster: Boolean = true,
        includeH7: Boolean = true,
    ): JobTree {
        val cols = mutableListOf(
            CareerColumn(5, careerName = "武术家", nodes = listOf(node(5, 100, "武术家", owned = h5Owned, canUnlock = h5Unlockable, cost = 5000))),
            CareerColumn(6, careerName = "梦境旅人", nodes = listOf(node(6, 100, "梦境旅人", owned = h6Owned))),
        )
        if (includeH7) {
            cols += CareerColumn(7, careerName = "大明星", nodes = listOf(node(7, 100, "大明星", owned = h7Owned)))
        }
        if (includeMaster) {
            cols += CareerColumn(
                8,
                careerName = "万象宗师",
                nodes = listOf(
                    node(8, 100, "", isBlank = true),
                    node(8, 400, "万象宗师", owned = masterOwned, canUnlock = masterUnlockable, cost = masterCost),
                ),
            )
        }
        return JobTree(title = "职业树", attrs = Attributes(s, i, c), columns = cols)
    }

    private fun sampleCourses(): List<CourseInfo> = listOf(
        course("力量短课", 101, Attr.STRENGTH, gain = 10, dur = 10, fee = 40),
        course("力量中课", 102, Attr.STRENGTH, gain = 30, dur = 30, fee = 100),
        course("力量高效课", 103, Attr.STRENGTH, gain = 45, dur = 30, fee = 150),
        course("智力课", 201, Attr.INTEL, gain = 20, dur = 20, fee = 80),
        course("魅力课", 301, Attr.CHARM, gain = 25, dur = 20, fee = 90),
        course("随机课", 401, Attr.RANDOM, gain = 15, dur = 15, fee = 30),
    )

    @Test
    fun hiddenPicksHighestAttrAndTieBreaks5To6To7() {
        // 魅力最高 → 选 7 (大明星)
        val r1 = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(s = 800, i = 900, c = 1200), sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        val d1 = r1.decision as CareerDecision.Study
        assertEquals(Stage.HIDDEN, d1.stage)
        assertEquals(Attr.CHARM, d1.targetAttr)
        assertEquals("大明星", d1.activeCareerName)

        // 三者完全相等 → 按 5 -> 6 -> 7 选力量 (武术家)
        val r2 = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(s = 1000, i = 1000, c = 1000), sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        val d2 = r2.decision as CareerDecision.Study
        assertEquals(Attr.STRENGTH, d2.targetAttr)
        assertEquals("武术家", d2.activeCareerName)

        // 5 已拥有，6/7 同分 → 选 6 (梦境旅人)
        val r3 = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(s = 1500, i = 1000, c = 1000, h5Owned = true), sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        val d3 = r3.decision as CareerDecision.Study
        assertEquals(Attr.INTEL, d3.targetAttr)
        assertEquals("梦境旅人", d3.activeCareerName)
    }

    @Test
    fun hiddenParsesUniqueConditionTextAttrAndFallsBackWhenAmbiguous() {
        assertEquals(Attr.CHARM, CareerPlanner.attrFromConditionText("需要魅力≥500", Attr.STRENGTH))
        assertEquals(Attr.STRENGTH, CareerPlanner.attrFromConditionText("需要力量与魅力同时达标", Attr.STRENGTH))
        assertEquals(Attr.INTEL, CareerPlanner.attrFromConditionText("", Attr.INTEL))

        // 5 列的一层跳过 blank 100 取 200，条件文案写唯一“智力”时按智力算
        val tree = JobTree(
            attrs = Attributes(strength = 100, intel = 900, charm = 200),
            columns = listOf(
                CareerColumn(
                    5,
                    careerName = "武术家",
                    nodes = listOf(
                        node(5, 100, "", isBlank = true),
                        node(5, 200, "特例武者", condition = "要求智力达标"),
                        node(5, 500, "大师", owned = true),
                    ),
                ),
                CareerColumn(6, careerName = "梦境旅人", nodes = listOf(node(6, 100, "梦境旅人", condition = "力量与智力双修"))),
                CareerColumn(7, careerName = "大明星", nodes = listOf(node(7, 100, "大明星", condition = "魅力达标"))),
            ),
        )
        val res = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, tree, sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        val study = res.decision as CareerDecision.Study
        assertEquals(Attr.INTEL, study.targetAttr)
        assertEquals("特例武者", study.activeCareerName)
    }

    @Test
    fun hiddenUnlockableTier1ReturnsNeedUnlockInsteadOfStudying() {
        val tree = sampleTree(s = 1200, i = 900, c = 800, h5Unlockable = true)
        val res = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, tree, sampleCourses(), gold = 10000, goldReserve = 300, fatigueMin = 0)
        )
        val need = res.decision as CareerDecision.NeedUnlock
        assertEquals(Stage.HIDDEN, need.stage)
        assertEquals("5_100", need.node.nodeKey)
        assertEquals("waiting_unlock", res.snapshot.phase)
    }

    @Test
    fun courseSelectionPrioritizesExactAttrThenRandomFallbackAndTieBreaksCleanly() {
        // 常规排序：rate DESC -> dur ASC -> gain DESC -> fee ASC
        val courses = listOf(
            course("同速长课", 1, Attr.STRENGTH, gain = 30, dur = 30, fee = 50), // rate 1.0, dur 30
            course("同速短贵课", 2, Attr.STRENGTH, gain = 10, dur = 10, fee = 80), // rate 1.0, dur 10, fee 80
            course("同速短便宜课", 3, Attr.STRENGTH, gain = 10, dur = 10, fee = 40), // rate 1.0, dur 10, fee 40 -> 胜出
            course("随机高率课", 4, Attr.RANDOM, gain = 50, dur = 10, fee = 10), // 虽然速率更高，但有精确属性课时不选 RANDOM
        )
        val r1 = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(s = 1200, i = 500, c = 500), courses, gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        assertEquals(3L, (r1.decision as CareerDecision.Study).course.subEventType)

        // 目录中没有任何力量课时，才回退 RANDOM
        val onlyRandomAndIntel = listOf(
            course("智力课", 10, Attr.INTEL, gain = 30, dur = 10, fee = 50),
            course("随机兜底课", 11, Attr.RANDOM, gain = 10, dur = 15, fee = 30),
        )
        val r2 = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(s = 1200, i = 500, c = 500), onlyRandomAndIntel, gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        assertEquals(11L, (r2.decision as CareerDecision.Study).course.subEventType)
    }

    @Test
    fun fatigueStopLineVsHiddenPushTiredAndMasterStrictRespect() {
        val tree = sampleTree(s = 1200, i = 800, c = 700)
        // 疲劳 720min（进入 0.1 档），studyBrake=no10 (0.24) → 默认回退赚钱
        val stopped = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, tree, sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 720, studyBrake = "no10", hiddenPushTired = false)
        )
        assertTrue(stopped.decision is CareerDecision.FallbackEarnGold)

        // 开启 hiddenPushTired=true → 三隐藏阶段选最短可负担目标属性课（10min 力量短课，而不是 30min 力量高效课）
        val pushed = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, tree, sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 720, studyBrake = "no10", hiddenPushTired = true)
        )
        val study = pushed.decision as CareerDecision.Study
        assertTrue(study.pushedThroughTired)
        assertEquals(101L, study.course.subEventType)

        // 万象宗师阶段即使 hiddenPushTired=true 也必须严格遵守 study_brake，回退赚钱！
        val masterStopped = CareerPlanner.decide(
            Input(CareerTarget.MASTER, tree, sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 720, studyBrake = "no10", hiddenPushTired = true)
        )
        assertTrue(masterStopped.decision is CareerDecision.FallbackEarnGold)

        // studyBrake=full 在 480min 时停课
        val fullStopped = CareerPlanner.decide(
            Input(CareerTarget.MASTER, tree, sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 480, studyBrake = "full")
        )
        assertTrue(fullStopped.decision is CareerDecision.FallbackEarnGold)
    }

    @Test
    fun lowGoldFallsBackToEarnGoldRespectingReserve() {
        // 最便宜力量课 fee=40，预留=300，当前金币=339 → 339 - 40 = 299 < 300 → 赚钱
        val res = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(s = 1200, i = 500, c = 500), sampleCourses(), gold = 339, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(res.decision is CareerDecision.FallbackEarnGold)
    }

    @Test
    fun missingTreeOrMissingHiddenGroupsOrNoCoursesReturnRetryRead() {
        val nullTree = CareerPlanner.decide(
            Input(CareerTarget.ALL_IN_ONE, null, sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(nullTree.decision is CareerDecision.RetryRead)
        assertEquals("error", nullTree.snapshot.phase)

        val missingH7 = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(includeH7 = false), sampleCourses(), gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(missingH7.decision is CareerDecision.RetryRead)

        val noCourses = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(), emptyList(), gold = 2000, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(noCourses.decision is CareerDecision.RetryRead)

        val missingMasterAt2500 = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2500, i = 2500, c = 2500, includeMaster = false), sampleCourses(), gold = 100000, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(missingMasterAt2500.decision is CareerDecision.RetryRead)
    }

    @Test
    fun hiddenCompletesAndAllInOneTransitionsSeamlesslyToMaster() {
        val allHiddenDoneTree = sampleTree(s = 2492, i = 2100, c = 1800, h5Owned = true, h6Owned = true, h7Owned = true)

        // target=hidden → 直接 Completed
        val rHidden = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, allHiddenDoneTree, sampleCourses(), gold = 5000, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(rHidden.decision is CareerDecision.Completed)
        assertEquals("done", rHidden.snapshot.phase)

        // target=all_in_one → 同一轮无缝切入万象宗师，并触发防溢出选 10min 力量短课（gain=10 >= gap=8，优于 30min 高效课）
        val rAll = CareerPlanner.decide(
            Input(CareerTarget.ALL_IN_ONE, allHiddenDoneTree, sampleCourses(), gold = 5000, goldReserve = 300, fatigueMin = 0)
        )
        val study = rAll.decision as CareerDecision.Study
        assertEquals(Stage.MASTER, study.stage)
        assertEquals(Attr.STRENGTH, study.targetAttr)
        assertEquals(101L, study.course.subEventType)
        assertEquals("master", rAll.snapshot.phase)
    }

    @Test
    fun masterAntiOverflowTieBreaksByDurationFeeGainAndChecksEffectiveGain() {
        val courses = listOf(
            course("短贵课", 1, Attr.STRENGTH, gain = 15, dur = 10, fee = 100),
            course("短平大课", 2, Attr.STRENGTH, gain = 15, dur = 10, fee = 50),
            course("短平小课", 3, Attr.STRENGTH, gain = 10, dur = 10, fee = 50),
            course("长超高率课", 4, Attr.STRENGTH, gain = 100, dur = 30, fee = 10),
        )
        // gap = 2500 - 2491 = 9，三门 10min 课均 >= 9，按 dur ASC, fee ASC, attrGain ASC 选 sub=3
        val r1 = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2491, i = 2500, c = 2500), courses, gold = 5000, goldReserve = 300, fatigueMin = 0)
        )
        assertEquals(3L, (r1.decision as CareerDecision.Study).course.subEventType)

        // 疲劳 500min (tf = 0.25) 下，10min 课有效增量仅 2.5~3.75 < gap=9，只有 30min 课有效增量 25 >= 9 → 选 sub=4
        val r2 = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2491, i = 2500, c = 2500), courses, gold = 5000, goldReserve = 300, fatigueMin = 500, studyBrake = "no10")
        )
        assertEquals(4L, (r2.decision as CareerDecision.Study).course.subEventType)
    }

    @Test
    fun masterAt2500HandlesNeedUnlockCompletedAndWaitingManualUnlock() {
        // 1) 可解锁 → NeedUnlock
        val rUnlock = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2500, i = 2600, c = 2550, masterUnlockable = true), sampleCourses(), gold = 100000, goldReserve = 300, fatigueMin = 0)
        )
        val need = rUnlock.decision as CareerDecision.NeedUnlock
        assertEquals(Stage.MASTER, need.stage)
        assertEquals("8_400", need.node.nodeKey)
        assertEquals("waiting_unlock", rUnlock.snapshot.phase)

        // 2) 已拥有 → Completed
        val rDone = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2500, i = 2600, c = 2550, masterOwned = true), sampleCourses(), gold = 100000, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(rDone.decision is CareerDecision.Completed)
        assertEquals("done", rDone.snapshot.phase)

        // 3) 既未拥有又未可解锁 → WaitingManualUnlock（绝不宣称完成，也不继续学习）
        val rWait = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2500, i = 2600, c = 2550, masterOwned = false, masterUnlockable = false), sampleCourses(), gold = 100000, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(rWait.decision is CareerDecision.WaitingManualUnlock)
        assertEquals("waiting_unlock", rWait.snapshot.phase)
    }

    @Test
    fun snapshotToJsonMatchesIpcContract() {
        val res = CareerPlanner.decide(
            Input(
                target = CareerTarget.ALL_IN_ONE,
                tree = sampleTree(s = 1280, i = 900, c = 650),
                courses = sampleCourses(),
                gold = 5000,
                goldReserve = 300,
                fatigueMin = 0,
                nowMs = 1700000000000L,
            )
        )
        val json = res.snapshot.toJson(
            CareerPlanner.UnlockSummary(enabled = true, scope = "all", todaySpent = 3000, todayCount = 1, pendingCount = 0, lastText = "已解锁", lastAt = 1700000000000L)
        )
        assertEquals(1700000000000L, json.getLong("at"))
        assertEquals("all_in_one", json.getString("target"))
        assertEquals("hidden", json.getString("phase"))
        assertEquals("力量", json.getString("active_attr"))
        assertEquals("武术家", json.getString("active_name"))
        assertEquals(3, json.getJSONArray("hidden").length())
        val masterObj = json.getJSONObject("master")
        assertNotNull(masterObj)
        assertEquals(2500L, masterObj.getLong("goal"))
        assertEquals(80000L, masterObj.getLong("price"))
        val unlockObj = json.getJSONObject("unlock")
        assertTrue(unlockObj.getBoolean("enabled"))
        assertEquals("all", unlockObj.getString("scope"))
        assertEquals(3000L, unlockObj.getLong("today_spent"))
        assertEquals(1, unlockObj.getInt("today_count"))
        assertFalse(masterObj.getBoolean("unlocked"))
    }
}

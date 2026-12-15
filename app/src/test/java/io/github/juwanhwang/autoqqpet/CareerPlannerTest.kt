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
        staminaCost: Int = 10,
        cleanCost: Int = 10,
    ): CourseInfo = CourseInfo(
        name = name,
        subEventType = sub,
        attr = attr,
        attrGain = gain,
        fee = fee,
        staminaCost = staminaCost,
        cleanCost = cleanCost,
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

        // 目录 attrGain 已由服务端按疲劳折算，不得二次乘 tierFactor：疲劳 500min 下 attrGain=10 仍能覆盖 gap=9，继续选最短 sub=3
        val r2 = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2491, i = 2500, c = 2500), courses, gold = 5000, goldReserve = 300, fatigueMin = 500, studyBrake = "no10")
        )
        assertEquals(3L, (r2.decision as CareerDecision.Study).course.subEventType)

        // 当服务端已将 10min 课折算为 3 (< gap=9)、仅 30min 课折后 25 >= 9 时，才切到 30min 课 sub=4
        val discountedCourses = listOf(
            course("折后短课A", 1, Attr.STRENGTH, gain = 4, dur = 10, fee = 100),
            course("折后短课B", 2, Attr.STRENGTH, gain = 4, dur = 10, fee = 50),
            course("折后短课C", 3, Attr.STRENGTH, gain = 3, dur = 10, fee = 50),
            course("折后长课", 4, Attr.STRENGTH, gain = 25, dur = 30, fee = 10),
        )
        val r3 = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2491, i = 2500, c = 2500), discountedCourses, gold = 5000, goldReserve = 300, fatigueMin = 500, studyBrake = "no10")
        )
        assertEquals(4L, (r3.decision as CareerDecision.Study).course.subEventType)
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

    @Test
    fun buildProgressSnapshotWorksWithoutCoursesAcrossTargets() {
        val tree = sampleTree(s = 1280, i = 2100, c = 900, h5Owned = true)
        val hiddenSnap = CareerPlanner.buildProgressSnapshot(tree, CareerTarget.HIDDEN, nowMs = 12345L)
        assertEquals(12345L, hiddenSnap.at)
        assertEquals("hidden", hiddenSnap.target)
        assertEquals("hidden", hiddenSnap.phase)
        assertEquals("智力", hiddenSnap.activeAttr)
        assertEquals("梦境旅人", hiddenSnap.activeName)
        assertEquals(3, hiddenSnap.hidden.size)
        assertTrue(hiddenSnap.hidden.first { it.type == 6 }.active)

        val masterSnap = CareerPlanner.buildProgressSnapshot(tree, CareerTarget.MASTER, nowMs = 12346L)
        assertEquals("master", masterSnap.target)
        assertEquals("master", masterSnap.phase)
        assertEquals("智力", masterSnap.activeAttr)
        assertEquals("万象宗师", masterSnap.activeName)
        assertEquals(2100L, masterSnap.master?.intel)

        val overridden = CareerPlanner.buildProgressSnapshot(tree, CareerTarget.MASTER, reasonOverride = "自定义预览原因", nowMs = 12347L)
        assertEquals("自定义预览原因", overridden.reason)
    }

    private fun masterTreeWithPoints(
        upgrade: String,
        stars: Int = 2,
        unlockable: Boolean = false,
        owned: Boolean = false,
    ): JobTree {
        val tree = sampleTree(2507, 19376, 5807, true, true, true, masterUnlockable = unlockable, masterOwned = owned)
        val beggar = node(8, 100, "小乞丐", owned = true).copy(
            curStars = stars, detail = CareerNodeDetail(upgradeText = upgrade),
        )
        val master = tree.masterNode()!!.copy(detail = CareerNodeDetail(
            conditionText = "[](mqqapi://markdown/html?tag=font&state=start&size=14)力量>? 智力>? 魅力>?",
            upgradeText = "获得该星级工分 0/3840",
        ))
        val unrelated = CareerColumn(1, nodes = listOf(node(1, 200, "素描画手", canUnlock = true, cost = 1000)))
        return tree.copy(columns = tree.columns.dropLast(1) + CareerColumn(8, nodes = listOf(beggar, master)) + unrelated)
    }

    @Test fun masterPreviewAndDecisionUseSameStarPointsAndNeverExposeConditions() {
        for (target in listOf(CareerTarget.MASTER, CareerTarget.ALL_IN_ONE)) {
            val tree = masterTreeWithPoints("获得该星级工分 3801 / ???")
            val input = Input(target, tree, emptyList(), 100000, 0, 0)
            val plan = CareerPlanner.decide(input)
            val preview = CareerPlanner.buildProgressSnapshot(tree, target)
            val wait = plan.decision as CareerDecision.WaitingManualUnlock
            assertEquals("work", preview.phase)
            assertEquals(preview.phase, plan.snapshot.phase)
            assertEquals(preview.reason, plan.snapshot.reason)
            assertEquals(4400, wait.work!!.goal)
            assertTrue(wait.reason.contains("预计还差 599"))
            assertTrue(preview.master!!.pointsText.contains("3801/4400"))
            assertTrue(preview.master.pointsText.contains("估算"))
            assertFalse(preview.toJson().toString().contains("mqqapi"))
            assertEquals(null, wait.prerequisiteNode)
            assertEquals(setOf(8L), CareerPlanner.workCareers(tree, target))
            assertEquals(emptySet<Long>(), CareerPlanner.workCareers(tree, CareerTarget.HIDDEN))
            assertTrue(CareerPlanner.decide(input.copy(gold = 400)).decision is CareerDecision.FallbackEarnGold)
        }
    }

    @Test fun explicitStarGoalOverridesEstimateAndMaskedGoalsOnlyApplyToTwoStars() {
        fun plan(text: String, stars: Int = 2) = CareerPlanner.decide(
            Input(CareerTarget.MASTER, masterTreeWithPoints(text, stars), emptyList(), 100000, 0, 0),
        ).decision as CareerDecision.WaitingManualUnlock
        val explicit = plan("获得该星级工分：3801 ／ 4600")
        assertEquals(4600, explicit.work!!.goal)
        assertFalse(explicit.work.estimated)
        assertTrue(explicit.reason.contains("还差 799"))
        assertEquals(480, plan("工分90/480", 1).work!!.goal)
        assertEquals(null, plan("工分90/???", 1).work)
        assertEquals(null, plan("工分90/???", 0).work)
        assertEquals(null, plan("工分4400/？？？").work)
        for (text in listOf("", "力量 3801/0", "工分3801/0", "工分3/??? 工分99/200", "工分1/4,400", "工分 3/9999999999999")) {
            val wait = plan(text)
            assertEquals(text, null, wait.work)
            assertEquals(null, wait.prerequisiteNode)
            assertFalse(wait.reason.contains("mqqapi"))
            assertFalse(wait.reason.contains("?"))
        }
    }

    @Test fun serverUnlockAndOwnershipOverrideStaleApprenticePoints() {
        val input = Input(CareerTarget.MASTER, masterTreeWithPoints("工分 1/???", unlockable = true), emptyList(), 100000, 0, 0)
        val ready = CareerPlanner.decide(input)
        assertTrue(ready.decision is CareerDecision.NeedUnlock)
        assertEquals("", ready.snapshot.master!!.pointsText)
        val owned = CareerPlanner.decide(input.copy(tree = masterTreeWithPoints("工分 1/???", owned = true)))
        assertTrue(owned.decision is CareerDecision.Completed)
        val missing = sampleTree(2507, 19376, 5807, true, true, true)
        val blocked = CareerPlanner.decide(input.copy(tree = missing))
        assertTrue(blocked.snapshot.reason.contains("小乞丐"))
        assertEquals("waiting_unlock", blocked.snapshot.phase)
        assertEquals(null, (blocked.decision as CareerDecision.WaitingManualUnlock).work)
        val unrelated = CareerColumn(1, nodes = listOf(node(1, 200, "素描画手", canUnlock = true)))
        val masked = missing.masterNode()!!.copy(detail = CareerNodeDetail(conditionText = "力量>? 智力>? 魅力>?"))
        val maskedTree = missing.copy(columns = missing.columns.dropLast(1) + CareerColumn(8, nodes = listOf(masked)) + unrelated)
        val wait = CareerPlanner.decide(input.copy(tree = maskedTree)).decision as CareerDecision.WaitingManualUnlock
        assertEquals(null, wait.prerequisiteNode)
        assertFalse(wait.reason.contains("?"))
    }

    @Test
    fun masterAt2500NotUnlockableWithLowGoldFallsBackToEarnGold() {
        val tree = sampleTree(s = 2500, i = 2600, c = 2550, masterOwned = false, masterUnlockable = false, masterCost = 80_000L)
        val res = CareerPlanner.decide(
            Input(CareerTarget.MASTER, tree, sampleCourses(), gold = 12_000, goldReserve = 300, fatigueMin = 0)
        )
        val earn = res.decision as CareerDecision.FallbackEarnGold
        assertEquals(Stage.MASTER, earn.stage)
        assertTrue(earn.reason.contains("还差 68300"))
        assertEquals("master", res.snapshot.phase)
    }

    @Test
    fun masterAt2500NotUnlockableWithEnoughGoldIdentifiesMissingHiddenAndUnlockablePrereq() {
        // 1) 三隐藏未拥有且均未可解锁 → 精确提示缺失隐藏职业并建议切「一条龙」
        val treeMissing = sampleTree(
            s = 2500, i = 2500, c = 2500,
            h5Owned = false, h6Owned = false, h7Owned = true,
            masterOwned = false, masterUnlockable = false, masterCost = 80_000L,
        )
        val rMissing = CareerPlanner.decide(
            Input(CareerTarget.MASTER, treeMissing, sampleCourses(), gold = 100_000, goldReserve = 300, fatigueMin = 0)
        )
        val wMissing = rMissing.decision as CareerDecision.WaitingManualUnlock
        assertEquals(null, wMissing.prerequisiteNode)
        assertTrue(wMissing.reason.contains("武术家"))
        assertTrue(wMissing.reason.contains("梦境旅人"))
        assertTrue(wMissing.reason.contains("一条龙"))

        // 2) 武术家可解锁 → 标出 prerequisiteNode=5_100
        val treePrereq = sampleTree(
            s = 2500, i = 2500, c = 2500,
            h5Owned = false, h5Unlockable = true, h6Owned = true, h7Owned = true,
            masterOwned = false, masterUnlockable = false, masterCost = 80_000L,
        )
        val rPrereq = CareerPlanner.decide(
            Input(CareerTarget.MASTER, treePrereq, sampleCourses(), gold = 100_000, goldReserve = 300, fatigueMin = 0)
        )
        val wPrereq = rPrereq.decision as CareerDecision.WaitingManualUnlock
        assertEquals("5_100", wPrereq.prerequisiteNode?.nodeKey)
        assertTrue(wPrereq.reason.contains("武术家"))
    }

    @Test
    fun allCoursesCanDoFalseDueToLowGoldReturnsFallbackEarnGoldInsteadOfRetryRead() {
        val blockedByGold = listOf(
            course("高阶力量课", 101, Attr.STRENGTH, gain = 40, dur = 30, fee = 500, canDo = false),
            course("高阶智力课", 201, Attr.INTEL, gain = 40, dur = 30, fee = 500, canDo = false),
        )
        val resMaster = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2400, i = 2100, c = 2500), blockedByGold, gold = 400, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue("学费不足致 canDo=false 时必须去赚钱而非 RetryRead", resMaster.decision is CareerDecision.FallbackEarnGold)

        val resHidden = CareerPlanner.decide(
            Input(CareerTarget.HIDDEN, sampleTree(s = 1200, i = 900, c = 800), blockedByGold, gold = 400, goldReserve = 300, fatigueMin = 0)
        )
        assertTrue(resHidden.decision is CareerDecision.FallbackEarnGold)
    }

    @Test
    fun allCoursesCanDoFalseDueToHighCareCostReturnsNeedPreCareInsteadOfRetryRead() {
        val highCostCourses = listOf(
            course("高耗力量课", 101, Attr.STRENGTH, gain = 45, dur = 30, fee = 100, canDo = false, staminaCost = 36, cleanCost = 20),
        )
        val res = CareerPlanner.decide(
            Input(
                target = CareerTarget.MASTER,
                tree = sampleTree(s = 2400, i = 2500, c = 2500),
                courses = highCostCourses,
                gold = 5000,
                goldReserve = 300,
                fatigueMin = 0,
                stamina = 32,
                clean = 32,
            )
        )
        val pre = res.decision as CareerDecision.NeedPreCare
        assertEquals(36, pre.needStamina)
        assertEquals(101L, pre.course.subEventType)

        // 若喂食被封禁则不再死循环返回 NeedPreCare
        val resBlocked = CareerPlanner.decide(
            Input(
                target = CareerTarget.MASTER,
                tree = sampleTree(s = 2400, i = 2500, c = 2500),
                courses = highCostCourses,
                gold = 5000,
                goldReserve = 300,
                fatigueMin = 0,
                stamina = 32,
                clean = 32,
                feedBlocked = true,
            )
        )
        assertTrue(resBlocked.decision is CareerDecision.RetryRead)
    }

    @Test
    fun masterFallsBackToOtherUnreachedAttributesWhenTopAttrHasNoAvailableCourses() {
        // 力量 2400 最高但目录无可用力量课，智力 2100 有课 → 自动回退学智力课而非 RetryRead
        val onlyIntel = listOf(
            course("智力课", 201, Attr.INTEL, gain = 30, dur = 20, fee = 80, canDo = true),
        )
        val res = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2400, i = 2100, c = 1800), onlyIntel, gold = 5000, goldReserve = 300, fatigueMin = 0)
        )
        val study = res.decision as CareerDecision.Study
        assertEquals(Attr.INTEL, study.targetAttr)
        assertEquals(201L, study.course.subEventType)
        assertEquals("智力", res.snapshot.activeAttr)
    }

    @Test
    fun masterPrioritizesStudyOverFallbackEarnGoldOrNeedPreCareAcrossUnreachedAttrs() {
        // 1) 力量 2400 仅有一门高学费课（会返 FallbackEarnGold），智力 2100 有可直接学的低费课 → 优先学智力课
        val mixedFee = listOf(
            course("贵力量课", 101, Attr.STRENGTH, gain = 40, dur = 30, fee = 2000, canDo = true),
            course("便宜智力课", 201, Attr.INTEL, gain = 20, dur = 20, fee = 50, canDo = true),
        )
        val rFee = CareerPlanner.decide(
            Input(CareerTarget.MASTER, sampleTree(s = 2400, i = 2100, c = 2500), mixedFee, gold = 500, goldReserve = 300, fatigueMin = 0)
        )
        val sFee = rFee.decision as CareerDecision.Study
        assertEquals(Attr.INTEL, sFee.targetAttr)
        assertEquals(201L, sFee.course.subEventType)
        assertEquals("智力", rFee.snapshot.activeAttr)

        // 2) 力量 2400 仅有一门高耗体力不可做课（会返 NeedPreCare），智力 2100 有可直接学的低耗课 → 优先学智力课
        val mixedCare = listOf(
            course("高耗力量课", 101, Attr.STRENGTH, gain = 45, dur = 30, fee = 100, canDo = false, staminaCost = 40, cleanCost = 10),
            course("低耗智力课", 202, Attr.INTEL, gain = 20, dur = 20, fee = 50, canDo = true, staminaCost = 10, cleanCost = 10),
        )
        val rCare = CareerPlanner.decide(
            Input(
                target = CareerTarget.MASTER,
                tree = sampleTree(s = 2400, i = 2100, c = 2500),
                courses = mixedCare,
                gold = 5000,
                goldReserve = 300,
                fatigueMin = 0,
                stamina = 32,
                clean = 80,
            )
        )
        val sCare = rCare.decision as CareerDecision.Study
        assertEquals(Attr.INTEL, sCare.targetAttr)
        assertEquals(202L, sCare.course.subEventType)
        assertEquals("智力", rCare.snapshot.activeAttr)
    }

    @Test
    fun hiddenAndAllInOneCanSwitchToAnotherStudyBeforeSpendingOnSupplies() {
        val tree = sampleTree(s = 1800, i = 900, c = 400)
        val courses = listOf(
            course("高耗力量课", 1, Attr.STRENGTH, gain = 50, dur = 30, staminaCost = 45, canDo = false),
            course("高价智力课", 2, Attr.INTEL, gain = 50, dur = 30, fee = 5_000),
            course("魅力课", 3, Attr.CHARM, gain = 10, dur = 15),
        )
        for (target in listOf(CareerTarget.HIDDEN, CareerTarget.ALL_IN_ONE)) {
            val input = Input(target, tree, courses, gold = 500, goldReserve = 300, fatigueMin = 0, stamina = 32)
            val plan = CareerPlanner.decide(input)
            assertEquals(3L, (plan.decision as CareerDecision.Study).course.subEventType)
            assertEquals(7, plan.snapshot.hidden.single { it.active }.type)
            val care = CareerPlanner.decide(input.copy(courses = courses.take(2)))
            assertTrue(care.decision is CareerDecision.NeedPreCare)
            val work = CareerPlanner.decide(input.copy(courses = courses.take(2), feedBlocked = true))
            assertTrue(work.decision is CareerDecision.FallbackEarnGold)
            assertEquals("梦境旅人", work.snapshot.activeName)
        }
    }

    @Test
    fun hiddenWorkOrPromotionDoesNotKeepStudyingAlreadyQualifiedAttribute() {
        val base = sampleTree(s = 1800, i = 900, c = 400, h6Owned = true, h7Owned = true)
        for (blocked in listOf(node(5).copy(canGoWork = true), node(5).copy(unlocked = true))) {
            val tree = base.copy(columns = base.columns.map { if (it.careerType == 5) it.copy(nodes = listOf(blocked)) else it })
            val input = Input(CareerTarget.HIDDEN, tree, sampleCourses(), 5000, 300, 0)
            val wait = CareerPlanner.decide(input)
            assertTrue(wait.decision is CareerDecision.WaitingManualUnlock)
            assertEquals("waiting_unlock", wait.snapshot.phase)
            assertEquals("waiting_unlock", CareerPlanner.buildProgressSnapshot(tree, CareerTarget.HIDDEN).phase)
            val alternate = tree.copy(columns = tree.columns.map { if (it.careerType == 6) it.copy(nodes = listOf(node(6))) else it })
            val changed = CareerPlanner.decide(input.copy(tree = alternate))
            assertEquals(Attr.INTEL, (changed.decision as CareerDecision.Study).targetAttr)
        }
    }

    @Test
    fun tiredPushPrefersShortCourseEvenWhenPreCareNeeded() {
        val courses = listOf(
            course("长课", 1, Attr.STRENGTH, 100, 30, staminaCost = 45, canDo = false),
            course("短课", 2, Attr.STRENGTH, 10, 10, staminaCost = 36, canDo = false),
        )
        val input = Input(CareerTarget.HIDDEN, sampleTree(h6Owned = true, h7Owned = true), courses,
            5000, 300, 720, hiddenPushTired = true, stamina = 32)
        val plan = CareerPlanner.decide(input)
        assertEquals(2L, (plan.decision as CareerDecision.NeedPreCare).course.subEventType)
        assertTrue(CareerPlanner.decide(input.copy(hiddenPushTired = false)).decision is CareerDecision.FallbackEarnGold)
    }

    @Test
    fun lockedExactCourseDoesNotHideRandomPreCareOrForceImpossibleCare() {
        val courses = listOf(
            course("不可选", 1, Attr.STRENGTH, 100, 30, canDo = false),
            course("高耗随机", 2, Attr.RANDOM, 10, 10, cleanCost = 36, canDo = false),
        )
        for (target in listOf(CareerTarget.HIDDEN, CareerTarget.MASTER)) {
            val tree = sampleTree(s = 1200, i = 2500, c = 2500, h6Owned = true, h7Owned = true)
            val input = Input(target, tree, courses, 5000, 300, 0, clean = 32)
            val plan = CareerPlanner.decide(input)
            assertEquals(2L, (plan.decision as CareerDecision.NeedPreCare).course.subEventType)
            val noSoap = CareerPlanner.decide(input.copy(bathBlocked = true, courses = listOf(courses[1].copy(canDo = true))))
            assertTrue(noSoap.decision is CareerDecision.RetryRead)
            assertTrue(noSoap.snapshot.reason.contains("补给"))
        }
    }

    @Test
    fun masterRecognizesUpperHiddenPrerequisiteAndSavesBeforeManualUnlock() {
        val base = sampleTree(2500, 2500, 2500, h5Owned = true, h6Owned = true, h7Owned = true, masterCost = 200)
        val higher = node(5, level = 300, name = "中级武术家", canUnlock = true, cost = 5000)
        val tree = base.copy(columns = base.columns.map { if (it.careerType == 5) it.copy(nodes = it.nodes + higher) else it })
        val input = Input(CareerTarget.MASTER, tree, emptyList(), 1000, 300, 0)
        val saving = CareerPlanner.decide(input)
        assertTrue(saving.decision is CareerDecision.FallbackEarnGold)
        assertTrue(saving.snapshot.reason.contains("中级武术家"))
        assertTrue(saving.snapshot.reason.contains("4300"))
        val funded = CareerPlanner.decide(input.copy(gold = 5300))
        assertEquals("5_300", (funded.decision as CareerDecision.WaitingManualUnlock).prerequisiteNode?.nodeKey)
    }
}

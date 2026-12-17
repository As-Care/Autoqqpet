package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CareerNodeDetail
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CareerEstimateTest {

    private fun makeNode(
        careerType: Int,
        level: Int,
        name: String,
        owned: Boolean = false,
        canUnlock: Boolean = false,
        condText: String = "",
    ) = CareerNode(
        careerType = careerType,
        careerName = name,
        name = name,
        level = level,
        unlocked = owned,
        promoted = owned,
        canUnlock = canUnlock,
        detail = CareerNodeDetail(conditionText = condText),
    )

    private val sampleCourses = listOf(
        // 45 分钟 +15 点 => 0.3333 点/分 => full(480m)=160, no10(600m)=200, push(636m)=212
        CourseInfo("格斗训练", 6101, Attr.STRENGTH, 15, 50, 10, 10, 45, canDo = true),
        CourseInfo("逻辑思维", 6102, Attr.INTEL, 15, 50, 10, 10, 45, canDo = true),
        CourseInfo("舞台表现", 6103, Attr.CHARM, 15, 50, 10, 10, 45, canDo = true),
    )

    @Test
    fun explicitAttrGoalParsesNumericDenominatorAndIgnoresUnknown() {
        assertEquals(750L, CareerPlanner.explicitAttrGoal("需要力量 120/750 才可解锁", Attr.STRENGTH))
        assertNull(CareerPlanner.explicitAttrGoal("需要力量 120/???", Attr.STRENGTH))
        assertNull(CareerPlanner.explicitAttrGoal("需要智力 120/750", Attr.STRENGTH))
    }

    @Test
    fun estimateDailyAttrGainRespectsBrakeAndPushTired() {
        assertEquals(160L, CareerPlanner.estimateDailyAttrGain(sampleCourses, Attr.STRENGTH, studyBrake = "full", pushTired = false))
        assertEquals(200L, CareerPlanner.estimateDailyAttrGain(sampleCourses, Attr.STRENGTH, studyBrake = "no10", pushTired = false))
        assertEquals(212L, CareerPlanner.estimateDailyAttrGain(sampleCourses, Attr.STRENGTH, studyBrake = "no10", pushTired = true))
    }

    @Test
    fun hiddenEstimateFirstHiddenUses36To2100AndSecondUsesOtherSumTimes2To6() {
        val h5 = makeNode(5, 100, "武术家")
        val h6 = makeNode(6, 100, "梦境旅人")

        // 第 1 个隐藏职业（已开 0 个）：36 ~ 2100，当前 500 -> 已入区间，上限差 1600，日均 +200 => 上限约 8 天
        val firstInRange = CareerPlanner.computeHiddenEstimate(
            node = h5,
            targetAttr = Attr.STRENGTH,
            attrs = Attributes(500, 100, 100),
            unlockedHiddenCount = 0,
            dailyGain = 200L,
        )
        assertEquals(36L, firstInRange.goalMin)
        assertEquals(2100L, firstInRange.goalMax)
        assertEquals(0L, firstInRange.needMin)
        assertEquals(1600L, firstInRange.needMax)
        assertEquals(8, firstInRange.etaDaysMax)
        assertTrue(firstInRange.needText.contains("已入区间"))
        assertTrue(firstInRange.etaText.contains("8 天"))

        // 第 2 个隐藏职业（已开 1 个）：(另两属性和) × 2~6
        // 力量 500 + 魅力 100 = 600 => 1200 ~ 3600，当前智力 200 => 差约 1000~3400，日均 +200 => 约 5~17 天
        val secondBelowMin = CareerPlanner.computeHiddenEstimate(
            node = h6,
            targetAttr = Attr.INTEL,
            attrs = Attributes(500, 200, 100),
            unlockedHiddenCount = 1,
            dailyGain = 200L,
        )
        assertEquals(1200L, secondBelowMin.goalMin)
        assertEquals(3600L, secondBelowMin.goalMax)
        assertEquals(1000L, secondBelowMin.needMin)
        assertEquals(3400L, secondBelowMin.needMax)
        assertEquals(5, secondBelowMin.etaDaysMin)
        assertEquals(17, secondBelowMin.etaDaysMax)
        assertEquals("差约 1000~3400", secondBelowMin.needText)
        assertEquals("约 5~17 天", secondBelowMin.etaText)
    }

    @Test
    fun lockedThirdHiddenNeverShowsAlreadyMetWhenServerConditionHasStaticSmallGoal() {
        // 真实用户反馈复现：习武小童(力量13668)与浅梦行者(智力4622)已解锁，
        // 冲第3隐藏偶像练习生(魅力2245)时，即使服务端 conditionText 带静态小分母（如 魅力 2245/2000 或 2245/100），
        // 也不得误显示「属性已达标」，必须按 (13668+4622)×2~6 = 36580~109740 估算缺口。
        val h7StaticPassed = makeNode(7, 100, "偶像练习生", owned = false, canUnlock = false, condText = "魅力 2245/2000")
        val est = CareerPlanner.computeHiddenEstimate(
            node = h7StaticPassed,
            targetAttr = Attr.CHARM,
            attrs = Attributes(13668, 4622, 2245),
            unlockedHiddenCount = 2,
            dailyGain = 200L,
        )
        assertEquals(36580L, est.goalMin)
        assertEquals(109740L, est.goalMax)
        assertEquals(34335L, est.needMin)
        assertEquals(107495L, est.needMax)
        assertEquals("差约 34335~107495", est.needText)
        assertTrue(!est.needText.contains("已达标"))
        assertTrue(!est.etaText.contains("已达标"))

        // 第 1 隐藏未解锁时，同样忽略已小于等于当前值的静态基础分母（如 力量 500/100）
        val h5StaticPassed = makeNode(5, 100, "习武小童", owned = false, canUnlock = false, condText = "力量 500/100")
        val estFirst = CareerPlanner.computeHiddenEstimate(
            node = h5StaticPassed,
            targetAttr = Attr.STRENGTH,
            attrs = Attributes(500, 100, 100),
            unlockedHiddenCount = 0,
            dailyGain = 200L,
        )
        assertEquals(36L, estFirst.goalMin)
        assertEquals(2100L, estFirst.goalMax)
        assertTrue(estFirst.needText.contains("已入区间"))
        assertTrue(!estFirst.needText.contains("已达标"))
    }

    @Test
    fun liveStateEnrichesMissingEtaFromPersistedCourseCatalog() {
        val tree = JobTree(
            attrs = Attributes(13668, 4622, 2245),
            columns = listOf(
                CareerColumn(careerType = 5, nodes = listOf(makeNode(5, 100, "习武小童", owned = true))),
                CareerColumn(careerType = 6, nodes = listOf(makeNode(6, 100, "浅梦行者", owned = true))),
                CareerColumn(careerType = 7, nodes = listOf(makeNode(7, 100, "偶像练习生", owned = false, condText = "魅力 2245/2000"))),
            ),
        )
        // 模拟 QQ 刚重启尚未跑 decideWithCatalog（courses 为空），快照里 dailyGain=0、etaText=""
        val snap = CareerPlanner.buildProgressSnapshot(tree, CareerPlanner.CareerTarget.HIDDEN, courses = emptyList())
        val parsed = FullSnapshot.parse(JSONObject().put("career", snap.toJson()).toString())!!.career!!
        val h7Raw = parsed.hidden.first { it.type == 7 }
        assertEquals(0L, h7Raw.dailyGain)
        assertEquals("差约 34335~107495", h7Raw.needText)

        // 用模块 App 持久化的课程目录兜底补算日均产能与预计天数
        val coursesRaw = io.github.juwanhwang.autoqqpet.pet.JobCatalog.encodeCourses(
            listOf(
                io.github.juwanhwang.autoqqpet.pet.JobCatalog.CourseTier(
                    subEventType = 6103, name = "舞台表现", duration = "45分钟", minutes = 45,
                    attrLabel = "魅力", attrGain = 15, fee = 50, stamina = 10, clean = 10, canDo = true,
                ),
            ),
        )
        val enriched = io.github.juwanhwang.autoqqpet.ui.data.LiveState.enrichCareerEta(parsed, coursesRaw, studyBrake = "no10", pushTired = false)!!
        val h7 = enriched.hidden.first { it.type == 7 }
        assertEquals(200L, h7.dailyGain)
        assertEquals("约 172~538 天", h7.etaText)
    }

    @Test
    fun masterProgressAndFullSnapshotRoundTripIncludeEtaFields() {
        val tree = JobTree(
            attrs = Attributes(2100, 2300, 2500), // 总缺口 400 + 200 + 0 = 600，日均 +200 => 约 3 天
            columns = listOf(
                CareerColumn(careerType = 5, nodes = listOf(makeNode(5, 100, "武术家", owned = true))),
                CareerColumn(careerType = 6, nodes = listOf(makeNode(6, 100, "梦境旅人", owned = false))),
                CareerColumn(careerType = 7, nodes = listOf(makeNode(7, 100, "大明星", owned = false))),
                CareerColumn(careerType = 8, nodes = listOf(makeNode(8, 400, "万象宗师", owned = false))),
            ),
        )
        val snap = CareerPlanner.buildProgressSnapshot(
            tree = tree,
            target = CareerPlanner.CareerTarget.ALL_IN_ONE,
            courses = sampleCourses,
            studyBrake = "no10",
            nowMs = 1_700_000_000_000L,
        )
        val master = snap.master!!
        assertEquals(600L, master.totalNeed)
        assertEquals(3, master.etaDays)
        assertTrue(master.etaText.contains("600"))
        assertTrue(master.etaText.contains("3 天"))

        // 验证 FullSnapshot JSON 解析完整透传
        val root = JSONObject().put("career", snap.toJson()).toString()
        val parsed = FullSnapshot.parse(root)!!
        val parsedCareer = parsed.career!!
        val parsedMaster = parsedCareer.master!!
        assertEquals(600L, parsedMaster.totalNeed)
        assertEquals(3, parsedMaster.etaDays)
        assertEquals(master.etaText, parsedMaster.etaText)
        val parsedH6 = parsedCareer.hidden.first { it.type == 6 }
        assertTrue(parsedH6.needText.isNotEmpty())
        assertEquals(200L, parsedH6.dailyGain)
    }

    @Test
    fun fatiguedCourseCatalogDoesNotCollapseDailyGainOrInflateEtaDays() {
        val fullCourses = listOf(
            // 45 分钟 +50 魅力 => 满额 1.111/分 => pushTired(636m) 日均 +707
            CourseInfo("舞台表现", 6103, Attr.CHARM, 50, 100, 15, 10, 45, canDo = true),
        )
        val halfFatigued = listOf(
            CourseInfo("舞台表现", 6103, Attr.CHARM, 25, 100, 15, 10, 45, canDo = true),
        )
        val tenthFatigued = listOf(
            // 一折疲劳期服务端直接折成 +6（此前算出 6/45*636 = +85，天数放大 8 倍）
            CourseInfo("舞台表现", 6103, Attr.CHARM, 6, 100, 15, 10, 45, canDo = true),
        )

        // 1) 白天满额先记录过，晚上进入五折/一折期时保留精确满额 +50，不被 +25 / +6 覆盖
        val view = io.github.juwanhwang.autoqqpet.optimizer.RunnerView()
        view.noteCourses(fullCourses, stage = 3L, fatigueMin = 120)
        view.noteCourses(halfFatigued, stage = 3L, fatigueMin = 540)
        view.noteCourses(tenthFatigued, stage = 3L, fatigueMin = 760)
        assertEquals(50, view.cachedCourses.first().attrGain)
        val dailyGain = CareerPlanner.estimateDailyAttrGain(view.cachedCourses, Attr.CHARM, studyBrake = "no10", pushTired = true)
        assertEquals(707L, dailyGain)

        // 复现用户截图属性（力量 7147、智力 21603、魅力 17069，差 40431~155431）：应为约 58~220 天，绝不是 476~1829 天
        val h7 = makeNode(7, 100, "偶像练习生", owned = false)
        val est = CareerPlanner.computeHiddenEstimate(h7, Attr.CHARM, Attributes(7147, 21603, 17069), unlockedHiddenCount = 2, dailyGain = dailyGain)
        assertEquals(40431L, est.needMin)
        assertEquals(155431L, est.needMax)
        assertEquals(58, est.etaDaysMin)
        assertEquals(220, est.etaDaysMax)
        assertEquals("约 58~220 天", est.etaText)

        // 2) 进程在一折期重启：未见过白天内存缓存，但今日首读 pay_first 保留了白天 50/45m => 6666/h×100，精确还原 50
        val restartedView = io.github.juwanhwang.autoqqpet.optimizer.RunnerView()
        val firstPerHourX100 = 50 * 60 * 100 / 45
        restartedView.noteCourses(tenthFatigued, stage = 3L, fatigueMin = 760) { k -> if (k == "s6103") firstPerHourX100 else 0 }
        assertEquals(50, restartedView.cachedCourses.first().attrGain)

        // 3) 当日首次启动即已在一折期（连首读本身也是折后的 +6）：按一折档位 ×10 兜底还原为 +60，绝不输出 +85
        val freshNightView = io.github.juwanhwang.autoqqpet.optimizer.RunnerView()
        freshNightView.noteCourses(tenthFatigued, stage = 3L, fatigueMin = 760) { 6 * 60 * 100 / 45 }
        assertEquals(60, freshNightView.cachedCourses.first().attrGain)

        // 4) 升学切换阶段时清掉旧阶段缓存，以新阶段课程为准
        view.noteCourses(listOf(CourseInfo("高阶表演", 6109, Attr.CHARM, 40, 120, 15, 10, 45, canDo = true)), stage = 4L, fatigueMin = 60)
        assertEquals(40, view.cachedCourses.first().attrGain)
        assertEquals(4L, view.cachedCourseStage)

        // 5) 持久化课程目录合并：同阶段保留白天满额 +50，升学换阶段则替换
        val oldTier = listOf(
            io.github.juwanhwang.autoqqpet.pet.JobCatalog.CourseTier(6103, "舞台表现", "45分钟", 45, "魅力", 50, 100, 15, 10, true, stage = 3L),
        )
        val nightTier = listOf(
            io.github.juwanhwang.autoqqpet.pet.JobCatalog.CourseTier(6103, "舞台表现", "45分钟", 45, "魅力", 6, 100, 15, 10, true, stage = 3L),
        )
        val mergedSameStage = io.github.juwanhwang.autoqqpet.pet.JobCatalog.mergeCourseTiersKeepingPeak(oldTier, nightTier)
        assertEquals(50, mergedSameStage.first().attrGain)
        val nextStageTier = listOf(
            io.github.juwanhwang.autoqqpet.pet.JobCatalog.CourseTier(6109, "高阶表演", "45分钟", 45, "魅力", 40, 120, 15, 10, true, stage = 4L),
        )
        val mergedNewStage = io.github.juwanhwang.autoqqpet.pet.JobCatalog.mergeCourseTiersKeepingPeak(oldTier, nextStageTier)
        assertEquals(40, mergedNewStage.first().attrGain)
    }
}

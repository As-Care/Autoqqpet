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
}

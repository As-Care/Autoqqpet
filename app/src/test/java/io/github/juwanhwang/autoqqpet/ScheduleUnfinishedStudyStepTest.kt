package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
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
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.Rule
import io.github.juwanhwang.autoqqpet.pet.RuleThen
import io.github.juwanhwang.autoqqpet.pet.RuleWhen
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.pet.V2701CostItem
import io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade
import io.github.juwanhwang.autoqqpet.pet.V2701RewardItem
import io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer
import io.github.juwanhwang.autoqqpet.pet.Wrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId

/**
 * 方案 A「排班新增补修未结课步骤（StepKind.STUDY_UNFINISHED）」回归单测：
 *  1. 编解码、台账标签、内置「学满 12 小时后补修未结课」模板往返无损；
 *  2. 规划器在 8h 疲劳时继续完成第 1 步满 12h，满 12h 后切入第 2 步跨学园补修，
 *     支持学费不够/无课规则与 Wrap.STOP 收尾；
 *  3. AutoRunner 端到端验证：即使同时开启全局「疲劳后补修未结课」，有显式补修步骤的自定义排班
 *     在第 8 小时也不会被抢跑，满 12 小时后自动跨学园扫出低学园未结课课程并遵守属性过滤。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScheduleUnfinishedStudyStepTest {

    private lateinit var ctx: Context
    private lateinit var daily: DailyStore

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        daily = DailyStore(ctx)
    }

    private fun pb(block: PbBuilder.() -> Unit): ByteArray = PbBuilder().apply(block).build()

    private class PbBuilder {
        private val out = ByteArrayOutputStream()
        private fun varint(v: Long) {
            var x = v
            while (x and 0x7FL.inv() != 0L) {
                out.write(((x and 0x7FL) or 0x80L).toInt())
                x = x ushr 7
            }
            out.write((x and 0x7FL).toInt())
        }
        fun num(field: Int, value: Long) { varint((field.toLong() shl 3) or 0L); varint(value) }
        fun str(field: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            varint((field.toLong() shl 3) or 2L); varint(bytes.size.toLong()); out.write(bytes)
        }
        fun msg(field: Int, block: PbBuilder.() -> Unit) {
            val bytes = PbBuilder().apply(block).build()
            varint((field.toLong() shl 3) or 2L); varint(bytes.size.toLong()); out.write(bytes)
        }
        fun build(): ByteArray = out.toByteArray()
    }

    private data class StudyOfferFixture(
        val eventId: String,
        val name: String,
        val attrTag: Int = 2, // 1=智力, 2=力量, 3=魅力
        val attrCode: String = when (attrTag) { 1 -> "intelligence"; 3 -> "charm"; else -> "strength" },
        val attrName: String = when (attrTag) { 1 -> "智力"; 3 -> "魅力"; else -> "力量" },
        val durationSec: Long = 1800L,
        val goldCost: Long = 30L,
        val completedCount: Int = 0,
        val totalCount: Int = 2,
        val completed: Boolean = false,
        val locked: Boolean = false,
    )

    private fun studyCatalogPb(
        stage: Int,
        grade: Int,
        schoolName: String,
        grades: List<Triple<Int, String, Boolean>>,
        offers: List<StudyOfferFixture>,
    ): ByteArray = pb {
        msg(1) {
            str(1, schoolName)
            for ((g, gn, locked) in grades) {
                msg(2) {
                    str(1, gn)
                    num(2, if (locked) 1L else 0L)
                    num(6, g.toLong())
                }
            }
            msg(3) {
                str(1, "${grade}年级")
                num(2, if (grades.firstOrNull { it.first == grade }?.third == true) 1L else 0L)
                num(6, grade.toLong())
            }
            num(6, stage.toLong())
        }
        for (o in offers) {
            msg(10) {
                str(1, o.name)
                str(3, o.eventId)
                num(4, if (o.locked) 1L else 0L)
                num(5, o.attrTag.toLong())
                msg(10) {
                    str(13, "${o.durationSec / 60}分钟")
                    msg(11) {
                        msg(2) { str(1, "金币"); num(3, o.goldCost) }
                        msg(2) { str(1, "体力"); num(3, 10) }
                        msg(2) { str(1, "清洁"); num(3, 4) }
                    }
                    msg(12) {
                        msg(2) { str(1, o.attrCode); str(2, o.attrName); num(4, 15) }
                        msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 20) }
                    }
                    msg(14) {
                        num(1, if (o.completed) o.totalCount.toLong() else o.completedCount.toLong())
                        num(2, o.totalCount.toLong())
                        num(4, if (o.completed) 1L else 0L)
                    }
                    msg(30) {
                        num(22, if (!o.locked) 1L else 0L)
                        str(24, if (o.locked) "未解锁" else if (o.completed) "进阶学习" else "去学习")
                    }
                }
            }
        }
    }

    private fun mockService(
        uin: String,
        petId: String,
        onCustom: (String, ByteArray) -> ByteArray,
    ): QQPetService {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = uin
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, uin); str(8, petId) } }, null)
                Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0); num(30, 4) }; msg(101) { num(1, 4) } }, null)
                else -> cb.onResult(0, onCustom(name, body), null)
            }
        }
        return QQPetService(QQPetBridge(loader)).also { it.ensurePetId() }
    }

    private fun noopScheduler() = object : Scheduler {
        override fun scheduleAt(wallMillis: Long, tag: String) = Unit
        override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        override fun cancel() = Unit
    }

    private fun todayMs(offsetSec: Long): Long =
        LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() + offsetSec * 1000L

    @Test
    fun templateAndCodecSupportStudyUnfinishedStepLosslessly() {
        assertEquals("study", StepKind.STUDY_UNFINISHED.ledgerTag)
        val step = Step("u1", StepKind.STUDY_UNFINISHED, attr = "力量", goal = GoalType.COUNT, n = 4)
        assertTrue(step.isStudyLike)
        assertTrue(step.summary().contains("补修未结课"))
        assertTrue(step.summary().contains("力量"))

        val tpl = Schedule.templateSpecs().firstOrNull { it.name == "学满 12 小时后补修未结课" }
        assertNotNull("应内置「学满 12 小时后补修未结课」模板", tpl)
        val sch = tpl!!.schedule
        assertEquals(Wrap.STOP, sch.wrap)
        assertEquals(2, sch.steps.size)
        assertEquals(StepKind.STUDY, sch.steps[0].kind)
        assertEquals(GoalType.MINUTES, sch.steps[0].goal)
        assertEquals(720, sch.steps[0].n)
        assertEquals(StepKind.STUDY_UNFINISHED, sch.steps[1].kind)
        assertEquals(GoalType.FOREVER, sch.steps[1].goal)
        assertEquals(sch, Schedule.parse(Schedule.encode(sch)))
    }

    @Test
    fun schedulePlannerRunsFull12HoursThenSwitchesToUnfinishedAndHandlesRules() {
        val step1 = Step("s1", StepKind.STUDY, attr = "力量", goal = GoalType.MINUTES, n = 720)
        val step2 = Step("s2", StepKind.STUDY_UNFINISHED, attr = "", goal = GoalType.FOREVER, n = 0)
        val sch = Schedule(wrap = Wrap.STOP, steps = listOf(step1, step2))

        val dp = DayPlanner(targetAttr = Attr.STRENGTH, goldReserve = 300)
        val sp = SchedulePlanner(dp)
        val topDoneOffer = V2701StudyOffer(
            eventId = "adv-g1-done", name = "高阶力学", attrTagIds = listOf(2),
            durationSec = 3600L, costs = listOf(V2701CostItem("金币", 100L)),
            rewards = listOf(V2701RewardItem("strength", "力量", 40L)),
            completedLessons = 3, totalLessons = 3, isCompleted = true, canDo = true, buttonText = "进阶学习",
        )
        val lowUnfinishedOffer = V2701StudyOffer(
            eventId = "mid-g1-sketch", name = "中级素描", attrTagIds = listOf(1),
            durationSec = 1800L, costs = listOf(V2701CostItem("金币", 50L)),
            rewards = listOf(V2701RewardItem("intelligence", "智力", 20L)),
            completedLessons = 1, totalLessons = 2, isCompleted = false, canDo = true, buttonText = "去学习",
        )
        val workJob = JobInfo("打工兜底", 1, 6401L, 300, true, 50, 10, 4, 45, 2700L, 50, true)
        val snapFatigued = Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 480,
            courses = listOf(topDoneOffer.toCourseInfo()),
            jobs = listOf(workJob),
            biscuits = 10, soap = 10,
            studyWorkTired = true,
            v2701StudyOffers = mapOf(
                topDoneOffer.eventId to topDoneOffer,
                lowUnfinishedOffer.eventId to lowUnfinishedOffer,
            ),
        )

        // 1. 学到 8 小时（480/720）且已判疲劳：仍留在第 1 步继续学满 12 小时
        var resolverCalled = 0
        val at8h = sp.decide(
            sch, 0,
            progressOf = { st -> if (st.id == "s1") 8 to 480 else 0 to 0 },
            s = snapFatigued,
            resolveUnfinishedStudy = { _, _ -> resolverCalled++; SchedulePlanner.UnfinishedResolve.Blocked() },
        )
        assertEquals(0, at8h.cursor)
        assertEquals(step1, at8h.step)
        assertEquals("高阶力学", at8h.decision.detail)
        assertEquals("第 1 步未满 12 小时前不得触发补修扫描", 0, resolverCalled)

        // 2. 学满 12 小时（720/720）且疲劳：进入第 2 步补修未结课（即使有 PAY_TIRED 规则也不拦补修）
        val schWithTiredRule = sch.copy(rules = listOf(Rule("r1", RuleWhen.PAY_TIRED, then = RuleThen.PAUSE)))
        val at12h = sp.decide(
            schWithTiredRule, 0,
            progressOf = { st -> if (st.id == "s1") 12 to 720 else 0 to 0 },
            s = snapFatigued.copy(fatigueMin = 720),
        )
        assertEquals(1, at12h.cursor)
        assertEquals(step2, at12h.step)
        assertEquals(Kind.STUDY, at12h.decision.kind)
        assertEquals("中级素描", at12h.decision.detail)
        assertEquals("mid-g1-sketch", at12h.decision.v2701EventId)

        // 3. 全部未结课都补完后（Blocked NOT_DOABLE）：Wrap.STOP 干净结束本轮
        val cleared = sp.decide(
            sch, 1,
            progressOf = { st -> if (st.id == "s1") 12 to 720 else 3 to 90 },
            s = snapFatigued,
            resolveUnfinishedStudy = { _, _ -> SchedulePlanner.UnfinishedResolve.Blocked(BlockReason.NOT_DOABLE) },
        )
        assertTrue(cleared.finishedRound)
        assertEquals(Kind.IDLE, cleared.decision.kind)

        // 4. 补修因学费不足受阻（Blocked NO_MONEY）：触发 STUDY_FEE_UNAFFORDABLE -> 去打工
        val schFeeRule = sch.copy(rules = listOf(Rule("r_fee", RuleWhen.STUDY_FEE_UNAFFORDABLE, then = RuleThen.WORK)))
        val noMoney = sp.decide(
            schFeeRule, 1,
            progressOf = { st -> if (st.id == "s1") 12 to 720 else 0 to 0 },
            s = snapFatigued,
            resolveUnfinishedStudy = { _, _ -> SchedulePlanner.UnfinishedResolve.Blocked(BlockReason.NO_MONEY) },
        )
        assertEquals(Kind.WORK, noMoney.decision.kind)
        assertEquals("打工兜底", noMoney.decision.detail)
        assertTrue(noMoney.redirected)
    }

    @Test
    fun autoRunnerDoesNotHijackAt8HoursAndCrossSchoolScansAfter12Hours() {
        val step1 = Step("st_12h", StepKind.STUDY, attr = "力量", goal = GoalType.MINUTES, n = 720)
        val step2 = Step("st_fix", StepKind.STUDY_UNFINISHED, attr = "", goal = GoalType.FOREVER, n = 0)
        val sch = Schedule(wrap = Wrap.STOP, steps = listOf(step1, step2))

        val catalogRequests = mutableListOf<Pair<Int, Int>>()
        val svc = mockService("20001", "pet_sched") { name, body ->
            if (name == Commands.STUDY_V2701_CATALOG.name) {
                val req = ProtoBuf.parseMessage(body)
                val stage = ProtoBuf.firstVarint(req, 11, 0L).toInt()
                val grade = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                catalogRequests += stage to grade
                return@mockService when (stage) {
                    2 -> studyCatalogPb(
                        stage = 2,
                        grade = if (grade > 0) grade else 1,
                        schoolName = "中级学园",
                        grades = listOf(Triple(1, "1年级", false)),
                        offers = listOf(
                            StudyOfferFixture("mid-g1-intel", "中级推理", attrTag = 1, completedCount = 1, totalCount = 2, completed = false),
                        ),
                    )
                    1 -> studyCatalogPb(
                        stage = 1,
                        grade = if (grade > 0) grade else 1,
                        schoolName = "初级学园",
                        grades = listOf(Triple(1, "1年级", false)),
                        offers = listOf(
                            StudyOfferFixture("pri-g1-str", "初级举重", attrTag = 2, completedCount = 1, totalCount = 2, completed = false),
                        ),
                    )
                    else -> ByteArray(0)
                }
            }
            ByteArray(0)
        }

        val topDoneOffer = V2701StudyOffer(
            eventId = "adv-g1-done", name = "高阶搏击", attrTagIds = listOf(2),
            durationSec = 3600L, costs = listOf(V2701CostItem("金币", 80L)),
            rewards = listOf(V2701RewardItem("strength", "力量", 40L)),
            completedLessons = 3, totalLessons = 3, isCompleted = true, canDo = true, buttonText = "进阶学习",
        )
        val topCatalog = V2701StudyCatalog(
            stage = 3,
            schoolName = "高级学园",
            currentGrade = V2701SchoolGrade(grade = 1, name = "1年级", locked = false),
            grades = listOf(V2701SchoolGrade(grade = 1, name = "1年级", locked = false)),
            offers = listOf(topDoneOffer),
        )

        // 即使同时开着全局「疲劳后动作 = 补修未结课」，排班显式编排了补修步也不得在第 8 小时抢跑！
        val runner = AutoRunner(
            service = svc,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = noopScheduler(),
            config = RunnerConfig(
                scheduleMode = true,
                scheduleJson = Schedule.encode(sch),
                fatigueAction = RunnerConfig.FATIGUE_ACTION_STUDY_UNFINISHED,
            ),
            log = {},
            alerts = Alerts(),
            view = RunnerView().apply { v2701Enabled = true },
        )

        // 给第 1 步先记 8 小时（8 × 60m = 480m）
        repeat(8) { idx ->
            assertTrue(daily.noteSettledUncounted("6100_10_p1_$idx", "study", todayMs(1000L + idx * 3600L), 3600L, stepId = "st_12h"))
        }
        val snap8h = Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 480,
            courses = listOf(topDoneOffer.toCourseInfo()),
            jobs = emptyList(), biscuits = 10, soap = 10,
            studyWorkTired = true,
            v2701StudyCatalog = topCatalog,
            v2701StudyOffers = mapOf(topDoneOffer.eventId to topDoneOffer),
        )

        assertNull("自定义排班含补修步骤时，8h 疲劳后动作不得抢跑打断第 1 步", runner.tryRunFatiguePostAction(snap8h, minuteOfDayOverride = 900))
        val (d8, stepAt8) = runner.decideForTest(snap8h, minuteOfDayOverride = 900)
        assertEquals(step1, stepAt8)
        assertEquals("高阶搏击", d8.detail)
        assertTrue("前 12 小时内不应提前发起跨学园补修发包", catalogRequests.isEmpty())

        // 再补 4 小时达到 12 小时（720/720m）→ 自动进入第 2 步并跨学园扫出中级学园 1 年级的「中级推理」
        repeat(4) { idx ->
            assertTrue(daily.noteSettledUncounted("6100_10_p2_$idx", "study", todayMs(40_000L + idx * 3600L), 3600L, stepId = "st_12h"))
        }
        val snap12h = snap8h.copy(fatigueMin = 720)
        val (d12, stepAt12) = runner.decideForTest(snap12h, minuteOfDayOverride = 1200)
        assertEquals(step2, stepAt12)
        assertEquals(Kind.STUDY, d12.kind)
        assertEquals("中级推理", d12.detail)
        assertEquals("mid-g1-intel", d12.v2701EventId)
        assertEquals(2, d12.schoolStage)
        assertEquals(1, d12.schoolGrade)
        assertNotNull(d12.preResolvedV2701Study)

        // 若第 2 步指定只补「力量」属性：应跳过中级学园的智力课「中级推理」，继续下钻找到初级学园的「初级举重」
        val strOnlySch = Schedule(
            wrap = Wrap.STOP,
            steps = listOf(step1, step2.copy(attr = "力量")),
        )
        val runnerStr = AutoRunner(
            service = svc,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = noopScheduler(),
            config = RunnerConfig(
                scheduleMode = true,
                scheduleJson = Schedule.encode(strOnlySch),
            ),
            log = {},
            alerts = Alerts(),
            view = RunnerView().apply { v2701Enabled = true },
        )
        val (dStr, _) = runnerStr.decideForTest(snap12h, minuteOfDayOverride = 1200)
        assertEquals(Kind.STUDY, dStr.kind)
        assertEquals("初级举重", dStr.detail)
        assertEquals("pri-g1-str", dStr.v2701EventId)
        assertEquals(1, dStr.schoolStage)
        assertEquals(1, dStr.schoolGrade)
    }
}

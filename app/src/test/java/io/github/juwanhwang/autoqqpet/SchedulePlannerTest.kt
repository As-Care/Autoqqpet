package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.BlockReason
import io.github.juwanhwang.autoqqpet.optimizer.DayPlanner
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.SchedulePlanner
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.pet.AdventureInfo
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.Rule
import io.github.juwanhwang.autoqqpet.pet.RuleThen
import io.github.juwanhwang.autoqqpet.pet.RuleWhen
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.pet.Wrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulePlannerTest {

    private val course = CourseInfo("短课", 11, Attr.STRENGTH, 30, 100, 0, 0, 30, 1800, true)
    private val job = JobInfo("占卜", 3, 21, 0, false, 14, 0, 0, 45, 2700, 14, true)
    private val walk = AdventureInfo("附近走走", 0, 0, false, Attr.NONE, 0, 0, 0, 0, 1, 45, true)
    private fun snap(gold: Int = 2000) = Snapshot(gold, 80, 80, 0, listOf(course), listOf(job), 10, 10, adventures = listOf(walk))

    /** 学工满 8 小时（整体疲劳）且全部学工档都被判降效的快照：自动模式下这时只剩冒险。 */
    private fun snapFatigued() = Snapshot(
        2000, 80, 80, 480, listOf(course), listOf(job), 10, 10,
        adventures = listOf(walk), studyWorkTired = true, penalizedSubs = setOf(11L, 21L),
    )
    private val planner = SchedulePlanner(DayPlanner(Attr.STRENGTH, goldReserve = 300))

    private val sch = Schedule(
        wrap = Wrap.LOOP,
        steps = listOf(Step("a", StepKind.WORK, goal = GoalType.COUNT, n = 2), Step("b", StepKind.STUDY, goal = GoalType.COUNT, n = 1)),
    )

    @Test fun firstUnfinishedStepRuns() {
        val r = planner.decide(sch, 0, { 0 to 0 }, snap())
        assertEquals(Kind.WORK, r.decision.kind)
        assertEquals(0, r.cursor)
    }

    @Test fun completedStepAdvances() {
        val r = planner.decide(sch, 0, { st -> if (st.id == "a") 2 to 90 else 0 to 0 }, snap())
        assertEquals(Kind.STUDY, r.decision.kind)
        assertEquals(1, r.cursor)
    }

    @Test fun loopWrapsToFirstStep() {
        val r = planner.decide(sch, 1, { 5 to 500 }, snap())
        assertTrue(r.wrapped)
        assertEquals(0, r.cursor)
    }

    @Test fun wrapReportsIncompleteStepsForCarryOver() {
        // a 已做完、b 差一次没达标且当前做不了（目录里没课）：换轮时只有 b 要把进度带进新一轮，
        // a 必须留在旧轮作废——不然带错了，做完的步永远做不完、没做完的步又被清零（2026-10-29 群友实报）
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(
                Step("a", StepKind.WORK, goal = GoalType.COUNT, n = 2),
                Step("b", StepKind.STUDY, goal = GoalType.COUNT, n = 2),
            ),
        )
        val noCourses = Snapshot(2000, 80, 80, 0, emptyList(), listOf(job), 10, 10, adventures = listOf(walk))
        val r = planner.decide(s, 0, { st -> if (st.id == "a") 2 to 90 else 1 to 30 }, noCourses)
        assertTrue(r.wrapped)
        assertEquals(setOf("b"), r.incompleteOnWrap)
    }

    @Test fun wrapWithAllStepsCompleteCarriesNothing() {
        val r = planner.decide(sch, 1, { 5 to 500 }, snap())
        assertTrue(r.wrapped)
        assertTrue(r.incompleteOnWrap.isEmpty())
    }

    @Test fun stopFinishesRound() {
        val r = planner.decide(sch.copy(wrap = Wrap.STOP), 1, { 5 to 500 }, snap())
        assertTrue(r.finishedRound)
        assertEquals(Kind.IDLE, r.decision.kind)
    }

    @Test fun feeRuleRedirectsAndReportsNoMoney() {
        val s = Schedule(
            steps = listOf(Step("b", StepKind.STUDY, n = 1)),
            rules = listOf(Rule("r", RuleWhen.STUDY_FEE_UNAFFORDABLE, then = RuleThen.ADVENTURE)),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap(gold = 350))
        assertEquals(Kind.ADVENTURE, r.decision.kind)
        assertEquals(BlockReason.NO_MONEY, r.blocked)
    }

    // ---------- 排班按用户设定走：疲劳/降效不得越级拦步（公开仓 issue #6 / #5，2026-10-16 定） ----------

    @Test fun foreverStudyStepSurvivesFullFatigue() {
        // #6 现场：单步排班「学习 · 无限循环」，满 8 小时后旧版报 NOT_DOABLE 空转一整天
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(Step("a", StepKind.STUDY, goal = GoalType.FOREVER)),
        )
        val r = planner.decide(s, 0, { 5 to 225 }, snapFatigued())
        assertEquals(Kind.STUDY, r.decision.kind)
        assertEquals(BlockReason.NONE, r.blocked)
        assertEquals(0, r.cursor)
    }

    @Test fun countedStudyStepFinishesBeforeAdventureAfterFatigue() {
        // #5 追评现场：先学 16 次再冒险，学到第 10 次遇疲劳——剩下的 6 次必须先做完
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(
                Step("a", StepKind.STUDY, goal = GoalType.COUNT, n = 16),
                Step("b", StepKind.ADVENTURE, goal = GoalType.COUNT, n = 1),
            ),
        )
        val at10 = planner.decide(s, 0, { st -> if (st.id == "a") 10 to 450 else 0 to 0 }, snapFatigued())
        assertEquals(Kind.STUDY, at10.decision.kind)
        assertEquals(0, at10.cursor)
        // 第 16 次做完，才轮到下一步冒险
        val at16 = planner.decide(s, 0, { st -> if (st.id == "a") 16 to 720 else 0 to 0 }, snapFatigued())
        assertEquals(Kind.ADVENTURE, at16.decision.kind)
        assertEquals(1, at16.cursor)
    }

    @Test fun workStepSurvivesFullFatigue() {
        val s = Schedule(steps = listOf(Step("a", StepKind.WORK, goal = GoalType.COUNT, n = 2)))
        val r = planner.decide(s, 0, { 0 to 0 }, snapFatigued())
        assertEquals(Kind.WORK, r.decision.kind)
        assertEquals(BlockReason.NONE, r.blocked)
    }

    @Test fun zeroRatePinnedCourseStillRuns() {
        // 疲劳后目录读数变低、rate 算出来 ≤ 0：自动模式会放弃，用户钉死的课照上
        val zero = CourseInfo("零收益课", 12, Attr.INTEL, 0, 100, 10, 0, 30, 1800, true)
        val s = Schedule(steps = listOf(Step("a", StepKind.STUDY, sub = 12, goal = GoalType.FOREVER)))
        val snap = Snapshot(
            2000, 80, 80, 480, listOf(zero), emptyList(), 10, 10,
            adventures = listOf(walk), studyWorkTired = true, penalizedSubs = setOf(12L),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap)
        assertEquals(Kind.STUDY, r.decision.kind)
        assertEquals("零收益课", r.decision.detail)
    }

    @Test fun payTiredRuleStillRedirectsToAdventure() {
        // 疲劳要介入排班，只能经用户自己写的 PAY_TIRED 规则——写了就照规则办
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(
                Step("a", StepKind.STUDY, goal = GoalType.COUNT, n = 16),
                Step("b", StepKind.ADVENTURE, goal = GoalType.COUNT, n = 1),
            ),
            rules = listOf(Rule("r", RuleWhen.PAY_TIRED, then = RuleThen.ADVENTURE)),
        )
        val r = planner.decide(s, 0, { st -> if (st.id == "a") 10 to 450 else 0 to 0 }, snapFatigued())
        assertEquals(Kind.ADVENTURE, r.decision.kind)
        assertEquals(BlockReason.PAY_TIRED, r.blocked)
    }

    @Test fun payTiredRulePauseStops() {
        val s = Schedule(
            steps = listOf(Step("a", StepKind.STUDY, goal = GoalType.FOREVER)),
            rules = listOf(Rule("r", RuleWhen.PAY_TIRED, then = RuleThen.PAUSE)),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snapFatigued())
        assertEquals(Kind.IDLE, r.decision.kind)
        assertEquals(BlockReason.PAY_TIRED, r.blocked)
    }

    @Test fun payTiredRuleDoesNotBlockAdventureStep() {
        // 冒险是疲劳时的兜底：就算写了 PAY_TIRED 规则，轮到冒险步也不能再被疲劳赶走
        val s = Schedule(
            steps = listOf(Step("a", StepKind.ADVENTURE, goal = GoalType.FOREVER)),
            rules = listOf(Rule("r", RuleWhen.PAY_TIRED, then = RuleThen.PAUSE)),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snapFatigued())
        assertEquals(Kind.ADVENTURE, r.decision.kind)
    }

    @Test fun heavyTired12hRuleTriggersOnlyAt12hAndOverrides8hRule() {
        val heavyOnlySch = Schedule(
            steps = listOf(Step("s1", StepKind.STUDY, attr = "力量", goal = GoalType.FOREVER, n = 0)),
            rules = listOf(Rule("r12", RuleWhen.HEAVY_TIRED, then = RuleThen.ADVENTURE)),
        )
        assertEquals("HEAVY_TIRED 编解码往返无损", heavyOnlySch, Schedule.parse(Schedule.encode(heavyOnlySch)))
        val snap8h = snapFatigued().copy(fatigueMin = 500, studyWorkTired = true)
        val snap12h = snapFatigued().copy(fatigueMin = 720, studyWorkTired = true)
        assertEquals("8h 轻度疲劳不得触发 12h 重度疲劳规则", Kind.STUDY, planner.decide(heavyOnlySch, 0, { 0 to 0 }, snap8h).decision.kind)
        assertEquals("12h 重度疲劳应触发 HEAVY_TIRED 改去冒险", Kind.ADVENTURE, planner.decide(heavyOnlySch, 0, { 0 to 0 }, snap12h).decision.kind)

        val bothRulesSch = Schedule(
            steps = listOf(Step("s1", StepKind.STUDY, attr = "力量", goal = GoalType.FOREVER)),
            rules = listOf(
                Rule("r8", RuleWhen.PAY_TIRED, then = RuleThen.WORK),
                Rule("r12", RuleWhen.HEAVY_TIRED, then = RuleThen.ADVENTURE),
            ),
        )
        assertEquals("8h 命中 PAY_TIRED → 去打工", Kind.WORK, planner.decide(bothRulesSch, 0, { 0 to 0 }, snap8h).decision.kind)
        assertEquals("12h 优先命中 HEAVY_TIRED → 去冒险", Kind.ADVENTURE, planner.decide(bothRulesSch, 0, { 0 to 0 }, snap12h).decision.kind)
    }

    // ---------- 钉选 = 组＋时长：学园升级整套换编号/名字也不能停摆（2026-10-27 真机） ----------

    @Test fun pinnedStudyFollowsAttrAndDurationAfterStageUpgrade() {
        // 现场回放：早上钉的领航员特训是 sub=6141001，中午学园升级后同名课变成 6142001（+26），旧编号在目录里消失
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(Step("a", StepKind.STUDY, attr = "力量", sub = 6141001, itemName = "领航员特训", dur = 45, goal = GoalType.FOREVER)),
        )
        val snap = Snapshot(
            2000, 80, 80, 0,
            listOf(
                CourseInfo("领航员特训", 6142001, Attr.STRENGTH, 26, 162, 0, 0, 45, 2700, true),
                CourseInfo("宗师格斗特训", 6142004, Attr.STRENGTH, 36, 486, 0, 0, 135, 8100, true),
                CourseInfo("巨星自我修养", 6142002, Attr.CHARM, 26, 162, 0, 0, 45, 2700, true),
            ),
            emptyList(), 10, 10, adventures = listOf(walk),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap)
        assertEquals(Kind.STUDY, r.decision.kind)
        assertEquals("领航员特训", r.decision.detail)
        assertEquals(6142001L, r.decision.sub)
        assertEquals(BlockReason.NONE, r.blocked)
    }

    @Test fun pinnedStudyPicksBestRateWithinSameAttrAndDuration() {
        // 同组同时长有两条：编号还认得出旧的那条，也要按当前读数选更划算的一条（与最优调度选条目同口径）
        val s = Schedule(
            steps = listOf(Step("a", StepKind.STUDY, attr = "力量", sub = 901, itemName = "旧课", dur = 45, goal = GoalType.FOREVER)),
        )
        val snap = Snapshot(
            2000, 80, 80, 0,
            listOf(
                CourseInfo("旧课", 901, Attr.STRENGTH, 20, 100, 0, 0, 45, 2700, true),
                CourseInfo("新课", 902, Attr.STRENGTH, 30, 100, 0, 0, 45, 2700, true),
            ),
            emptyList(), 10, 10, adventures = listOf(walk),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap)
        assertEquals(Kind.STUDY, r.decision.kind)
        assertEquals("新课", r.decision.detail)
        assertEquals(902L, r.decision.sub)
    }

    @Test fun pinnedStudyBlocksWhenNoCourseOfThatDuration() {
        // 组还在、时长档没了（只剩 135 分钟的课）：这才是真的做不了，照旧报 NO_SUCH_SUB
        val s = Schedule(
            steps = listOf(Step("a", StepKind.STUDY, attr = "力量", sub = 6141001, itemName = "领航员特训", dur = 45, goal = GoalType.FOREVER)),
        )
        val snap = Snapshot(
            2000, 80, 80, 0,
            listOf(CourseInfo("宗师格斗特训", 6142004, Attr.STRENGTH, 36, 486, 0, 0, 135, 8100, true)),
            emptyList(), 10, 10, adventures = listOf(walk),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap)
        assertEquals(Kind.IDLE, r.decision.kind)
        assertEquals(BlockReason.NO_SUCH_SUB, r.blocked)
    }

    @Test fun legacyStepWithoutDurationMigratesByName() {
        // 旧排班没有 dur：编号已失效，靠当年选中的名字在新目录里读出时长（45 分钟），
        // 不能因为 135 分钟那条 rate 更高就把时长也换了
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(Step("a", StepKind.STUDY, attr = "力量", sub = 6141001, itemName = "领航员特训", goal = GoalType.FOREVER)),
        )
        val snap = Snapshot(
            2000, 80, 80, 0,
            listOf(
                CourseInfo("领航员特训", 6142001, Attr.STRENGTH, 26, 162, 0, 0, 45, 2700, true),
                CourseInfo("宗师格斗特训", 6142004, Attr.STRENGTH, 80, 486, 0, 0, 135, 8100, true),
            ),
            emptyList(), 10, 10, adventures = listOf(walk),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap)
        assertEquals(Kind.STUDY, r.decision.kind)
        assertEquals("领航员特训", r.decision.detail)
        assertEquals(6142001L, r.decision.sub)
    }

    @Test fun pinnedWorkFollowsCareerAndDurationAfterUpgrade() {
        val s = Schedule(
            steps = listOf(Step("a", StepKind.WORK, career = 7, sub = 6471001, itemName = "旧岗位", dur = 45, goal = GoalType.FOREVER)),
        )
        val snap = Snapshot(
            2000, 80, 80, 0, emptyList(),
            listOf(
                JobInfo("新岗位", 7, 6472001, 0, false, 41, 0, 0, 45, 2700, 41, true),
                JobInfo("长岗位", 7, 6472002, 0, false, 200, 0, 0, 120, 7200, 200, true),
            ),
            10, 10, adventures = listOf(walk),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap)
        assertEquals(Kind.WORK, r.decision.kind)
        assertEquals("新岗位", r.decision.detail)
        assertEquals(6472001L, r.decision.sub)
    }

    @Test fun parseKeepsPinnedDurationAndDefaultsLegacy() {
        val s = Schedule(
            steps = listOf(Step("a", StepKind.STUDY, attr = "力量", sub = 5, itemName = "某课", dur = 45, goal = GoalType.FOREVER, n = 0)),
        )
        assertEquals(s, Schedule.parse(Schedule.encode(s)))
        val legacy = Schedule.parse("{\"v\":1,\"wrap\":\"loop\",\"steps\":[{\"id\":\"x\",\"kind\":\"STUDY\",\"attr\":\"力量\",\"sub\":6141001,\"item\":\"领航员特训\",\"goal\":\"FOREVER\"}]}")
        assertEquals(0, legacy.steps[0].dur)
        assertEquals(6141001L, legacy.steps[0].sub)
    }

    @Test fun parseSanitizesForeverOnlyLast() {
        val json = "{\"v\":1,\"wrap\":\"loop\",\"steps\":[{\"id\":\"x\",\"kind\":\"WORK\",\"goal\":\"FOREVER\"},{\"id\":\"y\",\"kind\":\"STUDY\",\"goal\":\"FOREVER\"}]}"
        val p = Schedule.parse(json)
        assertEquals(GoalType.COUNT, p.steps[0].goal)
        assertEquals(GoalType.FOREVER, p.steps[1].goal)
        val again = Schedule.parse(Schedule.encode(p))
        assertEquals(p, again)
        assertEquals(Schedule.OFF, Schedule.parse("{\"v\":99}"))
        assertEquals(Schedule.OFF, Schedule.parse("not json"))
    }

    @Test fun disabledStepIsSkipped() {
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(
                Step("a", StepKind.WORK, goal = GoalType.COUNT, n = 2, enabled = false),
                Step("b", StepKind.STUDY, goal = GoalType.COUNT, n = 1),
            ),
        )
        val r = planner.decide(s, 0, { 0 to 0 }, snap())
        assertEquals(Kind.STUDY, r.decision.kind)
        assertEquals(1, r.cursor)
    }

    @Test fun disabledStepKeepsProgressAndExcludesFromWrapCarry() {
        // a 做完了、b 禁用中：换轮的待带进度里不该有 b（它没在跑，进度原样留着即可）
        val s = Schedule(
            wrap = Wrap.LOOP,
            steps = listOf(
                Step("a", StepKind.WORK, goal = GoalType.COUNT, n = 1),
                Step("b", StepKind.STUDY, goal = GoalType.COUNT, n = 3, enabled = false),
            ),
        )
        val r = planner.decide(s, 0, { st -> if (st.id == "a") 1 to 45 else 0 to 0 }, snap())
        assertTrue(r.wrapped)
        assertTrue("禁用步不应进待带进度：${r.incompleteOnWrap}", "b" !in r.incompleteOnWrap)
    }

    @Test fun allDisabledFallsBackToIdleAndUnusable() {
        val s = Schedule(
            steps = listOf(Step("a", StepKind.WORK, goal = GoalType.COUNT, n = 1, enabled = false)),
        )
        assertTrue("全禁用时排班应视为不可用（上层回退自动模式）", !s.usable)
        val r = planner.decide(s, 0, { 0 to 0 }, snap())
        assertEquals(Kind.IDLE, r.decision.kind)
    }

    @Test fun disabledFlagSurvivesEncodeParseAndDefaultsOn() {
        val s = Schedule(
            steps = listOf(
                Step("a", StepKind.WORK, goal = GoalType.COUNT, n = 1, enabled = false),
                Step("b", StepKind.STUDY, goal = GoalType.COUNT, n = 1),
            ),
        )
        val p = Schedule.parse(Schedule.encode(s))
        assertEquals(s, p)
        // 旧排班 JSON 没有 enabled 字段：一律按启用读，不能把老用户的步全禁了
        val legacy = Schedule.parse("""{"v":1,"wrap":"loop","steps":[{"id":"a","kind":"WORK","goal":"COUNT","n":1}],"rules":[]}""")
        assertTrue(legacy.steps.single().enabled)
        assertTrue(legacy.usable)
    }

    @Test fun presetTemplatesOrderAndPostFatigueFortyFiveMinWork() {
        val specs = Schedule.templateSpecs()
        val names = specs.map { it.name }
        assertTrue("最优预设模板应排在前面", names.indexOf("金币优先·最优排班") == 0)
        assertTrue(names.indexOf("工分优先·最优排班") < names.indexOf("打工为主"))
        assertTrue(names.indexOf("属性优先·速冲版") < names.indexOf("打工为主"))
        assertTrue(names.indexOf("属性优先·自给版") < names.indexOf("打工为主"))
        assertTrue("原有模板需保留在后面", names.takeLast(3) == listOf("打工为主", "学习为主", "学工与冒险轮换"))

        // 所有预设模板编解码往返无损
        specs.forEach { spec ->
            assertEquals("模板 ${spec.name} 编解码应无损", spec.schedule, Schedule.parse(Schedule.encode(spec.schedule)))
        }

        // 主页干活方式顺序（3+4 七宫格）：最优排班、最优调度、开职业 / 冲榜、只冒险、排班、纪念卡
        assertEquals(
            listOf("preset", "auto", "career", "rank", "only", "custom", "card"),
            io.github.juwanhwang.autoqqpet.ui.Copy.homeModes.map { it.key },
        )

        // 最优排班属性控制：力量/智力/魅力按用户所选精确匹配，均衡按 StudyRotation 顺序轮转
        val multiAttrCourses = listOf(
            CourseInfo("武术身法课", 6132003, Attr.STRENGTH, 24, 114, 15, 6, 30, 1800, true),
            CourseInfo("力量觉醒课", 6132004, Attr.STRENGTH, 60, 342, 30, 12, 90, 5400, true),
            CourseInfo("爪爪算法课", 6132005, Attr.INTEL, 24, 114, 15, 6, 30, 1800, true),
            CourseInfo("梦境编剧课", 6132002, Attr.INTEL, 60, 342, 30, 12, 90, 5400, true),
            CourseInfo("魅力穿搭课", 6132001, Attr.CHARM, 24, 114, 15, 6, 30, 1800, true),
            CourseInfo("舞台导演课", 6132006, Attr.CHARM, 60, 342, 30, 12, 90, 5400, true),
        )
        val multiSnap = Snapshot(2000, 80, 80, 0, multiAttrCourses, emptyList(), 10, 10, adventures = listOf(walk))
        val intelPreset = Schedule.presetSchedule(Schedule.PRESET_ATTR_FAST, studyAttr = "智力")
        assertEquals("爪爪算法课", planner.decide(intelPreset, 0, { 0 to 0 }, multiSnap).decision.detail)
        val charmPreset = Schedule.presetSchedule(Schedule.PRESET_ATTR_FAST, studyAttr = "魅力")
        assertEquals("魅力穿搭课", planner.decide(charmPreset, 0, { 0 to 0 }, multiSnap).decision.detail)
        val balancedPreset = Schedule.presetSchedule(Schedule.PRESET_ATTR_FAST, studyAttr = "均衡")
        val rotPlanner = SchedulePlanner(DayPlanner(Attr.STRENGTH, studyAttrOrder = listOf(Attr.CHARM, Attr.STRENGTH, Attr.INTEL)))
        assertEquals("魅力穿搭课", rotPlanner.decide(balancedPreset, 0, { 0 to 0 }, multiSnap).decision.detail)

        // 模拟真实岗位与课程目录，验证「金币优先·最优档」前 8h 自动跑最高时薪档、满 8h 疲劳后切 45 分钟打工
        val jobs = listOf(
            JobInfo("编织安眠美梦", 6, 6463201, 95, true, 10, 5, 2, 10, 600, 10, true),
            JobInfo("修补破碎梦境", 6, 6463202, 389, true, 54, 10, 4, 45, 2700, 54, true),
            JobInfo("梦域修补值夜", 6, 6463203, 520, true, 96, 25, 8, 120, 7200, 96, true),
            JobInfo("潜入深海梦域", 6, 6463204, 780, true, 156, 40, 16, 240, 14400, 156, true),
        )
        val courses = listOf(
            CourseInfo("爪爪算法课", 6132005, Attr.INTEL, 24, 114, 15, 6, 30, 1800, true),
            CourseInfo("梦境编剧课", 6132002, Attr.INTEL, 60, 342, 30, 12, 90, 5400, true),
        )
        val goldTpl = specs.first { it.name == "金币优先·最优排班" }.schedule
        val freshSnap = Snapshot(2000, 80, 80, 0, courses, jobs, 10, 10, adventures = listOf(walk))

        val r1 = planner.decide(goldTpl, 0, { 0 to 0 }, freshSnap)
        assertEquals(Kind.WORK, r1.decision.kind)
        // dur=0 自动按综合时薪（金币+工分）挑选当前最优档位（45 分钟档工分+金币综合时薪最高）
        assertEquals("修补破碎梦境", r1.decision.detail)

        // 满 8 小时且 studyWorkTired=true 后，必须顺畅转入 45 分钟打工（不再切 4h 慢工），不被疲劳拦停
        val tiredSnap = freshSnap.copy(fatigueMin = 480, studyWorkTired = true)
        val r3 = planner.decide(goldTpl, 0, { st -> Schedule.presetProgress(st, 0 to 0, totalFatigueMin = 480) }, tiredSnap)
        assertEquals(Kind.WORK, r3.decision.kind)
        assertEquals("修补破碎梦境", r3.decision.detail)
        assertEquals(1, r3.cursor)

        // 「属性优先·速冲版」满 8h 疲劳后不再交全额学费，自动转 45 分钟打工
        val attrTpl = specs.first { it.name == "属性优先·速冲版" }.schedule
        val ra1 = planner.decide(attrTpl, 0, { 0 to 0 }, freshSnap)
        assertEquals(Kind.STUDY, ra1.decision.kind)
        assertEquals("爪爪算法课", ra1.decision.detail)

        val ra3 = planner.decide(attrTpl, 0, { st -> Schedule.presetProgress(st, 0 to 0, totalFatigueMin = 480) }, tiredSnap)
        assertEquals(Kind.WORK, ra3.decision.kind)
        assertEquals("修补破碎梦境", ra3.decision.detail)

        // 高阶学院（进修 45m/135m 课，无 30m/90m 课）自动挑最合适课程，不因时长不匹配跳过
        val advancedCourses = listOf(
            CourseInfo("巨星自我修养", 6142001, Attr.CHARM, 32, 162, 15, 10, 45, 2700, true),
            CourseInfo("云顶夏令营", 6142002, Attr.CHARM, 80, 486, 33, 28, 135, 8100, true),
        )
        val advSnap = Snapshot(2000, 80, 80, 0, advancedCourses, jobs, 10, 10, adventures = listOf(walk))
        val advFast = Schedule.presetSchedule(Schedule.PRESET_ATTR_FAST, studyAttr = "魅力")
        val advFastRes = planner.decide(advFast, 0, { 0 to 0 }, advSnap)
        assertEquals(Kind.STUDY, advFastRes.decision.kind)
        assertEquals("巨星自我修养", advFastRes.decision.detail)
        assertEquals(0, advFastRes.cursor)

        val advSelf = Schedule.presetSchedule(Schedule.PRESET_ATTR_SELF, studyAttr = "魅力")
        val advSelfRes = planner.decide(advSelf, 0, { st -> if (st.id == "s1") 4 to 180 else 0 to 0 }, advSnap)
        assertEquals(Kind.STUDY, advSelfRes.decision.kind)
        assertEquals("巨星自我修养", advSelfRes.decision.detail)
        assertEquals(1, advSelfRes.cursor)

        // 中途切进「最优排班」且当日总学工疲劳已满 480m：即使本方案自身步进度为 0，也应直接衔接 45 分钟打工，不再顶着疲劳上课
        val switchedFatigued = planner.decide(
            advFast, 0,
            { st -> Schedule.presetProgress(st, 0 to 0, totalFatigueMin = 480) },
            advSnap.copy(fatigueMin = 480, studyWorkTired = true),
        )
        assertEquals(Kind.WORK, switchedFatigued.decision.kind)
        assertEquals("修补破碎梦境", switchedFatigued.decision.detail)
        assertEquals(1, switchedFatigued.cursor)

        // 未满 480m（例如 450m）时，工分优先仍留在前 8h 满档步（45m 档工分时薪最高）；满 480m 后转末尾 45m 步
        val ptsTpl = Schedule.presetSchedule(Schedule.PRESET_POINTS_SAFE, workCareer = 6L)
        val pts11th = planner.decide(
            ptsTpl, 0,
            { st -> Schedule.presetProgress(st, if (st.id == "p1") 10 to 450 else 0 to 0, totalFatigueMin = 450) },
            freshSnap.copy(fatigueMin = 450),
        )
        assertEquals(Kind.WORK, pts11th.decision.kind)
        assertEquals("修补破碎梦境", pts11th.decision.detail)
        assertEquals(0, pts11th.cursor)

        // 工分优先指定职业在当前账号不可用（目录中无 career=99）时，自动回退全职业横比，不 IDLE 停摆
        val fallbackCareer = Schedule.resolvePresetCareer(Schedule.PRESET_POINTS_SAFE, preferredCareer = 99L, doableCareers = setOf(6L))
        assertEquals(0L, fallbackCareer)
        val fallbackPts = Schedule.presetSchedule(Schedule.PRESET_POINTS_SAFE, workCareer = fallbackCareer)
        val fallbackRes = planner.decide(fallbackPts, 0, { 0 to 0 }, freshSnap)
        assertEquals(Kind.WORK, fallbackRes.decision.kind)
        assertEquals("修补破碎梦境", fallbackRes.decision.detail)

        // GOLD_BELOW 前置护栏：attr_fast 金币 800（虽高于 goldReserve 300 + 学费 162，但低于 1000）应提前切打工回血
        val lowGoldSnap = advSnap.copy(gold = 800)
        val lowGoldRes = planner.decide(advFast, 0, { 0 to 0 }, lowGoldSnap)
        assertEquals(Kind.WORK, lowGoldRes.decision.kind)
        // 金币恢复到 1200 后恢复上课
        val okGoldRes = planner.decide(advFast, 0, { 0 to 0 }, advSnap.copy(gold = 1200))
        assertEquals(Kind.STUDY, okGoldRes.decision.kind)
        assertEquals("巨星自我修养", okGoldRes.decision.detail)
    }

    @Test fun presetMidnightCutoffStepsDownAndRefusesOversizedTasks() {
        val jobs = listOf(
            JobInfo("编织安眠美梦", 6, 6463201, 95, true, 10, 5, 2, 10, 600, 10, true),
            JobInfo("修补破碎梦境", 6, 6463202, 389, true, 54, 10, 4, 45, 2700, 54, true),
            JobInfo("梦域修补值夜", 6, 6463203, 520, true, 96, 25, 8, 120, 7200, 96, true),
            JobInfo("潜入深海梦域", 6, 6463204, 780, true, 156, 40, 16, 240, 14400, 156, true),
        )
        val freshSnap = Snapshot(2000, 80, 80, 0, emptyList(), jobs, 10, 10, adventures = listOf(walk))
        val work4h = Schedule.presetSchedule(Schedule.PRESET_WORK_4H)

        // 22:00 仅剩 115 分钟（< 240m）：即使是 4h 佛系挂机也不开 240m/120m，自动降档到 45m
        val at22 = planner.decide(work4h, 0, { 0 to 0 }, freshSnap, maxDurationMin = 115)
        assertEquals(Kind.WORK, at22.decision.kind)
        assertEquals("修补破碎梦境", at22.decision.detail)

        // 23:30 仅剩 25 分钟（< 45m）：疲劳后的 45m 步也自动降档到 10m，不跨零点
        val tiredGold = Schedule.presetSchedule(Schedule.PRESET_GOLD_SAFE)
        val at2330 = planner.decide(
            tiredGold, 0,
            { st -> Schedule.presetProgress(st, 0 to 0, totalFatigueMin = 480) },
            freshSnap.copy(fatigueMin = 480, studyWorkTired = true),
            maxDurationMin = 25,
        )
        assertEquals(Kind.WORK, at2330.decision.kind)
        assertEquals("编织安眠美梦", at2330.decision.detail)

        // 23:55 仅剩 0 分钟（< 10m）：无任何岗位可在零点前完成，干净拦截（NO_SUCH_SUB → IDLE）
        val at2355 = planner.decide(work4h, 0, { 0 to 0 }, freshSnap, maxDurationMin = 0)
        assertEquals(Kind.IDLE, at2355.decision.kind)
        assertEquals(BlockReason.NO_SUCH_SUB, at2355.blocked)
    }
}

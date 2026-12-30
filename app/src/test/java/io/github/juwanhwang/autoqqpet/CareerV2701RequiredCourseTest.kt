package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.optimizer.Decision
import io.github.juwanhwang.autoqqpet.optimizer.JobAutoUnlocker
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CareerNodeDetail
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredAttr
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredCourse
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredPayment
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.UnlockOutcome
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeApi
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v2701 新版「自动开职业」前置必修课（如武术家需初三《站桩》刷出鎏金）全链路回归测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CareerV2701RequiredCourseTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var daily: DailyStore

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE).edit().clear().commit()
        HostRuntime.testContextOverride = app
        HostRuntime.alerts.clear(Alerts.CAREER_DONE)
        HostRuntime.alerts.forgetDismissed(Alerts.CAREER_DONE)
        daily = DailyStore(app)
    }

    @After
    fun tearDown() {
        HostRuntime.testContextOverride = null
        StrictLinkedWorkHireTest.FakeDelegate.reply = { _, _, cb -> cb.onResult(0, ByteArray(0), null) }
    }

    private fun hiddenTree(
        strength: Long = 1079L,
        intel: Long = 18L,
        charm: Long = 1L,
        martialDetail: CareerNodeDetail = CareerNodeDetail(),
        martialCanUnlock: Boolean = false,
        martialOwned: Boolean = false,
        martialCost: Long = 0L,
        masterDetail: CareerNodeDetail = CareerNodeDetail(),
        masterOwned: Boolean = false,
        masterCanUnlock: Boolean = false,
        allHiddenOwned: Boolean = false,
    ): JobTree = JobTree(
        title = "职业树",
        attrs = Attributes(strength = strength, intel = intel, charm = charm),
        columns = listOf(
            CareerColumn(
                5, "", "武术家",
                listOf(
                    CareerNode(
                        careerType = 5,
                        careerName = "武术家",
                        name = "见习武者",
                        level = 100,
                        unlocked = martialOwned || allHiddenOwned,
                        promoted = martialOwned || allHiddenOwned,
                        canUnlock = martialCanUnlock,
                        unlockCost = martialCost,
                        canGoStudy = !martialOwned && !allHiddenOwned && !martialCanUnlock,
                        detail = martialDetail,
                    ),
                ),
            ),
            CareerColumn(
                6, "", "梦境旅人",
                listOf(
                    CareerNode(
                        careerType = 6,
                        careerName = "梦境旅人",
                        name = "梦境学徒",
                        level = 100,
                        unlocked = allHiddenOwned,
                        promoted = allHiddenOwned,
                        canGoStudy = !allHiddenOwned,
                    ),
                ),
            ),
            CareerColumn(
                7, "", "大明星",
                listOf(
                    CareerNode(
                        careerType = 7,
                        careerName = "大明星",
                        name = "练习生",
                        level = 100,
                        unlocked = allHiddenOwned,
                        promoted = allHiddenOwned,
                        canGoStudy = !allHiddenOwned,
                    ),
                ),
            ),
            CareerColumn(
                8, "", "万象宗师",
                listOf(
                    CareerNode(
                        careerType = 8,
                        careerName = "万象宗师",
                        name = "万象宗师",
                        level = 400,
                        unlocked = masterOwned,
                        promoted = masterOwned,
                        canUnlock = masterCanUnlock,
                        canGoStudy = !masterOwned && !masterCanUnlock,
                        detail = masterDetail,
                    ),
                ),
            ),
        ),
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
                        msg(2) { str(1, "体力"); num(3, o.staminaCost) }
                        msg(2) { str(1, "清洁"); num(3, o.cleanCost) }
                    }
                    msg(12) {
                        msg(2) { str(1, "strength"); str(2, "力量"); num(4, o.attrGain) }
                        msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 20) }
                    }
                    msg(14) {
                        num(1, if (o.completed) 3L else 0L)
                        num(2, 3L)
                        num(4, if (o.completed) 1L else 0L)
                    }
                    o.prereq?.let { pre ->
                        msg(16) {
                            msg(11) {
                                str(1, pre.eventId)
                                num(2, pre.stage.toLong())
                                num(3, pre.grade.toLong())
                                str(4, pre.name)
                            }
                        }
                    }
                    msg(30) {
                        num(22, if (o.canDo && !o.locked) 1L else 0L)
                        str(24, o.buttonText)
                    }
                }
            }
        }
    }

    private data class StudyOfferFixture(
        val eventId: String,
        val name: String,
        val attrTag: Int = 2, // 2=力量
        val durationSec: Long = 1800L,
        val goldCost: Long = 20L,
        val staminaCost: Long = 10L,
        val cleanCost: Long = 4L,
        val attrGain: Long = 12L,
        val locked: Boolean = false,
        val completed: Boolean = false,
        val canDo: Boolean = true,
        val buttonText: String = if (completed) "进阶学习" else if (locked) "未解锁" else "去学习",
        val prereq: PrereqFixture? = null,
    )

    private data class PrereqFixture(
        val eventId: String,
        val stage: Int,
        val grade: Int,
        val name: String,
    )

    private fun mockService(
        uin: String,
        petId: String,
        startedEvents: MutableList<String>,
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
                Commands.STORY_START.name -> {
                    val eid = ProtoBuf.firstString(ProtoBuf.parseMessage(body), 8)
                    startedEvents += eid
                    cb.onResult(0, pb {
                        str(1, "6100_10_req_${startedEvents.size}")
                        msg(4) { num(1, 51); num(2, 1800); num(3, 1800); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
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

    @Test
    fun martialArtistRequiredCourseStartsCrossGradeCompletedCourseForGildedThenAutoUnlocks() {
        val zhanReq = CareerRequiredCourse(
            name = "站桩",
            source = "初级学园 3年级",
            courseId = "study_1_3_zhan",
            jumpUrl = "mqqapi://pet/study?school_stage=1&school_grade=3&event_id=study_1_3_zhan",
            finished = false,
        )
        var zhanFinished = false
        var martialOwned = false
        val startedEvents = mutableListOf<String>()
        val unlockCalls = mutableListOf<Pair<Int, Int>>()

        val svc = mockService("10001", "pet_martial", startedEvents) { name, body ->
            if (name == Commands.STUDY_V2701_CATALOG.name) {
                val req = ProtoBuf.parseMessage(body)
                val stage = ProtoBuf.firstVarint(req, 11, 0L).toInt()
                val grade = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                if (stage == 1 && grade == 3) {
                    return@mockService studyCatalogPb(
                        stage = 1,
                        grade = 3,
                        schoolName = "初级学园",
                        grades = listOf(Triple(1, "1年级", false), Triple(2, "2年级", false), Triple(3, "3年级", false)),
                        offers = listOf(
                            // 已结课进入「进阶学习」，但职业树仍要求刷出鎏金（finished=false），必须照常开课！
                            StudyOfferFixture("study_1_3_zhan", "站桩", completed = true, buttonText = "进阶学习"),
                            StudyOfferFixture("study_1_3_other", "基础举重", completed = false, buttonText = "去学习"),
                        ),
                    )
                }
            }
            ByteArray(0)
        }

        val gw = object : JobTreeGateway {
            override fun fetchTree(): PetResult<JobTree> = PetResult.Ok(
                hiddenTree(
                    strength = 1079L,
                    martialOwned = martialOwned,
                    martialCanUnlock = zhanFinished && !martialOwned,
                    martialCost = 500L,
                    martialDetail = CareerNodeDetail(
                        requiredAttrs = listOf(CareerRequiredAttr("力量", 1079L, 1000L, "1079/1000", satisfied = true)),
                        requiredPayment = CareerRequiredPayment(needPay = true, label = "晋升费用", cost = 500L, satisfied = true),
                        requiredCourses = listOf(zhanReq.copy(finished = zhanFinished)),
                    ),
                ),
            )

            override fun unlockCareer(careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> {
                unlockCalls += careerType to careerLevel
                martialOwned = true
                return PetResult.Ok(UnlockOutcome(0, ""))
            }
        }

        val view = RunnerView().apply { v2701Enabled = true }
        val runner = AutoRunner(
            service = svc,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = noopScheduler(),
            config = RunnerConfig(
                careerMode = true,
                careerTarget = CareerPlanner.CareerTarget.HIDDEN,
                jobAutoUnlockOn = true,
                jobAutoUnlockScope = JobAutoUnlocker.SCOPE_TARGET,
                goldReserve = 200,
            ),
            log = {},
            alerts = Alerts(),
            view = view,
            jobTreeGateway = gw,
        )

        // 当前快照里只有高级学园的课程，不含初三《站桩》
        val snap = Snapshot(
            gold = 3000,
            stamina = 100,
            clean = 100,
            fatigueMin = 60,
            courses = listOf(
                CourseInfo("高阶力量课", V2701Proto.syntheticSub("study_3_1_str"), Attr.STRENGTH, 25, 100, 10, 4, 30, 1800L, true, v2701EventId = "study_3_1_str"),
            ),
            jobs = emptyList(),
            biscuits = 20,
            soap = 20,
        )

        // 第 1 轮：跨年级精准定位初三，哪怕「站桩」已结课（进阶学习）也真实通过 0x975e_1(f100=4) 开课刷鎏金
        val r1 = runner.runCareerTickAt(snap, minuteOfDayOverride = 600)
        assertTrue("应直接开跑初三站桩: $r1", r1.startsWith("started:study:"))
        assertEquals(listOf("study_1_3_zhan"), startedEvents)
        assertTrue(view.careerSnapshot?.reason?.contains("站桩") == true)
        assertTrue(view.careerSnapshot?.hidden?.first { it.type == 5 }?.needText?.contains("站桩") == true)

        // 第 2 轮：站桩已刷出鎏金（服务端置 finished=true, canUnlock=true）→ 自动调用 0x9c1d_0 解锁武术家！
        zhanFinished = true
        val recordedDecisions = mutableListOf<Decision>()
        runner.runCareerTickAt(snap, minuteOfDayOverride = 630) { d, _ ->
            recordedDecisions += d
            "captured:${d.detail}"
        }
        assertEquals(listOf(5 to 100), unlockCalls)
        assertTrue(martialOwned)
    }

    @Test
    fun requiredCourseWalksPrereqChainWhenLocked() {
        val zhanReq = CareerRequiredCourse(
            name = "站桩",
            source = "初级学园 3年级",
            courseId = "study_1_3_zhan",
            jumpUrl = "mqqapi://pet/study?school_stage=1&school_grade=3&event_id=study_1_3_zhan",
            finished = false,
        )
        val startedEvents = mutableListOf<String>()
        val svc = mockService("10002", "pet_pre", startedEvents) { name, body ->
            if (name == Commands.STUDY_V2701_CATALOG.name) {
                val req = ProtoBuf.parseMessage(body)
                val stage = ProtoBuf.firstVarint(req, 11, 0L).toInt()
                val grade = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                return@mockService when (stage to grade) {
                    1 to 3 -> studyCatalogPb(
                        1, 3, "初级学园",
                        listOf(Triple(1, "1年级", false), Triple(2, "2年级", false), Triple(3, "3年级", false)),
                        listOf(
                            StudyOfferFixture(
                                "study_1_3_zhan", "站桩", locked = true, canDo = false, buttonText = "未解锁",
                                prereq = PrereqFixture("study_1_2_horse", 1, 2, "基础扎马"),
                            ),
                        ),
                    )
                    1 to 2 -> studyCatalogPb(
                        1, 2, "初级学园",
                        listOf(Triple(1, "1年级", false), Triple(2, "2年级", false), Triple(3, "3年级", false)),
                        listOf(StudyOfferFixture("study_1_2_horse", "基础扎马", locked = false, completed = false)),
                    )
                    else -> ByteArray(0)
                }
            }
            ByteArray(0)
        }
        val gw = object : JobTreeGateway {
            override fun fetchTree(): PetResult<JobTree> = PetResult.Ok(
                hiddenTree(
                    strength = 1079L,
                    martialDetail = CareerNodeDetail(requiredCourses = listOf(zhanReq)),
                ),
            )
            override fun unlockCareer(careerType: Int, careerLevel: Int) = PetResult.Ok(UnlockOutcome(0, ""))
        }
        val runner = AutoRunner(
            service = svc,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = noopScheduler(),
            config = RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.HIDDEN),
            log = {},
            alerts = Alerts(),
            view = RunnerView().apply { v2701Enabled = true },
            jobTreeGateway = gw,
        )
        val snap = Snapshot(
            gold = 2000, stamina = 100, clean = 100, fatigueMin = 0,
            courses = listOf(CourseInfo("高阶力量课", 1L, Attr.STRENGTH, 20, 50, 10, 4, 30, 1800L, true)),
            jobs = emptyList(), biscuits = 10, soap = 10,
        )

        val res = runner.runCareerTickAt(snap, minuteOfDayOverride = 600)
        assertTrue("应沿前置链自动先学基础扎马: $res", res.startsWith("started:study:"))
        assertEquals(listOf("study_1_2_horse"), startedEvents)
    }

    @Test
    fun lockedGradeGracefullyFallsBackToNormalAttributeStudy() {
        val zhanReq = CareerRequiredCourse(
            name = "站桩",
            source = "初级学园 3年级",
            courseId = "study_1_3_zhan",
            jumpUrl = "mqqapi://pet/study?school_stage=1&school_grade=3&event_id=study_1_3_zhan",
            finished = false,
        )
        val svc = mockService("10003", "pet_newbie", mutableListOf()) { name, _ ->
            if (name == Commands.STUDY_V2701_CATALOG.name) {
                // 萌新还在初一，初三未解锁，服务端回初一目录且标注 3年级 locked=true
                return@mockService studyCatalogPb(
                    1, 1, "初级学园",
                    listOf(Triple(1, "1年级", false), Triple(2, "2年级", true), Triple(3, "3年级", true)),
                    listOf(StudyOfferFixture("study_1_1_run", "晨跑热身", locked = false, completed = false)),
                )
            }
            ByteArray(0)
        }
        val gw = object : JobTreeGateway {
            override fun fetchTree(): PetResult<JobTree> = PetResult.Ok(
                hiddenTree(
                    strength = 50L,
                    martialDetail = CareerNodeDetail(requiredCourses = listOf(zhanReq)),
                ),
            )
            override fun unlockCareer(careerType: Int, careerLevel: Int) = PetResult.Ok(UnlockOutcome(0, ""))
        }
        val runner = AutoRunner(
            service = svc,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = noopScheduler(),
            config = RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.HIDDEN),
            log = {},
            alerts = Alerts(),
            view = RunnerView().apply { v2701Enabled = true },
            jobTreeGateway = gw,
        )
        val snap = Snapshot(
            gold = 1000, stamina = 100, clean = 100, fatigueMin = 0,
            courses = listOf(CourseInfo("晨跑热身", 11L, Attr.STRENGTH, 10, 10, 5, 2, 10, 600L, true, v2701EventId = "study_1_1_run")),
            jobs = emptyList(), biscuits = 10, soap = 10,
        )
        val captured = mutableListOf<Decision>()
        runner.runCareerTickAt(snap, minuteOfDayOverride = 600) { d, _ ->
            captured += d
            "captured:${d.detail}"
        }
        assertEquals(1, captured.size)
        assertEquals(Kind.STUDY, captured[0].kind)
        assertEquals("晨跑热身", captured[0].detail)
        assertFalse(captured[0].pinExactEvent)
    }

    @Test
    fun plannerRespectsStudyBrakeTiredPushGoldOnlyGapAndMasterRequiredCourse() {
        val zhanReq = CareerRequiredCourse(name = "站桩", source = "初三", courseId = "study_1_3_zhan", finished = false)
        val courses = listOf(CourseInfo("举重", 1L, Attr.STRENGTH, 20, 50, 10, 4, 30, 1800L, true))
        val treeNeedCourse = hiddenTree(
            strength = 1079L,
            martialDetail = CareerNodeDetail(requiredCourses = listOf(zhanReq)),
        )

        // 12h 疲劳 + no10 停课线且未开疲惫强推 → 回退赚钱
        val stopped = CareerPlanner.decide(
            CareerPlanner.Input(
                target = CareerPlanner.CareerTarget.HIDDEN,
                tree = treeNeedCourse,
                courses = courses,
                gold = 2000,
                goldReserve = 200,
                fatigueMin = 720,
                studyBrake = "no10",
                hiddenPushTired = false,
            ),
        )
        assertTrue(stopped.decision is CareerPlanner.CareerDecision.FallbackEarnGold)

        // 开启三隐藏疲惫强推 → 仍派发 StudyRequiredCourse
        val pushed = CareerPlanner.decide(
            CareerPlanner.Input(
                target = CareerPlanner.CareerTarget.HIDDEN,
                tree = treeNeedCourse,
                courses = courses,
                gold = 2000,
                goldReserve = 200,
                fatigueMin = 720,
                studyBrake = "no10",
                hiddenPushTired = true,
            ),
        )
        val reqDec = pushed.decision as CareerPlanner.CareerDecision.StudyRequiredCourse
        assertTrue(reqDec.pushedThroughTired)
        assertEquals("站桩", reqDec.course.name)

        // 属性与必修课均已达标、仅缺解锁费时 → 直接去赚钱而非继续烧学费
        val treeOnlyNeedGold = hiddenTree(
            strength = 1200L,
            martialCost = 5000L,
            martialDetail = CareerNodeDetail(
                requiredAttrs = listOf(CareerRequiredAttr("力量", 1200L, 1000L, satisfied = true)),
                requiredPayment = CareerRequiredPayment(needPay = true, cost = 5000L, satisfied = false),
                requiredCourses = listOf(zhanReq.copy(finished = true)),
            ),
        )
        val earnGold = CareerPlanner.decide(
            CareerPlanner.Input(
                target = CareerPlanner.CareerTarget.HIDDEN,
                tree = treeOnlyNeedGold,
                courses = courses,
                gold = 1000,
                goldReserve = 200,
                fatigueMin = 0,
            ),
        )
        assertTrue(earnGold.decision is CareerPlanner.CareerDecision.FallbackEarnGold)

        // 万象宗师三属性均满 2500 且存在未完成必修课 → 派发 Master 阶段 StudyRequiredCourse
        val masterCourse = CareerRequiredCourse(name = "宗师心法", source = "进修学院 1年级", courseId = "study_4_1_zen", finished = false)
        val treeMasterCourse = hiddenTree(
            strength = 2600L,
            intel = 2600L,
            charm = 2600L,
            allHiddenOwned = true,
            masterDetail = CareerNodeDetail(requiredCourses = listOf(masterCourse)),
        )
        val masterDec = CareerPlanner.decide(
            CareerPlanner.Input(
                target = CareerPlanner.CareerTarget.MASTER,
                tree = treeMasterCourse,
                courses = courses,
                gold = 5000,
                goldReserve = 200,
                fatigueMin = 0,
            ),
        )
        val mReq = masterDec.decision as CareerPlanner.CareerDecision.StudyRequiredCourse
        assertEquals(CareerPlanner.Stage.MASTER, mReq.stage)
        assertEquals("宗师心法", mReq.course.name)
    }

    @Test
    fun jobTreeApiPrefersV2701AndFallsBackToLegacyV2WhenEmpty() {
        val versionsRequested = mutableListOf<Long>()
        val svc = mockService("10004", "pet_fb", mutableListOf()) { name, body ->
            if (name == Commands.JOB_TREE.name) {
                val ver = ProtoBuf.firstVarint(ProtoBuf.parseMessage(body), 100, 0L)
                versionsRequested += ver
                if (ver == Proto.OUTDOOR_V2701) {
                    return@mockService ByteArray(0) // 模拟旧服对 f100=4 回空包
                }
                return@mockService pb {
                    msg(2) {
                        msg(1) { str(1, "力量"); num(3, 888) }
                        msg(2) { str(1, "智力"); num(3, 222) }
                        msg(3) { str(1, "魅力"); num(3, 111) }
                    }
                }
            }
            ByteArray(0)
        }

        val api = JobTreeApi(svc.session)
        val res = api.fetchTree()
        assertTrue("应回退 f100=2 成功解析: $res", res is PetResult.Ok)
        assertEquals(listOf(Proto.OUTDOOR_V2701, Proto.OUTDOOR_V), versionsRequested.distinct())
        assertEquals(Proto.OUTDOOR_V2701, versionsRequested.first())
        assertEquals(Proto.OUTDOOR_V, versionsRequested.last())
        assertEquals(888L, (res as PetResult.Ok).value.attrs?.strength)
    }

    private fun studyAlbumListPb(albums: List<Triple<String, String, Boolean>>): ByteArray = pb {
        msg(1) {
            str(1, "初级学园")
            num(2, 1)
            for ((id, name, unlocked) in albums) {
                msg(3) {
                    str(1, id)
                    str(2, name)
                    num(4, if (unlocked) 1L else 0L)
                    num(6, 1L)
                    num(7, 3L)
                }
            }
        }
    }

    private data class AlbumCardGroupFixture(
        val title: String,
        val cards: List<AlbumCardFixture>,
    )

    private data class AlbumCardFixture(
        val cardId: String,
        val name: String,
        val unlocked: Boolean,
        val quality: Int,
        val isGildedFlag: Boolean = false,
        val jumpUrl: String = "",
    )

    private fun studyAlbumDetailPb(
        title: String,
        groups: List<AlbumCardGroupFixture>,
    ): ByteArray = pb {
        num(1, 1) // COLLECTION_TAB_STUDY
        str(2, title)
        num(4, 1)
        num(5, groups.size.toLong())
        for (g in groups) {
            msg(7) {
                str(1, g.title)
                for (c in g.cards) {
                    msg(5) {
                        str(1, c.cardId)
                        num(2, 1) // CARD_TYPE_COURSE_CERT
                        str(3, c.name)
                        num(5, if (c.unlocked) 1L else 0L)
                        num(6, c.quality.toLong())
                        if (c.isGildedFlag) num(7, 1L)
                        if (c.jumpUrl.isNotEmpty()) str(10, c.jumpUrl)
                    }
                }
            }
        }
    }

    @Test
    fun hiddenGildedCourseParserAndAlbumFallbackCoversAllThreeHiddenCareers() {
        val list = io.github.juwanhwang.autoqqpet.pet.parse.OutdoorV2701Parser.collectionList(
            studyAlbumListPb(listOf(Triple("study_1_3", "初级学园 3年级", true))),
            tab = io.github.juwanhwang.autoqqpet.pet.V2701Proto.COLLECTION_TAB_STUDY,
        )
        val detailRaw = studyAlbumDetailPb(
            title = "初级学园 3年级",
            groups = listOf(
                // 武术站桩入门：一课三卡结构，已出珍藏(1102)但未出鎏金(1103)
                AlbumCardGroupFixture(
                    title = "武术站桩入门",
                    cards = listOf(
                        AlbumCardFixture("c_z1", "武术站桩入门", unlocked = true, quality = 1101, jumpUrl = "mqqapi://pet/study?school_stage=1&school_grade=3&event_id=study_1_3_zhan"),
                        AlbumCardFixture("c_z2", "武术站桩入门", unlocked = true, quality = 1102),
                        AlbumCardFixture("c_z3", "武术站桩入门", unlocked = false, quality = 1103),
                    ),
                ),
                // 梦境沙盘搭建：单卡升品结构，尚未出鎏金
                AlbumCardGroupFixture(
                    title = "梦境沙盘搭建",
                    cards = listOf(
                        AlbumCardFixture("c_d1", "梦境沙盘搭建", unlocked = true, quality = 1102, isGildedFlag = false),
                    ),
                ),
                // 节奏节拍入门：单卡升品结构，f7 鎏金标记已亮（等价已出鎏金）
                AlbumCardGroupFixture(
                    title = "节奏节拍入门",
                    cards = listOf(
                        AlbumCardFixture("c_s1", "节奏节拍入门", unlocked = true, quality = 1102, isGildedFlag = true),
                    ),
                ),
            ),
        )
        val detail = io.github.juwanhwang.autoqqpet.pet.parse.OutdoorV2701Parser.collectionDetail(detailRaw, "study_1_3")!!
        assertEquals(3, detail.cardGroups.size)

        val details = mapOf("study_1_3" to detail)
        val zhanChk = CareerNode.findStudyCourseGildedStatus("武术站桩入门", list, details)
        assertTrue(zhanChk.found)
        assertFalse(zhanChk.hasGilded)
        assertEquals(1, zhanChk.stage)
        assertEquals(3, zhanChk.grade)

        val dreamChk = CareerNode.findStudyCourseGildedStatus("梦境沙盘搭建", list, details)
        assertTrue(dreamChk.found)
        assertFalse(dreamChk.hasGilded)
        assertEquals(1, dreamChk.stage)
        assertEquals(3, dreamChk.grade)

        val starChk = CareerNode.findStudyCourseGildedStatus("节奏节拍入门", list, details)
        assertTrue(starChk.found)
        assertTrue("f7 鎏金标记为 true 时应判为已出鎏金", starChk.hasGilded)

        // 注入到 0x9b62_1 未下发 requiredCourses 的 ??? 隐藏职业树：武术家与梦境旅人补齐，已出鎏金的大明星不注入
        val rawTree = hiddenTree(strength = 1000L, intel = 1000L, charm = 1000L)
        val enriched = rawTree.withHiddenGildedFallbacksFromAlbums(list, details)
        val martialReq = enriched.hiddenTier1(5)!!.detail.unfinishedRequiredCourses
        val dreamReq = enriched.hiddenTier1(6)!!.detail.unfinishedRequiredCourses
        val starReq = enriched.hiddenTier1(7)!!.detail.unfinishedRequiredCourses
        assertEquals(listOf("武术站桩入门"), martialReq.map { it.name })
        assertEquals("study_1_3_zhan", martialReq.single().eventId)
        assertEquals(listOf("梦境沙盘搭建"), dreamReq.map { it.name })
        assertEquals(1, dreamReq.single().schoolStage)
        assertEquals(3, dreamReq.single().schoolGrade)
        assertTrue("大明星对应课已出鎏金，不得再注入必修课", starReq.isEmpty())
    }

    @Test
    fun autoRunnerEnrichesLockedHiddenCareersFromStudyAlbumAndFarmsAllThreeUntilGilded() {
        var rhythmGilded = false
        var sandGilded = false
        var zhanGilded = false
        var starOwned = false
        var dreamOwned = false
        val startedEvents = mutableListOf<String>()

        val svc = mockService("10005", "pet_three_hidden", startedEvents) { name, body ->
            when (name) {
                Commands.COLLECTION_V2701_LIST.name ->
                    studyAlbumListPb(listOf(Triple("study_1_3", "初级学园 3年级", true)))
                Commands.COLLECTION_V2701_DETAIL.name ->
                    studyAlbumDetailPb(
                        title = "初级学园 3年级",
                        groups = listOf(
                            AlbumCardGroupFixture(
                                "武术站桩入门",
                                listOf(
                                    AlbumCardFixture("cz1", "武术站桩入门", unlocked = true, quality = 1102),
                                    AlbumCardFixture("cz2", "武术站桩入门", unlocked = zhanGilded, quality = 1103),
                                ),
                            ),
                            AlbumCardGroupFixture(
                                "梦境沙盘搭建",
                                listOf(
                                    AlbumCardFixture("cd1", "梦境沙盘搭建", unlocked = true, quality = 1102),
                                    AlbumCardFixture("cd2", "梦境沙盘搭建", unlocked = sandGilded, quality = 1103),
                                ),
                            ),
                            AlbumCardGroupFixture(
                                "节奏节拍入门",
                                listOf(
                                    AlbumCardFixture("cs1", "节奏节拍入门", unlocked = true, quality = 1102),
                                    AlbumCardFixture("cs2", "节奏节拍入门", unlocked = rhythmGilded, quality = 1103),
                                ),
                            ),
                        ),
                    )
                Commands.STUDY_V2701_CATALOG.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    val stage = ProtoBuf.firstVarint(req, 11, 0L).toInt()
                    val grade = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                    if (stage == 1 && grade == 3) {
                        studyCatalogPb(
                            stage = 1,
                            grade = 3,
                            schoolName = "初级学园",
                            grades = listOf(Triple(1, "1年级", false), Triple(2, "2年级", false), Triple(3, "3年级", false)),
                            offers = listOf(
                                StudyOfferFixture("study_1_3_zhan", "武术站桩入门", attrTag = 2, completed = true, buttonText = "进阶学习"),
                                StudyOfferFixture("study_1_3_sand", "梦境沙盘搭建", attrTag = 1, completed = true, buttonText = "进阶学习"),
                                StudyOfferFixture("study_1_3_rhythm", "节奏节拍入门", attrTag = 3, completed = true, buttonText = "进阶学习"),
                            ),
                        )
                    } else {
                        ByteArray(0)
                    }
                }
                else -> ByteArray(0)
            }
        }

        val gw = object : JobTreeGateway {
            override fun fetchTree(): PetResult<JobTree> = PetResult.Ok(
                JobTree(
                    attrs = Attributes(strength = 900L, intel = 1100L, charm = 1200L),
                    columns = listOf(
                        CareerColumn(
                            5, careerName = "武术家",
                            nodes = listOf(CareerNode(5, "武术家", "???", 100, unlocked = false, promoted = false)),
                        ),
                        CareerColumn(
                            6, careerName = "梦境旅人",
                            nodes = listOf(CareerNode(6, "梦境旅人", if (dreamOwned) "浅梦行者" else "???", 100, unlocked = dreamOwned, promoted = dreamOwned)),
                        ),
                        CareerColumn(
                            7, careerName = "大明星",
                            nodes = listOf(CareerNode(7, "大明星", if (starOwned) "练习生" else "???", 100, unlocked = starOwned, promoted = starOwned)),
                        ),
                        CareerColumn(
                            8, careerName = "万象宗师",
                            nodes = listOf(CareerNode(8, "万象宗师", "万象宗师", 400, unlocked = false, promoted = false)),
                        ),
                    ),
                ),
            )
            override fun unlockCareer(careerType: Int, careerLevel: Int) = PetResult.Ok(UnlockOutcome(0, ""))
        }

        val view = RunnerView().apply { v2701Enabled = true }
        val runner = AutoRunner(
            service = svc,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = noopScheduler(),
            config = RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.HIDDEN),
            log = {},
            alerts = Alerts(),
            view = view,
            jobTreeGateway = gw,
        )
        val snap = Snapshot(
            gold = 5000, stamina = 100, clean = 100, fatigueMin = 0,
            courses = listOf(
                CourseInfo("高阶魅力课", 1L, Attr.CHARM, 40, 50, 10, 4, 30, 1800L, true, v2701EventId = "high_charm"),
                CourseInfo("高阶智力课", 2L, Attr.INTEL, 40, 50, 10, 4, 30, 1800L, true, v2701EventId = "high_intel"),
                CourseInfo("高阶力量课", 3L, Attr.STRENGTH, 40, 50, 10, 4, 30, 1800L, true, v2701EventId = "high_str"),
            ),
            jobs = emptyList(), biscuits = 10, soap = 10,
        )

        // 1) 魅力最高(1200) → 大明星 ??? 无服务端必修课，但图鉴查出《节奏节拍入门》未出鎏金 → 自动跨年级刷节奏节拍入门！
        val rStar = runner.runCareerTickAt(snap, minuteOfDayOverride = 600)
        assertTrue("应自动去刷大明星鎏金课《节奏节拍入门》: $rStar", rStar.startsWith("started:study:"))
        assertEquals("study_1_3_rhythm", startedEvents.last())
        daily.clearPending()

        // 2) 《节奏节拍入门》出鎏金并掉卡失效缓存 → 立刻停止刷它，恢复常规高阶魅力课（绝不死循环）
        rhythmGilded = true
        view.noteCardDrop(
            io.github.juwanhwang.autoqqpet.pet.V2701DroppedCard(
                albumId = "study_1_3", name = "节奏节拍入门", quality = 1103, cardType = 1,
            ),
        )
        val capturedNormal = mutableListOf<Decision>()
        runner.runCareerTickAt(snap, minuteOfDayOverride = 600) { d, _ ->
            capturedNormal += d
            "captured:${d.detail}"
        }
        assertEquals("高阶魅力课", capturedNormal.single().detail)

        // 3) 大明星解锁后，智力最高(1100) → 自动去刷梦境旅人鎏金课《梦境沙盘搭建》
        starOwned = true
        val rDream = runner.runCareerTickAt(snap, minuteOfDayOverride = 600)
        assertTrue("应自动去刷梦境旅人鎏金课《梦境沙盘搭建》: $rDream", rDream.startsWith("started:study:"))
        assertEquals("study_1_3_sand", startedEvents.last())
        daily.clearPending()

        // 4) 梦境旅人解锁后，剩余武术家 → 自动去刷武术家鎏金课《武术站桩入门》
        sandGilded = true
        dreamOwned = true
        view.studyAlbumDetails.clear()
        val rMartial = runner.runCareerTickAt(snap, minuteOfDayOverride = 600)
        assertTrue("应自动去刷武术家鎏金课《武术站桩入门》: $rMartial", rMartial.startsWith("started:study:"))
        assertEquals("study_1_3_zhan", startedEvents.last())
    }
}

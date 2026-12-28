package io.github.juwanhwang.autoqqpet

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.Decision
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.HireFeedPlan
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.SceneOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * 动作二「雇佣大号打工（强约束：雇佣不成功绝不开工）」集成单测：
 *  - 闸门 1：0x9875_1 忙 / 达上限 / 网络失败(st==null) 时绝不发 0x975e_1 开工包，按 2m→3m→5m / 30m / 60s 退避；
 *  - 闸门 2：即使 0x9875_1 放行，0x975e_1 被拒也不换其他好友、绝不降级独自开工、绝不调用 0x9bb3_0；
 *  - other_task 策略：大号不可雇时剥离打工改做学习/冒险，绝不独自打工；
 *  - 冲榜模式自动挂起强约束防卡死；
 *  - 雇佣成功后 feedAfterHire 放行大号（即使大号不在 hire_list 白名单内）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StrictLinkedWorkHireTest {

    class FakeAccount {
        companion object { @JvmField val sMobileQQ = FakeAccount() }
        var uin = "10001"
        fun peekAppRuntime() = this
        fun getCurrentAccountUin() = uin
        fun isLogin() = true
    }

    interface Callback { fun onResult(code: Int, body: ByteArray?, extra: Bundle?) }
    class FakeDelegate {
        companion object { lateinit var reply: (String, ByteArray, Callback) -> Unit }
        fun send(body: ByteArray, name: String, cb: Callback) = reply(name, body, cb)
    }

    private lateinit var ctx: Context
    private lateinit var service: QQPetService
    private lateinit var daily: DailyStore
    private lateinit var policy: FriendPolicy
    private lateinit var friends: FriendManager

    private val workStartPartners = mutableListOf<Pair<Long, String>>() // (scene, partnerUin)
    private val cancelHireCalls = AtomicInteger(0)
    private val feedCalls = mutableListOf<String>()
    private val scheduledDelays = mutableListOf<Pair<Long, String>>()

    private var statusMode: String = "hireable" // hireable | busy | capped | net_error
    private var rejectWorkStart: Boolean = false
    private var rejectWorkMsg: String = "对方宠物正在打工中"

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily_10001", Context.MODE_PRIVATE).edit().clear().commit()
        workStartPartners.clear()
        cancelHireCalls.set(0)
        feedCalls.clear()
        scheduledDelays.clear()
        statusMode = "hireable"
        rejectWorkStart = false
        rejectWorkMsg = "对方宠物正在打工中"
        FakeAccount.sMobileQQ.uin = "10001"

        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> FakeDelegate::class.java
                "mqq.app.MobileQQ" -> FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        FakeDelegate.reply = ::handlePacket
        service = QQPetService(QQPetBridge(loader))
        service.ensurePetId()
        daily = DailyStore(ctx, accountUin = { "10001" })
        policy = FriendPolicy(ctx)
        friends = FriendManager(service, policy, "10001", daily)
    }

    private fun handlePacket(name: String, body: ByteArray, cb: Callback) {
        val req = if (body.isEmpty()) emptyMap() else ProtoBuf.parseMessage(body)
        when (name) {
            Commands.OWN_PROFILE.name -> cb.onResult(0, pb { msg(1) { str(1, "小号宠"); str(5, "10001"); str(8, "alt_pet") } }, null)
            Commands.PK_FRIEND_LIST.name -> cb.onResult(0, pb {
                msg(1) { msg(1) { str(1, "大号宠"); str(5, "88888"); str(8, "main_pet") }; msg(2) { num(1, 88888); str(2, "我的大号") } }
                msg(1) { msg(1) { str(1, "路人宠"); str(5, "22222"); str(8, "other_pet") }; msg(2) { num(1, 22222); str(2, "其他好友") } }
                num(3, 0)
            }, null)
            Commands.FRIEND_STATUS.name -> when (statusMode) {
                "net_error" -> cb.onResult(-1, null, Bundle().apply { putString("data_error_msg", "timeout") })
                "busy" -> cb.onResult(0, pb { msg(1) { num(1, 20); str(6, "对方宠物正在打工，稍后再来吧") } }, null)
                "capped" -> cb.onResult(0, pb { msg(1) { num(1, 20); str(6, "对方宠物今天被雇佣次数已达上限") } }, null)
                "capped_time" -> cb.onResult(0, pb { msg(1) { num(1, 20); str(6, "对方宠物今日被雇时间已达上限") } }, null)
                "capped_duration_full" -> cb.onResult(0, pb { msg(1) { num(1, 20); str(6, "对方宠物今日被雇时长已满") } }, null)
                else -> cb.onResult(0, pb { msg(1) { num(1, 20) } }, null)
            }
            Commands.STORY_STATUS.name -> cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0) } }, null)
            Commands.STORY_START.name -> {
                val scene = ProtoBuf.firstVarint(req, 1)
                val partnerUin = ProtoBuf.firstString(ProtoBuf.sub(req, 4), 2)
                workStartPartners += scene to partnerUin
                if (scene == Proto.SCENE_WORK && rejectWorkStart) {
                    cb.onResult(135042, null, Bundle().apply { putString("data_error_msg", rejectWorkMsg) })
                    return
                }
                val prefix = if (scene == Proto.SCENE_SCHOOL) "6100" else "6400"
                cb.onResult(0, pb { str(1, "${prefix}_test_story_${workStartPartners.size}") }, null)
            }
            Commands.HIRE_CANCEL.name -> {
                cancelHireCalls.incrementAndGet()
                cb.onResult(0, ByteArray(0), null)
            }
            Commands.DISPLAY.name -> cb.onResult(0, pb {
                val value = 60f + 10f * feedCalls.size
                msg(1) { msg(2) { raw(ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(0x1d).putFloat(value).array()) } }
            }, null)
            Commands.FEED_TIMES.name -> cb.onResult(0, pb { msg(4) { num(1, 10); str(4, Proto.BISCUIT_FOOD_ID) } }, null)
            Commands.FEED.name -> {
                feedCalls += ProtoBuf.firstString(req, 1)
                cb.onResult(0, ByteArray(0), null)
            }
            else -> cb.onResult(0, ByteArray(0), null)
        }
    }

    private fun testScheduler() = object : Scheduler {
        override fun scheduleAt(wallMillis: Long, tag: String) {
            scheduledDelays += (wallMillis - System.currentTimeMillis()).coerceAtLeast(0L) to tag
        }
        override fun scheduleAfter(delayMillis: Long, tag: String) {
            scheduledDelays += delayMillis to tag
        }
    }

    private fun sampleSnapshot(withCourse: Boolean = false): Snapshot {
        val rawJob = SceneOption("高级打工", 101L, true, duration = "60分钟")
        val job = JobInfo(
            name = "高级打工",
            careerType = 1L,
            subEventType = 101L,
            income = 200,
            incomeKnown = true,
            points = 30,
            staminaCost = 10,
            cleanCost = 10,
            durationMin = 60,
            durationSec = 3600L,
            credit = 30,
            canDo = true,
        )
        val rawCourses = if (withCourse) listOf(SceneOption("力量课", 201L, true, duration = "45分钟")) else emptyList()
        val courses = if (withCourse) {
            listOf(
                CourseInfo(
                    name = "力量课",
                    subEventType = 201L,
                    attr = Attr.STRENGTH,
                    attrGain = 20,
                    fee = 50,
                    staminaCost = 10,
                    cleanCost = 10,
                    durationMin = 45,
                    durationSec = 2700L,
                    canDo = true,
                ),
            )
        } else emptyList()
        return Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = courses, jobs = listOf(job),
            biscuits = 10, soap = 10,
            rawCourses = rawCourses, rawJobs = listOf(rawJob),
        )
    }

    @Test
    fun gate1BlocksWhenMainBusyOrNetworkErrorWithSteppedBackoffAndZeroSoloStart() {
        val cfg = RunnerConfig(
            workFirst = true,
            pkOn = false,
            sparkOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            encourageTimes = 0,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = false,
            linkPkLoseOn = false,
            linkWorkHireOn = true,
            linkWorkWaitPolicy = AccountLinkPolicy.WAIT_POLICY_WAIT,
            linkWorkCapFallback = false,
        )
        val view = RunnerView()
        val alerts = Alerts()
        val runner = AutoRunner(service, daily, friends, policy, testScheduler(), cfg, {}, alerts, view)
        val snap = sampleSnapshot()
        val dec = Decision(Kind.WORK, "高级打工", "test", sub = 101L)

        // 1. 0x9875_1 报大号忙：连跑 3 次，0 发 0x975e_1，退避 2m → 3m → 5m
        statusMode = "busy"
        val r1 = runner.startMain(dec, snap)
        val r2 = runner.startMain(dec, snap)
        val r3 = runner.startMain(dec, snap)
        assertTrue(r1.startsWith("link-work-wait:"))
        assertTrue(r2.startsWith("link-work-wait:"))
        assertTrue(r3.startsWith("link-work-wait:"))
        assertTrue("闸门 1 拦下后绝不允许发任何 0x975e_1 包", workStartPartners.isEmpty())
        assertEquals(0, cancelHireCalls.get())
        assertEquals("waiting", view.activity)
        assertTrue(view.activityText.contains("等待雇佣大号「大号」打工"))
        assertTrue("第 1 次退避应约 2m", scheduledDelays[0].first in 110_000L..145_000L)
        assertTrue("第 2 次退避应约 3m", scheduledDelays[1].first in 170_000L..215_000L)
        assertTrue("第 3 次退避应约 5m", scheduledDelays[2].first in 290_000L..345_000L)

        // 2. 0x9875_1 读失败(st==null)：闸门 1 必须拦截（不同于普通 hirePlan 放行），0 发 0x975e_1，60s 后重试
        scheduledDelays.clear()
        statusMode = "net_error"
        val rNet = runner.startMain(dec, snap)
        assertTrue(rNet.startsWith("link-work-wait:"))
        assertTrue("网络读失败时绝不可盲目发开工包", workStartPartners.isEmpty())
        assertTrue("网络错误应约 60s 重试", scheduledDelays[0].first in 50_000L..80_000L)

        // 3. 0x9875_1 报上限：记 link_work_main_capped=1，挂 INFO 提醒（绝不推系统通知），30m 重试
        scheduledDelays.clear()
        statusMode = "capped"
        val rCap = runner.startMain(dec, snap)
        assertTrue(rCap.startsWith("link-work-wait:"))
        assertTrue(workStartPartners.isEmpty())
        assertEquals(1, daily.count(AccountLinkPolicy.KEY_WORK_MAIN_CAPPED))
        assertTrue(alerts.get(Alerts.LINK_WAIT)?.level == Alerts.Level.INFO)
        assertNull("联动等待提示绝不能升为 ACTION 推系统通知", alerts.legacyText())
        assertTrue("达上限应 30m 探一次", scheduledDelays[0].first >= 25 * 60_000L)
    }

    @Test
    fun gate2RejectNeverFallsBackToOtherFriendOrSoloAndNeverCallsCancelHire() {
        val cfg = RunnerConfig(
            workFirst = true,
            autoHireFriend = true,
            pkOn = false,
            sparkOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            encourageTimes = 0,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = false,
            linkPkLoseOn = false,
            linkWorkHireOn = true,
            linkWorkWaitPolicy = AccountLinkPolicy.WAIT_POLICY_WAIT,
            linkWorkCapFallback = false,
        )
        val runner = AutoRunner(service, daily, friends, policy, testScheduler(), cfg, {}, Alerts(), RunnerView())
        statusMode = "hireable"
        rejectWorkStart = true
        rejectWorkMsg = "对方宠物无法继续被雇佣"

        val res = runner.startMain(Decision(Kind.WORK, "高级打工", "test", sub = 101L), sampleSnapshot())
        assertTrue(res.startsWith("link-work-wait:"))
        // 红线：仅对指定大号发了 1 包，绝不换 22222、绝不发空 partner 独自开工、绝不调 0x9bb3_0
        assertEquals(listOf(Proto.SCENE_WORK to "88888"), workStartPartners)
        assertEquals(0, cancelHireCalls.get())
        assertEquals(1, daily.count(AccountLinkPolicy.KEY_WORK_MAIN_CAPPED))
    }

    @Test
    fun otherTaskPolicyStripsJobsAndSwitchesToStudyNeverSoloWork() {
        val cfg = RunnerConfig(
            workFirst = false,
            pkOn = false,
            sparkOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            encourageTimes = 0,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = false,
            linkPkLoseOn = false,
            linkWorkHireOn = true,
            linkWorkWaitPolicy = AccountLinkPolicy.WAIT_POLICY_OTHER_TASK,
        )
        val runner = AutoRunner(service, daily, friends, policy, testScheduler(), cfg, {}, Alerts(), RunnerView())
        statusMode = "busy"

        val res = runner.startMain(Decision(Kind.WORK, "高级打工", "test", sub = 101L), sampleSnapshot(withCourse = true))
        assertTrue("应切换为学习，实际=$res", res.startsWith("started:study:"))
        assertEquals(listOf(Proto.SCENE_SCHOOL to ""), workStartPartners)
        assertTrue("绝不能独自开工打工", workStartPartners.none { it.first == Proto.SCENE_WORK })
    }

    @Test
    fun rankModeSuspendsStrictLinkedWorkHireToPreventStall() {
        val cfg = RunnerConfig(
            rankMode = true,
            pkOn = false,
            sparkOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            encourageTimes = 0,
            linkOn = true,
            linkMainUin = "88888",
            linkWorkHireOn = true,
        )
        val runner = AutoRunner(service, daily, friends, policy, testScheduler(), cfg, {}, Alerts(), RunnerView())
        assertNull(runner.effectiveStrictWorkMainUin())
        statusMode = "busy"
        val res = runner.startMain(Decision(Kind.WORK, "高级打工", "test", sub = 101L), sampleSnapshot())
        assertTrue("冲榜模式应直接独自开工防卡死，实际=$res", res.startsWith("started:work:"))
        assertEquals(listOf(Proto.SCENE_WORK to ""), workStartPartners)
    }

    @Test
    fun strictLinkedWorkSuccessCountsAndAllowsFeedAfterHireEvenWhenMainNotInHireList() {
        // 雇佣名单设为白名单且只含路人 22222（不含大号 88888）：联动雇大号成功后 feedAfterHire 仍须放行大号！
        policy.setHireListMode(FriendPolicy.MODE_WL)
        policy.setHireList(listOf("22222"))
        val cfg = RunnerConfig(
            workFirst = true,
            autoHireFriend = false,
            pkOn = false,
            sparkOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            hireFeed = HireFeedPlan(mode = "fixed", count = 1),
            encourageTimes = 0,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = false,
            linkPkLoseOn = false,
            linkWorkHireOn = true,
        )
        val runner = AutoRunner(service, daily, friends, policy, testScheduler(), cfg, {}, Alerts(), RunnerView())
        statusMode = "hireable"
        val res = runner.startMain(Decision(Kind.WORK, "高级打工", "test", sub = 101L), sampleSnapshot())
        assertTrue(res.startsWith("started:work:"))
        assertEquals(listOf(Proto.SCENE_WORK to "88888"), workStartPartners)
        assertEquals(0, cancelHireCalls.get())
        assertEquals(1, daily.count(AccountLinkPolicy.KEY_WORK_HIRE_DONE))
        assertEquals(listOf("88888"), feedCalls)
    }

    @Test
    fun mainCapFallbackAllowsNormalPlanOnTimeOrCountCapWhileBusyStillBlocksStrictly() {
        val cfg = RunnerConfig(
            workFirst = true,
            autoHireFriend = false,
            pkOn = false,
            sparkOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            encourageTimes = 0,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = false,
            linkPkLoseOn = false,
            linkWorkHireOn = true,
            linkWorkWaitPolicy = AccountLinkPolicy.WAIT_POLICY_WAIT,
            linkWorkCapFallback = true, // 默认开启
        )
        val alerts = Alerts()
        val runner = AutoRunner(service, daily, friends, policy, testScheduler(), cfg, {}, alerts, RunnerView())
        val snap = sampleSnapshot()
        val dec = Decision(Kind.WORK, "高级打工", "test", sub = 101L)

        // 1. 大号只是暂忙：即使开启「大号达上限后按原计划跑」，仍必须严格拦截等待，绝不独自打工
        statusMode = "busy"
        val rBusy = runner.startMain(dec, snap)
        assertTrue("大号暂忙时必须仍严格等待，实际=$rBusy", rBusy.startsWith("link-work-wait:"))
        assertTrue(workStartPartners.isEmpty())
        assertEquals("88888", runner.effectiveStrictWorkMainUin())

        // 2. 大号因被雇时间上限不可雇（闸门 1）：记上限 UIN、挂 INFO 提醒，立刻放行小号按原计划跑
        statusMode = "capped_time"
        val rCap = runner.startMain(dec, snap)
        assertTrue("大号达时间上限应立即按原计划开工，实际=$rCap", rCap.startsWith("started:work:"))
        assertEquals(listOf(Proto.SCENE_WORK to ""), workStartPartners)
        assertEquals("88888", daily.workMainCappedUin())
        assertTrue(alerts.get(Alerts.LINK_WAIT)?.level == Alerts.Level.INFO)
        assertNull("上限放行提示绝不升为 ACTION 系统通知", alerts.legacyText())
        // 后续同日内 effectiveStrictWorkMainUin 直接返回 null（不再反复探查已上限大号）
        assertNull(runner.effectiveStrictWorkMainUin())

        // 3. 盘中把目标大号换成 22222：不会误把新大号当成已上限
        val cfgSwitched = cfg.copy(linkMainUin = "22222", linkMainName = "二号大号")
        val runner2 = AutoRunner(service, daily, friends, policy, testScheduler(), cfgSwitched, {}, Alerts(), RunnerView())
        assertEquals("22222", runner2.effectiveStrictWorkMainUin())
    }

    @Test
    fun gate2DurationCapRejectFallsBackToNormalPlanWhileTransientRejectStillBlocks() {
        val cfg = RunnerConfig(
            workFirst = true,
            autoHireFriend = false,
            pkOn = false,
            sparkOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
            encourageTimes = 0,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = false,
            linkPkLoseOn = false,
            linkWorkHireOn = true,
            linkWorkWaitPolicy = AccountLinkPolicy.WAIT_POLICY_WAIT,
            linkWorkCapFallback = true,
        )
        val runner = AutoRunner(service, daily, friends, policy, testScheduler(), cfg, {}, Alerts(), RunnerView())
        val snap = sampleSnapshot()
        val dec = Decision(Kind.WORK, "高级打工", "test", sub = 101L)

        // 1. 闸门 2 瞬态忙碌拒单：必须拦截，绝不降级独自开工
        statusMode = "hireable"
        rejectWorkStart = true
        rejectWorkMsg = "对方宠物正在打工中"
        val rBusy = runner.startMain(dec, snap)
        assertTrue("闸门 2 瞬态忙拒单绝不可放行独自打工，实际=$rBusy", rBusy.startsWith("link-work-wait:"))
        assertEquals(listOf(Proto.SCENE_WORK to "88888"), workStartPartners)

        // 2. 闸门 2 返回时间/时长上限拒单：标记大号今日已上限并立即改走小号原计划开工
        workStartPartners.clear()
        rejectWorkStart = true
        rejectWorkMsg = "对方今日被雇时长已满，明天再来"
        // 仅雇大号这一发会被拒，重走原计划（partnerUin 为空）模拟服务端放行
        FakeDelegate.reply = { name, body, cb ->
            if (name == Commands.STORY_START.name) {
                val req = ProtoBuf.parseMessage(body)
                val scene = ProtoBuf.firstVarint(req, 1)
                val partnerUin = ProtoBuf.firstString(ProtoBuf.sub(req, 4), 2)
                workStartPartners += scene to partnerUin
                if (partnerUin == "88888") {
                    cb.onResult(135042, null, Bundle().apply { putString("data_error_msg", rejectWorkMsg) })
                } else {
                    cb.onResult(0, pb { str(1, "6400_fallback_ok") }, null)
                }
            } else {
                handlePacket(name, body, cb)
            }
        }
        val rCap = runner.startMain(dec, snap)
        assertTrue("闸门 2 确认大号达时长上限后应立即按原计划开工，实际=$rCap", rCap.startsWith("started:work:"))
        assertEquals(listOf(Proto.SCENE_WORK to "88888", Proto.SCENE_WORK to ""), workStartPartners)
        assertEquals("88888", daily.workMainCappedUin())
        assertNull(runner.effectiveStrictWorkMainUin())
    }
}

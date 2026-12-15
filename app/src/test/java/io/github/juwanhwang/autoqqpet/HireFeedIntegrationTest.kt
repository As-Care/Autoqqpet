package io.github.juwanhwang.autoqqpet

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.Decision
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.HireFeedPlan
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.SceneOption
import io.github.juwanhwang.autoqqpet.pet.TaskManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 本地模拟 QQ 回包，验证从开工、记账到好友喂食的实际调用链。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HireFeedIntegrationTest {
    class Account {
        companion object { @JvmField val sMobileQQ = Account() }
        var uin = "111"
        fun peekAppRuntime() = this
        fun getCurrentAccountUin() = uin
        fun isLogin() = true
    }

    interface Callback { fun onResult(code: Int, body: ByteArray?, extra: Bundle?) }
    class FakeDelegate {
        companion object { lateinit var reply: (String, ByteArray, Callback) -> Unit }
        fun send(body: ByteArray, name: String, cb: Callback) = reply(name, body, cb)
    }

    private val hired = "222" to "friend-pet"
    private val feeds = mutableListOf<Triple<String, String, String>>()
    private val starts = mutableListOf<String>()
    private var tired = false
    private var switchOnStockRead = false
    private lateinit var service: QQPetService
    private lateinit var daily: DailyStore
    private lateinit var policy: FriendPolicy
    private lateinit var friends: FriendManager

    @Before fun setup() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        for (name in listOf("autoqqpet_friends", "autoqqpet_daily")) {
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> FakeDelegate::class.java
                "mqq.app.MobileQQ" -> Account::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        Account.sMobileQQ.uin = "111"
        FakeDelegate.reply = ::reply
        service = QQPetService(QQPetBridge(loader))
        service.ensurePetId()
        daily = DailyStore(ctx)
        policy = FriendPolicy(ctx)
        friends = FriendManager(service, policy, "111", daily)
    }

    private fun reply(name: String, body: ByteArray, cb: Callback) {
        val request = ProtoBuf.parseMessage(body)
        val response = when (name) {
            Commands.OWN_PROFILE.name -> pb { msg(1) { str(5, "111"); str(8, "mine") } }
            Commands.OUTDOOR_OVERVIEW.name -> pb { msg(1) { str(1, "职业"); num(20, 1) } }
            Commands.SCENE_CATALOG.name -> pb { msg(1) { str(1, "任务"); str(7, "10分钟"); num(50, 1); num(52, 5) } }
            Commands.STORY_START.name -> {
                val partner = ProtoBuf.firstString(ProtoBuf.sub(request, 4), 2)
                starts += partner
                if (tired && partner.isNotEmpty()) {
                    cb.onResult(1, null, Bundle().apply { putString("data_error_msg", "无法继续被雇佣") })
                    return
                }
                pb { str(1, "work-1") }
            }
            Commands.DISPLAY.name -> pb {
                val value = 60f + 10f * feeds.size
                msg(1) { msg(2) { raw(ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(0x1d).putFloat(value).array()) } }
            }
            Commands.FEED_TIMES.name -> {
                if (switchOnStockRead) Account.sMobileQQ.uin = "333"
                pb { msg(4) { num(1, 6); str(4, Proto.BISCUIT_FOOD_ID) } }
            }
            Commands.FEED.name -> {
                feeds += Triple(ProtoBuf.firstString(request, 1), ProtoBuf.firstString(request, 4), ProtoBuf.firstString(request, 11))
                byteArrayOf()
            }
            else -> pb { num(100, 1) }
        }
        cb.onResult(0, response, null)
    }

    @Test fun automaticReuseFeedsDespiteExhaustedFriendCareAndDoesNotSpendItAgain() {
        assertTrue(policy.tryAcquire("fcare", 1))
        policy.setActiveHire(hired.first, hired.second)
        val config = RunnerConfig(autoHireFriend = true, hireFeed = HireFeedPlan("fixed"),
            friendCareOn = false, friendCareMaxPerDay = 1, encourageTimes = 0)
        val scheduler = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        }
        val runner = AutoRunner(service, daily, friends, policy, scheduler, config, {})
        val snap = Snapshot(500, 100, 100, 0, emptyList(), emptyList(), 6, 0,
            rawJobs = listOf(SceneOption("任务", 5, true)))
        fun start() = runner.startMain(Decision(Kind.WORK, "任务", "", 5), snap)
        assertTrue(start().startsWith("started:"))
        assertEquals("work-1", daily.pendingId())
        assertEquals(listOf(Triple("222", "friend-pet", Proto.BISCUIT_FOOD_ID)), feeds)
        assertEquals(1, policy.dayCount("fcare"))
        assertEquals(0, daily.count("friend_care"))
        assertEquals(1, daily.count("hire"))
        daily.clearPending()
        assertTrue(start().startsWith("started:")) // 重复的同一条 storyId
        assertEquals(1, feeds.size)
        assertEquals(1, daily.count("hire"))
    }

    @Test fun tiredFriendFallsBackToSoloWithoutReportingAHire() {
        tired = true
        val reported = mutableListOf<Pair<String, String>>()
        assertEquals("work-1", TaskManager(service) { reported += it }.work(hired))
        assertEquals(listOf("222", ""), starts)
        assertTrue(reported.isEmpty())
    }

    @Test fun manualAdventureReportsActualHireOnce() {
        val reported = mutableListOf<Pair<String, String>>()
        assertEquals("work-1", TaskManager(service) { reported += it }.adventure(hired = hired))
        assertEquals(listOf(hired), reported)
    }

    @Test fun switchBeforeWriteStopsEvenIfTheBalanceWasEnough() {
        switchOnStockRead = true
        friends.feedAfterHire(hired, service.session.boundCareerOwner(), HireFeedPlan("target"))
        assertEquals("333", Account.sMobileQQ.uin)
        assertTrue(feeds.isEmpty())
    }

    @Test fun turningOffWhileFeedingStopsTheNextBiscuit() {
        val plan = HireFeedPlan("fixed", count = 3)
        val manager = FriendManager(service, policy, "111", daily,
            hireFeedCurrent = { feeds.isEmpty() })
        manager.feedAfterHire(hired, service.session.boundCareerOwner(), plan)
        assertEquals(1, feeds.size)
    }
}

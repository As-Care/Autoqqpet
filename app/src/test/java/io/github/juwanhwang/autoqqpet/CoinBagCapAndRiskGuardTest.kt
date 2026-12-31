package io.github.juwanhwang.autoqqpet

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.SideTasks
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * 福袋每日上限（`code=135098 今天开袋次数已达上限`）与安全/频控防重复请求熔断集成回归单测。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoinBagCapAndRiskGuardTest {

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
    private val logs = mutableListOf<String>()

    private val poolReads = AtomicInteger(0)
    private val ownEventReads = AtomicInteger(0)
    private val snatchCalls = mutableListOf<String>()
    private var friendBags = listOf<Triple<Long, String, String>>() // (uin, nick, bagId)
    private var ownBagIds = listOf<String>()
    private var snatchReply: (String) -> Triple<Int, ByteArray?, Bundle?> = { _ -> Triple(0, okSnatchBody(50L), null) }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily_10001", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily_20002", Context.MODE_PRIVATE).edit().clear().commit()
        SideTasks.resetForTestHelper()
        logs.clear()
        poolReads.set(0)
        ownEventReads.set(0)
        snatchCalls.clear()
        friendBags = listOf(
            Triple(20001L, "好友A", "6400-bag-a"),
            Triple(20002L, "好友B", "6400-bag-b"),
            Triple(20003L, "好友C", "6400-bag-c"),
            Triple(20004L, "好友D", "6400-bag-d"),
        )
        ownBagIds = emptyList()
        snatchReply = { _ -> Triple(0, okSnatchBody(50L), null) }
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
        daily = DailyStore(ctx, accountUin = { FakeAccount.sMobileQQ.uin })
        policy = FriendPolicy(ctx)
        friends = FriendManager(service, policy, "10001", daily, log = { logs += it })
        friends.coinBagSleep = { _, _ -> }
    }

    @After
    fun tearDown() {
        SideTasks.resetForTestHelper()
    }

    private fun okSnatchBody(gold: Long): ByteArray = pb {
        msg(1) {
            msg(3) { str(2, "5个福袋共 200 金币，已领1个") }
        }
        msg(2) {
            str(2, "self_pet")
            num(4, gold)
            num(5, 1)
        }
    }

    private fun handlePacket(name: String, body: ByteArray, cb: Callback) {
        val req = if (body.isEmpty()) emptyMap() else ProtoBuf.parseMessage(body)
        when (name) {
            Commands.OWN_PROFILE.name -> cb.onResult(
                0,
                pb { msg(1) { str(1, "自宠"); str(5, FakeAccount.sMobileQQ.uin); str(8, "self_pet") } },
                null,
            )
            Commands.PK_FRIEND_LIST.name -> {
                poolReads.incrementAndGet()
                val page = pb {
                    for ((u, nick, bag) in friendBags) {
                        msg(1) {
                            msg(1) { str(1, nick); str(8, "pet_$u") }
                            msg(2) { num(1, u); str(2, nick) }
                            msg(21) { str(1, bag) }
                        }
                    }
                    num(3, 0)
                }
                cb.onResult(0, page, null)
            }
            Commands.HOME_EVENTS.name -> {
                ownEventReads.incrementAndGet()
                val resp = pb {
                    for (bag in ownBagIds) {
                        msg(1) {
                            num(1, 14)
                            bytes(2, pb {
                                str(1, bag)
                                num(5, 1)
                                num(31, 0)
                            })
                        }
                    }
                }
                cb.onResult(0, resp, null)
            }
            Commands.COIN_BAG_LIST.name -> {
                val bagId = ProtoBuf.firstString(req, 3)
                snatchCalls += bagId
                val (code, resp, extra) = snatchReply(bagId)
                cb.onResult(code, resp, extra)
            }
            else -> cb.onResult(0, ByteArray(0), null)
        }
    }

    private fun rejectReply(code: Int, msg: String): Triple<Int, ByteArray?, Bundle?> =
        Triple(code, null, Bundle().apply { putString("data_error_msg", msg) })

    private fun coinBagOnlyConfig(everyMin: Int = 3): RunnerConfig = RunnerConfig(
        coinBagOn = true,
        coinBagMaxPerDay = -1,
        coinBagEveryMin = everyMin,
        checkinFoodOn = false,
        svipGiftOn = false,
        diaryLikeOn = false,
        dailyItemOn = false,
        adGiftOn = false,
        mailClaimOn = false,
        mailCheckOn = false,
        attrReadOn = false,
        expReadOn = false,
        hiredPollOn = false,
        jobAutoUnlockOn = false,
        sparkOn = false,
        sparkReturnOn = false,
        sparkRemindOn = false,
        sparkTonightOn = false,
        patOn = false,
        friendCareOn = false,
        friendOneClickOn = false,
    )

    @Test
    fun code135098ImmediatelyBreaksRoundAndStopsFurtherScanningForToday() {
        snatchReply = { _ -> rejectReply(135098, "今天开袋次数已达上限") }

        val opened = friends.coinBagRound(cap = -1, perRound = 8)
        assertEquals(0, opened)
        // 4 个带袋好友里第 1 个命中 135098 立刻中止，其余 3 个绝不发包
        assertEquals(listOf("6400-bag-a"), snatchCalls)
        assertTrue(daily.isFriendCoinBagCappedToday())
        assertTrue(policy.isFriendCoinBagCappedToday("10001"))
        assertTrue(friends.isFriendCoinBagCappedToday())
        assertFalse(friends.isOwnCoinBagCappedToday())

        // SideTasks 立刻停止唤醒扫福袋，不再出现“175s 后扫福袋”
        val sideTasks = SideTasks(service, daily, friends, coinBagOnlyConfig(), RunnerView(), Alerts(), log = {})
        assertEquals(Long.MAX_VALUE, sideTasks.coinBagWaitMs())

        // 即使再次跑 runDue / coinBagRound，也不再拉好友栏（0x985d_0），也不再发拆袋（0x9d71_0）
        val poolBefore = poolReads.get()
        sideTasks.runDue()
        assertEquals(poolBefore, poolReads.get())
        assertEquals(1, snatchCalls.size)

        friends.coinBagRound(cap = -1, perRound = 8)
        assertEquals(poolBefore, poolReads.get())
        assertEquals(1, snatchCalls.size)
    }

    @Test
    fun ownCoinBagStillAllowedOnceAfterFriendCapAndStopsCompletelyIfOwnHits135098() {
        // 先让好友福袋触发 135098
        snatchReply = { _ -> rejectReply(135098, "今天开袋次数已达上限") }
        friends.coinBagRound(cap = -1)
        assertTrue(friends.isFriendCoinBagCappedToday())
        assertFalse(friends.isOwnCoinBagCappedToday())

        // 宠物结算带回自家福袋：若服务端也回 135098，则连自家福袋也当日彻底熔断
        ownBagIds = listOf("6400-own-1", "6400-own-2")
        snatchCalls.clear()
        ownEventReads.set(0)
        friends.claimOwnCoinBags(cap = -1)
        assertEquals(listOf("6400-own-1"), snatchCalls)
        assertTrue(friends.isOwnCoinBagCappedToday())
        assertTrue(daily.isOwnCoinBagCappedToday())

        // 再调用 claimOwnCoinBags：连 0x9acb_0 都不再发
        val readsBefore = ownEventReads.get()
        friends.claimOwnCoinBags(cap = -1)
        assertEquals(readsBefore, ownEventReads.get())
        assertEquals(1, snatchCalls.size)
    }

    @Test
    fun singleBag135093DoesNotCapTodayAndContinuesNextFriend() {
        snatchReply = { bag ->
            if (bag == "6400-bag-a") rejectReply(135093, "来晚一步，福袋被领完了")
            else Triple(0, okSnatchBody(66L), null)
        }
        val opened = friends.coinBagRound(cap = -1, perRound = 8)
        assertEquals(3, opened)
        assertEquals(listOf("6400-bag-a", "6400-bag-b", "6400-bag-c", "6400-bag-d"), snatchCalls)
        assertFalse(friends.isFriendCoinBagCappedToday())
        assertTrue(policy.bagSeen("6400-bag-a"))
    }

    @Test
    fun severeRiskControlBreaksImmediatelyCoolsDownTwoHoursThenCapsOnSecondHit() {
        snatchReply = { _ -> rejectReply(10099, "账号触发安全封控限制，请稍后再试") }
        friends.coinBagRound(cap = -1, perRound = 8)
        // 首次命中严重安全风控：立刻中止，不轰炸剩余 3 个好友
        assertEquals(listOf("6400-bag-a"), snatchCalls)
        val wait1 = friends.coinBagBackoffWaitMs()
        assertTrue("应进入 2 小时严重风控冷却，实际 ${wait1}ms", wait1 in (118 * 60_000L)..(120 * 60_000L + 5_000L))

        val sideTasks = SideTasks(service, daily, friends, coinBagOnlyConfig(), RunnerView(), Alerts(), log = {})
        assertTrue("冷却期内不应 3 分钟唤醒扫福袋", sideTasks.coinBagWaitMs() >= 118 * 60_000L)

        // 冷却期内再次调 coinBagRound 应直接零发包跳过
        val poolBefore = poolReads.get()
        friends.coinBagRound(cap = -1, perRound = 8)
        assertEquals(poolBefore, poolReads.get())
        assertEquals(1, snatchCalls.size)

        // 同日第 2 次命中严重风控：直接当日熔断停扫
        val secondWait = policy.noteCoinBagBackoff(System.currentTimeMillis(), "10001", severe = true)
        assertEquals(Long.MAX_VALUE, secondWait)
        assertEquals(Long.MAX_VALUE, sideTasks.coinBagWaitMs())
        assertTrue(policy.isFriendCoinBagCappedToday("10001"))
        assertTrue(policy.isOwnCoinBagCappedToday("10001"))
    }

    @Test
    fun twoConsecutiveTransientRejectionsBreakRoundWithBackoff() {
        snatchReply = { _ -> rejectReply(10001, "系统繁忙请稍后重试") }
        friends.coinBagRound(cap = -1, perRound = 8)
        // 4 个好友福袋，连续 2 次瞬态失败立刻停本轮，绝不连打第 3、4 个
        assertEquals(listOf("6400-bag-a", "6400-bag-b"), snatchCalls)
        assertFalse(policy.bagSeen("6400-bag-a"))
        val wait = friends.coinBagBackoffWaitMs()
        assertTrue("应进入 10 分钟瞬态防刷包冷却，实际 ${wait}ms", wait in (9 * 60_000L)..(10 * 60_000L + 5_000L))
    }

    @Test
    fun friendCapIsIsolatedAcrossAccountsAndSurvivesStoreRestore() {
        snatchReply = { _ -> rejectReply(135098, "今天开袋次数已达上限") }
        friends.coinBagRound(cap = -1)
        assertTrue(friends.isFriendCoinBagCappedToday())

        // 切换到另一个 QQ 账号：不应受 10001 的上限影响
        FakeAccount.sMobileQQ.uin = "20002"
        assertFalse(daily.isFriendCoinBagCappedToday())
        assertFalse(policy.isFriendCoinBagCappedToday("20002"))
        assertFalse(friends.isFriendCoinBagCappedToday())

        // 切回 10001 并模拟主存回灌旧一天备份：不能抹掉今日已达上限标记
        FakeAccount.sMobileQQ.uin = "10001"
        val staleBackup = JSONObject()
            .put("${FriendPolicy.KEY_COINBAG_FRIEND_CAPPED}_10001", (Day.today() - 1).toString())
        policy.adoptFriends(staleBackup)
        assertTrue(policy.isFriendCoinBagCappedToday("10001"))
    }

    @Test
    fun pokeRejectionClassifiesRiskControlAsRateLimitBackoff() {
        assertEquals(
            FriendManager.PokeRejectKind.TRANSIENT_RATE_LIMIT,
            FriendManager.classifyPokeRejection(10099, "触发安全风控，请稍后再试"),
        )
        assertEquals(
            FriendManager.PokeRejectKind.TRANSIENT_RATE_LIMIT,
            FriendManager.classifyPokeRejection(10099, "账号异常暂被封控"),
        )
    }

    @Test
    fun coinBagBlacklistSkipsSelectedFriendsAndWhitelistClaimsOnlySelectedFriends() {
        // 1) 黑名单模式：选中的 20001 / 20003 不抢，其余好友与自己名下的福袋照常领
        ownBagIds = listOf("6400-bag-own")
        policy.setCoinBagListMode(FriendPolicy.MODE_BL)
        policy.setCoinBagList(listOf("20001", "20003"))
        val openedBl = friends.coinBagRound(cap = -1, perRound = 8)
        assertEquals(3, openedBl)
        assertEquals(listOf("6400-bag-own", "6400-bag-b", "6400-bag-d"), snatchCalls)

        // 2) 白名单模式：只抢选中的 20001 / 20003，未选中的不抢（自己名下的新福袋仍照常领）
        snatchCalls.clear()
        ownBagIds = listOf("6400-bag-own-2")
        policy.setCoinBagListMode(FriendPolicy.MODE_WL)
        policy.setCoinBagList(listOf("20001", "20003"))
        val openedWl = friends.coinBagRound(cap = -1, perRound = 8)
        assertEquals(3, openedWl)
        assertEquals(listOf("6400-bag-own-2", "6400-bag-a", "6400-bag-c"), snatchCalls)
    }
}

private fun SideTasks.Companion.resetForTestHelper() {
    resetDueForTest()
}

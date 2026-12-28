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
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.service.FriendApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * 动作一（雇大号当保镖 PK）+ 动作三（每天输 3 次给大号 PK）+ 双层防拉黑 + 误赢熔断集成单测：
 *  - 雇大号 PK：查 0x985d_0(source=7)、发 0x975e_1(6900) 带原始字符串 f5=mainPetId、排除 self & main、按 max(self, main) 选敌、
 *    独立于 pk_on、绝不调 0x9bb3_0、同步计入每日 PK 次数、识别 135030..135099 记当日上限；
 *  - 送败 PK：绕过 pk_max/pk_margin/pk_list/自动拉黑，仅凭结算称号 .1.18.8 判输赢（不看金币），双层防拉黑绝不拉黑大号；
 *  - 误赢死循环熔断：连赢 3 场停止送败并挂 INFO 提醒（绝不推系统通知）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PkLoseAntiBlacklistTest {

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

    private val pkStarts = mutableListOf<Triple<String, String, String>>() // (oppUin, oppPetId, f5Bodyguard)
    private val cancelHireCalls = AtomicInteger(0)
    private var source7Calls = 0
    private var pkOutcomeTitle = "惜败"
    private var pkStartRejectCode = 0
    private var pkStartRejectMsg = ""
    private var guardStatusDesc = ""
    private var guardHireGold = 250L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily_10001", Context.MODE_PRIVATE).edit().clear().commit()
        pkStarts.clear()
        cancelHireCalls.set(0)
        source7Calls = 0
        pkOutcomeTitle = "惜败"
        pkStartRejectCode = 0
        pkStartRejectMsg = ""
        guardStatusDesc = ""
        guardHireGold = 250L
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
        friends = FriendManager(service, policy, "10001", daily, pkBlacklistOnLoss = { true })
        friends.pkSettleSleep = { _, _ -> } // 单测免睡 10 秒
    }

    private fun handlePacket(name: String, body: ByteArray, cb: Callback) {
        val req = if (body.isEmpty()) emptyMap() else ProtoBuf.parseMessage(body)
        when (name) {
            Commands.OWN_PROFILE.name -> cb.onResult(0, pb { msg(1) { str(1, "小号宠"); str(5, "10001"); str(8, "alt_pet") } }, null)
            Commands.JOB_TREE.name -> {
                val petId = ProtoBuf.firstString(req, 1)
                // 小号战力仅 300，大号战力 10000，对手战力 7000（高于小号，但 ≤ 大号 10000 × 83% = 8300）
                val attrs = when (petId) {
                    "alt_pet" -> "力量100/0 智力100/0 魅力100/0"
                    "main_pet" -> "力量3000/0 智力3000/0 魅力4000/0"
                    else -> "力量2000/0 智力2500/0 魅力2500/0"
                }
                cb.onResult(0, pb { msg(1) { str(3, attrs) } }, null)
            }
            Commands.PK_FRIEND_LIST.name -> {
                val source = ProtoBuf.firstVarint(req, 2).toInt()
                if (source == FriendApi.SOURCE_PK_GUARD) {
                    source7Calls++
                    cb.onResult(0, pb {
                        msg(1) {
                            msg(1) { str(1, "大号宠"); str(5, "88888"); str(8, "main_pet") }
                            msg(2) { num(1, 88888); str(2, "我的大号") }
                            if (guardStatusDesc.isNotEmpty()) str(7, guardStatusDesc)
                            msg(14) { num(4, 10000) }
                            num(15, guardHireGold)
                        }
                        num(3, 0)
                    }, null)
                } else {
                    cb.onResult(0, pb {
                        msg(1) { msg(1) { str(1, "大号宠"); str(5, "88888"); str(8, "main_pet") }; msg(2) { num(1, 88888); str(2, "我的大号") }; msg(14) { num(4, 10000) } }
                        msg(1) { msg(1) { str(1, "对手宠"); str(5, "30001"); str(8, "opp_pet") }; msg(2) { num(1, 30001); str(2, "普通好友") }; msg(14) { num(4, 7000) } }
                        num(3, 0)
                    }, null)
                }
            }
            Commands.STORY_START.name -> {
                val opp = ProtoBuf.sub(req, 4)
                val oppPet = ProtoBuf.firstString(opp, 1)
                val oppUin = ProtoBuf.firstString(opp, 2)
                val f5 = if (req.containsKey(5)) String(ProtoBuf.firstBytes(req, 5), Charsets.UTF_8) else ""
                pkStarts += Triple(oppUin, oppPet, f5)
                if (pkStartRejectCode != 0) {
                    cb.onResult(pkStartRejectCode, null, Bundle().apply { putString("data_error_msg", pkStartRejectMsg) })
                    return
                }
                cb.onResult(0, pb { str(1, "6900_pk_${pkStarts.size}") }, null)
            }
            Commands.STORY_SETTLE.name -> cb.onResult(0, pb {
                msg(1) {
                    str(7, "PK 挑战")
                    msg(3) { msg(1) { str(2, "金币"); num(3, 15) } } // 输局也给 15 金币，绝不看金币判赢
                    msg(18) { str(8, pkOutcomeTitle) }
                }
            }, null)
            Commands.HIRE_CANCEL.name -> {
                cancelHireCalls.incrementAndGet()
                cb.onResult(0, ByteArray(0), null)
            }
            else -> cb.onResult(0, ByteArray(0), null)
        }
    }

    private fun dummyScheduler() = object : Scheduler {
        override fun scheduleAt(wallMillis: Long, tag: String) = Unit
        override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
    }

    @Test
    fun bodyguardPkUsesRawStringF5MaxPowerExcludesMainAndStopsOnBusinessCode() {
        pkOutcomeTitle = "大获全胜"
        val cfg = RunnerConfig(
            pkOn = false, // 独立于普通 pk_on
            pkMarginPct = 83,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = true,
            linkPkHireTarget = 5,
            linkPkLoseOn = false,
        )
        val alerts = Alerts()
        val runner = AutoRunner(service, daily, friends, policy, dummyScheduler(), cfg, {}, alerts, RunnerView())

        assertTrue(runner.runLinkedPkStep(allowNormalPk = true, nowMs = 1_000_000L))
        assertEquals(1, source7Calls)
        assertEquals(1, pkStarts.size)
        assertEquals(Triple("30001", "opp_pet", "main_pet"), pkStarts[0])
        assertEquals("绝不能调用 0x9bb3_0", 0, cancelHireCalls.get())
        assertEquals(1, daily.count("pk"))
        assertEquals(1, daily.count(AccountLinkPolicy.KEY_PK_HIRE_DONE))
        assertEquals(1, policy.dayCount("pk"))

        // 业务拒码 135042（135030..135099）记当日上限，后续不再重复尝试死循环
        pkStartRejectCode = 135042
        pkStartRejectMsg = "保镖今日被雇次数已达上限"
        assertFalse(runner.runLinkedPkStep(allowNormalPk = true, nowMs = 2_000_000L))
        assertEquals(1, daily.count(AccountLinkPolicy.KEY_PK_HIRE_CAPPED))
        assertEquals(Alerts.Level.INFO, alerts.get(Alerts.LINK_WAIT)?.level)
        assertNull(alerts.legacyText())

        // 再次调用不再发包
        val sentBefore = pkStarts.size
        assertFalse(runner.runLinkedPkStep(allowNormalPk = true, nowMs = 3_000_000L))
        assertEquals(sentBefore, pkStarts.size)
    }

    @Test
    fun losePkBypassesListsAndCapsAndDoubleLayerAntiBlacklistProtectsMain() {
        // 即使大号在 PK 黑名单里、且已超过普通 pk_max，送败仍绕过限制且绝不拉黑大号
        policy.setPkListMode(FriendPolicy.MODE_BL)
        policy.setPkList(listOf("88888"))
        repeat(10) { policy.tryAcquire("pk", 10) }
        pkOutcomeTitle = "惜败"

        val res = friends.pkToLoseToMain("88888", "大号")
        assertTrue(res is FriendManager.LosePkResult.Lost)
        assertEquals(Triple("88888", "main_pet", ""), pkStarts.single())
        assertEquals(1, daily.count(AccountLinkPolicy.KEY_PK_LOSE_LOSSES))
        assertEquals(0, daily.count(AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK))

        // 清除黑名单后验证：第一层保护（pkToLoseToMain 输给大号绝不加入黑名单）
        policy.setPkList(emptyList())
        assertTrue(friends.pkToLoseToMain("88888", "大号") is FriendManager.LosePkResult.Lost)
        assertFalse("第一层保护：pkToLoseToMain 绝不能拉黑大号", "88888" in policy.pkList())

        // 第二层保护：普通 pkOnce 输给受保护联动账号（大号 88888）绝不拉黑，但输给普通路人 30001 仍正常拉黑
        policy.setPkListMode(FriendPolicy.MODE_WL)
        policy.setPkList(listOf("88888"))
        friends.protectedPkUins = setOf("88888")
        friends.pkOnce(cap = -1, marginPct = 10_000)
        assertTrue("第二层保护：pkOnce 输给大号绝不能从白名单移除", "88888" in policy.pkList())

        policy.setPkListMode(FriendPolicy.MODE_BL)
        policy.setPkList(listOf("30001")) // 排除路人，确保必打大号 88888
        friends.pkOnce(cap = -1, marginPct = 10_000)
        assertEquals("应确定性对阵大号 88888", "88888", pkStarts.last().first)
        assertFalse("第二层保护：pkOnce 输给大号绝不能加入黑名单", "88888" in policy.pkList())

        // 普通路人 30001 不在保护名单，输给路人仍按 pkBlacklistOnLoss=true 正常拉黑
        policy.setPkListMode(FriendPolicy.MODE_WL)
        policy.setPkList(listOf("30001"))
        friends.pkOnce(cap = -1, marginPct = 10_000)
        assertFalse("非联动普通对手输掉仍应正常拉黑/移出白名单", "30001" in policy.pkList())
    }

    @Test
    fun losePkCircuitBreaksAfter3ConsecutiveUnexpectedWins() {
        pkOutcomeTitle = "大获全胜" // 小号意外连续打赢大号
        val cfg = RunnerConfig(
            pkOn = false,
            linkOn = true,
            linkMainUin = "88888",
            linkMainName = "大号",
            linkPkHireOn = false,
            linkPkLoseOn = true,
            linkPkLoseTarget = 3,
            linkPkLoseTiming = AccountLinkPolicy.LOSE_TIMING_ANYTIME,
        )
        val alerts = Alerts()
        val runner = AutoRunner(service, daily, friends, policy, dummyScheduler(), cfg, {}, alerts, RunnerView())

        var now = 1_000_000L
        repeat(3) {
            runner.runLinkedPkStep(allowNormalPk = false, nowMs = now)
            now += 5 * 60_000L
        }
        assertEquals(3, pkStarts.size)
        assertEquals(0, daily.count(AccountLinkPolicy.KEY_PK_LOSE_LOSSES))
        assertEquals(3, daily.count(AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK))
        assertEquals(Alerts.Level.INFO, alerts.get(Alerts.LINK_WARN)?.level)
        assertNull("熔断告警必须是 INFO，绝不推系统通知", alerts.legacyText())

        // 第 4 次被熔断拦下，不再发 PK 包
        runner.runLinkedPkStep(allowNormalPk = false, nowMs = now)
        assertEquals("连赢 3 次熔断后不得再继续送败", 3, pkStarts.size)
    }
}

package io.github.juwanhwang.autoqqpet

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.RecallGuard
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.HiredNotice
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.StoryStatus
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * 大号侧被联动小号/互雇伙伴雇佣打工时的召回保护测试：
 * - 0x994a f1 正确解析为 HiredNotice.employerUin 并跨重启持久化；
 * - 大号全局开启 immediate 秒召回时，被 link_partner_uins ∪ {link_main_uin} 雇佣按 link_partner_recall_mode
 *   （best_split 71% / none 不召回 / follow 跟随全局）执行，不毁掉小号雇佣打工；
 * - 陌生人雇佣仍照常秒召回；关闭 link_on 或冲榜模式恢复全局策略。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecallGuardPartnerTest {

    class FakeAccount {
        companion object { @JvmField val sMobileQQ = FakeAccount() }
        var uin = "88888"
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
    private val recallCalls = AtomicInteger(0)
    private var noticesToReturn: ByteArray = ByteArray(0)

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily_88888", Context.MODE_PRIVATE).edit().clear().commit()
        recallCalls.set(0)
        FakeAccount.sMobileQQ.uin = "88888"
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> FakeDelegate::class.java
                "mqq.app.MobileQQ" -> FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        FakeDelegate.reply = { name, _, cb ->
            val resp = when (name) {
                Commands.OWN_PROFILE.name -> pb { msg(1) { str(1, "大号宠"); str(5, "88888"); str(8, "main_pet") } }
                Commands.NOTICE_LIST.name -> noticesToReturn
                Commands.STORY_SETTLE.name -> {
                    recallCalls.incrementAndGet()
                    pb { msg(1) { str(7, "打工（被雇佣）"); str(12, "未获得完整收益"); msg(16) { num(7, 300) } } }
                }
                else -> ByteArray(0)
            }
            cb.onResult(0, resp, null)
        }
        service = QQPetService(QQPetBridge(loader))
        service.ensurePetId()
        daily = DailyStore(ctx, accountUin = { "88888" })
    }

    private fun noticeBody(employerUin: String, nick: String, atMs: Long, varintUin: Boolean = false): ByteArray = pb {
        msg(1) {
            if (varintUin) num(1, employerUin.toLong()) else str(1, employerUin)
            msg(2) { str(1, "10:00 雇佣了") }
            msg(2) { str(1, nick) }
            num(3, atMs)
            str(5, nick)
            num(6, 6400)
        }
    }

    private fun hiredWork(storyId: String, nowMs: Long, progress: Double): StoryStatus {
        val total = 4 * 3600L
        val elapsed = (total * progress).toLong()
        val remain = (total - elapsed).coerceAtLeast(1L)
        return StoryStatus(
            storyId = storyId,
            stateCode = StoryStatus.WORKING_STATE,
            remainingSeconds = remain,
            durationSeconds = total,
            startedAt = (nowMs - elapsed * 1000L) / 1000L,
            recallable = true,
        )
    }

    @Test
    fun parsersHiredNoticesExtractsEmployerUinForBothStringAndVarint() {
        val now = 1_792_000_000_000L
        val strParsed = Parsers.hiredNotices(noticeBody("20001", "小号一", now, varintUin = false))
        assertEquals(1, strParsed.size)
        assertEquals("20001", strParsed[0].employerUin)
        assertEquals("小号一", strParsed[0].employer)

        val varintParsed = Parsers.hiredNotices(noticeBody("20002", "小号二", now, varintUin = true))
        assertEquals(1, varintParsed.size)
        assertEquals("20002", varintParsed[0].employerUin)
    }

    @Test
    fun partnerBestSplitOverridesGlobalImmediateUntil71Percent() {
        val now = System.currentTimeMillis()
        val story20 = hiredWork("6400_partner_split", now, progress = 0.20)
        noticesToReturn = noticeBody("20001", "我的小号", story20.startedAt * 1000L + 5_000L)

        val cfg = RunnerConfig(
            recallEnabled = true,
            recallMode = "immediate",
            linkOn = true,
            linkPartnerUins = "20001,20002",
            linkPartnerRecallMode = AccountLinkPolicy.PARTNER_RECALL_BEST_SPLIT,
        )
        val view = RunnerView()
        val guard = RecallGuard(service, daily, cfg, Alerts(), view) {}

        // 进度 20%：尽管全局是 immediate，但因雇主 20001 是信任小号，必须等待到 71%，绝不秒召回！
        val outcome20 = guard.handle(story20)
        assertTrue("20% 应等待 71%，实际=$outcome20", outcome20 is RecallGuard.Outcome.WaitUntil)
        assertEquals(0, recallCalls.get())
        assertEquals("20001", daily.confirmedHiredEmployerUin(story20.storyId))
        assertTrue("应设置 71% 预计召回时刻", view.hiredRecallAt > 0L)

        // 即使 0x994a 已读变空且新建实例，仍靠 DailyStore 持久化的 employerUin 准确识别伙伴并在 75% 召回
        noticesToReturn = ByteArray(0)
        val reloadedDaily = DailyStore(ctx, accountUin = { "88888" })
        val guard2 = RecallGuard(service, reloadedDaily, cfg, Alerts(), RunnerView()) {}
        val story75 = story20.copy(remainingSeconds = (story20.durationSeconds * 0.25).toLong())
        val outcome75 = guard2.handle(story75)
        assertTrue("75% 应触发召回，实际=$outcome75", outcome75 is RecallGuard.Outcome.Recalled && outcome75.ok)
        assertEquals(1, recallCalls.get())
    }

    @Test
    fun partnerNoneModeNeverRecallsAndSuppressesReminder() {
        val now = System.currentTimeMillis()
        val story80 = hiredWork("6400_partner_none", now, progress = 0.80)
        noticesToReturn = noticeBody("20001", "小号A", story80.startedAt * 1000L + 2_000L)

        val cfg = RunnerConfig(
            recallEnabled = true,
            recallMode = "immediate",
            hireReminder = true,
            linkOn = true,
            linkPartnerUins = "20001",
            linkPartnerRecallMode = AccountLinkPolicy.PARTNER_RECALL_NONE,
        )
        val alerts = Alerts()
        val view = RunnerView()
        val guard = RecallGuard(service, daily, cfg, alerts, view) {}

        val outcome = guard.handle(story80)
        assertEquals(RecallGuard.Outcome.None, outcome)
        assertEquals(0, recallCalls.get())
        assertEquals(0L, view.hiredRecallAt)
        assertTrue("none 模式下不应挂起召回提醒", alerts.get(Alerts.RECALL) == null)
    }

    @Test
    fun mutualHireMainUinIsAutoTrustedAndNonPartnerStillImmediateRecalls() {
        val now = System.currentTimeMillis()
        // 双向互雇：仅配了 linkMainUin="30001"，未单独填 linkPartnerUins，也自动并入信任集合
        val cfg = RunnerConfig(
            recallEnabled = true,
            recallMode = "immediate",
            linkOn = true,
            linkMainUin = "30001",
            linkPartnerUins = "",
            linkPartnerRecallMode = AccountLinkPolicy.PARTNER_RECALL_BEST_SPLIT,
        )
        val view = RunnerView()
        val guard = RecallGuard(service, daily, cfg, Alerts(), view) {}

        val mutualStory = hiredWork("6400_mutual_main", now, progress = 0.15)
        noticesToReturn = noticeBody("30001", "互雇伙伴", mutualStory.startedAt * 1000L + 1_000L)
        val mutualOut = guard.handle(mutualStory)
        assertTrue("link_main_uin 自动纳入保护，15% 应等待 71%", mutualOut is RecallGuard.Outcome.WaitUntil)
        assertEquals(0, recallCalls.get())

        // 陌生人 99999 雇走：不走伙伴保护，立即秒召回
        val strangerStory = hiredWork("6400_stranger", now, progress = 0.15)
        noticesToReturn = noticeBody("99999", "陌生好友", strangerStory.startedAt * 1000L + 1_000L)
        val strangerView = RunnerView()
        val strangerGuard = RecallGuard(service, daily, cfg, Alerts(), strangerView) {}
        val strangerOut = strangerGuard.handle(strangerStory)
        assertTrue("陌生人雇佣应立即召回", strangerOut is RecallGuard.Outcome.Recalled && strangerOut.ok)
        assertEquals(1, recallCalls.get())
    }

    @Test
    fun partnerFollowAndLinkOffAndRankModeUseGlobalRecall() {
        val now = System.currentTimeMillis()
        val s1 = hiredWork("6400_follow", now, progress = 0.10)
        noticesToReturn = noticeBody("20001", "小号", s1.startedAt * 1000L + 1_000L)

        // follow 模式跟随全局 immediate
        val followCfg = RunnerConfig(
            recallEnabled = true, recallMode = "immediate",
            linkOn = true, linkPartnerUins = "20001",
            linkPartnerRecallMode = AccountLinkPolicy.PARTNER_RECALL_FOLLOW,
        )
        val outFollow = RecallGuard(service, daily, followCfg, Alerts(), RunnerView()) {}.handle(s1)
        assertTrue(outFollow is RecallGuard.Outcome.Recalled && outFollow.ok)
        assertEquals(1, recallCalls.get())

        // link_on 关闭时忽略伙伴名单，恢复全局 immediate（使用不同时间戳避免与 s1 命中同一 HireDetect.noticeKey）
        val sOff = hiredWork("6400_link_off", now, progress = 0.10)
        noticesToReturn = noticeBody("20001", "小号", sOff.startedAt * 1000L + 2_000L)
        val offCfg = RunnerConfig(
            recallEnabled = true, recallMode = "immediate",
            linkOn = false, linkPartnerUins = "20001",
            linkPartnerRecallMode = AccountLinkPolicy.PARTNER_RECALL_NONE,
        )
        val outOff = RecallGuard(service, daily, offCfg, Alerts(), RunnerView()) {}.handle(sOff)
        assertTrue(outOff is RecallGuard.Outcome.Recalled && outOff.ok)
        assertEquals(2, recallCalls.get())

        // 冲榜模式仍立即召回（防冲榜被 4h 雇佣卡死）
        val s2 = hiredWork("6400_rank_guard", now, progress = 0.10)
        noticesToReturn = noticeBody("20001", "小号", s2.startedAt * 1000L + 3_000L)
        val rankCfg = RunnerConfig(
            rankMode = true, recallEnabled = true, recallMode = "best_split",
            linkOn = true, linkPartnerUins = "20001",
            linkPartnerRecallMode = AccountLinkPolicy.PARTNER_RECALL_NONE,
        )
        val outRank = RecallGuard(service, daily, rankCfg, Alerts(), RunnerView()) {}.handle(s2)
        assertTrue(outRank is RecallGuard.Outcome.Recalled && outRank.ok)
        assertEquals(3, recallCalls.get())
    }
}

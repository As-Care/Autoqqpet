package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.DailyShareClient
import io.github.juwanhwang.autoqqpet.optimizer.DailyShareRunner
import io.github.juwanhwang.autoqqpet.optimizer.DailyShareSchedule
import io.github.juwanhwang.autoqqpet.pet.DailyShareArk
import io.github.juwanhwang.autoqqpet.pet.DailyShareClaim
import io.github.juwanhwang.autoqqpet.pet.DailySharePanel
import io.github.juwanhwang.autoqqpet.pet.DailyShareStatus
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.pet.service.DailyShareSendResult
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
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DailyShareTest {

    private lateinit var ctx: Context
    private lateinit var daily: DailyStore

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        daily = DailyStore(ctx)
    }

    // ── 协议解析 ─────────────────────────────────────────

    @Test
    fun parsesDailySharePanelStatusesIncludingProto3DefaultZero() {
        val unsharedOmitted = pb {
            msg(1) {
                str(1, "share_key_001")
                msg(3) { str(2, "300"); str(3, "金币"); str(4, "分享得金币") }
                msg(4) { str(2, "去分享") } // f1=0 在 proto3 中可能省略
            }
        }
        val p0 = Parsers.dailySharePanel(unsharedOmitted)
        assertNotNull(p0)
        assertEquals("share_key_001", p0!!.shareKey)
        assertEquals(DailyShareStatus.UNSHARED, p0.status)
        assertEquals("金币×300", p0.rewardSummary)
        assertEquals("去分享", p0.buttonText)

        val claimable = pb {
            msg(1) {
                str(1, "share_key_001")
                msg(4) { num(1, 1); str(2, "领取奖励") }
            }
        }
        assertEquals(DailyShareStatus.CLAIMABLE, Parsers.dailySharePanel(claimable)!!.status)

        val claimed = pb {
            msg(1) {
                str(1, "share_key_001")
                msg(4) { num(1, 2); str(2, "已领取") }
            }
        }
        assertEquals(DailyShareStatus.CLAIMED, Parsers.dailySharePanel(claimed)!!.status)

        assertNull(Parsers.dailySharePanel(ByteArray(0)))
        assertNull(Parsers.dailySharePanel(pb { msg(1) {} }))
    }

    @Test
    fun parsesDailyShareArkAndAward() {
        val arkBytes = """{"app":"com.tencent.pet","meta":{}}""".toByteArray(Charsets.UTF_8)
        val arkBody = pb {
            bytes(2, arkBytes)
            str(3, "tok_abc123")
        }
        val ark = Parsers.dailyShareArk(arkBody)
        assertNotNull(ark)
        assertEquals("""{"app":"com.tencent.pet","meta":{}}""", ark!!.arkJson)
        assertEquals("tok_abc123", ark.shareToken)
        assertNull(Parsers.dailyShareArk(pb { bytes(2, arkBytes) }))

        val awardBody = pb {
            msg(1) {
                str(1, "share_key_001")
                msg(4) { num(1, 2); str(2, "已领取") }
            }
            msg(2) {
                msg(1) { str(1, "https://icon"); str(2, "金币×300") }
                msg(1) { str(2, "心情值+5") }
            }
        }
        val claim = Parsers.dailyShareAward(awardBody)
        assertEquals(DailyShareStatus.CLAIMED, claim.panel?.status)
        assertEquals(listOf("金币×300", "心情值+5"), claim.awards)
    }

    // ── 定时排程 ─────────────────────────────────────────

    @Test
    fun hourlyScheduleRunsAtMinuteTenAndSkipsRestOfDayWhenClaimed() {
        val zone = ZoneId.of("Asia/Shanghai")
        fun ms(y: Int, m: Int, d: Int, h: Int, min: Int, sec: Int = 0): Long =
            LocalDateTime.of(y, m, d, h, min, sec).atZone(zone).toInstant().toEpochMilli()

        // 00:05 → 当天 00:10
        assertEquals(ms(2026, 12, 2, 0, 10), DailyShareSchedule.nextCheckAtMillis(ms(2026, 12, 2, 0, 5), false, zone))
        // 00:10 → 当天 01:10
        assertEquals(ms(2026, 12, 2, 1, 10), DailyShareSchedule.nextCheckAtMillis(ms(2026, 12, 2, 0, 10), false, zone))
        // 14:09:59 → 当天 14:10:00
        assertEquals(ms(2026, 12, 2, 14, 10), DailyShareSchedule.nextCheckAtMillis(ms(2026, 12, 2, 14, 9, 59), false, zone))
        // 23:15 → 次日 00:10
        assertEquals(ms(2026, 12, 3, 0, 10), DailyShareSchedule.nextCheckAtMillis(ms(2026, 12, 2, 23, 15), false, zone))
        // 当天已领完 → 无论几点，直接跳次日 00:10
        assertEquals(ms(2026, 12, 3, 0, 10), DailyShareSchedule.nextCheckAtMillis(ms(2026, 12, 2, 0, 10, 5), true, zone))
        assertEquals(ms(2026, 12, 3, 0, 10), DailyShareSchedule.nextCheckAtMillis(ms(2026, 12, 2, 0, 5, 0), true, zone))
        // 闹钟提前 3 秒唤醒（01:09:57 跑完 01:10 槽）→ 下一次应排到 02:10，不重排 01:10
        assertEquals(
            ms(2026, 12, 2, 2, 10),
            DailyShareSchedule.nextAfterRun(
                nowMillis = ms(2026, 12, 2, 1, 9, 57),
                firedSlotMillis = ms(2026, 12, 2, 1, 10, 0),
                claimedToday = false,
                zone = zone,
            ),
        )
    }

    // ── 状态机与验收场景 ─────────────────────────────────

    private class FakeClient(
        var panels: MutableList<PetResult<DailySharePanel?>> = mutableListOf(),
        var arkResult: PetResult<DailyShareArk?> = PetResult.Ok(DailyShareArk("""{"app":"pet"}""", "tok_1")),
        var sendResult: DailyShareSendResult = DailyShareSendResult.Sent,
        var reportResult: PetResult<DailySharePanel?> = PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMABLE, rewardCount = "300", rewardText = "金币")),
        var claimResult: PetResult<DailyShareClaim> = PetResult.Ok(
            DailyShareClaim(DailySharePanel("k1", DailyShareStatus.CLAIMED), listOf("金币×300")),
        ),
    ) : DailyShareClient {
        var panelCalls = 0
        var arkCalls = 0
        var sendCalls = 0
        var reportCalls = 0
        var claimCalls = 0
        val sentTo = mutableListOf<String>()

        override fun fetchPanel(): PetResult<DailySharePanel?> {
            panelCalls++
            return if (panels.size > 1) panels.removeAt(0) else panels.first()
        }

        override fun fetchArk(shareKey: String): PetResult<DailyShareArk?> {
            arkCalls++
            return arkResult
        }

        override fun sendArk(friendUin: String, arkJson: String): DailyShareSendResult {
            sendCalls++
            sentTo += friendUin
            return sendResult
        }

        override fun reportShare(shareToken: String, friendUin: String): PetResult<DailySharePanel?> {
            reportCalls++
            return reportResult
        }

        override fun claimAward(): PetResult<DailyShareClaim> {
            claimCalls++
            return claimResult
        }
    }

    @Test
    fun scenario1_unsharedSendsReportsAndClaims() {
        val client = FakeClient(
            panels = mutableListOf(PetResult.Ok(DailySharePanel("k1", DailyShareStatus.UNSHARED, rewardCount = "300", rewardText = "金币"))),
        )
        val runner = DailyShareRunner(daily, client)
        val res = runner.run("10086", "好友A", manual = true)

        assertEquals(DailyShareRunner.Outcome.CLAIMED, res.outcome)
        assertTrue(res.completedToday)
        assertTrue(res.sentMessage)
        assertTrue(res.newlyClaimed)
        assertTrue(res.summary.contains("分享成功"))
        assertTrue(res.summary.contains("领奖成功"))
        assertTrue(res.summary.contains("金币×300"))
        assertEquals(listOf("10086"), client.sentTo)
        assertEquals(1, client.arkCalls)
        assertEquals(1, client.sendCalls)
        assertEquals(1, client.reportCalls)
        assertEquals(1, client.claimCalls)
        assertTrue(runner.isDoneToday())
        assertEquals(1, daily.count(DailyShareRunner.KEY_CLAIMED_COUNT))
    }

    @Test
    fun scenario2_alreadySharedClaimsDirectlyWithoutResending() {
        val client = FakeClient(
            panels = mutableListOf(PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMABLE, rewardCount = "300", rewardText = "金币"))),
        )
        val runner = DailyShareRunner(daily, client)
        val res = runner.run("10086", "好友A", manual = false)

        assertEquals(DailyShareRunner.Outcome.CLAIMED, res.outcome)
        assertTrue(res.completedToday)
        assertFalse(res.sentMessage)
        assertEquals(0, client.arkCalls)
        assertEquals(0, client.sendCalls)
        assertEquals(0, client.reportCalls)
        assertEquals(1, client.claimCalls)
        assertTrue(res.summary.contains("跳过重复发送"))
        assertTrue(res.summary.contains("领奖成功"))
    }

    @Test
    fun scenario3_alreadyClaimedMarksDoneAndStopsAutoChecks() {
        val client = FakeClient(
            panels = mutableListOf(PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMED))),
        )
        val runner = DailyShareRunner(daily, client)

        val first = runner.run("10086", "好友A", manual = false)
        assertEquals(DailyShareRunner.Outcome.ALREADY_CLAIMED, first.outcome)
        assertTrue(first.completedToday)
        assertEquals(0, client.sendCalls)
        assertEquals(0, client.claimCalls)
        assertEquals(1, client.panelCalls)

        // 当天后续自动检查直接短路，不再发网络请求
        val second = runner.run("10086", "好友A", manual = false)
        assertEquals(DailyShareRunner.Outcome.ALREADY_CLAIMED, second.outcome)
        assertEquals(1, client.panelCalls)
    }

    @Test
    fun scenario4_ambiguousSendStaysUnconfirmedAndNextRunChecksPanelFirst() {
        val client = FakeClient(
            panels = mutableListOf(
                PetResult.Ok(DailySharePanel("k1", DailyShareStatus.UNSHARED)),
                // 下一轮检查时服务端已是可领取（说明上次实际送达）
                PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMABLE)),
            ),
            sendResult = DailyShareSendResult.Uncertain("等待 QQ 发送回调超时"),
        )
        val runner = DailyShareRunner(daily, client)

        val r1 = runner.run("10086", "好友A", manual = false)
        assertEquals(DailyShareRunner.Outcome.UNCONFIRMED, r1.outcome)
        assertFalse(r1.completedToday)
        assertFalse(runner.isDoneToday())
        assertTrue(runner.isUnconfirmedToday())
        assertEquals(1, client.sendCalls)
        assertEquals(0, client.claimCalls)

        val r2 = runner.run("10086", "好友A", manual = false)
        assertEquals(DailyShareRunner.Outcome.CLAIMED, r2.outcome)
        assertTrue(r2.completedToday)
        assertFalse(runner.isUnconfirmedToday())
        assertEquals(1, client.sendCalls) // 绝不二次发送！
        assertEquals(1, client.claimCalls)
    }

    @Test
    fun scenario5_ambiguousClaimRechecksPanelBeforeMarkingDone() {
        val client = FakeClient(
            panels = mutableListOf(
                PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMABLE)),
                PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMABLE)),
            ),
            claimResult = PetResult.Unverified("回调超时"),
        )
        val runner = DailyShareRunner(daily, client)

        val r1 = runner.run("10086", "好友A", manual = true)
        assertEquals(DailyShareRunner.Outcome.UNCONFIRMED, r1.outcome)
        assertFalse(r1.completedToday)
        assertTrue(runner.isUnconfirmedToday())

        // 若复核确认服务端已到账，则标完成
        val client2 = FakeClient(
            panels = mutableListOf(
                PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMABLE)),
                PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMED, rewardCount = "300", rewardText = "金币")),
            ),
            claimResult = PetResult.Unverified("回调超时"),
        )
        val r2 = DailyShareRunner(daily, client2).run("10086", "好友A", manual = true)
        assertEquals(DailyShareRunner.Outcome.CLAIMED, r2.outcome)
        assertTrue(r2.completedToday)
        assertTrue(r2.summary.contains("领奖已确认到账"))
    }

    @Test
    fun scenario6_concurrentInvocationRejectedWithoutDoubleSend() {
        val sharedLock = AtomicBoolean(true) // 模拟另一路正在执行
        val client = FakeClient(
            panels = mutableListOf(PetResult.Ok(DailySharePanel("k1", DailyShareStatus.UNSHARED))),
        )
        val runner = DailyShareRunner(daily, client, inFlight = sharedLock)
        val res = runner.run("10086", "好友A", manual = true)

        assertEquals(DailyShareRunner.Outcome.BUSY, res.outcome)
        assertEquals(0, client.panelCalls)
        assertEquals(0, client.sendCalls)
        assertTrue(sharedLock.get()) // 不释放别人持有的锁
    }

    @Test
    fun scenario7_crossDayRolloverAllowsNextDayShare() {
        val client = FakeClient(
            panels = mutableListOf(
                PetResult.Ok(DailySharePanel("k1", DailyShareStatus.CLAIMED)),
                PetResult.Ok(DailySharePanel("k2", DailyShareStatus.UNSHARED)),
            ),
        )
        val runner = DailyShareRunner(daily, client)
        assertTrue(runner.run("10086", "好友A", manual = false).completedToday)
        assertTrue(runner.isDoneToday())

        // 模拟跨天
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().putInt("day", Day.today() - 1).commit()
        assertFalse(runner.isDoneToday())

        val nextDay = runner.run("10086", "好友A", manual = false)
        assertEquals(DailyShareRunner.Outcome.CLAIMED, nextDay.outcome)
        assertEquals(1, client.sendCalls)
    }

    @Test
    fun missingTargetFriendReturnsNoTargetWithoutSending() {
        val client = FakeClient(
            panels = mutableListOf(PetResult.Ok(DailySharePanel("k1", DailyShareStatus.UNSHARED))),
        )
        val runner = DailyShareRunner(daily, client)
        val res = runner.run("", "", manual = false)
        assertEquals(DailyShareRunner.Outcome.NO_TARGET, res.outcome)
        assertEquals(0, client.arkCalls)
        assertEquals(0, client.sendCalls)
    }
}

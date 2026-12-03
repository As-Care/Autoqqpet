package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.optimizer.DailyFreebies
import io.github.juwanhwang.autoqqpet.optimizer.DailyFreebies.Outcome
import io.github.juwanhwang.autoqqpet.optimizer.DailyFreebies.Reward
import io.github.juwanhwang.autoqqpet.pet.DailyGift
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.TianXuanClaimResult
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.pet.service.ItemApi
import io.github.juwanhwang.autoqqpet.net.pb
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ManualFreebiesTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val daily = DailyStore(ctx)
    private val claims = DailyFreebies(daily)

    @Test fun retriesFailedLegacyAttemptButRespectsCooldownAndConfirmedResult() {
        daily.setCount("checkin_try", 1)
        assertEquals("超时", claims.claim(Reward.FOOD, false) { Outcome(false, "超时") })
        assertNull(claims.claim(Reward.FOOD, false) { error("自动重复发送") })
        claims.claim(Reward.FOOD, true) { error("手动重复发送") }
        daily.setCount("checkin_last_min", (System.currentTimeMillis() / 60_000).toInt() - 61)
        assertEquals("到账", claims.claim(Reward.FOOD, false) { Outcome(true, "到账", true) })
        claims.claim(Reward.FOOD, true) { error("已领后重复发送") }
        assertEquals(1, daily.count("checkin"))
    }

    @Test fun alreadyClaimedDoesNotIncrementReceivedAndMidnightOpensNextClaim() {
        claims.claim(Reward.FOOD, true) { Outcome(true, "今天已领") }
        assertEquals(0, daily.count("checkin"))
        assertNull(claims.claim(Reward.FOOD, false) { error("手动后自动重领") })
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().putInt("day", Day.today() - 1).commit()
        assertEquals("第二天", claims.claim(Reward.FOOD, false) { Outcome(true, "第二天", true) })
    }

    @Test fun automaticAttemptsAreBoundedAndIndependentPerReward() {
        daily.setCount("daily_item_try", 3)
        daily.setCount("daily_item_last_min", 1)
        assertNull(claims.claim(Reward.ITEM, false) { error("超出自动尝试上限") })
        assertEquals("食物", claims.claim(Reward.FOOD, false) { Outcome(true, "食物") })
        assertEquals("人工核对", claims.claim(Reward.ITEM, true) { Outcome(false, "人工核对") })
    }

    @Test fun studyItemChecksInventoryWhenReplyIsLost() {
        val stocks = listOf(4L, 5L).iterator()
        val outcome = DailyFreebies.verifyStudyItem({ PetResult.Ok(stocks.next()) }, { PetResult.Unverified("超时") })
        assertTrue(outcome.newlyReceived)
        assertFalse(DailyFreebies.verifyStudyItem({ PetResult.Ok(5) }, { PetResult.Ok("(空回包)") }).confirmed)
        assertFalse(DailyFreebies.verifyStudyItem({ PetResult.Transport("超时") }, { error("背包未知时发了领取") }).confirmed)
    }

    @Test fun unknownCheckinResponseDoesNotMasqueradeAsZeroStock() {
        assertNull(Parsers.checkinStock(byteArrayOf()))
        assertEquals(0L, Parsers.checkinStock(pb { num(1, 0) }))
        assertThrows(IllegalArgumentException::class.java) { Parsers.checkinStock(pb { num(2, 5) }) }
    }

    @Test fun dailyGiftsParserReadsFreeAndAdItems() {
        val raw = pb {
            msg(1) {
                num(1, 1001L)
                str(2, "高钙奶")
                msg(5) { num(1, 4L) }
                str(6, "act_001")
                str(7, "rule_free_milk")
                str(8, "")
                num(9, 1L)
                num(11, 1L)
            }
            msg(1) {
                num(1, 1002L)
                str(2, "看广告礼包")
                msg(5) { num(1, 5L) }
                str(6, "act_002")
                str(7, "rule_ad_milk")
                str(8, "aid_999")
                num(9, 1L)
            }
        }
        val gifts = Parsers.dailyGifts(raw)
        assertEquals(2, gifts.size)
        assertTrue(gifts[0].isFree)
        assertTrue(gifts[0].claimable)
        assertEquals("rule_free_milk", gifts[0].ruleId)
        assertFalse(gifts[1].isFree)
        assertEquals("aid_999", gifts[1].aid)
    }

    @Test fun claimStudyItemUsesRuleIdAndHandlesAlreadyClaimed() {
        val freeClaimable = DailyGift(1001L, "高钙奶", 4, "act1", "rule_123", "", 1, 1)
        val freeDone = freeClaimable.copy(claimStatus = 2)
        val stocks = listOf(10L, 11L).iterator()
        var calledRule: String? = null
        val ok = DailyFreebies.claimStudyItem(
            fetchGifts = { PetResult.Ok(listOf(freeClaimable)) },
            stock = { PetResult.Ok(stocks.next()) },
            claimRule = { calledRule = it; TianXuanClaimResult.Claimed("""{"Code":0}""") },
            pauseMs = {},
        )
        assertEquals("rule_123", calledRule)
        assertTrue(ok.confirmed)
        assertTrue(ok.newlyReceived)
        assertTrue(ok.message.contains("10 → 11"))

        val done = DailyFreebies.claimStudyItem(
            fetchGifts = { PetResult.Ok(listOf(freeDone)) },
            stock = { error("已领时不该查背包") },
            claimRule = { error("已领时不该重复领") },
            pauseMs = {},
        )
        assertTrue(done.confirmed)
        assertFalse(done.newlyReceived)

        assertTrue(ItemApi.parseTianXuanClaim("""{"Code":0,"Msg":"ok"}""") is TianXuanClaimResult.Claimed)
        assertTrue(ItemApi.parseTianXuanClaim("""{"Code":-4020,"Msg":"中了用户日限制"}""") is TianXuanClaimResult.AlreadyClaimed)
        assertTrue(ItemApi.parseTianXuanClaim("""{"Code":-1018,"Msg":"captcha"}""") is TianXuanClaimResult.CaptchaRequired)
    }
}

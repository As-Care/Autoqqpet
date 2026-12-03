package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.DailyGift
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.TianXuanClaimResult
import io.github.juwanhwang.autoqqpet.pet.service.ItemFamily

/** 手动和托管都在 tick 线程串行领取，尝试次数与已确认完成分开保存。 */
internal class DailyFreebies(private val daily: DailyStore) {
    enum class Reward(val key: String, val title: String) {
        FOOD("checkin", "签到食物"), ITEM("daily_item", "学习道具")
    }
    data class Outcome(val confirmed: Boolean, val message: String, val newlyReceived: Boolean = false)

    fun claim(reward: Reward, manual: Boolean, perform: () -> Outcome): String? {
        val key = reward.key
        val counts = daily.counts()
        if (counts.getOrDefault("${key}_done", 0) > 0 ||
            (reward == Reward.FOOD && counts.getOrDefault(key, 0) > 0)) {
            return if (manual) "${reward.title}今天已经领取" else null
        }
        val minute = (System.currentTimeMillis() / 60_000).toInt()
        val last = counts.getOrDefault("${key}_last_min", 0)
        val attempts = counts.getOrDefault("${key}_try", 0)
        // 老版本只有 try，没有时间戳：允许升级后重新核实一次。
        if (last > 0 && minute - last in 0 until (if (manual) 1 else 60))
            return if (manual) "刚尝试过领取${reward.title}，请稍后再看" else null
        if (!manual && last > 0 && attempts >= 3) return null
        val day = Day.today()
        daily.increment("${key}_try")
        daily.setCount("${key}_last_min", minute)
        val outcome = perform()
        if (outcome.confirmed && Day.today() == day) {
            daily.setCount("${key}_done", 1)
            if (outcome.newlyReceived) daily.setCount(key, 1)
        }
        return outcome.message
    }

    fun claim(service: QQPetService, reward: Reward, manual: Boolean): String? = claim(reward, manual) {
        when (reward) {
            Reward.FOOD -> when (val r = PetResult.write { service.inventory.claimCheckinFood() }) {
                is PetResult.Ok -> if (r.value == null) Outcome(true, "签到食物今天已经领取")
                    else Outcome(true, "签到领食物成功，饼干现有 ${r.value}", true)
                else -> Outcome(false, "签到食物未确认（${r.describe()}）")
            }
            Reward.ITEM -> {
                claimStudyItem(
                    fetchGifts = { PetResult.read { service.item.dailyGifts() } },
                    stock = { PetResult.read {
                        service.item.inventory(ItemFamily.STUDY).filter { it.family == ItemFamily.STUDY }.sumOf { it.count }
                    } },
                    claimRule = { ruleId -> service.item.claimDailyGift(ruleId) },
                )
            }
        }
    }

    companion object {
        internal fun claimStudyItem(
            fetchGifts: () -> PetResult<List<DailyGift>>,
            stock: () -> PetResult<Long>,
            claimRule: (String) -> TianXuanClaimResult,
            pauseMs: () -> Unit = { runCatching { Thread.sleep(400L) } },
        ): Outcome {
            val giftsRes = fetchGifts()
            if (giftsRes !is PetResult.Ok) {
                return Outcome(false, "每日福利列表读取失败（${giftsRes.describe()}），稍后再领")
            }
            val gifts = giftsRes.value
            val free = gifts.firstOrNull { it.isFree && it.claimable }
                ?: gifts.firstOrNull { it.isFree }
                ?: return Outcome(false, "未找到每日免费学习道具（列表共 ${gifts.size} 条）")
            if (free.alreadyClaimed) {
                return Outcome(true, "学习道具今天已经领取", newlyReceived = false)
            }
            if (!free.claimable) {
                return Outcome(false, "每日免费学习道具暂不可领取（状态 ${free.claimStatus}）")
            }
            val before = stock().getOrNull()
            val label = free.name.ifEmpty { "学习道具" }
            return when (val r = claimRule(free.ruleId)) {
                is TianXuanClaimResult.Claimed -> {
                    pauseMs()
                    val after = stock().getOrNull()
                    if (before != null && after != null && after > before) {
                        Outcome(true, "学习道具领取成功（$label），库存 $before → $after", newlyReceived = true)
                    } else {
                        Outcome(true, "学习道具领取成功（$label）", newlyReceived = true)
                    }
                }
                is TianXuanClaimResult.AlreadyClaimed -> {
                    Outcome(true, "学习道具今天已经领取", newlyReceived = false)
                }
                is TianXuanClaimResult.CaptchaRequired -> {
                    Outcome(false, "领取学习道具需要验证码，请进 QQ 宠物手动领取")
                }
                is TianXuanClaimResult.Failed -> {
                    val after = if (before != null) stock().getOrNull() else null
                    if (before != null && after != null && after > before) {
                        Outcome(true, "学习道具已到账（$label），库存 $before → $after", newlyReceived = true)
                    } else {
                        val detail = listOf("code=${r.code}", r.msg).filter { it.isNotBlank() }.joinToString(" ")
                        Outcome(false, "学习道具领取失败（$detail）")
                    }
                }
                is TianXuanClaimResult.Transport -> {
                    val after = if (before != null) stock().getOrNull() else null
                    if (before != null && after != null && after > before) {
                        Outcome(true, "学习道具已到账（$label），库存 $before → $after", newlyReceived = true)
                    } else {
                        Outcome(false, "学习道具未确认领取（${r.reason}）")
                    }
                }
            }
        }

        internal fun verifyStudyItem(stock: () -> PetResult<Long>, receive: () -> PetResult<String>): Outcome {
            val before = stock()
            if (before !is PetResult.Ok) return Outcome(false, "学习道具背包读取失败，稍后再领")
            val result = receive()
            if (result is PetResult.Rejected) return Outcome(false, "学习道具未领取（${result.describe()}）")
            val after = stock().getOrNull()
            return if (after != null && after > before.value)
                Outcome(true, "学习道具已到账，库存 ${before.value} → $after", true)
            else Outcome(false, "学习道具未确认新增，请查看 QQ 宠物背包")
        }
    }
}

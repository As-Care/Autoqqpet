package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer

/**
 * v2701 新版学习课程（`0x9fc1_0`）纯逻辑选课策略（零 Android/QQ 依赖，100% 可单测）。
 *
 * 选课优先级：
 *  1. 过滤掉未解锁（`locked` / 无 `eventId` / `未解锁`）、超出冲榜尾盘剩余时长（`maxDurationSec`）、
 *     以及当前金币负担不起（`goldCost > goldAvailable`）的课程；
 *  2. 若指定了排班固定时长（`strictDurationMin > 0`），优先在匹配该时长的课程中挑；
 *  3. 若当前所有可行课程都因体力/清洁门槛被挡（`ownerNeedCare`），返回 `ownerNeedCare = true` 由调用方先补给再重读；
 *  4. 优先精确匹配上层规划选出的课程名（保持最优调度 / 开职业 / 自定义排班语义一致）；
 *     冲榜（学分榜）下无精确同名时按「学分时薪最高 → 目标属性匹配 → 学分最高 → 官方推荐」择优；
 *     日常模式下按「目标属性匹配 → 时长最接近 → 学分/属性时薪最高 → 官方推荐」择优。
 */
object StudyOfferPolicy {

    data class Context(
        val preferredName: String = "",
        val preferredAttr: String = "",
        val preferredDurationMin: Int = 0,
        val strictDurationMin: Int = 0,
        val inRankMode: Boolean = false,
        val maxDurationSec: Long = 0L,
        val goldAvailable: Int = -1,
    )

    data class Selection(
        val offer: V2701StudyOffer? = null,
        val ownerNeedCare: Boolean = false,
        val needStamina: Int = 0,
        val needClean: Int = 0,
        val reason: String = "",
    )

    /** 提取课程主要关联属性（力量/智力/魅力），优先从奖励名推断，兜底用 `attrTagIds`（1力/2智/3魅）。 */
    fun attrLabelsOf(offer: V2701StudyOffer): Set<String> {
        val out = LinkedHashSet<String>()
        offer.rewards.forEach { r ->
            if (r.name.contains("力量") || r.code.contains("strength", ignoreCase = true)) out += "力量"
            if (r.name.contains("智力") || r.code.contains("intel", ignoreCase = true)) out += "智力"
            if (r.name.contains("魅力") || r.code.contains("charm", ignoreCase = true)) out += "魅力"
        }
        if (out.isEmpty()) {
            offer.attrTagIds.forEach { id ->
                when (id) {
                    1 -> out += "力量"
                    2 -> out += "智力"
                    3 -> out += "魅力"
                }
            }
        }
        return out
    }

    fun primaryAttrOf(offer: V2701StudyOffer): String? = attrLabelsOf(offer).firstOrNull()

    fun matchesAttr(offer: V2701StudyOffer, attr: String): Boolean {
        val clean = normalizeAttr(attr)
        if (clean.isEmpty()) return false
        return clean in attrLabelsOf(offer)
    }

    private fun normalizeAttr(raw: String): String = when {
        raw.contains("力") || raw.equals("strength", ignoreCase = true) || raw.equals("str", ignoreCase = true) -> "力量"
        raw.contains("智") || raw.equals("intel", ignoreCase = true) || raw.equals("int", ignoreCase = true) -> "智力"
        raw.contains("魅") || raw.equals("charm", ignoreCase = true) || raw.equals("cha", ignoreCase = true) -> "魅力"
        else -> ""
    }

    fun creditPerHour(offer: V2701StudyOffer): Double {
        val sec = offer.durationSec
        if (sec <= 0L || offer.studyCredit <= 0L) return 0.0
        return offer.studyCredit * 3600.0 / sec.toDouble()
    }

    fun attrGainPerHour(offer: V2701StudyOffer, attr: String): Double {
        val sec = offer.durationSec
        if (sec <= 0L) return 0.0
        val clean = normalizeAttr(attr)
        val gain = offer.rewards.filter { r ->
            if (clean.isNotEmpty()) r.name.contains(clean)
            else r.name.contains("力量") || r.name.contains("智力") || r.name.contains("魅力")
        }.sumOf { it.totalAmount }
        return if (gain > 0L) gain * 3600.0 / sec.toDouble() else 0.0
    }

    fun selectBest(offers: List<V2701StudyOffer>, ctx: Context): Selection {
        if (offers.isEmpty()) return Selection(reason = "目录无课程")

        val unlocked = offers.filter { o ->
            o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁"
        }
        if (unlocked.isEmpty()) return Selection(reason = "当前年级无已解锁课程")

        val timeValid = if (ctx.maxDurationSec > 0L) {
            unlocked.filter { it.durationSec in 1L..ctx.maxDurationSec }
        } else {
            unlocked
        }
        if (timeValid.isEmpty()) return Selection(reason = "无满足尾盘剩余时长的课程")

        val durPool = if (ctx.strictDurationMin > 0) {
            timeValid.filter { it.durationMin == ctx.strictDurationMin }.ifEmpty { timeValid }
        } else {
            timeValid
        }

        val affordable = if (ctx.goldAvailable >= 0) {
            durPool.filter { it.goldCost <= ctx.goldAvailable.toLong() }
        } else {
            durPool
        }
        if (affordable.isEmpty()) return Selection(reason = "当前金币不足以支付学费")

        val ready = affordable.filter { it.canDo && !it.ownerNeedCare }
        if (ready.isEmpty()) {
            val careBlocked = affordable.filter { it.ownerNeedCare }
            if (careBlocked.isNotEmpty()) {
                val needStamina = careBlocked.filter { it.staminaCost > 0L }.minOfOrNull { it.staminaCost.toInt() } ?: 0
                val needClean = careBlocked.filter { it.cleanCost > 0L }.minOfOrNull { it.cleanCost.toInt() } ?: 0
                return Selection(
                    ownerNeedCare = true,
                    needStamina = needStamina,
                    needClean = needClean,
                    reason = "可行课程需先补给体力/清洁",
                )
            }
            return Selection(reason = "当前无可直接开课的课程")
        }

        // 1. 精确同名匹配（非冲榜或冲榜同名且时长允许时优先保留规划意图）
        val prefName = ctx.preferredName.trim()
        if (prefName.isNotEmpty()) {
            val exact = ready.firstOrNull { it.name == prefName }
            if (exact != null && (!ctx.inRankMode || creditPerHour(exact) >= ready.maxOf { creditPerHour(it) } - 0.01)) {
                return Selection(offer = exact, reason = "精确匹配「${exact.name}」")
            }
        }

        // 2. 冲榜（学分榜）：学分时薪最高优先
        if (ctx.inRankMode) {
            val picked = ready.maxWith(
                compareBy<V2701StudyOffer> { creditPerHour(it) }
                    .thenBy { if (matchesAttr(it, ctx.preferredAttr)) 1 else 0 }
                    .thenBy { it.studyCredit }
                    .thenBy { if (it.recommended) 1 else 0 }
                    .thenBy { -it.goldCost },
            )
            return Selection(offer = picked, reason = "冲榜学分时薪最高")
        }

        // 3. 日常模式：优先匹配目标属性与期望时长，其次综合时薪
        val picked = ready.maxWith(
            compareBy<V2701StudyOffer> { if (matchesAttr(it, ctx.preferredAttr)) 1 else 0 }
                .thenBy {
                    if (ctx.preferredDurationMin > 0 && it.durationMin > 0) {
                        -kotlin.math.abs(it.durationMin - ctx.preferredDurationMin)
                    } else 0
                }
                .thenBy { attrGainPerHour(it, ctx.preferredAttr) }
                .thenBy { creditPerHour(it) }
                .thenBy { if (it.recommended) 1 else 0 }
                .thenBy { -it.goldCost },
        )
        return Selection(offer = picked, reason = "按目标属性与收益择优")
    }
}

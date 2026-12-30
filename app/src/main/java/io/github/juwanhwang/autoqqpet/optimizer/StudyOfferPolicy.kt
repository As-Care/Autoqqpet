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
        /** true = 严守 [preferredAttr] 属性边界（自定义排班固定属性/均衡轮转、开职业或常规单属性），绝不跨属性替补。 */
        val strictAttr: Boolean = false,
        val preferredDurationMin: Int = 0,
        val strictDurationMin: Int = 0,
        val inRankMode: Boolean = false,
        /** 冲榜周日跨零点卡分模式：必须挑能跨过周一 00:02 的最长课程，绝不被时薪短课覆盖。 */
        val crossMidnight: Boolean = false,
        /** 跨零点卡分所需的最小单课秒数（>0 时剔除跨不过零点的短课）。 */
        val minDurationSec: Long = 0L,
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

    /** 带学园/年级定位信息的 v2701 课程候选，用于跨学园补修未结课课程。 */
    data class ScopedStudyOffer(
        val stage: Int,
        val grade: Int,
        val schoolName: String = "",
        val gradeName: String = "",
        val offer: V2701StudyOffer,
    ) {
        val locationLabel: String
            get() = listOf(schoolName, gradeName).filter { it.isNotBlank() }.joinToString(" · ")
    }

    data class UnfinishedBonusContext(
        /** 属性过滤：`"auto"` 或空表示全部属性自动补修；否则仅补修指定属性（`"力量"` / `"智力"` / `"魅力"`）。 */
        val attrFilter: String = "auto",
        /** 可用学费预算（已扣 `goldReserve`；`< 0` 表示不限制）。 */
        val goldAvailable: Int = -1,
        /** 允许的最大单节课时秒数（用于午夜不跨 0 点保护；`0` 表示不限制）。 */
        val maxDurationSec: Long = 0L,
    )

    data class UnfinishedBonusSelection(
        val target: ScopedStudyOffer? = null,
        val ownerNeedCare: Boolean = false,
        val needStamina: Int = 0,
        val needClean: Int = 0,
        val reason: String = "",
    )

    /** 判定当前是否已进入 8 小时轻度疲劳线（满 8 小时 480 分钟或服务端已确认整体疲劳）。 */
    fun isFatiguedForPostAction(fatigueMinutesToday: Int, payTired: Boolean): Boolean =
        fatigueMinutesToday >= FATIGUE_CAP_MIN || payTired

    /** 判定当前是否已进入 12 小时重度疲劳线（仅按当日累计学工 ≥ 720 分钟判定，不被 8 小时轻度疲劳误触发）。 */
    fun isHeavyFatiguedForPostAction(fatigueMinutesToday: Int): Boolean =
        fatigueMinutesToday >= HEAVY_FATIGUE_CAP_MIN

    /**
     * 按当前疲劳时长解析本轮应触发的疲劳后动作，返回 `(action, triggeredByHeavy12h)`：
     * - 到达 12h 重度疲劳线且配置了 12h 动作 → 优先执行 12h 动作（`triggeredByHeavy12h = true`）；
     * - 到达 12h 重度疲劳线但 12h 设为 `none`（延续）→ 沿用 8h 动作（若有配置）；
     * - 仅到达 8h 疲劳线（未满 12h）→ 执行 8h 动作（若有配置）；
     * - 未达 8h → 返回 `"none" to false`。
     */
    fun resolveActiveFatigueAction(
        fatigueAction8h: String,
        heavyFatigueAction12h: String,
        fatigueMinutesToday: Int,
        payTired: Boolean,
    ): Pair<String, Boolean> {
        val a8 = fatigueAction8h.trim().ifBlank { RunnerConfig.FATIGUE_ACTION_NONE }
        val a12 = heavyFatigueAction12h.trim().ifBlank { RunnerConfig.FATIGUE_ACTION_NONE }
        if (isHeavyFatiguedForPostAction(fatigueMinutesToday)) {
            if (a12 != RunnerConfig.FATIGUE_ACTION_NONE) return a12 to true
            if (a8 != RunnerConfig.FATIGUE_ACTION_NONE) return a8 to false
            return RunnerConfig.FATIGUE_ACTION_NONE to false
        }
        if (isFatiguedForPostAction(fatigueMinutesToday, payTired) && a8 != RunnerConfig.FATIGUE_ACTION_NONE) {
            return a8 to false
        }
        return RunnerConfig.FATIGUE_ACTION_NONE to false
    }

    /**
     * 疲劳后补修未结课课程纯逻辑策略：
     * - 仅选择「已解锁 + 尚未结课（`hasCompletionBonusRemaining`）+ 匹配属性过滤 + 不跨 0 点 + 学费在预算内」的课程；
     * - 排序优先收割结课额外属性奖励：
     *   1. 距离结课剩余课时最少（如 `1/2` 差 1 节拿结课奖励优先于 `0/2`）；
     *   2. 单节耗时更短（疲劳期常规属性打折，短课最快拿到固定结课奖励）；
     *   3. 学园阶段与年级由高到低（高学园/高年级结课属性奖励更丰厚）；
     *   4. 学费更低。
     */
    fun selectUnfinishedBonus(
        candidates: List<ScopedStudyOffer>,
        ctx: UnfinishedBonusContext = UnfinishedBonusContext(),
    ): UnfinishedBonusSelection {
        if (candidates.isEmpty()) return UnfinishedBonusSelection(reason = "未扫到任何课程")

        val unfinished = candidates.filter { sc ->
            val o = sc.offer
            o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁" && o.hasCompletionBonusRemaining
        }
        if (unfinished.isEmpty()) return UnfinishedBonusSelection(reason = "当前范围内无未结课课程")

        val cleanAttr = if (ctx.attrFilter.trim().equals("auto", ignoreCase = true) || ctx.attrFilter.isBlank()) {
            ""
        } else {
            normalizeAttr(ctx.attrFilter)
        }
        val attrMatched = if (cleanAttr.isNotEmpty()) {
            unfinished.filter { matchesAttr(it.offer, cleanAttr) }
        } else {
            unfinished
        }
        if (attrMatched.isEmpty()) {
            return UnfinishedBonusSelection(reason = "当前范围内无未结课的${cleanAttr}课程")
        }

        val timeValid = if (ctx.maxDurationSec > 0L) {
            attrMatched.filter { it.offer.durationSec in 1L..ctx.maxDurationSec }
        } else {
            attrMatched
        }
        if (timeValid.isEmpty()) {
            return UnfinishedBonusSelection(reason = "距 00:00 剩余时间不足以完成未结课课程")
        }

        val affordable = if (ctx.goldAvailable >= 0) {
            timeValid.filter { it.offer.goldCost <= ctx.goldAvailable.toLong() }
        } else {
            timeValid
        }
        if (affordable.isEmpty()) {
            return UnfinishedBonusSelection(reason = "当前可用金币不足以支付未结课课程学费")
        }

        val ready = affordable.filter { it.offer.canDo && !it.offer.ownerNeedCare }
        if (ready.isEmpty()) {
            val careBlocked = affordable.filter { it.offer.ownerNeedCare }
            if (careBlocked.isNotEmpty()) {
                val needStamina = careBlocked.filter { it.offer.staminaCost > 0L }.minOfOrNull { it.offer.staminaCost.toInt() } ?: 0
                val needClean = careBlocked.filter { it.offer.cleanCost > 0L }.minOfOrNull { it.offer.cleanCost.toInt() } ?: 0
                return UnfinishedBonusSelection(
                    ownerNeedCare = true,
                    needStamina = needStamina,
                    needClean = needClean,
                    reason = "未结课课程需先补给体力/清洁",
                )
            }
            return UnfinishedBonusSelection(reason = "当前无可直接开课的未结课课程")
        }

        val picked = ready.minWith(
            compareBy<ScopedStudyOffer> { it.offer.remainingLessons }
                .thenBy { if (it.offer.durationSec > 0L) it.offer.durationSec else Long.MAX_VALUE }
                .thenByDescending { it.stage }
                .thenByDescending { it.grade }
                .thenBy { it.offer.goldCost }
                .thenBy { it.offer.eventId },
        )
        val o = picked.offer
        val prog = "${o.effectiveCompletedLessons}/${o.effectiveTotalLessons}"
        val attrTag = o.primaryAttrLabel?.let { "·$it" }.orEmpty()
        return UnfinishedBonusSelection(
            target = picked,
            reason = "未结课进度 $prog（差${o.remainingLessons}节拿结课奖励$attrTag）",
        )
    }

    /** 提取课程主要关联属性（力量/智力/魅力），优先从奖励推断，兜底用 `attrTagIds`（1智/2力/3魅）。 */
    fun attrLabelsOf(offer: V2701StudyOffer): Set<String> = offer.attrLabels()

    fun primaryAttrOf(offer: V2701StudyOffer): String? = offer.primaryAttrLabel

    fun matchesAttr(offer: V2701StudyOffer, attr: String): Boolean {
        val clean = normalizeAttr(attr)
        if (clean.isEmpty()) return false
        return clean in offer.attrLabels()
    }

    private fun normalizeAttr(raw: String): String {
        val t = raw.trim()
        return when {
            t.contains("智力") || t == "智" || t.equals("intelligence", ignoreCase = true) ||
                t.equals("intel", ignoreCase = true) || t.equals("int", ignoreCase = true) ||
                t.equals("iq", ignoreCase = true) -> "智力"
            t.contains("魅力") || t == "魅" || t.equals("charm", ignoreCase = true) ||
                t.equals("cha", ignoreCase = true) -> "魅力"
            t.contains("力量") || t == "力" || t.equals("strength", ignoreCase = true) ||
                t.equals("str", ignoreCase = true) -> "力量"
            else -> ""
        }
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
        val gain = offer.attrGain(clean)
        return if (gain > 0L) gain * 3600.0 / sec.toDouble() else 0.0
    }

    fun selectBest(offers: List<V2701StudyOffer>, ctx: Context): Selection {
        if (offers.isEmpty()) return Selection(reason = "目录无课程")

        val unlocked = offers.filter { o ->
            o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁"
        }
        if (unlocked.isEmpty()) return Selection(reason = "当前年级无已解锁课程")

        val timeValid = unlocked.filter { o ->
            val maxOk = ctx.maxDurationSec <= 0L || o.durationSec in 1L..ctx.maxDurationSec
            val minOk = ctx.minDurationSec <= 0L || o.durationSec >= ctx.minDurationSec
            maxOk && minOk
        }
        if (timeValid.isEmpty()) {
            val why = if (ctx.crossMidnight || ctx.minDurationSec > 0L) {
                "当前无满足跨零点最小时长（≥${ctx.minDurationSec}s）的课程"
            } else {
                "无满足剩余时间窗口（≤${ctx.maxDurationSec}s）的课程"
            }
            return Selection(reason = why)
        }

        val cleanAttr = normalizeAttr(ctx.preferredAttr)
        val attrPool = if (ctx.strictAttr && cleanAttr.isNotEmpty()) {
            timeValid.filter { matchesAttr(it, cleanAttr) }.also {
                if (it.isEmpty()) return Selection(reason = "当前年级无已解锁的${cleanAttr}课程")
            }
        } else {
            timeValid
        }

        val durPool = if (ctx.strictDurationMin > 0) {
            attrPool.filter { it.durationMin == ctx.strictDurationMin }.ifEmpty { attrPool }
        } else {
            attrPool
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

        // 0. 冲榜周日跨零点卡分：最长可跨零点课程绝对优先（禁止短课凭高时薪抢跑）
        if (ctx.crossMidnight) {
            val picked = ready.maxWith(
                compareBy<V2701StudyOffer> { it.durationSec }
                    .thenBy { creditPerHour(it) }
                    .thenBy { if (matchesAttr(it, ctx.preferredAttr)) 1 else 0 }
                    .thenBy { it.studyCredit }
                    .thenBy { if (it.recommended) 1 else 0 }
                    .thenBy { -it.goldCost },
            )
            return Selection(offer = picked, reason = "冲榜跨零点最长课程优先")
        }

        // 1. 精确同名匹配（非冲榜或冲榜同名且时长允许时优先保留规划意图）
        val prefName = ctx.preferredName.trim()
        if (prefName.isNotEmpty()) {
            val exact = ready.firstOrNull { it.name == prefName }
            if (exact != null && (!ctx.inRankMode || creditPerHour(exact) >= ready.maxOf { creditPerHour(it) } - 0.01)) {
                return Selection(offer = exact, reason = "精确匹配「${exact.name}」")
            }
        }

        // 2. 冲榜（学分榜）：学分时薪最高优先，同学分时薪下优先未结课课程（0 速度损失顺手解锁下一门）
        if (ctx.inRankMode) {
            val picked = ready.maxWith(
                compareBy<V2701StudyOffer> { kotlin.math.round(creditPerHour(it) * 10.0) }
                    .thenBy { if (it.hasCompletionBonusRemaining) 1 else 0 }
                    .thenBy { if (it.hasCompletionBonusRemaining && it.remainingLessons > 0) -it.remainingLessons else Int.MIN_VALUE }
                    .thenBy { if (matchesAttr(it, ctx.preferredAttr)) 1 else 0 }
                    .thenBy { it.studyCredit }
                    .thenBy { if (it.recommended) 1 else 0 }
                    .thenBy { -it.goldCost },
            )
            return Selection(offer = picked, reason = "冲榜学分时薪最高")
        }

        // 3. 日常模式：优先匹配目标属性；同属性内若存在效率不低于最优 90% 的未结课课程，优先学完解锁下一门
        val attrMatchedReady = if (cleanAttr.isNotEmpty()) {
            ready.filter { matchesAttr(it, cleanAttr) }.ifEmpty { ready }
        } else {
            ready
        }
        val maxAttrRate = attrMatchedReady.maxOf { attrGainPerHour(it, cleanAttr) }
        val unfinishedGood = attrMatchedReady.filter { o ->
            o.hasCompletionBonusRemaining && (maxAttrRate <= 0.0 || attrGainPerHour(o, cleanAttr) >= maxAttrRate * 0.90 - 1e-6)
        }
        val dailyPool = unfinishedGood.ifEmpty { attrMatchedReady }
        val picked = dailyPool.maxWith(
            compareBy<V2701StudyOffer> { if (matchesAttr(it, ctx.preferredAttr)) 1 else 0 }
                .thenBy { if (it.hasCompletionBonusRemaining) 1 else 0 }
                .thenBy { if (it.hasCompletionBonusRemaining && it.remainingLessons > 0) -it.remainingLessons else Int.MIN_VALUE }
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
        return Selection(
            offer = picked,
            reason = if (unfinishedGood.isNotEmpty()) "按目标属性优先未结课课程" else "按目标属性与收益择优",
        )
    }
}

package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer
import kotlin.random.Random

/**
 * v2701 打工委托选单评分与自动刷新决策状态机（纯逻辑、零 Android/网络依赖）。
 *
 * 核心规则：
 * - 四种选单策略：`net_gold_hr` / `max_gold` / `points_hr` / `balanced`；
 * - 品质达标即停刷；默认过滤 `moodCost > 0`（4 张全耗心情时优先刷新，无刷新可做则兜底选中）；
 * - 刷新优先级：免费次数 → 刷新券（受保留底线 `ticketReserve`、单轮上限 `maxTicketsPerRound` 与单轮硬步数上限 `<=10` 约束）；
 * - 疲劳期（`isFatigue` 或当日累计 >= 480 分钟）禁止烧刷新券（仅 `points_hr` / 冲榜例外），仍允许用免费次数；
 * - 任一刷新写包失败（`Rejected`/`Unverified`）立刻停刷并回退采用当前在线目录中的最优委托。
 */
object WorkOfferPolicy {

    /** 单次派单最多执行刷新次数硬上限，防止异常死循环。 */
    const val HARD_MAX_STEPS = 10
    /** 疲劳期门限（分钟：每日累计 8 小时）。 */
    const val FATIGUE_MINUTES_THRESHOLD = 480
    /** 两次刷新之间建议拟人化延迟区间（毫秒）。 */
    const val REFRESH_DELAY_MIN_MS = 800L
    const val REFRESH_DELAY_MAX_MS = 1_300L

    enum class Strategy(val key: String, val label: String) {
        NET_GOLD_HR("net_gold_hr", "净时薪金币"),
        MAX_GOLD("max_gold", "单次总金币"),
        POINTS_HR("points_hr", "时薪工分"),
        BALANCED("balanced", "品质与净时薪均衡"),
        ;

        companion object {
            fun of(raw: String?): Strategy = when (raw?.trim()?.lowercase()) {
                MAX_GOLD.key -> MAX_GOLD
                POINTS_HR.key -> POINTS_HR
                BALANCED.key -> BALANCED
                else -> NET_GOLD_HR
            }
        }
    }

    enum class MinQuality(val key: String, val level: Int) {
        ANY("any", V2701Proto.QUALITY_ANY),
        BLUE("blue", V2701Proto.QUALITY_BLUE),
        PURPLE("purple", V2701Proto.QUALITY_PURPLE),
        GOLD("gold", V2701Proto.QUALITY_GOLD),
        RED("red", V2701Proto.QUALITY_RED),
        ;

        companion object {
            fun of(raw: String?): MinQuality = when (raw?.trim()?.lowercase()) {
                ANY.key -> ANY
                BLUE.key -> BLUE
                PURPLE.key -> PURPLE
                RED.key -> RED
                else -> GOLD
            }
        }
    }

    data class Config(
        val refreshEnabled: Boolean = false,
        val freeRefreshEnabled: Boolean = true,
        val ticketRefreshEnabled: Boolean = false,
        val strategy: Strategy = Strategy.NET_GOLD_HR,
        val minQuality: MinQuality = MinQuality.GOLD,
        val maxTicketsPerRound: Int = 3,
        val ticketReserve: Int = 5,
        val allowMoodCost: Boolean = false,
        val biscuitPrice: Int = 5,
        val soapPrice: Int = 2,
        val maxStepsPerRound: Int = HARD_MAX_STEPS,
    )

    data class Context(
        val withHire: Boolean = false,
        /** 排班步指定分钟数（0=不限；硬匹配并在开启刷新时纳入达标条件）。 */
        val requiredDurationMin: Int = 0,
        /** 软偏好时长分钟数（如 4 小时慢工偏好；有匹配优先选，绝不为了凑时长白烧刷新券）。 */
        val preferredDurationMin: Int = 0,
        /** 优先最长可用委托（如冲榜跨零点卡分 / 4h 低频挂机）。 */
        val preferLongest: Boolean = false,
        /** 冲榜周日跨零点卡分：必须挑选时长 >= [minDurationSec] 且最长的可跨零点委托。 */
        val crossMidnight: Boolean = false,
        /** 跨零点卡分所需的最小委托秒数（>0 时拦截跨不过零点的短委托）。 */
        val minDurationSec: Long = 0L,
        /** 剩余可用时间上限秒数（如午夜不跨 0 点保护、冲榜尾盘；0=不限）。 */
        val maxDurationSec: Long = 0L,
        /** 冲榜打工赛道：强制按 `points_hr` 评分。 */
        val inRankMode: Boolean = false,
        /** 冲榜周日尾盘禁区（距定榜 <30min）：禁止刷新，直选当前最优。 */
        val rankFinaleLockout: Boolean = false,
        /** 今日已累计打工/学习疲劳分钟数（>=480 视为进入疲劳期）。 */
        val fatigueMinutesToday: Int = 0,
        /** 外部硬禁烧券（如低预算保护）。 */
        val forceNoTicket: Boolean = false,
        /** 上下文目标策略覆盖（例如未开启委托自动刷新时，按主页「工分优先/金币优先」目标择优）。 */
        val goalOverrideStrategy: Strategy? = null,
    )

    data class PickResult(
        val best: V2701WorkOffer?,
        val score: Double = 0.0,
        val usedMoodFallback: Boolean = false,
        val matchedRequiredDuration: Boolean = true,
        val ownerNeedCare: Boolean = false,
        val hireeNeedCare: Boolean = false,
        /** 整板委托本身全部不可执行（无委托或全员 canDo=false/生病/被雇好友需照顾），刷新板面无法修复。 */
        val unplayableBoard: Boolean = false,
        val serverHint: String = "",
        val reason: String = "",
    )

    sealed interface StepAction {
        data class Pick(val offer: V2701WorkOffer, val reason: String) : StepAction
        data class RefreshFree(val reason: String) : StepAction
        data class RefreshTicket(val reason: String) : StepAction
        data class NeedCare(val reason: String) : StepAction
        data class NoneAvailable(val reason: String, val unplayableBoard: Boolean = false) : StepAction
    }

    sealed interface RefreshOutcome {
        data class Ok(val catalog: V2701WorkCatalog) : RefreshOutcome
        data class Rejected(val code: Int, val message: String = "") : RefreshOutcome
        data class Unverified(val reason: String = "") : RefreshOutcome
    }

    data class SessionResult(
        val finalCatalog: V2701WorkCatalog,
        val chosen: V2701WorkOffer?,
        val action: StepAction,
        val freeRefreshUsed: Int = 0,
        val ticketRefreshUsed: Int = 0,
        val stepsDone: Int = 0,
        val refreshFailed: Boolean = false,
        val failureReason: String = "",
    )

    // ———————————————— 评分与选单纯函数 ————————————————

    fun effectiveStrategy(cfg: Config, ctx: Context): Strategy = when {
        ctx.inRankMode -> Strategy.POINTS_HR
        ctx.goalOverrideStrategy != null -> ctx.goalOverrideStrategy
        else -> cfg.strategy
    }

    fun effectiveGold(offer: V2701WorkOffer, withHire: Boolean): Long =
        if (withHire) offer.goldTotal else offer.goldBase

    fun supplyCost(offer: V2701WorkOffer, biscuitPrice: Int, soapPrice: Int): Double =
        offer.staminaCost / 10.0 * biscuitPrice.coerceAtLeast(0) +
            offer.cleanCost / 10.0 * soapPrice.coerceAtLeast(0)

    fun netGold(offer: V2701WorkOffer, cfg: Config, withHire: Boolean): Double =
        effectiveGold(offer, withHire).toDouble() - supplyCost(offer, cfg.biscuitPrice, cfg.soapPrice)

    fun score(offer: V2701WorkOffer, strategy: Strategy, cfg: Config, withHire: Boolean): Double {
        val durMin = offer.durationMin.coerceAtLeast(1)
        val net = netGold(offer, cfg, withHire)
        return when (strategy) {
            Strategy.NET_GOLD_HR -> net * 60.0 / durMin
            Strategy.MAX_GOLD -> effectiveGold(offer, withHire).toDouble()
            Strategy.POINTS_HR -> offer.workCredit * 60.0 / durMin
            Strategy.BALANCED -> offer.quality * 1000.0 + net * 60.0 / durMin
        }
    }

    /** 从当前 4 张委托中筛选并评出最优候选（含心情损耗过滤与兜底标记）。 */
    fun selectBest(
        offers: List<V2701WorkOffer>,
        cfg: Config,
        ctx: Context = Context(),
    ): PickResult {
        if (offers.isEmpty()) return PickResult(best = null, unplayableBoard = true, reason = "当前目录无委托")

        val playable = offers.filter { it.canDo && !it.isSick && it.durationSec > 0L }
        if (playable.isEmpty()) {
            val ownerCare = offers.any { it.ownerNeedCare && !it.isSick }
            val hireeCare = offers.any { it.hireeNeedCare && !it.isSick }
            val hint = offers.firstNotNullOfOrNull { it.toastMsg.trim().takeIf(String::isNotEmpty) }.orEmpty()
            val why = when {
                ownerCare -> "全部委托需先照顾宠物"
                hireeCare && hint.isNotEmpty() -> "雇佣好友宠物需先照顾（$hint）"
                hireeCare -> "雇佣好友宠物需先照顾"
                hint.isNotEmpty() -> "当前无可执行打工委托（$hint）"
                else -> "当前无可执行打工委托"
            }
            return PickResult(
                best = null,
                ownerNeedCare = ownerCare,
                hireeNeedCare = hireeCare,
                unplayableBoard = true,
                serverHint = hint,
                reason = why,
            )
        }

        val timeBounded = playable.filter { o ->
            val maxOk = ctx.maxDurationSec <= 0L || o.durationSec <= ctx.maxDurationSec
            val minOk = ctx.minDurationSec <= 0L || o.durationSec >= ctx.minDurationSec
            maxOk && minOk
        }
        if (timeBounded.isEmpty()) {
            val why = if (ctx.crossMidnight || ctx.minDurationSec > 0L) {
                "当前无满足跨零点最小时长（≥${ctx.minDurationSec}s）的打工委托"
            } else {
                "剩余时间窗口（≤${ctx.maxDurationSec}s）内无适配委托"
            }
            return PickResult(best = null, reason = why)
        }

        val (durPool, matchedDuration) = when {
            ctx.requiredDurationMin > 0 -> {
                val exact = timeBounded.filter { it.durationMin == ctx.requiredDurationMin }
                if (exact.isNotEmpty()) exact to true else timeBounded to false
            }
            ctx.preferredDurationMin > 0 && !ctx.crossMidnight && !ctx.preferLongest -> {
                val exact = timeBounded.filter { it.durationMin == ctx.preferredDurationMin }
                if (exact.isNotEmpty()) exact to true else timeBounded to true
            }
            else -> timeBounded to true
        }

        val (moodPool, usedMoodFallback) = if (!cfg.allowMoodCost) {
            val noMood = durPool.filter { it.moodCost <= 0L }
            if (noMood.isNotEmpty()) noMood to false else durPool to true
        } else {
            durPool to false
        }

        // 开启委托自动刷新且设置了品质阈值（如「仅红色」「金色及以上」）时：
        // 若当前板面已有达标品质的单（如红 4h），优先在达标品质池里按所选策略择优，
        // 避免短紫/短蓝单因“净时薪更高”把已出的红单盖过，导致误判未达标继续把红单刷飞或兜底跳过红单。
        val activePool = if (cfg.refreshEnabled &&
            cfg.minQuality.level > V2701Proto.QUALITY_ANY &&
            !ctx.inRankMode &&
            !ctx.crossMidnight
        ) {
            val qualityMet = moodPool.filter { it.quality >= cfg.minQuality.level }
            if (qualityMet.isNotEmpty()) qualityMet else moodPool
        } else {
            moodPool
        }

        val strategy = effectiveStrategy(cfg, ctx)
        val comparator = Comparator<V2701WorkOffer> { a, b ->
            if (ctx.crossMidnight || ctx.preferLongest) {
                val longCmp = b.durationSec.compareTo(a.durationSec)
                if (longCmp != 0) return@Comparator longCmp
            }
            val sc = score(b, strategy, cfg, ctx.withHire).compareTo(score(a, strategy, cfg, ctx.withHire))
            if (sc != 0) return@Comparator sc
            if (strategy == Strategy.MAX_GOLD) {
                val durCmp = a.durationSec.compareTo(b.durationSec)
                if (durCmp != 0) return@Comparator durCmp
            }
            val netCmp = netGold(b, cfg, ctx.withHire).compareTo(netGold(a, cfg, ctx.withHire))
            if (netCmp != 0) return@Comparator netCmp
            val qCmp = b.quality.compareTo(a.quality)
            if (qCmp != 0) return@Comparator qCmp
            val durCmp = a.durationSec.compareTo(b.durationSec)
            if (durCmp != 0) return@Comparator durCmp
            a.eventId.compareTo(b.eventId)
        }

        val best = activePool.sortedWith(comparator).first()
        val bestScore = score(best, strategy, cfg, ctx.withHire)
        val reason = buildString {
            if (ctx.crossMidnight) append("跨零点最长")
            else if (ctx.preferLongest) append("低频长档")
            append("${strategy.label}最优「${best.name}」（${best.qualityLabel}/${best.durationMin}分）")
            if (usedMoodFallback) append("·心情耗损兜底")
            if (!matchedDuration) append("·未命中指定${ctx.requiredDurationMin}分档")
        }
        return PickResult(
            best = best,
            score = bestScore,
            usedMoodFallback = usedMoodFallback,
            matchedRequiredDuration = matchedDuration,
            ownerNeedCare = false,
            reason = reason,
        )
    }

    /**
     * 判断当前是否处于全员疲劳期（当日累计 >= 8h，或板面所有有效委托均被服务端标为疲劳）：
     * 当日未满 8h 时，仅 240m/120m 单张长单因“做完会跨 8h 线”被服务端标 `isFatigue=true` 并不算全员疲劳，
     * 10m/45m 满额短单仍应允许正常刷新。
     */
    fun isInFatigue(catalog: V2701WorkCatalog, ctx: Context): Boolean {
        if (ctx.fatigueMinutesToday >= FATIGUE_MINUTES_THRESHOLD) return true
        val activeOffers = catalog.offers.filter { !it.isSick && it.durationSec > 0L }
        return activeOffers.isNotEmpty() && activeOffers.all { it.isFatigue }
    }

    /**
     * 单步决策：给定当前目录与本轮已刷计数，决定立刻开工、免费刷新、用券刷新还是照顾/放弃。
     */
    fun decideNext(
        catalog: V2701WorkCatalog,
        cfg: Config,
        ctx: Context = Context(),
        stepsDone: Int = 0,
        ticketsUsed: Int = 0,
    ): StepAction {
        val pick = selectBest(catalog.offers, cfg, ctx)
        val best = pick.best

        // 1. 若无可执行委托且原因仅为自身需照顾，先交 CareManager 处理而非空刷
        if (best == null && pick.ownerNeedCare) {
            return StepAction.NeedCare(pick.reason)
        }

        // 1b. 若整板委托均不可执行（全 canDo=false / 生病 / 被雇好友需照顾等），刷新板面无法改变状态，
        // 绝不白烧免费次数或刷新券，直接返回交上层换好友或独自开工。
        if (best == null && pick.unplayableBoard) {
            return StepAction.NoneAvailable(pick.reason, unplayableBoard = true)
        }

        // 2. 达标停刷：品质 >= 阈值、未被迫走心情损耗兜底、且满足指定时长约束
        if (best != null &&
            best.quality >= cfg.minQuality.level &&
            !pick.usedMoodFallback &&
            (ctx.requiredDurationMin <= 0 || pick.matchedRequiredDuration)
        ) {
            return StepAction.Pick(best, "${pick.reason}，已达标停刷")
        }

        // 3. 刷新关闭 / 尾盘禁刷 / 已达单轮硬步数上限 → 立即停刷
        val stepCap = cfg.maxStepsPerRound.coerceIn(0, HARD_MAX_STEPS)
        if (!cfg.refreshEnabled || ctx.rankFinaleLockout || stepsDone >= stepCap) {
            return fallbackPickOrNone(best, pick, when {
                !cfg.refreshEnabled -> "未开启自动刷新"
                ctx.rankFinaleLockout -> "冲榜尾盘禁刷"
                else -> "已达单轮刷新步数上限($stepCap)"
            })
        }

        // 4. 免费刷新优先（疲劳期也允许免费白嫖）
        if (cfg.freeRefreshEnabled && catalog.freeRefreshLeft > 0) {
            val why = if (best == null) {
                "当前无适配委托，使用免费刷新（剩${catalog.freeRefreshLeft}次）"
            } else {
                "当前最优「${best.name}」未达标（${best.qualityLabel}${if (pick.usedMoodFallback) "/耗心情" else ""}），优先免费刷新"
            }
            return StepAction.RefreshFree(why)
        }

        // 5. 刷新券：受疲劳保护、单轮张数上限与库存保留底线共同约束
        val strategy = effectiveStrategy(cfg, ctx)
        val fatigueBlocksTicket = isInFatigue(catalog, ctx) && strategy != Strategy.POINTS_HR
        val canUseTicket = cfg.ticketRefreshEnabled &&
            !ctx.forceNoTicket &&
            !fatigueBlocksTicket &&
            ticketsUsed < cfg.maxTicketsPerRound.coerceAtLeast(0) &&
            catalog.refreshTicketCount > cfg.ticketReserve.coerceAtLeast(0).toLong()

        if (canUseTicket) {
            val why = "免费次数已尽，消耗刷新券（库存${catalog.refreshTicketCount} > 底线${cfg.ticketReserve}，本轮已用$ticketsUsed/${cfg.maxTicketsPerRound}）"
            return StepAction.RefreshTicket(why)
        }

        val stopReason = when {
            !cfg.ticketRefreshEnabled -> "免费已尽且未开启刷新券"
            fatigueBlocksTicket -> "疲劳期禁止消耗刷新券"
            ctx.forceNoTicket -> "当前上下文禁止消耗刷新券"
            ticketsUsed >= cfg.maxTicketsPerRound.coerceAtLeast(0) -> "已达单轮用券上限(${cfg.maxTicketsPerRound})"
            catalog.refreshTicketCount <= cfg.ticketReserve.coerceAtLeast(0).toLong() ->
                "刷新券触及保留底线(${catalog.refreshTicketCount}<=${cfg.ticketReserve})"
            else -> "无可继续刷新条件"
        }
        return fallbackPickOrNone(best, pick, stopReason)
    }

    /**
     * 完整运行单轮刷新会话状态机：
     * - 每次刷新前调用 [delayBeforeRefresh] 注入节流/拟人化延迟；
     * - 任一刷新写包返回 [RefreshOutcome.Rejected] 或 [RefreshOutcome.Unverified] 时立即停刷，
     *   回退采用**当前在线目录**中的最优可执行委托，绝不阻塞开工。
     */
    fun runSession(
        initial: V2701WorkCatalog,
        cfg: Config,
        ctx: Context = Context(),
        refresh: (useTicket: Boolean) -> RefreshOutcome,
        delayBeforeRefresh: (stepIndex: Int) -> Unit = {},
    ): SessionResult {
        var current = initial
        var freeUsed = 0
        var ticketsUsed = 0
        var stepsDone = 0

        while (true) {
            when (val action = decideNext(current, cfg, ctx, stepsDone, ticketsUsed)) {
                is StepAction.Pick -> return SessionResult(
                    finalCatalog = current,
                    chosen = action.offer,
                    action = action,
                    freeRefreshUsed = freeUsed,
                    ticketRefreshUsed = ticketsUsed,
                    stepsDone = stepsDone,
                )
                is StepAction.NeedCare, is StepAction.NoneAvailable -> return SessionResult(
                    finalCatalog = current,
                    chosen = null,
                    action = action,
                    freeRefreshUsed = freeUsed,
                    ticketRefreshUsed = ticketsUsed,
                    stepsDone = stepsDone,
                )
                is StepAction.RefreshFree, is StepAction.RefreshTicket -> {
                    val useTicket = action is StepAction.RefreshTicket
                    delayBeforeRefresh(stepsDone)
                    when (val res = refresh(useTicket)) {
                        is RefreshOutcome.Ok -> {
                            current = res.catalog
                            stepsDone++
                            if (useTicket) ticketsUsed++ else freeUsed++
                        }
                        is RefreshOutcome.Rejected -> {
                            val failReason = "刷新被拒 code=${res.code} ${res.message}".trim()
                            return fallbackAfterFailure(current, cfg, ctx, freeUsed, ticketsUsed, stepsDone, failReason)
                        }
                        is RefreshOutcome.Unverified -> {
                            val failReason = "刷新未确认 ${res.reason}".trim()
                            return fallbackAfterFailure(current, cfg, ctx, freeUsed, ticketsUsed, stepsDone, failReason)
                        }
                    }
                }
            }
        }
    }

    /** 两次刷新之间的随机拟人化等待（800..1300ms）。 */
    fun refreshDelayMs(rng: Random = Random.Default): Long =
        rng.nextLong(REFRESH_DELAY_MIN_MS, REFRESH_DELAY_MAX_MS + 1L)

    private fun fallbackPickOrNone(best: V2701WorkOffer?, pick: PickResult, stopReason: String): StepAction = when {
        best != null -> StepAction.Pick(best, "${pick.reason}（$stopReason，采用当前最优）")
        pick.ownerNeedCare -> StepAction.NeedCare(pick.reason)
        else -> StepAction.NoneAvailable("${pick.reason}（$stopReason）")
    }

    private fun fallbackAfterFailure(
        current: V2701WorkCatalog,
        cfg: Config,
        ctx: Context,
        freeUsed: Int,
        ticketsUsed: Int,
        stepsDone: Int,
        failReason: String,
    ): SessionResult {
        val pick = selectBest(current.offers, cfg, ctx)
        val fallbackAction = fallbackPickOrNone(pick.best, pick, failReason)
        return SessionResult(
            finalCatalog = current,
            chosen = (fallbackAction as? StepAction.Pick)?.offer,
            action = fallbackAction,
            freeRefreshUsed = freeUsed,
            ticketRefreshUsed = ticketsUsed,
            stepsDone = stepsDone,
            refreshFailed = true,
            failureReason = failReason,
        )
    }
}

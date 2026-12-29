package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.V2701AlbumList
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSummary
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer

/**
 * v2701 纪念卡收集决策状态机与快照模型（纯逻辑、零 Android / 网络依赖）。
 *
 * 规则基于 QQ 9.3.95 `pet_outdoor.apk`（`z5/s2` `WorkEventCollect`、`o5/a` `AlbumSummary`、`d7/a.java:1024-1062`）：
 * 1. 每张委托是否还需要收集以 `offer.needsCardCollect`（`canCollect && collectedCount < maxCount`）为唯一口径，不硬编码 `/3`；
 * 2. 有多张未集齐委托时按用户可选策略排序：
 *    - `shortest`（默认）：最短耗时优先（10m > 45m > 120m > 240m）→ 缺卡最多（0/3 > 1/3 > 2/3）→ 不扣心情 → 净时薪金币；
 *    - `most_missing`：缺卡最多优先（0/3 > 1/3 > 2/3）→ 最短耗时 → 不扣心情 → 净时薪金币；
 *    - `net_gold`：净时薪金币优先 → 缺卡最多 → 最短耗时；
 * 3. 当前职业 4 张委托全已集齐但该职业图鉴未满 100% 时：
 *    - 优先消耗免费刷新（开启且有余次）→ 再消耗刷新券（默认关，遵守保留底线与单轮上限）→ 最后挑耗时最短的一趟（如 10 分钟）快速换池；
 * 4. 不指定职业（`careerType = 0`）时，结合 `0x9fbf_0` 总览跳过已 100% 集齐的职业，按序巡检已解锁职业，找到首张未集齐委托即停扫（零浪费包/零浪费刷券）。
 */
object CardCollectPolicy {

    const val HARD_MAX_REFRESH_STEPS = 10

    enum class Strategy(val key: String, val label: String) {
        SHORTEST("shortest", "最短耗时优先"),
        MOST_MISSING("most_missing", "缺卡最多优先"),
        NET_GOLD("net_gold", "兼顾净时薪"),
        ;

        companion object {
            fun of(raw: String?): Strategy = when (raw?.trim()?.lowercase()) {
                MOST_MISSING.key -> MOST_MISSING
                NET_GOLD.key -> NET_GOLD
                else -> SHORTEST
            }
        }
    }

    data class Config(
        /** 0 = 不指定职业（自动巡检全部未集齐职业）；> 0 = 仅刷指定职业线。 */
        val targetCareerType: Long = 0L,
        val strategy: Strategy = Strategy.SHORTEST,
        val freeRefreshEnabled: Boolean = true,
        val ticketRefreshEnabled: Boolean = false,
        val maxTicketsPerRound: Int = 3,
        val ticketReserve: Int = 5,
        val allowMoodCost: Boolean = false,
        val biscuitPrice: Int = 5,
        val soapPrice: Int = 2,
        val maxStepsPerRound: Int = HARD_MAX_REFRESH_STEPS,
    )

    data class Context(
        val withHire: Boolean = false,
        /** 剩余允许时长上限秒数（例如不跨 0 点保护；0 = 不限）。 */
        val maxDurationSec: Long = 0L,
        val forceNoTicket: Boolean = false,
    )

    data class OfferSelection(
        val offer: V2701WorkOffer?,
        /** true = 命中了尚未集齐纪念卡的目标委托；false = 为换单而挑的最短耗时兜底单。 */
        val isUncollectedTarget: Boolean = false,
        val usedMoodFallback: Boolean = false,
        val ownerNeedCare: Boolean = false,
        val allBoardCollected: Boolean = false,
        val reason: String = "",
    )

    sealed interface StepAction {
        data class PickUncollected(val offer: V2701WorkOffer, val reason: String) : StepAction
        data class RotateFastest(val offer: V2701WorkOffer, val reason: String) : StepAction
        data class RefreshFree(val reason: String) : StepAction
        data class RefreshTicket(val reason: String) : StepAction
        data class NeedCare(val reason: String) : StepAction
        data class NoneAvailable(val reason: String) : StepAction
    }

    data class SessionResult(
        val finalCatalog: V2701WorkCatalog,
        val chosen: V2701WorkOffer?,
        val isUncollectedTarget: Boolean,
        val action: StepAction,
        val freeRefreshUsed: Int = 0,
        val ticketRefreshUsed: Int = 0,
        val stepsDone: Int = 0,
        val refreshFailed: Boolean = false,
        val failureReason: String = "",
    )

    /** 单个已解锁职业的纪念卡进度预览（随心跳快照推送到 UI）。 */
    data class CareerCardProgress(
        val careerType: Long,
        val careerName: String,
        val albumId: String = "",
        val albumName: String = "",
        val collected: Int = -1,
        val total: Int = -1,
        val offerUncollected: Int = -1,
        val offerTotal: Int = 0,
    ) {
        val isComplete: Boolean get() = total > 0 && collected >= total
        val displayTitle: String
            get() = when {
                albumName.isNotBlank() && albumName != careerName -> "$careerName（$albumName）"
                careerName.isNotBlank() -> careerName
                albumName.isNotBlank() -> albumName
                else -> "职业$careerType"
            }
    }

    /** 当前展示板面单张委托的纪念卡摘要。 */
    data class OfferCardBrief(
        val name: String,
        val durationMin: Int,
        val collected: Int,
        val maxCount: Int,
        val isCollected: Boolean,
    )

    /** 纪念卡实时进度快照（写入 `RunnerView.cardSnapshot` 并通过 `StatusSnapshot` 透传 UI）。 */
    data class CardProgressSnapshot(
        val at: Long,
        val targetCareerType: Long,
        val activeCareerType: Long,
        val activeCareerName: String,
        val activeAlbumName: String,
        val phase: String, // collecting / rotating / done / blocked / syncing
        val reason: String,
        val albumCollected: Int,
        val albumTotal: Int,
        val totalCollected: Int,
        val totalCards: Int,
        val todayDrops: Int,
        val lastDropText: String,
        val offers: List<OfferCardBrief> = emptyList(),
        val careers: List<CareerCardProgress> = emptyList(),
    )

    // ———————————————— 核心选单与换单逻辑 ————————————————

    fun netGoldPerHour(offer: V2701WorkOffer, cfg: Config, withHire: Boolean): Double {
        val gold = if (withHire) offer.goldTotal else offer.goldBase
        val supply = offer.staminaCost / 10.0 * cfg.biscuitPrice.coerceAtLeast(0) +
            offer.cleanCost / 10.0 * cfg.soapPrice.coerceAtLeast(0)
        val durMin = offer.durationMin.coerceAtLeast(1)
        return (gold.toDouble() - supply) * 60.0 / durMin
    }

    private fun uncollectedComparator(cfg: Config, ctx: Context): Comparator<V2701WorkOffer> {
        val moodRank: (V2701WorkOffer) -> Int = { if (it.moodCost <= 0L) 0 else 1 }
        val durSec: (V2701WorkOffer) -> Long = { it.durationSec.takeIf { d -> d > 0L } ?: Long.MAX_VALUE }
        val missing: (V2701WorkOffer) -> Int = { it.cardMissingCount }
        val netHr: (V2701WorkOffer) -> Double = { netGoldPerHour(it, cfg, ctx.withHire) }
        return when (cfg.strategy) {
            Strategy.SHORTEST -> compareBy<V2701WorkOffer>(durSec)
                .thenByDescending(missing)
                .thenBy(moodRank)
                .thenByDescending(netHr)
                .thenBy { it.eventId }
            Strategy.MOST_MISSING -> compareByDescending<V2701WorkOffer>(missing)
                .thenBy(durSec)
                .thenBy(moodRank)
                .thenByDescending(netHr)
                .thenBy { it.eventId }
            Strategy.NET_GOLD -> compareByDescending<V2701WorkOffer>(netHr)
                .thenByDescending(missing)
                .thenBy(durSec)
                .thenBy(moodRank)
                .thenBy { it.eventId }
        }
    }

    private fun rotationComparator(cfg: Config, ctx: Context): Comparator<V2701WorkOffer> =
        compareBy<V2701WorkOffer> { it.durationSec.takeIf { d -> d > 0L } ?: Long.MAX_VALUE }
            .thenBy { if (it.moodCost <= 0L) 0 else 1 }
            .thenByDescending { netGoldPerHour(it, cfg, ctx.withHire) }
            .thenBy { it.eventId }

    private fun filterMood(list: List<V2701WorkOffer>, allowMoodCost: Boolean): Pair<List<V2701WorkOffer>, Boolean> {
        if (allowMoodCost) return list to false
        val clean = list.filter { it.moodCost <= 0L }
        return if (clean.isNotEmpty()) clean to false else list to true
    }

    /**
     * 在当前职业的 4 张委托中挑选本轮动作：
     * - 有未集齐的委托且满足时间/状态条件 → 返回最优未集齐单（`isUncollectedTarget = true`）；
     * - 4 张全部已集齐 → 返回最短耗时兜底换池单（`isUncollectedTarget = false, allBoardCollected = true`）；
     * - 全部因体力/清洁不足被挡 → 返回 `ownerNeedCare = true` 通知上层先照顾再重读。
     */
    fun selectBest(
        offers: List<V2701WorkOffer>,
        cfg: Config,
        ctx: Context,
    ): OfferSelection {
        if (offers.isEmpty()) {
            return OfferSelection(offer = null, reason = "当前职业没有返回打工委托")
        }
        val alive = offers.filter { !it.isSick && it.durationSec > 0L && it.buttonText != "未解锁" }
        if (alive.isEmpty()) {
            return OfferSelection(offer = null, reason = "当前职业委托均不可用（生病或未解锁）")
        }
        val timeFits = if (ctx.maxDurationSec > 0L) {
            alive.filter { it.durationSec <= ctx.maxDurationSec }
        } else {
            alive
        }
        if (timeFits.isEmpty()) {
            val minM = alive.minOf { it.durationMin }
            return OfferSelection(offer = null, reason = "剩余时间不足以完成最短委托（需至少 ${minM} 分钟）")
        }

        val doable = timeFits.filter { it.canDo }
        if (doable.isEmpty()) {
            val needCare = timeFits.any { it.ownerNeedCare }
            return OfferSelection(
                offer = null,
                ownerNeedCare = needCare,
                reason = if (needCare) "体力或清洁不足，需先照顾后再开委托" else "当前职业委托均不可接",
            )
        }

        val uncollectedDoable = doable.filter { it.needsCardCollect }
        if (uncollectedDoable.isNotEmpty()) {
            val (pool, moodFallback) = filterMood(uncollectedDoable, cfg.allowMoodCost)
            val best = pool.minWithOrNull(uncollectedComparator(cfg, ctx))
            if (best != null) {
                return OfferSelection(
                    offer = best,
                    isUncollectedTarget = true,
                    usedMoodFallback = moodFallback,
                    allBoardCollected = false,
                    reason = "命中未集齐纪念卡委托「${best.name}」（${best.cardProgressLabel} / ${best.durationMin}分）",
                )
            }
        }

        // 若有未集齐委托因超窗（临近零点）未入选，先明确标注，避免误判为板面已集齐
        val anyUncollectedOnBoard = alive.any { it.needsCardCollect }
        val (rotPool, moodFallback) = filterMood(doable, cfg.allowMoodCost)
        val fastest = rotPool.minWithOrNull(rotationComparator(cfg, ctx))
        return OfferSelection(
            offer = fastest,
            isUncollectedTarget = false,
            usedMoodFallback = moodFallback,
            allBoardCollected = !anyUncollectedOnBoard,
            reason = if (!anyUncollectedOnBoard) {
                "当前 4 张委托均已集齐，可选最短「${fastest?.name.orEmpty()}」（${fastest?.durationMin ?: 0}分）换池"
            } else {
                "未集齐委托暂超出可用时间窗，暂选最短「${fastest?.name.orEmpty()}」（${fastest?.durationMin ?: 0}分）"
            },
        )
    }

    /** 决定单步动作：有未集齐单即选；4 张全已集齐时按 免费刷新 → 刷新券 → 最短一趟换池。 */
    fun decideStep(
        catalog: V2701WorkCatalog,
        cfg: Config,
        ctx: Context,
        ticketsUsedSoFar: Int,
        stepsDoneSoFar: Int,
    ): StepAction {
        val sel = selectBest(catalog.offers, cfg, ctx)
        if (sel.ownerNeedCare) return StepAction.NeedCare(sel.reason)
        if (sel.offer == null) return StepAction.NoneAvailable(sel.reason)
        if (sel.isUncollectedTarget) return StepAction.PickUncollected(sel.offer, sel.reason)

        // 4 张委托全已集齐且仍可刷新 → 免费优先，其次刷新券（严格守预算和步数硬上限）
        val hardCap = cfg.maxStepsPerRound.coerceIn(1, HARD_MAX_REFRESH_STEPS)
        if (sel.allBoardCollected && stepsDoneSoFar < hardCap) {
            if (cfg.freeRefreshEnabled && catalog.freeRefreshLeft > 0) {
                return StepAction.RefreshFree("当前 4 张委托纪念卡已集齐，使用免费刷新换池")
            }
            if (!ctx.forceNoTicket && cfg.ticketRefreshEnabled &&
                ticketsUsedSoFar < cfg.maxTicketsPerRound.coerceAtLeast(0) &&
                catalog.refreshTicketCount > cfg.ticketReserve.coerceAtLeast(0).toLong()
            ) {
                return StepAction.RefreshTicket(
                    "当前 4 张委托纪念卡已集齐，使用刷新券换池（余 ${catalog.refreshTicketCount}，留底 ${cfg.ticketReserve}）",
                )
            }
        }
        return StepAction.RotateFastest(sel.offer, sel.reason)
    }

    /**
     * 在单个目标职业上执行「检板 → 必要时刷新换池 → 择优开单」完整会话：
     * - 任意刷新写包失败（Rejected / Unverified）立刻停刷并回退采用当前板面；
     * - 仅在 4 张委托全已集齐时才会触发刷新，绝不浪费免费次数或刷新券。
     */
    fun runCareerSession(
        initial: V2701WorkCatalog,
        cfg: Config,
        ctx: Context,
        refresh: (useTicket: Boolean) -> WorkOfferPolicy.RefreshOutcome,
        delayBeforeRefresh: () -> Unit = {},
    ): SessionResult {
        var cur = initial
        var freeUsed = 0
        var ticketUsed = 0
        var steps = 0

        while (true) {
            when (val act = decideStep(cur, cfg, ctx, ticketUsed, steps)) {
                is StepAction.PickUncollected -> return SessionResult(
                    finalCatalog = cur,
                    chosen = act.offer,
                    isUncollectedTarget = true,
                    action = act,
                    freeRefreshUsed = freeUsed,
                    ticketRefreshUsed = ticketUsed,
                    stepsDone = steps,
                )
                is StepAction.RotateFastest -> return SessionResult(
                    finalCatalog = cur,
                    chosen = act.offer,
                    isUncollectedTarget = false,
                    action = act,
                    freeRefreshUsed = freeUsed,
                    ticketRefreshUsed = ticketUsed,
                    stepsDone = steps,
                )
                is StepAction.NeedCare, is StepAction.NoneAvailable -> return SessionResult(
                    finalCatalog = cur,
                    chosen = null,
                    isUncollectedTarget = false,
                    action = act,
                    freeRefreshUsed = freeUsed,
                    ticketRefreshUsed = ticketUsed,
                    stepsDone = steps,
                )
                is StepAction.RefreshFree, is StepAction.RefreshTicket -> {
                    val useTicket = act is StepAction.RefreshTicket
                    delayBeforeRefresh()
                    when (val res = refresh(useTicket)) {
                        is WorkOfferPolicy.RefreshOutcome.Ok -> {
                            steps++
                            if (useTicket) ticketUsed++ else freeUsed++
                            cur = res.catalog
                        }
                        is WorkOfferPolicy.RefreshOutcome.Rejected -> {
                            val fallback = selectBest(cur.offers, cfg, ctx)
                            return SessionResult(
                                finalCatalog = cur,
                                chosen = fallback.offer,
                                isUncollectedTarget = fallback.isUncollectedTarget,
                                action = fallback.offer?.let {
                                    if (fallback.isUncollectedTarget) StepAction.PickUncollected(it, fallback.reason)
                                    else StepAction.RotateFastest(it, fallback.reason)
                                } ?: StepAction.NoneAvailable("刷新被拒(code=${res.code})且无可接委托"),
                                freeRefreshUsed = freeUsed,
                                ticketRefreshUsed = ticketUsed,
                                stepsDone = steps,
                                refreshFailed = true,
                                failureReason = "刷新被服务端拒绝(code=${res.code} ${res.message})".trim(),
                            )
                        }
                        is WorkOfferPolicy.RefreshOutcome.Unverified -> {
                            val fallback = selectBest(cur.offers, cfg, ctx)
                            return SessionResult(
                                finalCatalog = cur,
                                chosen = fallback.offer,
                                isUncollectedTarget = fallback.isUncollectedTarget,
                                action = fallback.offer?.let {
                                    if (fallback.isUncollectedTarget) StepAction.PickUncollected(it, fallback.reason)
                                    else StepAction.RotateFastest(it, fallback.reason)
                                } ?: StepAction.NoneAvailable("刷新结果未确认(${res.reason})且无可接委托"),
                                freeRefreshUsed = freeUsed,
                                ticketRefreshUsed = ticketUsed,
                                stepsDone = steps,
                                refreshFailed = true,
                                failureReason = "刷新结果未确认(${res.reason})",
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * 将 `0x9fc2_0` 职业目录关联到 `0x9fbf_0` 成长图鉴单册：
     * 1. 优先通过委托 `collect.jumpUrl` 里提取的精确 `album_id` 匹配（100% 解决「万象宗师↔小乞丐」「入梦旅人↔造梦师」别名差异）；
     * 2. 次选通过历史缓存的 `careerType -> albumId` 映射匹配；
     * 3. 兜底才按职业名模糊匹配。
     */
    fun matchAlbum(
        albumList: V2701AlbumList?,
        careerType: Long,
        careerName: String,
        catalog: V2701WorkCatalog? = null,
        knownAlbumIds: Map<Long, String> = emptyMap(),
    ): V2701AlbumSummary? {
        albumList ?: return null
        if (albumList.albums.isEmpty()) return null
        val fromCat = catalog?.albumId.orEmpty()
        if (fromCat.isNotEmpty()) {
            albumList.findById(fromCat)?.let { return it }
        }
        val known = knownAlbumIds[careerType].orEmpty()
        if (known.isNotEmpty()) {
            albumList.findById(known)?.let { return it }
        }
        return albumList.findByName(careerName)
    }

    /** 构造纪念卡完成后的目标模式（沿用开职业/冲榜同类规则）。 */
    fun resolveAfterDoneMode(afterDone: String, prevMode: String): String = when (afterDone) {
        "prev" -> AutoRunner.resolveAfterDoneMode(prevMode, "auto")
        "preset", "auto", "only", "custom", "mix", "work" -> afterDone
        else -> "notify"
    }
}

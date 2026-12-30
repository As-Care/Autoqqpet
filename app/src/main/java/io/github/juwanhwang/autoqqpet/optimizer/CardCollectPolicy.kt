package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumDetail
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumList
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSection
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSummary
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer

/**
 * v2701 成长纪念册（职业纪念卡 + 学习成长纪念册）收集决策状态机与快照模型（纯逻辑、零 Android / 网络依赖）。
 *
 * 规则基于 QQ 9.3.95 `pet_outdoor.apk`（`d7/a$i.smali` `z5/s2` `WorkEventCollect`、`o5/b` `AlbumSection`、`o5/a` `AlbumSummary`、`o5/f` `0x9fc0_0`）：
 * 1. **打工职业纪念卡（`tab=2`）**：每张委托是否还需要收集以 `offer.needsCardCollect`（`hasCards && !serverCollected && collectedCount < maxCount`）为唯一口径；
 * 2. **学习成长纪念册（`tab=1`）**：包含各学园/年级的**结课证书**（`cardType=1`，补修未结课课程拿结课证）与学园**毕业证书**（`o5/b.f6` `cardType=2`，可选在未毕业时继续修学分冲毕业）；
 * 3. **双轨全部（`both`）**：先清确定性的学习纪念册（结课/毕业证），学习集齐或金币触底时无缝转刷职业纪念卡（顺便赚回学费），双轨全齐才算集齐。
 */
object CardCollectPolicy {

    const val HARD_MAX_REFRESH_STEPS = 10

    enum class Track(val key: String, val label: String) {
        WORK("work", "打工职业"),
        STUDY("study", "学习学园"),
        BOTH("both", "全部"),
        ;

        val includesWork: Boolean get() = this == WORK || this == BOTH
        val includesStudy: Boolean get() = this == STUDY || this == BOTH

        companion object {
            fun of(raw: String?): Track = when (raw?.trim()?.lowercase()) {
                STUDY.key -> STUDY
                BOTH.key -> BOTH
                else -> WORK
            }
        }
    }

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
        /** 纪念册收集类型：`work` 打工职业 / `study` 学习学园 / `both` 全部双轨。 */
        val track: Track = Track.WORK,
        /** 学习纪念册目标学园（0 = 不指定自动巡检全部已解锁学园；1..4 = 初级/中级/高级/进修）。 */
        val targetSchoolStage: Int = 0,
        /** 学习纪念册属性过滤（`auto` 全部属性 / `力量` / `智力` / `魅力`）。 */
        val studyAttr: String = "auto",
        /** 学园年级课程全结课但尚未毕业时，是否继续修学分冲毕业证书与解锁下一年级/学园。 */
        val studyGraduateOn: Boolean = true,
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

    /** 聚合后的职业线（`<= 当前等级` 所有已解锁阶数）或全职业精确单卡进度。 */
    data class AggregatedCardProgress(
        /** 精确或推算的已收集单卡张数（`-1` 表示无图鉴数据）。 */
        val collected: Int,
        /** 精确或推算的单卡总数（`-1` 表示无图鉴数据）。 */
        val total: Int,
        /** 对应的卡组总数（如画师 4 阶 65 组 → 195 张卡；全职业可见 420 组 → 1260 张卡）。 */
        val totalGroups: Int = 0,
        /** 是否所有 `collectedCount > 0` 的子册均已由 `0x9fc0_0` 核实单卡明细。 */
        val exact: Boolean = false,
        /** 本次聚合命中的全部子册（按阶数升序）。 */
        val albums: List<V2701AlbumSummary> = emptyList(),
        /** 若从 `o5/b.f1` 分区名识别到具体大类职业名则记录在此。 */
        val sectionName: String = "",
        /** 命中的主图鉴 ID（最高可获取阶）。 */
        val primaryAlbumId: String = "",
    ) {
        /** 仅在有有效总数且已核实全部子册单卡（或零缺口）时判定集齐，绝不把「组数满但单卡仅 1/3」误判已齐。 */
        val isComplete: Boolean get() = total > 0 && exact && collected >= total
        val missingCount: Int get() = if (total > 0) (total - collected).coerceAtLeast(0) else 0
    }

    /** 单个学园的学习成长纪念册进度预览（`0x9fbf_0(tab=1)`，含结课证书统计与学园毕业证书状态）。 */
    data class StudySchoolProgress(
        val stage: Int,
        val schoolName: String,
        val collected: Int = 0,
        val total: Int = 0,
        val diplomaUnlocked: Boolean = false,
        val hasDiploma: Boolean = false,
        val unlocked: Boolean = false,
    ) {
        val isCoursesComplete: Boolean get() = total > 0 && collected >= total
        val isComplete: Boolean get() = isCoursesComplete && (!hasDiploma || diplomaUnlocked)
        val displayTitle: String
            get() = schoolName.ifBlank { JobCatalog.V2701Schools.nameOf(stage) }.ifBlank { "学园$stage" }
    }

    /** 全学园学习成长纪念册聚合汇总。 */
    data class StudyAlbumTotals(
        val collected: Int = -1,
        val total: Int = -1,
        val diplomasCollected: Int = 0,
        val diplomasTotal: Int = 0,
    ) {
        val isComplete: Boolean get() = total > 0 && collected >= total && diplomasCollected >= diplomasTotal
    }

    /** 纪念册实时进度快照（写入 `RunnerView.cardSnapshot` 并通过 `StatusSnapshot` 透传 UI）。 */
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
        /** `0x9fbf_0(tab=2)` 返回的全职业可见卡组总数（每组通常 3 张单卡，供辅助参考）。 */
        val totalGroups: Int = 0,
        // —— 学习成长纪念册扩展字段（默认值向后兼容旧构造与旧快照） ——
        val track: String = Track.WORK.key,
        val targetSchoolStage: Int = 0,
        val activeSchoolStage: Int = 0,
        val activeSchoolName: String = "",
        val activeGradeName: String = "",
        val studyAlbumCollected: Int = -1,
        val studyAlbumTotal: Int = -1,
        val studyTotalCollected: Int = -1,
        val studyTotalCards: Int = -1,
        val studyDiplomasCollected: Int = 0,
        val studyDiplomasTotal: Int = 0,
        val studyOffers: List<OfferCardBrief> = emptyList(),
        val studySchools: List<StudySchoolProgress> = emptyList(),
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
     * 将 `0x9fc2_0` 职业目录关联到 `0x9fbf_0` 成长图鉴单册（锚点册）：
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

    /**
     * 解析职业大类展示名（如 `妙笔丹青` → `画师`，`推理...` → `侦探`，`造梦师` → `梦境旅人`）：
     * 1. 若图鉴分区名 `sectionName` 是具体职业线名（排除通用桶名如「基础职业」），优先采用服务端下发的分区名；
     * 2. 对 `1..7` 标准职业线优先采用职业树列标题或 `CareerNode.majorCareerName(ct)`，不被子阶名覆盖；
     * 3. `careerType == 8`（小乞丐 / 万象宗师）：已达 L400 显示「万象宗师」，仅 L100 见习显示「小乞丐」；
     * 4. 其它未来职业回退职业树列标题或当前阶名。
     */
    fun resolveMajorCareerName(
        careerType: Long,
        sectionName: String = "",
        treeColumnName: String = "",
        tierName: String = "",
        careerLevel: Int = 0,
    ): String {
        val ct = careerType.toInt()
        if (V2701AlbumList.isSpecificCareerSection(sectionName)) return sectionName.trim()
        val cleanCol = treeColumnName.trim().takeIf { it.isNotEmpty() && it.none { ch -> ch == '?' || ch == '？' } }.orEmpty()
        if (ct in 1..7) {
            return cleanCol.ifEmpty { CareerNode.majorCareerName(ct) }
        }
        if (ct == CareerNode.MASTER_TYPE) {
            if (careerLevel >= CareerNode.MASTER_LEVEL || tierName.contains("宗师")) return CareerNode.majorCareerName(ct)
            if (tierName == "小乞丐" || careerLevel == CareerNode.LEVEL_APPRENTICE) return "小乞丐"
            return cleanCol.ifEmpty { CareerNode.majorCareerName(ct) }
        }
        return cleanCol.ifEmpty { tierName.trim().ifEmpty { CareerNode.majorCareerName(ct) } }
    }

    /**
     * 根据已拉取的 `0x9fc0_0` 详情自动判定 `0x9fbf_0` `o5/a.f7` 是卡组数（每组 3 张）还是单卡总数（倍率 1）。
     * QQ 9.3.95 实包中 `o5/a.f7` 为工作委托组数（每组 3 张卡，如 8/15/19/23 组 = 24/45/57/69 张），缺省倍率 3。
     */
    internal fun resolveCardsPerGroup(
        albumList: V2701AlbumList?,
        albumDetails: Map<String, V2701AlbumDetail>,
    ): Int {
        if (albumList?.tab == V2701Proto.COLLECTION_TAB_STUDY) {
            return V2701AlbumSummary.DEFAULT_STUDY_CARDS_PER_GROUP
        }
        if (albumList != null && albumDetails.isNotEmpty()) {
            for (alb in albumList.albums) {
                val d = albumDetails[alb.albumId] ?: continue
                if (alb.totalCount > 0 && d.totalCards > 0) {
                    if (d.totalCards == alb.totalCount) return 1
                    if (d.groupCount > 0 && alb.totalCount == d.groupCount) {
                        return ((d.totalCards + d.groupCount / 2) / d.groupCount).coerceAtLeast(1)
                    }
                }
            }
        }
        return V2701AlbumSummary.DEFAULT_CARDS_PER_GROUP
    }

    /**
     * 定位指定职业线**当前职业等级可获取（`<= 当前等级`）的全部阶数图鉴**：
     * - 例如画师 L400（妙笔丹青）可获得 `涂鸦小徒(100)` + `素描画手(200)` + `调色师(300)` + `妙笔丹青(400)` 全部 4 阶（65 组 = 195 张）；
     * - 画师 L100（涂鸦小徒）仅可获得 `涂鸦小徒(100)`（8 组 = 24 张），不计入未解锁的 200~400 阶。
     */
    fun matchCareerAlbums(
        albumList: V2701AlbumList?,
        careerType: Long,
        majorCareerName: String,
        careerLevel: Int = 0,
        catalog: V2701WorkCatalog? = null,
        knownAlbumIds: Map<Long, String> = emptyMap(),
        extraTierNames: Collection<String> = emptyList(),
    ): List<V2701AlbumSummary> {
        albumList ?: return emptyList()
        if (albumList.albums.isEmpty()) return emptyList()

        var anchor: V2701AlbumSummary? = null
        val fromCat = catalog?.albumId.orEmpty()
        if (fromCat.isNotEmpty()) anchor = albumList.findById(fromCat)
        if (anchor == null) {
            val known = knownAlbumIds[careerType].orEmpty()
            if (known.isNotEmpty()) anchor = albumList.findById(known)
        }

        var lineAlbums: List<V2701AlbumSummary> = emptyList()
        if (anchor != null) {
            val prefix = anchor.albumPrefix
            if (prefix.isNotEmpty()) {
                lineAlbums = albumList.findByPrefix(prefix)
            }
            if (lineAlbums.isEmpty() && V2701AlbumList.isSpecificCareerSection(anchor.sectionName)) {
                lineAlbums = albumList.findBySectionName(anchor.sectionName)
            }
            if (lineAlbums.isEmpty()) lineAlbums = listOf(anchor)
        } else {
            val bySec = albumList.findBySectionName(majorCareerName)
            if (bySec.isNotEmpty()) {
                lineAlbums = bySec
            } else {
                val probeNames = buildList {
                    catalog?.careerName?.takeIf { it.isNotBlank() }?.let(::add)
                    extraTierNames.filter { it.isNotBlank() }.forEach(::add)
                    if (majorCareerName.isNotBlank()) add(majorCareerName)
                }
                for (nm in probeNames) {
                    val hit = albumList.findByName(nm)
                    if (hit != null) {
                        anchor = hit
                        val prefix = hit.albumPrefix
                        lineAlbums = when {
                            prefix.isNotEmpty() -> albumList.findByPrefix(prefix)
                            V2701AlbumList.isSpecificCareerSection(hit.sectionName) -> albumList.findBySectionName(hit.sectionName)
                            else -> listOf(hit)
                        }
                        break
                    }
                }
            }
        }
        if (lineAlbums.isEmpty()) return emptyList()

        val sorted = lineAlbums.sortedBy { if (it.tierLevel > 0) it.tierLevel else Int.MAX_VALUE }
        val explicitLevel = maxOf(careerLevel, catalog?.careerLevel ?: 0)
        val unlockedMaxLevel = sorted.filter { it.unlocked && it.tierLevel > 0 }.maxOfOrNull { it.tierLevel } ?: 0
        val maxLevel = when {
            explicitLevel > 0 -> explicitLevel
            unlockedMaxLevel > 0 -> unlockedMaxLevel
            else -> anchor?.tierLevel ?: 0
        }
        val hasTierLevels = sorted.any { it.tierLevel > 0 }
        val filtered = when {
            maxLevel > 0 && hasTierLevels ->
                sorted.filter { (it.tierLevel in 1..maxLevel) || (it.tierLevel == 0 && it.unlocked) }
            sorted.any { it.unlocked } ->
                sorted.filter { it.unlocked }
            else -> sorted
        }
        return if (filtered.isNotEmpty()) filtered else listOfNotNull(anchor ?: sorted.firstOrNull())
    }

    /** 按单卡口径聚合一组图鉴子册（优先采用 `0x9fc0_0` 精确单卡数；0 收集子册零发包按 `组数 × cardsPerGroup` 计）。 */
    fun aggregateAlbums(
        albums: List<V2701AlbumSummary>,
        albumDetails: Map<String, V2701AlbumDetail> = emptyMap(),
        cardsPerGroup: Int = V2701AlbumSummary.DEFAULT_CARDS_PER_GROUP,
        sectionName: String = "",
        primaryAlbumId: String = "",
    ): AggregatedCardProgress {
        if (albums.isEmpty()) return AggregatedCardProgress(-1, -1)
        val cpg = cardsPerGroup.coerceAtLeast(1)
        var collected = 0
        var total = 0
        var totalGroups = 0
        var exact = true
        for (alb in albums) {
            val d = albumDetails[alb.albumId]
            if (d != null && d.hasCardBreakdown) {
                collected += d.collectedCards.coerceAtLeast(0)
                total += d.totalCards.coerceAtLeast(0)
                totalGroups += if (d.groupCount > 0) d.groupCount else alb.totalCount.coerceAtLeast(0)
            } else if (alb.collectedCount <= 0) {
                total += alb.totalCount.coerceAtLeast(0) * cpg
                totalGroups += alb.totalCount.coerceAtLeast(0)
            } else {
                collected += alb.collectedCount.coerceAtLeast(0)
                total += alb.totalCount.coerceAtLeast(0) * cpg
                totalGroups += alb.totalCount.coerceAtLeast(0)
                if (cpg > 1) exact = false
            }
        }
        return AggregatedCardProgress(
            collected = collected,
            total = total,
            totalGroups = totalGroups,
            exact = exact,
            albums = albums,
            sectionName = sectionName,
            primaryAlbumId = primaryAlbumId.ifBlank { albums.last().albumId },
        )
    }

    /** 聚合指定职业线（`<= 当前等级` 所有已解锁阶数）的精确单卡进度（如画师 L400 → `5/195`）。 */
    fun aggregateCareerProgress(
        albumList: V2701AlbumList?,
        careerType: Long,
        majorCareerName: String,
        careerLevel: Int = 0,
        catalog: V2701WorkCatalog? = null,
        knownAlbumIds: Map<Long, String> = emptyMap(),
        albumDetails: Map<String, V2701AlbumDetail> = emptyMap(),
        extraTierNames: Collection<String> = emptyList(),
    ): AggregatedCardProgress {
        val albums = matchCareerAlbums(
            albumList = albumList,
            careerType = careerType,
            majorCareerName = majorCareerName,
            careerLevel = careerLevel,
            catalog = catalog,
            knownAlbumIds = knownAlbumIds,
            extraTierNames = extraTierNames,
        )
        if (albums.isEmpty()) return AggregatedCardProgress(-1, -1)
        val cpg = resolveCardsPerGroup(albumList, albumDetails)
        val secName = albums.firstNotNullOfOrNull {
            it.sectionName.takeIf(V2701AlbumList::isSpecificCareerSection)
        }.orEmpty()
        val primaryId = catalog?.albumId?.takeIf { id -> albums.any { it.albumId == id } }
            ?: albums.last().albumId
        return aggregateAlbums(
            albums = albums,
            albumDetails = albumDetails,
            cardsPerGroup = cpg,
            sectionName = secName,
            primaryAlbumId = primaryId,
        )
    }

    /** 汇总 `0x9fbf_0(tab=2)` 返回的全职业单卡总计（结合 `0x9fc0_0` 单卡明细，0 收集册按组 × 3 折算）。 */
    fun aggregateAllCareers(
        albumList: V2701AlbumList?,
        albumDetails: Map<String, V2701AlbumDetail> = emptyMap(),
    ): AggregatedCardProgress {
        albumList ?: return AggregatedCardProgress(-1, -1)
        if (albumList.albums.isEmpty()) return AggregatedCardProgress(-1, -1)
        val cpg = resolveCardsPerGroup(albumList, albumDetails)
        return aggregateAlbums(
            albums = albumList.albums,
            albumDetails = albumDetails,
            cardsPerGroup = cpg,
        )
    }

    /**
     * 汇总 `0x9fbf_0(tab=1)` 学习成长纪念册各学园进度：
     * - 学习页签每门课对应 1 张结课证书（`cpg = 1`，绝不乘 3）；
     * - 同时汇总每个学园分区顶部 `o5/b.f6` 的毕业证书解锁状态。
     */
    fun aggregateStudySchools(
        albumList: V2701AlbumList?,
        albumDetails: Map<String, V2701AlbumDetail> = emptyMap(),
    ): List<StudySchoolProgress> {
        albumList ?: return emptyList()
        if (albumList.sections.isNotEmpty()) {
            return albumList.sections.mapIndexed { idx, sec ->
                val stage = sec.resolveSchoolStage(fallbackIndex = idx + 1)
                var col = 0
                var tot = 0
                for (alb in sec.albums) {
                    val d = albumDetails[alb.albumId]?.takeIf { it.hasCardBreakdown }
                    if (d != null) {
                        col += d.collectedCards.coerceAtLeast(0)
                        tot += d.totalCards.coerceAtLeast(0)
                    } else {
                        col += alb.collectedCount.coerceAtLeast(0)
                        tot += alb.totalCount.coerceAtLeast(0)
                    }
                }
                StudySchoolProgress(
                    stage = stage,
                    schoolName = sec.name.ifBlank { JobCatalog.V2701Schools.nameOf(stage) },
                    collected = col,
                    total = tot,
                    diplomaUnlocked = sec.diplomaUnlocked,
                    hasDiploma = sec.hasDiploma,
                    unlocked = sec.unlocked || col > 0,
                )
            }
        }
        if (albumList.albums.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<Pair<Int, String>, MutableList<V2701AlbumSummary>>()
        albumList.albums.forEach { alb ->
            grouped.getOrPut(alb.sectionId to alb.sectionName) { ArrayList() }.add(alb)
        }
        var idx = 0
        return grouped.entries.map { (key, list) ->
            idx++
            val stage = V2701AlbumSection.resolveSchoolStage(key.second, key.first, idx)
            var col = 0
            var tot = 0
            for (alb in list) {
                val d = albumDetails[alb.albumId]?.takeIf { it.hasCardBreakdown }
                if (d != null) {
                    col += d.collectedCards.coerceAtLeast(0)
                    tot += d.totalCards.coerceAtLeast(0)
                } else {
                    col += alb.collectedCount.coerceAtLeast(0)
                    tot += alb.totalCount.coerceAtLeast(0)
                }
            }
            StudySchoolProgress(
                stage = stage,
                schoolName = key.second.ifBlank { JobCatalog.V2701Schools.nameOf(stage) },
                collected = col,
                total = tot,
                diplomaUnlocked = false,
                hasDiploma = false,
                unlocked = list.any { it.unlocked } || col > 0,
            )
        }
    }

    /** 汇总全学园学习纪念册总结课证书数与毕业证书数。 */
    fun aggregateStudyAll(schools: List<StudySchoolProgress>): StudyAlbumTotals {
        if (schools.isEmpty()) return StudyAlbumTotals(-1, -1, 0, 0)
        return StudyAlbumTotals(
            collected = schools.sumOf { it.collected.coerceAtLeast(0) },
            total = schools.sumOf { it.total.coerceAtLeast(0) },
            diplomasCollected = schools.count { it.hasDiploma && it.diplomaUnlocked },
            diplomasTotal = schools.count { it.hasDiploma },
        )
    }

    /**
     * 学习纪念册「冲毕业证书 / 解锁下一年级」选课纯逻辑：
     * 当目标年级已无未结课课程但 `currentCredit < targetCredit` 且尚未毕业时，
     * 挑选本年级已解锁、学费在预算内、不跨 0 点且学分时薪最高的课程继续修学分冲毕业。
     */
    fun selectStudyGraduationCourse(
        offers: List<V2701StudyOffer>,
        stage: Int,
        grade: Int,
        schoolName: String = "",
        gradeName: String = "",
        attrFilter: String = "auto",
        goldAvailable: Int = -1,
        maxDurationSec: Long = 0L,
    ): StudyOfferPolicy.UnfinishedBonusSelection {
        val unlockedWithCredit = offers.filter { o ->
            o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁" && o.studyCredit > 0L
        }
        if (unlockedWithCredit.isEmpty()) {
            return StudyOfferPolicy.UnfinishedBonusSelection(reason = "当前年级无可获学分的已解锁课程")
        }
        val timeValid = if (maxDurationSec > 0L) {
            unlockedWithCredit.filter { it.durationSec in 1L..maxDurationSec }
        } else {
            unlockedWithCredit
        }
        if (timeValid.isEmpty()) {
            return StudyOfferPolicy.UnfinishedBonusSelection(reason = "距 00:00 剩余时间不足以完成冲毕业课程")
        }
        val affordable = if (goldAvailable >= 0) {
            timeValid.filter { it.goldCost <= goldAvailable.toLong() }
        } else {
            timeValid
        }
        if (affordable.isEmpty()) {
            return StudyOfferPolicy.UnfinishedBonusSelection(reason = "当前可用金币不足以支付冲毕业课程学费")
        }
        val ready = affordable.filter { it.canDo && !it.ownerNeedCare }
        if (ready.isEmpty()) {
            val careBlocked = affordable.filter { it.ownerNeedCare }
            if (careBlocked.isNotEmpty()) {
                val needStamina = careBlocked.filter { it.staminaCost > 0L }.minOfOrNull { it.staminaCost.toInt() } ?: 0
                val needClean = careBlocked.filter { it.cleanCost > 0L }.minOfOrNull { it.cleanCost.toInt() } ?: 0
                return StudyOfferPolicy.UnfinishedBonusSelection(
                    ownerNeedCare = true,
                    needStamina = needStamina,
                    needClean = needClean,
                    reason = "冲毕业课程需先补给体力/清洁",
                )
            }
            return StudyOfferPolicy.UnfinishedBonusSelection(reason = "当前无可直接开课的冲毕业课程")
        }
        val cleanAttr = attrFilter.trim().takeIf { it.isNotEmpty() && !it.equals("auto", ignoreCase = true) }.orEmpty()
        val pool = if (cleanAttr.isNotEmpty()) {
            ready.filter { StudyOfferPolicy.matchesAttr(it, cleanAttr) }.ifEmpty { ready }
        } else {
            ready
        }
        val best = pool.maxWith(
            compareBy<V2701StudyOffer> { kotlin.math.round(StudyOfferPolicy.creditPerHour(it) * 10.0) }
                .thenBy { it.studyCredit }
                .thenBy { if (it.hasCompletionBonusRemaining) 1 else 0 }
                .thenBy { -it.goldCost }
                .thenBy { -it.durationSec }
                .thenBy { it.eventId },
        )
        return StudyOfferPolicy.UnfinishedBonusSelection(
            target = StudyOfferPolicy.ScopedStudyOffer(
                stage = stage,
                grade = grade,
                schoolName = schoolName,
                gradeName = gradeName,
                offer = best,
            ),
            reason = "修学分冲毕业（+${best.studyCredit}学分 · ${best.durationMin}分）",
        )
    }

    /** 构造纪念册完成后的目标模式（沿用开职业/冲榜同类规则）。 */
    fun resolveAfterDoneMode(afterDone: String, prevMode: String): String = when (afterDone) {
        "prev" -> AutoRunner.resolveAfterDoneMode(prevMode, "auto")
        "preset", "auto", "only", "custom", "mix", "work" -> afterDone
        else -> "notify"
    }
}

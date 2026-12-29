package io.github.juwanhwang.autoqqpet.optimizer

/**
 * 大小号联动纯逻辑策略引擎（零 Android 依赖，100% 可单测）：
 *  1. 自指防呆（目标大号 == 当前账号自动熔断）；
 *  2. PK 三态调度（Phase 1 每天雇大号当保镖 PK → Phase 2 普通收益 PK → Phase 3 每天输 N 次给大号，含防死锁阈值自动下调与连赢/尝试上限熔断）；
 *  3. PK 保镖（0x985d_0 source=7 f7/f15/f17/f22 + 业务拒码 135030..135099）可用性与拒码分类；
 *  4. 强约束雇佣大号打工（2m→3m→5m 阶梯退避、冲榜自动挂起、等待/先做其他任务分流）；
 *  5. 大号侧被信任联动伙伴雇佣时的召回策略覆盖（best_split 71% / none / follow）。
 */
object AccountLinkPolicy {

    const val ROLE_AUTO = ""
    const val ROLE_MAIN = "main"
    const val ROLE_ALT = "alt"

    const val WAIT_POLICY_WAIT = "wait"
    const val WAIT_POLICY_OTHER_TASK = "other_task"

    const val LOSE_TIMING_AFTER_REWARD = "after_reward"
    const val LOSE_TIMING_ANYTIME = "anytime"

    const val PARTNER_RECALL_BEST_SPLIT = "best_split"
    const val PARTNER_RECALL_NONE = "none"
    const val PARTNER_RECALL_FOLLOW = "follow"

    // DailyStore 每日计数器键（存 counts，按 autoqqpet_daily_<selfUin> 分身/分号隔离，零点自动清零）
    const val KEY_PK_HIRE_DONE = "link_pk_hire_done"
    const val KEY_PK_HIRE_CONTRACTS = "link_pk_hire_contracts"
    const val KEY_PK_GUARD_NEED_CANCEL = "link_pk_guard_need_cancel"
    const val KEY_PK_HIRE_ATTEMPTS = "link_pk_hire_attempts"
    const val KEY_PK_HIRE_CAPPED = "link_pk_hire_capped"
    const val KEY_PK_LOSE_LOSSES = "link_pk_lose_losses"
    const val KEY_PK_LOSE_ATTEMPTS = "link_pk_lose_attempts"
    const val KEY_PK_LOSE_WIN_STREAK = "link_pk_lose_win_streak"
    const val KEY_PK_LOSE_CAPPED = "link_pk_lose_capped"
    const val KEY_WORK_HIRE_DONE = "link_work_hire_done"
    const val KEY_WORK_MAIN_CAPPED = "link_work_main_capped"
    const val KEY_WORK_MAIN_CAPPED_UIN = "link_work_main_capped_uin"

    /** 真机 pet_pk.apk 实证：0x975e_1 / 0x9ab2_1 / 0x985d_0 的业务拒码区间。 */
    val PK_GUARD_BUSINESS_CODE_RANGE: IntRange = 135030..135099

    const val WIN_STREAK_CIRCUIT_BREAKER = 3
    const val PK_MIN_STAMINA = 15
    const val PK_MIN_CLEAN = 15
    const val PK_HIRE_THROTTLE_MIN_MS = 60_000L
    const val PK_HIRE_THROTTLE_MAX_MS = 180_000L
    /** 刷佣金模式最后一次雇佣同合约免费连打（凑满 10 场）的紧凑场间节流，缩短大号占坑时长。 */
    const val PK_REUSE_THROTTLE_MIN_MS = 25_000L
    const val PK_REUSE_THROTTLE_MAX_MS = 45_000L
    /** 小号金币暂不足付保镖新雇费时的复查退避（等打工攒够金币再继续雇）。 */
    const val PK_GOLD_RETRY_MS = 5 * 60_000L
    /** 若小号整天缺金币雇不起，晚上 22:30 起自动放行送败 3 场，确保大号每日 3 胜绝不落空。 */
    const val PK_LATE_EVENING_LOSE_HOUR = 22
    const val PK_LATE_EVENING_LOSE_MINUTE = 30
    const val PK_LOSE_THROTTLE_MIN_MS = 45_000L
    const val PK_LOSE_THROTTLE_MAX_MS = 120_000L
    const val PK_GUARD_BUSY_BACKOFF_MS = 5 * 60_000L
    const val WORK_CAP_RETRY_MS = 30 * 60_000L
    const val WORK_NET_RETRY_MS = 60_000L

    fun normalizeRole(raw: String?): String = when (raw?.trim()?.lowercase()) {
        ROLE_MAIN -> ROLE_MAIN
        ROLE_ALT -> ROLE_ALT
        else -> ROLE_AUTO
    }

    /**
     * 界面展示角色解析：
     *  - 显式选过 `main` / `alt` 时直接采用；
     *  - 留空（旧版本升级的存量配置）时：已设目标大号归为 `alt`，否则已设信任小号归为 `main`，均为空则返回 `""`（待用户点选）。
     */
    fun resolveUiRole(role: String?, mainUin: String?, partnerUinsCsv: String?): String {
        val explicit = normalizeRole(role)
        if (explicit.isNotEmpty()) return explicit
        if (normalizeUin(mainUin).isNotEmpty()) return ROLE_ALT
        if (parseUinCsv(partnerUinsCsv).isNotEmpty()) return ROLE_MAIN
        return ROLE_AUTO
    }

    fun normalizeUin(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() && it != "0" && it.all(Char::isDigit) }.orEmpty()

    fun parseUinCsv(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',', '，', ';', '；', ' ', '\n', '\t')
            .mapNotNull { normalizeUin(it).takeIf { u -> u.isNotEmpty() } }
            .toCollection(LinkedHashSet())
    }

    data class Config(
        val enabled: Boolean = false,
        val role: String = ROLE_AUTO,
        val mainUin: String = "",
        val mainName: String = "",
        val pkHireOn: Boolean = true,
        val pkHireTarget: Int = 5,
        /** 刷佣金模式：前 N-1 次打完 1 场立刻 0x9bb3_0 取消雇佣重雇；关闭时 100% 沿用旧复用逻辑。 */
        val pkCycleRehireOn: Boolean = false,
        /** 刷佣金模式子开关：第 N 次付费雇佣后免费复用打满今日 10 场收益 PK 再取消雇佣并送败。 */
        val pkFillTenOn: Boolean = true,
        val workHireOn: Boolean = true,
        val workWaitPolicy: String = WAIT_POLICY_WAIT,
        /** 大号今日达被雇时间/次数上限后，当天是否放行小号按原计划正常打工（次日零点自动恢复强约束）。 */
        val workCapFallback: Boolean = true,
        val pkLoseOn: Boolean = true,
        val pkLoseTarget: Int = 3,
        val pkLoseTiming: String = LOSE_TIMING_AFTER_REWARD,
        val partnerUinsCsv: String = "",
        val partnerRecallMode: String = PARTNER_RECALL_BEST_SPLIT,
    ) {
        val normalizedRole: String get() = normalizeRole(role)
        val isMainRole: Boolean get() = normalizedRole == ROLE_MAIN
        val isAltRole: Boolean get() = normalizedRole == ROLE_ALT
        val cleanMainUin: String get() = normalizeUin(mainUin)
        val displayMainName: String get() = mainName.trim().ifEmpty { cleanMainUin }

        fun partnerUinSet(): Set<String> = parseUinCsv(partnerUinsCsv)

        /** 信任联动伙伴全集：大号侧仅认 `link_partner_uins`，小号侧仅自动纳入目标大号防误拉黑/误秒召回，旧未指定角色保持并集兼容（自动排除自身 UIN）。 */
        fun trustedPartnerUins(selfUin: String? = null): Set<String> {
            val self = normalizeUin(selfUin)
            val out = LinkedHashSet<String>()
            if (!isAltRole) out.addAll(partnerUinSet())
            if (!isMainRole && cleanMainUin.isNotEmpty()) out.add(cleanMainUin)
            if (self.isNotEmpty()) out.remove(self)
            return out
        }

        /** 自指防呆：非大号模式下开启联动且目标大号填成了自己当前 QQ。 */
        fun isSelfReferencing(selfUin: String?): Boolean {
            if (isMainRole) return false
            val self = normalizeUin(selfUin)
            return enabled && cleanMainUin.isNotEmpty() && self.isNotEmpty() && cleanMainUin == self
        }

        /** 已开启联动、非大号模式、配置了有效目标大号且未自指。 */
        fun hasValidMain(selfUin: String?): Boolean =
            enabled && !isMainRole && cleanMainUin.isNotEmpty() && !isSelfReferencing(selfUin)

        /** 强约束雇大号打工是否生效（冲榜模式自动挂起防卡死）。 */
        fun effectiveWorkHireOn(rankMode: Boolean, selfUin: String?): Boolean =
            !rankMode && hasValidMain(selfUin) && workHireOn

        /** 雇大号 PK 是否生效（独立于普通 pk_on）。 */
        fun effectivePkHireOn(selfUin: String?): Boolean =
            hasValidMain(selfUin) && pkHireOn && pkHireTarget > 0

        /** 送败给大号 PK 是否生效（独立于普通 pk_on）。 */
        fun effectivePkLoseOn(selfUin: String?): Boolean =
            hasValidMain(selfUin) && pkLoseOn && pkLoseTarget > 0

        /** 绝不允许被自动拉黑的联动 QQ 集合（保护目标大号及全部信任联动小号）。 */
        fun protectedPkUins(selfUin: String? = null): Set<String> =
            if (!enabled) emptySet() else trustedPartnerUins(selfUin)
    }

    data class DailyCounters(
        val pkTotalToday: Int = 0,
        val pkHireDone: Int = 0,
        /** 今日已完成的付费新雇大号 PK 合约次数（刷佣金模式专用）。 */
        val pkHireContracts: Int = 0,
        /** 当前大号 PK 保镖合约待取消（上次取消失败或末次满 10 场后尚未取消）。 */
        val pkGuardNeedCancel: Boolean = false,
        val pkHireAttempts: Int = 0,
        val pkHireCapped: Boolean = false,
        val pkLoseLosses: Int = 0,
        val pkLoseAttempts: Int = 0,
        val pkLoseWinStreak: Int = 0,
        val pkLoseCapped: Boolean = false,
        val workHireDone: Int = 0,
        val workMainCapped: Boolean = false,
        val pkRewardCapObserved: Boolean = false,
    )

    sealed interface PkAction {
        data class SelfRefBlocked(val mainUin: String) : PkAction
        data class CancelMainPkGuard(val mainUin: String, val reason: String) : PkAction
        data class HireMainPk(
            val mainUin: String,
            val remaining: Int,
            val cancelAfterMatch: Boolean = false,
            val requireFreshContract: Boolean = false,
            val reuseFinalContract: Boolean = false,
        ) : PkAction
        data class LoseToMainPk(val mainUin: String, val remainingLosses: Int) : PkAction
        /** Phase 1 雇大号 PK 仍在进行中且收益名额紧张，暂不让普通随机 PK 抢占当日 10 次收益名额。 */
        data class DeferNormalPk(val waitMs: Long, val reason: String) : PkAction
        data class CircuitBroken(val reason: String) : PkAction
        data class Wait(val waitMs: Long, val reason: String) : PkAction
        data class None(val reason: String) : PkAction
    }

    /**
     * 送败触发前的收益 PK 门槛（含防死锁自动下调）：
     *  - `anytime` → 0（雇大号 PK 完成后即可送败）；
     *  - `after_reward`：
     *    - 若普通 PK 开启且上限不限(<0)或 ≥10 → 严格等满 10 次收益 PK；
     *    - 否则自动下调为 `max(有效雇大号目标, 普通 PK 上限).coerceAtMost(10)`，
     *      例如小号关了普通 PK、只开了 5 次雇大号 PK，则打完 5 次立刻送 3 败，绝不死锁等待永远到不了的 10 次。
     */
    fun pkLoseRewardThreshold(
        config: Config,
        normalPkOn: Boolean,
        normalPkMax: Int,
        pkHireCapped: Boolean = false,
    ): Int {
        if (config.pkLoseTiming == LOSE_TIMING_ANYTIME) return 0
        if (config.pkHireOn && config.pkCycleRehireOn && config.pkFillTenOn && !pkHireCapped) return 10
        if (normalPkOn && (normalPkMax < 0 || normalPkMax >= 10)) return 10
        val fromHire = if (config.pkHireOn && !pkHireCapped) config.pkHireTarget.coerceAtLeast(0) else 0
        val fromNormal = if (normalPkOn && normalPkMax > 0) normalPkMax else 0
        return maxOf(fromHire, fromNormal).coerceAtMost(10)
    }

    /** 每日送败总尝试次数上限（防误赢或异常结局无限循环）。 */
    fun maxLoseAttempts(target: Int): Int = maxOf(target.coerceAtLeast(1) * 2 + 2, 8)

    /** 送败防误赢死循环熔断检查：连赢 ≥3 场或总尝试达上限则当日止步。 */
    fun loseCircuitBrokenReason(target: Int, counters: DailyCounters): String? {
        if (counters.pkLoseWinStreak >= WIN_STREAK_CIRCUIT_BREAKER) {
            return "小号连续 ${counters.pkLoseWinStreak} 次意外打赢大号，已触发今日送败熔断，请检查是否配错大号 QQ 或小号战力高于大号。"
        }
        val cap = maxLoseAttempts(target)
        if (counters.pkLoseAttempts >= cap) {
            return "今日向大号送败已尝试 ${counters.pkLoseAttempts}/$cap 次（确认输掉 ${counters.pkLoseLosses}/$target 次），触发安全熔断，今日停止送败。"
        }
        return null
    }

    /** 体力/清洁前置检查（<15 时暂停 PK 等照顾）。null 表示未知（不阻断）。 */
    fun hasEnoughCareForPk(stamina: Int?, clean: Int?): Boolean =
        (stamina == null || stamina >= PK_MIN_STAMINA) && (clean == null || clean >= PK_MIN_CLEAN)

    /**
     * 联动 PK 三态核心调度决策（纯函数）：
     *  - Phase 1（最高优先）：雇大号 PK（独立于 pk_on，优先于普通 PK 和送败 PK）；
     *  - Phase 2（交由外部普通 PK）：当 Phase 1 已完成/达上限，或尚余足够收益额度时放行；
     *  - Phase 3：送败 PK 给大号（达到防死锁阈值或 `anytime` 且 Phase 1 已结束时执行）。
     */
    fun decidePkAction(
        config: Config,
        selfUin: String?,
        counters: DailyCounters,
        normalPkOn: Boolean,
        normalPkMax: Int,
        stamina: Int? = null,
        clean: Int? = null,
        nowMs: Long = 0L,
        pkHireBackoffUntilMs: Long = 0L,
        lastPkHireAtMs: Long = 0L,
        lastPkLoseAtMs: Long = 0L,
        pkHireThrottleMs: Long = PK_HIRE_THROTTLE_MIN_MS,
        pkLoseThrottleMs: Long = PK_LOSE_THROTTLE_MIN_MS,
        pkGoldBackoffUntilMs: Long = 0L,
        localHour: Int = 12,
        localMinute: Int = 0,
    ): PkAction {
        if (!config.enabled) return PkAction.None("联动未开启")
        if (config.isSelfReferencing(selfUin)) return PkAction.SelfRefBlocked(config.cleanMainUin)
        if (!config.hasValidMain(selfUin)) return PkAction.None("未配置有效目标大号")

        val mainUin = config.cleanMainUin
        val lateEveningForLose = localHour > PK_LATE_EVENING_LOSE_HOUR ||
            (localHour == PK_LATE_EVENING_LOSE_HOUR && localMinute >= PK_LATE_EVENING_LOSE_MINUTE)

        // —— 刷佣金模式（每次打完自动解雇重雇 + 可选末次打满 10 场收益 PK）——
        if (config.effectivePkHireOn(selfUin) && config.pkCycleRehireOn) {
            val targetContracts = config.pkHireTarget.coerceAtLeast(1)
            val contractsDone = counters.pkHireContracts
            val needMoreContracts = !counters.pkHireCapped && contractsDone < targetContracts
            val inFinalReusePhase = !counters.pkHireCapped &&
                contractsDone >= targetContracts &&
                config.pkFillTenOn &&
                !counters.pkRewardCapObserved &&
                counters.pkTotalToday < 10

            // 0. 任何情况下只要有残留待取消合约且不在“末次免费连打 10 场”阶段，立刻先 0x9bb3_0 解雇释放大号
            if (counters.pkGuardNeedCancel && !inFinalReusePhase) {
                return PkAction.CancelMainPkGuard(mainUin, "取消大号 PK 保镖雇佣以释放槽位/准备下一轮重雇")
            }

            // 1A. 第 1 ~ N 次付费新雇
            if (needMoreContracts) {
                // 小号金币暂不足：白天按做法 A 暂缓等待打工攒够 350（绝不让普通 PK 抢掉 10 场名额）；
                // 若选了“随时送败”或已到晚间 22:30 仍缺金币，则放行进入阶段 3 确保大号 3 胜不落空。
                if (pkGoldBackoffUntilMs > nowMs) {
                    val allowLoseWhileBroke = config.effectivePkLoseOn(selfUin) &&
                        !counters.pkLoseCapped &&
                        counters.pkLoseLosses < config.pkLoseTarget &&
                        (config.pkLoseTiming == LOSE_TIMING_ANYTIME || lateEveningForLose)
                    if (!allowLoseWhileBroke) {
                        return PkAction.DeferNormalPk(
                            (pkGoldBackoffUntilMs - nowMs).coerceAtLeast(1_000L),
                            "小号金币暂不足雇大号保镖，暂缓 PK 等打工攒够金币再继续",
                        )
                    }
                    // 落入下方 Phase 3 兜底送败（同时标记 skipRewardGateForLateBroke）
                } else {
                    if (!hasEnoughCareForPk(stamina, clean)) {
                        return PkAction.DeferNormalPk(60_000L, "体力或清洁低于 $PK_MIN_STAMINA，等待照顾后继续雇大号 PK")
                    }
                    if (pkHireBackoffUntilMs > nowMs) {
                        return PkAction.DeferNormalPk(pkHireBackoffUntilMs - nowMs, "大号保镖暂忙退避中，保留收益 PK 额度")
                    }
                    val sinceLast = if (lastPkHireAtMs > 0L) nowMs - lastPkHireAtMs else Long.MAX_VALUE
                    if (sinceLast in 0L until pkHireThrottleMs) {
                        return PkAction.DeferNormalPk(pkHireThrottleMs - sinceLast, "雇大号 PK 场间节流中")
                    }
                    val nextContractIdx = contractsDone + 1
                    val isLastContract = nextContractIdx >= targetContracts
                    val keepForFillTen = isLastContract && config.pkFillTenOn &&
                        !counters.pkRewardCapObserved && (counters.pkTotalToday + 1) < 10
                    return PkAction.HireMainPk(
                        mainUin = mainUin,
                        remaining = (targetContracts - contractsDone).coerceAtLeast(1),
                        cancelAfterMatch = !keepForFillTen,
                        requireFreshContract = true,
                        reuseFinalContract = false,
                    )
                }
            }

            // 1B. 第 N 次付费雇佣完成后的同合约免费连打（默认第 5 次凑满今日 10 场收益 PK，第 10 场结束立刻解雇）
            if (inFinalReusePhase) {
                if (!hasEnoughCareForPk(stamina, clean)) {
                    return PkAction.DeferNormalPk(60_000L, "体力或清洁低于 $PK_MIN_STAMINA，等待照顾后继续复用大号打满 10 场")
                }
                if (pkHireBackoffUntilMs > nowMs) {
                    return PkAction.DeferNormalPk(pkHireBackoffUntilMs - nowMs, "大号保镖暂忙退避中，等待继续打满 10 场")
                }
                val sinceLast = if (lastPkHireAtMs > 0L) nowMs - lastPkHireAtMs else Long.MAX_VALUE
                if (sinceLast in 0L until pkHireThrottleMs) {
                    return PkAction.DeferNormalPk(pkHireThrottleMs - sinceLast, "末次雇佣免费连打场间节流中")
                }
                val isFinalRewardMatch = (counters.pkTotalToday + 1) >= 10
                return PkAction.HireMainPk(
                    mainUin = mainUin,
                    remaining = (10 - counters.pkTotalToday).coerceAtLeast(1),
                    cancelAfterMatch = isFinalRewardMatch,
                    requireFreshContract = false,
                    reuseFinalContract = true,
                )
            }
        } else {
            // —— 原有常规模式（关闭刷佣金开关时 100% 沿用既有行为）——
            val hirePending = config.effectivePkHireOn(selfUin) &&
                !counters.pkHireCapped &&
                counters.pkHireDone < config.pkHireTarget

            if (hirePending) {
                val remaining = (config.pkHireTarget - counters.pkHireDone).coerceAtLeast(1)
                if (!hasEnoughCareForPk(stamina, clean)) {
                    return PkAction.DeferNormalPk(60_000L, "体力或清洁低于 $PK_MIN_STAMINA，等待照顾后继续雇大号 PK")
                }
                if (pkHireBackoffUntilMs > nowMs) {
                    val waitMs = pkHireBackoffUntilMs - nowMs
                    return if (counters.pkTotalToday + remaining >= 10) {
                        PkAction.DeferNormalPk(waitMs, "大号保镖暂忙退避中，保留收益 PK 额度")
                    } else {
                        PkAction.Wait(waitMs, "大号保镖暂忙，等待退避结束")
                    }
                }
                val sinceLast = if (lastPkHireAtMs > 0L) nowMs - lastPkHireAtMs else Long.MAX_VALUE
                if (sinceLast in 0L until pkHireThrottleMs) {
                    val waitMs = pkHireThrottleMs - sinceLast
                    return PkAction.DeferNormalPk(waitMs, "雇大号 PK 场间节流中")
                }
                return PkAction.HireMainPk(mainUin, remaining)
            }
        }

        // Phase 3：每天输 N 次 PK 给大号
        val loseEnabled = config.effectivePkLoseOn(selfUin) && !counters.pkLoseCapped
        if (loseEnabled && counters.pkLoseLosses < config.pkLoseTarget) {
            loseCircuitBrokenReason(config.pkLoseTarget, counters)?.let {
                return PkAction.CircuitBroken(it)
            }
            val lateBrokeBypass = config.pkCycleRehireOn && pkGoldBackoffUntilMs > nowMs &&
                (config.pkLoseTiming == LOSE_TIMING_ANYTIME || lateEveningForLose)
            val threshold = pkLoseRewardThreshold(config, normalPkOn, normalPkMax, counters.pkHireCapped)
            val rewardReady = lateBrokeBypass || counters.pkRewardCapObserved || counters.pkTotalToday >= threshold
            if (!rewardReady) {
                return PkAction.None("等待收益 PK 达到阈值（${counters.pkTotalToday}/$threshold）后再送败")
            }
            if (!hasEnoughCareForPk(stamina, clean)) {
                return PkAction.Wait(60_000L, "体力或清洁低于 $PK_MIN_STAMINA，等待照顾后再送败")
            }
            val sinceLast = if (lastPkLoseAtMs > 0L) nowMs - lastPkLoseAtMs else Long.MAX_VALUE
            if (sinceLast in 0L until pkLoseThrottleMs) {
                return PkAction.Wait(pkLoseThrottleMs - sinceLast, "送败 PK 场间节流中")
            }
            return PkAction.LoseToMainPk(mainUin, config.pkLoseTarget - counters.pkLoseLosses)
        }

        return PkAction.None("今日联动 PK 已全部完成或未开启")
    }

    // ———— PK 保镖（0x985d_0 source=7 + 业务拒码 135030..135099）————

    sealed interface PkGuardAvailability {
        data class Available(val hireGold: Long, val alreadyContracted: Boolean) : PkGuardAvailability
        data class Busy(val reason: String) : PkGuardAvailability
        data class CappedToday(val reason: String) : PkGuardAvailability
        data class InsufficientGold(val needGold: Long, val haveGold: Int) : PkGuardAvailability
    }

    /**
     * 解析 `0x985d_0(source=7)` 返回的指定大号保镖状态（严格对齐真机 pet_pk.apk 实证）：
     *  - `f17(pkGuardLeftTs) > 0` 且 `f22(pkGuardHirerUin) == selfUin` → 本号已建约，免费复用；
     *  - `f17 > 0` 且非本号 → 正被他人聘用中，不可雇（Busy）；
     *  - `f7(statusDesc)` 非空 → 服务端直接禁止雇佣（含上限关键词判 CappedToday，否则 Busy）；
     *  - 首次建约且 `f15(pkGuardHireGold) > currentGold` → InsufficientGold。
     */
    fun evaluatePkGuardAvailability(
        statusDesc: String,
        pkGuardHireGold: Long,
        pkGuardLeftTs: Long,
        pkGuardHirerUin: String,
        selfUin: String?,
        currentGold: Int = Int.MAX_VALUE,
    ): PkGuardAvailability {
        val self = normalizeUin(selfUin)
        val hirer = normalizeUin(pkGuardHirerUin)
        if (pkGuardLeftTs > 0L) {
            if (self.isNotEmpty() && hirer == self) {
                return PkGuardAvailability.Available(hireGold = 0L, alreadyContracted = true)
            }
            val mins = ((pkGuardLeftTs + 59L) / 60L).coerceAtLeast(1L)
            return PkGuardAvailability.Busy("大号正被他人聘为保镖（剩余约 ${mins} 分钟）")
        }
        val desc = statusDesc.trim()
        if (desc.isNotEmpty()) {
            val capped = listOf("上限", "已满", "禁止", "无法继续", "次数", "明天", "明日").any { desc.contains(it) }
            return if (capped) PkGuardAvailability.CappedToday(desc) else PkGuardAvailability.Busy(desc)
        }
        val fee = pkGuardHireGold.coerceAtLeast(0L)
        if (fee > 0L && currentGold < fee) {
            return PkGuardAvailability.InsufficientGold(fee, currentGold)
        }
        return PkGuardAvailability.Available(hireGold = fee, alreadyContracted = false)
    }

    enum class PkGuardRejectAction { CAPPED_TODAY, BUSY_RETRY, INSUFFICIENT_GOLD }

    /**
     * 分类 `0x975e_1(6900)` 带 `f5` 保镖发起 PK 时的业务拒码（对齐 #17 实证 `135030..135099`）：
     *  - 金币不足 → `INSUFFICIENT_GOLD`；
     *  - 忙/进行中/已被他人聘用（不含上限）→ `BUSY_RETRY`（5m 退避）；
     *  - 命中 `135030..135099` 或上限/不可雇文案 → `CAPPED_TODAY`（记入当日不可用避免死循环）。
     */
    fun classifyPkGuardReject(code: Int, message: String): PkGuardRejectAction {
        val m = message.trim()
        return when {
            m.contains("金币") && listOf("不足", "不够").any { m.contains(it) } -> PkGuardRejectAction.INSUFFICIENT_GOLD
            listOf("上限", "已满", "次数", "明日", "明天", "不可雇", "无法继续", "禁止").any { m.contains(it) } -> PkGuardRejectAction.CAPPED_TODAY
            listOf("忙", "进行中", "稍后", "打工", "外出", "已被").any { m.contains(it) } -> PkGuardRejectAction.BUSY_RETRY
            code in PK_GUARD_BUSINESS_CODE_RANGE -> PkGuardRejectAction.CAPPED_TODAY
            else -> PkGuardRejectAction.BUSY_RETRY
        }
    }

    // ———— 强约束雇大号打工退避与拒码分类 ————

    /** 大号忙时的阶梯退避曲线：2m → 3m → 5m（封顶 5m）。 */
    fun workBusyBackoffMs(streak: Int): Long = when (streak.coerceAtLeast(1)) {
        1 -> 2 * 60_000L
        2 -> 3 * 60_000L
        else -> 5 * 60_000L
    }

    /** 判断打工雇佣拒单是否表示大号今日被雇（次数或时长）已达上限。 */
    fun isWorkMainCappedReject(message: String): Boolean {
        val m = message.trim()
        if (m.isEmpty()) return false
        val direct = listOf(
            "无法继续被雇", "不能再被雇", "被雇佣上限", "被雇上限",
            "被雇时间", "被雇时长", "雇佣次数已达上限", "雇佣时间已达上限", "雇佣时长已达上限",
            "上限", "已满", "明日", "明天",
        )
        return direct.any { m.contains(it) }
    }

    /**
     * 判断指定目标大号今天是否已被确认达到被雇打工上限：
     *  - 若记录了具体已达上限的大号 UIN（`cappedMainUin` 非空），仅当与当前 `mainUin` 一致时视为上限（盘中改换目标大号不串判）；
     *  - 否则兼容旧版纯计数标记 `legacyCappedFlag`。
     */
    fun isMainCappedToday(mainUin: String, cappedMainUin: String?, legacyCappedFlag: Boolean): Boolean {
        val target = normalizeUin(mainUin)
        if (target.isEmpty()) return false
        val capped = normalizeUin(cappedMainUin)
        return if (capped.isNotEmpty()) capped == target else legacyCappedFlag
    }

    /** 大号今日已达被雇上限且开启「大号达上限后按原计划跑」时，返回 true 表示今日放行小号按原计划打工。 */
    fun shouldFallbackWorkOnMainCap(
        config: Config,
        selfUin: String?,
        rankMode: Boolean,
        cappedMainUin: String?,
        legacyCappedFlag: Boolean,
    ): Boolean = config.effectiveWorkHireOn(rankMode, selfUin) &&
        config.workCapFallback &&
        isMainCappedToday(config.cleanMainUin, cappedMainUin, legacyCappedFlag)

    // ———— 大号侧/互雇被雇召回策略 ————

    data class EffectiveRecall(
        val enabled: Boolean,
        val mode: String,
        val isPartner: Boolean,
        val matchedPartnerUin: String = "",
    )

    /**
     * 解析当前被雇打工应当执行的召回策略：
     *  - 雇主 UIN 命中 `link_partner_uins ∪ {link_main_uin}`（且联动开启）时，按 `link_partner_recall_mode` 覆写：
     *    - `best_split`：进度到 71% 再召回（防止大号开 immediate 秒召回毁掉小号 4h 打工）；
     *    - `none`：不召回也不提醒，让联动伙伴完整做完；
     *    - `follow`：跟随全局召回设置。
     *  - 非联动伙伴或联动关闭时，原样沿用全局召回设置。
     */
    fun resolveEffectiveRecall(
        config: Config,
        selfUin: String?,
        employerUin: String?,
        globalRecallEnabled: Boolean,
        globalRecallMode: String,
    ): EffectiveRecall {
        val emp = normalizeUin(employerUin)
        val trusted = if (config.enabled) config.trustedPartnerUins(selfUin) else emptySet()
        val isPartner = emp.isNotEmpty() && emp in trusted
        if (!isPartner) {
            return EffectiveRecall(
                enabled = globalRecallEnabled,
                mode = globalRecallMode,
                isPartner = false,
            )
        }
        return when (config.partnerRecallMode) {
            PARTNER_RECALL_NONE -> EffectiveRecall(
                enabled = false,
                mode = PARTNER_RECALL_NONE,
                isPartner = true,
                matchedPartnerUin = emp,
            )
            PARTNER_RECALL_BEST_SPLIT -> EffectiveRecall(
                enabled = true,
                mode = PARTNER_RECALL_BEST_SPLIT,
                isPartner = true,
                matchedPartnerUin = emp,
            )
            else -> EffectiveRecall(
                enabled = globalRecallEnabled,
                mode = globalRecallMode,
                isPartner = true,
                matchedPartnerUin = emp,
            )
        }
    }
}

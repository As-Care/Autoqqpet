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

    const val WAIT_POLICY_WAIT = "wait"
    const val WAIT_POLICY_OTHER_TASK = "other_task"

    const val LOSE_TIMING_AFTER_REWARD = "after_reward"
    const val LOSE_TIMING_ANYTIME = "anytime"

    const val PARTNER_RECALL_BEST_SPLIT = "best_split"
    const val PARTNER_RECALL_NONE = "none"
    const val PARTNER_RECALL_FOLLOW = "follow"

    // DailyStore 每日计数器键（存 counts，按 autoqqpet_daily_<selfUin> 分身/分号隔离，零点自动清零）
    const val KEY_PK_HIRE_DONE = "link_pk_hire_done"
    const val KEY_PK_HIRE_ATTEMPTS = "link_pk_hire_attempts"
    const val KEY_PK_HIRE_CAPPED = "link_pk_hire_capped"
    const val KEY_PK_LOSE_LOSSES = "link_pk_lose_losses"
    const val KEY_PK_LOSE_ATTEMPTS = "link_pk_lose_attempts"
    const val KEY_PK_LOSE_WIN_STREAK = "link_pk_lose_win_streak"
    const val KEY_PK_LOSE_CAPPED = "link_pk_lose_capped"
    const val KEY_WORK_HIRE_DONE = "link_work_hire_done"
    const val KEY_WORK_MAIN_CAPPED = "link_work_main_capped"

    /** 真机 pet_pk.apk 实证：0x975e_1 / 0x9ab2_1 / 0x985d_0 的业务拒码区间。 */
    val PK_GUARD_BUSINESS_CODE_RANGE: IntRange = 135030..135099

    const val WIN_STREAK_CIRCUIT_BREAKER = 3
    const val PK_MIN_STAMINA = 15
    const val PK_MIN_CLEAN = 15
    const val PK_HIRE_THROTTLE_MIN_MS = 60_000L
    const val PK_HIRE_THROTTLE_MAX_MS = 180_000L
    const val PK_LOSE_THROTTLE_MIN_MS = 45_000L
    const val PK_LOSE_THROTTLE_MAX_MS = 120_000L
    const val PK_GUARD_BUSY_BACKOFF_MS = 5 * 60_000L
    const val WORK_CAP_RETRY_MS = 30 * 60_000L
    const val WORK_NET_RETRY_MS = 60_000L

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
        val mainUin: String = "",
        val mainName: String = "",
        val pkHireOn: Boolean = true,
        val pkHireTarget: Int = 5,
        val workHireOn: Boolean = true,
        val workWaitPolicy: String = WAIT_POLICY_WAIT,
        val pkLoseOn: Boolean = true,
        val pkLoseTarget: Int = 3,
        val pkLoseTiming: String = LOSE_TIMING_AFTER_REWARD,
        val partnerUinsCsv: String = "",
        val partnerRecallMode: String = PARTNER_RECALL_BEST_SPLIT,
    ) {
        val cleanMainUin: String get() = normalizeUin(mainUin)
        val displayMainName: String get() = mainName.trim().ifEmpty { cleanMainUin }

        fun partnerUinSet(): Set<String> = parseUinCsv(partnerUinsCsv)

        /** 信任联动伙伴全集：link_partner_uins ∪ {link_main_uin}（自动排除自身 UIN）。 */
        fun trustedPartnerUins(selfUin: String? = null): Set<String> {
            val self = normalizeUin(selfUin)
            val out = LinkedHashSet<String>()
            out.addAll(partnerUinSet())
            if (cleanMainUin.isNotEmpty()) out.add(cleanMainUin)
            if (self.isNotEmpty()) out.remove(self)
            return out
        }

        /** 自指防呆：开启联动且目标大号填成了自己当前 QQ。 */
        fun isSelfReferencing(selfUin: String?): Boolean {
            val self = normalizeUin(selfUin)
            return enabled && cleanMainUin.isNotEmpty() && self.isNotEmpty() && cleanMainUin == self
        }

        /** 已开启联动、配置了有效目标大号且未自指。 */
        fun hasValidMain(selfUin: String?): Boolean =
            enabled && cleanMainUin.isNotEmpty() && !isSelfReferencing(selfUin)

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
        data class HireMainPk(val mainUin: String, val remaining: Int) : PkAction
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
    ): PkAction {
        if (!config.enabled) return PkAction.None("联动未开启")
        if (config.isSelfReferencing(selfUin)) return PkAction.SelfRefBlocked(config.cleanMainUin)
        if (!config.hasValidMain(selfUin)) return PkAction.None("未配置有效目标大号")

        val mainUin = config.cleanMainUin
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

        // Phase 3：每天输 N 次 PK 给大号
        val loseEnabled = config.effectivePkLoseOn(selfUin) && !counters.pkLoseCapped
        if (loseEnabled && counters.pkLoseLosses < config.pkLoseTarget) {
            loseCircuitBrokenReason(config.pkLoseTarget, counters)?.let {
                return PkAction.CircuitBroken(it)
            }
            val threshold = pkLoseRewardThreshold(config, normalPkOn, normalPkMax, counters.pkHireCapped)
            val rewardReady = counters.pkRewardCapObserved || counters.pkTotalToday >= threshold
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

    /** 判断打工雇佣拒单是否表示大号今日被雇已达上限。 */
    fun isWorkMainCappedReject(message: String): Boolean {
        val m = message.trim()
        return listOf("无法继续被雇佣", "被雇佣上限", "雇佣次数已达上限", "上限", "已满").any { m.contains(it) }
    }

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

package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.V2701HourglassStock
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import kotlin.random.Random

/**
 * v2701 加速沙漏批量规划与安全执行引擎（纯逻辑、零 Android/网络依赖）。
 *
 * 硬性安全约束：
 * 1. 仅限自家开启且未被好友雇佣的打工/学习任务（冒险/PK、外部任务、被雇打工一律硬拒）；
 * 2. 绝不硬编码 itemId，动态按 `speedupSec > 0` 降序规划并规避尾部浪费；
 * 3. 五种策略：`anti_overflow` / `min_remain` / `rank_only` / `burn_all` / `fill_task`（能堆满才秒结：可用沙漏能一口气把当前项目堆满秒结才用，堆不满则不用），严格遵守保留底线、单趟上限与服务端 `useLimit`；
 * 4. 疲劳期收益保护（`FatigueMode`）：默认 `anti_overflow`（未疲劳前 8 小时 100% 满收益期全力加速；进入疲劳期后停止批量消耗，
 *    常规策略在可恢复沙漏满仓暂停时用 1 颗重启倒计时，`fill_task` 策略不零散扣 1 颗而是整批留给满档期；冲榜模式与 `anti_overflow`/`rank_only` 策略自动豁免）；
 * 5. 发包节流严格 `>= 600ms`（默认 `750..1150ms`），遇 `135105` / `133111` 指数退避 `1500ms -> 3000ms` 最多重试 2 次，
 *    且与普通加成道具熔断桶严格隔离（绝不污染 `item_reject_$family`）。
 */
object HourglassPolicy {

    /** 官方客户端最低节流门槛（`i6/i0.java:781`）。 */
    const val MIN_THROTTLE_MS = 600L
    const val DEFAULT_THROTTLE_MIN_MS = 750L
    const val DEFAULT_THROTTLE_MAX_MS = 1_150L

    /** 加速沙漏可重试瞬态冲突码，绝不写入普通加成道具熔断桶。 */
    val RETRYABLE_CODES: Set<Int> = setOf(
        V2701Proto.CODE_ITEM_BUSY,
        V2701Proto.CODE_ITEM_CONFLICT,
    )

    /** 遇 `135105` / `133111` 时的指数退避阶梯（毫秒），最多重试 2 次。 */
    val BACKOFF_SCHEDULE_MS: List<Long> = listOf(1_500L, 3_000L)

    /** `burn_all` 尾部补最后一颗的最小剩余秒数门槛。 */
    const val BURN_ALL_TAIL_MIN_SEC = 60L

    /** 单包 `0x9d9e_0` 批量消耗稳妥上限（实机已验证 10 颗稳定通过，超过时自动分片发送防大包被拒）。 */
    const val MAX_SINGLE_USE_BATCH = 10

    /** 疲劳期门限（分钟：每日累计 8 小时满档上线）。 */
    const val FATIGUE_MINUTES_THRESHOLD = WorkOfferPolicy.FATIGUE_MINUTES_THRESHOLD

    /** 跨 8 小时边界任务的满档加权系数门槛（`< 0.5` 代表超过 2/3 时长落在 25% 折损段）。 */
    const val CROSS_BOUNDARY_MIN_TIER_FACTOR = 0.5

    enum class FatigueMode(val key: String, val label: String) {
        ANTI_OVERFLOW("anti_overflow", "仅防满仓溢出"),
        PAUSE("pause", "疲劳期完全停用"),
        ALLOW("allow", "疲劳期照常使用"),
        ;

        companion object {
            fun of(raw: String?): FatigueMode = when (raw?.trim()?.lowercase()) {
                PAUSE.key -> PAUSE
                ALLOW.key -> ALLOW
                else -> ANTI_OVERFLOW
            }
        }
    }

    enum class Scope(val key: String, val label: String) {
        WORK("work", "仅打工"),
        STUDY("study", "仅学习"),
        BOTH("both", "打工和学习"),
        ;

        fun matches(taskKind: String): Boolean = when (taskKind.trim().lowercase()) {
            "work" -> this == WORK || this == BOTH
            "study" -> this == STUDY || this == BOTH
            else -> false
        }

        companion object {
            fun of(raw: String?): Scope = when (raw?.trim()?.lowercase()) {
                STUDY.key -> STUDY
                BOTH.key -> BOTH
                else -> WORK
            }
        }
    }

    enum class Strategy(val key: String, val label: String) {
        ANTI_OVERFLOW("anti_overflow", "防恢复溢出"),
        MIN_REMAIN("min_remain", "按剩余时长"),
        RANK_ONLY("rank_only", "仅冲榜模式"),
        BURN_ALL("burn_all", "有库存就用"),
        FILL_TASK("fill_task", "能堆满才秒结"),
        ;

        companion object {
            fun of(raw: String?): Strategy = when (raw?.trim()?.lowercase()) {
                ANTI_OVERFLOW.key -> ANTI_OVERFLOW
                RANK_ONLY.key -> RANK_ONLY
                BURN_ALL.key -> BURN_ALL
                FILL_TASK.key, "full_45" -> FILL_TASK
                else -> MIN_REMAIN
            }
        }
    }

    data class Config(
        val enabled: Boolean = false,
        val scope: Scope = Scope.WORK,
        val strategy: Strategy = Strategy.MIN_REMAIN,
        val minRemainMin: Int = 30,
        val reserve: Int = 0,
        /** 单趟最多使用个数；`0` 表示不限。 */
        val maxPerTask: Int = 10,
        /** 疲劳期沙漏策略：默认 `ANTI_OVERFLOW`（疲劳期停用批量加速，仅满仓暂停恢复时用 1 颗防溢出；冲榜豁免）。 */
        val fatigueMode: FatigueMode = FatigueMode.ANTI_OVERFLOW,
    )

    data class TaskContext(
        val taskKind: String,
        val isMine: Boolean,
        val hiredNow: Boolean,
        val remainingSec: Long,
        val usedInTask: Int = 0,
        val inRankMode: Boolean = false,
        /** 服务端已确认疲劳（`PayMonitor.allDropped` 或 v2701 本单 `isFatigue == true`）。 */
        val serverFatigued: Boolean = false,
        /** 本趟开工前今日已累计的学工疲劳分钟数（不含本趟自身时长，`< 0` 表示未知）。 */
        val fatigueMinutesBeforeTask: Int = -1,
        /** 本趟标称总时长（分钟），用于精准判定跨 8 小时边界任务是否大部分落入折损段。 */
        val taskDurationMin: Int = 0,
        /** 当前时间戳（秒；`0` 表示不校验倒计时是否已过期）。 */
        val nowSec: Long = 0L,
        /** 本号历史曾观察到自动恢复倒计时的沙漏 `(familyId, itemId)` 集合，用于准确识别满仓暂停恢复。 */
        val knownRecoverableKeys: Set<Pair<Long, Long>> = emptySet(),
    )

    data class PlanStep(
        val stock: V2701HourglassStock,
        val count: Int,
        val expectedSavedSec: Long,
        val reason: String,
    )

    data class PlanResult(
        val steps: List<PlanStep>,
        val skippedReason: String = "",
        val fatigueDowngraded: Boolean = false,
        val blockedByFatigue: Boolean = false,
        val downgradeLabel: String = "",
    ) {
        val totalCount: Int get() = steps.sumOf { it.count }
        val totalSavedSec: Long get() = steps.sumOf { it.expectedSavedSec }
        val isEmpty: Boolean get() = steps.isEmpty()
    }

    sealed interface UseOutcome {
        object Ok : UseOutcome
        data class Rejected(
            val code: Int,
            val message: String = "",
            val splitSuggested: Boolean = false,
        ) : UseOutcome
        data class Failed(val reason: String) : UseOutcome
    }

    data class ExecutionResult(
        val usedCount: Int,
        val expectedSavedSec: Long,
        val retryCount: Int,
        val lastRejectedCode: Int = 0,
        val lastError: String = "",
        val lastSentAtMs: Long = 0L,
        /** 恒为 `false`：沙漏失败/退避与普通加成道具熔断桶严格隔离。 */
        val pollutesBoostBucket: Boolean = false,
    )

    // ———————————————— 准入检查与批量规划 ————————————————

    /** 准入闸门：返回 `null` 表示允许加速，否则返回拒因文案。 */
    fun admissionBlockReason(cfg: Config, ctx: TaskContext): String? = when {
        !cfg.enabled -> "未开启自动加速沙漏"
        !cfg.scope.matches(ctx.taskKind) -> "任务类型(${ctx.taskKind})不在沙漏适用范围(${cfg.scope.key})内"
        !ctx.isMine -> "非本模块开启的任务，禁止自动消耗沙漏"
        ctx.hiredNow -> "当前处于被好友雇佣打工状态，禁止加速以保护分成"
        ctx.remainingSec <= 0L -> "任务已无剩余时长"
        else -> null
    }

    /** 统计当前可用沙漏在扣除保留底线 [reserve] 并遵守服务端单趟 `remainingUseLimit` 后的最大可加速总秒数。 */
    fun totalCapacitySec(stocks: List<V2701HourglassStock>, reserve: Int): Long {
        val keep = reserve.coerceAtLeast(0).toLong()
        var total = 0L
        for (st in stocks) {
            if (!st.canUseNow) continue
            val avail = (st.count - keep).coerceAtLeast(0L)
            val cap = minOf(avail, st.remainingUseLimit)
            if (cap <= 0L) continue
            val sp = st.speedupSec.toLong()
            val add = if (cap > Long.MAX_VALUE / sp) Long.MAX_VALUE else cap * sp
            total = if (total > Long.MAX_VALUE - add) Long.MAX_VALUE else total + add
        }
        return total
    }

    /**
     * 计算单种沙漏的本次建议消耗个数（纯函数）。
     *
     * @param thresholdAlreadyMet 多档位联合规划时，外层已通过初始 `remainingSec` / 堆满门限时传 `true`。
     */
    fun planBatch(
        stock: V2701HourglassStock,
        remainingSec: Long,
        usedInTask: Int,
        cfg: Config,
        inRankMode: Boolean,
        thresholdAlreadyMet: Boolean = false,
        knownRecoverable: Boolean = false,
        nowSec: Long = 0L,
    ): Int {
        if (!stock.canUseNow || remainingSec <= 0L) return 0
        val avail = (stock.count - cfg.reserve.coerceAtLeast(0).toLong()).coerceAtLeast(0L)
        if (avail <= 0L) return 0

        val limitLeft = stock.remainingUseLimit
        if (limitLeft <= 0L) return 0

        val taskBudget = if (cfg.strategy == Strategy.FILL_TASK) {
            avail
        } else if (cfg.maxPerTask > 0) {
            (cfg.maxPerTask - usedInTask.coerceAtLeast(0)).coerceAtLeast(0).toLong()
        } else {
            avail
        }
        val cap = minOf(avail, limitLeft, taskBudget)
        if (cap <= 0L) return 0

        val sp = stock.speedupSec.toLong()
        val want: Long = when (cfg.strategy) {
            Strategy.ANTI_OVERFLOW -> {
                if (!stock.isRecoverPausedFull(knownRecoverable = knownRecoverable, nowSec = nowSec)) {
                    0L
                } else {
                    // 避免在最后寥寥几秒浪费一整颗沙漏
                    val minUseful = (sp / 3L).coerceAtLeast(10L)
                    if (remainingSec >= minUseful) 1L else 0L
                }
            }
            Strategy.RANK_ONLY -> {
                if (!inRankMode) 0L else (remainingSec + sp - 1L) / sp
            }
            Strategy.MIN_REMAIN -> {
                val thresholdSec = cfg.minRemainMin.coerceAtLeast(1).toLong() * 60L
                if (!thresholdAlreadyMet && remainingSec < thresholdSec) {
                    0L
                } else {
                    val floor = remainingSec / sp
                    val rem = remainingSec % sp
                    if (inRankMode && rem >= sp / 2L) floor + 1L else floor
                }
            }
            Strategy.BURN_ALL -> {
                val floor = remainingSec / sp
                val rem = remainingSec % sp
                val addTail = rem > BURN_ALL_TAIL_MIN_SEC && rem >= (sp / 3L).coerceAtLeast(1L)
                if (addTail) floor + 1L else floor
            }
            Strategy.FILL_TASK -> {
                val minUseful = (sp / 3L).coerceAtLeast(10L)
                if (remainingSec < minUseful) {
                    0L
                } else if (!thresholdAlreadyMet && cap * sp < remainingSec) {
                    0L
                } else {
                    val floor = remainingSec / sp
                    val rem = remainingSec % sp
                    if (rem >= minUseful) floor + 1L else floor
                }
            }
        }

        return minOf(cap, want.coerceAtLeast(0L)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * 判断当前任务是否处于疲劳折损期（收益降至 10%~25%，常规批量消耗沙漏性价比极低）：
     * 1. 服务端已确认降效（`serverFatigued`）→ 疲劳；
     * 2. 开工前今日累计学工已满 8 小时（`>= 480` 分钟）→ 疲劳；
     * 3. 跨 8 小时边界任务（如 450m 开 240m 长单）：按官方三档系数计算，若 `< 0.5` 视为疲劳；
     *    若大部分时长仍在满档期内（如 440m 开 45m，40/45m 为 100% 满档，系数 0.917）仍按未疲劳放行。
     */
    fun isFatiguedForHourglass(ctx: TaskContext): Boolean {
        if (ctx.serverFatigued) return true
        val before = ctx.fatigueMinutesBeforeTask
        if (before < 0) return false
        if (before >= FATIGUE_MINUTES_THRESHOLD) return true
        if (ctx.taskDurationMin > 0 && before + ctx.taskDurationMin > FATIGUE_MINUTES_THRESHOLD) {
            return OptimalPlanner.tierFactor(before, ctx.taskDurationMin) < CROSS_BOUNDARY_MIN_TIER_FACTOR
        }
        return false
    }

    /**
     * 对当前可用沙漏集合做多档位批量规划（按 `speedupSec` 降序，大档消化主体、小档收尾防浪费）。
     */
    fun plan(
        stocks: List<V2701HourglassStock>,
        cfg: Config,
        ctx: TaskContext,
    ): PlanResult {
        admissionBlockReason(cfg, ctx)?.let { return PlanResult(emptyList(), it) }

        val usable = stocks.filter { it.canUseNow }
            .sortedWith(
                compareByDescending<V2701HourglassStock> { it.speedupSec }
                    .thenByDescending { it.count }
                    .thenBy { it.itemId },
            )
        if (usable.isEmpty()) return PlanResult(emptyList(), "当前无可用加速沙漏")

        if (cfg.strategy == Strategy.RANK_ONLY && !ctx.inRankMode) {
            return PlanResult(emptyList(), "当前非冲榜模式（rank_only）")
        }

        val fatigued = isFatiguedForHourglass(ctx)
        val fatigueApplies = fatigued &&
            !ctx.inRankMode &&
            cfg.strategy != Strategy.ANTI_OVERFLOW &&
            cfg.strategy != Strategy.RANK_ONLY &&
            cfg.fatigueMode != FatigueMode.ALLOW

        if (fatigueApplies && (cfg.fatigueMode == FatigueMode.PAUSE || cfg.strategy == Strategy.FILL_TASK)) {
            val reason = if (cfg.strategy == Strategy.FILL_TASK) {
                "当前处于疲劳期（收益折损），能堆满才秒结策略不零散扣 1 颗，已暂存留给未疲劳满档期"
            } else {
                "当前处于疲劳期（收益折损），按策略停用沙漏以留给未疲劳满档期"
            }
            return PlanResult(
                steps = emptyList(),
                skippedReason = reason,
                blockedByFatigue = true,
            )
        }
        val downgradeLabel = if (fatigueApplies && cfg.fatigueMode == FatigueMode.ANTI_OVERFLOW) "疲劳期防溢出" else ""
        val fatigueDowngraded = downgradeLabel.isNotEmpty()
        val effectiveCfg = if (fatigueDowngraded) cfg.copy(strategy = Strategy.ANTI_OVERFLOW) else cfg

        val minRemainThresholdMet = effectiveCfg.strategy == Strategy.MIN_REMAIN &&
            ctx.remainingSec >= effectiveCfg.minRemainMin.coerceAtLeast(1).toLong() * 60L
        if (effectiveCfg.strategy == Strategy.MIN_REMAIN && !minRemainThresholdMet) {
            return PlanResult(emptyList(), "剩余时长(${ctx.remainingSec}s)未达触发阈值(${effectiveCfg.minRemainMin}分钟)")
        }

        if (effectiveCfg.strategy == Strategy.FILL_TASK) {
            return planFillTask(usable, effectiveCfg, ctx)
        }

        val steps = ArrayList<PlanStep>()
        var remSec = ctx.remainingSec
        var usedSoFar = ctx.usedInTask.coerceAtLeast(0)

        for (stock in usable) {
            if (remSec <= 0L) break
            val knownRec = (stock.familyId to stock.itemId) in ctx.knownRecoverableKeys
            val count = planBatch(
                stock = stock,
                remainingSec = remSec,
                usedInTask = usedSoFar,
                cfg = effectiveCfg,
                inRankMode = ctx.inRankMode,
                thresholdAlreadyMet = minRemainThresholdMet,
                knownRecoverable = knownRec,
                nowSec = ctx.nowSec,
            )
            if (count <= 0) continue

            val rawSaved = count.toLong() * stock.speedupSec.toLong()
            val effectiveSaved = minOf(remSec, rawSaved)
            val reasonPrefix = if (fatigueDowngraded) downgradeLabel else effectiveCfg.strategy.label
            steps.add(
                PlanStep(
                    stock = stock,
                    count = count,
                    expectedSavedSec = effectiveSaved,
                    reason = "$reasonPrefix：使用「${stock.name.ifEmpty { "沙漏" }}」×$count（预计省${effectiveSaved}s）",
                ),
            )
            remSec = (remSec - rawSaved).coerceAtLeast(0L)
            usedSoFar += count

            // anti_overflow 每次只需消耗 1 颗重启自动恢复计时
            if (effectiveCfg.strategy == Strategy.ANTI_OVERFLOW) break
        }

        val skipReason = when {
            steps.isNotEmpty() -> ""
            fatigueDowngraded -> "当前处于疲劳期（仅防满仓溢出），沙漏未满仓或不可恢复，已留给未疲劳满档期"
            else -> "满足保留底线/上限/防浪费约束，本次不使用沙漏"
        }
        return PlanResult(
            steps = steps,
            skippedReason = skipReason,
            fatigueDowngraded = fatigueDowngraded,
            blockedByFatigue = steps.isEmpty() && fatigueDowngraded,
            downgradeLabel = downgradeLabel,
        )
    }

    /**
     * `fill_task`（能堆满才秒结）规划：
     * - 校验当前可用沙漏（扣保留底线且遵守服务端单趟 `remainingUseLimit`）能否把当前整个项目直接堆满秒结；
     *   - 首次触发（`usedInTask == 0`）按项目完整时长 `max(taskDurationSec, remainingSec)` 判断，避免长单剩最后几分钟时把少量库存偷花掉；
     *   - 若本趟中途已成功消耗过部分沙漏（`usedInTask > 0`，如分片发包遇瞬态异常中断），按 `remainingSec` 收尾秒结；
     * - 分配时先大档消化主体，再由最小档补齐尾数（`rem >= sp / 3`），防大沙漏浪费在短尾数上；
     * - 无法堆满则严格返回空计划（0 消耗）。
     */
    private fun planFillTask(
        usable: List<V2701HourglassStock>,
        cfg: Config,
        ctx: TaskContext,
    ): PlanResult {
        val smallestSp = usable.minOf { it.speedupSec.toLong() }
        val smallestMinUseful = (smallestSp / 3L).coerceAtLeast(10L)
        if (ctx.remainingSec < smallestMinUseful) {
            return PlanResult(emptyList(), "任务仅剩 ${ctx.remainingSec}s，即将自然结束，不浪费沙漏")
        }

        val keep = cfg.reserve.coerceAtLeast(0).toLong()
        val taskTotalSec = if (ctx.taskDurationMin > 0) ctx.taskDurationMin.toLong() * 60L else 0L
        val requiredFullSec = if (ctx.usedInTask > 0 || taskTotalSec <= 0L) {
            ctx.remainingSec
        } else {
            maxOf(taskTotalSec, ctx.remainingSec)
        }
        val capSec = totalCapacitySec(usable, cfg.reserve)
        if (capSec < requiredFullSec) {
            val reserveHint = if (keep > 0L) "（扣保留底线 ${keep} 颗后）" else ""
            val capText = formatSecCompact(capSec)
            val needText = formatSecCompact(requiredFullSec)
            return PlanResult(
                emptyList(),
                "当前可用沙漏${reserveHint}最多加速 ${capText}，无法堆满当前 ${needText} 项目，暂不使用",
            )
        }

        val caps = LongArray(usable.size) { i ->
            val st = usable[i]
            val avail = (st.count - keep).coerceAtLeast(0L)
            minOf(avail, st.remainingUseLimit)
        }
        val taken = LongArray(usable.size)
        var remSec = ctx.remainingSec

        // 第一轮：按 speedupSec 降序整除消化主体
        for (i in usable.indices) {
            if (remSec <= 0L) break
            val sp = usable[i].speedupSec.toLong()
            val take = minOf(caps[i], remSec / sp)
            if (take > 0L) {
                taken[i] = take
                remSec -= take * sp
            }
        }

        // 第二轮：如有剩余尾数，优先用最小档沙漏补齐秒结（避免大沙漏浪费在短尾数上）
        if (remSec > 0L) {
            for (i in usable.indices.reversed()) {
                if (remSec <= 0L) break
                val leftCap = caps[i] - taken[i]
                if (leftCap <= 0L) continue
                val sp = usable[i].speedupSec.toLong()
                val minUseful = (sp / 3L).coerceAtLeast(10L)
                if (remSec < minUseful) continue
                val need = (remSec + sp - 1L) / sp
                val add = minOf(leftCap, need)
                if (add > 0L) {
                    taken[i] += add
                    remSec = (remSec - add * sp).coerceAtLeast(0L)
                }
            }
        }

        // 二次核验：确保确实能完成秒结（剩余不超过最小档容忍尾数，且至少消耗 1 颗）
        val totalTaken = taken.sum()
        if (totalTaken <= 0L || remSec >= smallestMinUseful) {
            return PlanResult(
                emptyList(),
                "当前可用沙漏组合无法无浪费堆满当前项目，暂不使用",
            )
        }

        val steps = ArrayList<PlanStep>()
        var simRem = ctx.remainingSec
        for (i in usable.indices) {
            val cnt = taken[i].coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (cnt <= 0) continue
            val st = usable[i]
            val rawSaved = cnt.toLong() * st.speedupSec.toLong()
            val effectiveSaved = minOf(simRem, rawSaved)
            steps.add(
                PlanStep(
                    stock = st,
                    count = cnt,
                    expectedSavedSec = effectiveSaved,
                    reason = "${Strategy.FILL_TASK.label}：使用「${st.name.ifEmpty { "沙漏" }}」×$cnt（预计省${effectiveSaved}s）",
                ),
            )
            simRem = (simRem - rawSaved).coerceAtLeast(0L)
        }
        return PlanResult(steps = steps)
    }

    private fun formatSecCompact(sec: Long): String {
        if (sec <= 0L) return "0秒"
        val min = sec / 60L
        val rem = sec % 60L
        return when {
            min <= 0L -> "${rem}秒"
            rem == 0L -> "${min}分钟"
            else -> "${min}分${rem}秒"
        }
    }

    // ———————————————— 节流、退避与批量/降级执行 ————————————————

    fun isRetryableCode(code: Int): Boolean = code in RETRYABLE_CODES

    /** 指数退避等待时长：`attempt=0 → 1500ms`，`attempt=1 → 3000ms`，超过重试上限返回 `0L`。 */
    fun backoffDelayMs(attempt: Int): Long = BACKOFF_SCHEDULE_MS.getOrElse(attempt) { 0L }

    /** 随机节流间隔，严格保证 `>= 600ms`。 */
    fun throttleDelayMs(rng: Random = Random.Default): Long =
        rng.nextLong(DEFAULT_THROTTLE_MIN_MS, DEFAULT_THROTTLE_MAX_MS + 1L).coerceAtLeast(MIN_THROTTLE_MS)

    /** 判断服务端拒绝是否提示超出单次批量上限（可降级为逐颗发送）。 */
    fun shouldSplitBatch(rejected: UseOutcome.Rejected, batchCount: Int): Boolean {
        if (batchCount <= 1) return false
        if (rejected.splitSuggested) return true
        if (rejected.code == 1000002) return true
        val msg = rejected.message
        return msg.contains("上限") || msg.contains("单次") || msg.contains("超过") ||
            msg.contains("数量") || msg.contains("参数")
    }

    /**
     * 执行单个沙漏档位的批量消耗：
     * - 严格遵守 `>= 600ms` 调用节流；
     * - 优先单包批量发送 `count`，若遇单次上限拒绝自动降级为逐颗 `count = 1`；
     * - 遇 `135105` / `133111` 按 `1500ms → 3000ms` 退避重试（最多 2 次），且永不污染普通加成道具熔断桶。
     */
    fun executeBatch(
        stock: V2701HourglassStock,
        count: Int,
        send: (familyId: Long, itemId: Long, count: Int) -> UseOutcome,
        sleepMs: (Long) -> Unit,
        nowMs: () -> Long,
        lastSendAtMs: Long = 0L,
        throttleMs: () -> Long = { throttleDelayMs() },
    ): ExecutionResult {
        if (count <= 0 || !stock.canUseNow) {
            return ExecutionResult(
                usedCount = 0,
                expectedSavedSec = 0L,
                retryCount = 0,
                lastSentAtMs = lastSendAtMs,
                pollutesBoostBucket = false,
            )
        }

        var sentAt = lastSendAtMs
        var totalUsed = 0
        var totalRetries = 0
        var lastCode = 0
        var lastErr = ""

        fun enforceThrottle() {
            if (sentAt <= 0L) return
            val targetGap = throttleMs().coerceAtLeast(MIN_THROTTLE_MS)
            val elapsed = (nowMs() - sentAt).coerceAtLeast(0L)
            if (elapsed < targetGap) {
                sleepMs(targetGap - elapsed)
            }
        }

        fun sendWithRetry(n: Int): UseOutcome {
            var attempt = 0
            while (true) {
                enforceThrottle()
                sentAt = nowMs()
                val outcome = send(stock.familyId, stock.itemId, n)
                if (outcome is UseOutcome.Rejected && isRetryableCode(outcome.code)) {
                    val delay = backoffDelayMs(attempt)
                    if (delay > 0L) {
                        totalRetries++
                        attempt++
                        sleepMs(delay)
                        continue
                    }
                }
                return outcome
            }
        }

        var remainingToSend = count
        var aborted = false
        while (remainingToSend > 0 && !aborted) {
            val chunk = minOf(remainingToSend, MAX_SINGLE_USE_BATCH)
            when (val first = sendWithRetry(chunk)) {
                is UseOutcome.Ok -> {
                    totalUsed += chunk
                    remainingToSend -= chunk
                }
                is UseOutcome.Rejected -> {
                    if (shouldSplitBatch(first, chunk)) {
                        var unitFailed = false
                        for (i in 0 until chunk) {
                            when (val unit = sendWithRetry(1)) {
                                is UseOutcome.Ok -> {
                                    totalUsed++
                                    remainingToSend--
                                }
                                is UseOutcome.Rejected -> {
                                    lastCode = unit.code
                                    lastErr = unit.message
                                    unitFailed = true
                                    break
                                }
                                is UseOutcome.Failed -> {
                                    lastErr = unit.reason
                                    unitFailed = true
                                    break
                                }
                            }
                        }
                        if (unitFailed) aborted = true
                    } else {
                        lastCode = first.code
                        lastErr = first.message
                        aborted = true
                    }
                }
                is UseOutcome.Failed -> {
                    lastErr = first.reason
                    aborted = true
                }
            }
        }

        return ExecutionResult(
            usedCount = totalUsed,
            expectedSavedSec = totalUsed.toLong() * stock.speedupSec.toLong(),
            retryCount = totalRetries,
            lastRejectedCode = lastCode,
            lastError = lastErr,
            lastSentAtMs = sentAt,
            pollutesBoostBucket = false,
        )
    }
}

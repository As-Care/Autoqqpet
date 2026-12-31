package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CareManager
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.HirePolicy
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.SceneEconomics
import io.github.juwanhwang.autoqqpet.pet.SceneOption
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.pet.service.ItemFamily
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
import io.github.juwanhwang.autoqqpet.pet.StoryStatus
import io.github.juwanhwang.autoqqpet.pet.TaskManager
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumDetail
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumList
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSummary
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer
import io.github.juwanhwang.autoqqpet.pet.parse.OutdoorV2701Parser
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers

/**
 * 自动执行状态机。一次 [tick] 依次走这些**阶段**，每个阶段要么“处理完、排好下一次唤醒、返回”，要么放行到下一阶段：
 *
 * ```
 * READY? ─否→ 60s 后重试
 *   │
 * RECALL   服务器 recallable + 不是我们开的 + 用户开了召回 → 召回 / 排到时机复查
 *   │
 * BUSY     有任务还剩时间 → 排到期（>5min 先排 5min 复查：重判降效、读叙事、做杂事、偶尔 PK）
 *   │
 * SETTLE   到期未结算 → 0x9760 action=1000 领奖 + 0x9874 读明细（计收益/学实收/判疲劳）
 *   │
 * CARE     体力/清洁低于地板 → 喂/洗（连拒 3 次当天绕过）
 *   │
 * CHORES   到点的杂事（信箱/签到/好友代照顾/福袋）
 *   │
 * DECIDE   只冒险 / 排班 / 规划器 三挡之一给出决策 → EXECUTE 开任务并验证 → 排到期
 * ```
 *
 * 不变的铁律（DEV-NOTES）：写命令空回包【绝不重发】、先复查服务器（推断生效）；任何分支必排下一次唤醒（[armed] 兜底）；
 * tick 全局串行（[TICK_LOCK]），撞车**丢弃不排队**并留日志（R2）；永不抢前台（本类不碰界面）。
 *
 * 线程模型：tick 只在调用者线程同步执行（命令执行器的 tick 专用线程），网络调用都是阻塞的 bridge 调用；
 * 心跳线程只读 [view]，不进本类的锁。
 */

/**
 * 开工被服务器拒绝后的重试间隔：同一拒绝码连着被拒时逐步拉长，10 分钟封顶。
 * 2026-10-23 真机：被雇召回后服务器以 135052 连拒约 76 分钟，固定 30 秒一试空转了几十次。
 */
internal fun startRetryDelayMs(streak: Int): Long = when (streak.coerceAtLeast(1)) {
    1 -> 30_000L
    2 -> 60_000L
    3 -> 120_000L
    4 -> 300_000L
    else -> 600_000L
}

/**
 * 登录态二次确认守卫（纯逻辑，可单测）：
 * 防止 QQ 冷启动异步恢复会话、切号过渡、或进程瞬间重连时 `isLoggedIn()` 偶发返回一次 false 就直接停机；
 * 只有连续 [confirmStrikes] 次（默认 2 次，间隔约 60 秒）均确认未登录才判定为真掉线停机，
 * 且首次未登录期间不发任何 OIDB 包，既不向未登录会话发包也不误杀托管。
 */
class LoginGuard(val confirmStrikes: Int = DEFAULT_CONFIRM_STRIKES) {
    companion object {
        const val DEFAULT_CONFIRM_STRIKES = 2
        const val RECHECK_DELAY_MS = 60_000L
    }

    var streak: Int = 0
        private set

    /** @return true 表示已连续确认掉线，应立即停机；false 表示在线或暂处首轮复检宽限期。 */
    fun onCheck(loggedIn: Boolean): Boolean {
        if (loggedIn) {
            streak = 0
            return false
        }
        streak++
        return streak >= confirmStrikes
    }

    fun reset() {
        streak = 0
    }
}

class AutoRunner(
    private val service: QQPetService,
    private val daily: DailyStore,
    private val friends: FriendManager?,
    private val policy: FriendPolicy?,
    private val scheduler: Scheduler,
    val config: RunnerConfig,
    private val log: (String) -> Unit,
    val alerts: Alerts = Alerts(),
    val view: RunnerView = RunnerView(),
    /** 读到目录后回传界面（岗位 = runner 维护的结构缓存；课程/冒险 = 本轮读数）。 */
    private val pushCatalog: (List<JobCatalog.Tier>, List<JobCatalog.CourseTier>, List<JobCatalog.AdventureTier>, String) -> Unit = { _, _, _, _ -> },
    /** 排班现读（改了下一轮就生效，不依赖重建；真机 2026-10-13 的教训）。 */
    private val liveScheduleJson: () -> String = { config.scheduleJson },
    /** 每 5 分钟向模块 App 补拉一次设置（非阻塞）。 */
    private val pullSettings: () -> Unit = {},
    /** 岗位目录持久缓存（R3：部分职业读失败时按职业回落）。 */
    jobCache: CatalogReader.JobCache = CatalogReader.JobCache.NONE,
    /** 屏幕是否亮着（息屏暂停用；宿主从 QQ 进程侧 PowerManager.isInteractive 读，查不到按亮着算、不误停）。 */
    private val screenInteractive: () -> Boolean = { true },
    /** 定时任务（自动名片赞 / 定时自动踩踩）过期补触发钩子（零网络开销）。 */
    private val checkDailySchedulers: () -> Unit = {},
    /** 职业树读写网关（默认走 service.jobTree；单测可注入假网关）。 */
    private val jobTreeGateway: JobTreeGateway = service.jobTree,
    /** 当前运行配置的模式代号（开职业完成自动切挡时防误覆盖校验用）。 */
    private val modeEpoch: Long = 0L,
    /** 开职业达成目标后的自动切挡回调：(targetMode, expectedEpoch, reason) -> 是否成功切换。 */
    private val onCareerDone: (String, Long, String) -> Boolean = { _, _, _ -> false },
    /** 一键冲榜定榜完成后的自动切挡回调：(targetMode, expectedEpoch, reason) -> 是否成功切换。 */
    private val onRankDone: (String, Long, String) -> Boolean = { _, _, _ -> false },
    /** 纪念卡收集达成目标后的自动切挡回调：(targetMode, expectedEpoch, reason) -> 是否成功切换。 */
    private val onCardDone: (String, Long, String) -> Boolean = { _, _, _ -> false },
    /** 到点定时自动切回模式回调：(targetMode, expectedEpoch, reason) -> 是否成功切换。 */
    private val onTimedModeReturn: (String, Long, String) -> Boolean = { _, _, _ -> false },
    /** 关键状态更新时立即推快照（解锁成功、等待手动解锁等）。 */
    private val onStatusChanged: (String) -> Unit = {},
    /** 可选金币读取覆盖（默认读 service.readValues；单测可注入）。 */
    private val readCoinsForUnlock: (() -> Long?)? = null,
) {

    /** 同一拒绝码的连续被拒次数：跨 pending 周期保留（清了 pending 也接着数），开工成功或换码才清零。退避按它算。 */
    private var rejectCode = 0
    private var rejectStreak = 0
    /** 大小号联动运行时状态：强雇大号忙退避连段、保镖 PK 退避截止、场间节流戳与动态节流间隔。 */
    private var linkWorkBusyStreak = 0
    private var linkPkHireBackoffUntilMs = 0L
    private var linkPkGoldBackoffUntilMs = 0L
    private var linkPkGoldNeeded = 0L
    private var lastLinkPkHireAtMs = 0L
    private var lastLinkPkLoseAtMs = 0L
    internal var linkPkHireThrottleMs: Long = AccountLinkPolicy.PK_HIRE_THROTTLE_MIN_MS
    internal var linkPkLoseThrottleMs: Long = AccountLinkPolicy.PK_LOSE_THROTTLE_MIN_MS

    /** v2701 带某位好友查 `0x9fc2_0` 返回全不可执行（如对方宠物需照顾/状态异常）时的短冷却表，避免每轮重复撞墙。 */
    private val unplayableV2701HireUntilMs = LinkedHashMap<String, Long>()
    private fun cooledDownUnplayableHireUins(nowMs: Long = System.currentTimeMillis()): Set<String> {
        val prefix = "${currentOwnerKey()}:"
        val out = LinkedHashSet<String>()
        val it = unplayableV2701HireUntilMs.entries.iterator()
        while (it.hasNext()) {
            val (k, until) = it.next()
            if (until <= nowMs) {
                it.remove()
            } else if (k.startsWith(prefix)) {
                out += k.removePrefix(prefix)
            }
        }
        return out
    }
    private fun markHireUnplayableV2701(uin: String, nowMs: Long = System.currentTimeMillis()) {
        if (uin.isBlank()) return
        unplayableV2701HireUntilMs["${currentOwnerKey()}:$uin"] = nowMs + 5 * 60_000L
    }

    init {
        syncLinkProtectedUins()
    }

    private fun syncLinkProtectedUins() {
        val self = runCatching { service.selfUin() }.getOrDefault("")
        friends?.protectedPkUins = config.linkConfig.protectedPkUins(self)
    }

    /** 自指防呆检查：目标大号等于当前账号时自动熔断并挂 INFO 提醒（绝不推系统通知）。 */
    internal fun checkLinkSelfReference(): Boolean {
        val self = runCatching { service.selfUin() }.getOrDefault("")
        if (!config.linkConfig.isSelfReferencing(self)) {
            if (alerts.get(Alerts.LINK_WARN)?.incident?.startsWith("self_ref_") == true) {
                alerts.clear(Alerts.LINK_WARN)
            }
            return false
        }
        val msg = "大小号联动目标大号（${config.linkConfig.cleanMainUin}）与当前登录 QQ 相同，已自动熔断联动功能，请在设置里改为真正的大号 QQ。"
        alerts.set(Alerts.LINK_WARN, msg, Alerts.Level.INFO, incident = "self_ref_$self")
        log("🛡 $msg")
        return true
    }

    /** 判断指定目标大号今天是否已被确认达到被雇打工上限（跨天自动清零，盘中切换其他目标大号不串判）。 */
    internal fun isStrictWorkMainCappedToday(mainUin: String): Boolean =
        AccountLinkPolicy.isMainCappedToday(
            mainUin = mainUin,
            cappedMainUin = daily.workMainCappedUin(),
            legacyCappedFlag = daily.count(AccountLinkPolicy.KEY_WORK_MAIN_CAPPED) > 0,
        )

    /** 当前是否应启用强约束雇佣大号打工（冲榜模式、自指配置、及「大号达上限后按原计划跑」放行态均返回 null）。 */
    internal fun effectiveStrictWorkMainUin(): String? {
        val self = runCatching { service.selfUin() }.getOrDefault("")
        if (config.linkConfig.isSelfReferencing(self)) {
            checkLinkSelfReference()
            return null
        }
        if (!config.linkConfig.effectiveWorkHireOn(config.rankMode, self)) return null
        val mainUin = config.linkConfig.cleanMainUin
        if (config.linkConfig.workCapFallback && isStrictWorkMainCappedToday(mainUin)) return null
        return mainUin
    }

    internal fun linkCounters(): AccountLinkPolicy.DailyCounters = AccountLinkPolicy.DailyCounters(
        pkTotalToday = maxOf(policy?.dayCount("pk") ?: 0, daily.count("pk")),
        pkHireDone = daily.count(AccountLinkPolicy.KEY_PK_HIRE_DONE),
        pkHireContracts = daily.count(AccountLinkPolicy.KEY_PK_HIRE_CONTRACTS),
        pkGuardNeedCancel = daily.count(AccountLinkPolicy.KEY_PK_GUARD_NEED_CANCEL) > 0,
        pkHireAttempts = daily.count(AccountLinkPolicy.KEY_PK_HIRE_ATTEMPTS),
        pkHireCapped = daily.count(AccountLinkPolicy.KEY_PK_HIRE_CAPPED) > 0,
        pkLoseLosses = daily.count(AccountLinkPolicy.KEY_PK_LOSE_LOSSES),
        pkLoseAttempts = daily.count(AccountLinkPolicy.KEY_PK_LOSE_ATTEMPTS),
        pkLoseWinStreak = daily.count(AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK),
        pkLoseCapped = daily.count(AccountLinkPolicy.KEY_PK_LOSE_CAPPED) > 0,
        workHireDone = daily.count(AccountLinkPolicy.KEY_WORK_HIRE_DONE),
        workMainCapped = isStrictWorkMainCappedToday(config.linkConfig.cleanMainUin),
    )

    /** 距下一次联动 PK（雇大号 PK 或送败 PK）还需等待多少毫秒（Long.MAX_VALUE 表示今日无需唤醒）。 */
    internal fun linkPkWaitMs(nowMs: Long = System.currentTimeMillis()): Long {
        if (friends == null || !config.linkOn) return Long.MAX_VALUE
        if (config.rankMode && !config.rankPkOn) return Long.MAX_VALUE
        val self = runCatching { service.selfUin() }.getOrDefault("")
        val curGold = view.values?.gold?.toInt()
        if (linkPkGoldBackoffUntilMs > 0L && curGold != null && linkPkGoldNeeded > 0L && curGold >= linkPkGoldNeeded) {
            linkPkGoldBackoffUntilMs = 0L
            linkPkGoldNeeded = 0L
        }
        val localNow = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
        val act = AccountLinkPolicy.decidePkAction(
            config = config.linkConfig,
            selfUin = self,
            counters = linkCounters(),
            normalPkOn = config.effectivePkOn,
            normalPkMax = config.pkMaxPerDay,
            stamina = view.values?.hunger?.toInt(),
            clean = view.values?.clean?.toInt(),
            nowMs = nowMs,
            pkHireBackoffUntilMs = linkPkHireBackoffUntilMs,
            lastPkHireAtMs = lastLinkPkHireAtMs,
            lastPkLoseAtMs = lastLinkPkLoseAtMs,
            pkHireThrottleMs = linkPkHireThrottleMs,
            pkLoseThrottleMs = linkPkLoseThrottleMs,
            pkGoldBackoffUntilMs = linkPkGoldBackoffUntilMs,
            localHour = localNow.hour,
            localMinute = localNow.minute,
        )
        return when (act) {
            is AccountLinkPolicy.PkAction.CancelMainPkGuard,
            is AccountLinkPolicy.PkAction.HireMainPk,
            is AccountLinkPolicy.PkAction.LoseToMainPk,
            -> 0L
            is AccountLinkPolicy.PkAction.DeferNormalPk -> act.waitMs.coerceAtLeast(1_000L)
            is AccountLinkPolicy.PkAction.Wait -> act.waitMs.coerceAtLeast(1_000L)
            else -> Long.MAX_VALUE
        }
    }

    companion object {
        /** 冒险金币到顶的经验门槛：当日出过金币后连续这么多趟无金币判到顶（2026-10-16 全天自然最长连段 15 趟，取两倍）。 */
        private const val ADV_NOGOLD_STREAK = 30
        /** 照顾单轮最多连续补几次（一颗饼干/一块香皂只 +10，与 CareManager.careUntil 的 MAX_ACTIONS 同口径）。 */
        private const val CARE_MAX_ACTIONS = 30
        /** 同一族任务加成道具当日连续被拒多少次后自动跳过（防止如 135105 每天反复发几十次被拒写包）。 */
        internal const val ITEM_REJECT_LIMIT = 3
        /** 长任务中途复查间隔：恢复 5 分钟，兼顾实时杂事/福袋/提前召回检测与低开销。 */
        private const val RECHECK_MS = 5 * 60_000L
        /** 长任务中途重判降效的间隔（15 分钟，且已确认疲劳后当天不再重复刷目录；进程级时间戳，重建 runner 不清零）。 */
        private const val PAY_RECHECK_MS = 15 * 60_000L
        @Volatile private var lastPayRecheckGlobal = 0L
        /** 低心情穿插短冒险恢复心情的最小冷却（30 分钟），避免整天被冒险霸占。 */
        internal const val MOOD_ADV_COOLDOWN_MS = 30 * 60_000L
        @Volatile internal var lastMoodAdvAt = 0L
        /** 冲榜模式：距到期结算 ≤ 90s 内禁跑杂事与顺带 PK，避免锁住 TICK_LOCK 拖延准点结算。 */
        internal const val RANK_PRESETTLE_GUARD_MS = 90_000L
        /** 冲榜模式：距到期结算不足 10 分钟时不新排周期杂事唤醒，保全系统 AllowWhileIdle 9 分钟 Doze 配额。 */
        internal const val RANK_DOZE_PROTECT_MS = 10 * 60_000L
        /** 冲榜模式：到期结算唤醒抖动上限（ms）。 */
        internal const val RANK_SETTLE_JITTER_CAP_MS = 300L
        /** 冲榜模式：首轮照顾直接一步补齐 45m 任务耗量，消除开工前二次 pre-care。 */
        internal const val RANK_CARE_STAMINA_TARGET = 75
        internal const val RANK_CARE_CLEAN_TARGET = 72
        private const val CODE_SETTLE_NOT_READY = 135004
        internal const val SETTLE_135004_RETRY_MS = 2_000L

        /** 计算每轮首段照顾目标（极致冲榜一步补至 75/72 省去后续二次预补给；常规冲榜与日常口径不变）。 */
        internal fun initialCareTargets(config: RunnerConfig): Pair<Int, Int> {
            val feed = when {
                config.feedFullOn -> 100
                config.effectiveRankTurbo -> maxOf(config.effectiveStaminaFloor, RANK_CARE_STAMINA_TARGET)
                else -> config.effectiveStaminaFloor
            }
            val clean = if (config.effectiveRankTurbo) {
                maxOf(config.effectiveCleanFloor, RANK_CARE_CLEAN_TARGET)
            } else {
                config.effectiveCleanFloor
            }
            return feed to clean
        }

        /** 冲榜模式在到期前 90s 禁区内屏蔽 busy 辅助任务，确保准点结算不被抢占。 */
        internal fun shouldSuppressBusyAuxInRank(rankMode: Boolean, remainToSettleMs: Long): Boolean =
            rankMode && remainToSettleMs <= RANK_PRESETTLE_GUARD_MS

        /** 冲榜自有任务最后 10 分钟跳过中间周期唤醒（recheck/coinbag/spark），保护 Doze AllowWhileIdle 配额给结算。 */
        internal fun shouldSkipIntermediateWakeForDoze(
            rankMode: Boolean,
            isMine: Boolean,
            settleWallMs: Long,
            candidateWakeAtMs: Long,
            wakeTag: String,
        ): Boolean {
            if (!rankMode || !isMine) return false
            if (wakeTag != "recheck" && wakeTag != "coinbag" && wakeTag != "spark") return false
            return (settleWallMs - candidateWakeAtMs) < RANK_DOZE_PROTECT_MS
        }

        /** 到期结算唤醒标签：冲榜用 `rank-settle`（供 AlarmScheduler 降容差至 1s 并升级强力闹钟）。 */
        internal fun settleWakeTag(rankMode: Boolean): String = if (rankMode) "rank-settle" else "settle"

        /**
         * 计算开工前需要把体力/清洁预补到的目标值：
         * 防止开工前只补到地板（如 50），随后派一趟耗 40 体力 / 25 清洁的长任务导致中途跌到 10~20。
         * 封顶 95（除非用户显式开了「饱食不足马上喂」要求喂满 100），避免浪费最后一点补给。
         */
        internal fun preTaskCareTargets(
            staminaFloor: Int,
            cleanFloor: Int,
            feedFullOn: Boolean,
            staminaCost: Int,
            cleanCost: Int,
        ): Pair<Int, Int> {
            val needFeed = if (feedFullOn) 100 else maxOf(staminaFloor, (staminaFloor + staminaCost.coerceAtLeast(0)).coerceAtMost(95))
            val needClean = maxOf(cleanFloor, (cleanFloor + cleanCost.coerceAtLeast(0)).coerceAtMost(95))
            return needFeed to needClean
        }

        /**
         * 服务端显式返回 `ownerNeedCare=true` 时的强制补给目标（破除低地板下「当前 >= 地板+消耗 → 拒不照顾 → 死循环稍作休息」）：
         * - 哪项低于 80 就先补到至少 80（不浪费已 ≥80 的另一项）；
         * - 若两项均已 ≥80 仍被服务端判需照顾，则把较低一项（或相等时两项）向上再推 +10（封顶 95）。
         */
        internal fun serverCareTargets(
            currentStamina: Int,
            currentClean: Int,
            baseNeedFeed: Int,
            baseNeedClean: Int,
        ): Pair<Int, Int> {
            if (currentStamina < 80 || currentClean < 80) {
                val feed = if (currentStamina < 80) maxOf(baseNeedFeed, 80).coerceAtMost(95) else baseNeedFeed
                val clean = if (currentClean < 80) maxOf(baseNeedClean, 80).coerceAtMost(95) else baseNeedClean
                return feed to clean
            }
            val feed = if (currentStamina <= currentClean) maxOf(baseNeedFeed, (currentStamina + 10).coerceAtMost(95)) else baseNeedFeed
            val clean = if (currentClean <= currentStamina) maxOf(baseNeedClean, (currentClean + 10).coerceAtMost(95)) else baseNeedClean
            return feed to clean
        }

        /**
         * 距离今日 24:00 还剩多少可用分钟（扣除结算缓冲，防止长任务跨零点白白占用次日满档窗口）。
         */
        internal fun remainingMinutesToMidnight(nowMinOfDay: Int, bufferMin: Int = 5): Int =
            (24 * 60 - nowMinOfDay.coerceIn(0, 24 * 60) - bufferMin).coerceAtLeast(0)

        /**
         * 学习与打工本身耗时较长，正常结算后直接在同一轮 tick 无缝衔接下一轮，不再插 `task-gap` 唤醒
         * （避免 Android Doze 把 10~20s 短间隔拖成 2~5 分钟空窗）；短冒险、天气召回、结算被拒仍保留间隔。
         */
        internal fun shouldSkipTaskGap(lastEndKind: String): Boolean =
            lastEndKind == "study" || lastEndKind == "work"

        /**
         * 从当前故事进度背包（`0x975f_1`）与商城兜底列表（`0x9bd5_1`）中筛选可用加成道具候选（纯函数，可单测）。
         * 严格剔除加速沙漏与打工委托刷新券（357/6），防止 0x9bd5_1 兜底列表把刷新券当饮料反复试喝触发熔断。
         */
        internal fun selectUsableTaskItems(
            fromProgress: List<io.github.juwanhwang.autoqqpet.pet.ItemStack>,
            fromMall: List<io.github.juwanhwang.autoqqpet.pet.ItemStack>,
            family: Long,
        ): List<io.github.juwanhwang.autoqqpet.pet.ItemStack> {
            val cleanProgress = fromProgress.filterNot { io.github.juwanhwang.autoqqpet.pet.parse.Parsers.isNonBoostItem(it) }
            val primary = cleanProgress.filter { it.family == family && it.count > 0L && it.itemId > 0L && it.usable }
            if (primary.isNotEmpty()) return primary
            val fallbackProgress = cleanProgress.filter { it.family == family && it.count > 0L && it.itemId > 0L }
            if (fallbackProgress.isNotEmpty()) return fallbackProgress
            return fromMall.filter {
                it.family == family && it.count > 0L && !io.github.juwanhwang.autoqqpet.pet.parse.Parsers.isNonBoostItem(it)
            }.sortedWith(compareByDescending<io.github.juwanhwang.autoqqpet.pet.ItemStack> { it.itemId > 0L }.thenByDescending { it.count })
        }
        /** 全局 tick 锁：改设置重建出的新 runner 也受它管（真机 2026-10-11 并发双计）。 */
        private val TICK_LOCK = java.util.concurrent.locks.ReentrantLock()
        /** 有请求在锁忙时被丢弃过（R2：只留一个标记，由驱动方排一次补跑）。 */
        @Volatile private var droppedWhileBusy = false
        fun consumeDropped(): Boolean = droppedWhileBusy.also { droppedWhileBusy = false }
        private const val KEY_PAY_TIRED_NOTICE = "pay-tired-notice"
        /** 设置页/快照读的“当下是否判疲劳”实时键（每轮覆写，不能与一次性提醒键混用）。 */
        const val KEY_PAY_TIRED_NOW = "pay-tired"
        private const val KEY_FEE_ALERT = "sch-fee-alert"
        /** 短冒险（≤5 分钟）判定。 */
        const val SHORT_ADV_SEC = 300L
        /** 天色不对第一次检查点（条目在出发后约 5 秒出现，多留 1.5 秒余量）；之后的重试节奏见 [WeatherCheckPlan]。 */
        private const val WEATHER_CHECK_AFTER_MS = WeatherCheckPlan.FIRST_AFTER_MS
        /** 写命令未确认后的核对：读几次、间隔多久（D3/D4）。 */
        private const val VERIFY_TRIES = 2
        private const val VERIFY_GAP_MS = 6_000L
        /** 外部任务详情只读一次（storyId → 名称/开始秒）。 */
        private val externalInfo = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
        /** 出门记录对账间隔（B3：今日计数以服务器流水为准补齐）。 */
        private const val HISTORY_SYNC_MS = 30 * 60_000L
        @Volatile private var lastHistorySync = 0L
        internal fun resetHistorySyncForTest() { lastHistorySync = 0L }
        /** 短冒险节奏（D5/D6）：进程级，跨 runner 重建保留。 */
        internal val pace = ShortAdventurePace()

        /**
         * 结算结果的处置分界：只有服务器明确拒绝（[PetResult.Rejected]）才算“未结算成功、不许记账”；
         * 回包为空/未确认（[PetResult.Unverified]）不算拒绝，仍走原有明细读取路径确认。
         */
        internal fun settleRejection(r: PetResult<*>?): PetResult.Rejected? = r as? PetResult.Rejected

        internal data class SettleDuration(val actualSec: Long, val earlyEnd: Boolean, val abortedEarly: Boolean)

        /**
         * 计算结算/结案时的实际有效时长与是否属于提前结束（例如用户在 QQ 中手动召回 4h 打工）。
         *  - [deductedSec] > 0（模块自动或用户手动使用加速沙漏）：只要已到扣减后的预期完工窗口（误差 ≤60s），
         *    一律豁免早退误判，返回标称时长且 `earlyEnd=false, abortedEarly=false`；
         *  - [earlyEnd]：正在等待的任务在预期到期前超过 60 秒即已结束/消失；
         *  - [actualSec]：提前结束时按 `nowMs - startMs` 实算（夹在 `1..nominalSec`），正常到期沿用标称时长；
         *  - [abortedEarly]：标称 ≥10 分钟且实际耗时不足一半的提前结束，判为提前召回/取消（不计完成与步进度）。
         */
        internal fun resolveSettleDuration(
            nominalSec: Long,
            pendEndMs: Long,
            startMs: Long,
            nowMs: Long,
            isPending: Boolean,
            deductedSec: Long = 0L,
        ): SettleDuration {
            val nom = nominalSec.coerceAtLeast(0L)
            val deducted = deductedSec.coerceAtLeast(0L)
            if (deducted > 0L) {
                val effExpectedSec = (nom - deducted).coerceAtLeast(0L)
                val effStart = when {
                    startMs > 0L -> startMs
                    pendEndMs > 0L -> pendEndMs - effExpectedSec * 1000L
                    else -> 0L
                }
                val elapsedSec = if (effStart > 0L && nowMs > effStart) (nowMs - effStart) / 1000L else effExpectedSec
                val reachedByEnd = pendEndMs > 0L && nowMs >= pendEndMs - 60_000L
                val reachedByDeducted = effExpectedSec <= 60L || elapsedSec >= (effExpectedSec - 60L).coerceAtLeast(0L)
                if (reachedByEnd || reachedByDeducted) {
                    return SettleDuration(nom, earlyEnd = false, abortedEarly = false)
                }
            }
            val earlyEnd = isPending && pendEndMs > 0L && nowMs < pendEndMs - 60_000L
            if (!earlyEnd) return SettleDuration(nom, earlyEnd = false, abortedEarly = false)
            val effStart = when {
                startMs > 0L -> startMs
                nom > 0L -> pendEndMs - nom * 1000L
                else -> 0L
            }
            val cap = nom.coerceAtLeast(1L)
            val actual = if (effStart > 0L && nowMs > effStart) ((nowMs - effStart) / 1000L).coerceIn(1L, cap) else 1L
            val aborted = nom >= 600L && actual < nom / 2L
            return SettleDuration(actual, earlyEnd = true, abortedEarly = aborted)
        }

        /**
         * 判断结算后是否应触发激励广告：
         * - 打工（`tag == "work"`）：受 [workAdOn] 控制，走 `rewardType=60`；
         * - v2701 新版学习（`tag == "study" && storyId.startsWith("6100_10_")`）：受 [studyAdOn] 控制，走 `rewardType=63`；
         * - 旧版学习（`6100_<uuid>`）、冒险、PK 与过期旧任务一律跳过。
         */
        internal fun shouldWatchSettleAd(
            storyId: String,
            tag: String,
            stale: Boolean,
            workAdOn: Boolean,
            studyAdOn: Boolean,
        ): Boolean {
            if (stale || storyId.isBlank()) return false
            return when (tag) {
                "work" -> workAdOn
                "study" -> studyAdOn && storyId.startsWith("6100_10_")
                else -> false
            }
        }

        /**
         * 天气召回实际耗时秒数：优先取服务端 `elapsedSeconds`；当 `durationSeconds <= 0` 或算出 `<= 0` 时，
         * 回退按 `(nowMs - dispatchedAtMs) / 1000L` 计算并至少取 `1L`，确保 `attachOutcome` 绝不会因 `seconds <= 0` 静默跳过打「结」标。
         */
        internal fun resolveWeatherRecallSeconds(
            durationSeconds: Long,
            elapsedSeconds: Long,
            dispatchedAtMs: Long,
            nowMs: Long = System.currentTimeMillis(),
        ): Long {
            val fromServer = if (durationSeconds > 0L) elapsedSeconds else 0L
            if (fromServer > 0L) return fromServer
            val fromClock = if (dispatchedAtMs > 0L) (nowMs - dispatchedAtMs) / 1000L else 0L
            return fromClock.coerceAtLeast(1L)
        }

        private val VALID_NON_CAREER_MODES = setOf("preset", "auto", "only", "custom", "mix", "work")

        /** 解析开职业完成后的切回目标模式（绝不回到 `"career"`，兜底 `"auto"`）。 */
        internal fun resolveAfterDoneMode(afterDone: String, prevMode: String): String = when (afterDone) {
            "prev" -> prevMode.takeIf { it in VALID_NON_CAREER_MODES } ?: "auto"
            in VALID_NON_CAREER_MODES -> afterDone
            else -> "auto"
        }

        /** 按配置构建职业自动解锁策略（`career` 模式下顺带优先排列冲刺目标节点）。 */
        internal fun buildJobUnlockPolicy(
            config: RunnerConfig,
            tree: JobTree? = null,
            preferredKeys: List<String> = emptyList(),
        ): JobAutoUnlocker.Policy {
            val targetKeys = if (config.careerMode) {
                CareerPlanner.targetNodeKeys(config.careerTarget, tree)
            } else {
                emptySet()
            }
            val pref = if (preferredKeys.isNotEmpty()) preferredKeys else targetKeys.toList()
            return JobAutoUnlocker.Policy(
                enabled = config.jobAutoUnlockOn,
                scope = config.jobAutoUnlockScope,
                goldReserve = config.goldReserve,
                maxSingleCost = config.jobUnlockMaxSingle,
                maxDailyCost = config.jobUnlockMaxDaily,
                targetKeys = targetKeys,
                preferredKeys = pref,
            )
        }
    }

    /** 每次现建（很便宜）：PK 是否可选要看当日 PK 次数，满了就别再提 PK（否则会每 20s 空转一次“已达上限”）。 */
    private val planner: DayPlanner get() = DayPlanner(
        config.targetAttr,
        studyAttrOrder = if (config.balancedStudy) StudyRotation.orderFrom(daily.studyRotationNext()) else emptyList(),
        config.goldReserve, config.staminaFloor, config.cleanFloor,
        pkEnabled = config.effectivePkOn && friends != null && io.github.juwanhwang.autoqqpet.pet.Caps.allows(policy?.dayCount("pk") ?: 0, config.pkMaxPerDay),
        goldPerAttr = config.goldPerAttr, workFirst = config.workFirst,
        // 冒险时速的分母用最近几天实测的每趟真实耗时（每次现建正好每轮刷新，样本攒够自动生效）
        learnedTripMinutes = daily.adventureTripMinutesByName(),
    )
    private val care = CareManager(service, daily, config.autoBuySupplies, log,
        { alerts.set(Alerts.CARE_BLOCKED, it) }, soapPrice = config.soapPrice, fastSettle = config.effectiveRankTurbo)
    /** 最近一次成功读通 `story.status()` 的时间（用于冲榜 10s 内免重复探活读包）。 */
    private var lastStatusReadOkAt: Long = 0L
    /** 冲榜后置任务标记：结算→开工黄金路径暂挂，待下一单发出后立即在任务进行中执行，零阻塞衔接。 */
    private var pendingDeferredOwnCoinBag: Boolean = false
    private var pendingDeferredUnlockTag: String = ""
    private var pendingDeferredHistorySync: Boolean = false
    private var pendingDeferredChores: Boolean = false
    /** 结算遇 135004 重试前的休眠函数（单测可注入空实现）。 */
    internal var settleRetrySleep: (Long) -> Unit = { ms ->
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
    /** v2701 委托刷新与加速沙漏节流/退避休眠函数（单测可注入空实现）。 */
    internal var v2701Sleep: (Long) -> Unit = { ms ->
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
    private var lastHourglassSendAtMs: Long = 0L
    private var lastHourglassSkipLogKey: String = ""
    /** 疲劳后补修未结课课程缓存（按 owner+day+attrFilter 隔离）：记录已确认全结课的 `(stage, grade)` 与上次命中目标，减少重复读包。 */
    private var fatigueStudyCacheScope: String = ""
    private val fatigueStudyDoneGrades = HashSet<Pair<Int, Int>>()
    /** 仅含「未解锁前置未结课」的年级暂缓集合：本轮跳过不刷包，一旦任意课程打到结课最后一节（remaining<=1）自动清空重扫。 */
    private val fatigueStudyLockedOnlyGrades = HashSet<Pair<Int, Int>>()
    private var fatigueStudyLastTarget: Pair<Int, Int>? = null
    private var fatigueStudyAllClearUntilMs: Long = 0L
    /** 纪念册收集运行时状态：不指定职业/学园时记住上次命中目标（粘性减少读包），按账号隔离，以及疲劳刷纪念册全部集齐后的 30m 冷却。 */
    private var cardStickyOwner: String = ""
    private var cardLastCareerType: Long = 0L
    private var cardLastStudyTarget: Pair<Int, Int>? = null
    private var fatigueCardCacheScope: String = ""
    private var fatigueCardAllClearUntilMs: Long = 0L

    private fun ensureCardStickyOwner() {
        val owner = currentOwnerKey()
        if (owner.isNotEmpty() && cardStickyOwner != owner) {
            if (cardStickyOwner.isNotEmpty()) {
                cardLastCareerType = 0L
                cardLastStudyTarget = null
            }
            cardStickyOwner = owner
        }
    }
    private val catalogReader = CatalogReader(
        service = service,
        daily = daily,
        config = config,
        log = log,
        cache = jobCache,
        onV2701Detected = { view.v2701Enabled = true },
        onV2701WorkCatalog = { wcat -> view.noteV2701Catalog(wcat.freeRefreshLeft, wcat.refreshTicketCount) },
        isV2701Confirmed = { view.v2701Enabled },
    )
    private val recall = RecallGuard(service, daily, config, alerts, view, log)
    internal val jobUnlocker = JobAutoUnlocker(
        gateway = jobTreeGateway,
        store = daily,
        readCoins = {
            readCoinsForUnlock?.invoke() ?: PetResult.read { service.readValues() }.getOrNull()?.let { v ->
                view.noteValues(v)
                noteGoldObserved(v.gold.toInt())
                v.gold.toLong()
            }
        },
        onCatalogChanged = { reason -> CatalogReader.invalidate(reason) },
        log = log,
    )
    private val chores = SideTasks(
        service, daily, friends, config, view, alerts, log,
        jobUnlocker = jobUnlocker,
        onJobUnlocked = { report ->
            onStatusChanged("已解锁 ${report.unlocked.joinToString("、") { it.name }}")
        },
        jobTreeGateway = jobTreeGateway,
    )
    private var lastCareerRetryMsg = ""
    private var lastCareerRetryLogAt = 0L
    private var lastCareerPreviewFailAt = 0L
    private var lastCareerPreviewFailOwner = ""
    /** 周日蓄力期已读目录算出的精确卡分起跑缓存（避免 10 小时每 5 分钟重复刷学工目录包）。 */
    private data class RankPrepCache(
        val owner: String,
        val track: RankPlanner.Track,
        val epochDay: Int,
        val launchMin: Int,
        val taskName: String,
        val durationMin: Int,
    )
    private var rankPrepCache: RankPrepCache? = null

    private fun scheduleLibrary(): io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary =
        io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary.parse(liveScheduleJson().ifBlank { config.scheduleJson })

    private fun activeCustomPlan(): io.github.juwanhwang.autoqqpet.pet.NamedSchedule =
        scheduleLibrary().resolveActivePlan(daily.schedulePlanId())

    private fun effectiveSchedule(snap: Snapshot? = null): Schedule = when {
        config.presetMode -> {
            val doableCareers = snap?.jobs?.filter { it.canDo && it.durationMin > 0 }?.map { it.careerType }?.toSet().orEmpty()
            val resolvedCareer = Schedule.resolvePresetCareer(config.presetSchedule, config.workCareerType, doableCareers)
            if (snap != null && config.presetSchedule == Schedule.PRESET_POINTS_SAFE && config.workCareerType > 0L && resolvedCareer == 0L) {
                log("⚠️ 最优排班指定职业 type=${config.workCareerType} 当前不可用，本轮回退全职业横比")
            }
            Schedule.presetSchedule(
                key = config.presetSchedule,
                studyAttr = if (config.balancedStudy) "均衡" else attrCn(config.targetAttr),
                workCareer = resolvedCareer,
            )
        }
        else -> activeCustomPlan().schedule
    }
    private val schedule: Schedule get() = effectiveSchedule()
    private val scheduleActive: Boolean get() = (config.scheduleMode || config.presetMode) && schedule.usable
    private var activeStep: Step? = null

    // ———— 唤醒 ————
    private var armed = false
    private fun arm(delayMs: Long, tag: String) = armAt(System.currentTimeMillis() + delayMs, tag)
    private fun armAt(wallMs: Long, tag: String, maxWallMs: Long = Long.MAX_VALUE) {
        armed = true
        val now = System.currentTimeMillis()
        val baseDelay = (wallMs - now).coerceAtLeast(0L)
        val jitter = when {
            config.rankMode && (tag == "rank-exact" || tag == "rank-launch") -> 0L
            config.effectiveRankTurbo && (tag == "settle" || tag == "rank-settle") ->
                HumanJitter.forWake("settle", baseDelay).coerceAtMost(RANK_SETTLE_JITTER_CAP_MS)
            else -> HumanJitter.forWake(tag, baseDelay)
        }
        val targetMs = (wallMs + jitter).coerceAtMost(maxWallMs)
        // 火花“今晚熄灭”或“定时切回模式”时刻比这次唤醒早 → 唤醒对齐到最早的那个时刻（不新增驱动源）
        val sparkHint = runCatching { chores.wakeHint() }.getOrDefault(0L)
        val returnHint = config.pendingTimedReturnAt(now)
        var bestMs = targetMs
        var bestTag = tag
        if (sparkHint > now && sparkHint < bestMs) {
            bestMs = sparkHint
            bestTag = "$tag+spark-tonight"
        }
        if (returnHint > now && returnHint < bestMs) {
            bestMs = returnHint
            bestTag = "$tag+mode-return"
        }
        scheduler.scheduleAt(bestMs, bestTag)
    }

    /**
     * 结案时按「上一件结案时刻 + 任务间隔」精确排一次唤醒（与天色不对检查点同一套 armAt 机制），
     * 唤醒即走决策派发。结案那一笔就钉住时刻，不只靠本轮后段的间隔检查接力——天气召回原来
     * 只排固定 6 秒、还要再等一轮才轮到间隔检查，设 5 秒实际常拖到十几秒（2026-10-19 真机）。
     * 没设间隔 / 还没有结案时刻 → 不排，返回 false，调用方走原有兜底。
     */
    private fun armTaskGapWake(): Boolean {
        if (shouldSkipTaskGap(daily.lastTaskEndKind())) return false
        val at = TaskGapWake.atMillis(daily.lastTaskEnd(), config.effectiveTaskGapSec) ?: return false
        armAt(at, "task-gap")
        return true
    }

    // ———— “连不上”判定（R4：只看读请求；整轮读全挂才算坏轮；连续 2 轮告警，连续 3 轮自动停止托管）————
    private val net = NetHealth(threshold = 2, stopThreshold = NetHealth.DEFAULT_STOP_THRESHOLD)
    private val loginGuard = LoginGuard()
    val networkStaleAt: Long get() = net.staleAt
    val offlineStopped: Boolean get() = net.stopped
    internal fun networkHealthSnapshot(): Pair<Int, Long> = net.snapshot()
    internal fun restoreNetworkHealth(fails: Int, staleAt: Long) = net.restore(fails, staleAt)
    fun resetNetworkHealth() { net.reset(); loginGuard.reset() }

    /** 最近一次的降效档位（dry-run `plan` 复用，避免两套口径）。 */
    @Volatile var lastPenalizedSubs: Set<Long> = emptySet(); private set
    private var lastPayNotes: List<String> = emptyList()
    private var lastSettingsPull = 0L
    private var lastCatalogPush = 0L
    private var lastCatalogPushV2701 = false

    fun scheduleStatus(): String {
        if (!scheduleActive) return ""
        val base = daily.scheduleStatus(schedule.steps)
        if (config.presetMode) return base
        val lib = scheduleLibrary()
        return if (lib.plans.size > 1) "【${lib.resolveActivePlan(daily.schedulePlanId()).name}】$base" else base
    }

    /**
     * @return 本次 tick 简述（格式见 [TickStatus]）。整体兜底：任何分支都必定排下一次唤醒，绝不静默停摆。
     *
     * 并发（R2）：已有一轮在跑就**丢弃本次**并留一个“跑完再补一次”的标记（[consumeDropped]），绝不排队接着跑。
     * 正常路径上 [io.github.juwanhwang.autoqqpet.hook.TickDriver] 的闸门已经挡掉了重复请求，这里是第二道保险。
     */
    fun tick(): String {
        if (!TICK_LOCK.tryLock()) {
            droppedWhileBusy = true
            log("⏭ 并发 tick：已有一轮在跑，本次丢弃（跑完补一次）")
            return TickStatus.skipped("已有一轮在跑")
        }
        try {
            armed = false
            view.lastTickAt = System.currentTimeMillis()
            // 二次确认掉线检测：未登录时绝不发任何 OIDB 请求；首次命中先等 ~60s 复检（过滤冷启动/切号/重连瞬态），连续 2 次未登录才停机
            if (!service.isLoggedIn()) {
                val confirmedOffline = loginGuard.onCheck(loggedIn = false)
                if (!confirmedOffline) {
                    view.noteActivity("waiting", "QQ 暂未就绪（登录复检 ${loginGuard.streak}/${loginGuard.confirmStrikes}），60 秒后复检")
                    log("⚠️ 检测到 QQ 暂未处于已登录态（第 ${loginGuard.streak}/${loginGuard.confirmStrikes} 次，可能正在冷启动/切号/重连），不发包，60 秒后复检")
                    arm(LoginGuard.RECHECK_DELAY_MS, "login-recheck")
                    return TickStatus.netRetry("login-recheck")
                }
                scheduler.cancel()
                armed = true
                view.noteActivity("offline", TickStatus.OFFLINE_STOP_TEXT)
                log("🛑 连续 ${loginGuard.streak} 次检测到 QQ 未登录：${TickStatus.OFFLINE_STOP_TEXT}")
                return TickStatus.OFFLINE_STOPPED
            }
            loginGuard.onCheck(loggedIn = true)
            val tickUin = io.github.juwanhwang.autoqqpet.pet.DailyStore.normalizeUin(runCatching { service.selfUin() }.getOrDefault(""))
            val prevDailyUin = daily.currentAccountUin()
            if (tickUin.isNotEmpty() && daily.switchAccount(tickUin) && prevDailyUin.isNotEmpty()) {
                service.session.clearBinding()
                view.resetForAccountSwitch(tickUin)
                CatalogReader.invalidate("tick_account_switch")
                log("🔄 本轮 tick 检测到账号切换（$prevDailyUin → $tickUin），已切入独立日账本")
            }
            val io0 = io.github.juwanhwang.autoqqpet.pet.IoStats.snap()
            var netish = false
            val r = try {
                tickInner()
            } catch (t: Throwable) {
                netish = NetHealth.looksNet(t.message)
                view.noteError(t.message ?: t.javaClass.simpleName)
                if (netish) {
                    // 读超时：不是“出错”，是“这一下没读到”。部分读成功（会话活着）→ 30s 后再走；整轮都没读到 → 60s
                    val io = io.github.juwanhwang.autoqqpet.pet.IoStats.snap() - io0
                    val wait = if (io.readOk > 0) 30_000L else 60_000L
                    view.noteActivity("waiting", "读超时，${wait / 1000}s 后重试")
                    log("⏱ 读请求没回来（${t.message?.take(60)}；本轮读成功 ${io.readOk} 次/失败 ${io.readFail} 次），${wait / 1000}s 后重试")
                    arm(wait, "net-retry")
                    TickStatus.netRetry(t.message)
                } else {
                    view.noteActivity("error", "出错，60s 后重试")
                    log("⏱ tick 异常(60s后重试): ${t.message}")
                    arm(60_000, "err")
                    TickStatus.error(t.message)
                }
            }
            val io = io.github.juwanhwang.autoqqpet.pet.IoStats.snap() - io0
            val bad = NetHealth.isBadRound(io.readOk, io.readFail, notReady = r.startsWith("not-ready"))
            if (net.round(bad)) log("📵 连续 ${net.fails} 轮读请求全部没回来，疑似 QQ 会话/网络断了")
            if (io.writeEmpty + io.writeTimeout > 0) log("ℹ️ 本轮写请求空回包 ${io.writeEmpty} 次 / 无回包 ${io.writeTimeout} 次（不计入连不上判定）")
            if (bad) {
                val loggedOut = runCatching { service.selfUin().isBlank() }.getOrDefault(false)
                if (net.stopped || (loggedOut && net.fails >= 2)) {
                    scheduler.cancel()
                    armed = true
                    view.noteActivity("offline", TickStatus.OFFLINE_STOP_TEXT)
                    log("🛑 连续 ${net.fails} 轮 QQ 请求全部失败${if (loggedOut) "（未检测到登录账号）" else ""}：${TickStatus.OFFLINE_STOP_TEXT}")
                    return TickStatus.OFFLINE_STOPPED
                }
                // 失败退避（90~110s → 180~210s），避免 QQ 掉线或风控边缘时反复 60s 高频重试
                val backoff = NetHealth.retryBaseDelayMs(net.fails) + kotlin.random.Random.nextLong(5_000L, 25_000L)
                view.noteActivity("waiting", "请求失败（${net.fails}/${net.stopThreshold}），${backoff / 1000}s 后重试")
                log("⏳ 连续失败第 ${net.fails}/${net.stopThreshold} 轮，退避 ${backoff / 1000}s 后重试")
                arm(backoff, "net-retry")
            }
            if (!armed) { log("⚠️ 本次 tick 未排下次唤醒($r)，兜底 60s 后再走一轮"); arm(60_000, "fallback") }
            return r
        } finally {
            TICK_LOCK.unlock()
        }
    }

    /** 上一轮的暂停原因（只在进入/切换暂停时写一条日志，免得整夜每分钟刷一行）。 */
    private var lastPauseText = ""

    private fun tickInner(): String {
        // 定时自动切回模式：到达设定时刻立即切回目标模式并由新模式继续本轮调度（不发额外系统通知）。
        val dueReturnMode = config.timedModeReturnDue(System.currentTimeMillis())
        if (dueReturnMode != null) {
            val switched = onTimedModeReturn(dueReturnMode, modeEpoch, "已到定时切回时刻")
            if (switched) {
                armed = true
                return "timed-mode-return:$dueReturnMode"
            }
        }
        // PAUSE（#11）：息屏/夜间暂停命中时本轮不发任何包——连 READY 的读也不发，只在本地排下一次唤醒。
        // 暂停不丢活：到期结算与断点恢复本来就能吃数小时延迟（到期不领也到账、明细与流水事后可对），
        // 恢复后的第一轮就按 SETTLE/认领路径把暂停期间到期的任务续上。
        val pause = PauseGate.check(config.effectiveScreenPauseOn, config.effectiveNightPauseOn, config.nightPauseStartMin, config.nightPauseEndMin, screenInteractive(), java.time.LocalDateTime.now())
        if (pause != null) {
            view.noteActivity("paused", pause.text)
            if (lastPauseText != pause.text) { log("⏸ ${pause.text}"); lastPauseText = pause.text }
            arm(pause.armMs, "paused")
            return "paused:${pause.text}"
        }
        lastPauseText = ""

        // READY
        val ready = PetResult.read { service.ensurePetId() }
        if (!ready.ok) {
            log("⚠️ 未就绪(读资料失败): ${ready.describe()}")
            view.noteActivity("not_ready", "等待 QQ 就绪"); arm(60_000, "notready"); return "not-ready"
        }
        // 顺手检查独立定时任务（名片赞/定时踩踩）是否被系统 Doze 延迟漏触发（本地检查、零发包）
        runCatching { checkDailySchedulers() }
        syncLinkProtectedUins()
        checkLinkSelfReference()

        val (storyReadOk, story) = readCurrentStory()
        if (storyReadOk) lastStatusReadOkAt = System.currentTimeMillis()
        // 开工登记丢了的先领回（认领在窗口内、种类对得上就是自家刚开的那份），领回后 isMine 自然为真
        if (story != null && story.remainingSeconds > 0 && !recall.isMine(story)) claimBackIfOurs(story)
        if (story != null && story.remainingSeconds > 0) {
            view.noteStory(story, recall.isMine(story))
        } else if (storyReadOk) {
            // 服务器明确返回空闲或仅残余 remainingSeconds==0 的已结束/已召回记录：绝不写回 view.story，并标记确认空闲
            view.noteStoryIdleConfirmed()
        }
        if (story != null && story.remainingSeconds > 0 && !recall.isMine(story)) describeExternal(story)

        // RECALL
        when (val o = recall.handle(story)) {
            is RecallGuard.Outcome.Recalled -> {
                // 被雇召回 = 提前结束：若已确认被雇佣则标记独立「被雇」不计入自家学工与疲劳；否则按实际耗时记自家打工
                if (o.ok && story != null) {
                    val isHired = daily.isConfirmedHired(story.storyId) ||
                        (externalInfo[story.storyId]?.first?.contains("被雇佣") == true)
                    if (isHired) {
                        val startMs = if (story.startedAt > 0L) story.startedAt * 1000L
                        else System.currentTimeMillis() - story.elapsedSeconds * 1000L
                        if (!daily.inLedger(story.storyId) && story.elapsedSeconds > 0L) {
                            daily.noteSettledUncounted(story.storyId, "work", startMs, story.elapsedSeconds, hiredOut = true)
                        } else {
                            daily.noteDone(story.storyId, "work", story.elapsedSeconds)
                            daily.markLedgerHired(story.storyId)
                        }
                    } else {
                        daily.noteDone(story.storyId, "work", story.elapsedSeconds)
                    }
                }
                // 与天气召回同一条展示写回路径：结案当场切走旧趟倒计时，别残留到下一轮
                if (o.ok) view.noteRecalled("🔄 被雇的活已召回，重新出发")
                arm(6_000, "after-recall"); return "recalled:${o.storyId}"
            }
            is RecallGuard.Outcome.WaitUntil -> { ensureCareerPreviewIfNeeded(); ensureRankPreviewIfNeeded(); armAt(o.atMillis, "recallcheck"); bypassPk(); return "recall-wait:${o.storyId}" }
            RecallGuard.Outcome.None -> Unit
        }

        // BUSY
        if (story != null && story.remainingSeconds > 0) return busy(story)

        // SETTLE
        settlePhase(story)
        if (config.effectiveRankTurbo) {
            pendingDeferredHistorySync = true
        } else {
            syncHistoryIfStale()
        }

        // CARE：低于设定线就一直补到达线再往下走（一颗饼干/一块香皂只 +10，一次补不够）。
        // 冲榜模式一步补到 75/72（省去开工前二次预补给），并走批量接口减少重复查库存与外层 readValues 包。
        var v = service.readValues().also { view.noteValues(it); noteGoldObserved(it.gold.toInt()) }
        val (feedTarget, cleanTarget) = initialCareTargets(config)
        if (v.hunger < feedTarget && !care.feedBlocked()) {
            val fr = care.feedToTarget(v.hunger, feedTarget.toDouble(), CARE_MAX_ACTIONS)
            v = v.copy(hunger = fr.value).also { view.noteValues(it) }
            if (!fr.ok && !fr.skippedNoStock) {
                ensureCareerPreviewIfNeeded()
                ensureRankPreviewIfNeeded()
                view.noteActivity("care", "喂食未生效"); arm(30_000, "care"); return "喂食未生效，30秒后重试"
            }
            if (v.hunger < feedTarget && fr.actions >= CARE_MAX_ACTIONS && !care.feedBlocked()) {
                log("🍖 连续喂食 ${fr.actions} 次后体力仍未达目标（${v.hunger.toInt()} < $feedTarget），先继续干活，下轮再补")
            }
        }
        if (v.clean < cleanTarget && !care.bathBlocked()) {
            val br = care.bathToTarget(v.clean, cleanTarget.toDouble(), CARE_MAX_ACTIONS)
            v = v.copy(clean = br.value).also { view.noteValues(it) }
            if (!br.ok) {
                ensureCareerPreviewIfNeeded()
                ensureRankPreviewIfNeeded()
                view.noteActivity("care", "洗澡未生效"); arm(30_000, "care"); return "洗澡未生效，30秒后重试"
            }
            if (v.clean < cleanTarget && br.actions >= CARE_MAX_ACTIONS && !care.bathBlocked()) {
                log("🛁 连续洗澡 ${br.actions} 次后清洁仍未达设定线（${v.clean.toInt()} < $cleanTarget），先继续干活，下轮再补")
            }
        }
        if (!care.feedBlocked() && !care.bathBlocked()) alerts.clear(Alerts.CARE_BLOCKED)

        // CHORES：极致冲榜模式下不在空闲结算→开工黄金路径同步跑杂事（下沉到新任务启动后或等待期执行）
        val choresDone: List<String> = if (config.effectiveRankTurbo) {
            pendingDeferredChores = true
            emptyList()
        } else {
            chores.runDue().also { if (it.isNotEmpty()) log("🧹 杂事：${it.joinToString("；")}") }
        }

        // 任务间隔先查（2026-10-19）：间隔没歇够就直接睡到歇够再来，不读包不求解。
        // 原来间隔查在 startMain（决策之后），被拦下的轮次把算好的决策整轮扔掉、下一 tick
        // 从读包起全量重算，间隔开着时基本每轮白算一次。护理在前面已做完（补给不等间隔）；
        // startMain 里留同一检查作兜底（口径一致，正常不会再触发）。
        val gapWait = taskGapWaitMs()
        if (gapWait > 0) {
            ensureCareerPreviewIfNeeded()
            ensureRankPreviewIfNeeded()
            runLinkedPkStep(v = v, allowNormalPk = false)
            // 福袋或火花扫描点比间隔先到就先醒来跑一轮（CHORES 在间隔检查之前已跑过当轮的），跑完继续歇
            val bagWaitMs = chores.coinBagWaitMs()
            val sparkWaitMs = chores.sparkWaitMs()
            val linkPkMs = linkPkWaitMs()
            val wakeMs = minOf(gapWait, bagWaitMs, sparkWaitMs, linkPkMs).coerceAtLeast(1_000L)
            val wakeTag = when {
                bagWaitMs < gapWait && bagWaitMs <= sparkWaitMs && bagWaitMs <= linkPkMs -> "coinbag"
                sparkWaitMs < gapWait && sparkWaitMs <= linkPkMs -> "spark"
                linkPkMs < gapWait -> "link-pk"
                else -> "task-gap"
            }
            log("⏳ 任务间隔：上一件刚结束，${(wakeMs + 999) / 1000}s 后再开下一件")
            view.noteActivity("waiting", "任务间隔 ${(gapWait + 999) / 1000}s")
            arm(wakeMs, wakeTag); return "idle:任务间隔"
        }

        // 喂食 Ban 冷却闸（#15）：冷却没结束、体力又已不高于下限时，不再派耗体力的新活——
        // 旧行为是照常派冒险把体力耗到 0，排班与出发全被服务器挡下成死局。状态文案如实写冷却原因，
        // 唤醒排在冷却结束与 5 分钟复查的先到者，冷却一过就回上面的 CARE 把体力补回来。
        if (care.feedBanCooling() && (if (config.feedFullOn) v.hunger < feedTarget else v.hunger <= config.effectiveStaminaFloor)) {
            ensureCareerPreviewIfNeeded()
            ensureRankPreviewIfNeeded()
            val leftMs = care.feedBanRemainingMs()
            val why = "喂食被服务端临时禁止（还剩约 ${(leftMs + 59_999) / 60_000} 分钟冷却），体力 ${v.hunger.toInt()} 未达喂食目标 $feedTarget，先不派新活，等冷却结束重试喂食"
            log("⏸ $why")
            view.noteActivity("care", why)
            arm(minOf(leftMs, 5 * 60_000L).coerceAtLeast(5_000L), "care-ban")
            return "care-ban"
        }

        // DECIDE + EXECUTE
        pullSettingsIfStale()
        val owner = currentOwnerKey()
        // 杂事未改动状态（或冲榜跳过杂事）时复用本轮已更新的 v，免再多发 2 包 readValues()
        if (choresDone.isNotEmpty()) {
            v = service.readValues().also { view.noteValues(it) }
        }
        if (config.rankMode) {
            tryFastRankWait(v, owner)?.let { return it }
        }
        val snap = buildSnapshot(v, owner)
        if (config.rankMode) return runRankTick(snap)
        // 手动【纪念卡】模式优先于疲劳后动作：满 8 小时后继续专心刷纪念卡，不被「补修未结课」抢占。
        if (config.cardMode) return runCardCollectTick(snap)
        // 疲劳后动作（满 8 小时自动补修未结课课程 / 自动转刷纪念卡）：优先级仅低于冲榜与手动纪念卡模式；
        // 未触发、全部清完或受阻时返回 null，无缝退回用户原本的模式（开职业/最优调度/排班等）。
        tryRunFatiguePostAction(snap)?.let { return it }
        if (config.careerMode) return runCareerTick(snap)
        val d = decide(snap)
        return execute(d, snap)
    }

    // ———————————————— 阶段实现 ————————————————

    private fun readCurrentStory(): Pair<Boolean, StoryStatus?> {
        val res = PetResult.read { service.story.status() }
        if (res !is PetResult.Ok) return false to null
        if (res.value.isV2701) view.v2701Enabled = true
        val st = res.value.takeIf { it.storyId.isNotEmpty() || it.remainingSeconds > 0 }
            ?.let { StoryStatus.fillStoryId(it, daily.pendingId(), daily.pendingKind()) }
        return true to st
    }

    private fun currentStory(): StoryStatus? = readCurrentStory().second

    private fun busy(story: StoryStatus): String {
        val now0 = System.currentTimeMillis()
        val prevId = daily.pendingId()
        if (prevId.isNotEmpty() && prevId != story.storyId) {
            val prevNominal = daily.pendingDurationSec()
            val prevDur = resolveSettleDuration(
                prevNominal, daily.pendingEnd(), daily.pendingDispatchedAt(), now0,
                isPending = true, deductedSec = daily.pendingDeductedSec(),
            )
            if (prevDur.earlyEnd) {
                daily.markEarlyRecalled(prevId, prevDur.actualSec, markAborted = prevDur.abortedEarly)
                log("↩️ 上一任务 $prevId 已被新任务 ${story.storyId} 替代（标称 ${prevNominal / 60}m → 实际 ${prevDur.actualSec}s），已修正台账时长")
            }
            daily.markSettled(prevId)
            daily.clearPending()
            daily.syncUpNow()
        }
        var curStory = story
        val initDeducted = maxOf(curStory.deductedSeconds, if (daily.pendingId() == curStory.storyId) daily.pendingDeductedSec() else 0L)
        val waitMs = curStory.remainingSeconds * 1000L + config.effectiveSettleBufferMs
        var settleWallMs = now0 + waitMs
        val initEndAt = TaskClock.endAt(curStory.startedAt, curStory.durationSeconds, now0, curStory.remainingSeconds, deductedSec = initDeducted)
        if (daily.pendingId().isEmpty()) {
            daily.setPending(
                curStory.storyId, kindTag(curStory), initEndAt, (curStory.remainingSeconds / 60).toInt(),
                durationSec = curStory.durationSeconds, name = externalInfo[curStory.storyId]?.first.orEmpty(),
                dispatchedAtMs = if (curStory.startedAt > 0) curStory.startedAt * 1000L else 0L,
            )
            if (curStory.deductedSeconds > 0L) {
                daily.updatePendingAcceleration(initEndAt, curStory.deductedSeconds)
            }
        } else if (curStory.deductedSeconds > 0L && daily.pendingId() == curStory.storyId) {
            daily.updatePendingAcceleration(initEndAt, curStory.deductedSeconds)
        }
        val label = daily.pendingName().ifBlank { externalInfo[curStory.storyId]?.first.orEmpty() }.ifBlank { curStory.kindPrefix }
        view.noteActivity(kindTag(curStory).ifBlank { "busy" }, "进行中「$label」剩 ${curStory.remainingSeconds}s")
        // 天色不对检查（模块派出的冒险，查到有结论为止）：到点且命中就当场召回结案，本轮到此为止
        weatherRecallClose(curStory)?.let { return it }
        val busyTag = kindTag(curStory)
        if (config.progressOn || (config.hourglassOn && (busyTag == "work" || busyTag == "study"))) {
            val rawProgress = PetResult.read { service.story.progressRaw(curStory.storyId) }.getOrNull()
            if (rawProgress != null && rawProgress.isNotEmpty()) {
                if (config.progressOn) {
                    Parsers.storyProgress(curStory.storyId, rawProgress).latest
                        .takeIf { it.isNotBlank() }
                        ?.let { view.narrative = io.github.juwanhwang.autoqqpet.pet.parse.RichText.truncate(it, 80) }
                }
                if (busyTag == "work" || busyTag == "study") {
                    val hgRes = maybeUseHourglass(
                        sid = curStory.storyId,
                        tag = busyTag,
                        isMine = recall.isMine(curStory),
                        hiredNow = view.hiredNow,
                        remainingSec = curStory.remainingSeconds,
                        durationSec = curStory.durationSeconds,
                        startSec = curStory.startedAt,
                        baseDeductedSec = maxOf(curStory.deductedSeconds, if (daily.pendingId() == curStory.storyId) daily.pendingDeductedSec() else 0L),
                        initialProgressRaw = rawProgress,
                        offerFatigued = daily.pendingId() == curStory.storyId && daily.pendingFatigued(),
                    )
                    if (hgRes != null && hgRes.usedCount > 0) {
                        val updatedStory = curStory.copy(
                            remainingSeconds = hgRes.remainingSec,
                            deductedSeconds = hgRes.deductedSec,
                        )
                        curStory = updatedStory
                        if (hgRes.finished) {
                            settlePhase(updatedStory)
                            view.noteStoryIdleConfirmed()
                            view.noteActivity("waiting", "沙漏加速已结算，即将自动刷新并重开下一轮")
                            armAt(System.currentTimeMillis() + 1_000L, "after-hourglass")
                            return "hourglass-finished:${curStory.storyId}"
                        }
                        view.noteStory(updatedStory, recall.isMine(updatedStory))
                        settleWallMs = (hgRes.newEndMs + config.effectiveSettleBufferMs).coerceAtLeast(System.currentTimeMillis() + 1_000L)
                        view.noteActivity(busyTag.ifBlank { "busy" }, "进行中「$label」剩 ${updatedStory.remainingSeconds}s（已加速）")
                    }
                }
            }
        }
        // 鼓励补发（v2.1.2）：本模块开的学/工任务、次数没发满、间隔已到 → 补一次；
        // 还没到间隔就把下一次唤醒提前到可发时刻，不然最短也要等 5 分钟复查，短任务根本等不到补发
        val nowMs = System.currentTimeMillis()
        val encApplies = daily.pendingId() == curStory.storyId
        if (encApplies && EncouragePlan.due(daily.pendingEncourageTarget(), daily.pendingEncourageDone(), daily.pendingEncourageAt(), nowMs)) encourageOnce(curStory.storyId)
        val encNextAt = if (encApplies) EncouragePlan.nextAt(daily.pendingEncourageTarget(), daily.pendingEncourageDone(), daily.pendingEncourageAt()) else Long.MAX_VALUE
        val encWaitMs = if (encNextAt == Long.MAX_VALUE) Long.MAX_VALUE else (encNextAt - nowMs).coerceAtLeast(1_000L)
        val remainBeforeChoresMs = (settleWallMs - nowMs).coerceAtLeast(0L)
        val preSettleGuard = shouldSuppressBusyAuxInRank(config.effectiveRankTurbo, remainBeforeChoresMs)
        val recheck = remainBeforeChoresMs > RECHECK_MS
        val weatherWaitMs = weatherCheckWaitMs(curStory, nowMs)
        // 复查、福袋或火花到点时先跑杂事（极致冲榜到期前 90s 禁区跳过，防止抢占 TICK_LOCK 拖延结算）
        if (!preSettleGuard) {
            if (config.effectiveRankTurbo) {
                flushRankDeferredWork(runChores = false)
            }
            if (recheck || chores.coinBagWaitMs(nowMs) <= 0L || chores.sparkWaitMs(nowMs) <= 0L || pendingDeferredChores) {
                pendingDeferredChores = false
                chores.runDue().takeIf { it.isNotEmpty() }?.let { log("🧹 杂事：${it.joinToString("；")}") }
            }
        }
        // 长任务期间切入开职业或首次启动：若尚未建立当前目标的职业树预览快照，补读一次 0x9b62_1（60s 失败退避）
        ensureCareerPreviewIfNeeded()
        ensureRankPreviewIfNeeded(busyLabel = label)
        val afterChoresMs = System.currentTimeMillis()
        val remainToSettleMs = (settleWallMs - afterChoresMs).coerceAtLeast(1_000L)
        val preSettleGuardAfter = preSettleGuard || shouldSuppressBusyAuxInRank(config.effectiveRankTurbo, remainToSettleMs)
        val isMine = recall.isMine(curStory)
        val recheckAfter = remainToSettleMs > RECHECK_MS
        val rawBagWaitMs = chores.coinBagWaitMs(afterChoresMs)
        val rawSparkWaitMs = chores.sparkWaitMs(afterChoresMs)
        // 极致冲榜最后 10 分钟 Doze 配额保护屏蔽周期性唤醒，避免早于 encourage/weather/hire-check 时在 minOf 后顺带吞掉非周期唤醒
        val effRecheckMs = if (!recheckAfter || shouldSkipIntermediateWakeForDoze(config.effectiveRankTurbo, isMine, settleWallMs, afterChoresMs + RECHECK_MS, "recheck")) {
            Long.MAX_VALUE
        } else RECHECK_MS
        val bagWaitMs = if (rawBagWaitMs == Long.MAX_VALUE || shouldSkipIntermediateWakeForDoze(config.effectiveRankTurbo, isMine, settleWallMs, afterChoresMs + rawBagWaitMs, "coinbag")) {
            Long.MAX_VALUE
        } else rawBagWaitMs
        val sparkWaitMs = if (rawSparkWaitMs == Long.MAX_VALUE || shouldSkipIntermediateWakeForDoze(config.effectiveRankTurbo, isMine, settleWallMs, afterChoresMs + rawSparkWaitMs, "spark")) {
            Long.MAX_VALUE
        } else rawSparkWaitMs
        val rawLinkPkWaitMs = linkPkWaitMs(afterChoresMs)
        val effLinkPkWaitMs = if (rawLinkPkWaitMs == Long.MAX_VALUE || config.rankMode) {
            Long.MAX_VALUE
        } else rawLinkPkWaitMs.coerceAtLeast(AccountLinkPolicy.PK_REUSE_THROTTLE_MIN_MS)
        val rankUnconfirmedHireWaitMs = if (config.rankMode && !isMine && curStory.workingState && curStory.elapsedSeconds in 0..30 * 60L) {
            60_000L
        } else {
            Long.MAX_VALUE
        }
        val settleTag = settleWakeTag(config.effectiveRankTurbo)
        val armInMs = if (preSettleGuardAfter) {
            remainToSettleMs
        } else {
            minOf(remainToSettleMs, effRecheckMs, encWaitMs, weatherWaitMs, bagWaitMs, sparkWaitMs, effLinkPkWaitMs, rankUnconfirmedHireWaitMs)
        }
        val wakeTag = when {
            preSettleGuardAfter -> settleTag
            weatherWaitMs != Long.MAX_VALUE && armInMs == weatherWaitMs -> "weather-check"
            encWaitMs != Long.MAX_VALUE && armInMs == encWaitMs -> "encourage"
            rankUnconfirmedHireWaitMs != Long.MAX_VALUE && armInMs == rankUnconfirmedHireWaitMs -> "recheck"
            bagWaitMs != Long.MAX_VALUE && armInMs == bagWaitMs -> "coinbag"
            sparkWaitMs != Long.MAX_VALUE && armInMs == sparkWaitMs -> "spark"
            effLinkPkWaitMs != Long.MAX_VALUE && armInMs == effLinkPkWaitMs -> "link-pk"
            effRecheckMs != Long.MAX_VALUE && armInMs == effRecheckMs -> "recheck"
            else -> settleTag
        }
        val targetWakeAtMs = if (wakeTag == settleTag) settleWallMs else afterChoresMs + armInMs
        // 周期性复查、福袋扫描与火花踩踩在 armAt 中自动加小幅抖动，用 settle 时刻作上界避免拖延到期结算
        val ceilingMs = if (wakeTag == "recheck" || wakeTag == "coinbag" || wakeTag == "spark" || wakeTag == "link-pk") settleWallMs else Long.MAX_VALUE
        armAt(targetWakeAtMs, wakeTag, maxWallMs = ceilingMs)
        if (preSettleGuardAfter) {
            return "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s"
        }
        if (recheckAfter) {
            // 复查顺手：重判降效（长任务期间降效也能实时发现）、读数值进收益曲线
            // 已确认今日全部降效（疲劳）后当天不再重复拉目录，避免 4 小时任务里反复刷 0x975a/0x9b60
            if (daily.pendingKind() != "adventure" && daily.count(KEY_PAY_TIRED_NOW) == 0 &&
                System.currentTimeMillis() - lastPayRecheckGlobal >= PAY_RECHECK_MS) {
                lastPayRecheckGlobal = System.currentTimeMillis()
                runCatching { applyPay(catalogReader.read().let { assessPay(it.courses, it.jobs) }) }
            }
            PetResult.read { service.readValues() }.getOrNull()?.let { view.noteValues(it); noteGoldObserved(it.gold.toInt()) }
            // 顺带 PK 必须在复查分支里也掷骰子：旧版只在“剩 ≤5 分钟”的收尾分支调，长任务全程
            // （每 5 分钟一次复查）都走不到 → 一整天只打出 1 场（2026-10-16 真机：pk=1，上限 10）。
            bypassPk()
            return when {
                wakeTag == settleTag ->
                    "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s"
                weatherWaitMs != Long.MAX_VALUE && armInMs == weatherWaitMs ->
                    "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s（${armInMs / 1000}s 后查天色）"
                encWaitMs != Long.MAX_VALUE && armInMs == encWaitMs ->
                    "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s（${armInMs / 1000}s 后补鼓励）"
                bagWaitMs != Long.MAX_VALUE && armInMs == bagWaitMs ->
                    "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s（${armInMs / 1000}s 后扫福袋）"
                sparkWaitMs != Long.MAX_VALUE && armInMs == sparkWaitMs ->
                    "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s（${armInMs / 1000}s 后踩火花）"
                else -> "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s（${RECHECK_MS / 60_000}min 后复查）"
            }
        }
        bypassPk()
        return "busy:${curStory.storyId} 剩${curStory.remainingSeconds}s"
    }

    /** 离下一次天色检查还差多少毫秒；这一趟不查（开关关 / 没挂记号也接不上手 / 已判完）返回 [Long.MAX_VALUE]。 */
    private fun weatherCheckWaitMs(story: StoryStatus, nowMs: Long): Long {
        if (!config.weatherRecallOn) return Long.MAX_VALUE
        if (daily.weatherCheckFor() == story.storyId) {
            val next = daily.weatherCheckNextAt()
            if (next > 0) return (next - nowMs).coerceAtLeast(0L)
            // 旧版记号没排时刻：按出发时刻算第一次（与旧版同一口径）
            if (story.startedAt <= 0) return 0L   // 开始时刻读不到：记号还挂着就是还没查过，第一个 tick 就查
            return (story.startedAt * 1000 + WEATHER_CHECK_AFTER_MS - nowMs).coerceAtLeast(0L)
        }
        // 没挂记号：能接手（自家派出、没判过、剩余够）就马上查，接不上就不查
        return if (WeatherCheckPlan.shouldAdopt(daily.weatherCheckFor(), daily.weatherCheckDoneFor(),
                daily.pendingId(), daily.pendingKind(), daily.pendingDispatchedAt(), story.storyId, story.remainingSeconds)) 0L
        else Long.MAX_VALUE
    }

    /**
     * 天色不对检查：到点读进度（0x975f），条目里有「天色不对」就立刻召回这一趟。
     * 查到有结论为止（节奏与上限见 [WeatherCheckPlan]）：没读到可用结果（没回包/条目为空）不摘记号，
     * 隔几秒再查，试满才放弃；读到条目且没命中 = 结论；命中后召回写失败同样重试。
     * 派出时没挂上记号的自家冒险（旧版派出、重启后领回等）在这里接手补挂，手动/外部故事不接。
     * 召回成功按普通结算同一套记账结案（趟数在派出时已计、这里记完成），金币如实记 0，
     * 与普通结算一样计入连续无金币连段（理由见 [noteAdventureGold]）。
     * @return 召回成功结案时返回本轮状态串（调用方直接收尾）；不适用 / 未到点 / 没命中 / 还要重试返回 null，继续原 busy 流程。
     */
    private fun weatherRecallClose(story: StoryStatus): String? {
        if (!config.weatherRecallOn) return null
        if (daily.weatherCheckFor() != story.storyId) {
            if (!WeatherCheckPlan.shouldAdopt(daily.weatherCheckFor(), daily.weatherCheckDoneFor(),
                    daily.pendingId(), daily.pendingKind(), daily.pendingDispatchedAt(), story.storyId, story.remainingSeconds)) return null
            daily.armWeatherCheck(story.storyId, System.currentTimeMillis())
        }
        if (weatherCheckWaitMs(story, System.currentTimeMillis()) > 0) return null
        val name = daily.pendingName()
        val prog = PetResult.read { service.story.progress(story.storyId) }.getOrNull()
        if (WeatherCheckPlan.inconclusive(prog?.lines)) {
            val tries = daily.weatherCheckTries()
            val next = WeatherCheckPlan.nextAfterReadFail(tries, System.currentTimeMillis())
            if (next == null) {
                log("🌦 「$name」天色检查连着 ${tries + 1} 次没读到进度，这趟不再查，照常跑完")
                daily.finishWeatherCheck(story.storyId)
            } else {
                if (tries == 0) log("🌦 「$name」天色检查没读到进度，过几秒再查")
                daily.noteWeatherReadTry(next)
            }
            return null
        }
        val p = prog!!   // inconclusive 已挡住没回包/条目为空，这里必有进度
        if (!p.weatherWarned) { daily.finishWeatherCheck(story.storyId); return null }
        val r = PetResult.write { service.story.recall(story.storyId) }
        val o = r.getOrNull()
        if (!r.ok || o == null) {
            val tries = daily.weatherCheckRecallTries()
            val next = WeatherCheckPlan.nextAfterRecallFail(tries, System.currentTimeMillis())
            if (next == null) {
                log("🌦 「$name」天色不对，但召回连着 ${tries + 1} 次没成功（${r.describe()}），这趟照常跑完再结算")
                daily.finishWeatherCheck(story.storyId)
            } else {
                log("🌦 「$name」天色不对，召回没成功（${r.describe()}），过几秒再试")
                daily.noteWeatherRecallTry(next)
            }
            return null
        }
        daily.finishWeatherCheck(story.storyId)
        log(if (o.gold > 0) "🌦 「$name」刚出发就天色不对，已召回（还带回 ${o.gold} 金币）"
            else "🌦 「$name」刚出发就天色不对，这趟不会有金币——已召回，马上重开")
        // 结构化结算记录与普通结算同形，日志对账口径一致
        log("🧾 结算记录 id=${story.storyId} kind=adventure name=\"${o.name}\" gold=${o.gold} rewards=" + o.rewards.joinToString(",") { "${it.name}:${it.amount}" })
        if (o.rewards.isNotEmpty()) {
            daily.attachRewards(story.storyId, o.rewards)   // 统一账本：记到这趟的台账行上
            log("🧾 实收：" + o.rewards.joinToString(" ") { "${it.name}+${it.amount}" })
        }
        noteAdventureGold(o.gold, daily.pendingDuration(), o.rewards.filter { it.name.contains("工分") }.sumOf { it.amount })
        // 被召回的短趟：墙钟照记，完成数不记（口径见 noteAdventurePace）；只记登记中的这一趟
        if (story.storyId == daily.pendingId()) noteAdventurePace(completed = false)
        val recallDispatchedAt = if (story.storyId == daily.pendingId()) daily.pendingDispatchedAt()
            else if (story.startedAt > 0L) story.startedAt * 1000L else 0L
        val recallSec = resolveWeatherRecallSeconds(story.durationSeconds, story.elapsedSeconds, recallDispatchedAt)
        daily.noteDone(story.storyId, "adventure", recallSec)
        daily.markSettled(story.storyId)
        daily.noteTaskEnd(kind = "adventure")   // 与普通结算同一口径：任务间隔从这一刻起算
        daily.clearPending()
        // 主页展示当场切走并写明是召回：不清 view.story 的话，旧趟倒计时会残留到下一轮才被覆盖
        view.noteRecalled("🌦 天色不对，已召回，重新出发")
        // 重开走任务间隔的精确唤醒（结案时刻 + 设定间隔）；没设间隔才用原来的固定 6 秒
        if (!armTaskGapWake()) arm(6_000, "after-weather-recall")
        return "weather-recalled:${story.storyId}"
    }

    private fun kindTag(st: StoryStatus): String = when (st.kindPrefix) {
        "6100" -> "study"; "6400", "6500" -> "work"; "6700" -> "adventure"; "6900" -> "pk"; else -> ""
    }

    /**
     * 到期结算 + 结算明细。三个样本证明到期不发 1000 也到账（交接 §9.13）→ 发不发由 `settle_claim_on` 决定（默认发，像人在页面）。
     * 1000 的回包与 0x9874 同形：**回包里已有奖励就不再读 0x9874**（省一包）。同一 storyId 只处理一次（markSettled）。
     */
    private fun settlePhase(story: StoryStatus?) {
        val pendingId = daily.pendingId()
        val target = when {
            story != null && story.storyId.isNotEmpty() && !daily.isSettled(story.storyId) -> story.storyId
            pendingId.isNotEmpty() && !daily.isSettled(pendingId) -> pendingId
            else -> null
        }
        if (target == null) {
            if (pendingId.isNotEmpty()) daily.clearPending()
            return
        }
        val nowMs = System.currentTimeMillis()
        val isPending = target == pendingId
        val nominalSec = story?.takeIf { it.storyId == target && it.durationSeconds > 0 }?.durationSeconds
            ?: if (isPending) daily.pendingDurationSec() else 0L
        val startMs = story?.takeIf { it.storyId == target && it.startedAt > 0 }?.startedAt?.times(1000L)
            ?: if (isPending) daily.pendingDispatchedAt() else 0L
        var deductedForSettle = maxOf(
            story?.takeIf { it.storyId == target }?.deductedSeconds ?: 0L,
            if (isPending) daily.pendingDeductedSec() else 0L,
        )
        // 用户在 QQ 里手动用沙漏加速并直接点结算时，状态可能已清空且本地未记 deductedSec：
        // 仅当距预期到期仍超过 60s 且属于 v2701 任务时补查一次 0x975f_1 计时字段，避免把沙漏加速完成误判为手动召回早退
        if (deductedForSettle == 0L && isPending && daily.pendingEnd() > 0L && nowMs < daily.pendingEnd() - 60_000L &&
            (target.contains("_10_") || view.v2701Enabled)
        ) {
            val probedDeducted = PetResult.read { service.story.progressRaw(target) }.getOrNull()
                ?.let { OutdoorV2701Parser.progressTiming(it) }
                ?.deductedSec
                ?: 0L
            if (probedDeducted > 0L) {
                deductedForSettle = probedDeducted
                daily.updatePendingAcceleration(nowMs, probedDeducted)
                log("⏳ 结算补读 0x975f_1 确认已加速 ${probedDeducted}s，豁免早退误判")
            }
        }
        val dur = resolveSettleDuration(
            nominalSec, if (isPending) daily.pendingEnd() else 0L, startMs, nowMs, isPending,
            deductedSec = deductedForSettle,
        )
        var pre: io.github.juwanhwang.autoqqpet.pet.StoryOutcome? = null
        var rejected: PetResult.Rejected? = null
        if (story?.storyId == target && config.settleClaimOn) {
            var r = PetResult.write { service.story.settle(target) }
            pre = r.getOrNull()
            rejected = settleRejection(r)
            // 非提前结束的 135004（结算条件不满足）：可能是本地与服务器 1~2s 时钟偏斜，短等 2s 重试一次
            if (rejected?.code == CODE_SETTLE_NOT_READY && !dur.earlyEnd) {
                log("🧾 结算 $target 遇 135004（疑似时钟偏斜），${SETTLE_135004_RETRY_MS}ms 后重试一次")
                settleRetrySleep(SETTLE_135004_RETRY_MS)
                r = PetResult.write { service.story.settle(target) }
                pre = r.getOrNull()
                rejected = settleRejection(r)
            }
            log("🧾 结算 $target → ${pre?.takeIf { !it.empty }?.let { "「${it.name}」" + it.rewards.joinToString(" ") { w -> "${w.name}+${w.amount}" } } ?: r.describe()}")
        }
        if (rejected != null) {
            // 服务器明确拒绝（如 135004 结算条件不满足）= 这趟根本没结算成功：不读明细、不记实收、
            // 不写完成。继续读 0x9874 明细只会从未结算的故事页上误捞出假奖励
            // （2026-10-19 真机：被拒后仍写出「结算记录 name="" gold=1 rewards=金币:1」幻影记录，还连写两遍）。
            // 登记按“已结束但未结算成功”收掉：标记已处理 + 清登记，免得下一 tick 拿同一故事再试一遍。
            // 回包为空/未验证（Unverified）不算拒绝，不走这里，仍按原有路径读明细确认。
            log("🧾 结算被拒 code=${rejected.code} ${rejected.message}（$target）：未结算成功，不记实收、不计完成")
            // 耗时口径与奖励口径分开：奖励不记，但这趟实打实占掉的墙钟要记（不记完成数）
            if (isPending && daily.pendingKind() == "adventure") noteAdventurePace(completed = false)
            if (dur.earlyEnd) {
                daily.markEarlyRecalled(target, dur.actualSec, markAborted = dur.abortedEarly)
                log("↩️ 任务提前结束且结算被拒：$target 标称 ${nominalSec / 60}m → 改按实际 ${dur.actualSec}s 记账")
            }
            daily.markLedgerRejected(target)   // 统一账本：台账行打「被拒」标，完成数与步进度从此不认它（旧版要靠各计数点自觉不记，漏一处就虚增）
            daily.markSettled(target)
            daily.noteTaskEnd(kind = "rejected")
            armTaskGapWake()   // 这趟已结案：按任务间隔精确排下一件的唤醒
            if (pendingId.isEmpty() || isPending || daily.pendingEnd() <= System.currentTimeMillis()) {
                daily.clearPending()
                daily.syncUpNow()
            } else log("🧾 本次被拒的是 $target，登记中的 $pendingId 未到期，保留登记")
            return
        }
        // 种类：登记的 > 状态读到的 > storyId 前缀（6100/6400/6700）。以前三者都缺时“今天”会漏记（B3：今日学习只记到 1 次）
        // 提前算：readSettlement 也要按真实种类记冒险金币累计（它单靠 pendingKind 认延迟结算会认错趟）。
        val tag = (if (isPending && daily.pendingKind().isNotEmpty()) daily.pendingKind() else story?.takeIf { it.storyId == target }?.let { kindTag(it) }.orEmpty())
            .ifEmpty { io.github.juwanhwang.autoqqpet.pet.OutingKind.ofStoryId(target).tag.takeIf { it != "pk" }.orEmpty() }
        // 识别是否为「被好友雇佣出去打工」：被雇打工有独立的 4 小时不疲劳上限，金币照常计入收益，但不计入自家学工次数/时长与 8h/12h 疲劳。
        var isHiredOut = (pre?.hiredSide == true) ||
            daily.isConfirmedHired(target) ||
            (externalInfo[target]?.first?.contains("被雇佣") == true)
        // v2701 兜底：部分新版被雇打工 0x9760 名称不带「（被雇佣）」，但非本模块开启且结算只发金币、不发工分 → 补读 1 包 0x9874 核实标题
        if (!isHiredOut && tag == "work" && !daily.isMine(target) && pre != null &&
            pre.rewards.any { it.name.contains("金币") } && pre.rewards.none { it.name.contains("工分") }
        ) {
            val detail = PetResult.read { service.story.detail(target) }.getOrNull()
            if (detail?.hiredSide == true) {
                isHiredOut = true
                daily.markConfirmedHired(target)
            }
        }
        if (isHiredOut) {
            daily.increment("hired_settled")
            daily.markConfirmedHired(target)
        }
        pre?.droppedCard?.let { card ->
            val dropKind = when {
                card.cardType == V2701Proto.CARD_TYPE_COURSE_CERT ||
                    card.cardType == V2701Proto.CARD_TYPE_GRADUATION_CERT -> "study"
                card.cardType == V2701Proto.CARD_TYPE_WORK_CARD -> "work"
                tag == "study" -> "study"
                tag == "work" -> "work"
                else -> ""
            }
            log("🎴 结算获得${card.kindLabel}：${card.displayText}")
            daily.noteCardDrop(card.displayText, kind = dropKind)
            view.noteCardDrop(card)
            fatigueCardAllClearUntilMs = 0L
        }
        pre?.let { o -> io.github.juwanhwang.autoqqpet.pet.FatigueText.detect(o.notice, o.title)?.let { noteTiredText(if (isPending) daily.pendingSub() else 0L, it, "结算回包") } }
        if (config.settleViewOn) readSettlement(target, pre, tag)
        // “今天”统计：到期结算按总时长；提前结束（如用户手动召回 4h 打工）按实际耗时改写，避免把未跑完的 4h 虚算进当日时长/疲劳
        val sec = dur.actualSec
        // 昨天就已结束的旧任务不算今天的完成（2026-10-16 幻影记录的另一扇门）：状态会把“最近一趟”
        // 一直挂着，跨天后 settled/done 去重集已清，旧 id 会被当成今天刚完成的记进 done 计数。
        // 只拦“不是本模块在等的、且按它自己的开始+时长在今天 0 点前就已结束”的；
        // 跨午夜完成的在等任务（target == pendingId）不在此列，照常计入。
        val stale = !isPending && story?.takeIf { it.storyId == target }?.let { st ->
            st.startedAt > 0 && st.durationSeconds > 0 &&
                (st.startedAt + st.durationSeconds) * 1000 < java.time.LocalDate.ofEpochDay(io.github.juwanhwang.autoqqpet.pet.Day.today().toLong())
                    .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        } == true
        when {
            stale -> log("🧾 $target 在今天开始前就已结束（旧任务），不计入今天完成数")
            dur.abortedEarly -> {
                daily.markEarlyRecalled(target, sec, markAborted = true)
                if (isHiredOut) daily.markLedgerHired(target)
                log("↩️ 检测到任务提前结束（疑似手动召回）：$target 标称 ${nominalSec / 60}m → 实际 ${sec}s，不计入完成与完整时长")
            }
            else -> {
                if (dur.earlyEnd) log("↩️ 检测到任务提前结束：$target 标称 ${nominalSec / 60}m → 按实际 ${sec}s 记账")
                daily.noteDone(target, tag.ifEmpty { if (isHiredOut) "work" else "" }, sec)   // 种类认不出就不记
                if (isHiredOut) daily.markLedgerHired(target)
                if (tag == "study") {
                    // 正常完成一节课可能触发结课/毕业、解锁下门课或刷出隐藏职业鎏金卡：立即刷新学习纪念册与单册缓存
                    view.studyAlbumListAt = 0L
                    view.studyAlbumDetails.clear()
                    fatigueStudyLockedOnlyGrades.clear()
                    fatigueCardAllClearUntilMs = 0L
                }
            }
        }
        // 从没进过账的一趟（开工未确认漏登记/外部开的）：趁结算当口用真实开始时间补进台账，
        // 免得台账缺行、疲劳少算，事后再被对账补记借时间（2026-10-16 幻影案的源头链）。
        // 统一账本后补行即补齐所有口径；这趟若正是排班步派的（未确认开工对得上），归属一并写进行里。
        if (!stale && !dur.abortedEarly) {
            story?.takeIf { it.storyId == target }?.let { st ->
                if (st.startedAt > 0 && sec > 0) {
                    val intent = daily.unconfirmedIntent()
                    val stStartMs = st.startedAt * 1000
                    val intentStep = if (!isHiredOut && intent != null && intent.tag == tag &&
                        stStartMs >= intent.sentAtMs - 120_000 && stStartMs <= intent.sentAtMs + 15 * 60_000
                    ) intent.stepId else ""
                    if (!daily.inLedger(target)) {
                        if (daily.noteSettledUncounted(target, tag, stStartMs, sec, intentStep, hiredOut = isHiredOut)) {
                            val kindDesc = if (isHiredOut) "（被雇佣，独立计入 4h 被雇上限，不计自家学工疲劳）" else "（结算补记）"
                            log("🧾 $target 此前未登记，已按真实开始时间补进台账$kindDesc")
                            if (intentStep.isNotEmpty()) log("🧾 $target 与此前未确认的开工对得上，排班归属已一并补记（结算补记）")
                        }
                    } else if (intentStep.isNotEmpty() && daily.retagLedgerStep(target, intentStep)) {
                        log("🧾 $target 与此前未确认的开工对得上，排班归属已补记（结算补记）")
                    }
                    if (!isHiredOut && intent != null && intent.tag == tag) daily.clearUnconfirmedIntent()
                }
            }
        }
        // 本模块派出的冒险跑完并结算：整趟墙钟记完成一笔（求解器实测耗时的样本）
        if (tag == "adventure" && isPending && !stale) noteAdventurePace(completed = !dur.abortedEarly)
        // 排班冒险步的分钟：台账行的时长已由 noteDone 按任务总时长落账、stepProgress 按「结」行现算，
        // 不再单独补记（统一账本 2.1.13；召回趟走天气/被雇路径，那边 noteDone 传的是实际进行秒数）。
        daily.markSettled(target)
        if (!dur.abortedEarly) maybeWatchSettleAd(target, tag, stale)
        if (config.effectiveRankTurbo) {
            if (!stale && !dur.abortedEarly && (tag == "study" || tag == "work") && config.shouldRunPeriodicJobUnlock()) {
                pendingDeferredUnlockTag = tag
            }
            if (config.coinBagOn && !stale && friends != null) {
                pendingDeferredOwnCoinBag = true
            }
        } else {
            maybeAutoUnlockAfterSettle(tag, stale, dur.abortedEarly)
            // 宠物刚结束任务带回来的自家福袋：结算当口立刻查一次 0x9acb_0 并拆袋，不用等到下一轮周期扫描
            val fm = friends
            if (config.coinBagOn && !stale && fm != null) {
                runCatching {
                    fm.claimOwnCoinBags(
                        cap = config.coinBagMaxPerDay,
                        shareDoubleOn = config.coinBagShareDoubleOn,
                        shareTargetUin = config.coinBagShareTargetUin,
                    )
                }.onFailure { log("🧧 结算后检查自家福袋出错：${it.message}") }
            }
        }
        val endKind = if (stale || dur.abortedEarly) "" else tag
        daily.noteTaskEnd(kind = endKind)   // 任务间隔的起算点（上一件任务到此为止）
        // 学习与打工正常结算后直接由本轮 tick 无缝衔接下一轮，不再插入 task-gap 唤醒（避免 Doze 把短间隔拖成几分钟空窗）
        if (!shouldSkipTaskGap(endKind)) armTaskGapWake()
        // 只清“就是这一趟”的登记：结算的若是另一趟（延迟结算），别把还在跑的登记任务一起清掉
        // （2026-10-16 01:51 实测：延迟结算后登记被清，下一轮误判空闲又去开工、被 135054 挡回）。
        val clearedPending = if (pendingId.isEmpty() || isPending || daily.pendingEnd() <= System.currentTimeMillis()) {
            daily.clearPending(); true
        } else {
            log("🧾 本次结算的是 $target，登记中的 $pendingId 未到期，保留登记"); false
        }
        if (clearedPending || dur.earlyEnd) daily.syncUpNow()
    }

    /**
     * 结算页激励广告：
     * - 打工结算（`tag == "work"`）受 `ad_coin_on` 控制，走 `rewardType=60`；
     * - v2701 新版学习结算（`tag == "study" && 6100_10_*`）受 `ad_study_on` 控制，走 `rewardType=63`；
     * 广告奖励领取失败只记日志，不影响结算与后续调度。
     */
    private fun maybeWatchSettleAd(storyId: String, tag: String, stale: Boolean) {
        if (!shouldWatchSettleAd(storyId, tag, stale, config.effectiveAdCoinOn, config.effectiveAdStudyOn)) return
        val petId = runCatching { service.ensurePetId() }.getOrDefault("")
        if (petId.isEmpty()) { log("📺 结算广告：还没读到 petId，跳过"); return }
        val r = service.rewardAd.watchStoryReward(petId, storyId, config.adBackgroundClaimOn)
        val adKind = if (storyId.startsWith("6100_10_")) "学习结算广告(63)" else "结算广告(60)"
        if (r.ok) log("📺 $adKind：已领取（$storyId）")
        else log("📺 $adKind：${r.message}（$storyId）")
    }

    /**
     * 触发点 #1（跨模式结算后自动解锁）：仅在非过期、非提前取消、非拒绝的 study/work 结算后运行。
     * 条件：开启职业自动解锁，且 `scope == "all"` 或当前处于 `career` 模式。
     */
    internal fun maybeAutoUnlockAfterSettle(tag: String, stale: Boolean, abortedEarly: Boolean): JobAutoUnlocker.RunReport? {
        if (stale || abortedEarly || (tag != "study" && tag != "work")) return null
        if (!config.shouldRunPeriodicJobUnlock()) return null
        return runCatching { chores.runJobUnlockAfterSettle() }
            .onFailure { log("⚠️ 结算后职业自动解锁异常：${it.message}") }
            .getOrNull()
    }

    private fun currentUnlockSummary(): CareerPlanner.UnlockSummary = chores.currentUnlockSummary()

    private fun currentOwnerKey(): String = service.session.careerOwner()

    /** 当前是否具备补体力能力（未封禁且有饼干库存或允许自动补货）。 */
    internal fun canFeedNow(snap: Snapshot): Boolean =
        !snap.feedBlocked && (snap.biscuits > 0 || config.autoBuySupplies)

    /** 当前是否具备补清洁能力（未封禁且有香皂库存或允许自动补货）。 */
    internal fun canBathNow(snap: Snapshot): Boolean =
        !snap.bathBlocked && (snap.soap > 0 || config.autoBuySupplies)

    private fun refreshUnlockView(report: JobAutoUnlocker.RunReport) = chores.refreshUnlockView(report)

    /**
     * 在 `BUSY`/`CARE`/`RECALL`/`task-gap`/`care-ban` 等早退路径中补建开职业预览快照：
     * - 切号时自动清理旧号缓存；已有同号缓存职业树时零发包即时重算；
     * - 尚无职业树或处于错误态时按 60s 失败退避补读一次只读 `0x9b62_1`（绝不发写包）。
     */
    internal fun ensureCareerPreviewIfNeeded(
        nowMs: Long = System.currentTimeMillis(),
        ownerOverride: String = "",
    ): Boolean {
        if (!config.careerMode) return false
        val owner = ownerOverride.ifBlank { currentOwnerKey() }
        view.ensureJobTreeOwner(owner)
        val cur = view.careerSnapshot
        val cachedTree = view.jobTree
        val needBuild = cur == null || cur.target != config.careerTarget.key || cur.phase == "error"
        if (!needBuild) return false
        if (cachedTree != null && cur?.phase != "error") {
            updateCareerSnapshot(
                CareerPlanner.buildProgressSnapshot(
                    tree = cachedTree,
                    target = config.careerTarget,
                    unlock = currentUnlockSummary(),
                    nowMs = view.jobTreeAt.takeIf { it > 0L } ?: nowMs,
                    courses = view.cachedCourses,
                    studyBrake = config.studyBrake,
                    hiddenPushTired = config.careerHiddenPushTired,
                ),
            )
            return true
        }
        if (owner == lastCareerPreviewFailOwner && lastCareerPreviewFailAt > 0L &&
            nowMs - lastCareerPreviewFailAt < CareerPlanner.RETRY_WAIT_MS) return false
        return when (val r = jobTreeGateway.fetchTree()) {
            is PetResult.Ok -> {
                val fetchedAt = System.currentTimeMillis()
                if (ownerOverride.isBlank() && !service.session.matchesCareerOwner(owner)) return false
                view.noteJobTree(r.value, fetchedAt, owner = ownerOverride.ifBlank { currentOwnerKey() })
                RunnerView.clearResolvedCareerAlert(alerts, r.value)
                updateCareerSnapshot(
                    CareerPlanner.buildProgressSnapshot(
                        tree = r.value,
                        target = config.careerTarget,
                        unlock = currentUnlockSummary(),
                        nowMs = fetchedAt,
                        courses = view.cachedCourses,
                        studyBrake = config.studyBrake,
                        hiddenPushTired = config.careerHiddenPushTired,
                    ),
                )
                lastCareerPreviewFailAt = 0L
                true
            }
            else -> {
                lastCareerPreviewFailAt = nowMs
                lastCareerPreviewFailOwner = owner
                logCareerRetryThrottled("⚠️ 开职业预览补读职业树失败：${r.describe()}")
                false
            }
        }
    }

    private fun updateCareerSnapshot(snapshot: CareerPlanner.CareerProgressSnapshot) {
        val summary = currentUnlockSummary()
        view.unlockSummary = summary
        view.careerSnapshot = snapshot.copy(unlock = summary)
    }

    private fun armCareerWait(defaultWaitMs: Long, tag: String) {
        val bagWaitMs = chores.coinBagWaitMs()
        val sparkWaitMs = chores.sparkWaitMs()
        val wakeMs = minOf(defaultWaitMs, bagWaitMs, sparkWaitMs)
        val wakeTag = when {
            bagWaitMs < defaultWaitMs && bagWaitMs <= sparkWaitMs -> "coinbag"
            sparkWaitMs < defaultWaitMs -> "spark"
            else -> tag
        }
        arm(wakeMs, wakeTag)
    }

    private fun logCareerRetryThrottled(msg: String) {
        val now = System.currentTimeMillis()
        if (msg != lastCareerRetryMsg || now - lastCareerRetryLogAt >= 5 * 60_000L) {
            lastCareerRetryMsg = msg
            lastCareerRetryLogAt = now
            log(msg)
        }
    }

    /** 只把当前能开工或可以补给后开工的动作交给求解器，避免高收益高消耗任务反复抢占低耗任务。 */
    private fun feasibleTasks(snap: Snapshot): Snapshot {
        val feed = canFeedNow(snap)
        val bath = canBathNow(snap)
        fun fits(stamina: Int, clean: Int) =
            (stamina <= snap.stamina || feed && stamina <= 100) &&
                (clean <= snap.clean || bath && clean <= 100)
        return snap.copy(
            feedBlocked = !feed,
            bathBlocked = !bath,
            courses = snap.courses.filter { fits(it.staminaCost, it.cleanCost) },
            jobs = snap.jobs.filter { fits(it.staminaCost, it.cleanCost) },
            adventures = snap.adventures.filter { fits(it.staminaCost, it.cleanCost) },
        )
    }

    /**
     * 开职业赚钱决策（含 3 级加固兜底链）：
     * 1. 低心情恢复短冒险 / `OptimalPlanner(AutoGoal.GOLD)`；
     * 2. 求解器返回 `IDLE`（如 10% 疲劳净亏且无冒险学习样本）且冒险池未封顶、次数未用完时，走冒险冷启动兜底；
     * 3. 非午夜截断窗口内回退 `DayPlanner`（仅打工/冒险，不误派学习）；
     * 4. 仍无可执行动作才返回 `IDLE`，并给出真实原因供同步写入 `careerSnapshot.reason`。
     */
    internal fun resolveCareerEarnGoldDecision(
        snap: Snapshot,
        careerReason: String,
        minuteOfDayOverride: Int = -1,
        dryRun: Boolean = false,
    ): Decision {
        val available = feasibleTasks(snap).copy(courses = emptyList())
        val moodAdv = pickMoodRecoveryAdventure(available, record = !dryRun)
        if (moodAdv != null) {
            return moodAdv.copy(
                reason = "开职业回退赚钱（$careerReason）→ ${moodAdv.reason}",
                cause = "开职业·赚钱",
            )
        }
        val solverDec = solverDecision(available, goalOverride = AutoGoal.GOLD, minuteOfDayOverride = minuteOfDayOverride)
        if (solverDec.kind != Kind.IDLE) {
            return solverDec.copy(
                reason = "开职业回退赚钱（$careerReason）→ ${solverDec.reason}",
                cause = "开职业·赚钱",
            )
        }

        val nowMin = if (minuteOfDayOverride >= 0) minuteOfDayOverride else {
            val lt = java.time.LocalTime.now()
            lt.hour * 60 + lt.minute
        }
        val remMin = remainingMinutesToMidnight(nowMin)
        val canFeed = canFeedNow(snap)
        val canBath = canBathNow(snap)

        // 兜底 1：冒险未封顶且还有次数，冷启动直接跑最优可用冒险（过滤掉当前不可补给且耗超标的冒险）
        if (!snap.advGoldCapped && snap.adventureLeft > 0 && remMin > 0) {
            val fitAdvs = adventureNameScope(available.adventures.filter { it.canDo }, config.autoAdvName).filter { a ->
                val durSec = if (a.durationSec > 0L) a.durationSec else a.durationMin * 60L
                durSec in 1L..(remMin * 60L)
            }
            val bestAdv = fitAdvs.maxByOrNull { planner.adventureRate(it) }
            if (bestAdv != null) {
                if (canFeed && snap.stamina < bestAdv.staminaCost) {
                    return Decision(
                        Kind.FEED,
                        "biscuit",
                        "开职业回退赚钱（$careerReason）→ 冒险冷启动前先补体力（${snap.stamina} < ${bestAdv.staminaCost}）",
                        cause = "开职业·赚钱",
                    )
                }
                if (canBath && snap.clean < bestAdv.cleanCost) {
                    return Decision(
                        Kind.BATH,
                        "soap",
                        "开职业回退赚钱（$careerReason）→ 冒险冷启动前先补清洁（${snap.clean} < ${bestAdv.cleanCost}）",
                        cause = "开职业·赚钱",
                    )
                }
                return Decision(
                    Kind.ADVENTURE,
                    bestAdv.name,
                    "开职业回退赚钱（$careerReason）→ 冒险冷启动兜底「${bestAdv.name}」（未封顶且无样本，先攒金币与样本）",
                    sub = bestAdv.subEventType,
                    cause = "开职业·赚钱",
                )
            }
        }

        // 兜底 2：非午夜截断窗口内回退 DayPlanner 打工/冒险兜底（不混入学习课程，同步过滤不可补给的高耗冒险）
        if (remMin > 0) {
            val fitJobs = available.jobs.filter { it.canDo && it.durationMin in 1..remMin }
            val fitAdvs = if (!snap.advGoldCapped && snap.adventureLeft > 0) {
                available.adventures.filter { a ->
                    val durSec = if (a.durationSec > 0L) a.durationSec else a.durationMin * 60L
                    a.canDo && durSec in 1L..(remMin * 60L)
                }
            } else {
                emptyList()
            }
            if (fitJobs.isNotEmpty() || fitAdvs.isNotEmpty()) {
                val earnPlanner = DayPlanner(
                    targetAttr = config.targetAttr,
                    goldReserve = config.goldReserve,
                    staminaFloor = config.staminaFloor,
                    cleanFloor = config.cleanFloor,
                    pkEnabled = config.effectivePkOn && friends != null &&
                        io.github.juwanhwang.autoqqpet.pet.Caps.allows(policy?.dayCount("pk") ?: 0, config.pkMaxPerDay),
                    adventureEnabled = !snap.advGoldCapped && snap.adventureLeft > 0,
                    workFirst = true,
                    goldPerAttr = config.goldPerAttr,
                    learnedTripMinutes = daily.adventureTripMinutesByName(),
                )
                val fallbackDec = earnPlanner.decide(
                    snap.copy(
                        courses = emptyList(),
                        jobs = fitJobs,
                        adventures = fitAdvs,
                        penalizedSubs = emptySet(),
                        feedBlocked = !canFeed,
                        bathBlocked = !canBath,
                    ),
                )
                if (fallbackDec.kind != Kind.IDLE) {
                    val withMax = if (fallbackDec.kind == Kind.WORK || fallbackDec.kind == Kind.STUDY) {
                        fallbackDec.copy(maxDurationSec = remMin * 60L)
                    } else fallbackDec
                    return withMax.copy(
                        reason = "开职业回退赚钱（$careerReason）→ 打工/冒险兜底：${withMax.reason}",
                        cause = "开职业·赚钱",
                    )
                }
            }
        }

        val idleWhy = when {
            remMin <= 0 -> "临近零点（距跨天不足 5 分钟），暂停赚钱并等待跨天刷新"
            available.jobs.size < snap.jobs.size || available.adventures.size < snap.adventures.size ->
                "$careerReason；当前补给受限，暂无可做的低消耗任务，请检查库存和照顾冷却"
            else -> "$careerReason；当前无可执行的赚钱动作（${solverDec.reason}）"
        }
        return Decision(Kind.IDLE, "", idleWhy, cause = "开职业·赚钱无安排")
    }

    private fun earnGoldForCareer(
        snap: Snapshot,
        careerReason: String,
        executeDecision: (Decision, Snapshot) -> String,
        minuteOfDayOverride: Int = -1,
    ): String {
        val d = resolveCareerEarnGoldDecision(snap, careerReason, minuteOfDayOverride)
        if (d.kind == Kind.IDLE) {
            view.careerSnapshot?.let { cur ->
                updateCareerSnapshot(cur.copy(reason = d.reason))
            }
        }
        daily.noteDecision(d.kind.name, d.cause)
        view.lastDecision = "${d.kind} ${d.detail}".trim()
        log("🧮 决策[开职业·赚钱]: ${d.kind} ${d.detail} —— ${d.reason}")
        return executeDecision(d, snap)
    }

    private fun pointsJobs(snap: Snapshot, minuteOfDayOverride: Int): List<JobInfo> {
        val nowMin = minuteOfDayOverride.takeIf { it >= 0 } ?: java.time.LocalTime.now().let { it.hour * 60 + it.minute }
        val timeLeft = remainingMinutesToMidnight(nowMin)
        return snap.jobs.filter {
            it.canDo && it.durationMin in 1..timeLeft && it.points > 0 &&
                it.staminaCost <= snap.stamina && it.cleanCost <= snap.clean
        }
    }

    /** 仅使用对应路线当前能做、有工分且不会跨天的岗位。 */
    private fun careerWorkDecision(
        snap: Snapshot, wait: CareerPlanner.CareerDecision.WaitingManualUnlock, minuteOfDayOverride: Int,
    ): Decision? {
        val node = wait.node
        val work = wait.work
        if (work == null && (node.careerType !in CareerNode.HIDDEN_TYPES || !node.canGoWork || node.canGoStudy)) return null
        if (work != null && view.lastBeggarWork == work) {
            return Decision(Kind.IDLE, "小乞丐", "小乞丐工分尚未上涨，暂停打工，稍后复查", cause = "开职业·等待工分更新")
        }
        val type = (work?.type ?: node.careerType).toLong()
        val jobs = snap.jobs.filter { it.careerType == type && it.canDo && it.durationMin > 0 && it.points > 0 }
        val ready = jobs.filter { it.staminaCost <= snap.stamina && it.cleanCost <= snap.clean }
        val available = pointsJobs(snap, minuteOfDayOverride).filter { it.careerType == type }
        val closing = work?.let { need -> available.filter { it.points >= need.goal - need.current }.minByOrNull { it.durationMin } }
        val job = closing ?: available.maxByOrNull { it.pointsPerHour }
        val reason = if (work != null) wait.reason else "「${node.displayName}」需积累工分"
        val nowMin = minuteOfDayOverride.takeIf { it >= 0 } ?: java.time.LocalTime.now().let { it.hour * 60 + it.minute }
        val maxDurSec = remainingMinutesToMidnight(nowMin).coerceAtLeast(0) * 60L
        if (job != null) return Decision(
            Kind.WORK, job.name, "$reason，先打工「${job.name}」",
            sub = job.subEventType, cause = "开职业·积累工分",
            v2701EventId = job.v2701EventId,
            maxDurationSec = maxDurSec,
        )
        val why = when {
            jobs.isEmpty() -> "暂无该职业可做的工分岗位，请在职业树查看参与条件"
            ready.isEmpty() -> "当前体力或清洁不足，请检查补给"
            else -> "剩余时间不足，跨天后再打工"
        }
        return Decision(Kind.IDLE, node.displayName, "${wait.reason}，$why", cause = "开职业·等待工分岗位")
    }

    /**
     * 「开职业」模式每轮决策与执行：
     * 每轮必读最新 `0x9b62_1` 职业树，按 [CareerPlanner] 决策并处理解锁、回退赚钱、课前预补给、等待手动解锁与完成自动切挡。
     */
    internal fun runCareerTick(
        snap: Snapshot,
        executeDecision: (Decision, Snapshot) -> String = ::execute,
    ): String = runCareerTickAt(snap, minuteOfDayOverride = -1, executeDecision = executeDecision)

    internal fun runCareerTickAt(
        snap: Snapshot,
        minuteOfDayOverride: Int,
        executeDecision: (Decision, Snapshot) -> String = ::execute,
    ): String {
        val owner = currentOwnerKey()
        val unlockOwner = daily.jobUnlockOwner()
        fun ownerChanged(): String {
            view.ensureJobTreeOwner(currentOwnerKey())
            armCareerWait(CareerPlanner.RETRY_WAIT_MS, "career-owner-changed")
            return "career-retry:账号或宠物已切换"
        }
        view.ensureJobTreeOwner(owner)
        var tree: JobTree? = when (val r = jobTreeGateway.fetchTree()) {
            is PetResult.Ok -> r.value
            else -> {
                logCareerRetryThrottled("⚠️ 开职业读取职业树失败：${r.describe()}")
                null
            }
        }
        if (!service.session.matchesCareerOwner(owner)) return ownerChanged()
        val treeOwner = currentOwnerKey()
        val boundOwner = unlockOwner.ifBlank { daily.jobUnlockOwner() }
        fun stillCurrent() = currentOwnerKey() == treeOwner && daily.jobUnlockOwner() == boundOwner
        if (!stillCurrent()) return ownerChanged()
        tree = tree?.let { enrichTreeWithHiddenGildedCourses(it, snap) }
        if (!stillCurrent()) return ownerChanged()
        tree?.let {
            view.noteJobTree(it, owner = treeOwner)
            RunnerView.clearResolvedCareerAlert(alerts, it)
            noteRequiredCareerCoursesLog(it)
        }
        var currentGold = snap.gold

        val etaCourses = view.cachedCourses.ifEmpty {
            CareerPlanner.restoreFullRateCourses(snap.courses, snap.fatigueMin) { k ->
                runCatching { daily.payFirstOf(k) }.getOrDefault(0)
            }
        }

        fun planNow(): CareerPlanner.PlanResult = CareerPlanner.decide(
            CareerPlanner.Input(
                target = config.careerTarget,
                tree = tree,
                courses = snap.courses,
                gold = currentGold,
                goldReserve = config.goldReserve,
                fatigueMin = snap.fatigueMin,
                studyBrake = config.studyBrake,
                hiddenPushTired = config.careerHiddenPushTired,
                stamina = snap.stamina,
                clean = snap.clean,
                feedBlocked = !canFeedNow(snap),
                bathBlocked = !canBathNow(snap),
                readyWorkCareers = pointsJobs(snap, minuteOfDayOverride).mapTo(HashSet()) { it.careerType.toInt() },
                etaCourses = etaCourses,
            ),
        )

        var plan = planNow()
        updateCareerSnapshot(plan.snapshot)

        // 当前目标允许推进三隐藏首个有效层。隐藏职业的额外层级仍需用户授权全职业范围。
        fun canAdvancePrereq(node: CareerNode): Boolean = config.jobAutoUnlockOn &&
            (config.jobAutoUnlockScope == JobAutoUnlocker.SCOPE_ALL ||
                tree?.hiddenTier1(node.careerType)?.nodeKey == node.nodeKey)

        var unlockLoops = 0
        while (unlockLoops < JobAutoUnlocker.MAX_UNLOCKS_PER_RUN) {
            val unlockCandidate: Triple<CareerNode, CareerPlanner.Stage, Boolean>? = when (val d = plan.decision) {
                is CareerPlanner.CareerDecision.NeedUnlock -> Triple(d.node, d.stage, false)
                is CareerPlanner.CareerDecision.WaitingManualUnlock -> {
                    val prereq = d.prerequisiteNode
                    if (prereq != null && canAdvancePrereq(prereq)) Triple(prereq, CareerPlanner.Stage.MASTER, true) else null
                }
                else -> null
            }
            if (unlockCandidate == null) break
            val (node, stage, isPrereq) = unlockCandidate

            // 金币检查前置：无论是否开启自动解锁，只要金币不足解锁费 + 预留金，先赚钱攒够再决定自动解锁或提醒手动解锁
            if (node.unlockCost > 0L && currentGold.toLong() - node.unlockCost < config.goldReserve.toLong()) {
                val deficit = (node.unlockCost + config.goldReserve.toLong() - currentGold.toLong()).coerceAtLeast(1L)
                val earnReason = if (isPrereq) {
                    "属性已达标，正在攒前置「${node.displayName}」解锁金币（还差 $deficit）"
                } else {
                    "属性已达标，正在攒解锁金币（还差 $deficit）"
                }
                val phase = if (stage == CareerPlanner.Stage.HIDDEN) "hidden" else "master"
                updateCareerSnapshot(plan.snapshot.copy(phase = phase, reason = earnReason))
                return earnGoldForCareer(snap.copy(gold = currentGold), earnReason, executeDecision, minuteOfDayOverride)
            }

            if (!config.jobAutoUnlockOn) {
                val msg = "条件已满足，等待手动解锁：${node.displayName}"
                updateCareerSnapshot(plan.snapshot.copy(phase = "waiting_unlock", reason = msg))
                alerts.set(Alerts.CAREER_DONE, msg, Alerts.Level.INFO, incident = "manual_unlock_${node.nodeKey}")
                log("🔔 $msg（需 ${node.unlockCost} 金币；未开启职业自动解锁，已停止学习防止属性溢出）")
                view.noteActivity("idle", msg.take(40))
                onStatusChanged(msg)
                armCareerWait(CareerPlanner.WAITING_MANUAL_RECHECK_MS, "career-manual-unlock")
                return "career-waiting-manual:${node.nodeKey}"
            }

            if (!stillCurrent()) return ownerChanged()
            unlockLoops++
            val policy = buildJobUnlockPolicy(config, tree, preferredKeys = listOf(node.nodeKey))
            val report = jobUnlocker.unlockTarget(
                node = node,
                policy = policy,
                initialTree = tree,
                initialCoins = currentGold.toLong(),
                expectedOwner = boundOwner,
            )
            if (!stillCurrent()) return ownerChanged()
            report.latestTree?.let { tree = enrichTreeWithHiddenGildedCourses(it, snap) }
            report.latestCoins?.let { currentGold = it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
            refreshUnlockView(report)

            val confirmed = report.unlocked.any { it.nodeKey == node.nodeKey } ||
                tree?.findNode(node.careerType, node.level)?.isOwned == true
            if (confirmed) {
                alerts.clear(Alerts.CAREER_DONE)
                log("🎉 开职业已确认解锁「${node.displayName}」，同一轮立即重算下一阶段")
                onStatusChanged("已解锁 ${node.displayName}")
                plan = planNow()
                updateCareerSnapshot(plan.snapshot)
                continue
            }

            val block = report.blocked.firstOrNull { it.nodeKey == node.nodeKey }
            return when (block?.reason) {
                JobAutoUnlocker.SkipReason.INSUFFICIENT_COINS -> {
                    val deficit = (node.unlockCost + config.goldReserve.toLong() - currentGold.toLong()).coerceAtLeast(1L)
                    val earnReason = "属性已达标，正在攒解锁金币（还差 $deficit）"
                    val phase = if (stage == CareerPlanner.Stage.HIDDEN) "hidden" else "master"
                    updateCareerSnapshot(plan.snapshot.copy(phase = phase, reason = earnReason))
                    earnGoldForCareer(snap.copy(gold = currentGold), earnReason, executeDecision, minuteOfDayOverride)
                }
                JobAutoUnlocker.SkipReason.EXCEEDS_SINGLE_CAP,
                JobAutoUnlocker.SkipReason.EXCEEDS_DAILY_CAP,
                -> {
                    updateCareerSnapshot(plan.snapshot.copy(phase = "waiting_unlock", reason = block.detail))
                    alerts.set(Alerts.CAREER_DONE, block.detail, Alerts.Level.INFO, incident = "cap_${node.nodeKey}_${block.reason.name}")
                    log("🛡 开职业暂停学习（受自动解锁上限保护）：${block.detail}")
                    view.noteActivity("idle", block.detail.take(40))
                    onStatusChanged("自动解锁受限：${node.displayName}")
                    armCareerWait(CareerPlanner.WAITING_MANUAL_RECHECK_MS, "career-unlock-cap")
                    "career-unlock-cap:${node.nodeKey}"
                }
                JobAutoUnlocker.SkipReason.PENDING_RECENT,
                JobAutoUnlocker.SkipReason.REREAD_PENDING,
                JobAutoUnlocker.SkipReason.WRITE_UNVERIFIED,
                -> {
                    updateCareerSnapshot(plan.snapshot.copy(phase = "waiting_unlock", reason = block.detail))
                    logCareerRetryThrottled("⏳ 开职业解锁待确认，60秒后重读职业树：${block.detail}")
                    view.noteActivity("waiting", "解锁待确认，60s 后重读")
                    armCareerWait(CareerPlanner.RETRY_WAIT_MS, "career-unlock-verify")
                    "career-unlock-pending:${node.nodeKey}"
                }
                JobAutoUnlocker.SkipReason.WRITE_REJECTED,
                JobAutoUnlocker.SkipReason.REJECT_COOLDOWN,
                JobAutoUnlocker.SkipReason.DAILY_ATTEMPT_LIMIT,
                -> {
                    updateCareerSnapshot(plan.snapshot.copy(phase = "waiting_unlock", reason = block.detail))
                    alerts.set(Alerts.CAREER_DONE, block.detail, Alerts.Level.INFO, incident = "reject_${node.nodeKey}")
                    log("⛔ 开职业解锁被拒或受限：${block.detail}")
                    view.noteActivity("idle", block.detail.take(40))
                    onStatusChanged("职业解锁受阻：${node.displayName}")
                    armCareerWait(CareerPlanner.WAITING_MANUAL_RECHECK_MS, "career-unlock-rejected")
                    "career-unlock-rejected:${node.nodeKey}"
                }
                else -> {
                    val msg = block?.detail ?: report.message.ifBlank { "职业解锁暂未就绪，60秒后重读" }
                    updateCareerSnapshot(plan.snapshot.copy(phase = "waiting_unlock", reason = msg))
                    logCareerRetryThrottled("⏳ 开职业解锁待重试：$msg")
                    view.noteActivity("waiting", msg.take(40))
                    armCareerWait(CareerPlanner.RETRY_WAIT_MS, "career-unlock-retry")
                    "career-unlock-retry:${node.nodeKey}"
                }
            }
        }

        if (!stillCurrent()) return ownerChanged()
        fun executeCareerDecision(dec: CareerPlanner.CareerDecision): String = when (dec) {
            is CareerPlanner.CareerDecision.Study -> {
                alerts.clear(Alerts.CAREER_DONE)
                val moodAdv = pickMoodRecoveryAdventure(snap)
                if (moodAdv != null) {
                    daily.noteDecision(moodAdv.kind.name, moodAdv.cause)
                    view.lastDecision = "${moodAdv.kind} ${moodAdv.detail}".trim()
                    log("🧮 决策[开职业]: ${moodAdv.kind} ${moodAdv.detail} —— ${moodAdv.reason}")
                    executeDecision(moodAdv, snap)
                } else {
                    val d = Decision(
                        kind = Kind.STUDY,
                        detail = dec.course.name,
                        reason = dec.reason,
                        sub = dec.course.subEventType,
                        cause = if (dec.stage == CareerPlanner.Stage.HIDDEN) "开职业·三隐藏" else "开职业·万象宗师",
                        targetAttr = dec.targetAttr,
                        v2701EventId = dec.course.v2701EventId,
                    )
                    daily.noteDecision(d.kind.name, d.cause)
                    view.lastDecision = "${d.kind} ${d.detail}".trim()
                    log("🧮 决策[开职业]: ${d.kind} ${d.detail} —— ${d.reason}")
                    executeDecision(d, snap.copy(gold = currentGold))
                }
            }

            is CareerPlanner.CareerDecision.StudyRequiredCourse -> {
                alerts.clear(Alerts.CAREER_DONE)
                val moodAdv = pickMoodRecoveryAdventure(snap)
                if (moodAdv != null) {
                    daily.noteDecision(moodAdv.kind.name, moodAdv.cause)
                    view.lastDecision = "${moodAdv.kind} ${moodAdv.detail}".trim()
                    log("🧮 决策[开职业·必修课]: ${moodAdv.kind} ${moodAdv.detail} —— ${moodAdv.reason}")
                    executeDecision(moodAdv, snap)
                } else {
                    executeRequiredCareerStudy(
                        dec = dec,
                        snap = snap.copy(gold = currentGold),
                        planSnapshot = plan.snapshot,
                        minuteOfDayOverride = minuteOfDayOverride,
                        executeDecision = executeDecision,
                        onFallback = { fallback -> executeCareerDecision(fallback) },
                    )
                }
            }

            is CareerPlanner.CareerDecision.NeedPreCare -> {
                val d = when {
                    snap.stamina < dec.needStamina && canFeedNow(snap) ->
                        Decision(Kind.FEED, "biscuit", dec.reason, cause = "开职业·课前补给")
                    snap.clean < dec.needClean && canBathNow(snap) ->
                        Decision(Kind.BATH, "soap", dec.reason, cause = "开职业·课前补给")
                    else -> null
                }
                if (d != null) {
                    daily.noteDecision(d.kind.name, d.cause)
                    view.lastDecision = "${d.kind} ${d.detail}".trim()
                    log("🧮 决策[开职业·课前补给]: ${d.kind} ${d.detail} —— ${d.reason}")
                    executeDecision(d, snap.copy(gold = currentGold))
                } else {
                    logCareerRetryThrottled("⚠️ 开职业课前补给受限：${dec.reason}")
                    view.noteActivity("waiting", dec.reason.take(40))
                    armCareerWait(CareerPlanner.RETRY_WAIT_MS, "career-precare-wait")
                    "career-retry:${dec.reason}"
                }
            }

            is CareerPlanner.CareerDecision.NeedUnlock -> {
                val msg = "单轮连续解锁已达上限，60秒后继续处理：${dec.node.displayName}"
                updateCareerSnapshot(plan.snapshot.copy(phase = "waiting_unlock", reason = msg))
                view.noteActivity("waiting", msg.take(40))
                armCareerWait(CareerPlanner.RETRY_WAIT_MS, "career-unlock-next")
                "career-unlock-cap-loop:${dec.node.nodeKey}"
            }

            is CareerPlanner.CareerDecision.FallbackEarnGold -> {
                earnGoldForCareer(snap.copy(gold = currentGold), dec.reason, executeDecision, minuteOfDayOverride)
            }

            is CareerPlanner.CareerDecision.WaitingManualUnlock -> {
                val prereq = dec.prerequisiteNode
                if (prereq != null && canAdvancePrereq(prereq)) {
                    val msg = "单轮连续解锁已达上限，60秒后继续解锁前置：${prereq.displayName}"
                    updateCareerSnapshot(plan.snapshot.copy(phase = "waiting_unlock", reason = msg))
                    view.noteActivity("waiting", msg.take(40))
                    armCareerWait(CareerPlanner.RETRY_WAIT_MS, "career-unlock-next")
                    "career-unlock-cap-loop:${prereq.nodeKey}"
                } else {
                    val work = careerWorkDecision(snap, dec, minuteOfDayOverride)
                    if (work != null) {
                        updateCareerSnapshot(plan.snapshot.copy(
                            phase = when {
                                dec.work != null -> if (work.kind == Kind.WORK) "work" else "waiting_work"
                                work.kind == Kind.WORK -> "hidden"
                                else -> "waiting_unlock"
                            },
                            reason = work.reason,
                        ))
                        if (work.kind == Kind.WORK) {
                            alerts.clear(Alerts.CAREER_DONE)
                            daily.noteDecision(work.kind.name, work.cause)
                            view.lastDecision = "${work.kind} ${work.detail}"
                            log("🧮 ${work.reason}")
                            val result = executeDecision(work, snap.copy(gold = currentGold))
                            if (dec.work != null && result.startsWith("started:work:") && stillCurrent()) {
                                view.lastBeggarWork = dec.work
                            }
                            result
                        } else {
                            val reason = work.reason
                            alerts.set(Alerts.CAREER_DONE, reason, Alerts.Level.INFO, incident = "manual_unlock_${dec.node.nodeKey}")
                            log("🔔 $reason")
                            view.noteActivity("idle", reason.take(40))
                            onStatusChanged(reason)
                            armCareerWait(CareerPlanner.WAITING_MANUAL_RECHECK_MS, "career-waiting-unlock")
                            "career-waiting-manual:${dec.node.nodeKey}"
                        }
                    } else {
                        val reason = dec.reason
                        alerts.set(Alerts.CAREER_DONE, reason, Alerts.Level.INFO, incident = "manual_unlock_${dec.node.nodeKey}")
                        log("🔔 $reason")
                        view.noteActivity("idle", reason.take(40))
                        onStatusChanged(reason)
                        armCareerWait(CareerPlanner.WAITING_MANUAL_RECHECK_MS, "career-waiting-unlock")
                        "career-waiting-manual:${dec.node.nodeKey}"
                    }
                }
            }

            is CareerPlanner.CareerDecision.RetryRead -> {
                logCareerRetryThrottled("⚠️ 开职业等待重读：${dec.reason}")
                view.noteActivity("waiting", dec.reason.take(40))
                armCareerWait(dec.retryAfterMs, "career-retry")
                "career-retry:${dec.reason}"
            }

            is CareerPlanner.CareerDecision.Completed -> {
                if (config.careerAfterDone == "notify") {
                    val msg = "${dec.reason}（仅提醒未切模式）"
                    updateCareerSnapshot(plan.snapshot.copy(phase = "done", reason = msg))
                    alerts.set(Alerts.CAREER_DONE, msg, Alerts.Level.INFO, incident = "done_${dec.target.key}")
                    log("🎉 $msg")
                    view.noteActivity("idle", "开职业已完成（仅提醒）")
                    onStatusChanged("开职业已完成")
                    armCareerWait(10 * 60_000L, "career-done-notify")
                    "career-done:notify"
                } else {
                    val targetMode = resolveAfterDoneMode(config.careerAfterDone, config.careerPrevMode)
                    val switched = onCareerDone(targetMode, modeEpoch, dec.reason)
                    if (switched) {
                        log("🎉 ${dec.reason} → 已触发自动切换至 $targetMode")
                        view.noteActivity("idle", "开职业完成，已切换模式")
                        arm(12_000L, "career-switched")
                        "career-done:switched:$targetMode"
                    } else {
                        log("ℹ️ 开职业完成自动切挡已跳过（模式可能已由用户手动变更），60秒后复查")
                        arm(60_000L, "career-done-skip")
                        "career-done:skipped"
                    }
                }
            }
        }
        return executeCareerDecision(plan.decision)
    }

    private var lastRequiredCourseLogSig: String = ""

    /**
     * 为尚未显现（`???`）且 `0x9b62_1` 未下发 `requiredCourses` 的三隐藏职业（武术家 / 梦境旅人 / 大明星）
     * 补查学习纪念册（`0x9fbf_0(tab=1)` + `0x9fc0_0`）对应必修课是否已出鎏金：
     * - 目标不是三隐藏/一条龙、非 v2701 或三隐藏均已拥有/已下发必修课时 0 发包直接返回；
     * - 优先检查缓存与 `preferredStage`（初级学园）分册，全部目标课程命中即早停，单轮最多拉取 8 册控制包量。
     */
    private fun enrichTreeWithHiddenGildedCourses(tree: JobTree, snap: Snapshot): JobTree {
        if (config.careerTarget == CareerPlanner.CareerTarget.MASTER) return tree
        val isV27 = view.v2701Enabled || snap.v2701StudyCatalog != null || snap.v2701WorkCatalogs.isNotEmpty() || view.studyAlbumList != null
        if (!isV27) return tree
        val needSpecs = CareerNode.HIDDEN_GILDED_COURSE_SPECS.filter { spec ->
            val node = tree.hiddenTier1(spec.careerType) ?: return@filter false
            !node.isOwned && !node.isUnlockable && node.detail.requiredCourses.isEmpty()
        }
        if (needSpecs.isEmpty()) return tree

        val nowMs = System.currentTimeMillis()
        val studyAlbumList = loadStudyAlbums(force = false, nowMs = nowMs) ?: return tree
        if (studyAlbumList.albums.isEmpty()) return tree

        val preferredStages = needSpecs.mapTo(HashSet()) { it.preferredStage }
        val albumStageMap = LinkedHashMap<String, Int>()
        studyAlbumList.sections.forEachIndexed { idx, sec ->
            val st = sec.resolveSchoolStage(fallbackIndex = idx + 1)
            sec.albums.forEach { alb -> if (alb.albumId.isNotBlank()) albumStageMap[alb.albumId] = st }
        }
        val orderedAlbums = studyAlbumList.albums
            .filter { it.albumId.isNotBlank() }
            .sortedWith(
                compareBy<V2701AlbumSummary> {
                    val st = albumStageMap[it.albumId] ?: io.github.juwanhwang.autoqqpet.pet.V2701AlbumSection.resolveSchoolStage(it.sectionName, it.sectionId)
                    when {
                        st in preferredStages -> 0
                        it.unlocked || it.collectedCount > 0 -> 1
                        else -> 2
                    }
                }.thenByDescending { it.unlocked || it.collectedCount > 0 },
            )

        val details = LinkedHashMap<String, V2701AlbumDetail>()
        fun allFound(): Boolean = needSpecs.all { spec ->
            CareerNode.findStudyCourseGildedStatus(spec.courseName, studyAlbumList, details).found
        }

        // 先复用 10 分钟内有效缓存（零发包）
        for (alb in orderedAlbums) {
            val cached = view.studyAlbumDetails[alb.albumId] ?: continue
            val fresh = (nowMs - cached.atMs) in 0L until 10 * 60_000L && cached.summaryCollected == alb.collectedCount
            if (fresh) details[alb.albumId] = cached.detail
        }
        if (!allFound()) {
            var fetched = 0
            for (alb in orderedAlbums) {
                if (alb.albumId in details) continue
                val st = albumStageMap[alb.albumId] ?: io.github.juwanhwang.autoqqpet.pet.V2701AlbumSection.resolveSchoolStage(alb.sectionName, alb.sectionId)
                if (st !in preferredStages && !alb.unlocked && alb.collectedCount <= 0) continue
                if (fetched >= 8) break
                fetched++
                val detail = PetResult.read { service.outdoorV2701.collectionDetail(alb.albumId) }.getOrNull()
                if (detail != null) {
                    view.studyAlbumDetails[alb.albumId] = RunnerView.CachedAlbumDetail(detail, nowMs, alb.collectedCount)
                    details[alb.albumId] = detail
                    if (allFound()) break
                } else {
                    view.studyAlbumDetails[alb.albumId]?.let { details[alb.albumId] = it.detail }
                }
            }
        }
        if (details.isEmpty()) return tree
        return tree.withHiddenGildedFallbacksFromAlbums(studyAlbumList, details)
    }

    private fun noteRequiredCareerCoursesLog(tree: JobTree) {
        val summary = tree.validNodes
            .filter { !it.isOwned && it.detail.hasUnfinishedRequiredCourse }
            .joinToString("；") { n ->
                val cs = n.detail.unfinishedRequiredCourses.joinToString("+") { it.displayLabel }
                "${n.displayName}←$cs"
            }
        if (summary.isNotEmpty() && summary != lastRequiredCourseLogSig) {
            lastRequiredCourseLogSig = summary
            log("📚 职业树(v2701)检测到未完成前置必修课：$summary")
        }
    }

    /**
     * 解析并执行 v2701 开职业前置必修课（如武术家所需的初三《站桩》刷至鎏金）：
     * 1. 优先在当前快照中匹配，否则按 `schoolStage/schoolGrade` 跨年级现查 `0x9fc1_0`；
     * 2. 若目标课被前置课锁住，沿 `prereq` 链自动回溯找到最早的未解锁前置课（最多 5 层，防环）；
     * 3. 找到可学课程后（**即便已结课进入「进阶学习」也照常开课**，直至服务端将 `finished` 置 `true`），检查停课线/跨零点/学费/课前补给后精确钉课开跑；
     * 4. 若目标年级尚未解锁或目录读不到，记录原因并无缝回退执行 [onFallback]（继续常规刷属性和学分，解锁年级后自动切入必修课）。
     */
    private fun executeRequiredCareerStudy(
        dec: CareerPlanner.CareerDecision.StudyRequiredCourse,
        snap: Snapshot,
        planSnapshot: CareerPlanner.CareerProgressSnapshot,
        minuteOfDayOverride: Int,
        executeDecision: (Decision, Snapshot) -> String,
        onFallback: (CareerPlanner.CareerDecision) -> String,
    ): String {
        val rc = dec.course

        fun matchOffer(offers: Collection<V2701StudyOffer>): V2701StudyOffer? {
            if (rc.eventId.isNotBlank()) {
                offers.firstOrNull { it.eventId == rc.eventId }?.let { return it }
            }
            if (rc.courseId.isNotBlank()) {
                offers.firstOrNull { it.eventId == rc.courseId }?.let { return it }
            }
            if (rc.name.isNotBlank()) {
                offers.firstOrNull { it.name == rc.name }?.let { return it }
            }
            return null
        }

        var foundOffer: V2701StudyOffer? = null
        var foundStage = rc.schoolStage
        var foundGrade = rc.schoolGrade
        var failWhy = ""

        // 1) 先查本轮快照（0 额外读包）
        val snapCat = snap.v2701StudyCatalog
        val snapHit = matchOffer(snap.v2701StudyOffers.values)
        if (snapHit != null) {
            foundOffer = snapHit
            if (foundStage <= 0 && snapCat != null && snapCat.offers.any { it.eventId == snapHit.eventId }) {
                foundStage = snapCat.stage
                foundGrade = snapCat.currentGrade?.grade ?: 0
            }
        }

        // 2) 快照未命中 → 跨年级精准定位 `0x9fc1_0`
        if (foundOffer == null) {
            if (rc.schoolStage > 0) {
                val cat = fetchV2701StudyStageGrade(rc.schoolStage, rc.schoolGrade)
                if (cat == null) {
                    failWhy = "读取学园目录失败"
                } else {
                    val requestedGradeLocked = rc.schoolGrade > 0 &&
                        cat.grades.firstOrNull { it.grade == rc.schoolGrade }?.locked == true
                    val hit = matchOffer(cat.offers)
                    if (hit != null) {
                        foundOffer = hit
                        foundStage = cat.stage.takeIf { it > 0 } ?: rc.schoolStage
                        foundGrade = cat.currentGrade?.grade?.takeIf { it > 0 } ?: rc.schoolGrade
                    } else if (requestedGradeLocked) {
                        failWhy = "${rc.sourceTag.ifBlank { "目标年级" }}尚未解锁"
                    } else if (rc.schoolGrade <= 0) {
                        // 有阶段无年级：最多扫描该学园已解锁年级 6 次
                        val probes = cat.grades
                            .filter { !it.locked && it.grade > 0 && it.grade != (cat.currentGrade?.grade ?: 0) }
                            .sortedByDescending { it.grade }
                            .take(6)
                        for (g in probes) {
                            val gCat = fetchV2701StudyStageGrade(rc.schoolStage, g.grade) ?: continue
                            val gHit = matchOffer(gCat.offers)
                            if (gHit != null) {
                                foundOffer = gHit
                                foundStage = gCat.stage.takeIf { it > 0 } ?: rc.schoolStage
                                foundGrade = gCat.currentGrade?.grade?.takeIf { it > 0 } ?: g.grade
                                break
                            }
                        }
                        if (foundOffer == null) failWhy = "目标学园已解锁年级中未找到《${rc.name.ifBlank { rc.eventId }}》"
                    } else {
                        failWhy = "${rc.sourceTag.ifBlank { "目标年级" }}中未找到《${rc.name.ifBlank { rc.eventId }}》"
                    }
                }
            } else {
                // 未携带 stage（极少数情况）：逐阶段浅扫已解锁年级（最多 6 次只读查询）
                var reads = 0
                outer@ for (spec in JobCatalog.V2701Schools.ALL) {
                    if (reads >= 6) break
                    if (snapCat != null && snapCat.stage == spec.stage && snapCat.offers.isNotEmpty()) continue
                    reads++
                    val cat = fetchV2701StudyStageGrade(spec.stage, 0) ?: continue
                    val hit = matchOffer(cat.offers)
                    if (hit != null) {
                        foundOffer = hit
                        foundStage = cat.stage.takeIf { it > 0 } ?: spec.stage
                        foundGrade = cat.currentGrade?.grade ?: 0
                        break@outer
                    }
                    val unlockedGrades = cat.grades
                        .filter { !it.locked && it.grade > 0 && it.grade != (cat.currentGrade?.grade ?: 0) }
                        .sortedByDescending { it.grade }
                    for (g in unlockedGrades) {
                        if (reads >= 6) break@outer
                        reads++
                        val gCat = fetchV2701StudyStageGrade(spec.stage, g.grade) ?: continue
                        val gHit = matchOffer(gCat.offers)
                        if (gHit != null) {
                            foundOffer = gHit
                            foundStage = gCat.stage.takeIf { it > 0 } ?: spec.stage
                            foundGrade = gCat.currentGrade?.grade?.takeIf { it > 0 } ?: g.grade
                            break@outer
                        }
                    }
                }
                if (foundOffer == null) failWhy = "已解锁学园中未找到必修课《${rc.name.ifBlank { rc.eventId }}》"
            }
        }

        // 3) 若目标课本身被前置课锁定，沿 prereq 链自动找到最早可学前置课（最多 5 层，防环）
        var curOffer = foundOffer
        var curStage = foundStage
        var curGrade = foundGrade
        if (curOffer != null && (curOffer.locked || curOffer.buttonText == "未解锁")) {
            val visited = HashSet<String>().apply { add(curOffer.eventId.ifBlank { curOffer.name }) }
            var depth = 0
            while (depth < 5) {
                val cur = curOffer ?: break
                if (!cur.locked && cur.buttonText != "未解锁") break
                val pre = cur.prereq
                if (pre == null) {
                    failWhy = "必修课「${cur.name}」尚未解锁（${cur.toastMsg.ifBlank { "无前置课信息" }}）"
                    curOffer = null
                    break
                }
                val preKey = pre.eventId.ifBlank { pre.name }
                if (preKey.isBlank() || !visited.add(preKey)) {
                    failWhy = "必修课「${cur.name}」前置链存在循环或缺失"
                    curOffer = null
                    break
                }
                depth++
                val preCat = if (pre.stage > 0 && pre.grade > 0) {
                    fetchV2701StudyStageGrade(pre.stage, pre.grade)
                } else null
                val preOffer = preCat?.offers?.firstOrNull {
                    (pre.eventId.isNotBlank() && it.eventId == pre.eventId) ||
                        (pre.name.isNotBlank() && it.name == pre.name)
                }
                if (preOffer == null) {
                    failWhy = "前置课「${pre.name.ifBlank { pre.eventId }}」所在年级尚未解锁"
                    curOffer = null
                    break
                }
                curOffer = preOffer
                curStage = preCat.stage.takeIf { it > 0 } ?: pre.stage
                curGrade = preCat.currentGrade?.grade?.takeIf { it > 0 } ?: pre.grade
            }
            if (curOffer != null && (curOffer.locked || curOffer.buttonText == "未解锁")) {
                failWhy = "前置课「${curOffer.name}」仍未解锁"
                curOffer = null
            }
        }

        val target = curOffer
        if (target == null || target.eventId.isBlank()) {
            log("ℹ️ 开职业必修课「${rc.displayLabel}」暂无法直接开课（${failWhy.ifBlank { "目标年级未解锁" }}），先回退常规推进")
            return onFallback(dec.fallbackDecision)
        }

        // 4) 核对实际课程耗时下的停课线、跨零点窗口、学费预算与体力/清洁补给
        val minFactor = CareerPlanner.studyMinFactor(config.studyBrake)
        if (!dec.pushedThroughTired && minFactor > 0.0 && target.durationMin > 0 &&
            OptimalPlanner.tierFactor(snap.fatigueMin, target.durationMin) < minFactor - 1e-9
        ) {
            val brakeReason = "已达到学习停课线（必修课「${target.name}」需 ${target.durationMin} 分钟），先赚钱"
            return earnGoldForCareer(snap, brakeReason, executeDecision, minuteOfDayOverride)
        }

        val nowMin = minuteOfDayOverride.takeIf { it >= 0 } ?: java.time.LocalTime.now().let { it.hour * 60 + it.minute }
        val remMin = remainingMinutesToMidnight(nowMin)
        if (remMin <= 0 || (target.durationMin > 0 && target.durationMin > remMin)) {
            val why = "临近零点，剩余时间不足以完成必修课「${target.name}」（需 ${target.durationMin} 分钟），先回退处理"
            log("ℹ️ $why")
            return onFallback(dec.fallbackDecision)
        }

        val goldBudget = (snap.gold - config.goldReserve).coerceAtLeast(0).toLong()
        if (target.goldCost > goldBudget) {
            val deficit = (target.goldCost - goldBudget).coerceAtLeast(1L)
            val earnReason = "必修课「${target.name}」学费不足（还差 $deficit 金币），先赚钱"
            updateCareerSnapshot(planSnapshot.copy(reason = earnReason))
            return earnGoldForCareer(snap, earnReason, executeDecision, minuteOfDayOverride)
        }

        val needStamina = target.staminaCost.toInt()
        val needClean = target.cleanCost.toInt()
        if (target.ownerNeedCare || snap.stamina < needStamina || snap.clean < needClean) {
            val careDec = when {
                snap.stamina < needStamina && canFeedNow(snap) ->
                    Decision(
                        Kind.FEED,
                        "biscuit",
                        "必修课「${target.name}」需体力 $needStamina（当前 ${snap.stamina}），先喂食补给",
                        cause = "开职业·必修课补给",
                    )
                snap.clean < needClean && canBathNow(snap) ->
                    Decision(
                        Kind.BATH,
                        "soap",
                        "必修课「${target.name}」需清洁 $needClean（当前 ${snap.clean}），先洗澡补给",
                        cause = "开职业·必修课补给",
                    )
                else -> null
            }
            if (careDec != null) {
                daily.noteDecision(careDec.kind.name, careDec.cause)
                view.lastDecision = "${careDec.kind} ${careDec.detail}".trim()
                log("🧮 决策[开职业·必修课补给]: ${careDec.kind} ${careDec.detail} —— ${careDec.reason}")
                return executeDecision(careDec, snap)
            }
            if (!target.canDo) {
                log("ℹ️ 开职业必修课「${target.name}」补给受限且暂不可开课，回退常规推进")
                return onFallback(dec.fallbackDecision)
            }
        }
        if (!target.canDo) {
            log("ℹ️ 开职业必修课「${target.name}」暂不可开课（${target.toastMsg.ifBlank { "条件未就绪" }}），回退常规推进")
            return onFallback(dec.fallbackDecision)
        }

        val isPrereq = (rc.eventId.isNotBlank() && target.eventId != rc.eventId) ||
            (rc.eventId.isBlank() && rc.name.isNotBlank() && target.name != rc.name)
        val locTag = if (curStage > 0) JobCatalog.V2701Schools.formatStageGrade(curStage, curGrade) else rc.sourceTag
        val finalReason = buildString {
            append(dec.reason)
            if (isPrereq) append(" → 先修前置课「${target.name}」")
            else if (target.effectiveIsCompleted) append("（已结课，继续进阶学习直至达成条件）")
            if (locTag.isNotEmpty()) append(" [$locTag]")
        }
        updateCareerSnapshot(planSnapshot.copy(reason = finalReason))
        val d = Decision(
            kind = Kind.STUDY,
            detail = target.name,
            reason = finalReason,
            sub = target.toCourseInfo().subEventType,
            cause = "开职业·前置必修课",
            targetAttr = dec.targetAttr.takeIf { it != Attr.NONE },
            v2701EventId = target.eventId,
            schoolStage = curStage,
            schoolGrade = curGrade,
            pinExactEvent = true,
        )
        daily.noteDecision(d.kind.name, d.cause)
        view.lastDecision = "${d.kind} ${d.detail}".trim()
        log("🧮 决策[开职业·必修课]: ${d.kind} ${d.detail} —— ${d.reason}")
        return executeDecision(d, snap)
    }

    // ———————————————— 【一键冲榜】主循环调度 ————————————————

    private fun rankTodayRounds(): Int =
        if (config.rankTrack == RankPlanner.Track.WORK) daily.count("work") else daily.count("study")

    /** 更新冲榜实时预览快照（无网络包开销，供进行中/照顾中/提醒等待期保持 UI 鲜活）。 */
    internal fun ensureRankPreviewIfNeeded(
        busyLabel: String = "",
        nowMs: Long = System.currentTimeMillis(),
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ) {
        if (!config.rankMode) return
        val gold = view.values?.gold?.toInt() ?: 0
        view.rankSnapshot = RankPlanner.buildPreviewSnapshot(
            track = config.rankTrack,
            nowMs = nowMs,
            targetWeekMonday = config.rankTargetWeekMonday,
            gold = gold,
            todayRounds = rankTodayRounds(),
            busyLabel = busyLabel,
            zone = zone,
        )
    }

    /**
     * 冲榜周日蓄力/定榜等待期的零目录读快速通道：
     *  - 冲榜周日 22:01 起 → 无需刷目录，按设置切换模式或提醒；
     *  - 冲榜周日 21:58 起 → 无需刷目录，依次等待 22:00 定榜、22:01 后续操作；
     *  - 开榜前周日若已缓存过当日卡分起跑时刻且距离起跑仍 > 6 分钟 → 无需重复拉学工目录，省包防风控，
     *    但每 5 分钟仍完整走完 `story.status()` + `RecallGuard` + `CARE` + `CHORES`，被雇照样秒召回。
     */
    private fun tryFastRankWait(
        v: io.github.juwanhwang.autoqqpet.pet.PetValues,
        owner: String,
        nowMs: Long = System.currentTimeMillis(),
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): String? {
        val zdt = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
        val date = zdt.toLocalDate()
        val todayDay = date.toEpochDay().toInt()
        val nowMin = zdt.hour * 60 + zdt.minute
        val weekMonday = RankPlanner.resolveTargetWeekMonday(config.rankTargetWeekMonday, nowMs, zone)
        val diff = todayDay - weekMonday
        val gold = v.gold.toInt()
        val rounds = rankTodayRounds()

        if (diff > 6 || (diff == 6 && nowMin >= RankPlanner.FINAL_END_MIN)) {
            val snap = RankPlanner.buildPreviewSnapshot(config.rankTrack, nowMs, weekMonday, gold, rounds, zone = zone)
            view.rankSnapshot = snap
            if (snap.nextMilestoneAt == 0L) return handleRankDone(snap.reason, snap)
            flushRankDeferredWork()
            view.noteActivity("waiting", snap.reason.take(40))
            armRankWait(snap.nextMilestoneAt, RankPlanner.PREP_POLL_MS, nowMs)
            return "rank-wait-lock"
        }

        if (diff < 0) {
            val cached = rankPrepCache
            if (cached != null && cached.owner == owner && cached.track == config.rankTrack &&
                cached.epochDay == todayDay && nowMin < cached.launchMin - 6
            ) {
                val launchAt = date.atTime(cached.launchMin / 60, cached.launchMin % 60)
                    .atZone(zone).toInstant().toEpochMilli()
                val reason = "周日蓄力不出门保留满状态，${RankPlanner.formatHm(cached.launchMin)} 自动派「${cached.taskName}（${cached.durationMin}分）」跨零点卡分"
                view.rankSnapshot = RankPlanner.RankProgressSnapshot(
                    at = nowMs,
                    track = config.rankTrack.key,
                    phase = RankPlanner.Phase.PREP_WAIT.key,
                    targetWeekMonday = weekMonday,
                    dayIndex = 0,
                    nextMilestoneText = "今晚 ${RankPlanner.formatHm(cached.launchMin)} 跨零点卡分（${cached.durationMin}分）",
                    nextMilestoneAt = launchAt,
                    reason = reason,
                    goldWarning = gold in 0 until RankPlanner.RECOMMENDED_GOLD,
                    currentGold = gold,
                    todayRounds = rounds,
                )
                flushRankDeferredWork()
                view.noteActivity("waiting", "周日蓄力等 ${RankPlanner.formatHm(cached.launchMin)} 卡分")
                armRankWait(launchAt, RankPlanner.PREP_POLL_MS, nowMs)
                return "rank-prep-wait"
            }
        }
        return null
    }

    /** 安排冲榜精准等待：临近目标时刻直连 `rank-exact`（零抖动），远期按 5 分钟防被雇巡检并兼顾福袋/火花。 */
    private fun armRankWait(untilMs: Long, checkEveryMs: Long, nowMs: Long = System.currentTimeMillis()) {
        val remainMs = (untilMs - nowMs).coerceAtLeast(1_000L)
        val pollMs = checkEveryMs.coerceAtLeast(5_000L)
        val bagWaitMs = chores.coinBagWaitMs(nowMs)
        val sparkWaitMs = chores.sparkWaitMs(nowMs)
        val choreWaitMs = minOf(bagWaitMs, sparkWaitMs)
        if (remainMs <= pollMs && remainMs <= choreWaitMs) {
            armAt(untilMs, if (config.effectiveRankTurbo) "rank-exact" else "rank-launch", maxWallMs = untilMs)
            return
        }
        val stepMs = minOf(remainMs, pollMs, choreWaitMs)
        val tag = when {
            bagWaitMs < pollMs && bagWaitMs <= sparkWaitMs && bagWaitMs < remainMs -> "coinbag"
            sparkWaitMs < pollMs && sparkWaitMs < remainMs -> "spark"
            else -> "rank-wait"
        }
        armAt(nowMs + stepMs, tag, maxWallMs = untilMs)
    }

    private fun handleRankDone(reason: String, snap: RankPlanner.RankProgressSnapshot): String {
        if (config.rankAfterDone == "notify") {
            val msg = "$reason（仅提醒未切模式）"
            view.rankSnapshot = snap.copy(phase = RankPlanner.Phase.DONE.key, reason = msg)
            alerts.set(Alerts.RANK_DONE, msg, Alerts.Level.INFO, incident = "done_${config.rankTrack.key}_${snap.targetWeekMonday}")
            log("🏆 $msg")
            view.noteActivity("idle", "本周冲榜已定榜（仅提醒）")
            onStatusChanged("本周冲榜已定榜")
            armCareerWait(30 * 60_000L, "rank-done-notify")
            return "rank-done:notify"
        }
        val targetMode = resolveAfterDoneMode(config.rankAfterDone, config.rankPrevMode)
        val switched = onRankDone(targetMode, modeEpoch, reason)
        return if (switched) {
            log("🏆 $reason → 已触发自动切换至 $targetMode")
            view.noteActivity("idle", "冲榜已定榜，已切回日常模式")
            arm(12_000L, "rank-switched")
            "rank-done:switched:$targetMode"
        } else {
            log("ℹ️ 冲榜定榜自动切挡已跳过（模式可能已由用户手动变更），60秒后复查")
            arm(60_000L, "rank-done-skip")
            "rank-done:skipped"
        }
    }

    /** 一键冲榜主决策与执行入口（可被单测直接注入时钟与执行器验证全周期状态机）。 */
    internal fun runRankTick(
        snap: Snapshot,
        nowMs: Long = System.currentTimeMillis(),
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        executeDecision: (Decision, Snapshot) -> String = ::execute,
    ): String {
        activeStep = null
        val owner = currentOwnerKey()
        val studyAttr = if (config.balancedStudy) {
            StudyRotation.orderFrom(daily.studyRotationNext()).firstOrNull() ?: config.targetAttr
        } else {
            config.targetAttr
        }
        val plan = RankPlanner.decide(
            RankPlanner.Input(
                track = config.rankTrack,
                nowMs = nowMs,
                zone = zone,
                targetWeekMonday = config.rankTargetWeekMonday,
                gold = snap.gold,
                stamina = snap.stamina,
                clean = snap.clean,
                canFeed = canFeedNow(snap),
                canBath = canBathNow(snap),
                targetAttr = studyAttr,
                balancedStudy = false,
                courses = snap.courses,
                jobs = snap.jobs,
                preferredCareerType = config.activeWorkCareer,
                todayRounds = rankTodayRounds(),
            ),
        )
        view.rankSnapshot = plan.snapshot

        // 周日蓄力期缓存目录算出的精确起跑时刻，后续 5 分钟巡检免重复拉目录
        if (plan.snapshot.phase == RankPlanner.Phase.PREP_WAIT.key && plan.snapshot.dayIndex == 0) {
            val zdt = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
            val nowMin = zdt.hour * 60 + zdt.minute
            val todayDay = zdt.toLocalDate().toEpochDay().toInt()
            val chosen = if (config.rankTrack == RankPlanner.Track.WORK) {
                RankPlanner.pickCrossMidnightWork(snap.jobs, config.activeWorkCareer, nowMin)?.let { it.name to it.durationMin }
            } else {
                RankPlanner.pickCrossMidnightStudy(snap.courses, studyAttr, false, nowMin)?.let { it.name to it.durationMin }
            }
            if (chosen != null) {
                rankPrepCache = RankPrepCache(
                    owner = owner,
                    track = config.rankTrack,
                    epochDay = todayDay,
                    launchMin = RankPlanner.crossMidnightLaunchMin(chosen.second),
                    taskName = chosen.first,
                    durationMin = chosen.second,
                )
            }
        } else {
            rankPrepCache = null
        }

        return when (val dec = plan.decision) {
            is RankPlanner.RankDecision.DispatchWork -> {
                alerts.clear(Alerts.RANK_DONE)
                val cause = when {
                    dec.isCrossMidnight -> "冲榜·跨零点卡分"
                    dec.isTailFinisher -> "冲榜·尾盘短工"
                    else -> "冲榜·工分连轴"
                }
                val zdtNow = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
                val nowMinRank = zdtNow.hour * 60 + zdtNow.minute
                val minCrossSec = if (dec.isCrossMidnight) {
                    ((24 * 60 - nowMinRank + RankPlanner.CROSS_MIDNIGHT_BUFFER_MIN).coerceAtLeast(1) * 60L)
                } else 0L
                val d = Decision(
                    kind = Kind.WORK,
                    detail = dec.job.name,
                    reason = dec.reason,
                    sub = dec.job.subEventType,
                    cause = cause,
                    v2701EventId = dec.job.v2701EventId,
                    crossMidnight = dec.isCrossMidnight,
                    minDurationSec = minCrossSec,
                )
                daily.noteDecision(d.kind.name, d.cause)
                view.lastDecision = "${d.kind} ${d.detail}".trim()
                log("🏆 决策[冲榜·工分]: ${d.kind} ${d.detail} —— ${d.reason}")
                executeDecision(d, snap)
            }

            is RankPlanner.RankDecision.DispatchStudy -> {
                alerts.clear(Alerts.RANK_DONE)
                val cause = when {
                    dec.isCrossMidnight -> "冲榜·跨零点卡分"
                    dec.isTailFinisher -> "冲榜·尾盘短课"
                    else -> "冲榜·学分连轴"
                }
                val zdtNow = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
                val nowMinRank = zdtNow.hour * 60 + zdtNow.minute
                val minCrossSec = if (dec.isCrossMidnight) {
                    ((24 * 60 - nowMinRank + RankPlanner.CROSS_MIDNIGHT_BUFFER_MIN).coerceAtLeast(1) * 60L)
                } else 0L
                val d = Decision(
                    kind = Kind.STUDY,
                    detail = dec.course.name,
                    reason = dec.reason,
                    sub = dec.course.subEventType,
                    cause = cause,
                    v2701EventId = dec.course.v2701EventId,
                    crossMidnight = dec.isCrossMidnight,
                    minDurationSec = minCrossSec,
                )
                daily.noteDecision(d.kind.name, d.cause)
                view.lastDecision = "${d.kind} ${d.detail}".trim()
                log("🏆 决策[冲榜·学分]: ${d.kind} ${d.detail} —— ${d.reason}")
                executeDecision(d, snap)
            }

            is RankPlanner.RankDecision.NeedPreCare -> {
                val d = when {
                    snap.stamina < dec.needStamina && canFeedNow(snap) ->
                        Decision(Kind.FEED, "biscuit", dec.reason, cause = "冲榜·开工补给")
                    snap.clean < dec.needClean && canBathNow(snap) ->
                        Decision(Kind.BATH, "soap", dec.reason, cause = "冲榜·开工补给")
                    else -> null
                }
                if (d != null) {
                    daily.noteDecision(d.kind.name, d.cause)
                    view.lastDecision = "${d.kind} ${d.detail}".trim()
                    log("🏆 决策[冲榜·补给]: ${d.kind} ${d.detail} —— ${d.reason}")
                    executeDecision(d, snap)
                } else {
                    log("⚠️ 冲榜开工补给受限：${dec.reason}")
                    view.noteActivity("waiting", dec.reason.take(40))
                    armCareerWait(RankPlanner.BLOCKED_WAIT_MS, "rank-precare-wait")
                    "rank-precare-blocked"
                }
            }

            is RankPlanner.RankDecision.WaitUntil -> {
                alerts.clear(Alerts.RANK_DONE)
                flushRankDeferredWork()
                log("⏳ 冲榜等待：${dec.reason}")
                view.noteActivity("waiting", dec.reason.take(40))
                armRankWait(dec.untilMs, dec.checkEveryMs, nowMs)
                "rank-wait:${plan.snapshot.phase}"
            }

            is RankPlanner.RankDecision.Blocked -> {
                if (dec.reason.contains("金币不足")) {
                    alerts.set(Alerts.RANK_DONE, dec.reason, Alerts.Level.ACTION, incident = "gold_low_${config.rankTrack.key}")
                }
                flushRankDeferredWork()
                log("⚠️ 冲榜暂缓：${dec.reason}")
                view.noteActivity("idle", dec.reason.take(40))
                armCareerWait(dec.waitMs, "rank-blocked")
                "rank-blocked:${dec.reason}"
            }

            is RankPlanner.RankDecision.Done -> handleRankDone(dec.reason, plan.snapshot)
        }
    }

    /** 结算明细（1000 回包优先，没有再读 0x9874）→ 今日实收、按档位学习实收金币、实收低于预期判降效。 */
    private fun readSettlement(storyId: String, pre: io.github.juwanhwang.autoqqpet.pet.StoryOutcome? = null, kindHint: String = "") {
        val kind = kindHint.ifEmpty { if (storyId == daily.pendingId()) daily.pendingKind() else "" }
        val sub = if (storyId == daily.pendingId()) daily.pendingSub() else 0L
        val expected = if (storyId == daily.pendingId()) daily.pendingExpected() else 0
        val s = if (pre != null && pre.rewards.isNotEmpty()) io.github.juwanhwang.autoqqpet.pet.Settlement(storyId, emptyList(), pre.rewards)
        else PetResult.read { service.story.settlementView(storyId, System.currentTimeMillis()) }.getOrNull() ?: return
        io.github.juwanhwang.autoqqpet.pet.FatigueText.detect(*s.narrative.toTypedArray())?.let { noteTiredText(sub, it, "结算叙事") }
        // 结构化结算记录：一行一趟、自带 id/种类/金币，事后解析不用再靠上下文给“实收”行配对（2026-10-17 分析全天日志时的教训）
        log("🧾 结算记录 id=$storyId kind=${kind.ifEmpty { "?" }} name=\"${pre?.name ?: ""}\" gold=${s.gold} rewards=" + s.rewards.joinToString(",") { "${it.name}:${it.amount}" })
        if (s.rewards.isEmpty()) { log("🧾 结算明细未认出奖励条目（${s.narrative.size} 行叙事）"); return }
        daily.attachRewards(storyId, s.rewards)   // 统一账本：实收记到这趟自己的台账行上（行未落账先缓冲）
        log("🧾 实收：" + s.rewards.joinToString(" ") { "${it.name}+${it.amount}" })
        val pendingDur = daily.pendingDuration()
        val pendingCareer = daily.pendingCareer()
        if (kind == "work" && pre?.hiredSide != true && !daily.isConfirmedHired(storyId) &&
            (sub > 0 || (pendingDur > 0 && pendingCareer > 0))
        ) {
            // 另按「职业+时长」记一份（w2c/hc 键）：岗位编号会随职业升级漂移、v2701 动态委托也不绑定旧 sub，
            // 职业与时长是固定结构——定价以这份账为准（见 CatalogReader.withLearned），旧编号账仅在非合成旧 sub 时写。
            val dur = pendingDur
            val career = pendingCareer
            val isLegacySub = sub > 0 && !io.github.juwanhwang.autoqqpet.pet.V2701Proto.isSyntheticSub(sub)
            if (pre?.employerSide == true) {
                if (isLegacySub) daily.learnReward("h$sub", s.gold, s.points)
                if (dur > 0 && career > 0) daily.learnReward("hc${career}t$dur", s.gold, s.points)
            } else {
                val full = OptimalPlanner.fullTierEquivalent(s.gold, daily.fatigueMinutes() - dur, dur)
                if (isLegacySub) daily.learnReward("w2$sub", full, s.points)
                if (dur > 0 && career > 0) daily.learnReward("w2c${career}t$dur", full, s.points)
            }
        }
        if (kind == "adventure") noteAdventureGold(s.gold, daily.pendingDuration(), s.points)
        // 实收只用于校准/学习（learnReward），不再据此剔档
        PayMonitor.settlementDrop(kind, expected, s)?.let { log("🧾 档位 #$sub $it（仅记录，决策按当前目录报酬）") }
    }

    /**
     * 冒险真实耗时记账（求解器修准用，聚合与口径在 [io.github.juwanhwang.autoqqpet.pet.AdvPace]）：
     * 本模块派出的冒险结案时，按登记里的派发时刻算整趟墙钟记一笔。
     * [completed] 只认「跑完并结算」；被天色不对召回、结算被拒收尾的趟只记耗时不记完成——
     * 它们实打实吃掉了墙钟，求解器算「每完成一趟的真实耗时」时要把这段时间摊进去。
     * 登记没有派发时刻的（接手/外部任务）不记：起算点不准，宁可少样本不要假样本。
     * 与金币口径互不干扰：到顶连段与 learnReward 的记账都在 [noteAdventureGold] 那边，本函数不碰。
     */
    private fun noteAdventurePace(completed: Boolean) {
        val at = daily.pendingDispatchedAt()
        if (at <= 0) return
        val elapsed = System.currentTimeMillis() - at
        if (elapsed <= 0) return
        daily.noteAdventureTrip(daily.pendingName(), elapsed, completed)
    }

    /**
     * 冒险金币日上限的经验判定（2026-10-16 全天日志实测：金币来自「偶遇/捡到」两类事件，
     * 16:01 累计 5375 后这两类事件整体消失、只剩天气事件，服务器不给任何到顶文案，所以只能靠数据判）。
     * 累计与连段记在 counts（adv_gold / adv_nogold_streak，随跨天清零）；判到顶后打 [DailyStore.noteAdvGoldCapped]，
     * 自动/只冒险模式当天不再派冒险（排班不读这个标记，照常按用户的计划走）。
     * 判到顶后不再喂 learnReward；判定窗口内已喂的连段 0 样本在判定当刻回滚，免得拉低收益估算。
     * 天色不对召回的趟同样计入连段、同样喂 learnReward：实测规律是没出金币有且仅有天气不好
     * 这一种情况（没有天气提示的趟必有金币），天气趟正是奖池枯竭的唯一证据；门槛 30 也是按
     * 2026-10-16 全天含天气趟的最长自然连段（15 趟）取两倍定的。召回功能上线时曾把天气趟
     * 排除在连段外，到顶判定从此永远攒不满、事实上失效（2026-10-29 复盘恢复原设计）。
     */
    private fun noteAdventureGold(gold: Long, durMin: Int, points: Long) {
        if (gold > 0) {
            daily.setCount("adv_gold", daily.count("adv_gold") + gold.toInt())
            daily.setCount("adv_nogold_streak", 0)
        } else {
            daily.setCount("adv_nogold_streak", daily.count("adv_nogold_streak") + 1)
        }
        val streak = daily.count("adv_nogold_streak")
        if (!daily.advGoldCapped() && daily.count("adv_gold") > 0 && streak >= ADV_NOGOLD_STREAK) {
            daily.noteAdvGoldCapped()
            daily.noteAdvCapObserved(daily.count("adv_gold"))   // 池深标定：求解器按最近一次观测估余量
            daily.rollbackAdventureZeros(durMin, streak)       // 连段这批 0 样本是到顶后喂的，从学习均值里回滚
            log("🪙 今日冒险金币已达上限（累计约 ${daily.count("adv_gold")}，连续 $streak 趟无金币），今天不再派冒险")
        }
        // 天气趟的 0 样本照常喂收益学习：真到顶时判定那一刻会把连段这批 0 样本回滚掉，不拉低估值
        // 收益学习按时长记账（a<时长分钟>）：冒险名可能随版本/等级变化，时长是固定结构
        if (!daily.advGoldCapped()) daily.learnReward("a$durMin", gold, points)
    }

    /** 记一笔余额观测；若判出非模块场外/活动支出，累计记入 gold.ext_out 并同步下调求解器底线，这里留一行日志说明。 */
    private fun noteGoldObserved(gold: Int) {
        val unexplained = daily.noteGold(gold)
        if (unexplained > 0) log("📉 检测到场外/活动支出 $unexplained 金币（今日累计 ${daily.goldExternalOut()}，已剔除不计亏损），求解器底线调整为 ${daily.goldStart()}")
    }

    /** 本轮学习的目标属性：选了「均衡」时按轮转指针与本轮可用课程定（见 [StudyRotation]），否则就是设置里的目标属性。 */
    private fun studyTargetAttr(snap: Snapshot): Attr =
        if (config.balancedStudy) StudyRotation.resolve(daily.studyRotationNext(), snap.courses.filter { it.canDo }.map { it.attr }.toSet())
        else config.targetAttr

    /** 最优调度（adv_mode=auto）：把实时快照喂给求解器，所有目标（含金币优先）均统一按扣除补给后的净收益比价求解；求解异常时退回旧逻辑。 */
    private fun solverDecision(snap: Snapshot, goalOverride: AutoGoal? = null, minuteOfDayOverride: Int = -1): Decision {
        val goal = goalOverride ?: config.autoGoal
        val input = solverInput(snap, goal, minuteOfDayOverride)
        val plan = runCatching { OptimalPlanner.solve(input) }
            .onFailure { log("🧮 最优调度求解失败，退回旧逻辑：${it.message}") }
            .getOrNull()
        val first = plan?.first ?: return if (plan == null) planner.decide(snap)
            else Decision(Kind.IDLE, "", "最优调度：当前距 00:00 无划算的不跨天安排，等待跨天刷新", cause = "最优·无安排")
        val goalCn = when (goal) { AutoGoal.GOLD -> "金币优先"; AutoGoal.POINTS -> "工分优先"; AutoGoal.ATTR -> "属性优先" }
        val kind = when (first.kind) {
            OptimalPlanner.ActKind.STUDY -> Kind.STUDY
            OptimalPlanner.ActKind.WORK -> Kind.WORK
            OptimalPlanner.ActKind.ADVENTURE -> Kind.ADVENTURE
            OptimalPlanner.ActKind.FEED -> Kind.FEED
            OptimalPlanner.ActKind.BATH -> Kind.BATH
        }
        // 求解器按“即时补给”建模（计划里补给已折进各动作）；真开工时体力/清洁不够，先走一趟照顾，下一轮重解接着排
        val matchedCourse = if (first.kind == OptimalPlanner.ActKind.STUDY) {
            snap.courses.firstOrNull { it.subEventType == first.sub && it.name == first.name }
        } else null
        val matchedJob = if (first.kind == OptimalPlanner.ActKind.WORK) {
            snap.jobs.firstOrNull { it.subEventType == first.sub && it.name == first.name }
        } else null
        val costs = when (first.kind) {
            OptimalPlanner.ActKind.STUDY -> matchedCourse?.let { it.staminaCost to it.cleanCost }
            OptimalPlanner.ActKind.WORK -> matchedJob?.let { it.staminaCost to it.cleanCost }
            OptimalPlanner.ActKind.ADVENTURE -> snap.adventures.firstOrNull { it.subEventType == first.sub && it.name == first.name }?.let { it.staminaCost to it.cleanCost }
            else -> null
        }
        if (costs != null && snap.stamina < costs.first)
            return Decision(Kind.FEED, "biscuit", "最优调度[$goalCn]：先补体力（${snap.stamina} < 需 ${costs.first}）再开工", cause = "最优·先照顾")
        if (costs != null && snap.clean < costs.second)
            return Decision(Kind.BATH, "soap", "最优调度[$goalCn]：先补清洁（${snap.clean} < 需 ${costs.second}）再开工", cause = "最优·先照顾")
        val maxDurSec = ((input.endMin - input.nowMin).coerceAtLeast(0) * 60L)
        val v27EventId = matchedCourse?.v2701EventId ?: matchedJob?.v2701EventId ?: ""
        val chosenAttr = matchedCourse?.attr?.takeIf { it != Attr.NONE && it != Attr.RANDOM }
        return Decision(
            kind, first.name, "最优调度[$goalCn]：${plan.summary}", sub = first.sub, cause = "最优·$goalCn",
            targetAttr = chosenAttr, v2701EventId = v27EventId, maxDurationSec = maxDurSec,
        )
    }

    /**
     * 求解器输入：全部来自实时目录/快照/结算学习（不定死任何单趟产出）。
     * 口径：目录与学习值按“满档基准”喂入，疲劳由求解器按官方三档往后折算；
     * 冒险期望来自结算学习（a<名字>），没样本又没目录价的冒险不进计划（没数据不猜）。
     * 池深：最近一次到顶观测（advCapObserved），没观测过用 2026-10-16 实测 5375 作先验，触发一次就换真值；
     * 估算只用来收敛规划，未触发到顶判定前剩余池留试探余量、不归零停派（见下方 poolLeft）。
     */
    private fun solverInput(snap: Snapshot, goal: AutoGoal = config.autoGoal, minuteOfDayOverride: Int = -1): OptimalPlanner.Input {
        val lt = java.time.LocalTime.now()
        val capEst = daily.advCapObserved().takeIf { it > 0 } ?: 5375
        val scopedAdvs = if (snap.adventureLeft <= 0) emptyList()
            else adventureNameScope(snap.adventures.filter { it.canDo }, config.autoAdvName)
        val advs = scopedAdvs.mapNotNull { a ->
            // 期望来源：今天活池样本的学习均值（为正才用，≤0 按未判——见 DailyStore.adventureEvGold）
            // → 昨天活池实收（种子）→ 目录值；用户显式指定冒险且尚无历史样本时给正净收益兜底，避免首次就被剪枝
            val explicit = config.autoAdvName.isNotBlank() && a.name == config.autoAdvName
            val ev = daily.adventureEvGold(a.durationMin)
                ?: if (a.incomeKnown) a.income.toDouble()
                else if (explicit) {
                    val supply = a.staminaCost / 10.0 * config.biscuitPrice + a.cleanCost / 10.0 * config.soapPrice
                    maxOf(supply + 20.0, 20.0)
                } else null
            ev?.let {
                OptimalPlanner.AdventureIn(
                    a.name, a.subEventType, it,
                    // 一趟的周期同样优先用实测真实耗时（它本身已含间隔/等待/召回摊销，不再另加任务间隔）；没样本回退名义时长+间隔
                    cycleMin = daily.adventureTripMinutes(a.name) ?: ((a.durationSec + config.taskGapSec) / 60.0),
                    staminaCost = a.staminaCost, cleanCost = a.cleanCost,
                )
            }
        }
        // 剩余池：池深是估算（实测到顶值或 2026-10-16 先验），估算减到零不等于真到顶——
        // 真到顶只认「连续 30 趟无金币」的连段判定（见 noteAdventureGold）。未触发判定前
        // 永远留约一批（ADV_BATCH 趟）的期望金币作试探余量，让趟继续跑、连段继续攒；
        // 判定一触发，advGoldCapped 接管归零，并记下当日真实池深替换估算。
        val maxAdvEv = advs.maxOfOrNull { it.evGold } ?: 0.0
        val probeFloor = maxAdvEv * OptimalPlanner.ADV_BATCH
        val rawPoolLeft = if (daily.advGoldCapped() || snap.adventureLeft <= 0) 0.0
            else maxOf((capEst - daily.count("adv_gold")).toDouble(), probeFloor)
        val poolLeft = if (snap.adventureLeft in 1 until Int.MAX_VALUE && maxAdvEv > 0.0) {
            minOf(rawPoolLeft, snap.adventureLeft * maxAdvEv)
        } else rawPoolLeft
        // 雇佣定价：自动雇佣开着且今日次数没到上限，或开启了大小号联动强雇大号打工（即使 hire_on=false）时按雇佣价定价
        val hirePriced = (config.autoHireFriend &&
            (config.hireMaxPerDay < 0 || daily.count("hire") < config.hireMaxPerDay)) ||
            effectiveStrictWorkMainUin() != null
        val nowMin = if (minuteOfDayOverride >= 0) minuteOfDayOverride else lt.hour * 60 + lt.minute
        val minTaskMin = buildList {
            if (goal == AutoGoal.ATTR) snap.courses.filter { it.canDo && it.durationMin > 0 }.forEach { add(it.durationMin) }
            snap.jobs.filter { it.canDo && it.durationMin > 0 }.forEach { add(it.durationMin) }
        }.minOrNull() ?: 0
        return OptimalPlanner.Input(
            goal = goal,
            studyMinFactor = when (config.studyBrake) { "full" -> 0.99; "no10" -> 0.24; else -> 0.0 },
            nowMin = nowMin,
            fatigueMin = snap.fatigueMin,
            gold = snap.gold, stamina = snap.stamina, clean = snap.clean,
            dayStartGold = daily.goldStart().takeIf { it >= 0 } ?: snap.gold,
            reserveGold = config.goldReserve,
            lossBudget = config.attrLossBudget,
            endMin = OptimalPlanner.effectiveEndMin(nowMin, minTaskMin),
            courses = snap.courses.filter { it.canDo }.map { c ->
                val rawGain = when {
                    c.attr == studyTargetAttr(snap) -> c.attrGain.toDouble()
                    c.attr == io.github.juwanhwang.autoqqpet.pet.Attr.RANDOM -> c.attrGain / 3.0
                    else -> 0.0
                }
                // v2701 课程若服务端明确标记非疲劳且本地未满 8h，已是 100% 满档值，不再用跨线系数反推虚高
                val alreadyFullV27Study = c.v2701EventId.isNotEmpty() &&
                    snap.v2701StudyOffers[c.v2701EventId]?.isFatigue == false &&
                    snap.fatigueMin < FATIGUE_CAP_MIN
                OptimalPlanner.CourseIn(
                    c.name, c.subEventType,
                    targetGain = if (alreadyFullV27Study) rawGain else OptimalPlanner.fullTierValue(rawGain, snap.fatigueMin, c.durationMin),
                    fee = c.fee, staminaCost = c.staminaCost, cleanCost = c.cleanCost, durationMin = c.durationMin,
                    hasCompletionBonus = c.hasCompletionBonus,
                    remainingLessons = c.remainingLessons,
                )
            },
            jobs = snap.jobs.filter { it.canDo }.map { j ->
                // v2701 动态委托明确上报 isFatigue：未进入疲劳且本地未满 8h 时已是 100% 满档本金，不再误除以跨线系数造成虚高；
                // 已疲劳或旧版实时 f8 目录则还原为满档基准，结算学习值（incomeLearned）入账时已还原，不再重复还原。
                val alreadyFullV27 = j.v2701EventId.isNotEmpty() && !j.isFatigue && snap.fatigueMin < FATIGUE_CAP_MIN
                val baseIncomeFull = if (j.incomeKnown) {
                    if (j.incomeLearned || alreadyFullV27) j.income.toDouble()
                    else OptimalPlanner.fullTierValue(j.income.toDouble(), snap.fatigueMin, j.durationMin)
                } else 0.0
                val hireBonusEst = when {
                    j.hireBonusCap > 0 -> j.hireBonusCap
                    else -> daily.bonusCap(j.careerType, j.durationMin) ?: 0
                }
                val hireGold = if (hirePriced) {
                    if (j.incomeKnown) baseIncomeFull + hireBonusEst
                    else daily.learnedGold("hc${j.careerType}t${j.durationMin}", 1) ?: daily.learnedGold("h${j.subEventType}", 1)
                } else null
                val hirePoints = if (hirePriced) daily.learnedPoints("hc${j.careerType}t${j.durationMin}", 1) ?: daily.learnedPoints("h${j.subEventType}", 1) else null
                // 目录工分：未疲劳的 v2701 直接按原值，其余还原为满档基准再交给求解器
                val catalogPointsFull = if (j.points > 0) {
                    if (alreadyFullV27) j.points.toDouble()
                    else OptimalPlanner.fullTierValue(j.points.toDouble(), snap.fatigueMin, j.durationMin)
                } else 0.0
                OptimalPlanner.JobIn(
                    j.name, j.subEventType,
                    income = hireGold ?: baseIncomeFull,
                    incomeKnown = hireGold != null || j.incomeKnown,
                    // 工分认目录标称不认学习值（学习值是折后均值，会折两道，见 OptimalPlanner.jobPoints）
                    points = if (catalogPointsFull > 0.0) catalogPointsFull else OptimalPlanner.jobPoints(0, hirePoints),
                    staminaCost = j.staminaCost, cleanCost = j.cleanCost, durationMin = j.durationMin,
                )
            },
            adventures = advs,
            advPoolLeft = poolLeft,
            biscuitPrice = config.biscuitPrice, soapPrice = config.soapPrice,
        )
    }

    private fun pickMoodRecoveryAdventure(snap: Snapshot, record: Boolean = true): Decision? {
        if (config.adventureOnly || config.moodAdvFloor <= 0) return null
        if (snap.feel >= config.moodAdvFloor || snap.adventureLeft <= 0) return null
        val now = System.currentTimeMillis()
        if (now - lastMoodAdvAt < MOOD_ADV_COOLDOWN_MS) return null
        val usable = snap.adventures.filter { it.canDo && it.staminaCost <= snap.stamina && it.cleanCost <= snap.clean }
        val chosen = usable.filter { it.durationSec in 1..SHORT_ADV_SEC }.maxByOrNull { planner.adventureRate(it) }
            ?: usable.filter { it.durationMin <= 15 }.minByOrNull { it.durationSec }
            ?: return null
        if (record) lastMoodAdvAt = now
        return Decision(
            Kind.ADVENTURE,
            chosen.name,
            "心情偏低（${snap.feel} < ${config.moodAdvFloor}），先穿插一趟短冒险「${chosen.name}」恢复心情（30 分钟内不再触发）",
            sub = chosen.subEventType,
            cause = "低心情·冒险恢复",
        )
    }

    internal fun decideForTest(snap: Snapshot, minuteOfDayOverride: Int = -1): Pair<Decision, Step?> {
        val d = decide(snap, minuteOfDayOverride)
        return d to activeStep
    }

    private fun decide(snap: Snapshot, minuteOfDayOverride: Int = -1): Decision {
        activeStep = null
        var why = ""
        var code = ""
        val moodAdv = pickMoodRecoveryAdventure(snap)
        val d = when {
            moodAdv != null -> { why = moodAdv.reason; code = moodAdv.cause; moodAdv }
            config.adventureOnly -> { why = "只冒险挡（今日已跑 ${daily.count("adventure")} 次）"; code = "只冒险挡"; decideAdventureOnly(snap) }
            config.solverMode -> solverDecision(feasibleTasks(snap), minuteOfDayOverride = minuteOfDayOverride)
            !scheduleActive -> planner.decide(feasibleTasks(snap))
            else -> {
                val lib = if (config.presetMode) null else scheduleLibrary()
                val visitedPlans = HashSet<String>()
                // 午夜截断保护：最优排班下距 00:00 不足目标时长时自动降档（绝不在 21:00/22:00 再开 4h 跨零点浪费次日满档窗口）
                val maxDurMin = if (config.presetMode) {
                    val minuteOfDay = if (minuteOfDayOverride >= 0) minuteOfDayOverride else {
                        val lt = java.time.LocalTime.now()
                        lt.hour * 60 + lt.minute
                    }
                    remainingMinutesToMidnight(minuteOfDay)
                } else {
                    Int.MAX_VALUE
                }
                var r: SchedulePlanner.Result
                var schNow: Schedule
                var storedCursor: Int
                while (true) {
                    val curPlan = lib?.resolveActivePlan(daily.schedulePlanId())
                    schNow = if (config.presetMode) effectiveSchedule(snap) else curPlan!!.schedule
                    storedCursor = daily.scheduleCursor()
                    // 最优排班内置方案永远从第 1 步重算，且前置步联动当日总学工疲劳（满 8h 自动转末尾 45m 步）：
                    // 已达标的前置步会按当日台账进度自动跳过，临时缺钱/目录抖动时不会把游标永久锁死在末尾步上。
                    val before = if (config.presetMode) 0 else storedCursor
                    val effectivePresetFatigue = if (view.payTired || snap.studyWorkTired) {
                        maxOf(snap.fatigueMin, FATIGUE_CAP_MIN)
                    } else snap.fatigueMin
                    val progressFn: (Step) -> Pair<Int, Int> = if (config.presetMode) {
                        { st -> Schedule.presetProgress(st, daily.stepProgress(st.id, expectedTag = st.kind.ledgerTag), effectivePresetFatigue, FATIGUE_CAP_MIN) }
                    } else {
                        { st -> daily.stepProgress(st.id, expectedTag = st.kind.ledgerTag) }
                    }
                    r = SchedulePlanner(planner).decide(
                        schNow,
                        before,
                        progressFn,
                        snap,
                        maxDurationMin = maxDurMin,
                        resolveUnfinishedStudy = { st, stepMaxDurMin ->
                            resolveScheduleUnfinishedStudy(st, snap, stepMaxDurMin, minuteOfDayOverride)
                        },
                    )
                    if (!config.presetMode && lib != null && curPlan != null && r.chainNext) {
                        visitedPlans += curPlan.id
                        val nextId = curPlan.schedule.nextScheduleId.trim()
                        val nextPlan = lib.planById(nextId)
                        val canHop = nextPlan != null &&
                            nextPlan.id != curPlan.id &&
                            nextPlan.id !in visitedPlans &&
                            nextPlan.schedule.usable &&
                            daily.scheduleHops() < io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary.MAX_CHAIN_HOPS_PER_DAY
                        if (canHop) {
                            daily.switchSchedulePlan(nextPlan.id)
                            log("🔁 排班「${curPlan.name}」本轮完成，自动切换到「${nextPlan.name}」")
                            continue
                        }
                        r = r.copy(
                            decision = Decision(
                                Kind.IDLE,
                                "",
                                "排班「${curPlan.name}」本轮已完成（下一排班未设置、不可用或已达今日切换上限）",
                            ),
                        )
                    }
                    break
                }
                if (r.wrapped) {
                    // 换轮：做完的步留在旧轮作废；没做完的步把台账归属改写到新一轮，别让它前面做的次数白费
                    val nextRound = daily.scheduleRound() + 1
                    r.incompleteOnWrap.forEach { id -> daily.retagStepRound(id, nextRound) }
                    daily.setSchedule(r.cursor, nextRound)
                } else if (r.cursor != storedCursor) daily.setSchedule(r.cursor)
                // 规则改派别的任务时绝不归属到被挡住的原步骤（否则改派的冒险/打工会被错记成学习步进度）
                activeStep = if (r.redirected) null else r.step
                // 步进度倒退哨兵（只记日志、不改行为）：同轮同位的步进度只许涨不许跌；跌了多半是排班被另一份副本
                // 覆盖、步 id 变了（2026-11-10 Hey 实报 187→0 当时无从定位）。高水位按步位存，id 变了也照样比得出。
                r.step?.let { st ->
                    val roundNow = daily.scheduleRound()
                    val (pc, pm) = daily.stepProgress(st.id, expectedTag = st.kind.ledgerTag)
                    val peak = daily.stepPeak(roundNow, r.cursor)
                    when {
                        peak != null && (pc < peak.second || pm < peak.third) -> {
                            log("⚠️ 排班步进度倒退：第 ${r.cursor + 1} 步第 $roundNow 轮由 ${peak.second} 次/${peak.third} 分钟变为 $pc 次/$pm 分钟" +
                                (if (peak.first != st.id) "（步 id 由 ${peak.first} 变为 ${st.id}）" else "") +
                                "；台账步归属现状：${daily.stepTagSummary()}")
                            daily.noteStepPeak(roundNow, r.cursor, st.id, pc, pm)   // 按现值重置：同一次倒退只报一次
                        }
                        peak == null || peak.first != st.id || pc > peak.second || pm > peak.third ->
                            daily.noteStepPeak(roundNow, r.cursor, st.id, maxOf(pc, peak?.second ?: 0), maxOf(pm, peak?.third ?: 0))
                    }
                }
                if (r.blocked == BlockReason.NO_MONEY) noteFeeShortfall(r.step, snap)
                if (r.finishedRound) log("📋 ${r.decision.reason}")
                if (config.presetMode && r.decision.kind == Kind.IDLE && r.blocked == BlockReason.NO_SUCH_SUB && maxDurMin < 45) {
                    activeStep = null   // 午夜截断改派短冒险不得归属到被挡住的学/工步
                    val shortFit = if (snap.adventureLeft > 0) {
                        snap.adventures.filter { it.canDo && it.durationSec in 1..(maxDurMin * 60L).coerceAtLeast(60L) }
                            .maxByOrNull { planner.adventureRate(it) }
                    } else null
                    if (shortFit != null) {
                        why = "距 00:00 仅剩约 ${maxDurMin + 5} 分钟，不开跨零点任务，改跑短冒险「${shortFit.name}」"
                        code = "排班·午夜截断·短冒险"
                        Decision(Kind.ADVENTURE, shortFit.name, why, sub = shortFit.subEventType, cause = code)
                    } else {
                        why = "距 00:00 仅剩约 ${maxDurMin + 5} 分钟，不开跨零点长任务，等跨天刷新满档窗口"
                        code = "排班·午夜截断"
                        Decision(Kind.IDLE, "", why, cause = code)
                    }
                } else {
                    why = "排班第 ${r.cursor + 1} 步 ${r.step?.summary() ?: "（无步骤）"}；本步做不了的原因=${r.blocked}" +
                        if (maxDurMin < 240) "（距 00:00 限≤${maxDurMin}m）" else ""
                    code = "排班·${r.step?.kind?.cn ?: "?"}/${r.blocked}"
                    if (config.presetMode && maxDurMin < Int.MAX_VALUE && (r.decision.kind == Kind.WORK || r.decision.kind == Kind.STUDY)) {
                        r.decision.copy(maxDurationSec = maxDurMin.coerceAtLeast(1) * 60L)
                    } else {
                        r.decision
                    }
                }
            }
        }
        val trace = d.trace.ifBlank { why }
        daily.noteDecision(d.kind.name, d.cause.ifBlank { code })
        view.lastDecision = "${d.kind} ${d.detail}".trim()
        log("🧮 决策${if (config.adventureOnly) "[只冒险]" else if (scheduleActive) "[排班]" else ""}: ${d.kind} ${d.detail} —— ${d.reason}" +
            (if (trace.isEmpty()) "" else " ｜ 依据: $trace"))
        return d
    }

    /**
     * 执行洗澡并校验清洁度确实上涨：
     * `CareManager.bath()` 在无香皂且购买未成功时会返回 `true`（防卡常规流程），
     * 若不复检清洁度是否上涨，`NeedPreCare` / 冒险冷启动 `Kind.BATH` 会陷入 5 秒无限死循环；
     * 未上涨时改为 60 秒退避并写入明确原因。
     */
    internal fun executeBathAction(
        snap: Snapshot,
        bathFn: (Double) -> Boolean = care::bath,
        readCleanAfter: () -> Double? = {
            PetResult.read { service.readValues() }.getOrNull()?.also { view.noteValues(it) }?.clean
        },
    ): String {
        if (!bathFn(snap.clean.toDouble())) return retryCare("洗澡未生效")
        val afterClean = readCleanAfter()
        if (afterClean == null) return retryCare("洗澡后补给结果未确认")
        if (afterClean <= snap.clean.toDouble()) {
            val msg = "无香皂或清洁未上涨（${snap.clean}→${afterClean.toInt()}），60秒后复查"
            log("🛁 $msg")
            view.noteActivity("waiting", msg.take(40))
            if (config.careerMode) {
                view.careerSnapshot?.let { cur -> updateCareerSnapshot(cur.copy(reason = msg)) }
            }
            if (config.rankMode) {
                view.rankSnapshot?.let { cur -> view.rankSnapshot = cur.copy(phase = RankPlanner.Phase.BLOCKED.key, reason = msg) }
            }
            armCareerWait(CareerPlanner.RETRY_WAIT_MS, "career-precare-wait")
            return "care-bath-no-rise"
        }
        arm(5_000, "after-bath")
        return "care-bath"
    }

    private fun retryCare(reason: String): String {
        val msg = "$reason，60秒后复查"
        if (config.careerMode) view.careerSnapshot?.let { updateCareerSnapshot(it.copy(reason = msg)) }
        if (config.rankMode) view.rankSnapshot?.let { view.rankSnapshot = it.copy(phase = RankPlanner.Phase.BLOCKED.key, reason = msg) }
        view.noteActivity("waiting", msg)
        armCareerWait(CareerPlanner.RETRY_WAIT_MS, "care")
        return msg
    }

    private fun execute(d: Decision, snap: Snapshot): String = when (d.kind) {
        Kind.STUDY, Kind.ADVENTURE -> startMain(d, snap, preResolvedV2701Study = d.preResolvedV2701Study)
        Kind.WORK -> executeWorkWithLinkPolicy(d, snap)
        Kind.FEED -> when {
            !canFeedNow(snap) || care.feedBlocked() -> retryCare("喂食补给受限")
            care.feed(snap.stamina.toDouble()) -> { arm(5_000, "after-feed"); "care-feed" }
            else -> retryCare(if (care.noFood()) "补给缺少饼干" else "喂食未生效")
        }
        Kind.BATH -> if (canBathNow(snap) && !care.bathBlocked()) executeBathAction(snap) else retryCare("洗澡补给受限")
        Kind.PK -> {
            view.noteActivity("pk", "PK 中")
            val self = runCatching { service.selfUin() }.getOrDefault("")
            friends?.pkOnce(config.pkMaxPerDay, config.pkMarginPct, protectedUins = config.linkConfig.protectedPkUins(self))
            arm(20_000, "bypass"); "pk"
        }
        Kind.IDLE -> {
            runLinkedPkStep(allowNormalPk = false)
            val why = idleWhy(d, snap)
            log("🛑 本轮无事可做：$why")
            view.noteActivity("idle", "无事可做：${why.take(40)}")
            if (care.feedBlocked() || care.bathBlocked()) alerts.set(Alerts.IDLE, "无事可做：$why") else alerts.clear(Alerts.IDLE)
            // 休息默认 5 分钟；福袋、火花或联动 PK 更近时提前醒来跑一轮（跑完仍无事可做会再回到这里重新歇）
            val bagWaitMs = chores.coinBagWaitMs()
            val sparkWaitMs = chores.sparkWaitMs()
            val linkPkMs = linkPkWaitMs()
            val wakeMs = minOf(5 * 60_000L, bagWaitMs, sparkWaitMs, linkPkMs).coerceAtLeast(5_000L)
            val wakeTag = when {
                bagWaitMs < 5 * 60_000L && bagWaitMs <= sparkWaitMs && bagWaitMs <= linkPkMs -> "coinbag"
                sparkWaitMs < 5 * 60_000L && sparkWaitMs <= linkPkMs -> "spark"
                linkPkMs < 5 * 60_000L -> "link-pk"
                else -> "idle"
            }
            arm(wakeMs, wakeTag); "idle:$why"
        }
    }

    /** 动作二·闸门 1 查验结果：必须明确读到 0x9875_1 的 `st != null && st.hireable` 才放行开工。 */
    internal sealed interface StrictHireCheck {
        data class Ready(val uin: String, val petId: String, val bonusCaps: Map<Int, Int> = emptyMap()) : StrictHireCheck
        data class Busy(val reason: String, val isCappedToday: Boolean = false) : StrictHireCheck
        data class NetworkError(val reason: String) : StrictHireCheck
    }

    /**
     * 动作二·闸门 1：强约束雇佣大号打工前置查验。
     * 区别于普通 `hirePlan` 容忍 `st == null` 直接试，此处必须明确读到 `st != null && st.hireable`，
     * 查不到或不可雇立刻拦截，绝不进入 `startWork` 发写包！
     */
    internal fun resolveStrictLinkedHire(mainUin: String, target: JobInfo?): StrictHireCheck {
        val petId = friends?.resolveFriendPetId(mainUin).orEmpty()
        if (petId.isEmpty()) {
            return StrictHireCheck.Busy("暂未找到大号($mainUin)宠物信息", isCappedToday = false)
        }
        val stRes = PetResult.read { service.friend.status(mainUin, petId) }
        val st = stRes.getOrNull()
            ?: return StrictHireCheck.NetworkError("查询大号状态失败（${stRes.describe()}）")
        if (!st.hireable) {
            if (st.hireCapReached) {
                daily.markWorkMainCapped(mainUin)
                return StrictHireCheck.Busy(st.reason.ifBlank { "大号今日被雇佣打工已达上限" }, isCappedToday = true)
            }
            return StrictHireCheck.Busy(st.reason.ifBlank { "大号当前正在忙，暂不可雇佣" }, isCappedToday = false)
        }
        daily.clearWorkMainCapped()
        val caps = if (target != null && target.careerType > 0L) {
            val v27 = PetResult.read { service.outdoorV2701.workCatalog(target.careerType, petId) }
                .getOrNull()?.takeIf { it.offers.isNotEmpty() }
            if (v27 != null) {
                val table = LinkedHashMap<Int, Int>()
                v27.offers.forEach { o ->
                    val b = o.goldHireBonus.toInt()
                    if (o.durationMin > 0 && b >= 0) {
                        val prev = table[o.durationMin]
                        if (prev == null || b > prev) table[o.durationMin] = b
                    }
                }
                table
            } else {
                PetResult.read { service.story.jobs(target.careerType, petId) }.getOrNull()
                    ?.map { SceneEconomics.parseJob(it, target.careerType) }
                    ?.filter { it.hireBonusCap >= 0 }
                    ?.associate { it.durationMin to it.hireBonusCap }
                    .orEmpty()
            }
        } else emptyMap()
        return StrictHireCheck.Ready(mainUin, petId, caps)
    }

    /** 大号不可雇时按 `link_work_wait_policy` 执行：`"other_task"` 剥离打工改学/冒险；`"wait"` 严格等待并阶梯退避。 */
    private fun handleStrictWorkUnavailable(mainUin: String, check: StrictHireCheck, snap: Snapshot): String {
        if (config.linkConfig.workWaitPolicy == AccountLinkPolicy.WAIT_POLICY_OTHER_TASK && snap.rawJobs.isNotEmpty()) {
            val stripped = snap.copy(jobs = emptyList(), rawJobs = emptyList())
            if (stripped.courses.any { it.canDo } || stripped.adventures.any { it.canDo }) {
                val alt = decide(stripped)
                if (alt.kind != Kind.IDLE && alt.kind != Kind.WORK) {
                    val label = config.linkConfig.displayMainName.ifEmpty { mainUin }
                    log("🤝 大号「$label」暂不可雇，按「先做学习或冒险」策略剥离打工改做 ${alt.kind}「${alt.detail}」（绝不独自打工）")
                    return execute(alt, stripped)
                }
            }
        }
        return handleStrictWorkWait(mainUin, check)
    }

    private fun handleStrictWorkWait(mainUin: String, check: StrictHireCheck, nowMs: Long = System.currentTimeMillis()): String {
        val mainLabel = config.linkConfig.displayMainName.ifEmpty { mainUin }
        val (waitMs, reason) = when (check) {
            is StrictHireCheck.NetworkError -> AccountLinkPolicy.WORK_NET_RETRY_MS to check.reason
            is StrictHireCheck.Busy -> if (check.isCappedToday) {
                daily.markWorkMainCapped(mainUin)
                val alertText = "大号「$mainLabel」今日被雇佣打工已达上限（${check.reason}），已按强约束暂停独自打工，30 分钟探查一次，明天自动恢复。"
                alerts.set(Alerts.LINK_WAIT, alertText, Alerts.Level.INFO, incident = "work_cap_${io.github.juwanhwang.autoqqpet.pet.Day.today()}")
                AccountLinkPolicy.WORK_CAP_RETRY_MS to check.reason
            } else {
                linkWorkBusyStreak++
                AccountLinkPolicy.workBusyBackoffMs(linkWorkBusyStreak) to check.reason
            }
            is StrictHireCheck.Ready -> 5_000L to "已就绪"
        }
        // 等待大号空闲期间照常推进联动 PK（雇大号 PK / 送败 PK）
        runLinkedPkStep(allowNormalPk = false, nowMs = nowMs)
        val bagWaitMs = chores.coinBagWaitMs(nowMs)
        val sparkWaitMs = chores.sparkWaitMs(nowMs)
        val linkPkMs = linkPkWaitMs(nowMs)
        val wakeMs = minOf(waitMs, bagWaitMs, sparkWaitMs, linkPkMs).coerceAtLeast(5_000L)
        val wakeTag = when {
            bagWaitMs < waitMs && bagWaitMs <= sparkWaitMs && bagWaitMs <= linkPkMs -> "coinbag"
            sparkWaitMs < waitMs && sparkWaitMs <= linkPkMs -> "spark"
            linkPkMs < waitMs -> "link-pk"
            else -> "link-work-wait"
        }
        val shortReason = reason.take(28).ifBlank { "暂不可雇" }
        val waitText = "等待雇佣大号「$mainLabel」打工（原因：$shortReason · 约 ${(wakeMs + 999) / 1000}s 后重试）"
        view.noteActivity("waiting", waitText)
        log("🤝 $waitText")
        arm(wakeMs, wakeTag)
        return "link-work-wait:$shortReason"
    }

    private fun noteStrictWorkCapFallback(mainUin: String, reason: String) {
        daily.markWorkMainCapped(mainUin)
        val mainLabel = config.linkConfig.displayMainName.ifEmpty { mainUin }
        val shortWhy = reason.ifBlank { "今日被雇佣打工已达上限" }
        val alertText = "大号「$mainLabel」$shortWhy，今日已按「大号达上限后按原计划跑」放行小号正常打工，次日零点自动恢复强约束。"
        alerts.set(
            Alerts.LINK_WAIT,
            alertText,
            Alerts.Level.INFO,
            incident = "work_cap_fallback_${io.github.juwanhwang.autoqqpet.pet.Day.today()}_$mainUin",
        )
        log("🤝 $alertText")
    }

    private fun executeWorkWithLinkPolicy(d: Decision, snap: Snapshot): String {
        val strictMain = effectiveStrictWorkMainUin() ?: return startMain(d, snap)
        val target = snap.jobs.firstOrNull { d.sub > 0 && it.subEventType == d.sub }
            ?: snap.jobs.firstOrNull { it.name == d.detail }
        return when (val check = resolveStrictLinkedHire(strictMain, target)) {
            is StrictHireCheck.Ready ->
                startMain(d, snap, strictHireTarget = check.uin to check.petId, strictBonusCaps = check.bonusCaps)
            is StrictHireCheck.Busy -> if (check.isCappedToday && config.linkConfig.workCapFallback) {
                noteStrictWorkCapFallback(strictMain, check.reason)
                startMain(d, snap)
            } else {
                handleStrictWorkUnavailable(strictMain, check, snap)
            }
            is StrictHireCheck.NetworkError ->
                handleStrictWorkUnavailable(strictMain, check, snap)
        }
    }

    private fun decideAdventureOnly(snap: Snapshot): Decision {
        if (snap.advGoldCapped) { log("⚠️ 只冒险：今日冒险金币已达上限，回退常规决策"); return planner.decide(snap) }
        if (snap.adventureLeft <= 0) { log("⚠️ 只冒险：今日已达冒险上限(${config.adventureMaxPerDay})，回退常规决策"); return planner.decide(snap) }
        val usable = snap.adventures.filter { it.canDo }
        val best = adventureNameScope(usable, config.adventureOnlyName).maxByOrNull { planner.adventureRate(it) }
        if (best != null) return Decision(Kind.ADVENTURE, best.name, "每${best.durationSec}s 重复一轮（已跑 ${daily.count("adventure")} 次）${if (config.adventureOnlyName.isNotBlank()) "｜固定刷「${config.adventureOnlyName}」" else ""}", best.subEventType)
        log("⚠️ 只冒险：服务器无可用冒险${snap.rawAdventures.firstOrNull { it.unavailableReason.isNotEmpty() }?.let { "（${it.unavailableReason}）" } ?: ""}，回退常规决策")
        return planner.decide(snap)
    }

    /**
     * 任务间隔还剩多少毫秒（<= 0 = 已歇够或没设间隔）。
     * 学习/打工正常结算后直接无缝开下一轮，不再因 `taskGapSec` 多睡一轮 AlarmManager（避免 Doze 延迟 2~5 分钟）；
     * 短冒险、天气召回、结算被拒仍按设定间隔防连发。
     */
    private fun taskGapWaitMs(): Long {
        if (shouldSkipTaskGap(daily.lastTaskEndKind())) return 0L
        val lastEnd = daily.lastTaskEnd()
        return if (lastEnd > 0 && config.effectiveTaskGapSec > 0)
            lastEnd + config.effectiveTaskGapSec * 1000L - System.currentTimeMillis()
        else 0L
    }

    private data class Quad(val a: Long, val b: Int, val c: Int, val d: Int)

    /**
     * 开工前预补给：按即将派发任务的预估体力/清洁消耗，把体力/清洁预补到 `地板 + 消耗`（封顶 95），
     * 防止开工前只补到 50、进 4 小时/45 分钟任务后中途被扣到 15~20 且外出期间无法补给。
     * 已经达标时零发包；补给若受临时拒收/缺道具但当前仍高于底线，记日志后照常开工不死锁。
     */
    private fun ensurePreTaskCare(
        taskName: String,
        snap: Snapshot,
        estStaminaCost: Int,
        estCleanCost: Int,
        currentStamina: Int = snap.stamina,
        currentClean: Int = snap.clean,
        forceServerCare: Boolean = false,
    ): String? {
        if (!forceServerCare && estStaminaCost <= 0 && estCleanCost <= 0) return null
        val (baseFeed, baseClean) = preTaskCareTargets(
            config.effectiveStaminaFloor, config.effectiveCleanFloor, config.feedFullOn, estStaminaCost, estCleanCost,
        )
        val (needFeed, needClean) = if (forceServerCare) {
            serverCareTargets(currentStamina, currentClean, baseFeed, baseClean)
        } else {
            baseFeed to baseClean
        }
        if (currentStamina >= needFeed && currentClean >= needClean) return null
        var curHunger = currentStamina.toDouble()
        var curClean = currentClean.toDouble()
        if (curHunger < needFeed && canFeedNow(snap) && !care.feedBlocked()) {
            log("🍖 开工前预补体力（${curHunger.toInt()} → ≥$needFeed，${if (forceServerCare) "服务端提示「$taskName」需先照顾" else "预防「$taskName」消耗约 $estStaminaCost 后跌破 ${config.staminaFloor}"}）")
            val fr = care.feedToTarget(curHunger, needFeed.toDouble(), CARE_MAX_ACTIONS)
            curHunger = fr.value
            view.values?.let { view.noteValues(it.copy(hunger = curHunger)) }
            if (!fr.ok && curHunger < estStaminaCost) {
                view.noteActivity("care", "喂食未生效"); arm(30_000, "care"); return "喂食未生效，30秒后重试"
            }
        }
        if (curClean < needClean && canBathNow(snap) && !care.bathBlocked()) {
            log("🛁 开工前预补清洁（${curClean.toInt()} → ≥$needClean，${if (forceServerCare) "服务端提示「$taskName」需先照顾" else "预防「$taskName」消耗约 $estCleanCost 后跌破 ${config.cleanFloor}"}）")
            val br = care.bathToTarget(curClean, needClean.toDouble(), CARE_MAX_ACTIONS)
            curClean = br.value
            view.values?.let { view.noteValues(it.copy(clean = curClean)) }
            if (!br.ok && curClean < estCleanCost) {
                view.noteActivity("care", "洗澡未生效"); arm(30_000, "care"); return "洗澡未生效，30秒后重试"
            }
        }
        return null
    }

    /**
     * 开主任务并验证。写命令回包空/异常 → 不重发，复查服务器：有新任务就按【推断生效】接管，
     * 种类与时长按服务器（storyId 前缀 + 总时长）登记（真机：被雇佣 4h 打工曾被记成 45 秒冒险）。
     */
    internal fun startMain(
        d: Decision,
        snap: Snapshot,
        strictHireTarget: Pair<String, String>? = null,
        strictBonusCaps: Map<Int, Int> = emptyMap(),
        preResolvedV2701Study: V2701StudyOffer? = null,
        preResolvedV2701Work: Pair<Long, V2701WorkOffer>? = null,
    ): String {
        val kind = d.kind
        val raw = when {
            kind == Kind.STUDY && preResolvedV2701Study != null -> SceneOption(
                name = preResolvedV2701Study.name,
                subEventType = 0L,
                canDo = preResolvedV2701Study.canDo,
                duration = preResolvedV2701Study.durationText.ifBlank { "${preResolvedV2701Study.durationMin}分钟" },
                v2701EventId = preResolvedV2701Study.eventId,
            )
            kind == Kind.WORK && preResolvedV2701Work != null -> SceneOption(
                name = preResolvedV2701Work.second.name,
                subEventType = 0L,
                canDo = preResolvedV2701Work.second.canDo,
                duration = preResolvedV2701Work.second.durationText.ifBlank { "${preResolvedV2701Work.second.durationMin}分钟" },
                v2701EventId = preResolvedV2701Work.second.eventId,
            )
            else -> {
                val found = when (kind) {
                    Kind.STUDY -> snap.rawCourses.bySubOrName(d.sub, d.detail)
                    Kind.WORK -> snap.rawJobs.bySubOrName(d.sub, d.detail)
                    else -> snap.rawAdventures.bySubOrName(d.sub, d.detail)
                }
                // 自定义排班钉选跨学园/跨年级 v2701 课程时，该课程可能不在当前最高学园 snap.rawCourses 内：
                // 构造占位 SceneOption 放行至 resolveV2701StudyOffer 按指定学院/年级与 eventId 精确现读，避免误报 plan-mismatch
                found ?: if (kind == Kind.STUDY && (d.schoolStage > 0 || d.schoolGrade > 0 || d.v2701EventId.isNotEmpty())) {
                    SceneOption(
                        name = d.detail,
                        subEventType = 0L,
                        canDo = true,
                        duration = activeStep?.dur?.takeIf { it > 0 }?.let { "${it}分钟" }.orEmpty(),
                        v2701EventId = d.v2701EventId,
                    )
                } else if (kind == Kind.WORK && d.v2701EventId.isNotEmpty()) {
                    SceneOption(
                        name = d.detail,
                        subEventType = 0L,
                        canDo = true,
                        duration = activeStep?.dur?.takeIf { it > 0 }?.let { "${it}分钟" }.orEmpty(),
                        v2701EventId = d.v2701EventId,
                    )
                } else {
                    log("⚠️ 找不到决策指定的动作(${kind}/${d.detail})")
                    view.noteActivity("waiting", "计划动作不在当前目录，60s 后重算")
                    arm(60_000, "retry"); return "plan-mismatch"
                }
            }
        }

        // 预期（开工时目录给的数）与本趟体力/清洁预估消耗
        val (durSec, expected, rawStaminaCost, rawCleanCost) = when {
            kind == Kind.STUDY && preResolvedV2701Study != null -> listOf(
                preResolvedV2701Study.durationSec.takeIf { it > 0L } ?: 600L,
                preResolvedV2701Study.studyCredit.toInt(),
                preResolvedV2701Study.staminaCost.toInt(),
                preResolvedV2701Study.cleanCost.toInt(),
            )
            kind == Kind.WORK && preResolvedV2701Work != null -> listOf(
                preResolvedV2701Work.second.durationSec.takeIf { it > 0L } ?: 600L,
                preResolvedV2701Work.second.workCredit.toInt(),
                preResolvedV2701Work.second.staminaCost.toInt(),
                preResolvedV2701Work.second.cleanCost.toInt(),
            )
            kind == Kind.STUDY -> snap.courses.firstOrNull { it.subEventType == raw.subEventType && it.name == raw.name }
                .let { listOf(it?.durationSec ?: 600L, it?.attrGain ?: 0, it?.staminaCost ?: 0, it?.cleanCost ?: 0) }
            kind == Kind.WORK -> snap.jobs.firstOrNull { it.subEventType == raw.subEventType && it.name == raw.name }
                .let { listOf(it?.durationSec ?: 600L, it?.points ?: 0, it?.staminaCost ?: 0, it?.cleanCost ?: 0) }
            else -> SceneEconomics.parseAdventure(raw)
                .let { listOf(it.durationSec, 0, it.staminaCost, it.cleanCost) }
        }.let { Quad(it[0] as Long, it[1] as Int, it[2] as Int, it[3] as Int) }
        // 若目录未标明耗量但任务≥10分钟，按时长保守估算，避免长任务中途把体力/清洁掏空到 15/20
        val estStaminaCost = if (rawStaminaCost > 0) rawStaminaCost else if (durSec >= 600L) ((durSec / 1800L).toInt().coerceAtLeast(1) * 5) else 0
        val estCleanCost = if (rawCleanCost > 0) rawCleanCost else if (durSec >= 600L) ((durSec / 1800L).toInt().coerceAtLeast(1) * 4) else 0
        ensurePreTaskCare(d.detail, snap, estStaminaCost, estCleanCost)?.let { return it }
        // 短冒险节奏（D5/D6）：只剩连续未确认/失败的指数退避；最小间隔已推广为全局“任务间隔”（见上）。
        // 冒险奖励不固定（目录写“属性+0”不代表没收益，v2.1.1 起不再因此跳过）。
        val shortAdv = kind == Kind.ADVENTURE && durSec in 1..SHORT_ADV_SEC
        if (shortAdv) {
            val wait = pace.waitMs(System.currentTimeMillis(), 0L)
            if (wait > 0) {
                log("⏳ 短冒险节奏：${wait / 1000}s 后再开（${pace.describe()}）")
                view.noteActivity("waiting", "短冒险间隔 ${wait / 1000}s")
                arm(wait, "adv-pace"); return "idle:短冒险间隔"
            }
        }

        // 本地登记优先于状态读：登记里有一趟没到期的任务就绝不下新单。状态读偶发延迟时会把
        // 在跑的任务读成空闲（2026-10-16 01:51 实测：延迟结算后误判空闲又去开工、被 135054 挡回）。
        // 登记到期后守卫自动放行，僵尸登记不会把开工永久堵死（到期结算在 decide 之前已先跑过）。
        val pendId = daily.pendingId()
        if (pendId.isNotEmpty() && daily.pendingEnd() > System.currentTimeMillis()) {
            log("🔁 登记核对：本地有一趟未到期的任务（sid=$pendId）→ 不下新单，按它到期再来")
            arm(30_000, "pending-guard"); return "busy-pending"
        }

        // 任务间隔（原“短冒险间隔”推广到所有主任务，用户 2026-10-16 定）：上一件结算后歇够再开下一件。
        // tickInner 在读包/求解之前已先查过一次，这里是兜底（同一口径，正常不会触发）。
        val gapWait = taskGapWaitMs()
        if (gapWait > 0) {
            log("⏳ 任务间隔：上一件刚结束，${(gapWait + 999) / 1000}s 后再开下一件")
            view.noteActivity("waiting", "任务间隔 ${(gapWait + 999) / 1000}s")
            arm(gapWait, "task-gap"); return "idle:任务间隔"
        }

        val hireTarget = if (kind == Kind.WORK) {
            if (preResolvedV2701Work != null) {
                val (preCt, preOffer) = preResolvedV2701Work
                snap.jobs.firstOrNull { it.careerType == preCt && it.name == preOffer.name }
                    ?: snap.jobs.firstOrNull { it.careerType == preCt }
                    ?: io.github.juwanhwang.autoqqpet.pet.JobInfo(
                        name = preOffer.name,
                        careerType = preCt,
                        subEventType = 0L,
                        income = preOffer.goldBase.toInt(),
                        incomeKnown = true,
                        points = preOffer.workCredit.toInt(),
                        staminaCost = preOffer.staminaCost.toInt(),
                        cleanCost = preOffer.cleanCost.toInt(),
                        durationMin = preOffer.durationMin.coerceAtLeast(1),
                        durationSec = preOffer.durationSec,
                        credit = preOffer.workCredit.toInt(),
                        canDo = preOffer.canDo,
                    )
            } else {
                snap.jobs.firstOrNull { d.sub > 0 && it.subEventType == d.sub }
                    ?: snap.jobs.firstOrNull { it.name == d.detail }
            }
        } else null
        val hireOwner = if (kind == Kind.WORK && config.hireFeed.enabled) service.session.boundCareerOwner() else ""
        // 动作二·纵深防御：即使外部或 career 直接调 startMain(WORK)，强约束联动开启时仍强制过闸门 1
        var effStrictTarget = strictHireTarget
        var effStrictCaps = strictBonusCaps
        if (kind == Kind.WORK && effStrictTarget == null) {
            val strictMain = effectiveStrictWorkMainUin()
            if (strictMain != null) {
                when (val chk = resolveStrictLinkedHire(strictMain, hireTarget)) {
                    is StrictHireCheck.Ready -> {
                        effStrictTarget = chk.uin to chk.petId
                        effStrictCaps = chk.bonusCaps
                    }
                    is StrictHireCheck.Busy -> if (chk.isCappedToday && config.linkConfig.workCapFallback) {
                        noteStrictWorkCapFallback(strictMain, chk.reason)
                    } else {
                        return handleStrictWorkUnavailable(strictMain, chk, snap)
                    }
                    is StrictHireCheck.NetworkError -> {
                        return handleStrictWorkUnavailable(strictMain, chk, snap)
                    }
                }
            }
        }
        var effectiveHire = if (kind == Kind.WORK && effStrictTarget == null) hirePlan(hireTarget) else null
        val useV2701 = view.v2701Enabled || raw.v2701EventId.isNotEmpty() || d.v2701EventId.isNotEmpty() || d.schoolStage > 0 || d.schoolGrade > 0
        // v2701 打工委托选单与自动刷新：通过强约束大号闸门后触发（绝不在大号不可雇时烧券）；
        // 普通自动雇佣若因某位好友宠物需照顾/状态异常导致该好友板面全不可执行，按排名顺延下一位好友或退回独自打工，绝不堵死整条打工线；
        // 被自身照顾/时间窗口/跨零点条件拦截时直接暂缓，绝不违规降级回旧版 startWork！
        val v2701Offer: V2701WorkOffer? = if (kind == Kind.WORK && (useV2701 || preResolvedV2701Work != null)) {
            preResolvedV2701Work?.second ?: run {
                val targetCareer = hireTarget?.careerType?.takeIf { it > 0L }
                    ?: config.activeWorkCareer.takeIf { it > 0L }
                    ?: snap.jobs.firstOrNull { it.canDo && it.careerType > 0L }?.careerType
                    ?: 0L
                if (targetCareer > 0L) {
                    if (effStrictTarget != null) {
                        when (val wr = resolveV2701WorkOffer(targetCareer, effStrictTarget.second, snap, raw, d)) {
                            is V2701ResolveResult.Selected -> wr.value
                            is V2701ResolveResult.Blocked -> {
                                if (wr.hireUnplayable) {
                                    return handleStrictWorkUnavailable(
                                        effStrictTarget.first,
                                        StrictHireCheck.Busy(wr.reason, isCappedToday = false),
                                        snap,
                                    )
                                }
                                log("⏸ v2701 打工暂缓：${wr.reason}")
                                view.noteActivity("waiting", wr.reason.take(40))
                                arm(wr.waitMs, "v2701-work-blocked")
                                return "v2701-blocked:${wr.reason}"
                            }
                            V2701ResolveResult.NotSupported -> null
                        }
                    } else {
                        var (wr, chosenHire) = resolveV2701WorkOfferWithHireFallback(
                            targetCareer = targetCareer,
                            initialPlan = effectiveHire,
                            hireTarget = hireTarget,
                            snap = snap,
                            raw = raw,
                            d = d,
                        )
                        // 未钉死单一职业（activeWorkCareer<=0）且当前排班步未锁职业时，若首选职业整板受阻（生病/超窗/不可用），
                        // 自动尝试快照里其他已解锁职业，避免单职业异常拖垮整条打工线陷入「稍作休息」。
                        val stepPinnedCareer = activeStep?.takeIf { it.kind == StepKind.WORK }?.career?.takeIf { it > 0L } ?: 0L
                        if (wr is V2701ResolveResult.Blocked && config.activeWorkCareer <= 0L && stepPinnedCareer <= 0L) {
                            val altCareers = (snap.v2701WorkCatalogs.keys + snap.jobs.mapNotNull { it.careerType.takeIf { ct -> ct > 0L } })
                                .distinct()
                                .filter { it != targetCareer }
                                .take(2)
                            for (altCt in altCareers) {
                                val altJob = snap.jobs.firstOrNull { it.careerType == altCt }
                                val (altWr, altHire) = resolveV2701WorkOfferWithHireFallback(
                                    targetCareer = altCt,
                                    initialPlan = effectiveHire,
                                    hireTarget = altJob,
                                    snap = snap,
                                    raw = raw,
                                    d = d,
                                )
                                if (altWr is V2701ResolveResult.Selected) {
                                    log("🔄 首选职业(type=$targetCareer)委托受阻，自动改用已解锁职业(type=$altCt)「${altWr.value.name}」开工")
                                    wr = altWr
                                    chosenHire = altHire
                                    break
                                }
                            }
                        }
                        effectiveHire = chosenHire
                        when (wr) {
                            is V2701ResolveResult.Selected -> wr.value
                            is V2701ResolveResult.Blocked -> {
                                log("⏸ v2701 打工暂缓：${wr.reason}")
                                view.noteActivity("waiting", wr.reason.take(40))
                                arm(wr.waitMs, "v2701-work-blocked")
                                return "v2701-blocked:${wr.reason}"
                            }
                            V2701ResolveResult.NotSupported -> null
                        }
                    }
                } else null
            }
        } else null
        // v2701 新版学习开课（0x9fc1_0 + 0x975e_1 f100=4）：v2701 账号（含冲榜/开职业/日常/排班）优先走新版开课，
        // 解锁 6100_10_* 加速沙漏完整字段与学习结算广告（rewardType=63）；被属性边界/时长/学费拦截时绝不违规降级旧版 startSchool！
        val v2701Study: V2701StudyOffer? = if (kind == Kind.STUDY && (useV2701 || preResolvedV2701Study != null)) {
            preResolvedV2701Study ?: when (val sr = resolveV2701StudyOffer(raw, snap, d)) {
                is V2701ResolveResult.Selected -> sr.value
                is V2701ResolveResult.Blocked -> {
                    log("⏸ v2701 学习暂缓：${sr.reason}")
                    view.noteActivity("waiting", sr.reason.take(40))
                    arm(sr.waitMs, "v2701-study-blocked")
                    return "v2701-blocked:${sr.reason}"
                }
                V2701ResolveResult.NotSupported -> null
            }
        } else null
        val effTaskName = v2701Offer?.name?.ifBlank { raw.name }
            ?: v2701Study?.name?.ifBlank { raw.name }
            ?: raw.name
        val effDurSec = v2701Offer?.durationSec?.takeIf { it > 0L }
            ?: v2701Study?.durationSec?.takeIf { it > 0L }
            ?: durSec
        val effExpected = v2701Offer?.workCredit?.takeIf { it > 0L }?.toInt()
            ?: v2701Study?.studyCredit?.takeIf { it > 0L }?.toInt()
            ?: expected
        // 若 v2701 实际选中的委托/课程耗时/消耗高于此前预估（如原估 45m 耗 10/4、实选 240m 耗 40/16），发包前按真实消耗补齐体力/清洁
        if (v2701Offer != null) {
            val offerStaminaCost = v2701Offer.staminaCost.toInt().takeIf { it > 0 } ?: estStaminaCost
            val offerCleanCost = v2701Offer.cleanCost.toInt().takeIf { it > 0 } ?: estCleanCost
            if (offerStaminaCost > estStaminaCost || offerCleanCost > estCleanCost || v2701Offer.ownerNeedCare) {
                ensurePreTaskCare(
                    taskName = effTaskName,
                    snap = snap,
                    estStaminaCost = offerStaminaCost,
                    estCleanCost = offerCleanCost,
                    currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                    currentClean = view.values?.clean?.toInt() ?: snap.clean,
                    forceServerCare = v2701Offer.ownerNeedCare,
                )?.let { return it }
            }
        } else if (v2701Study != null) {
            val studyStaminaCost = v2701Study.staminaCost.toInt().takeIf { it > 0 } ?: estStaminaCost
            val studyCleanCost = v2701Study.cleanCost.toInt().takeIf { it > 0 } ?: estCleanCost
            if (studyStaminaCost > estStaminaCost || studyCleanCost > estCleanCost || v2701Study.ownerNeedCare) {
                ensurePreTaskCare(
                    taskName = effTaskName,
                    snap = snap,
                    estStaminaCost = studyStaminaCost,
                    estCleanCost = studyCleanCost,
                    currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                    currentClean = view.values?.clean?.toInt() ?: snap.clean,
                    forceServerCare = v2701Study.ownerNeedCare,
                )?.let { return it }
            }
        }
        if (kind != Kind.ADVENTURE) TaskManager.gateAndReport(service, if (kind == Kind.STUDY) Proto.SCENE_SCHOOL else Proto.SCENE_WORK, strict = false, log = log)

        // 写前探活（A）：先发一个便宜的读（0x975a 状态）。读都回不来 = MSF 会话此刻不通，写出去多半也收不到回包
        // → 不发写，30s 后重来；同时顺带确认没有在跑的任务（防止上一发“已发出未确认”的写其实已生效）。
        // 极致冲榜若 10s 内刚由 tick 开头成功读通状态且中间跳过杂事，省掉这次重复探活包。
        val skipFreshRankProbe = config.effectiveRankTurbo && lastStatusReadOkAt > 0L && (System.currentTimeMillis() - lastStatusReadOkAt) <= 10_000L
        if (!skipFreshRankProbe) {
            val probe = PetResult.read { service.story.status() }
            if (probe !is PetResult.Ok) {
                log("📡 写前探活失败（${probe.describe()}）→ 本轮不发开始命令，30s 后重试")
                view.noteActivity("waiting", "QQ 网络通道未就绪，稍后重试")
                arm(30_000, "probe"); return TickStatus.netRetry("写前探活失败")
            }
            if (probe.value.isV2701) view.v2701Enabled = true
            probe.value.takeIf { it.storyId.isNotEmpty() && it.remainingSeconds > 0 }?.let { busyNow ->
                log("🔁 写前核对：服务器已有在跑的 ${busyNow.kindPrefix}（sid=${busyNow.storyId}）→ 不再下单，接管")
                return busy(busyNow)
            }
        }

        val sentAt = System.currentTimeMillis()
        if (config.rankMode && (kind == Kind.STUDY || kind == Kind.WORK) &&
            !RankPlanner.canStillStart(
                sentAt, config.rankTargetWeekMonday,
                v2701Offer?.durationMin ?: v2701Study?.durationMin?.takeIf { it > 0 } ?: SceneEconomics.durationMinutes(raw.duration),
                v2701Offer?.durationSec ?: v2701Study?.durationSec?.takeIf { it > 0L } ?: SceneEconomics.durationSecondsOf(raw.duration),
            )
        ) {
            log("⏳ 冲榜任务「$effTaskName」已赶不上本周结算，重新选择剩余时间内可完成的任务")
            view.noteActivity("waiting", "尾盘剩余时间变化，重新选单")
            arm(1_000L, if (config.effectiveRankTurbo) "rank-exact" else "rank-launch")
            return "rank-replan"
        }
        if (shortAdv) pace.noteSent(sentAt)
        // 开工先认领（2026-10-19 真机缺陷）：回包丢失 + 写后核对又没读到时，下面的登记会整段落空，
        // 下一轮就把自家任务误判成外人开的。先把种类/目录名/发出时刻记进 DailyStore（不依赖回包）；
        // 登记成功（下方统一登记处）与服务器明确拒绝时清掉，只有“未确认”路径留着它等认领领回。
        daily.noteStartClaim(when (kind) { Kind.STUDY -> "study"; Kind.WORK -> "work"; else -> "adventure" }, effTaskName, sentAt)
        // 派单：打工带强约束大号时走双闸门绝不换人/绝不独自开工；v2701 学习走 0x975e_1(f100=4) 生成 6100_10_*；其余走原有通道
        val outcome = when {
            kind == Kind.WORK -> startWorkWalking(raw, effectiveHire, hireTarget, effStrictTarget, effStrictCaps, v2701Offer)
            kind == Kind.STUDY && v2701Study != null -> StartOutcome(
                PetResult.write {
                    service.outdoorV2701.startEvent(
                        scene = Proto.SCENE_SCHOOL,
                        eventId = v2701Study.eventId,
                        name = v2701Study.name,
                    )
                },
                null,
                false,
            )
            else -> StartOutcome(PetResult.write { if (kind == Kind.STUDY) service.story.startSchool(raw) else service.story.startAdventure(raw) }, null, false)
        }
        if (outcome.strictHireRejected && effStrictTarget != null) {
            daily.clearStartClaim()
            val rej = outcome.result as? PetResult.Rejected
            val msg = rej?.message.orEmpty().ifBlank { rej?.describe().orEmpty() }
            val capped = AccountLinkPolicy.isWorkMainCappedReject(msg)
            if (capped) {
                daily.markWorkMainCapped(effStrictTarget.first)
                if (config.linkConfig.workCapFallback) {
                    noteStrictWorkCapFallback(effStrictTarget.first, msg)
                    return startMain(d, snap, preResolvedV2701Work = preResolvedV2701Work)
                }
            }
            val chk = StrictHireCheck.Busy(msg.ifBlank { "大号暂不可雇佣" }, isCappedToday = capped)
            return handleStrictWorkUnavailable(effStrictTarget.first, chk, snap)
        }
        val r = outcome.result
        val hired = outcome.hired
        val started = r.getOrNull()
        var sid = started?.storyId.orEmpty()
        var effKind = kind
        var durFinal = (started?.durationSeconds?.takeIf { it > 0 } ?: effDurSec).coerceAtLeast(20L)
        var startSec = started?.startedAt ?: 0L
        var inferred = false
        var finishedAlready = false
        if (sid.isEmpty() && r is PetResult.Rejected) {
            // 服务器明确拒绝 = 真失败（不是“未确认”）；认领同步作废，免得误领用户随后手动开的同类任务
            daily.clearStartClaim()
            // 若服务端拒因提示宠物已在外出/忙碌（如 135054 或刚被好友抢先雇走），立即回查一次状态接管，不白睡 1~10 分钟卡「稍作休息」
            if (r.code == 135054 || r.message.contains("外出") || r.message.contains("进行中") || r.message.contains("忙碌")) {
                currentStory()?.takeIf { it.storyId.isNotEmpty() && it.remainingSeconds > 0 }?.let { liveNow ->
                    log("🔁 开工被拒(${r.describe()})后复查发现已有进行中任务 sid=${liveNow.storyId} → 立即接管")
                    rejectCode = 0; rejectStreak = 0
                    view.noteStory(liveNow, recall.isMine(liveNow))
                    return busy(liveNow)
                }
            }
            rejectStreak = if (r.code == rejectCode) rejectStreak + 1 else 1
            rejectCode = r.code
            if (r.code != io.github.juwanhwang.autoqqpet.net.Commands.CODE_WRONG_SUB &&
                !CatalogReader.invalidateForReject(r.code, System.currentTimeMillis())) {
                log("  开工仍被拒 code=${r.code}：与上次同码，目录不再重复全量刷新")
            }
            io.github.juwanhwang.autoqqpet.pet.FatigueText.detect(r.message)?.let { noteTiredText(raw.subEventType, it, "开工回包") }
            if (shortAdv) pace.noteFail(System.currentTimeMillis())
            val n = daily.bumpPendingRetry()
            log("❌ 启动失败（服务器拒绝，retry=$n）: ${d.detail} ${r.describe()}")
            val delayMs = startRetryDelayMs(rejectStreak)
            val waitMs = if (n >= config.maxStartRetry) maxOf(delayMs, 10 * 60_000L) else delayMs
            val rejHint = r.message.trim().ifBlank { "${waitMs / 1000}s 后重试" }.take(28)
            view.noteActivity("waiting", "开工被拒(${r.code})：$rejHint")
            log("  开工被拒退避：code=${r.code} 连续第 $rejectStreak 次被拒，${delayMs / 1000} 秒后再试")
            if (n >= config.maxStartRetry) { daily.clearPending(); arm(waitMs, "backoff") } else arm(delayMs, "startretry")
            return "start-failed"
        }
        if (sid.isEmpty()) {
            // 空回包 / 无回包（Unverified）：两者都不可靠（D4）→ 统一读状态核对，绝不重发
            val v = verifyStart(kind, sentAt)
            if (v != null) {
                sid = v.storyId; inferred = true; finishedAlready = v.finished
                effKind = when (io.github.juwanhwang.autoqqpet.pet.OutingKind.ofStoryId(sid)) {
                    io.github.juwanhwang.autoqqpet.pet.OutingKind.STUDY -> Kind.STUDY
                    io.github.juwanhwang.autoqqpet.pet.OutingKind.WORK -> Kind.WORK
                    io.github.juwanhwang.autoqqpet.pet.OutingKind.ADVENTURE -> Kind.ADVENTURE
                    else -> kind
                }
                if (v.durationSec > 0) durFinal = v.durationSec
                if (v.startSec > 0) startSec = v.startSec
                log("✅ $kind 回包${r.describe()}，读状态核对：${v.how} → 已生效，按 $effKind 登记 sid=$sid（不重发）")
            } else {
                // 未确认 ≠ 失败：只是核对不到。不立即重下单，按退避等一会再走决策（下一轮开头还会再读状态）
                if (shortAdv) pace.noteFail(System.currentTimeMillis())
                val n = daily.bumpPendingRetry()
                val backoff = (60_000L shl (n - 1).coerceIn(0, 4)).coerceAtMost(10 * 60_000L)
                // 排班步记下意图：这趟若其实跑了、之后在结算时被补记，对上开始时刻就把步的次数补回去
                val tag0 = when (kind) { Kind.STUDY -> "study"; Kind.WORK -> "work"; else -> "adventure" }
                activeStep?.takeIf { it.kind.ledgerTag == tag0 }?.let {
                    daily.noteUnconfirmedIntent(it.id, tag0, ((durFinal + 59) / 60).toInt().coerceAtLeast(1), sentAt)
                }
                log("⚠️ 启动已发出但未确认（${r.describe()}；核对 $VERIFY_TRIES 次服务器均未见新任务，unconfirmed=$n）→ 按未生效处理，${backoff / 1000}s 后再决策（不立即重发）")
                view.noteActivity("waiting", "开始命令未确认，${backoff / 1000}s 后核对")
                arm(backoff, "unconfirmed"); return "start-unconfirmed"
            }
        }
        var afterStory: StoryStatus? = null
        if (!inferred) {
            // 回包给了 storyId：服务器已受理。状态读暂时看不到运行（短冒险可能已结束/读延迟）也按已开登记，下一轮结算阶段核对
            val after = currentStory()
            afterStory = after
            if (after == null || after.storyId != sid || after.remainingSeconds <= 0) {
                log("ℹ️ 回包已给 sid=$sid，但状态读暂未见运行（${after?.storyId ?: "空"}）→ 按已开登记，到期结算时再核对")
            } else if (after.startedAt > 0) startSec = after.startedAt
        }
        if (shortAdv) pace.noteOk()
        rejectCode = 0; rejectStreak = 0   // 开工成功：被拒退避清零
        val durMin = ((durFinal + 59) / 60).toInt().coerceAtLeast(1)
        val tag = when (effKind) { Kind.STUDY -> "study"; Kind.WORK -> "work"; else -> "adventure" }
        val creditStepId = activeStep?.takeIf { it.kind.ledgerTag == tag }?.id ?: ""
        val counted = daily.countTaskOnce(sid, tag, durMin, effKind == Kind.ADVENTURE, seconds = durFinal, stepId = creditStepId)
        // 只有首次登记且直接拿到回包的雇佣才触发喂食。核对到任务在跑不能证明雇到了谁。
        val confirmedHire = hired?.takeIf { counted && !inferred }
        if (confirmedHire != null) {
            noteHire(confirmedHire, outcome.reuse)
            if (effStrictTarget != null) {
                linkWorkBusyStreak = 0
                daily.increment(AccountLinkPolicy.KEY_WORK_HIRE_DONE)
                if (alerts.get(Alerts.LINK_WAIT)?.incident?.startsWith("work_cap_") == true) {
                    alerts.clear(Alerts.LINK_WAIT)
                }
            }
        }
        if (counted) daily.clearUnconfirmedIntent()
        daily.noteStarted(sid)
        // 均衡学习轮转：真正派出一趟学习（自动模式或最优排班的「均衡」属性步、非重复登记）后，指针跳到所派课程属性的下一个
        if (counted && config.balancedStudy && effKind == Kind.STUDY && (activeStep == null || activeStep?.attr == "均衡")) {
            val used: Attr? = v2701Study?.let { offer ->
                when (StudyOfferPolicy.primaryAttrOf(offer)) {
                    "力量" -> Attr.STRENGTH
                    "智力" -> Attr.INTEL
                    "魅力" -> Attr.CHARM
                    else -> null
                }
            } ?: snap.courses.firstOrNull { it.subEventType == raw.subEventType && it.name == raw.name }?.attr
            if (used != null) daily.setStudyRotationNext(StudyRotation.indexAfter(daily.studyRotationNext(), used))
        }
        // 到期时刻以服务器开始时间戳（秒）为准（B7）：本地“发出时刻 + 时长”会因回包延迟/核对耗时偏几秒到几十秒
        var endAt = TaskClock.endAt(startSec, durFinal, System.currentTimeMillis())
        var deductedNow = 0L
        daily.setPending(sid, tag, endAt, durMin,
            // v2701 动态委托/课程不绑定旧目录固定 subEventType，防止实收污染旧目录均值
            sub = if (inferred || v2701Offer != null || v2701Study != null) 0 else raw.subEventType, expected = if (inferred) 0 else effExpected, name = effTaskName, durationSec = durFinal,
            // 职业在开工时定格（打工定价按「职业+时长」记账，编号/名字都会漂移、职业不会）；非打工记 0
            career = if (effKind == Kind.WORK) (hireTarget?.careerType ?: snap.jobs.firstOrNull { it.subEventType == raw.subEventType }?.careerType ?: 0L) else 0L,
            // 鼓励目标次数在开工时定格：推断生效（没拿到回包）与冒险不鼓励（冒险发 0x9c44 报 135011）
            encourageTarget = if (!inferred && effKind != Kind.ADVENTURE) config.encourageTimes else 0,
            // 派发时刻（发出开始命令那一刻）：冒险耗时记账的起算点，结案时按它算整趟墙钟
            dispatchedAtMs = sentAt,
            fatigued = v2701Offer?.isFatigue == true || v2701Study?.isFatigue == true)
        daily.clearStartClaim()   // 登记已落账（回包直达与推断生效两条路都汇到这里），认领完成使命
        // 学费在开课时由服务器扣下：记进模块自家支出，免得下轮读金币时被当成用户手动消费、下调今日基线
        if (effKind == Kind.STUDY) {
            val fee = v2701Study?.goldCost?.toInt()?.takeIf { it > 0 }
                ?: snap.courses.firstOrNull { it.subEventType == raw.subEventType && it.name == raw.name }?.fee
                ?: 0
            if (fee > 0) daily.noteModuleGoldSpend(fee)
        }
        // 自动鼓励第 1 次在开工后立刻发（旧版一直如此）；设了 N>1 次时其余由 busy() 按间隔补发
        if (daily.pendingEncourageTarget() > 0) encourageOnce(sid)
        // 自动用任务加成道具（2026-11-11）：学习/打工各一档，并与加速沙漏共享同一包 0x975f_1 原始字节（0 额外读包）
        val sharedProgressRaw = maybeUseTaskItem(sid, effKind, inferred)
        if (!finishedAlready && !inferred && (effKind == Kind.WORK || effKind == Kind.STUDY) &&
            (config.hourglassOn || sharedProgressRaw != null)
        ) {
            val hgRes = maybeUseHourglass(
                sid = sid,
                tag = tag,
                isMine = true,
                hiredNow = false,
                remainingSec = ((endAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(1L),
                durationSec = durFinal,
                startSec = startSec,
                baseDeductedSec = 0L,
                initialProgressRaw = sharedProgressRaw,
                offerFatigued = v2701Offer?.isFatigue == true || v2701Study?.isFatigue == true,
            )
            if (hgRes != null && hgRes.usedCount > 0) {
                endAt = hgRes.newEndMs
                deductedNow = hgRes.deductedSec
                if (hgRes.finished) {
                    settlePhase(
                        StoryStatus(
                            storyId = sid, stateCode = 0L, remainingSeconds = 0L,
                            durationSeconds = durFinal, startedAt = startSec, recallable = false,
                            deductedSeconds = hgRes.deductedSec,
                            outdoorVersion = if (view.v2701Enabled || sid.contains("_10_")) 4 else 0,
                        ),
                    )
                    view.noteStoryIdleConfirmed()
                    finishedAlready = true
                }
            }
        }
        // 天色不对检查：模块派出的冒险都挂记号（含排班，2026-10-19 用户拍板；不想要的人关
        // 「天色不对自动召回」开关即可，不给排班单设开关）。手动/外部故事根本不经这里。
        // 挂记号，并把第一次唤醒提前到检查点——不然短冒险要到到期结算才有 tick，检查窗口早就过了
        val weatherArmed = !finishedAlready && effKind == Kind.ADVENTURE && config.weatherRecallOn
        if (weatherArmed) daily.armWeatherCheck(sid, System.currentTimeMillis() + WEATHER_CHECK_AFTER_MS)
        val nowAfterStart = System.currentTimeMillis()
        val endDelay = (endAt - nowAfterStart).coerceAtLeast(0L) + if (effKind == Kind.ADVENTURE) config.adventureSettleBufferMs else config.effectiveSettleBufferMs
        if (finishedAlready) {
            log("ℹ️ 这一趟已完成或由沙漏加速结束，马上自动刷新并接下一轮")
            view.noteActivity("waiting", "沙漏加速已结算，即将自动刷新并重开下一轮")
            armAt(nowAfterStart + 1_000L, "after-hourglass")
        } else {
            val settleWallAt = nowAfterStart + endDelay
            val settleTag = settleWakeTag(config.effectiveRankTurbo)
            // 极致冲榜开工后已同步冲刷后置杂事，直接锁定 rank-settle 强力闹钟保全 Doze 配额；
            // 常规模式则与 busy() 对齐排 5 分钟 recheck / 杂事 / 鼓励，及时发现手动沙漏结算并自动刷新重开。
            val preSettleGuard = (!weatherArmed && config.effectiveRankTurbo) ||
                shouldSuppressBusyAuxInRank(config.effectiveRankTurbo, endDelay)
            val encApplies = daily.pendingId() == sid
            val encNextAt = if (encApplies) EncouragePlan.nextAt(daily.pendingEncourageTarget(), daily.pendingEncourageDone(), daily.pendingEncourageAt()) else Long.MAX_VALUE
            val encWaitMs = if (encNextAt == Long.MAX_VALUE) Long.MAX_VALUE else (encNextAt - nowAfterStart).coerceAtLeast(1_000L)
            val weatherWaitMs = if (weatherArmed) WEATHER_CHECK_AFTER_MS else Long.MAX_VALUE
            val effRecheckMs = if (endDelay <= RECHECK_MS ||
                shouldSkipIntermediateWakeForDoze(config.effectiveRankTurbo, true, settleWallAt, nowAfterStart + RECHECK_MS, "recheck")
            ) Long.MAX_VALUE else RECHECK_MS
            val rawBagWaitMs = chores.coinBagWaitMs(nowAfterStart)
            val bagWaitMs = if (rawBagWaitMs == Long.MAX_VALUE ||
                shouldSkipIntermediateWakeForDoze(config.effectiveRankTurbo, true, settleWallAt, nowAfterStart + rawBagWaitMs, "coinbag")
            ) Long.MAX_VALUE else rawBagWaitMs
            val rawSparkWaitMs = chores.sparkWaitMs(nowAfterStart)
            val sparkWaitMs = if (rawSparkWaitMs == Long.MAX_VALUE ||
                shouldSkipIntermediateWakeForDoze(config.effectiveRankTurbo, true, settleWallAt, nowAfterStart + rawSparkWaitMs, "spark")
            ) Long.MAX_VALUE else rawSparkWaitMs
            val rawLinkPkWaitMs = linkPkWaitMs(nowAfterStart)
            val effLinkPkWaitMs = if (rawLinkPkWaitMs == Long.MAX_VALUE || config.rankMode) {
                Long.MAX_VALUE
            } else rawLinkPkWaitMs.coerceAtLeast(60_000L)
            val armInMs = if (preSettleGuard) {
                endDelay.coerceAtLeast(1_000L)
            } else {
                minOf(endDelay.coerceAtLeast(1_000L), effRecheckMs, encWaitMs, weatherWaitMs, bagWaitMs, sparkWaitMs, effLinkPkWaitMs)
            }
            val wakeTag = when {
                preSettleGuard -> settleTag
                weatherWaitMs != Long.MAX_VALUE && armInMs == weatherWaitMs -> "weather-check"
                encWaitMs != Long.MAX_VALUE && armInMs == encWaitMs -> "encourage"
                bagWaitMs != Long.MAX_VALUE && armInMs == bagWaitMs -> "coinbag"
                sparkWaitMs != Long.MAX_VALUE && armInMs == sparkWaitMs -> "spark"
                effLinkPkWaitMs != Long.MAX_VALUE && armInMs == effLinkPkWaitMs -> "link-pk"
                effRecheckMs != Long.MAX_VALUE && armInMs == effRecheckMs -> "recheck"
                else -> settleTag
            }
            val targetWakeAtMs = if (wakeTag == settleTag) settleWallAt else nowAfterStart + armInMs
            val ceilingMs = if (wakeTag == "recheck" || wakeTag == "coinbag" || wakeTag == "spark" || wakeTag == "link-pk") settleWallAt else Long.MAX_VALUE
            armAt(targetWakeAtMs, wakeTag, maxWallMs = ceilingMs)
            view.noteActivity(tag, "${cn(effKind)}「$effTaskName」${durFinal}s" + if (deductedNow > 0L) "（已加速 ${deductedNow}s）" else "")
            // 主页立刻显示“正在…”（v2.1.1）：开工后把任务写进 view（之前只在每轮开头读状态，开工后要等 45 分钟才更新 → 主页一直显示稍作休息）
            val live = afterStory?.takeIf { it.storyId == sid && it.remainingSeconds > 0 }?.copy(
                remainingSeconds = ((endAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(1L),
                deductedSeconds = maxOf(afterStory.deductedSeconds, deductedNow),
            ) ?: StoryStatus(
                sid, 0, ((endAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0), durFinal, startSec, true,
                deductedSeconds = deductedNow,
                outdoorVersion = if (view.v2701Enabled || sid.contains("_10_")) 4 else 0,
            )
            view.noteStory(live, true)
        }
        val settleDesc = if (finishedAlready) "并由沙漏加速结束结算，即将自动刷新重开" else "，${endDelay / 1000}s 后到期结算"
        log("✅ 已${if (hired != null && !inferred) "雇佣${hired.first}" else ""}${cn(effKind)}「$effTaskName」sid=$sid 时长${durFinal}s$settleDesc" +
            (if (deductedNow > 0L) "（已加速${deductedNow}s）" else "") +
            (if (inferred) "（推断生效）" else "") + (if (!counted) "（已进过账，不重复计入）" else ""))
        // 先登记任务、安排结算并更新主页，喂食失败也不影响已开工的任务；联动雇大号时放行大号喂食（即使不在雇佣名单内）。
        if (confirmedHire != null) {
            friends?.feedAfterHire(confirmedHire, hireOwner, config.hireFeed, allowUnlistedUin = effStrictTarget?.first.orEmpty())
        }
        // 极致冲榜后置任务：新任务已在服务器开跑，此刻补跑自家福袋、职业自动解锁、历史对账与杂事（零阻塞衔接）
        if (config.effectiveRankTurbo && !finishedAlready && durFinal >= 10 * 60L) {
            flushRankDeferredWork()
        }
        return "started:$tag:$effTaskName"
    }

    /** 执行冲榜黄金路径延后的辅助工作（仅在下一单已启动或处于非紧急等待期调用）。 */
    private fun flushRankDeferredWork(runChores: Boolean = true) {
        if (pendingDeferredOwnCoinBag) {
            pendingDeferredOwnCoinBag = false
            val fm = friends
            if (config.coinBagOn && fm != null) {
                runCatching {
                    fm.claimOwnCoinBags(
                        cap = config.coinBagMaxPerDay,
                        shareDoubleOn = config.coinBagShareDoubleOn,
                        shareTargetUin = config.coinBagShareTargetUin,
                    )
                }.onFailure { log("🧧 冲榜后置检查自家福袋出错：${it.message}") }
            }
        }
        if (pendingDeferredUnlockTag.isNotEmpty()) {
            val unlockTag = pendingDeferredUnlockTag
            pendingDeferredUnlockTag = ""
            maybeAutoUnlockAfterSettle(unlockTag, stale = false, abortedEarly = false)
        }
        if (pendingDeferredHistorySync) {
            pendingDeferredHistorySync = false
            syncHistoryIfStale()
        }
        if (runChores && pendingDeferredChores) {
            pendingDeferredChores = false
            chores.runDue().takeIf { it.isNotEmpty() }?.let { log("🧹 杂事（冲榜后置）：${it.joinToString("；")}") }
        }
    }


    /**
     * 发一次鼓励并记账（pend.enc_*）。成功才计数；服务器明确拒绝 = 本趟到顶/不支持，
     * 把已发记满、本趟停发；通信未确认不计数，靠 [EncouragePlan.GAP_MS] 间隔在 busy() 里再试。
     */
    private fun encourageOnce(sid: String) {
        val target = daily.pendingEncourageTarget()
        if (target <= 0 || daily.pendingEncourageDone() >= target) return
        val r = PetResult.write { service.story.encourage(sid) }
        daily.setPendingEncourageAt(System.currentTimeMillis())
        when {
            r.ok -> {
                val done = daily.pendingEncourageDone() + 1
                daily.setPendingEncourageDone(done)
                log("👏 鼓励 $done/$target 次（sid=$sid）")
            }
            r is PetResult.Rejected -> {
                daily.setPendingEncourageDone(target)
                log("👏 鼓励被服务器拒绝，本趟不再发：${r.describe()}")
            }
            else -> log("👏 鼓励未确认，稍后复查时再试：${r.describe()}")
        }
    }

    // ———————————————— 外部任务 / 出门记录 / 写后核对 ————————————————

    /**
     * 开工认领领回：[startMain] 发指令前记了认领，但回包与写后核对都丢了登记时，认领会留下来；
     * 状态读到一份不认识的在跑任务时先对认领——窗口内（[StartClaim.WINDOW_MS]）、种类一致就是自家
     * 刚开的那份（状态读阶段拿不到任务名，名字不参与这次判定，见 [StartClaim.matches]）。
     * 按接手口径补登记成正式 pending：到期走 [TaskClock]（与 [busy] 的接手登记同一算法），
     * 目录预期与鼓励目标记 0（与“推断生效”登记一致：没拿到开工回包就没有预期可记）。
     * 在跑的只有这一份，旧 pending 指向的那份已不在跑，setPending 直接覆盖即接手。领回后清认领。
     * @return 是否领回（领回后调用方按自家任务继续走）。
     */
    private fun claimBackIfOurs(st: StoryStatus): Boolean {
        val (cKind, cName, cAt) = daily.startClaim()
        if (cAt <= 0L) return false
        val now = System.currentTimeMillis()
        if (StartClaim.expired(cAt, now)) { daily.clearStartClaim(); return false }
        if (!StartClaim.matches(cKind, cName, cAt, kindTag(st), "", now)) return false
        daily.clearStartClaim()
        daily.noteStarted(st.storyId)
        daily.setPending(st.storyId, kindTag(st),
            TaskClock.endAt(st.startedAt, st.durationSeconds, now, st.remainingSeconds),
            (st.remainingSeconds / 60).toInt(),
            name = cName, durationSec = st.durationSeconds,
            // 认领里存的就是当初发出开始命令的时刻，认领回来的趟耗时记账从那时起算，不从领回算
            dispatchedAtMs = cAt)
        val oc = io.github.juwanhwang.autoqqpet.pet.OutingKind.ofStoryId(st.storyId)
        val label = if (cName.isNotEmpty()) "「$cName」" else ""
        log("👀 这份${oc.cn}$label 是刚刚开的那份，开工登记丢了，已补回来（sid=${st.storyId}）")
        return true
    }

    /**
     * 不是本模块开的任务（用户在 QQ 里手动开的、被雇的…）：读一次 0x9874 详情拿真名与服务器开始时间，给主页显示（B1）。
     * 每个 storyId 只读一次；读不到就算了（界面显示“外出中”）。
     */
    private fun describeExternal(st: StoryStatus) {
        if (externalInfo.containsKey(st.storyId)) { view.externalName = externalInfo[st.storyId]?.first.orEmpty(); return }
        val d = PetResult.read { service.story.detail(st.storyId) }.getOrNull()
        val name = d?.title.orEmpty()
        externalInfo[st.storyId] = name to (d?.startSec ?: 0L)
        if (externalInfo.size > 50) externalInfo.keys.take(25).forEach { externalInfo.remove(it) }
        view.externalName = name
        log("👀 宠物在外：${io.github.juwanhwang.autoqqpet.pet.OutingKind.ofStoryId(st.storyId).cn}「${name.ifEmpty { "未知" }}」不是 Autoqqpet 开的（sid=${st.storyId}，剩 ${st.remainingSeconds}s）→ 等它结束再接手")
    }

    /**
     * 出门记录对账（B3）：每 30 分钟读一页 0x9876，把今天的、还没记过的已结束记录补进“今天”（noteDone 按 storyId 去重）。
     * 只认能读出时间戳且落在今天的记录；时间戳认不出就不补（宁可少记不乱记）。外部任务（手动/被雇）也会因此进统计。
     */
    private fun syncHistoryIfStale() {
        val now = System.currentTimeMillis()
        if (now - lastHistorySync < HISTORY_SYNC_MS) return
        lastHistorySync = now
        val page = PetResult.read { service.story.history() }.getOrNull() ?: return
        val today = io.github.juwanhwang.autoqqpet.pet.Day.today()
        val running = view.story?.takeIf { it.remainingSeconds > 0 }?.storyId.orEmpty()
        var added = 0
        var reads = 0
        val addedDesc = ArrayList<String>()
        for (rec in page.records) {
            if (rec.atMs <= 0 || io.github.juwanhwang.autoqqpet.pet.Day.of(rec.atMs) != today) continue
            val tag = rec.kind.tag.takeIf { it == "study" || it == "work" || it == "adventure" } ?: continue
            // 还在跑 / 还在等结算的不补（进行中不算「今天」；结算阶段自己处理）；本模块开的已在台账里
            if (rec.storyId == daily.pendingId() || rec.storyId == running || daily.isMine(rec.storyId)) continue
            if (daily.inLedger(rec.storyId)) {
                // 事后兜底纠偏：结算当口若未识别出被雇佣、出门记录标题带「（被雇佣）」，立即补打「被雇」标从自家学工与疲劳中剥离
                if (tag == "work" && rec.hiredSide) daily.markLedgerHired(rec.storyId)
                continue
            }
            // v2.1.1：补进**台账**（与时间线、「今天」同源），开始时间与时长取单条详情；读不到开始时间就不补（宁可少记不乱记）
            if (reads++ >= 6) break
            val d = PetResult.read { service.story.detail(rec.storyId) }.getOrNull() ?: continue
            if (d.startSec <= 0) continue
            // 详情归属核对（2026-10-16 幻影记录实锤）：详情回包的 storyId 是请求参数回填、不可信，
            // 但场景（.11）是服务器给的——与列表条目的种类对不上，说明这份详情不是这一条的
            // （真机案例：拿打工的详情给一条学习记录补记，开始时间/时长全借错，还因种类不同绕过去重）。
            // 场景缺失（0）时 StoryDetail.kind 会回退到按 id 猜，与 rec.kind 恒等、核对自动放行。
            if (d.kind != rec.kind) {
                log("📒 对账跳过：记录 ${rec.storyId} 是${rec.kind.cn}，详情场景却是${d.kind.cn}，疑似详情串条，不补记")
                continue
            }
            val sec = maxOf(d.courseMinutes * 60, d.beats.maxOfOrNull { it.second } ?: 0L)
            val startMs = d.startSec * 1000
            if (startMs + sec * 1000 > System.currentTimeMillis()) continue   // 还没结束
            val hiredOut = tag == "work" && (rec.hiredSide || d.hiredSide || daily.isConfirmedHired(rec.storyId))
            if (hiredOut) daily.markConfirmedHired(rec.storyId)
            if (daily.appendReconciled(rec.storyId, tag, startMs, sec, hiredOut = hiredOut)) {
                added++
                // 补记必须留明细（2026-10-16 排查“今天多出一条学习”时，旧日志只有条数、无从对账）
                addedDesc += "${rec.kind.cn}${if (hiredOut) "(被雇)" else ""}「${rec.title.ifEmpty { d.title }}」${rec.storyId}"
            }
        }
        if (added > 0) log("📒 出门记录对账：补记今天已结束的 $added 条（含不是本模块开的）：${addedDesc.joinToString("；")}")
    }

    private data class Verified(val storyId: String, val how: String, val durationSec: Long = 0, val startSec: Long = 0, val finished: Boolean = false)

    /**
     * 写命令（0x975e）回包空/没回包后的核对（D3/D4）：先读状态（busy:storyId），再读出门记录最新条目（短冒险可能已结束）。
     * 认新任务的条件：storyId 前缀与本次下单的场景一致、不是已结算/上一条登记的任务；出门记录里还要求时间戳不早于下单时刻 60 秒前。
     */
    private fun verifyStart(kind: Kind, sentAt: Long): Verified? {
        val prefix = when (kind) { Kind.STUDY -> setOf("6100"); Kind.WORK -> setOf("6400", "6500"); else -> setOf("6700") }
        repeat(VERIFY_TRIES) { i ->
            if (i > 0) runCatching { Thread.sleep(HumanJitter.forSleep(VERIFY_GAP_MS)) }
            val st = PetResult.read { service.story.status() }.getOrNull()
            if (st != null && st.storyId.isNotEmpty() && st.remainingSeconds > 0 && st.kindPrefix in prefix &&
                st.storyId != daily.pendingId() && !daily.isSettled(st.storyId)) {
                return Verified(st.storyId, "状态读到 busy:${st.storyId}", st.durationSeconds, st.startedAt)
            }
            val page = PetResult.read { service.story.history(pageSize = 5) }.getOrNull()
            val rec = page?.records?.firstOrNull { it.storyId.take(4) in prefix && !daily.isSettled(it.storyId) && !daily.isMine(it.storyId) }
            if (rec != null && rec.atMs >= sentAt - 60_000L) {
                return Verified(rec.storyId, "出门记录最新一条「${rec.title}」", finished = true)
            }
        }
        return null
    }

    private fun cn(k: Kind) = when (k) { Kind.STUDY -> "开课"; Kind.WORK -> "开工"; else -> "冒险" }

    /**
     * 任务加成道具（反编译 `pet_play.apk` `Li6/f;` + `Ld6/j0;` + `Lv5/z0;` + `Lp5/b;` 实锤修复）：
     *  1. 先从当前故事进度 `0x975f_1` (`Lv5/p.f16`) 读取本趟真实可用背包（含真实 SKU `itemId` 与持有量）；
     *     若回包未带 `f16`，再回退查 `0x9bd5_1` 的真实背包库存字段 `f3.f2.f5`；
     *  2. 调 `0x9d9e_0` 时把真实 `stock.itemId` 放进 `f4.2`（此前误传场景号 1/2，导致打工的元气美式等非 1 号 SKU 全部 135105 失败）；
     *  3. 若同族持有多个 SKU，前一个 SKU 被拒（非 135109）会自动尝试下一个已持有的 SKU；
     *  4. 仅当全部已持有 SKU 都连续被拒达 [ITEM_REJECT_LIMIT] 次才当天跳过，次日恢复。
     */
    private fun maybeUseTaskItem(sid: String, kind: Kind, inferred: Boolean): ByteArray? {
        val family = when (kind) { Kind.STUDY -> ItemFamily.STUDY; Kind.WORK -> ItemFamily.WORK; else -> return null }
        val on = if (kind == Kind.STUDY) config.effectiveStudyItemOn else config.effectiveWorkItemOn
        if (!on || sid.isEmpty() || inferred) return null
        val label = if (kind == Kind.STUDY) "学习" else "打工"
        val rejectKey = "item_reject_$family"
        if (daily.count(rejectKey) >= ITEM_REJECT_LIMIT) return null
        var rawProgress: ByteArray? = null
        runCatching {
            rawProgress = PetResult.read { service.story.progressRaw(sid) }.getOrNull()
            val fromProgress = rawProgress?.let { Parsers.storyBagItems(it, family, includeHourglass = false) }.orEmpty()
            val candidates = selectUsableTaskItems(
                fromProgress = fromProgress,
                fromMall = if (fromProgress.isEmpty()) PetResult.read { service.item.inventory(family) }.getOrNull().orEmpty() else emptyList(),
                family = family,
            )
            if (candidates.isEmpty()) {
                log("🍹 任务道具：背包里没有可用的${label}加成道具，跳过")
                return@runCatching
            }
            var lastReject: PetResult.Rejected? = null
            for (stock in candidates) {
                when (val r = PetResult.write { service.item.use(family, sid, stock.itemId) }) {
                    is PetResult.Ok -> {
                        daily.setCount(rejectKey, 0)
                        val name = stock.name.ifBlank { "id=${stock.itemId}" }
                        log("🍹 已用一颗${label}加成道具「$name」（剩余 ${(stock.count - 1).coerceAtLeast(0)}）：${r.value}")
                        return@runCatching
                    }
                    is PetResult.Rejected -> {
                        if (r.code == 135109) {
                            log("🍹 本趟已喝过 1 杯，跳过（${stock.name.ifBlank { "id=${stock.itemId}" }}）")
                            return@runCatching
                        }
                        lastReject = r
                        log("🍹 尝试使用${label}加成道具「${stock.name.ifBlank { "id=${stock.itemId}" }}」(itemId=${stock.itemId}) 被拒：${r.describe()}")
                    }
                    else -> {
                        log("🍹 道具使用未确认（${stock.name.ifBlank { "id=${stock.itemId}" }}）：${r.describe()}")
                        return@runCatching
                    }
                }
            }
            if (lastReject != null) {
                val fails = daily.count(rejectKey) + 1
                daily.setCount(rejectKey, fails)
                if (fails >= ITEM_REJECT_LIMIT) {
                    log("🍹 道具使用连续被拒 $fails 次（${lastReject.describe()}），今日自动跳过${label}加成道具，明天恢复")
                } else {
                    log("🍹 道具使用被拒（$fails/$ITEM_REJECT_LIMIT）：${lastReject.describe()}")
                }
            }
        }.onFailure { log("🍹 自动用道具出错：${it.message}") }
        return rawProgress
    }

    private data class HourglassRunResult(
        val usedCount: Int,
        val savedSec: Long,
        val newEndMs: Long,
        val deductedSec: Long,
        val remainingSec: Long,
        val finished: Boolean,
    )

    private sealed interface V2701ResolveResult<out T> {
        data class Selected<T>(val value: T) : V2701ResolveResult<T>
        data class Blocked(
            val reason: String,
            val waitMs: Long = 60_000L,
            /** 带 `hiredPetId` 查目录时整板不可执行（非自身需照顾/非时间窗），允许普通自动雇佣换下一位好友或退回独自打工。 */
            val hireUnplayable: Boolean = false,
        ) : V2701ResolveResult<Nothing>
        data object NotSupported : V2701ResolveResult<Nothing>
    }

    /** 计算本次 v2701 任务允许的最大时长秒数（冲榜尾盘 21:58 / 非冲榜规划器带入的午夜不跨 0 点窗口）。 */
    private fun effectiveV2701MaxDurSec(d: Decision, nowMs: Long = System.currentTimeMillis()): Long {
        if (config.rankMode) {
            val monday = RankPlanner.resolveTargetWeekMonday(config.rankTargetWeekMonday, nowMs)
            val sunday = java.time.LocalDate.ofEpochDay(monday + 6L)
            val zone = java.time.ZoneId.systemDefault()
            val today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            return if (today < sunday) 0L else {
                val finalEndMs = sunday.atTime(21, 58).atZone(zone).toInstant().toEpochMilli()
                ((finalEndMs - nowMs) / 1000L).coerceAtLeast(1L)
            }
        }
        return d.maxDurationSec.coerceAtLeast(0L)
    }

    private fun fetchV2701StudyStageGrade(stage: Int, grade: Int): V2701StudyCatalog? {
        if (stage <= 0) {
            return PetResult.read { service.outdoorV2701.studyCatalog(forceHighest = true) }.getOrNull()
        }
        val first = PetResult.read {
            service.outdoorV2701.studyCatalog(stage = stage, grade = grade, forceHighest = false)
        }.getOrNull()
        if (first != null && first.offers.isNotEmpty() && (first.stage == stage || first.stage <= 0)) {
            return first
        }
        if (grade == 0) {
            val fallback = PetResult.read {
                service.outdoorV2701.studyCatalog(stage = stage, grade = 1, forceHighest = false)
            }.getOrNull()
            if (fallback != null && fallback.offers.isNotEmpty() && (fallback.stage == stage || fallback.stage <= 0)) {
                return fallback
            }
        }
        return first?.takeIf { it.offers.isNotEmpty() && (it.stage == stage || it.stage <= 0) }
    }

    /**
     * v2701 新版学习课程目录选课（`0x9fc1_0`）：
     * - 支持自定义排班钉住指定学园/年级（`schoolStage`/`schoolGrade`）与具体课程 `eventId`：
     *   - 钉具体 `eventId` 时严格只开该门课，未解锁/学费不足/超窗一律暂缓，绝不偷换课程；
     *   - 钉学院/年级选「自动」时严守该学园年级与所选属性边界，优先未结课课程，不跨属性也不越级；
     * - 常规模式优先复用本轮 `buildSnapshot` 已读到的 `snap.v2701StudyOffers`（0 额外读包）；未带快照时现查 `forceHighest = true`；
     * - 严守属性边界（`strictAttr`）、午夜不跨天/冲榜尾盘（`maxDurationSec`）与周日跨零点卡分（`crossMidnight` + `minDurationSec`）；
     * - 若全部可行课因体力/清洁不足被挡，先按最低需要量补给后重读一次；
     * - 仅当 `0x9fc1_0` 返回空/不支持且 `raw` 来自旧版时返回 `NotSupported` 平稳回退；已拿到新版目录但被规则约束拦截时返回 `Blocked`，绝不违规降级旧版。
     */
    private fun resolveV2701StudyOffer(
        raw: SceneOption,
        snap: Snapshot,
        d: Decision,
    ): V2701ResolveResult<V2701StudyOffer> {
        val nowMs = System.currentTimeMillis()
        val maxDurSec = effectiveV2701MaxDurSec(d, nowMs)
        val step = activeStep?.takeIf { it.kind == StepKind.STUDY }
        val pinnedStage = step?.schoolStage?.takeIf { it > 0 } ?: d.schoolStage.takeIf { it > 0 } ?: 0
        val pinnedGrade = step?.schoolGrade?.takeIf { it > 0 } ?: d.schoolGrade.takeIf { it > 0 } ?: 0
        val pinnedEventId = step?.eventId?.trim().orEmpty()
            .ifBlank { if (d.pinExactEvent) d.v2701EventId.trim() else "" }
        val goldNow = view.values?.gold?.toInt() ?: snap.gold
        val goldBudget = if (config.rankMode) goldNow else (goldNow - config.goldReserve).coerceAtLeast(0)

        var catalog: V2701StudyCatalog?
        var offers: List<V2701StudyOffer>

        if (pinnedStage > 0 || pinnedEventId.isNotEmpty()) {
            val snapCat = snap.v2701StudyCatalog
            val matchedSnapCat = snapCat?.takeIf { c ->
                pinnedStage > 0 && c.offers.isNotEmpty() && c.stage == pinnedStage &&
                    (pinnedGrade <= 0 || c.currentGrade?.grade == pinnedGrade)
            }
            val cachedByEvent = if (pinnedStage == 0 && pinnedEventId.isNotEmpty()) {
                snap.v2701StudyOffers[pinnedEventId]
            } else null

            if (cachedByEvent != null) {
                catalog = snapCat
                offers = listOf(cachedByEvent)
            } else if (matchedSnapCat != null) {
                catalog = matchedSnapCat
                offers = matchedSnapCat.offers
            } else {
                val fetched = fetchV2701StudyStageGrade(pinnedStage, pinnedGrade)
                if (fetched == null || fetched.offers.isEmpty()) {
                    val loc = step?.schoolDisplayLabel().orEmpty()
                        .ifBlank { if (pinnedStage > 0) JobCatalog.V2701Schools.formatStageGrade(pinnedStage, pinnedGrade) else "学园$pinnedStage" }
                    return V2701ResolveResult.Blocked("读取指定学园「$loc」课程目录失败，稍后重试")
                }
                catalog = fetched
                offers = fetched.offers
            }

            // 场景 A1：排班或开职业必修课明确钉死了具体课程 eventId —— 严格只开该门课，绝不静默替换成其他课
            if (pinnedEventId.isNotEmpty()) {
                val targetNameFallback = step?.itemName?.ifBlank { d.detail }?.ifBlank { pinnedEventId }
                    ?: d.detail.ifBlank { pinnedEventId }
                var target = offers.firstOrNull { it.eventId == pinnedEventId }
                    ?: return V2701ResolveResult.Blocked("指定课程「$targetNameFallback」不在当前学园目录中")
                if (target.locked || target.buttonText == "未解锁") {
                    val prereqTip = target.prereq?.name?.takeIf { it.isNotBlank() }?.let { "，需先结课《$it》" }.orEmpty()
                    return V2701ResolveResult.Blocked("指定课程「${target.name}」当前未解锁$prereqTip")
                }
                if (maxDurSec > 0L && target.durationSec > maxDurSec) {
                    return V2701ResolveResult.Blocked("指定课程「${target.name}」超出当前允许时间窗口")
                }
                if (target.goldCost > goldBudget.toLong()) {
                    return V2701ResolveResult.Blocked("可用金币不足以支付指定课程「${target.name}」学费（需 ${target.goldCost}，可用 $goldBudget）")
                }
                if (target.ownerNeedCare || !target.canDo) {
                    if (target.ownerNeedCare) {
                        ensurePreTaskCare(
                            taskName = "定向学习「${target.name}」",
                            snap = snap,
                            estStaminaCost = target.staminaCost.toInt(),
                            estCleanCost = target.cleanCost.toInt(),
                            currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                            currentClean = view.values?.clean?.toInt() ?: snap.clean,
                            forceServerCare = true,
                        )
                        fetchV2701StudyStageGrade(pinnedStage, pinnedGrade)?.offers
                            ?.firstOrNull { it.eventId == pinnedEventId }
                            ?.let { target = it }
                    }
                    if (!target.canDo || target.ownerNeedCare) {
                        return V2701ResolveResult.Blocked("指定课程「${target.name}」当前不可开课（${target.toastMsg.ifBlank { "暂不可做" }}）")
                    }
                }
                val gradeTag = catalog?.let { c ->
                    listOf(c.schoolName, c.currentGrade?.name.orEmpty()).filter { it.isNotBlank() }.joinToString(" ")
                }.orEmpty().ifBlank {
                    step?.schoolDisplayLabel().orEmpty()
                        .ifBlank { if (pinnedStage > 0) JobCatalog.V2701Schools.formatStageGrade(pinnedStage, pinnedGrade) else "" }
                }
                val pinLabel = if (step != null) "排班钉课" else "定向开课"
                log(
                    "📌 v2701 $pinLabel${if (gradeTag.isNotEmpty()) "[$gradeTag]" else ""}：精确命中「${target.name}」" +
                        "（${target.durationMin}分/学分${target.studyCredit}/学费${target.goldCost}，eventId=${target.eventId}）",
                )
                return V2701ResolveResult.Selected(target)
            }
        } else {
            catalog = snap.v2701StudyCatalog
            offers = snap.v2701StudyOffers.values.toList()
            if (offers.isEmpty()) {
                val fetched = PetResult.read { service.outdoorV2701.studyCatalog(forceHighest = true) }.getOrNull()
                if (fetched == null || fetched.offers.isEmpty()) {
                    return if (raw.v2701EventId.isNotEmpty() || d.v2701EventId.isNotEmpty()) {
                        V2701ResolveResult.Blocked("v2701 学习目录读取为空，稍后重试")
                    } else {
                        V2701ResolveResult.NotSupported
                    }
                }
                catalog = fetched
                offers = fetched.offers
            }
        }
        val plannedCourse = snap.courses.firstOrNull { it.subEventType == raw.subEventType && it.name == raw.name }
        val forcedAttrLabel = when (d.targetAttr) {
            Attr.STRENGTH -> "力量"
            Attr.INTEL -> "智力"
            Attr.CHARM -> "魅力"
            else -> null
        }
        val stepFixedAttr = step?.attr?.trim().orEmpty().takeIf { it == "力量" || it == "智力" || it == "魅力" }
        val plannedAttr = when (plannedCourse?.attr) {
            Attr.STRENGTH -> "力量"
            Attr.INTEL -> "智力"
            Attr.CHARM -> "魅力"
            else -> ""
        }
        val configAttr = when (config.targetAttr) {
            Attr.STRENGTH -> "力量"
            Attr.INTEL -> "智力"
            Attr.CHARM -> "魅力"
            else -> ""
        }
        val prefAttr = when {
            forcedAttrLabel != null -> forcedAttrLabel
            stepFixedAttr != null -> stepFixedAttr
            step != null && step.attr == "均衡" -> plannedAttr
            step != null && (step.attr.isBlank() || step.attr == "随机") -> plannedAttr
            plannedAttr.isNotEmpty() -> plannedAttr
            else -> configAttr
        }
        // 非冲榜且明确指定单属性（开职业目标属性、自定义排班固定属性/均衡轮转或常规单属性目标）时严守属性边界，
        // 绝不因同档锁定/不可做而跨属性替补（避免选智力/魅力却跑去学力量）。
        val strictAttr = !config.rankMode && prefAttr.isNotEmpty() && when {
            forcedAttrLabel != null -> true
            stepFixedAttr != null -> true
            step != null && step.attr == "均衡" -> true
            step != null -> false
            else -> true
        }
        val prefName = if (pinnedStage > 0 && pinnedEventId.isEmpty()) "" else step?.itemName?.trim().orEmpty().ifBlank { raw.name }
        val prefDurMin = step?.dur?.takeIf { it > 0 }
            ?: plannedCourse?.durationMin?.takeIf { it > 0 }
            ?: SceneEconomics.durationMinutes(raw.duration)
        val strictDurMin = step?.dur ?: 0
        val ctx = StudyOfferPolicy.Context(
            preferredName = prefName,
            preferredAttr = prefAttr,
            strictAttr = strictAttr,
            preferredDurationMin = prefDurMin,
            strictDurationMin = strictDurMin,
            inRankMode = config.rankMode,
            crossMidnight = d.crossMidnight,
            minDurationSec = d.minDurationSec,
            maxDurationSec = maxDurSec,
            goldAvailable = goldBudget,
        )

        fun selectFrom(pool: List<V2701StudyOffer>): StudyOfferPolicy.Selection {
            // 排班指定学园/年级选「自动」时：优先在该学园该属性的未结课课程里择优（拿结课属性奖励）
            if (pinnedStage > 0 && pinnedEventId.isEmpty()) {
                val unfinished = pool.filter { it.hasCompletionBonusRemaining }
                val unfinishedSel = StudyOfferPolicy.selectBest(unfinished, ctx)
                if (unfinishedSel.offer != null || unfinishedSel.ownerNeedCare) return unfinishedSel
                // 若该属性在本年级仍有未结课课程但均未解锁/预算不足，则等待不退到已结课或跨属性
                val hasLockedUnfinishedSameAttr = unfinished.any { o ->
                    !strictAttr || StudyOfferPolicy.matchesAttr(o, prefAttr)
                }
                if (hasLockedUnfinishedSameAttr) return unfinishedSel
            }
            return StudyOfferPolicy.selectBest(pool, ctx)
        }

        var sel = selectFrom(offers)
        if (sel.offer == null && sel.ownerNeedCare) {
            ensurePreTaskCare(
                taskName = "v2701 新版学习",
                snap = snap,
                estStaminaCost = sel.needStamina,
                estCleanCost = sel.needClean,
                currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                currentClean = view.values?.clean?.toInt() ?: snap.clean,
                forceServerCare = true,
            )
            fetchV2701StudyStageGrade(pinnedStage, pinnedGrade)?.let { refreshed ->
                if (refreshed.offers.isNotEmpty()) {
                    catalog = refreshed
                    offers = refreshed.offers
                    sel = selectFrom(offers)
                }
            }
        }
        // 未钉学院时，最高年级无合适课（例如同属性前置课未完、刚升入新学园一年级缺目标属性课、跨零点需长课或尾盘只剩短窗口）：
        // 依次探测前置年级 / 同阶上一已解锁年级 / 上一学园（最多 2 次额外读包），避免升学后卡「稍作休息」
        val baseCat = catalog
        if (sel.offer == null && pinnedStage == 0 && baseCat != null) {
            val altTargets = LinkedHashSet<Pair<Int, Int>>()
            val prereq = baseCat.offers.firstOrNull {
                it.locked && it.prereq != null && (!strictAttr || StudyOfferPolicy.matchesAttr(it, prefAttr))
            }?.prereq ?: baseCat.offers.firstOrNull { it.locked && it.prereq != null }?.prereq
            if (prereq != null && prereq.stage > 0 && prereq.grade > 0) {
                altTargets += prereq.stage to prereq.grade
            }
            if (baseCat.stage > 0) {
                val curGrade = baseCat.currentGrade?.grade ?: 0
                baseCat.grades
                    .filter { !it.locked && it.grade > 0 && (curGrade <= 0 || it.grade < curGrade) }
                    .maxByOrNull { it.grade }
                    ?.let { altTargets += baseCat.stage to it.grade }
            }
            if (baseCat.stage > 1) {
                altTargets += (baseCat.stage - 1) to 0
            }
            var triedAlt = 0
            for ((altStage, altGrade) in altTargets) {
                if (triedAlt >= 2) break
                triedAlt++
                fetchV2701StudyStageGrade(altStage, altGrade)?.takeIf { it.offers.isNotEmpty() }?.let { altCat ->
                    val altSel = StudyOfferPolicy.selectBest(altCat.offers, ctx)
                    if (altSel.offer != null) {
                        catalog = altCat
                        sel = altSel
                        return@let
                    }
                }
                if (sel.offer != null) break
            }
        }
        val picked = sel.offer ?: return V2701ResolveResult.Blocked(
            reason = sel.reason.ifBlank { "当前无满足条件的 v2701 课程" },
            waitMs = if (maxDurSec in 1L..30 * 60L) (maxDurSec * 1000L).coerceAtMost(5 * 60_000L) else 60_000L,
        )
        val gradeTag = catalog?.let { c ->
            listOf(c.schoolName, c.currentGrade?.name.orEmpty()).filter { it.isNotBlank() }.joinToString(" ")
        }.orEmpty()
        log(
            "📚 v2701 新版选课${if (gradeTag.isNotEmpty()) "[$gradeTag]" else ""}：${sel.reason} → " +
                "选中「${picked.name}」（${picked.durationMin}分/学分${picked.studyCredit}/学费${picked.goldCost}，eventId=${picked.eventId}）",
        )
        return V2701ResolveResult.Selected(picked)
    }

    /**
     * 基于服务端 v2701 目录 `detail.f20`（`isFatigue`）判定整体是否已进入疲劳期：
     * - 当全部可学 v2701 课程都已标 `isFatigue=true` 时，说明连最短课程都已疲劳；
     * - 或全部可打 v2701 委托（含 ≤60 分钟短单）均标 `isFatigue=true` 且本地计时落后于 7h（典型于手动先玩满 8h 再开托管、
     *   首读基线已折损导致 `payTired=false` 的场景）或已触发报酬折损时，同样确认进入疲劳。
     */
    internal fun isServerAllFatigued(
        studyOffers: Collection<V2701StudyOffer>,
        jobs: List<JobInfo>,
        fatigueMin: Int,
        payTiredNow: Boolean = view.payTired,
    ): Boolean {
        val playableStudy = studyOffers.filter { o ->
            o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁" && o.durationSec > 0L
        }
        if (playableStudy.isNotEmpty() && playableStudy.all { it.isFatigue }) return true
        val playableWork = jobs.filter { it.v2701EventId.isNotEmpty() && it.canDo }
        val shortWorkAllFatigued = playableWork.isNotEmpty() &&
            playableWork.all { it.isFatigue } &&
            playableWork.any { it.durationMin in 1..60 }
        if (shortWorkAllFatigued && (fatigueMin < FATIGUE_CAP_MIN - 60 || payTiredNow)) return true
        return false
    }

    /** 当前激活的自定义排班中是否已显式编排了「补修未结课」步骤（用于避免 8 小时疲劳后动作抢跑打断前置步骤）。 */
    private fun activeCustomScheduleHasUnfinishedStep(): Boolean {
        if (!scheduleActive || config.presetMode) return false
        val plan = scheduleLibrary().resolveActivePlan(daily.schedulePlanId())
        return plan.schedule.steps.any { it.enabled && it.kind == StepKind.STUDY_UNFINISHED }
    }

    /** 当前激活的自定义排班是否已显式编写对应疲劳线的例外规则（有规则时礼让排班自身处理，不被全局疲劳后动作抢占）。 */
    private fun activeCustomScheduleHandlesFatigue(isHeavy12h: Boolean): Boolean {
        if (!scheduleActive || config.presetMode) return false
        val plan = scheduleLibrary().resolveActivePlan(daily.schedulePlanId())
        val targetCond = if (isHeavy12h) io.github.juwanhwang.autoqqpet.pet.RuleWhen.HEAVY_TIRED
        else io.github.juwanhwang.autoqqpet.pet.RuleWhen.PAY_TIRED
        return plan.schedule.rules.any { it.cond == targetCond }
    }

    /**
     * 疲劳后动作入口（支持 8h 疲劳线与 12h 重度疲劳线双档接管，优先级仅低于冲榜与手动【纪念册】模式以及基础安全护栏）：
     * - 到达 12h 重度疲劳线（累计学工 ≥ 720 分钟）且配置了 12h 动作时优先走 12h 动作；
     * - 到达 12h 但 12h 设为 `none`（延续）时，若 8h 有配置则继续沿用 8h 动作；
     * - 仅到达 8h 疲劳线（≥ 480 分钟或服务端确认整体疲劳）时走 8h 动作；
     * - 支持 `study_unfinished`（补修未结课）、`collect_cards`（刷纪念册）、`adventure`（去冒险）；
     * - 若未触发、全部清完、金币触底、距 00:00 不足或自定义排班已显式编排同档疲劳规则，返回 null 平滑退回原模式。
     */
    internal fun tryRunFatiguePostAction(snap: Snapshot, minuteOfDayOverride: Int = -1): String? {
        if (!config.hasAnyFatiguePostAction) return null
        val isV27 = view.v2701Enabled || snap.v2701StudyCatalog != null || snap.v2701WorkCatalogs.isNotEmpty()
        val serverFatigued = isServerAllFatigued(
            studyOffers = snap.v2701StudyOffers.values,
            jobs = snap.jobs,
            fatigueMin = snap.fatigueMin,
            payTiredNow = view.payTired || snap.studyWorkTired,
        )
        val (activeAction, isHeavy12h) = StudyOfferPolicy.resolveActiveFatigueAction(
            fatigueAction8h = config.fatigueAction,
            heavyFatigueAction12h = config.heavyFatigueAction,
            fatigueMinutesToday = snap.fatigueMin,
            payTired = view.payTired || snap.studyWorkTired || serverFatigued,
        )
        if (activeAction == RunnerConfig.FATIGUE_ACTION_NONE) return null
        if (activeCustomScheduleHandlesFatigue(isHeavy12h)) return null

        val tierLabel = if (isHeavy12h) "12h重度疲劳" else "8h疲劳"
        when (activeAction) {
            RunnerConfig.FATIGUE_ACTION_ADVENTURE -> {
                if (config.adventureOnly) return null
                return tryRunFatigueAdventure(snap, tierLabel = tierLabel, minuteOfDayOverride = minuteOfDayOverride)
            }
            RunnerConfig.FATIGUE_ACTION_COLLECT_CARDS -> {
                if (!isV27) return null
                return tryRunFatigueCardCollect(snap, minuteOfDayOverride)
            }
            RunnerConfig.FATIGUE_ACTION_STUDY_UNFINISHED -> {
                if (!isV27) return null
                if (activeCustomScheduleHasUnfinishedStep()) return null
                val picked = scanUnfinishedV2701StudyOffer(snap, minuteOfDayOverride) ?: return null

                val moodAdv = pickMoodRecoveryAdventure(snap)
                if (moodAdv != null) {
                    daily.noteDecision(moodAdv.kind.name, moodAdv.cause)
                    view.lastDecision = "${moodAdv.kind} ${moodAdv.detail}".trim()
                    log("🧮 决策[${tierLabel}补修·低心情恢复]: ${moodAdv.kind} ${moodAdv.detail} —— ${moodAdv.reason}")
                    return execute(moodAdv, snap)
                }

                val offer = picked.offer
                val targetAttr = when (StudyOfferPolicy.primaryAttrOf(offer)) {
                    "力量" -> Attr.STRENGTH
                    "智力" -> Attr.INTEL
                    "魅力" -> Attr.CHARM
                    else -> null
                }
                val prog = "${offer.effectiveCompletedLessons}/${offer.effectiveTotalLessons}"
                val loc = picked.locationLabel.ifBlank { "学园${picked.stage}·${picked.grade}年级" }
                val reason = "${tierLabel}补修未结课[$loc]：进度 $prog（差${offer.remainingLessons}节拿结课奖励，${offer.durationMin}分/学费${offer.goldCost}）"
                val d = Decision(
                    kind = Kind.STUDY,
                    detail = offer.name,
                    reason = reason,
                    sub = 0L,
                    cause = "${tierLabel}补修·结课奖励",
                    targetAttr = targetAttr,
                    v2701EventId = offer.eventId,
                    schoolStage = picked.stage,
                    schoolGrade = picked.grade,
                )
                // 这节上完即结课（remainingLessons <= 1）：清掉「仅剩前置未解锁课程」的年级缓存，下轮立刻发现新解锁高年级课
                if (offer.remainingLessons <= 1) {
                    fatigueStudyLockedOnlyGrades.clear()
                    fatigueStudyAllClearUntilMs = 0L
                }
                activeStep = null
                daily.noteDecision(d.kind.name, d.cause)
                view.lastDecision = "${d.kind} ${d.detail}".trim()
                log("🎓 ${tierLabel}动作接管：$reason → 开学「${offer.name}」（eventId=${offer.eventId}）")
                return startMain(d, snap, preResolvedV2701Study = offer.copy(isFatigue = true))
            }
            else -> return null
        }
    }

    /** 疲劳后动作【去冒险】：到达 8h/12h 疲劳线后改刷冒险（不受疲劳打折），遵守每日次数上限与午夜不跨 0 点保护。 */
    private fun tryRunFatigueAdventure(
        snap: Snapshot,
        tierLabel: String,
        minuteOfDayOverride: Int = -1,
    ): String? {
        if (snap.adventureLeft <= 0) return null
        val usable = snap.adventures.filter { it.canDo }
        if (usable.isEmpty()) return null
        val nowMin = if (minuteOfDayOverride >= 0) minuteOfDayOverride else {
            val lt = java.time.LocalTime.now()
            lt.hour * 60 + lt.minute
        }
        val remMin = remainingMinutesToMidnight(nowMin)
        if (remMin <= 0) return null
        val maxSec = remMin * 60L

        val moodAdv = pickMoodRecoveryAdventure(snap)
        if (moodAdv != null) {
            daily.noteDecision(moodAdv.kind.name, moodAdv.cause)
            view.lastDecision = "${moodAdv.kind} ${moodAdv.detail}".trim()
            log("🧮 决策[${tierLabel}·低心情恢复]: ${moodAdv.kind} ${moodAdv.detail} —— ${moodAdv.reason}")
            return execute(moodAdv, snap)
        }

        val prefName = config.autoAdvName.ifBlank { config.adventureOnlyName }
        val fitAll = usable.filter { a ->
            val durSec = if (a.durationSec > 0L) a.durationSec else a.durationMin * 60L
            durSec in 1L..maxSec
        }
        if (fitAll.isEmpty()) return null
        val scoped = adventureNameScope(fitAll, prefName).ifEmpty { fitAll }
        val best = scoped.maxByOrNull { planner.adventureRate(it) } ?: return null
        val durDesc = if (best.durationSec in 1L..299L) "${best.durationSec}秒" else "${best.durationMin}分钟"
        val reason = "${tierLabel}转冒险：选「${best.name}」（$durDesc · rate=${"%.1f".format(planner.adventureRate(best))}）"
        val d = Decision(
            kind = Kind.ADVENTURE,
            detail = best.name,
            reason = reason,
            sub = best.subEventType,
            cause = "${tierLabel}·去冒险",
        )
        activeStep = null
        daily.noteDecision(d.kind.name, d.cause)
        view.lastDecision = "${d.kind} ${d.detail}".trim()
        log("🧭 ${tierLabel}动作接管：$reason")
        return startMain(d, snap)
    }

    internal data class UnfinishedScanOutcome(
        val target: StudyOfferPolicy.ScopedStudyOffer? = null,
        val blockedReason: BlockReason = BlockReason.NONE,
        val detail: String = "",
    )

    /** 排班 `StepKind.STUDY_UNFINISHED` 步骤专用的跨学园补修解析器（懒触发：排班走到该步才扫，前置步零额外发包）。 */
    private fun resolveScheduleUnfinishedStudy(
        st: Step,
        snap: Snapshot,
        stepMaxDurMin: Int,
        minuteOfDayOverride: Int,
    ): SchedulePlanner.UnfinishedResolve {
        val isV27 = view.v2701Enabled || snap.v2701StudyCatalog != null || snap.v2701WorkCatalogs.isNotEmpty()
        if (!isV27) {
            return SchedulePlanner.UnfinishedResolve.Blocked(BlockReason.NOT_DOABLE, "当前账号尚未启用新版学园目录")
        }
        val stepAttr = st.attr.trim().ifBlank { RunnerConfig.FATIGUE_ATTR_AUTO }
        val outcome = scanUnfinishedV2701StudyOfferDetailed(
            snap = snap,
            minuteOfDayOverride = minuteOfDayOverride,
            attrFilterOverride = stepAttr,
            maxDurationMinOverride = stepMaxDurMin,
            enforceMidnightCutoff = config.presetMode,
            logTag = "排班·补修未结课",
        )
        val picked = outcome.target ?: return SchedulePlanner.UnfinishedResolve.Blocked(
            reason = if (outcome.blockedReason == BlockReason.NONE) BlockReason.NOT_DOABLE else outcome.blockedReason,
            detail = outcome.detail,
        )
        val offer = picked.offer
        if (offer.remainingLessons <= 1) {
            fatigueStudyLockedOnlyGrades.clear()
            fatigueStudyAllClearUntilMs = 0L
        }
        val targetAttr = when (StudyOfferPolicy.primaryAttrOf(offer)) {
            "力量" -> Attr.STRENGTH
            "智力" -> Attr.INTEL
            "魅力" -> Attr.CHARM
            else -> null
        }
        val prog = "${offer.effectiveCompletedLessons}/${offer.effectiveTotalLessons}"
        val loc = picked.locationLabel.ifBlank { "学园${picked.stage}·${picked.grade}年级" }
        val reason = "排班补修未结课[$loc]：进度 $prog（差${offer.remainingLessons}节拿结课奖励，${offer.durationMin}分/学费${offer.goldCost}）"
        return SchedulePlanner.UnfinishedResolve.Picked(
            Decision(
                kind = Kind.STUDY,
                detail = offer.name,
                reason = reason,
                sub = 0L,
                cause = "排班·补修未结课",
                targetAttr = targetAttr,
                v2701EventId = offer.eventId,
                schoolStage = picked.stage,
                schoolGrade = picked.grade,
                preResolvedV2701Study = offer,
            ),
        )
    }

    /**
     * 跨学园/跨年级低包耗扫描 v2701 未结课课程：
     * - 优先 1 包复查上次正在清的 `(stage, grade)`（方便 `0/2 → 1/2 → 2/2` 连续拿结课奖励）；
     * - 当日已确认无未结课课程的年级缓存在 `fatigueStudyDoneGrades` 中跳过，避免重复发包；
     * - 含前置未解锁未结课课程的年级仅记入 `fatigueStudyLockedOnlyGrades`，任意课程结课后自动清空重扫；
     * - 复用本轮快照的最高学园目录，跨学园 `grade=0` 返回错学园或空时自动回退 `grade=1`；
     * - 从最高已解锁学园向低学园、高年级向低年级扫描，命中即早停。
     */
    internal fun scanUnfinishedV2701StudyOffer(
        snap: Snapshot,
        minuteOfDayOverride: Int = -1,
        nowMs: Long = System.currentTimeMillis(),
    ): StudyOfferPolicy.ScopedStudyOffer? = scanUnfinishedV2701StudyOfferDetailed(
        snap = snap,
        minuteOfDayOverride = minuteOfDayOverride,
        nowMs = nowMs,
    ).target

    internal fun scanUnfinishedV2701StudyOfferDetailed(
        snap: Snapshot,
        minuteOfDayOverride: Int = -1,
        nowMs: Long = System.currentTimeMillis(),
        attrFilterOverride: String? = null,
        maxDurationMinOverride: Int = Int.MAX_VALUE,
        enforceMidnightCutoff: Boolean = true,
        logTag: String = "疲劳后补修",
    ): UnfinishedScanOutcome {
        val maxDurSec = if (enforceMidnightCutoff) {
            val minuteOfDay = if (minuteOfDayOverride >= 0) minuteOfDayOverride else {
                val lt = java.time.LocalTime.now()
                lt.hour * 60 + lt.minute
            }
            val remainMin = remainingMinutesToMidnight(minuteOfDay)
            if (remainMin <= 0) {
                return UnfinishedScanOutcome(blockedReason = BlockReason.NOT_DOABLE, detail = "距 00:00 剩余时间不足")
            }
            val cappedMin = if (maxDurationMinOverride in 1 until Int.MAX_VALUE) minOf(remainMin, maxDurationMinOverride) else remainMin
            cappedMin * 60L
        } else if (maxDurationMinOverride in 1 until Int.MAX_VALUE) {
            maxDurationMinOverride * 60L
        } else {
            0L
        }

        val attrFilter = (attrFilterOverride ?: config.fatigueStudyAttr).trim().ifBlank { RunnerConfig.FATIGUE_ATTR_AUTO }
        val topKey = "${snap.v2701StudyCatalog?.stage ?: 0}x${snap.v2701StudyCatalog?.currentGrade?.grade ?: 0}"
        val scopeKey = "${currentOwnerKey()}|${java.time.LocalDate.now()}|$attrFilter|$topKey"
        if (fatigueStudyCacheScope != scopeKey) {
            fatigueStudyCacheScope = scopeKey
            fatigueStudyDoneGrades.clear()
            fatigueStudyLockedOnlyGrades.clear()
            fatigueStudyLastTarget = null
            fatigueStudyAllClearUntilMs = 0L
        }
        if (fatigueStudyAllClearUntilMs > nowMs) {
            return UnfinishedScanOutcome(blockedReason = BlockReason.NOT_DOABLE, detail = "当前范围内无未结课课程")
        }

        val goldNow = view.values?.gold?.toInt() ?: snap.gold
        val goldBudget = (goldNow - config.goldReserve).coerceAtLeast(0)
        val ctx = StudyOfferPolicy.UnfinishedBonusContext(
            attrFilter = attrFilter,
            goldAvailable = goldBudget,
            maxDurationSec = maxDurSec,
        )
        val visited = HashSet<Pair<Int, Int>>()
        var sawUnfinishedBlocked = false
        var blockedReason = ""

        fun checkCatalog(cat: V2701StudyCatalog, reqStage: Int, reqGrade: Int): StudyOfferPolicy.ScopedStudyOffer? {
            if (cat.offers.isEmpty()) return null
            val st = if (cat.stage > 0) cat.stage else reqStage
            val gr = cat.currentGrade?.grade?.takeIf { it > 0 } ?: reqGrade
            val key = st to gr
            visited += key

            val scoped = cat.offers.map { o ->
                StudyOfferPolicy.ScopedStudyOffer(
                    stage = st,
                    grade = gr,
                    schoolName = cat.schoolName,
                    gradeName = cat.currentGrade?.name.orEmpty(),
                    offer = o,
                )
            }
            var hasUnlockedUnfinished = false
            var hasLockedUnfinished = false
            for (sc in scoped) {
                val o = sc.offer
                if (o.eventId.isBlank() || !o.hasCompletionBonusRemaining) continue
                val attrOk = attrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true) ||
                    StudyOfferPolicy.matchesAttr(o, attrFilter)
                if (!attrOk) continue
                if (!o.locked && o.buttonText != "未解锁") {
                    hasUnlockedUnfinished = true
                } else {
                    hasLockedUnfinished = true
                }
            }
            if (!hasUnlockedUnfinished) {
                if (st > 0 && gr > 0) {
                    if (hasLockedUnfinished) {
                        fatigueStudyLockedOnlyGrades += key
                    } else {
                        fatigueStudyDoneGrades += key
                        fatigueStudyLockedOnlyGrades -= key
                    }
                }
                return null
            }

            var sel = StudyOfferPolicy.selectUnfinishedBonus(scoped, ctx)
            if (sel.target == null && sel.ownerNeedCare) {
                ensurePreTaskCare(
                    taskName = "${logTag}课程",
                    snap = snap,
                    estStaminaCost = sel.needStamina,
                    estCleanCost = sel.needClean,
                    currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                    currentClean = view.values?.clean?.toInt() ?: snap.clean,
                    forceServerCare = true,
                )
                val reread = PetResult.read {
                    service.outdoorV2701.studyCatalog(stage = st, grade = gr, forceHighest = false)
                }.getOrNull()
                if (reread != null && reread.offers.isNotEmpty()) {
                    val rereadScoped = reread.offers.map { o ->
                        StudyOfferPolicy.ScopedStudyOffer(
                            stage = st,
                            grade = gr,
                            schoolName = reread.schoolName,
                            gradeName = reread.currentGrade?.name.orEmpty(),
                            offer = o,
                        )
                    }
                    sel = StudyOfferPolicy.selectUnfinishedBonus(rereadScoped, ctx)
                }
            }
            if (sel.target != null) {
                fatigueStudyLastTarget = key
                return sel.target
            }
            sawUnfinishedBlocked = true
            if (blockedReason.isEmpty()) blockedReason = sel.reason
            return null
        }

        // 1) 优先 1 包续学上次正在补修的年级（0/2 → 1/2 → 2/2 连贯清完拿结课奖励）
        val last = fatigueStudyLastTarget
        if (last != null && last !in fatigueStudyDoneGrades && last !in fatigueStudyLockedOnlyGrades &&
            last.first > 0 && last.second > 0
        ) {
            PetResult.read {
                service.outdoorV2701.studyCatalog(stage = last.first, grade = last.second, forceHighest = false)
            }.getOrNull()?.let { cat ->
                checkCatalog(cat, last.first, last.second)?.let { return UnfinishedScanOutcome(target = it) }
            }
        }

        // 2) 从最高学园逐级向低学园、高年级向低年级扫描已解锁年级，命中即早停
        val top = snap.v2701StudyCatalog?.takeIf { it.offers.isNotEmpty() && it.stage > 0 }
            ?: PetResult.read { service.outdoorV2701.studyCatalog(forceHighest = true) }.getOrNull()
            ?: return UnfinishedScanOutcome(blockedReason = BlockReason.NOT_DOABLE, detail = "未读到学园课程目录")
        val maxStage = top.stage.takeIf { it > 0 } ?: 1
        for (stage in maxStage downTo 1) {
            val stageRoot = if (stage == top.stage) {
                top
            } else {
                val firstTry = PetResult.read {
                    service.outdoorV2701.studyCatalog(stage = stage, grade = 0, forceHighest = false)
                }.getOrNull()
                if (firstTry != null && firstTry.offers.isNotEmpty() && (firstTry.stage == stage || firstTry.stage <= 0)) {
                    firstTry
                } else {
                    // 兜底：部分服务端省略 f12 时不切学园，显式带 grade=1 切入目标学园（4 个学园均含 1 年级）
                    PetResult.read {
                        service.outdoorV2701.studyCatalog(stage = stage, grade = 1, forceHighest = false)
                    }.getOrNull()?.takeIf { it.offers.isNotEmpty() && (it.stage == stage || it.stage <= 0) }
                        ?: continue
                }
            }
            val rootGrade = stageRoot.currentGrade?.grade ?: 0
            val rootKey = stage to rootGrade
            if (rootKey !in visited && rootKey !in fatigueStudyDoneGrades && rootKey !in fatigueStudyLockedOnlyGrades) {
                checkCatalog(stageRoot, stage, rootGrade)?.let { return UnfinishedScanOutcome(target = it) }
            }
            val unlockedGrades = stageRoot.grades
                .filter { !it.locked && it.grade > 0 }
                .map { it.grade }
                .distinct()
                .sortedDescending()
                .ifEmpty { if (rootGrade > 1) ((rootGrade - 1) downTo 1).toList() else emptyList() }
            for (g in unlockedGrades) {
                val gKey = stage to g
                if (gKey in visited || gKey in fatigueStudyDoneGrades || gKey in fatigueStudyLockedOnlyGrades) continue
                val gCat = PetResult.read {
                    service.outdoorV2701.studyCatalog(stage = stage, grade = g, forceHighest = false)
                }.getOrNull() ?: continue
                if (gCat.stage > 0 && gCat.stage != stage) continue
                checkCatalog(gCat, stage, g)?.let { return UnfinishedScanOutcome(target = it) }
            }
        }

        val attrDesc = if (attrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true)) "全属性" else attrFilter
        if (!sawUnfinishedBlocked) {
            fatigueStudyAllClearUntilMs = nowMs + 30 * 60_000L
            log("🎓 $logTag：当前所有已解锁学园均无未结课的${attrDesc}课程，30 分钟内不再重复扫描")
            return UnfinishedScanOutcome(blockedReason = BlockReason.NOT_DOABLE, detail = "所有已解锁学园均无未结课的${attrDesc}课程")
        }
        if (blockedReason.isNotEmpty()) {
            log("🎓 $logTag 暂受阻：$blockedReason")
        }
        val block = if (blockedReason.contains("金币")) BlockReason.NO_MONEY else BlockReason.NOT_DOABLE
        return UnfinishedScanOutcome(blockedReason = block, detail = blockedReason)
    }

    // ———————————————— 纪念册收集模式（打工职业纪念卡 / 学习成长纪念册 / 双轨全部） & 疲劳后刷纪念册 ————————————————

    private data class CardCareerMeta(
        val careerType: Long,
        val majorName: String,
        val treeColumnName: String = "",
        val tierName: String = "",
        val careerLevel: Int = 0,
        val extraTierNames: Set<String> = emptySet(),
    )

    private sealed interface StudyCardStepOutcome {
        data class Started(val state: String) : StudyCardStepOutcome
        data class AllComplete(
            val stage: Int,
            val grade: Int = 0,
            val schoolName: String,
            val gradeName: String,
            val catalog: V2701StudyCatalog?,
            val reason: String,
        ) : StudyCardStepOutcome
        data class Blocked(
            val stage: Int,
            val grade: Int = 0,
            val schoolName: String,
            val gradeName: String,
            val catalog: V2701StudyCatalog?,
            val reason: String,
            val goldShortage: Boolean = false,
        ) : StudyCardStepOutcome
    }

    /**
     * 拉取或复用 `0x9fbf_0(tab=2)` 职业成长图鉴总览（10 分钟内复用内存缓存；结算掉卡或强刷时立即失效重拉）。
     */
    private fun loadCardAlbums(force: Boolean = false, nowMs: Long = System.currentTimeMillis()): V2701AlbumList? {
        val cached = view.cardAlbumList
        if (!force && cached != null && view.cardAlbumListAt > 0L && (nowMs - view.cardAlbumListAt) in 0L until 10 * 60_000L) {
            return cached
        }
        val fetched = PetResult.read { service.outdoorV2701.collectionList(V2701Proto.COLLECTION_TAB_JOB) }.getOrNull()
        if (fetched != null) {
            view.v2701Enabled = true
            view.cardAlbumList = fetched
            view.cardAlbumListAt = nowMs
            return fetched
        }
        return cached
    }

    /**
     * 拉取或复用 `0x9fbf_0(tab=1)` 学习成长纪念册总览（10 分钟内复用内存缓存；学习结算、获证或强刷时立即失效重拉）。
     */
    private fun loadStudyAlbums(force: Boolean = false, nowMs: Long = System.currentTimeMillis()): V2701AlbumList? {
        val cached = view.studyAlbumList
        if (!force && cached != null && view.studyAlbumListAt > 0L && (nowMs - view.studyAlbumListAt) in 0L until 10 * 60_000L) {
            return cached
        }
        val fetched = PetResult.read { service.outdoorV2701.collectionList(V2701Proto.COLLECTION_TAB_STUDY) }.getOrNull()
        if (fetched != null) {
            view.v2701Enabled = true
            view.studyAlbumList = fetched
            view.studyAlbumListAt = nowMs
            return fetched
        }
        return cached
    }

    /**
     * 按需拉取 `0x9fc0_0` 单册精确单卡明细（10 分钟内且总览收集数未变时直接复用缓存；`collectedCount == 0` 跳过零发包）。
     * 优先拉取 [priorityAlbumIds] 对应的当前/目标职业线各阶，单轮最多拉取 32 册以控制包量。
     */
    private fun loadCardAlbumDetails(
        albumList: V2701AlbumList?,
        priorityAlbumIds: Collection<String> = emptyList(),
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Map<String, V2701AlbumDetail> {
        if (albumList == null || albumList.albums.isEmpty()) return emptyMap()
        val prioritySet = priorityAlbumIds.filter { it.isNotBlank() }.toSet()
        val candidates = albumList.albums
            .filter { it.albumId.isNotBlank() && it.collectedCount > 0 }
            .sortedBy { if (it.albumId in prioritySet) 0 else 1 }
        val result = LinkedHashMap<String, V2701AlbumDetail>()
        var fetched = 0
        for (alb in candidates) {
            val cached = view.cardAlbumDetails[alb.albumId]
            val fresh = !force && cached != null &&
                (nowMs - cached.atMs) in 0L until 10 * 60_000L &&
                cached.summaryCollected == alb.collectedCount
            if (fresh) {
                result[alb.albumId] = cached.detail
                continue
            }
            if (fetched < 32) {
                fetched++
                val detail = PetResult.read { service.outdoorV2701.collectionDetail(alb.albumId) }.getOrNull()
                if (detail != null) {
                    view.cardAlbumDetails[alb.albumId] = RunnerView.CachedAlbumDetail(detail, nowMs, alb.collectedCount)
                    result[alb.albumId] = detail
                    continue
                }
            }
            if (cached != null) {
                result[alb.albumId] = cached.detail
            }
        }
        return result
    }

    /**
     * 按需拉取 `0x9fc0_0` 学习纪念册单册精确三档卡明细（纪念/珍藏/鎏金，10 分钟内且总览点亮数未变时复用缓存；`collectedCount == 0` 跳过零发包）。
     * 优先拉取 [priorityAlbumIds] 对应的当前目标学园/年级分册，单轮最多拉取 32 册（覆盖全部 4 所学园 31 个年级）。
     */
    private fun loadStudyAlbumDetails(
        albumList: V2701AlbumList?,
        priorityAlbumIds: Collection<String> = emptyList(),
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): MutableMap<String, V2701AlbumDetail> {
        if (albumList == null || albumList.albums.isEmpty()) return LinkedHashMap()
        val priorityOrder = LinkedHashMap<String, Int>()
        priorityAlbumIds.filter { it.isNotBlank() }.forEachIndexed { idx, id ->
            priorityOrder.putIfAbsent(id, idx)
        }
        val candidates = albumList.albums
            .filter { it.albumId.isNotBlank() && it.collectedCount > 0 }
            .sortedBy { priorityOrder[it.albumId] ?: Int.MAX_VALUE }
        val result = LinkedHashMap<String, V2701AlbumDetail>()
        var fetched = 0
        for (alb in candidates) {
            val cached = view.studyAlbumDetails[alb.albumId]
            val fresh = !force && cached != null &&
                (nowMs - cached.atMs) in 0L until 10 * 60_000L &&
                cached.summaryCollected == alb.collectedCount
            if (fresh) {
                result[alb.albumId] = cached.detail
                continue
            }
            if (fetched < 32) {
                fetched++
                val detail = PetResult.read { service.outdoorV2701.collectionDetail(alb.albumId) }.getOrNull()
                if (detail != null) {
                    view.studyAlbumDetails[alb.albumId] = RunnerView.CachedAlbumDetail(detail, nowMs, alb.collectedCount)
                    result[alb.albumId] = detail
                    continue
                }
            }
            if (cached != null) {
                result[alb.albumId] = cached.detail
            }
        }
        return result
    }

    /** 按目标学园/年级排好优先拉取 `0x9fc0_0` 的学习单册 ID（目标年级最先，其次目标学园其余年级）。 */
    private fun priorityStudyAlbumIds(albumList: V2701AlbumList?, stage: Int, grade: Int): List<String> {
        if (albumList == null || stage <= 0) return emptyList()
        val exactMatch = ArrayList<String>()
        val sameStage = ArrayList<String>()
        fun collect(albums: List<V2701AlbumSummary>) {
            albums.forEachIndexed { idx, alb ->
                if (alb.albumId.isBlank()) return@forEachIndexed
                val g = V2701AlbumSummary.parseStudyGrade(alb.name, alb.albumId, fallbackIndex = idx + 1)
                if (grade > 0 && g == grade) exactMatch += alb.albumId else sameStage += alb.albumId
            }
        }
        if (albumList.sections.isNotEmpty()) {
            albumList.sections.forEachIndexed { idx, sec ->
                if (sec.resolveSchoolStage(fallbackIndex = idx + 1) == stage) collect(sec.albums)
            }
        } else {
            val grouped = albumList.albums.filter {
                io.github.juwanhwang.autoqqpet.pet.V2701AlbumSection.resolveSchoolStage(it.sectionName, it.sectionId) == stage
            }
            collect(grouped)
        }
        return exactMatch + sameStage
    }

    /** 在 `0x9fbf_0(tab=1)` 中定位 `(stage, grade)` 对应的年级分册总览。 */
    private fun resolveStudyGradeAlbum(albumList: V2701AlbumList?, stage: Int, grade: Int): V2701AlbumSummary? {
        if (albumList == null || stage <= 0 || grade <= 0) return null
        if (albumList.sections.isNotEmpty()) {
            val sec = albumList.sections.withIndex().firstOrNull { (idx, s) ->
                s.resolveSchoolStage(fallbackIndex = idx + 1) == stage
            }?.value ?: return null
            return sec.albums.withIndex().firstOrNull { (idx, alb) ->
                V2701AlbumSummary.parseStudyGrade(alb.name, alb.albumId, fallbackIndex = idx + 1) == grade
            }?.value
        }
        val list = albumList.albums.filter {
            io.github.juwanhwang.autoqqpet.pet.V2701AlbumSection.resolveSchoolStage(it.sectionName, it.sectionId) == stage
        }
        return list.withIndex().firstOrNull { (idx, alb) ->
            V2701AlbumSummary.parseStudyGrade(alb.name, alb.albumId, fallbackIndex = idx + 1) == grade
        }?.value
    }

    /** 记录某职业观测到的图鉴 ID：同职业线优先保留更高阶数，避免高阶板面混出低阶委托时倒退覆盖。 */
    private fun noteCardAlbumId(ct: Long, albumId: String) {
        val id = albumId.trim()
        if (ct <= 0L || id.isEmpty()) return
        val existing = view.cardAlbumIds[ct].orEmpty()
        if (existing.isNotEmpty() && existing != id) {
            val curPrefix = V2701AlbumSummary.parseAlbumPrefix(existing)
            val newPrefix = V2701AlbumSummary.parseAlbumPrefix(id)
            val curTier = V2701AlbumSummary.parseTierLevel(existing)
            val newTier = V2701AlbumSummary.parseTierLevel(id)
            if (curPrefix.isNotEmpty() && curPrefix == newPrefix && curTier > newTier) return
        }
        view.cardAlbumIds[ct] = id
    }

    /** 汇总当前账号所有已解锁职业大类元信息（保留职业树列标题、最高已解锁阶数与各阶别名，避免用子阶名覆盖大类职业名）。 */
    private fun resolveCardCareers(
        snap: Snapshot?,
        albumList: V2701AlbumList?,
        fetchIfSparse: Boolean,
    ): LinkedHashMap<Long, CardCareerMeta> {
        class Builder(val ct: Long) {
            var treeColName: String = ""
            var tierName: String = ""
            var careerLevel: Int = 0
            val extraNames = LinkedHashSet<String>()
        }

        val builders = LinkedHashMap<Long, Builder>()
        fun get(ct: Long): Builder = builders.getOrPut(ct) { Builder(ct) }

        snap?.jobs?.forEach { j ->
            if (j.careerType > 0L) get(j.careerType)
        }
        catalogReader.cachedTiers(currentOwnerKey()).forEach { t ->
            if (t.careerType > 0L) {
                val b = get(t.careerType)
                if (t.careerName.isNotBlank()) {
                    b.extraNames += t.careerName
                    if (b.tierName.isBlank()) b.tierName = t.careerName
                }
            }
        }
        view.jobTree?.columns?.forEach { col ->
            val owned = col.nodes.filter { it.isOwned && it.careerType > 0 }
            if (owned.isEmpty()) return@forEach
            val b = get(col.careerType.toLong())
            if (col.careerName.isNotBlank()) b.treeColName = col.careerName
            val top = owned.maxByOrNull { it.level }
            if (top != null) {
                b.careerLevel = maxOf(b.careerLevel, top.level)
                if (top.name.isNotBlank()) b.tierName = top.name
            }
            owned.forEach { n ->
                if (n.name.isNotBlank()) b.extraNames += n.name
                if (n.careerName.isNotBlank() && b.treeColName.isBlank()) b.treeColName = n.careerName
            }
        }
        snap?.v2701WorkCatalogs?.forEach { (ct, cat) ->
            if (ct > 0L) {
                val b = get(ct)
                if (cat.albumId.isNotEmpty()) noteCardAlbumId(ct, cat.albumId)
                if (cat.careerLevel > 0) b.careerLevel = maxOf(b.careerLevel, cat.careerLevel)
                if (cat.careerName.isNotBlank()) {
                    b.extraNames += cat.careerName
                    b.tierName = cat.careerName
                }
            }
        }
        if (fetchIfSparse && (builders.isEmpty() || (config.cardCareer == 0L && builders.size <= 1))) {
            PetResult.read { service.story.careers() }.getOrNull()?.forEach { c ->
                if (c.careerType > 0L) {
                    val b = get(c.careerType)
                    if (c.name.isNotBlank()) {
                        b.extraNames += c.name
                        if (b.tierName.isBlank()) b.tierName = c.name
                    }
                }
            }
        }
        if (config.cardCareer > 0L) {
            get(config.cardCareer)
        }

        val out = LinkedHashMap<Long, CardCareerMeta>()
        for ((ct, b) in builders) {
            val knownAlb = view.cardAlbumIds[ct]?.let { albumList?.findById(it) }
                ?: b.extraNames.firstNotNullOfOrNull { albumList?.findByName(it) }
            // 仅采用职业树/目录的权威 careerLevel，绝不用模糊名匹配到的子册 tierLevel（例如「侦探」误命中「见习侦探(100)」）截断高阶职业！
            val sectionName = knownAlb?.sectionName.orEmpty()
            val majorName = CardCollectPolicy.resolveMajorCareerName(
                careerType = ct,
                sectionName = sectionName,
                treeColumnName = b.treeColName,
                tierName = b.tierName,
                careerLevel = b.careerLevel,
            )
            out[ct] = CardCareerMeta(
                careerType = ct,
                majorName = majorName,
                treeColumnName = b.treeColName,
                tierName = b.tierName,
                careerLevel = b.careerLevel,
                extraTierNames = b.extraNames,
            )
        }
        return out
    }

    private fun aggregateCareer(
        albumList: V2701AlbumList?,
        meta: CardCareerMeta?,
        careerType: Long,
        catalog: V2701WorkCatalog?,
        albumDetails: Map<String, V2701AlbumDetail>,
    ): CardCollectPolicy.AggregatedCardProgress {
        val majorName = meta?.majorName?.ifBlank { null } ?: CareerNode.majorCareerName(careerType.toInt())
        val level = maxOf(meta?.careerLevel ?: 0, catalog?.careerLevel ?: 0)
        return CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = careerType,
            majorCareerName = majorName,
            careerLevel = level,
            catalog = catalog,
            knownAlbumIds = view.cardAlbumIds,
            albumDetails = albumDetails,
            extraTierNames = meta?.extraTierNames.orEmpty(),
        )
    }

    private fun buildCardProgressSnapshot(
        nowMs: Long,
        phase: String,
        reason: String,
        activeCareerType: Long,
        activeCareerName: String,
        activeCatalog: V2701WorkCatalog?,
        albumList: V2701AlbumList?,
        careers: Map<Long, CardCareerMeta>,
        albumDetails: Map<String, V2701AlbumDetail> = emptyMap(),
        observedCatalogs: Map<Long, V2701WorkCatalog> = emptyMap(),
        studyAlbumList: V2701AlbumList? = view.studyAlbumList,
        studyAlbumDetails: Map<String, V2701AlbumDetail> = view.studyAlbumDetails.mapValues { it.value.detail },
        activeSchoolStage: Int = 0,
        activeSchoolGrade: Int = 0,
        activeSchoolName: String = "",
        activeGradeName: String = "",
        activeStudyCatalog: V2701StudyCatalog? = null,
    ): CardCollectPolicy.CardProgressSnapshot {
        val activeMeta = careers[activeCareerType]
        val activeAgg = if (activeCareerType > 0L) {
            aggregateCareer(albumList, activeMeta, activeCareerType, activeCatalog, albumDetails)
        } else {
            CardCollectPolicy.AggregatedCardProgress(-1, -1)
        }
        val resolvedActiveName = if (activeCareerType > 0L) {
            CardCollectPolicy.resolveMajorCareerName(
                careerType = activeCareerType,
                sectionName = activeAgg.sectionName,
                treeColumnName = activeMeta?.treeColumnName.orEmpty(),
                tierName = activeCatalog?.careerName?.ifBlank { activeMeta?.tierName.orEmpty() } ?: activeMeta?.tierName.orEmpty(),
                careerLevel = maxOf(activeMeta?.careerLevel ?: 0, activeCatalog?.careerLevel ?: 0),
            )
        } else {
            activeCareerName
        }

        val careerRows = careers.entries.map { (ct, meta) ->
            val cat = observedCatalogs[ct] ?: if (ct == activeCareerType) activeCatalog else null
            val agg = aggregateCareer(albumList, meta, ct, cat, albumDetails)
            val rowName = CardCollectPolicy.resolveMajorCareerName(
                careerType = ct,
                sectionName = agg.sectionName,
                treeColumnName = meta.treeColumnName,
                tierName = cat?.careerName?.ifBlank { meta.tierName } ?: meta.tierName,
                careerLevel = maxOf(meta.careerLevel, cat?.careerLevel ?: 0),
            )
            CardCollectPolicy.CareerCardProgress(
                careerType = ct,
                careerName = rowName,
                albumId = agg.primaryAlbumId.ifBlank { cat?.albumId.orEmpty() }.ifBlank { view.cardAlbumIds[ct].orEmpty() },
                albumName = "",
                collected = agg.collected,
                total = agg.total,
                offerUncollected = cat?.uncollectedOfferCount ?: -1,
                offerTotal = cat?.offers?.size ?: 0,
            )
        }
        val offersBrief = activeCatalog?.offers?.map { o ->
            CardCollectPolicy.OfferCardBrief(
                name = o.name,
                durationMin = o.durationMin,
                collected = o.collect.collectedCount,
                maxCount = o.collect.maxCount,
                isCollected = o.cardCollected,
            )
        }.orEmpty()
        val allAgg = CardCollectPolicy.aggregateAllCareers(albumList, albumDetails)

        val studySchools = CardCollectPolicy.aggregateStudySchools(
            albumList = studyAlbumList,
            albumDetails = studyAlbumDetails,
        )
        val studyAll = CardCollectPolicy.aggregateStudyAll(studySchools)
        val effectiveTargetGrade = if (config.cardSchoolStage > 0) config.cardSchoolGrade.coerceAtLeast(0) else 0
        val resolvedSchoolStage = activeSchoolStage.takeIf { it > 0 }
            ?: activeStudyCatalog?.stage?.takeIf { it > 0 }
            ?: config.cardSchoolStage
        val resolvedSchoolGrade = activeSchoolGrade.takeIf { it > 0 }
            ?: activeStudyCatalog?.currentGrade?.grade?.takeIf { it > 0 }
            ?: if (resolvedSchoolStage == config.cardSchoolStage) effectiveTargetGrade else 0
        val focusSchoolRow = if (resolvedSchoolStage > 0) {
            studySchools.firstOrNull { it.stage == resolvedSchoolStage }
        } else null
        val focusGradeRow = focusSchoolRow?.gradeProgress(resolvedSchoolGrade)
        val resolvedSchoolName = activeSchoolName.ifBlank {
            activeStudyCatalog?.schoolName?.ifBlank { focusSchoolRow?.displayTitle.orEmpty() }.orEmpty()
        }.ifBlank {
            if (resolvedSchoolStage > 0) JobCatalog.V2701Schools.nameOf(resolvedSchoolStage) else ""
        }
        val resolvedGradeName = activeGradeName.ifBlank {
            activeStudyCatalog?.currentGrade?.name?.ifBlank { focusGradeRow?.displayTitle.orEmpty() }.orEmpty()
        }.ifBlank {
            if (resolvedSchoolGrade > 0) JobCatalog.V2701Schools.chineseGradeName(resolvedSchoolGrade) else ""
        }
        val activeGradeDetail = focusGradeRow?.albumId?.takeIf { it.isNotBlank() }?.let { studyAlbumDetails[it] }
        val studyOffersBrief = activeStudyCatalog?.offers
            ?.filter { it.eventId.isNotBlank() }
            ?.map { o ->
                val group = activeGradeDetail?.findCourseGroup(o.name, o.eventId)
                val col: Int
                val maxC: Int
                val done: Boolean
                if (group != null && group.totalCardCount > 0) {
                    col = group.collectedCardCount
                    maxC = group.totalCardCount
                    done = group.isAllCollected
                } else if (activeGradeDetail == null) {
                    maxC = V2701AlbumSummary.DEFAULT_STUDY_CARDS_PER_GROUP
                    col = if (o.effectiveIsCompleted) 1 else 0
                    done = false
                } else {
                    col = o.effectiveCompletedLessons
                    maxC = o.effectiveTotalLessons
                    done = o.effectiveIsCompleted
                }
                Triple(o, CardCollectPolicy.OfferCardBrief(o.name, o.durationMin, col, maxC, done), done)
            }
            ?.sortedWith(
                compareBy<Triple<V2701StudyOffer, CardCollectPolicy.OfferCardBrief, Boolean>> { it.third }
                    .thenBy { it.first.locked || it.first.buttonText == "未解锁" }
                    .thenBy { it.second.collected }
                    .thenBy { it.first.durationSec.takeIf { d -> d > 0L } ?: Long.MAX_VALUE },
            )
            ?.map { it.second }
            .orEmpty()

        val studyScopeCollected = if (config.cardSchoolStage > 0 && effectiveTargetGrade > 0 && focusGradeRow != null) {
            focusGradeRow.collected
        } else {
            focusSchoolRow?.collected ?: -1
        }
        val studyScopeTotal = if (config.cardSchoolStage > 0 && effectiveTargetGrade > 0 && focusGradeRow != null) {
            focusGradeRow.total
        } else {
            focusSchoolRow?.total ?: -1
        }

        return CardCollectPolicy.CardProgressSnapshot(
            at = nowMs,
            targetCareerType = config.cardCareer,
            activeCareerType = activeCareerType,
            activeCareerName = resolvedActiveName,
            activeAlbumName = "",
            phase = phase,
            reason = reason,
            albumCollected = activeAgg.collected,
            albumTotal = activeAgg.total,
            totalCollected = allAgg.collected,
            totalCards = allAgg.total,
            todayDrops = daily.count(DailyStore.COUNT_CARD_DROP),
            lastDropText = view.lastCardDropText.ifBlank { daily.lastCardDropText() },
            offers = offersBrief,
            careers = careerRows,
            totalGroups = allAgg.totalGroups,
            track = CardCollectPolicy.Track.of(config.cardTrack).key,
            targetSchoolStage = config.cardSchoolStage,
            targetSchoolGrade = effectiveTargetGrade,
            activeSchoolStage = resolvedSchoolStage,
            activeSchoolGrade = resolvedSchoolGrade,
            activeSchoolName = resolvedSchoolName,
            activeGradeName = resolvedGradeName,
            studyAlbumCollected = studyScopeCollected,
            studyAlbumTotal = studyScopeTotal,
            studyTotalCollected = studyAll.collected,
            studyTotalCards = studyAll.total,
            studyDiplomasCollected = studyAll.diplomasCollected,
            studyDiplomasTotal = studyAll.diplomasTotal,
            studyOffers = studyOffersBrief,
            studySchools = studySchools,
        )
    }

    /** 只读拉取目标学园的 `0x9fc1_0` 目录（`grade > 0` 时严格核对目标年级且绝不静默回退到 1 年级）。 */
    private fun fetchStudyCatalogForStage(
        stage: Int,
        grade: Int = 0,
        allowGrade1Fallback: Boolean = grade <= 0,
    ): V2701StudyCatalog? {
        if (stage <= 0) {
            return PetResult.read { service.outdoorV2701.studyCatalog(forceHighest = true) }.getOrNull()
        }
        val first = PetResult.read {
            service.outdoorV2701.studyCatalog(stage = stage, grade = grade, forceHighest = false)
        }.getOrNull()
        if (first != null && first.offers.isNotEmpty() && (first.stage == stage || first.stage <= 0)) {
            if (grade <= 0 || first.currentGrade == null || first.currentGrade.grade <= 0 || first.currentGrade.grade == grade) {
                return first
            }
            return null
        }
        if (allowGrade1Fallback && grade != 1) {
            return PetResult.read {
                service.outdoorV2701.studyCatalog(stage = stage, grade = 1, forceHighest = false)
            }.getOrNull()?.takeIf { it.offers.isNotEmpty() && (it.stage == stage || it.stage <= 0) }
        }
        return null
    }

    /** 只读刷新纪念册进度预览（零写包，支持打工职业 / 学习学园与指定年级 / 双轨全部切换）。 */
    internal fun refreshCardPreviewNow(forceFetch: Boolean = false): Boolean {
        ensureCardStickyOwner()
        val nowMs = System.currentTimeMillis()
        val track = CardCollectPolicy.Track.of(config.cardTrack)
        val studyAlbumList = if (track.includesStudy) loadStudyAlbums(force = forceFetch, nowMs = nowMs) else view.studyAlbumList
        val workAlbumList = if (track.includesWork) loadCardAlbums(force = forceFetch, nowMs = nowMs) else view.cardAlbumList
        val targetGrade = if (config.cardSchoolStage > 0) config.cardSchoolGrade.coerceAtLeast(0) else 0

        // —— 1) 学习纪念册预览（仅在 track 含学习时拉单册 0x9fc0_0 精确三档卡明细与 1 包目录） ——
        var studyAlbumDetails: Map<String, V2701AlbumDetail> = view.studyAlbumDetails.mapValues { it.value.detail }
        var focusStudyCat: V2701StudyCatalog? = null
        var focusSchoolStage = config.cardSchoolStage
        var focusSchoolGrade = targetGrade
        var focusSchoolName = if (focusSchoolStage > 0) JobCatalog.V2701Schools.nameOf(focusSchoolStage) else ""
        var focusGradeName = if (focusSchoolGrade > 0) JobCatalog.V2701Schools.chineseGradeName(focusSchoolGrade) else ""
        var studyDone = false
        var studyLockedBlocked = false
        var studyCardMissingCount = 0
        val studyAttrFilter = config.cardStudyAttr.trim().ifBlank { RunnerConfig.FATIGUE_ATTR_AUTO }
        if (track.includesStudy) {
            val priorityStudyIds = priorityStudyAlbumIds(
                albumList = studyAlbumList,
                stage = config.cardSchoolStage.takeIf { it > 0 } ?: (cardLastStudyTarget?.first ?: 0),
                grade = targetGrade.takeIf { it > 0 } ?: (cardLastStudyTarget?.second ?: 0),
            )
            studyAlbumDetails = loadStudyAlbumDetails(
                albumList = studyAlbumList,
                priorityAlbumIds = priorityStudyIds,
                force = forceFetch,
                nowMs = nowMs,
            )
            val schools = CardCollectPolicy.aggregateStudySchools(studyAlbumList, studyAlbumDetails)
            val rawStudyCat = when {
                config.cardSchoolStage > 0 && targetGrade > 0 ->
                    fetchStudyCatalogForStage(config.cardSchoolStage, grade = targetGrade, allowGrade1Fallback = false)
                config.cardSchoolStage > 0 ->
                    fetchStudyCatalogForStage(config.cardSchoolStage, grade = 0, allowGrade1Fallback = true)
                cardLastStudyTarget != null -> {
                    val (st, gr) = cardLastStudyTarget!!
                    fetchStudyCatalogForStage(st, gr, allowGrade1Fallback = false) ?: fetchStudyCatalogForStage(0)
                }
                else -> fetchStudyCatalogForStage(0)
            }
            val gradeLockedInCat = targetGrade > 0 && rawStudyCat != null && (
                rawStudyCat.currentGrade?.let { it.locked || (it.grade > 0 && it.grade != targetGrade) } == true ||
                    rawStudyCat.grades.firstOrNull { it.grade == targetGrade }?.locked == true
                )
            val schoolRowForTarget = if (config.cardSchoolStage > 0) schools.firstOrNull { it.stage == config.cardSchoolStage } else null
            val gradeRowForTarget = schoolRowForTarget?.gradeProgress(targetGrade)
            if (config.cardSchoolStage > 0 && rawStudyCat != null && rawStudyCat.stage > 0 && rawStudyCat.stage != config.cardSchoolStage) {
                // 指定了尚未解锁的学园，服务端回退返回了其他学园：绝不张冠李戴，直接标暂缓提示尚未解锁
                studyLockedBlocked = true
                focusStudyCat = null
            } else if (gradeLockedInCat) {
                studyLockedBlocked = true
                focusStudyCat = null
            } else if (config.cardSchoolStage > 0 && targetGrade > 0 && rawStudyCat == null &&
                gradeRowForTarget?.unlocked != true
            ) {
                studyLockedBlocked = true
                focusStudyCat = null
            } else if (config.cardSchoolStage > 0 && targetGrade == 0 && rawStudyCat == null && schools.isNotEmpty() &&
                schoolRowForTarget?.let { it.unlocked || it.collected > 0 } != true
            ) {
                studyLockedBlocked = true
                focusStudyCat = null
            } else {
                focusStudyCat = rawStudyCat
            }
            if (focusStudyCat != null) {
                view.v2701Enabled = true
                if (focusStudyCat.stage > 0) focusSchoolStage = focusStudyCat.stage
                if (focusStudyCat.schoolName.isNotBlank()) focusSchoolName = focusStudyCat.schoolName
                focusStudyCat.currentGrade?.grade?.takeIf { it > 0 }?.let { focusSchoolGrade = it }
                focusGradeName = focusStudyCat.currentGrade?.name?.ifBlank {
                    if (focusSchoolGrade > 0) JobCatalog.V2701Schools.chineseGradeName(focusSchoolGrade) else ""
                }.orEmpty()
            } else if (gradeRowForTarget != null) {
                focusGradeName = gradeRowForTarget.displayTitle
            }
            val activeGradeAlbum = resolveStudyGradeAlbum(studyAlbumList, focusSchoolStage, focusSchoolGrade)
            val activeGradeDetail = activeGradeAlbum?.albumId?.takeIf { it.isNotBlank() }?.let { studyAlbumDetails[it] }
            val catHasUnfinished = focusStudyCat?.offers?.any { o ->
                o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁" && o.hasCompletionBonusRemaining &&
                    (studyAttrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true) || StudyOfferPolicy.matchesAttr(o, studyAttrFilter))
            } == true
            studyCardMissingCount = if (focusStudyCat != null && activeGradeDetail != null) {
                focusStudyCat.offers.count { o ->
                    if (o.eventId.isBlank() || o.locked || o.buttonText == "未解锁") return@count false
                    if (!studyAttrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true) && !StudyOfferPolicy.matchesAttr(o, studyAttrFilter)) return@count false
                    if (o.hasCompletionBonusRemaining) return@count false
                    val grp = activeGradeDetail.findCourseGroup(o.name, o.eventId)
                    grp != null && grp.totalCardCount > 0 && !grp.isAllCollected
                }
            } else 0
            val catNeedGrad = config.cardStudyGraduateOn && focusStudyCat?.currentGrade?.let { g ->
                !g.locked && !g.graduated && g.targetCredit > 0L && g.currentCredit < g.targetCredit
            } == true
            studyDone = when {
                studyLockedBlocked || catHasUnfinished || studyCardMissingCount > 0 || catNeedGrad -> false
                config.cardSchoolStage > 0 && targetGrade > 0 ->
                    gradeRowForTarget?.isComplete == true
                config.cardSchoolStage > 0 -> schoolRowForTarget?.let { row ->
                    if (config.cardStudyGraduateOn) row.isComplete else row.isCoursesComplete
                } == true
                schools.isNotEmpty() -> {
                    val unlockedRows = schools.filter { it.unlocked || it.collected > 0 }
                    val checkRows = if (config.cardStudyGraduateOn) schools else unlockedRows.ifEmpty { schools }
                    checkRows.all { if (config.cardStudyGraduateOn) it.isComplete else it.isCoursesComplete }
                }
                else -> false
            }
        }

        // —— 2) 职业纪念卡预览（仅在 track 含打工时拉取职业与 1 包委托） ——
        var careers: Map<Long, CardCareerMeta> = emptyMap()
        var focusCt = 0L
        var focusName = ""
        var focusCat: V2701WorkCatalog? = null
        var albumDetails: Map<String, V2701AlbumDetail> = emptyMap()
        val observed = LinkedHashMap<Long, V2701WorkCatalog>()
        var workDone = false
        if (track.includesWork) {
            careers = resolveCardCareers(snap = null, albumList = workAlbumList, fetchIfSparse = true)
            focusCt = when {
                config.cardCareer > 0L -> config.cardCareer
                cardLastCareerType > 0L && cardLastCareerType in careers -> cardLastCareerType
                else -> careers.keys.firstOrNull() ?: 0L
            }
            val focusMeta = careers[focusCt]
            focusCat = if (focusCt > 0L) {
                PetResult.read { service.outdoorV2701.workCatalog(focusCt) }.getOrNull()?.also { cat ->
                    if (cat.offers.isNotEmpty()) {
                        view.v2701Enabled = true
                        view.noteV2701Catalog(cat.freeRefreshLeft, cat.refreshTicketCount)
                        if (cat.albumId.isNotEmpty()) noteCardAlbumId(focusCt, cat.albumId)
                        observed[focusCt] = cat
                    }
                }
            } else null
            val focusPriorityAlbums = if (focusCt > 0L) {
                CardCollectPolicy.matchCareerAlbums(
                    albumList = workAlbumList,
                    careerType = focusCt,
                    majorCareerName = focusMeta?.majorName ?: CareerNode.majorCareerName(focusCt.toInt()),
                    careerLevel = maxOf(focusMeta?.careerLevel ?: 0, focusCat?.careerLevel ?: 0),
                    catalog = focusCat,
                    knownAlbumIds = view.cardAlbumIds,
                    extraTierNames = focusMeta?.extraTierNames.orEmpty(),
                ).map { it.albumId }
            } else emptyList()
            albumDetails = loadCardAlbumDetails(
                albumList = workAlbumList,
                priorityAlbumIds = focusPriorityAlbums,
                force = forceFetch,
                nowMs = nowMs,
            )
            val focusAgg = if (focusCt > 0L) {
                aggregateCareer(workAlbumList, focusMeta, focusCt, focusCat, albumDetails)
            } else {
                CardCollectPolicy.AggregatedCardProgress(-1, -1)
            }
            focusName = if (focusCt > 0L) {
                CardCollectPolicy.resolveMajorCareerName(
                    careerType = focusCt,
                    sectionName = focusAgg.sectionName,
                    treeColumnName = focusMeta?.treeColumnName.orEmpty(),
                    tierName = focusCat?.careerName?.ifBlank { focusMeta?.tierName.orEmpty() } ?: focusMeta?.tierName.orEmpty(),
                    careerLevel = maxOf(focusMeta?.careerLevel ?: 0, focusCat?.careerLevel ?: 0),
                )
            } else ""
            workDone = when {
                config.cardCareer > 0L -> focusAgg.isComplete
                workAlbumList != null && workAlbumList.albums.isNotEmpty() && careers.isNotEmpty() ->
                    careers.all { (ct, meta) -> aggregateCareer(workAlbumList, meta, ct, observed[ct], albumDetails).isComplete }
                else -> false
            }
        }

        val studyUnfinishedCount = focusStudyCat?.offers?.count { o ->
            o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁" && o.hasCompletionBonusRemaining &&
                (studyAttrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true) || StudyOfferPolicy.matchesAttr(o, studyAttrFilter))
        } ?: 0

        val targetLocLabel = listOf(
            focusSchoolName.ifBlank { if (config.cardSchoolStage > 0) JobCatalog.V2701Schools.nameOf(config.cardSchoolStage) else "" },
            if (targetGrade > 0) focusGradeName.ifBlank { JobCatalog.V2701Schools.chineseGradeName(targetGrade) } else "",
        ).filter { it.isNotBlank() }.joinToString(" · ")

        val phase: String
        val reason: String
        when (track) {
            CardCollectPolicy.Track.STUDY -> {
                phase = when {
                    studyLockedBlocked -> "blocked"
                    studyAlbumList == null && focusStudyCat == null -> "blocked"
                    studyDone -> "done"
                    else -> "collecting"
                }
                reason = when {
                    studyLockedBlocked -> if (targetGrade > 0) {
                        "尚未解锁「$targetLocLabel」，请先完成前置年级毕业或改为「不指定年级」"
                    } else {
                        "尚未解锁「${targetLocLabel.ifBlank { JobCatalog.V2701Schools.nameOf(config.cardSchoolStage) }}」，请先完成前置学园毕业或改为「不指定学园」"
                    }
                    phase == "done" -> if (config.cardSchoolStage > 0) {
                        "「$targetLocLabel」学习纪念册已全部集齐"
                    } else {
                        "已解锁学园学习纪念册已全部集齐"
                    }
                    phase == "blocked" -> "暂未读取到学习纪念册，请确认 QQ 已登录后重试"
                    else -> {
                        val loc = listOf(focusSchoolName, focusGradeName).filter { it.isNotBlank() }.joinToString(" · ")
                        val attrTag = if (studyAttrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true)) "" else studyAttrFilter
                        when {
                            focusStudyCat != null && studyUnfinishedCount > 0 && studyCardMissingCount > 0 ->
                                "「${loc.ifBlank { "当前学园" }}」还有 $studyUnfinishedCount 门未结课、$studyCardMissingCount 门待补三档${attrTag}纪念卡"
                            focusStudyCat != null && studyUnfinishedCount > 0 ->
                                "「${loc.ifBlank { "当前学园" }}」还有 $studyUnfinishedCount 门未结课${attrTag}课程待收集三档纪念卡"
                            focusStudyCat != null && studyCardMissingCount > 0 ->
                                "「${loc.ifBlank { "当前学园" }}」还有 $studyCardMissingCount 门已结课${attrTag}课程未集齐 3/3（纪念/珍藏/鎏金）"
                            focusStudyCat?.currentGrade?.let { !it.graduated && it.targetCredit > 0L && it.currentCredit < it.targetCredit } == true && config.cardStudyGraduateOn ->
                                "「${loc.ifBlank { "当前学园" }}」课程三档卡已齐，待修学分冲毕业证书"
                            else -> "学习纪念册已同步，待下次调度自动收集各课程三档纪念卡（0/3）与毕业证书"
                        }
                    }
                }
            }
            CardCollectPolicy.Track.WORK -> {
                phase = when {
                    workAlbumList == null && focusCat == null -> "blocked"
                    workDone -> "done"
                    focusCat != null && focusCat.uncollectedOfferCount > 0 -> "collecting"
                    focusCat != null && focusCat.offers.isNotEmpty() -> "rotating"
                    else -> "collecting"
                }
                reason = when (phase) {
                    "done" -> if (config.cardCareer > 0L) "目标职业纪念卡已全部集齐" else "已解锁职业纪念卡已全部集齐"
                    "blocked" -> "暂未读取到纪念册图鉴，请确认 QQ 已登录后重试"
                    "rotating" -> "当前职业 4 张委托均已集齐，开工时将按设置自动换池"
                    else -> if (focusCat != null) {
                        "当前「${focusName.ifBlank { focusCat.careerName }}」板面有 ${focusCat.uncollectedOfferCount}/${focusCat.offers.size} 张未集齐委托"
                    } else {
                        "图鉴已同步，待下次调度自动收集职业纪念卡"
                    }
                }
            }
            CardCollectPolicy.Track.BOTH -> {
                phase = when {
                    studyAlbumList == null && workAlbumList == null && focusStudyCat == null && focusCat == null -> "blocked"
                    studyDone && workDone -> "done"
                    !studyDone -> "collecting"
                    focusCat != null && focusCat.uncollectedOfferCount > 0 -> "collecting"
                    focusCat != null && focusCat.offers.isNotEmpty() -> "rotating"
                    else -> "collecting"
                }
                reason = when (phase) {
                    "done" -> "学习纪念册与职业纪念卡已全部集齐"
                    "blocked" -> "暂未读取到成长纪念册，请确认 QQ 已登录后重试"
                    "rotating" -> "学习纪念册已集齐；当前职业 4 单全齐，开工时将自动换池"
                    else -> if (!studyDone) {
                        val loc = listOf(focusSchoolName, focusGradeName).filter { it.isNotBlank() }.joinToString(" · ")
                        val pendingTotal = studyUnfinishedCount + studyCardMissingCount
                        if (pendingTotal > 0) {
                            "优先清学习纪念册：「${loc.ifBlank { "当前学园" }}」还有 $pendingTotal 门课程未集齐 3/3"
                        } else {
                            "双轨收集已同步：先清学习纪念册，再刷职业纪念卡"
                        }
                    } else if (focusCat != null) {
                        "学习已集齐，转刷「${focusName.ifBlank { focusCat.careerName }}」（${focusCat.uncollectedOfferCount}/${focusCat.offers.size} 未集齐）"
                    } else {
                        "双轨纪念册已同步，待下次调度自动收集"
                    }
                }
            }
        }

        view.cardSnapshot = buildCardProgressSnapshot(
            nowMs = nowMs,
            phase = phase,
            reason = reason,
            activeCareerType = focusCt,
            activeCareerName = focusName,
            activeCatalog = focusCat,
            albumList = workAlbumList,
            careers = careers,
            albumDetails = albumDetails,
            observedCatalogs = observed,
            studyAlbumList = studyAlbumList,
            studyAlbumDetails = studyAlbumDetails,
            activeSchoolStage = focusSchoolStage,
            activeSchoolGrade = focusSchoolGrade,
            activeSchoolName = focusSchoolName,
            activeGradeName = focusGradeName,
            activeStudyCatalog = focusStudyCat,
        )
        return workAlbumList != null || studyAlbumList != null || focusCat != null || focusStudyCat != null
    }

    /** 独立【纪念册】模式主入口（不受「疲劳后补修未结课」抢占）。 */
    internal fun runCardCollectTick(snap: Snapshot, minuteOfDayOverride: Int = -1): String {
        return runCardCollectCore(snap, fromFatigue = false, minuteOfDayOverride = minuteOfDayOverride)
            ?: run {
                arm(60_000L, "card-idle")
                "card-idle"
            }
    }

    /** 疲劳后动作【刷纪念册】入口：满 8 小时后接管，全部集齐或受阻时返回 null 无缝退回原模式。 */
    internal fun tryRunFatigueCardCollect(
        snap: Snapshot,
        minuteOfDayOverride: Int = -1,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val scopeKey = "${currentOwnerKey()}|${java.time.LocalDate.now()}|${config.fatigueAction}|${config.heavyFatigueAction}|${config.cardTrack}|${config.cardCareer}|${config.cardSchoolStage}|${config.cardSchoolGrade}|${config.cardStudyAttr}|${config.cardStudyGraduateOn}"
        if (fatigueCardCacheScope != scopeKey) {
            fatigueCardCacheScope = scopeKey
            fatigueCardAllClearUntilMs = 0L
        }
        if (fatigueCardAllClearUntilMs > nowMs) return null
        return runCardCollectCore(snap, fromFatigue = true, minuteOfDayOverride = minuteOfDayOverride, nowMs = nowMs)
    }

    /**
     * 学习成长纪念册收集单步执行器（每门课纪念/珍藏/鎏金三档 0/3 → 3/3 + 可选指定年级 + 可选毕业证书冲学分）：
     * - Phase 1：优先在目标范围内找「未结课课程」（解锁后续前置课并拿首张纪念卡）；
     * - Phase 1.5：结合 `0x9fc0_0` 单册明细，找出已结课（进阶学习）但尚未集齐 3/3（纪念/珍藏/鎏金）的课程继续精准复学；
     * - Phase 2：若目标范围内所有已解锁课程三档卡均已集齐，且开启了「未毕业继续修学分冲毕业证」，
     *   自动挑未毕业年级学分时薪最高的课程继续修学分冲毕业并解锁下一年级/学园；
     * - 自动遵守指定学园/年级边界、金币预留底线、午夜不跨 0 点与开课前自动照顾补给。
     */
    private fun runStudyCardCollectStep(
        snap: Snapshot,
        fromFatigue: Boolean,
        maxDurSec: Long,
        nowMs: Long,
        studyAlbumList: V2701AlbumList?,
        workAlbumList: V2701AlbumList?,
        careers: Map<Long, CardCareerMeta>,
        albumDetails: Map<String, V2701AlbumDetail>,
    ): StudyCardStepOutcome {
        val targetGrade = if (config.cardSchoolStage > 0) config.cardSchoolGrade.coerceAtLeast(0) else 0
        val top = snap.v2701StudyCatalog?.takeIf { it.offers.isNotEmpty() && it.stage > 0 }
            ?: PetResult.read { service.outdoorV2701.studyCatalog(forceHighest = true) }.getOrNull()
        if (top == null || top.offers.isEmpty()) {
            return StudyCardStepOutcome.Blocked(
                stage = config.cardSchoolStage,
                grade = targetGrade,
                schoolName = if (config.cardSchoolStage > 0) JobCatalog.V2701Schools.nameOf(config.cardSchoolStage) else "",
                gradeName = if (targetGrade > 0) JobCatalog.V2701Schools.chineseGradeName(targetGrade) else "",
                catalog = null,
                reason = "未读到新版学园课程目录（v2701），稍后重试",
            )
        }
        view.v2701Enabled = true
        val maxStage = top.stage.takeIf { it > 0 } ?: 1
        if (config.cardSchoolStage > 0 && config.cardSchoolStage > maxStage) {
            val wantedName = JobCatalog.V2701Schools.nameOf(config.cardSchoolStage)
            val wantedGrade = if (targetGrade > 0) JobCatalog.V2701Schools.chineseGradeName(targetGrade) else ""
            val loc = listOf(wantedName, wantedGrade).filter { it.isNotBlank() }.joinToString(" · ")
            return StudyCardStepOutcome.Blocked(
                stage = config.cardSchoolStage,
                grade = targetGrade,
                schoolName = wantedName,
                gradeName = wantedGrade,
                catalog = top,
                reason = "尚未解锁「$loc」，请先完成前置学园毕业或改为「不指定学园」",
            )
        }

        val priorityStudyIds = priorityStudyAlbumIds(
            albumList = studyAlbumList,
            stage = config.cardSchoolStage.takeIf { it > 0 } ?: (cardLastStudyTarget?.first ?: maxStage),
            grade = targetGrade.takeIf { it > 0 } ?: (cardLastStudyTarget?.second ?: 0),
        )
        val studyAlbumDetails = loadStudyAlbumDetails(
            albumList = studyAlbumList,
            priorityAlbumIds = priorityStudyIds,
            force = false,
            nowMs = nowMs,
        )
        val stagesToScan = if (config.cardSchoolStage > 0) listOf(config.cardSchoolStage) else (maxStage downTo 1).toList()
        var studySchools = CardCollectPolicy.aggregateStudySchools(studyAlbumList, studyAlbumDetails)
        var schoolRowByStage = studySchools.associateBy { it.stage }
        val attrFilter = config.cardStudyAttr.trim().ifBlank { RunnerConfig.FATIGUE_ATTR_AUTO }
        val cardStrategy = CardCollectPolicy.Strategy.of(config.cardStrategy)
        val goldNow = view.values?.gold?.toInt() ?: snap.gold
        val goldBudget = (goldNow - config.goldReserve).coerceAtLeast(0)
        val unfinishedCtx = StudyOfferPolicy.UnfinishedBonusContext(
            attrFilter = attrFilter,
            goldAvailable = goldBudget,
            maxDurationSec = maxDurSec,
        )

        val visited = HashSet<Pair<Int, Int>>()
        var pickedUnfinished: Pair<V2701StudyCatalog, StudyOfferPolicy.ScopedStudyOffer>? = null
        var pickedCardCourse: Triple<V2701StudyCatalog, StudyOfferPolicy.ScopedStudyOffer, CardCollectPolicy.StudyCardCourseSelection>? = null
        var gradCandidate: Pair<V2701StudyCatalog, StudyOfferPolicy.ScopedStudyOffer>? = null
        var lastSeenCat: V2701StudyCatalog? = null
        var firstBlockedCat: V2701StudyCatalog? = null
        var sawUnfinished = false
        var sawCardMissing = false
        var sawUngraduated = false
        var sawMissingAlbumDetail = false
        var unfinishedBlockedReason = ""
        var unfinishedGoldShortage = false
        var cardBlockedReason = ""
        var cardGoldShortage = false
        var gradBlockedReason = ""
        var gradGoldShortage = false

        fun ensureGradeDetail(st: Int, gr: Int): V2701AlbumDetail? {
            val sum = resolveStudyGradeAlbum(studyAlbumList, st, gr) ?: return null
            if (sum.albumId.isBlank()) return null
            studyAlbumDetails[sum.albumId]?.let { return it }
            if (sum.collectedCount <= 0) return null
            val fetched = PetResult.read { service.outdoorV2701.collectionDetail(sum.albumId) }.getOrNull()
            if (fetched != null) {
                view.studyAlbumDetails[sum.albumId] = RunnerView.CachedAlbumDetail(fetched, nowMs, sum.collectedCount)
                studyAlbumDetails[sum.albumId] = fetched
                studySchools = CardCollectPolicy.aggregateStudySchools(studyAlbumList, studyAlbumDetails)
                schoolRowByStage = studySchools.associateBy { it.stage }
                return fetched
            }
            sawMissingAlbumDetail = true
            return null
        }

        fun inspectGrade(cat: V2701StudyCatalog, reqStage: Int, reqGrade: Int): Boolean {
            if (cat.offers.isEmpty()) return false
            val st = if (cat.stage > 0) cat.stage else reqStage
            val gr = cat.currentGrade?.grade?.takeIf { it > 0 } ?: reqGrade
            val key = st to gr
            visited += key
            lastSeenCat = cat
            var curCat = cat

            // Phase 1: 未结课课程（优先解锁后续前置课并拿首张纪念卡）
            val hasUnlockedUnfinished = curCat.offers.any { o ->
                o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁" && o.hasCompletionBonusRemaining &&
                    (attrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true) || StudyOfferPolicy.matchesAttr(o, attrFilter))
            }
            if (hasUnlockedUnfinished) {
                sawUnfinished = true
                fun toScoped(c: V2701StudyCatalog) = c.offers.map { o ->
                    StudyOfferPolicy.ScopedStudyOffer(
                        stage = st,
                        grade = gr,
                        schoolName = c.schoolName.ifBlank { JobCatalog.V2701Schools.nameOf(st) },
                        gradeName = c.currentGrade?.name.orEmpty(),
                        offer = o,
                    )
                }
                var sel = StudyOfferPolicy.selectUnfinishedBonus(toScoped(curCat), unfinishedCtx)
                if (sel.target == null && sel.ownerNeedCare) {
                    ensurePreTaskCare(
                        taskName = "学习纪念册课程",
                        snap = snap,
                        estStaminaCost = sel.needStamina,
                        estCleanCost = sel.needClean,
                        currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                        currentClean = view.values?.clean?.toInt() ?: snap.clean,
                        forceServerCare = true,
                    )
                    fetchStudyCatalogForStage(st, gr, allowGrade1Fallback = false)?.let { reread ->
                        curCat = reread
                        lastSeenCat = reread
                        sel = StudyOfferPolicy.selectUnfinishedBonus(toScoped(curCat), unfinishedCtx)
                    }
                }
                sel.target?.let { target ->
                    pickedUnfinished = curCat to target
                    return true
                }
                if (unfinishedBlockedReason.isEmpty()) {
                    unfinishedBlockedReason = sel.reason
                    unfinishedGoldShortage = sel.reason.contains("金币")
                    if (firstBlockedCat == null) firstBlockedCat = curCat
                }
            }

            // Phase 1.5: 已结课（进阶学习）但尚未集齐纪念/珍藏/鎏金 3/3 的课程
            val gradeDetail = ensureGradeDetail(st, gr)
            if (gradeDetail != null) {
                val sName = curCat.schoolName.ifBlank { JobCatalog.V2701Schools.nameOf(st) }
                val gName = curCat.currentGrade?.name.orEmpty().ifBlank { JobCatalog.V2701Schools.chineseGradeName(gr) }
                var csel = CardCollectPolicy.selectStudyCardCourse(
                    offers = curCat.offers,
                    albumDetail = gradeDetail,
                    stage = st,
                    grade = gr,
                    schoolName = sName,
                    gradeName = gName,
                    attrFilter = attrFilter,
                    strategy = cardStrategy,
                    goldAvailable = goldBudget,
                    maxDurationSec = maxDurSec,
                )
                if (csel.target == null && csel.ownerNeedCare) {
                    ensurePreTaskCare(
                        taskName = "学习纪念卡课程",
                        snap = snap,
                        estStaminaCost = csel.needStamina,
                        estCleanCost = csel.needClean,
                        currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                        currentClean = view.values?.clean?.toInt() ?: snap.clean,
                        forceServerCare = true,
                    )
                    fetchStudyCatalogForStage(st, gr, allowGrade1Fallback = false)?.let { reread ->
                        curCat = reread
                        lastSeenCat = reread
                        csel = CardCollectPolicy.selectStudyCardCourse(
                            offers = curCat.offers,
                            albumDetail = gradeDetail,
                            stage = st,
                            grade = gr,
                            schoolName = sName,
                            gradeName = gName,
                            attrFilter = attrFilter,
                            strategy = cardStrategy,
                            goldAvailable = goldBudget,
                            maxDurationSec = maxDurSec,
                        )
                    }
                }
                if (csel.hasUncollectedCourses) {
                    sawCardMissing = true
                    if (csel.target != null && pickedCardCourse == null) {
                        pickedCardCourse = Triple(curCat, csel.target, csel)
                    } else if (csel.target == null && cardBlockedReason.isEmpty()) {
                        cardBlockedReason = csel.reason
                        cardGoldShortage = csel.reason.contains("金币")
                        if (firstBlockedCat == null) firstBlockedCat = curCat
                    }
                }
            }

            // Phase 2: 毕业证书 / 解锁下一年级（本年级未毕业且有学分缺口）
            if (config.cardStudyGraduateOn) {
                val gradeInfo = curCat.currentGrade?.takeIf { it.grade == gr }
                    ?: curCat.grades.firstOrNull { it.grade == gr }
                val needsGrad = gradeInfo != null && !gradeInfo.locked && !gradeInfo.graduated &&
                    gradeInfo.targetCredit > 0L && gradeInfo.currentCredit < gradeInfo.targetCredit
                if (needsGrad) {
                    sawUngraduated = true
                    if (gradCandidate == null) {
                        val sName = curCat.schoolName.ifBlank { JobCatalog.V2701Schools.nameOf(st) }
                        val gName = gradeInfo.name
                        var gsel = CardCollectPolicy.selectStudyGraduationCourse(
                            offers = curCat.offers,
                            stage = st,
                            grade = gr,
                            schoolName = sName,
                            gradeName = gName,
                            attrFilter = attrFilter,
                            goldAvailable = goldBudget,
                            maxDurationSec = maxDurSec,
                        )
                        if (gsel.target == null && gsel.ownerNeedCare) {
                            ensurePreTaskCare(
                                taskName = "冲毕业证书课程",
                                snap = snap,
                                estStaminaCost = gsel.needStamina,
                                estCleanCost = gsel.needClean,
                                currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                                currentClean = view.values?.clean?.toInt() ?: snap.clean,
                                forceServerCare = true,
                            )
                            fetchStudyCatalogForStage(st, gr, allowGrade1Fallback = false)?.let { reread ->
                                curCat = reread
                                lastSeenCat = reread
                                gsel = CardCollectPolicy.selectStudyGraduationCourse(
                                    offers = curCat.offers,
                                    stage = st,
                                    grade = gr,
                                    schoolName = sName,
                                    gradeName = gName,
                                    attrFilter = attrFilter,
                                    goldAvailable = goldBudget,
                                    maxDurationSec = maxDurSec,
                                )
                            }
                        }
                        gsel.target?.let { target ->
                            gradCandidate = curCat to target
                        } ?: run {
                            if (gradBlockedReason.isEmpty()) {
                                gradBlockedReason = gsel.reason
                                gradGoldShortage = gsel.reason.contains("金币")
                                if (firstBlockedCat == null) firstBlockedCat = curCat
                            }
                        }
                    }
                }
            }
            return false
        }

        // 指定学园 + 指定年级：严格只扫描该 (stage, grade)，未解锁明确暂缓，绝不串年级
        if (config.cardSchoolStage > 0 && targetGrade > 0) {
            val wantedSchool = JobCatalog.V2701Schools.nameOf(config.cardSchoolStage)
            val wantedGradeName = schoolRowByStage[config.cardSchoolStage]?.gradeProgress(targetGrade)?.displayTitle
                ?: JobCatalog.V2701Schools.chineseGradeName(targetGrade)
            val targetCat = if (top.stage == config.cardSchoolStage && top.currentGrade?.grade == targetGrade) {
                top
            } else {
                val gradeKnownLocked = top.stage == config.cardSchoolStage &&
                    top.grades.firstOrNull { it.grade == targetGrade }?.locked == true
                if (gradeKnownLocked) null else fetchStudyCatalogForStage(config.cardSchoolStage, targetGrade, allowGrade1Fallback = false)
            }
            val gradeLocked = targetCat == null ||
                (targetCat.stage > 0 && targetCat.stage != config.cardSchoolStage) ||
                targetCat.currentGrade?.let { it.locked || (it.grade > 0 && it.grade != targetGrade) } == true ||
                targetCat.grades.firstOrNull { it.grade == targetGrade }?.locked == true
            if (gradeLocked) {
                return StudyCardStepOutcome.Blocked(
                    stage = config.cardSchoolStage,
                    grade = targetGrade,
                    schoolName = wantedSchool,
                    gradeName = wantedGradeName,
                    catalog = null,
                    reason = "尚未解锁「$wantedSchool · $wantedGradeName」，请先完成前置年级毕业或改为「不指定年级」",
                )
            }
            inspectGrade(targetCat, config.cardSchoolStage, targetGrade)
        } else {
            // 1) 粘性优先复查上次正在清的 (stage, grade)，连贯完成单门课结课与 0/3 → 3/3 收集
            //    注意：服务端常省略 o5/b.f6 毕业证字段（hasDiploma=false），最高已解锁学园（stage == maxStage）开启冲毕业证时不可仅凭三档卡满就跳过。
            fun isSchoolConfirmedFull(stage: Int, row: CardCollectPolicy.StudySchoolProgress?): Boolean {
                if (row == null || row.total <= 0 || !row.exact) return false
                if (!config.cardStudyGraduateOn) return row.isCoursesComplete
                return row.isComplete && (row.hasDiploma || stage < maxStage)
            }
            val sticky = cardLastStudyTarget
            if (sticky != null && sticky.first in stagesToScan && sticky.second > 0) {
                val stickyRow = schoolRowByStage[sticky.first]
                if (!isSchoolConfirmedFull(sticky.first, stickyRow)) {
                    fetchStudyCatalogForStage(sticky.first, sticky.second, allowGrade1Fallback = false)?.let { cat ->
                        inspectGrade(cat, sticky.first, sticky.second)
                    }
                }
            }

            // 2) 按目标学园由高到低、年级由高到低巡检；已由 0x9fbf_0 + 0x9fc0_0 精确核实 100% 满且毕业的学园/年级直接跳过零读包
            if (pickedUnfinished == null) {
                outer@ for (stage in stagesToScan) {
                    val row = schoolRowByStage[stage]
                    val albumConfirmedDone = config.cardSchoolStage == 0 && isSchoolConfirmedFull(stage, row)
                    if (albumConfirmedDone) continue

                    val stageRoot = if (stage == top.stage) top else fetchStudyCatalogForStage(stage, grade = 0, allowGrade1Fallback = true) ?: continue
                    val rootGrade = stageRoot.currentGrade?.grade ?: 0
                    if ((stage to rootGrade) !in visited) {
                        if (inspectGrade(stageRoot, stage, rootGrade)) break@outer
                    }
                    val unlockedGrades = stageRoot.grades
                        .filter { !it.locked && it.grade > 0 }
                        .map { it.grade }
                        .distinct()
                        .sortedDescending()
                        .ifEmpty { if (rootGrade > 1) ((rootGrade - 1) downTo 1).toList() else emptyList() }
                    for (g in unlockedGrades) {
                        if ((stage to g) in visited) continue
                        val gRow = schoolRowByStage[stage]?.gradeProgress(g)
                        val gInfo = stageRoot.grades.firstOrNull { it.grade == g }
                        if (gRow?.isComplete == true && (!config.cardStudyGraduateOn || gInfo?.graduated == true)) {
                            continue
                        }
                        val gCat = fetchStudyCatalogForStage(stage, g, allowGrade1Fallback = false) ?: continue
                        if (inspectGrade(gCat, stage, g)) break@outer
                    }
                }
            }
        }

        val pickedUnf = pickedUnfinished
        val pickedCard = pickedCardCourse
        val pickedGrad = gradCandidate
        val chosenCat: V2701StudyCatalog?
        val chosenScoped: StudyOfferPolicy.ScopedStudyOffer?
        val chosenCardSel: CardCollectPolicy.StudyCardCourseSelection?
        val isGraduationPush: Boolean
        when {
            pickedUnf != null -> {
                chosenCat = pickedUnf.first
                chosenScoped = pickedUnf.second
                chosenCardSel = null
                isGraduationPush = false
            }
            pickedCard != null -> {
                chosenCat = pickedCard.first
                chosenScoped = pickedCard.second
                chosenCardSel = pickedCard.third
                isGraduationPush = false
            }
            pickedGrad != null -> {
                chosenCat = pickedGrad.first
                chosenScoped = pickedGrad.second
                chosenCardSel = null
                isGraduationPush = true
            }
            else -> {
                chosenCat = null
                chosenScoped = null
                chosenCardSel = null
                isGraduationPush = false
            }
        }

        if (chosenCat != null && chosenScoped != null) {
            val offer = chosenScoped.offer
            cardLastStudyTarget = chosenScoped.stage to chosenScoped.grade
            if (offer.remainingLessons <= 1) {
                fatigueStudyLockedOnlyGrades.clear()
                fatigueStudyAllClearUntilMs = 0L
            }
            val schoolLabel = chosenScoped.schoolName.ifBlank { JobCatalog.V2701Schools.nameOf(chosenScoped.stage) }
            val gradeLabel = chosenScoped.gradeName.ifBlank { JobCatalog.V2701Schools.chineseGradeName(chosenScoped.grade) }
            val loc = listOf(schoolLabel, gradeLabel).filter { it.isNotBlank() }.joinToString(" · ")
            val prefix = if (fromFatigue) "疲劳后刷纪念册" else "纪念册模式"
            val reason = when {
                chosenCardSel != null -> {
                    val missHint = chosenCardSel.missingLabels.takeIf { it.isNotEmpty() }?.joinToString("/")?.let { " · 缺$it" }.orEmpty()
                    "$prefix[$loc]：进阶收集「${offer.name}」（${chosenCardSel.collectedCards}/${chosenCardSel.totalCards}$missHint · ${offer.durationMin}分/学费${offer.goldCost}）"
                }
                isGraduationPush -> {
                    val gradeInfo = chosenCat.currentGrade?.takeIf { it.grade == chosenScoped.grade }
                        ?: chosenCat.grades.firstOrNull { it.grade == chosenScoped.grade }
                    val creditProg = gradeInfo?.let { "${it.currentCredit}/${it.targetCredit}学分" }.orEmpty()
                    "$prefix[$loc]：课程三档卡已齐，选「${offer.name}」（+${offer.studyCredit}学分 · ${offer.durationMin}分 · 冲毕业 $creditProg）"
                }
                else -> {
                    val prog = "${offer.effectiveCompletedLessons}/${offer.effectiveTotalLessons}"
                    "$prefix[$loc]：补修未结课「${offer.name}」（$prog · 差${offer.remainingLessons}节拿纪念卡 · ${offer.durationMin}分/学费${offer.goldCost}）"
                }
            }
            view.cardSnapshot = buildCardProgressSnapshot(
                nowMs = nowMs,
                phase = "collecting",
                reason = reason,
                activeCareerType = config.cardCareer,
                activeCareerName = "",
                activeCatalog = null,
                albumList = workAlbumList,
                careers = careers,
                albumDetails = albumDetails,
                studyAlbumList = studyAlbumList,
                studyAlbumDetails = studyAlbumDetails,
                activeSchoolStage = chosenScoped.stage,
                activeSchoolGrade = chosenScoped.grade,
                activeSchoolName = schoolLabel,
                activeGradeName = gradeLabel,
                activeStudyCatalog = chosenCat,
            )
            val targetAttr = when (StudyOfferPolicy.primaryAttrOf(offer)) {
                "力量" -> Attr.STRENGTH
                "智力" -> Attr.INTEL
                "魅力" -> Attr.CHARM
                else -> null
            }
            val d = Decision(
                kind = Kind.STUDY,
                detail = offer.name,
                reason = reason,
                sub = 0L,
                cause = if (fromFatigue) "疲劳纪念册·学习" else "纪念册·学习",
                targetAttr = targetAttr,
                v2701EventId = offer.eventId,
                schoolStage = chosenScoped.stage,
                schoolGrade = chosenScoped.grade,
                pinExactEvent = true,
                preResolvedV2701Study = offer,
            )
            activeStep = null
            daily.noteDecision(d.kind.name, d.cause)
            view.lastDecision = "${d.kind} ${d.detail}".trim()
            log("🎓 $reason → 开课「${offer.name}」（eventId=${offer.eventId}）")
            val state = startMain(
                d = d,
                snap = snap,
                preResolvedV2701Study = if (fromFatigue) offer.copy(isFatigue = true) else offer,
            )
            return StudyCardStepOutcome.Started(state)
        }

        val reportCat = if (sawUnfinished || sawCardMissing || sawUngraduated) (firstBlockedCat ?: lastSeenCat) else lastSeenCat
        val lastStage = reportCat?.stage?.takeIf { it > 0 } ?: config.cardSchoolStage
        val lastGradeNum = reportCat?.currentGrade?.grade?.takeIf { it > 0 } ?: targetGrade
        val lastSchool = reportCat?.schoolName?.ifBlank {
            if (lastStage > 0) JobCatalog.V2701Schools.nameOf(lastStage) else ""
        }.orEmpty()
        val lastGrade = reportCat?.currentGrade?.name?.ifBlank {
            if (lastGradeNum > 0) JobCatalog.V2701Schools.chineseGradeName(lastGradeNum) else ""
        }.orEmpty()

        if (sawUnfinished || sawCardMissing || sawUngraduated) {
            val why = unfinishedBlockedReason
                .ifBlank { cardBlockedReason }
                .ifBlank { gradBlockedReason }
                .ifBlank { "当前暂无满足条件的学习纪念册课程" }
            val goldShort = when {
                unfinishedBlockedReason.isNotEmpty() -> unfinishedGoldShortage
                cardBlockedReason.isNotEmpty() -> cardGoldShortage
                else -> gradGoldShortage
            }
            return StudyCardStepOutcome.Blocked(
                stage = lastStage,
                grade = lastGradeNum,
                schoolName = lastSchool,
                gradeName = lastGrade,
                catalog = reportCat,
                reason = why,
                goldShortage = goldShort,
            )
        }

        if (sawMissingAlbumDetail) {
            return StudyCardStepOutcome.Blocked(
                stage = lastStage,
                grade = lastGradeNum,
                schoolName = lastSchool,
                gradeName = lastGrade,
                catalog = lastSeenCat,
                reason = "学习纪念册单册详情暂未拉取成功，稍后重试核对三档纪念卡进度",
            )
        }

        val attrDesc = if (attrFilter.equals(RunnerConfig.FATIGUE_ATTR_AUTO, ignoreCase = true)) "" else "（${attrFilter}属性）"
        val totals = CardCollectPolicy.aggregateStudyAll(studySchools)
        val statNote = when {
            config.cardSchoolStage > 0 && targetGrade > 0 -> {
                val gRow = schoolRowByStage[config.cardSchoolStage]?.gradeProgress(targetGrade)
                if (gRow != null && gRow.total > 0) "（${gRow.collected}/${gRow.total}）" else ""
            }
            config.cardSchoolStage > 0 -> {
                val sRow = schoolRowByStage[config.cardSchoolStage]
                if (sRow != null && sRow.total > 0) "（${sRow.collected}/${sRow.total}）" else ""
            }
            totals.total > 0 -> {
                val dip = if (totals.diplomasTotal > 0) "、毕业证 ${totals.diplomasCollected}/${totals.diplomasTotal}" else ""
                "（纪念卡 ${totals.collected}/${totals.total}$dip）"
            }
            else -> ""
        }
        val doneMsg = when {
            config.cardSchoolStage > 0 && targetGrade > 0 -> {
                val sName = JobCatalog.V2701Schools.nameOf(config.cardSchoolStage)
                val gName = lastGrade.ifBlank { JobCatalog.V2701Schools.chineseGradeName(targetGrade) }
                "「$sName · $gName」学习纪念册${attrDesc}已全部集齐$statNote"
            }
            config.cardSchoolStage > 0 ->
                "「${JobCatalog.V2701Schools.nameOf(config.cardSchoolStage)}」学习纪念册${attrDesc}已全部集齐$statNote"
            else ->
                "全部已解锁学园学习纪念册${attrDesc}已全部集齐$statNote"
        }
        return StudyCardStepOutcome.AllComplete(
            stage = lastStage,
            grade = lastGradeNum,
            schoolName = lastSchool,
            gradeName = lastGrade,
            catalog = lastSeenCat,
            reason = doneMsg,
        )
    }

    /**
     * 纪念册收集核心执行器（独立模式与疲劳后动作共用，支持 `work` 打工职业 / `study` 学习学园 / `both` 双轨全部）：
     * - `study`：按目标学园/全已解锁学园收集结课证书（未结课课程）与毕业证书（可选修学分冲毕业）；
     * - `work`：按职业纪念卡策略跑「择优未集齐 → 免费刷新 → 刷新券 → 最短换池」；
     * - `both`：先清确定性的学习纪念册，学习集齐或金币不足交学费时自动转刷职业纪念卡（顺便赚回学费），双轨全齐才算完成。
     */
    private fun runCardCollectCore(
        snap: Snapshot,
        fromFatigue: Boolean,
        minuteOfDayOverride: Int = -1,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        ensureCardStickyOwner()
        val minuteOfDay = if (minuteOfDayOverride >= 0) minuteOfDayOverride else {
            val lt = java.time.LocalTime.now()
            lt.hour * 60 + lt.minute
        }
        val remainMin = remainingMinutesToMidnight(minuteOfDay)
        if (remainMin <= 0) {
            if (fromFatigue) return null
            val reason = "临近零点（剩余不足完成最短任务），等待过 00:00 后继续收集纪念册"
            view.noteActivity("waiting", reason)
            arm(60_000L, "card-midnight")
            return "card-midnight"
        }
        val maxDurSec = remainMin * 60L

        // 低心情先走统一冒险恢复护栏，避免顶着超低心情连续学工降收益
        val moodAdv = pickMoodRecoveryAdventure(snap)
        if (moodAdv != null) {
            daily.noteDecision(moodAdv.kind.name, moodAdv.cause)
            view.lastDecision = "${moodAdv.kind} ${moodAdv.detail}".trim()
            log("🧮 决策[${if (fromFatigue) "疲劳纪念册" else "纪念册"}·低心情恢复]: ${moodAdv.kind} ${moodAdv.detail} —— ${moodAdv.reason}")
            return execute(moodAdv, snap)
        }

        val track = CardCollectPolicy.Track.of(config.cardTrack)
        val studyAlbumList = if (track.includesStudy) loadStudyAlbums(force = false, nowMs = nowMs) else view.studyAlbumList
        val albumList = if (track.includesWork) loadCardAlbums(force = false, nowMs = nowMs) else view.cardAlbumList
        val careers = if (track.includesWork) {
            resolveCardCareers(snap = snap, albumList = albumList, fetchIfSparse = true)
        } else {
            emptyMap()
        }
        val priorityAlbums = if (track.includesWork && config.cardCareer > 0L) {
            val m = careers[config.cardCareer]
            CardCollectPolicy.matchCareerAlbums(
                albumList = albumList,
                careerType = config.cardCareer,
                majorCareerName = m?.majorName ?: CareerNode.majorCareerName(config.cardCareer.toInt()),
                careerLevel = m?.careerLevel ?: 0,
                catalog = snap.v2701WorkCatalogs[config.cardCareer],
                knownAlbumIds = view.cardAlbumIds,
                extraTierNames = m?.extraTierNames.orEmpty(),
            ).map { it.albumId }
        } else emptyList()
        val albumDetails = if (track.includesWork) {
            loadCardAlbumDetails(
                albumList = albumList,
                priorityAlbumIds = priorityAlbums,
                force = false,
                nowMs = nowMs,
            )
        } else {
            emptyMap()
        }

        fun handleAllComplete(
            activeCt: Long,
            activeName: String,
            activeCat: V2701WorkCatalog?,
            reason: String,
            observed: Map<Long, V2701WorkCatalog> = emptyMap(),
            activeSchoolStage: Int = 0,
            activeSchoolGrade: Int = 0,
            activeSchoolName: String = "",
            activeGradeName: String = "",
            activeStudyCat: V2701StudyCatalog? = null,
        ): String? {
            view.cardSnapshot = buildCardProgressSnapshot(
                nowMs = nowMs,
                phase = "done",
                reason = reason,
                activeCareerType = activeCt,
                activeCareerName = activeName,
                activeCatalog = activeCat,
                albumList = albumList,
                careers = careers,
                albumDetails = albumDetails,
                observedCatalogs = observed,
                studyAlbumList = studyAlbumList,
                activeSchoolStage = activeSchoolStage,
                activeSchoolGrade = activeSchoolGrade,
                activeSchoolName = activeSchoolName,
                activeGradeName = activeGradeName,
                activeStudyCatalog = activeStudyCat,
            )
            if (fromFatigue) {
                fatigueCardAllClearUntilMs = nowMs + 30 * 60_000L
                log("🎴 疲劳后刷纪念册：$reason，30 分钟内退回原模式继续")
                return null
            }
            val targetMode = CardCollectPolicy.resolveAfterDoneMode(config.cardAfterDone, config.cardPrevMode)
            if (targetMode != "notify") {
                if (onCardDone(targetMode, modeEpoch, reason)) return "card-switched:$targetMode"
            }
            val incident = "done_${track.key}_${config.cardCareer}_${config.cardSchoolStage}_${config.cardSchoolGrade}"
            alerts.set(Alerts.CARD_DONE, "$reason（已保持当前状态，可切回日常模式或更换目标继续收集）", Alerts.Level.INFO, incident = incident)
            log("🎉 纪念册模式：$reason")
            view.noteActivity("idle", reason)
            onStatusChanged("纪念册已集齐")
            arm(30 * 60_000L, "card-done")
            return "card-done"
        }

        // —— A. 学习成长纪念册轨道（`study` 独占，或 `both` 优先执行） ——
        var studyOutcome: StudyCardStepOutcome? = null
        if (track.includesStudy) {
            val out = runStudyCardCollectStep(
                snap = snap,
                fromFatigue = fromFatigue,
                maxDurSec = maxDurSec,
                nowMs = nowMs,
                studyAlbumList = studyAlbumList,
                workAlbumList = albumList,
                careers = careers,
                albumDetails = albumDetails,
            )
            studyOutcome = out
            when (out) {
                is StudyCardStepOutcome.Started -> return out.state
                is StudyCardStepOutcome.AllComplete -> {
                    if (track == CardCollectPolicy.Track.STUDY) {
                        return handleAllComplete(
                            activeCt = 0L,
                            activeName = "",
                            activeCat = null,
                            reason = out.reason,
                            activeSchoolStage = out.stage,
                            activeSchoolGrade = out.grade,
                            activeSchoolName = out.schoolName,
                            activeGradeName = out.gradeName,
                            activeStudyCat = out.catalog,
                        )
                    }
                    log("🎓 双轨纪念册：${out.reason}，无缝转刷职业纪念卡")
                }
                is StudyCardStepOutcome.Blocked -> {
                    if (track == CardCollectPolicy.Track.STUDY) {
                        view.cardSnapshot = buildCardProgressSnapshot(
                            nowMs = nowMs,
                            phase = "blocked",
                            reason = out.reason,
                            activeCareerType = 0L,
                            activeCareerName = "",
                            activeCatalog = null,
                            albumList = albumList,
                            careers = careers,
                            albumDetails = albumDetails,
                            studyAlbumList = studyAlbumList,
                            activeSchoolStage = out.stage,
                            activeSchoolGrade = out.grade,
                            activeSchoolName = out.schoolName,
                            activeGradeName = out.gradeName,
                            activeStudyCatalog = out.catalog,
                        )
                        if (fromFatigue) {
                            log("🎓 疲劳后刷学习纪念册暂退回原模式：${out.reason}")
                            return null
                        }
                        log("⏸ 纪念册模式（学习）暂缓：${out.reason}")
                        view.noteActivity("waiting", out.reason.take(40))
                        arm(60_000L, "card-blocked")
                        return "card-blocked:${out.reason}"
                    }
                    log("🎓 双轨纪念册：学习暂缓（${out.reason}），转刷职业纪念卡")
                }
            }
        }

        // —— B. 打工职业纪念卡轨道（`work` 独占，或 `both` 在学习完成/暂缓后接管） ——
        if (careers.isEmpty()) {
            if (fromFatigue) return null
            val reason = "未检测到已解锁职业，无法收集职业纪念卡"
            view.cardSnapshot = buildCardProgressSnapshot(nowMs, "blocked", reason, 0L, "", null, albumList, careers, albumDetails, studyAlbumList = studyAlbumList)
            view.noteActivity("waiting", reason)
            arm(5 * 60_000L, "card-no-career")
            return "card-blocked:$reason"
        }

        // 强约束雇大号前置检查：大号不可雇且不放行时立即按原联动策略等待，绝不提前烧刷新券
        var strictTarget: Pair<String, String>? = null
        var strictCaps: Map<Int, Int> = emptyMap()
        val strictMain = effectiveStrictWorkMainUin()
        if (strictMain != null) {
            when (val chk = resolveStrictLinkedHire(strictMain, null)) {
                is StrictHireCheck.Ready -> {
                    strictTarget = chk.uin to chk.petId
                    strictCaps = chk.bonusCaps
                }
                is StrictHireCheck.Busy -> if (chk.isCappedToday && config.linkConfig.workCapFallback) {
                    noteStrictWorkCapFallback(strictMain, chk.reason)
                } else {
                    return if (fromFatigue) null else handleStrictWorkUnavailable(strictMain, chk, snap)
                }
                is StrictHireCheck.NetworkError -> {
                    return if (fromFatigue) null else handleStrictWorkUnavailable(strictMain, chk, snap)
                }
            }
        }
        val hiredPetIdForCatalog = strictTarget?.second.orEmpty()
        val cardCfg = config.cardCollectConfig
        val cardCtx = CardCollectPolicy.Context(
            withHire = hiredPetIdForCatalog.isNotEmpty() || config.effectiveAutoHireFriend,
            maxDurationSec = maxDurSec,
        )
        val observed = LinkedHashMap<Long, V2701WorkCatalog>()

        fun fetchWorkCatalog(ct: Long, forceFresh: Boolean = false): V2701WorkCatalog? {
            if (!forceFresh && hiredPetIdForCatalog.isEmpty()) {
                snap.v2701WorkCatalogs[ct]?.takeIf { it.offers.isNotEmpty() }?.let { cached ->
                    view.v2701Enabled = true
                    if (cached.albumId.isNotEmpty()) noteCardAlbumId(ct, cached.albumId)
                    observed[ct] = cached
                    return cached
                }
            }
            val loaded = PetResult.read { service.outdoorV2701.workCatalog(ct, hiredPetIdForCatalog) }.getOrNull()
                ?.takeIf { it.offers.isNotEmpty() }
                ?: return null
            view.v2701Enabled = true
            view.noteV2701Catalog(loaded.freeRefreshLeft, loaded.refreshTicketCount)
            if (loaded.albumId.isNotEmpty()) noteCardAlbumId(ct, loaded.albumId)
            observed[ct] = loaded
            return loaded
        }

        fun runSessionWithCare(ct: Long, initialCat: V2701WorkCatalog): CardCollectPolicy.SessionResult {
            var cur = initialCat
            val firstSel = CardCollectPolicy.selectBest(cur.offers, cardCfg, cardCtx)
            if (firstSel.ownerNeedCare) {
                val needStamina = cur.offers.filter { !it.isSick && it.staminaCost > 0L }.minOfOrNull { it.staminaCost.toInt() } ?: 0
                val needClean = cur.offers.filter { !it.isSick && it.cleanCost > 0L }.minOfOrNull { it.cleanCost.toInt() } ?: 0
                ensurePreTaskCare(
                    taskName = "纪念册委托",
                    snap = snap,
                    estStaminaCost = needStamina,
                    estCleanCost = needClean,
                    currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                    currentClean = view.values?.clean?.toInt() ?: snap.clean,
                    forceServerCare = true,
                )
                fetchWorkCatalog(ct, forceFresh = true)?.let { cur = it }
            }
            val res = CardCollectPolicy.runCareerSession(
                initial = cur,
                cfg = cardCfg,
                ctx = cardCtx,
                refresh = { useTicket ->
                    when (val r = PetResult.write { service.outdoorV2701.refreshWorkOffers(ct, useTicket, hiredPetIdForCatalog) }) {
                        is PetResult.Ok -> {
                            view.noteV2701Catalog(r.value.freeRefreshLeft, r.value.refreshTicketCount)
                            daily.noteWorkRefresh(useTicket)
                            if (r.value.albumId.isNotEmpty()) noteCardAlbumId(ct, r.value.albumId)
                            observed[ct] = r.value
                            WorkOfferPolicy.RefreshOutcome.Ok(r.value)
                        }
                        is PetResult.Rejected -> WorkOfferPolicy.RefreshOutcome.Rejected(r.code, r.message)
                        else -> WorkOfferPolicy.RefreshOutcome.Unverified(r.describe())
                    }
                },
                delayBeforeRefresh = { v2701Sleep(WorkOfferPolicy.refreshDelayMs()) },
            )
            if (res.stepsDone > 0 && hiredPetIdForCatalog.isEmpty()) {
                catalogReader.updateV2701WorkCache(ct, res.finalCatalog, currentOwnerKey())
            }
            observed[ct] = res.finalCatalog
            return res
        }

        fun handleWorkComplete(activeCt: Long, activeName: String, activeCat: V2701WorkCatalog?, workDoneMsg: String): String? {
            val studyBlk = studyOutcome as? StudyCardStepOutcome.Blocked
            if (track == CardCollectPolicy.Track.BOTH && studyBlk != null) {
                val why = "职业纪念卡已集齐，但学习纪念册暂缓：${studyBlk.reason}"
                view.cardSnapshot = buildCardProgressSnapshot(
                    nowMs = nowMs,
                    phase = "blocked",
                    reason = why,
                    activeCareerType = activeCt,
                    activeCareerName = activeName,
                    activeCatalog = activeCat,
                    albumList = albumList,
                    careers = careers,
                    albumDetails = albumDetails,
                    observedCatalogs = observed,
                    studyAlbumList = studyAlbumList,
                    activeSchoolStage = studyBlk.stage,
                    activeSchoolGrade = studyBlk.grade,
                    activeSchoolName = studyBlk.schoolName,
                    activeGradeName = studyBlk.gradeName,
                    activeStudyCatalog = studyBlk.catalog,
                )
                if (fromFatigue) return null
                log("⏸ 纪念册模式暂缓：$why")
                view.noteActivity("waiting", why.take(40))
                arm(60_000L, "card-blocked")
                return "card-blocked:$why"
            }
            val finalMsg = if (track == CardCollectPolicy.Track.BOTH) {
                "学习纪念册与职业纪念卡已全部集齐"
            } else {
                workDoneMsg
            }
            val studyDone = studyOutcome as? StudyCardStepOutcome.AllComplete
            return handleAllComplete(
                activeCt = activeCt,
                activeName = activeName,
                activeCat = activeCat,
                reason = finalMsg,
                observed = observed,
                activeSchoolStage = studyDone?.stage ?: 0,
                activeSchoolGrade = studyDone?.grade ?: 0,
                activeSchoolName = studyDone?.schoolName.orEmpty(),
                activeGradeName = studyDone?.gradeName.orEmpty(),
                activeStudyCat = studyDone?.catalog,
            )
        }

        var chosenCareer = 0L
        var chosenCareerName = ""
        var chosenCatalog: V2701WorkCatalog? = null
        var chosenOffer: V2701WorkOffer? = null
        var isUncollectedTarget = false
        var refreshSummary = ""
        var blockedReason = ""
        var blockedByStrictHiree = false

        if (config.cardCareer > 0L) {
            val ct = config.cardCareer
            val meta = careers[ct]
            val name = meta?.majorName ?: CareerNode.majorCareerName(ct.toInt())
            val cat = fetchWorkCatalog(ct)
            if (cat == null) {
                blockedReason = "未读到「$name」的新版委托目录（v2701），稍后重试"
            } else {
                val agg = aggregateCareer(albumList, meta, ct, cat, albumDetails)
                val resolvedName = CardCollectPolicy.resolveMajorCareerName(
                    careerType = ct,
                    sectionName = agg.sectionName,
                    treeColumnName = meta?.treeColumnName.orEmpty(),
                    tierName = cat.careerName.ifBlank { meta?.tierName.orEmpty() },
                    careerLevel = maxOf(meta?.careerLevel ?: 0, cat.careerLevel),
                )
                if (agg.isComplete && cat.offers.none { it.needsCardCollect }) {
                    val doneMsg = "「$resolvedName」（${agg.collected}/${agg.total}）职业纪念卡已全部集齐"
                    return handleWorkComplete(ct, resolvedName, cat, doneMsg)
                }
                val session = runSessionWithCare(ct, cat)
                chosenCareer = ct
                chosenCareerName = resolvedName
                chosenCatalog = session.finalCatalog
                chosenOffer = session.chosen
                isUncollectedTarget = session.isUncollectedTarget
                if (session.freeRefreshUsed > 0 || session.ticketRefreshUsed > 0) {
                    refreshSummary = "免费刷新 ${session.freeRefreshUsed} 次、刷新券 ${session.ticketRefreshUsed} 张 → "
                }
                if (chosenOffer == null) {
                    blockedReason = when (val act = session.action) {
                        is CardCollectPolicy.StepAction.NeedCare -> act.reason
                        is CardCollectPolicy.StepAction.NoneAvailable -> {
                            if (strictTarget != null && (act.hireeNeedCare || act.unplayableBoard)) blockedByStrictHiree = true
                            act.reason
                        }
                        else -> "当前「$chosenCareerName」没有满足条件的打工委托"
                    }
                }
            }
        } else {
            // 不指定职业：跳过已确认 100% 集齐精确单卡的职业线，粘性优先上次职业，命中首张未集齐单立即早停
            val orderedTypes = buildList {
                if (cardLastCareerType > 0L && cardLastCareerType in careers) add(cardLastCareerType)
                careers.keys.forEach { if (it != cardLastCareerType) add(it) }
            }
            data class FullBoardCand(
                val ct: Long,
                val name: String,
                val cat: V2701WorkCatalog,
                val missingInAlbum: Int,
            )
            val fullBoardCands = ArrayList<FullBoardCand>()
            var checkedCareers = 0
            var completeCareers = 0

            for (ct in orderedTypes) {
                val meta = careers[ct]
                val knownAlbumId = view.cardAlbumIds[ct].orEmpty()
                if (knownAlbumId.isNotEmpty()) {
                    val preAgg = aggregateCareer(albumList, meta, ct, null, albumDetails)
                    if (preAgg.isComplete) {
                        checkedCareers++
                        completeCareers++
                        continue
                    }
                }
                val cat = fetchWorkCatalog(ct) ?: continue
                checkedCareers++
                val agg = aggregateCareer(albumList, meta, ct, cat, albumDetails)
                val resolvedName = CardCollectPolicy.resolveMajorCareerName(
                    careerType = ct,
                    sectionName = agg.sectionName,
                    treeColumnName = meta?.treeColumnName.orEmpty(),
                    tierName = cat.careerName.ifBlank { meta?.tierName.orEmpty() },
                    careerLevel = maxOf(meta?.careerLevel ?: 0, cat.careerLevel),
                )
                if (agg.isComplete && cat.offers.none { it.needsCardCollect }) {
                    completeCareers++
                    continue
                }
                var curCat = cat
                var sel = CardCollectPolicy.selectBest(curCat.offers, cardCfg, cardCtx)
                if (sel.ownerNeedCare) {
                    val needStamina = curCat.offers.filter { !it.isSick && it.staminaCost > 0L }.minOfOrNull { it.staminaCost.toInt() } ?: 0
                    val needClean = curCat.offers.filter { !it.isSick && it.cleanCost > 0L }.minOfOrNull { it.cleanCost.toInt() } ?: 0
                    ensurePreTaskCare(
                        taskName = "纪念册委托",
                        snap = snap,
                        estStaminaCost = needStamina,
                        estCleanCost = needClean,
                        currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                        currentClean = view.values?.clean?.toInt() ?: snap.clean,
                        forceServerCare = true,
                    )
                    fetchWorkCatalog(ct, forceFresh = true)?.let { refreshed ->
                        curCat = refreshed
                        sel = CardCollectPolicy.selectBest(curCat.offers, cardCfg, cardCtx)
                    }
                }
                if (sel.isUncollectedTarget && sel.offer != null) {
                    chosenCareer = ct
                    chosenCareerName = resolvedName
                    chosenCatalog = curCat
                    chosenOffer = sel.offer
                    isUncollectedTarget = true
                    break
                }
                if (sel.offer != null) {
                    val missingAlb = if (agg.total > 0) agg.missingCount else Int.MAX_VALUE
                    fullBoardCands += FullBoardCand(ct, resolvedName, curCat, missingAlb)
                } else {
                    if (strictTarget != null && (sel.hireeNeedCare || sel.unplayableBoard)) blockedByStrictHiree = true
                    if (blockedReason.isEmpty()) blockedReason = sel.reason
                }
            }

            if (chosenOffer == null) {
                if (fullBoardCands.isEmpty() && checkedCareers > 0 && completeCareers == checkedCareers) {
                    val allAgg = CardCollectPolicy.aggregateAllCareers(albumList, albumDetails)
                    val doneMsg = "全部 $completeCareers 个已解锁职业纪念卡均已集齐" +
                        (allAgg.takeIf { it.total > 0 }?.let { "（全职业图鉴 ${it.collected}/${it.total}）" }.orEmpty())
                    return handleWorkComplete(0L, "", null, doneMsg)
                }
                // 所有未满图鉴职业当前 4 张委托均已集齐 → 挑首个未满职业执行换池（免费刷新 → 刷新券 → 最短一趟）
                val cand = fullBoardCands.minByOrNull { c ->
                    when {
                        c.ct == cardLastCareerType -> -1
                        else -> c.missingInAlbum
                    }
                }
                if (cand != null) {
                    val session = runSessionWithCare(cand.ct, cand.cat)
                    chosenCareer = cand.ct
                    chosenCareerName = cand.name
                    chosenCatalog = session.finalCatalog
                    chosenOffer = session.chosen
                    isUncollectedTarget = session.isUncollectedTarget
                    if (session.freeRefreshUsed > 0 || session.ticketRefreshUsed > 0) {
                        refreshSummary = "免费刷新 ${session.freeRefreshUsed} 次、刷新券 ${session.ticketRefreshUsed} 张 → "
                    }
                    if (chosenOffer == null && blockedReason.isEmpty()) {
                        blockedReason = when (val act = session.action) {
                            is CardCollectPolicy.StepAction.NeedCare -> act.reason
                            is CardCollectPolicy.StepAction.NoneAvailable -> act.reason
                            else -> "当前暂无可接职业纪念卡委托"
                        }
                    }
                }
            }
        }

        val offer = chosenOffer
        if (offer == null) {
            val why = blockedReason.ifBlank { "当前暂无满足条件的纪念册委托" }
            if (blockedByStrictHiree && strictTarget != null && !fromFatigue) {
                return handleStrictWorkUnavailable(
                    strictTarget.first,
                    StrictHireCheck.Busy(why, isCappedToday = false),
                    snap,
                )
            }
            view.cardSnapshot = buildCardProgressSnapshot(
                nowMs = nowMs,
                phase = "blocked",
                reason = why,
                activeCareerType = chosenCareer,
                activeCareerName = chosenCareerName,
                activeCatalog = chosenCatalog,
                albumList = albumList,
                careers = careers,
                albumDetails = albumDetails,
                observedCatalogs = observed,
                studyAlbumList = studyAlbumList,
            )
            if (fromFatigue) {
                log("🎴 疲劳后刷纪念册暂退回原模式：$why")
                return null
            }
            log("⏸ 纪念册模式暂缓：$why")
            view.noteActivity("waiting", why.take(40))
            arm(60_000L, "card-blocked")
            return "card-blocked:$why"
        }

        cardLastCareerType = chosenCareer
        val prefix = if (fromFatigue) "疲劳后刷纪念册" else "纪念册模式"
        val phase = if (isUncollectedTarget) "collecting" else "rotating"
        val cardProg = if (offer.collect.maxCount > 0) offer.cardProgressLabel else "图鉴未满"
        val reason = "$prefix[$chosenCareerName]：${refreshSummary}" +
            if (isUncollectedTarget) {
                "选未集齐「${offer.name}」（$cardProg · ${offer.durationMin}分 · ${cardCfg.strategy.label}）"
            } else {
                "当前4单已集齐，做最短「${offer.name}」（${offer.durationMin}分）换池"
            }
        view.cardSnapshot = buildCardProgressSnapshot(
            nowMs = nowMs,
            phase = phase,
            reason = reason,
            activeCareerType = chosenCareer,
            activeCareerName = chosenCareerName,
            activeCatalog = chosenCatalog,
            albumList = albumList,
            careers = careers,
            albumDetails = albumDetails,
            observedCatalogs = observed,
            studyAlbumList = studyAlbumList,
        )
        val d = Decision(
            kind = Kind.WORK,
            detail = offer.name,
            reason = reason,
            sub = 0L,
            cause = if (fromFatigue) "疲劳纪念册·${chosenCareerName}" else "纪念册·${chosenCareerName}",
            v2701EventId = offer.eventId,
        )
        activeStep = null
        daily.noteDecision(d.kind.name, d.cause)
        view.lastDecision = "${d.kind} ${d.detail}".trim()
        log("🎴 $reason → 开工「${offer.name}」（eventId=${offer.eventId}）")
        return startMain(
            d = d,
            snap = snap,
            strictHireTarget = strictTarget,
            strictBonusCaps = strictCaps,
            preResolvedV2701Work = chosenCareer to offer,
        )
    }

    /**
     * v2701 打工委托选单与自动刷新（仅在通过强约束雇大号闸门后调用）。
     * - 未雇佣好友且本轮 `buildSnapshot` 已现读该职业 `0x9fc2_0` 时直接复用（0 重复读包）；雇人时必带 `hiredPetId` 现读；
     * - 补齐非冲榜午夜不跨 0 点 `maxDurationSec` 与冲榜周日跨零点卡分 `crossMidnight`/`minDurationSec`；
     * - 最优排班不再将旧版固定 `45m/240m` 当作硬刷单条件，避免在动态 4 委托体系下白烧刷新券；
     * - 刷新后同步回写 `catalogReader.updateV2701WorkCache`；被时间/跨零点/照顾条件挡住时返回 `Blocked`，绝不违规降级旧版 `startWork`。
     */
    private fun resolveV2701WorkOffer(
        careerType: Long,
        hiredPetId: String,
        snap: Snapshot? = null,
        raw: SceneOption? = null,
        d: Decision = Decision(Kind.WORK, "", ""),
    ): V2701ResolveResult<V2701WorkOffer> {
        val loaded = (if (hiredPetId.isEmpty()) {
            snap?.v2701WorkCatalogs?.get(careerType)?.takeIf { it.offers.isNotEmpty() }
        } else null) ?: PetResult.read { service.outdoorV2701.workCatalog(careerType, hiredPetId) }.getOrNull()
        if (loaded == null || loaded.offers.isEmpty()) {
            val knownV2701 = raw?.v2701EventId?.isNotEmpty() == true ||
                d.v2701EventId.isNotEmpty() ||
                snap?.v2701WorkCatalogs?.isNotEmpty() == true ||
                view.v2701Enabled
            return if (hiredPetId.isNotEmpty() && knownV2701) {
                V2701ResolveResult.Blocked("雇佣好友的 v2701 打工委托目录为空", hireUnplayable = true)
            } else if (raw?.v2701EventId?.isNotEmpty() == true || d.v2701EventId.isNotEmpty()) {
                V2701ResolveResult.Blocked("v2701 打工委托目录为空，稍后重试")
            } else {
                V2701ResolveResult.NotSupported
            }
        }
        var initial: V2701WorkCatalog = loaded
        view.noteV2701Catalog(initial.freeRefreshLeft, initial.refreshTicketCount)
        val nowMs = System.currentTimeMillis()
        val rankFinaleLockout = config.rankMode && run {
            val monday = RankPlanner.resolveTargetWeekMonday(config.rankTargetWeekMonday, nowMs)
            val sunday = java.time.LocalDate.ofEpochDay(monday + 6L)
            val zone = java.time.ZoneId.systemDefault()
            val today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            if (today < sunday) false else {
                val lockMs = sunday.atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
                lockMs - nowMs < 30 * 60_000L
            }
        }
        val maxDurSec = effectiveV2701MaxDurSec(d, nowMs)
        val isGoldGoalMode = !config.rankMode && (
            (config.solverMode && config.autoGoal == AutoGoal.GOLD) ||
                (config.presetMode && config.presetSchedule == io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_GOLD_SAFE) ||
                d.cause == "开职业·赚钱"
            )
        val isPointsGoalMode = !config.rankMode && (
            (config.solverMode && config.autoGoal == AutoGoal.POINTS) ||
                (config.presetMode && config.presetSchedule == io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_POINTS_SAFE) ||
                config.workFirst ||
                d.cause == "开职业·积累工分"
            )
        val goalOverride = when {
            !config.workRefreshOn && !config.rankMode && (config.mode == "auto" || config.mode == "preset" || config.workFirst) -> when {
                isPointsGoalMode -> WorkOfferPolicy.Strategy.POINTS_HR
                isGoldGoalMode -> WorkOfferPolicy.Strategy.NET_GOLD_HR
                else -> null
            }
            // 主页选了「金币优先」但设置里残留了之前冲工分留下的 points_hr 委托策略时，自动切回净时薪金币，防止选单目标打架
            isGoldGoalMode && config.workOfferConfig.strategy == WorkOfferPolicy.Strategy.POINTS_HR ->
                WorkOfferPolicy.Strategy.NET_GOLD_HR
            // 主页选了「工分优先」但设置仍是默认的 net_gold_hr 时，自动切到时薪工分
            isPointsGoalMode && config.workOfferConfig.strategy == WorkOfferPolicy.Strategy.NET_GOLD_HR ->
                WorkOfferPolicy.Strategy.POINTS_HR
            else -> null
        }
        val stepDur = activeStep?.takeIf { it.kind == StepKind.WORK }?.dur ?: 0
        val isPreset4h = config.presetMode && config.presetSchedule == io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_WORK_4H
        val ctx = WorkOfferPolicy.Context(
            withHire = hiredPetId.isNotEmpty(),
            // 动态委托无固定时长档：最优排班与自定义排班均用软偏好（不白烧刷新券），4h 低频挂机直接偏好最长可完成委托
            requiredDurationMin = 0,
            preferredDurationMin = when {
                config.presetMode -> 0
                stepDur > 0 -> stepDur
                else -> 0
            },
            preferLongest = isPreset4h,
            crossMidnight = d.crossMidnight,
            minDurationSec = d.minDurationSec,
            maxDurationSec = maxDurSec,
            inRankMode = config.rankMode,
            rankFinaleLockout = rankFinaleLockout,
            fatigueMinutesToday = daily.fatigueMinutes(),
            goalOverrideStrategy = goalOverride,
        )
        // 若所有委托都因体力/清洁门槛暂时不可接，先按服务端强制照顾目标补给后重读一次目录，再跑选单/刷新
        if (snap != null && WorkOfferPolicy.selectBest(initial.offers, config.workOfferConfig, ctx).ownerNeedCare) {
            val needStamina = initial.offers.filter { !it.isSick && it.staminaCost > 0L }.minOfOrNull { it.staminaCost.toInt() } ?: 0
            val needClean = initial.offers.filter { !it.isSick && it.cleanCost > 0L }.minOfOrNull { it.cleanCost.toInt() } ?: 0
            ensurePreTaskCare(
                taskName = "v2701 打工委托",
                snap = snap,
                estStaminaCost = needStamina,
                estCleanCost = needClean,
                currentStamina = view.values?.hunger?.toInt() ?: snap.stamina,
                currentClean = view.values?.clean?.toInt() ?: snap.clean,
                forceServerCare = true,
            )
            PetResult.read { service.outdoorV2701.workCatalog(careerType, hiredPetId) }.getOrNull()?.let { refreshed ->
                if (refreshed.offers.isNotEmpty()) {
                    initial = refreshed
                    view.noteV2701Catalog(initial.freeRefreshLeft, initial.refreshTicketCount)
                }
            }
        }
        val session = WorkOfferPolicy.runSession(
            initial = initial,
            cfg = config.workOfferConfig,
            ctx = ctx,
            refresh = { useTicket ->
                when (val r = PetResult.write { service.outdoorV2701.refreshWorkOffers(careerType, useTicket, hiredPetId) }) {
                    is PetResult.Ok -> {
                        view.noteV2701Catalog(r.value.freeRefreshLeft, r.value.refreshTicketCount)
                        daily.noteWorkRefresh(useTicket)
                        WorkOfferPolicy.RefreshOutcome.Ok(r.value)
                    }
                    is PetResult.Rejected -> WorkOfferPolicy.RefreshOutcome.Rejected(r.code, r.message)
                    else -> WorkOfferPolicy.RefreshOutcome.Unverified(r.describe())
                }
            },
            delayBeforeRefresh = { v2701Sleep(WorkOfferPolicy.refreshDelayMs()) },
        )
        if (session.stepsDone > 0 && hiredPetId.isEmpty()) {
            catalogReader.updateV2701WorkCache(careerType, session.finalCatalog, currentOwnerKey())
        }
        if (session.chosen != null || session.freeRefreshUsed > 0 || session.ticketRefreshUsed > 0 || session.refreshFailed) {
            val strategyLabel = WorkOfferPolicy.effectiveStrategy(config.workOfferConfig, ctx).label
            val refreshNote = if (session.freeRefreshUsed > 0 || session.ticketRefreshUsed > 0) {
                "免费刷新 ${session.freeRefreshUsed} 次、刷新券 ${session.ticketRefreshUsed} 张 → "
            } else {
                "按${strategyLabel}择优 → "
            }
            val actionReason = when (val act = session.action) {
                is WorkOfferPolicy.StepAction.Pick -> act.reason
                is WorkOfferPolicy.StepAction.NeedCare -> act.reason
                is WorkOfferPolicy.StepAction.NoneAvailable -> act.reason
                else -> ""
            }
            val stopDetail = when {
                session.refreshFailed -> "（${session.failureReason}）"
                actionReason.isNotEmpty() -> " · $actionReason"
                else -> ""
            }
            log(
                "🔄 v2701 委托选单：$refreshNote" +
                    (session.chosen?.let {
                        "选中「${it.name}」（${it.qualityLabel}/${it.durationMin}分/金${if (ctx.withHire) it.goldTotal else it.goldBase}/工分${it.workCredit}）"
                    } ?: "无可选单") +
                    stopDetail,
            )
        }
        val chosen = session.chosen ?: run {
            val act = session.action
            val isUnplayable = (act as? WorkOfferPolicy.StepAction.NoneAvailable)?.unplayableBoard == true
            val isOwnerCare = act is WorkOfferPolicy.StepAction.NeedCare
            val reason = when (act) {
                is WorkOfferPolicy.StepAction.NeedCare -> act.reason
                is WorkOfferPolicy.StepAction.NoneAvailable -> act.reason
                else -> "当前无满足条件的 v2701 打工委托"
            }
            return V2701ResolveResult.Blocked(
                reason = reason,
                waitMs = if (maxDurSec in 1L..30 * 60L) (maxDurSec * 1000L).coerceAtMost(5 * 60_000L) else 60_000L,
                hireUnplayable = hiredPetId.isNotEmpty() && isUnplayable && !isOwnerCare,
            )
        }
        return V2701ResolveResult.Selected(chosen)
    }

    /**
     * 普通自动雇佣下的 v2701 打工委托解析（与 [startWorkWalking] 保持同一铁律：雇佣只是加成，绝不能把开工堵死）：
     * - 依次尝试候选好友的 `0x9fc2_0(career, hiredPetId)`（最多探测 3 位）；
     * - 若某位好友因宠物需照顾/状态异常导致 4 张委托全部不可执行（`hireUnplayable == true`），不烧刷新券、记入 5 分钟短冷却并顺延下一位好友；
     * - 若候选好友均不可随行，则自动退回独自打工（`hiredPetId = ""`），并把最终生效的 [HirePlan]（或 `null`）透传给 [startWorkWalking]。
     */
    private fun resolveV2701WorkOfferWithHireFallback(
        targetCareer: Long,
        initialPlan: HirePlan?,
        hireTarget: io.github.juwanhwang.autoqqpet.pet.JobInfo?,
        snap: Snapshot,
        raw: SceneOption,
        d: Decision,
    ): Pair<V2701ResolveResult<V2701WorkOffer>, HirePlan?> {
        if (initialPlan == null || initialPlan.candidates.isEmpty()) {
            return resolveV2701WorkOffer(targetCareer, "", snap, raw, d) to null
        }
        val tried = LinkedHashSet<String>(cooledDownUnplayableHireUins())
        val queue = ArrayList(initialPlan.candidates)
        var idx = 0
        var extraLoaded = false
        var probed = 0
        val maxHireProbes = 3
        while (probed < maxHireProbes) {
            val cand = when {
                idx < queue.size -> queue[idx++]
                !extraLoaded -> {
                    extraLoaded = true
                    val more = HirePolicy.rankedHireable(
                        service, policy, service.selfUin(), log = log,
                        targetCareer = hireTarget?.careerType ?: targetCareer,
                        targetDurationMin = hireTarget?.durationMin ?: 0,
                        exclude = tried,
                        maxCollect = maxHireProbes,
                    )
                    queue.addAll(more)
                    if (idx < queue.size) queue[idx++] else null
                }
                else -> null
            } ?: break
            if (!tried.add(cand.uin)) continue
            probed++
            when (val wr = resolveV2701WorkOffer(targetCareer, cand.petId, snap, raw, d)) {
                is V2701ResolveResult.Selected -> {
                    val reused = initialPlan.active == (cand.uin to cand.petId)
                    val remaining = buildList {
                        add(cand)
                        for (j in idx until queue.size) add(queue[j])
                    }
                    return wr to HirePlan(remaining, if (reused) initialPlan.active else null)
                }
                V2701ResolveResult.NotSupported -> return wr to initialPlan
                is V2701ResolveResult.Blocked -> {
                    if (!wr.hireUnplayable) {
                        return wr to initialPlan
                    }
                    markHireUnplayableV2701(cand.uin)
                    if (initialPlan.active == (cand.uin to cand.petId)) {
                        policy?.clearActiveHire()
                    }
                    log("🤝 雇佣 ${cand.uin} 的打工委托不可执行（${wr.reason}），跳过该好友")
                }
            }
        }
        log("🤝 当前可雇好友的委托均暂不可执行，改为自己直接开工")
        return resolveV2701WorkOffer(targetCareer, "", snap, raw, d) to null
    }

    /**
     * v2701 加速沙漏规划与执行（复用 `0x975f_1` 原始字节，与普通加成道具熔断桶完全隔离）。
     * 绝不加速非本模块任务、被好友雇佣打工或冒险/PK；成功加速后回读 `0x975f_1` 更新 `pend.end` 与 `deducted_sec`。
     */
    private fun maybeUseHourglass(
        sid: String,
        tag: String,
        isMine: Boolean,
        hiredNow: Boolean,
        remainingSec: Long,
        durationSec: Long,
        startSec: Long,
        baseDeductedSec: Long,
        initialProgressRaw: ByteArray?,
        offerFatigued: Boolean = false,
    ): HourglassRunResult? {
        if (sid.isEmpty() || (tag != "work" && tag != "study")) return null
        val hgCfg = config.hourglassConfig
        val familyHint = if (tag == "study") ItemFamily.STUDY else ItemFamily.WORK
        val raw = initialProgressRaw ?: run {
            if (!config.hourglassOn) return null
            PetResult.read { service.story.progressRaw(sid) }.getOrNull()
        } ?: return null

        val stocks = OutdoorV2701Parser.progressHourglasses(raw, familyHint)
        if (stocks.isNotEmpty()) {
            view.noteV2701Hourglasses(stocks)
            stocks.forEach { st ->
                if (st.hasRecover || st.recoverEndTsSec > 0L) {
                    daily.noteRecoverableHourglass(st.familyId, st.itemId)
                }
            }
        }
        if (!config.hourglassOn) return null
        if (stocks.isEmpty()) {
            val skipKey = "$sid:empty"
            if (lastHourglassSkipLogKey != skipKey) {
                lastHourglassSkipLogKey = skipKey
                log("⏳ 加速沙漏暂未触发：当前进度包中无可用沙漏库存（或旧版故事无沙漏入口）")
            }
            return null
        }

        val now0 = System.currentTimeMillis()
        val timing0 = OutdoorV2701Parser.progressTiming(raw)
        val curRemaining = timing0?.resolveRemainingSec(now0)?.takeIf { it > 0L } ?: remainingSec
        val serverFatigued = offerFatigued ||
            (daily.pendingId() == sid && daily.pendingFatigued()) ||
            view.payTired ||
            daily.count(KEY_PAY_TIRED_NOW) > 0
        val fatigueBeforeTask = daily.fatigueMinutesExcluding(sid)
        val taskDurMin = when {
            durationSec > 0L -> ((durationSec + 59L) / 60L).toInt()
            daily.pendingId() == sid -> ((daily.pendingDurationSec() + 59L) / 60L).toInt()
            else -> 0
        }
        val ctx = HourglassPolicy.TaskContext(
            taskKind = tag,
            isMine = isMine,
            hiredNow = hiredNow,
            remainingSec = curRemaining,
            usedInTask = daily.pendingHourglassUsed(),
            inRankMode = config.rankMode,
            serverFatigued = serverFatigued,
            fatigueMinutesBeforeTask = fatigueBeforeTask,
            taskDurationMin = taskDurMin,
            nowSec = now0 / 1000L,
            knownRecoverableKeys = daily.knownRecoverableHourglasses(),
        )
        val plan = HourglassPolicy.plan(stocks, hgCfg, ctx)
        if (plan.isEmpty) {
            val reason = plan.skippedReason.ifBlank { "未满足加速触发条件" }
            val skipKey = "$sid:$reason"
            if (lastHourglassSkipLogKey != skipKey) {
                lastHourglassSkipLogKey = skipKey
                log("⏳ 加速沙漏：$reason")
            }
            return null
        }

        var totalUsed = 0
        var totalSaved = 0L
        for (step in plan.steps) {
            val exec = HourglassPolicy.executeBatch(
                stock = step.stock,
                count = step.count,
                send = { fam, itemId, cnt ->
                    when (val r = PetResult.write { service.item.use(fam, sid, itemId, count = cnt) }) {
                        is PetResult.Ok -> HourglassPolicy.UseOutcome.Ok
                        is PetResult.Rejected -> HourglassPolicy.UseOutcome.Rejected(r.code, r.message)
                        else -> HourglassPolicy.UseOutcome.Failed(r.describe())
                    }
                },
                sleepMs = { ms -> v2701Sleep(ms) },
                nowMs = { System.currentTimeMillis() },
                lastSendAtMs = lastHourglassSendAtMs,
            )
            if (exec.lastSentAtMs > 0L) lastHourglassSendAtMs = exec.lastSentAtMs
            totalUsed += exec.usedCount
            totalSaved += exec.expectedSavedSec
            if (exec.usedCount > 0) {
                val prefix = if (plan.fatigueDowngraded && plan.downgradeLabel.isNotEmpty()) {
                    "⏳ 加速沙漏（${plan.downgradeLabel}）"
                } else {
                    "⏳ 加速沙漏"
                }
                log("$prefix：已用「${step.stock.name.ifBlank { "id=${step.stock.itemId}" }}」×${exec.usedCount}（预计省 ${exec.expectedSavedSec}s）")
            } else if (exec.lastRejectedCode != 0 || exec.lastError.isNotEmpty()) {
                log("⏳ 加速沙漏暂未生效（code=${exec.lastRejectedCode} ${exec.lastError}），不污染普通加成道具桶")
            }
        }
        if (totalUsed <= 0) return null

        daily.noteHourglassUsed(totalUsed, totalSaved)
        val afterRaw = PetResult.read { service.story.progressRaw(sid) }.getOrNull()
        val afterStocks = if (afterRaw != null && afterRaw.isNotEmpty()) {
            OutdoorV2701Parser.progressHourglasses(afterRaw, familyHint)
        } else emptyList()
        if (afterStocks.isNotEmpty()) {
            view.noteV2701Hourglasses(afterStocks)
        }
        val now1 = System.currentTimeMillis()
        val afterTiming = afterRaw?.let { OutdoorV2701Parser.progressTiming(it) }
        val mergedDeducted = maxOf(
            baseDeductedSec + totalSaved,
            afterTiming?.deductedSec ?: 0L,
        )
        val newRemaining = when {
            afterTiming != null && afterTiming.hasRemainingField && afterTiming.remainingSec == 0L -> 0L
            afterTiming != null && afterTiming.remainingSec > 0L -> afterTiming.remainingSec
            else -> (curRemaining - totalSaved).coerceAtLeast(0L)
        }
        val newEndMs = when {
            newRemaining == 0L -> now1
            afterTiming != null -> afterTiming.resolveEndAtMs(now1)
            else -> TaskClock.endAt(startSec, durationSec, now1, newRemaining, deductedSec = mergedDeducted)
        }
        daily.updatePendingAcceleration(newEndMs, mergedDeducted, addedHourglassCount = totalUsed)
        return HourglassRunResult(
            usedCount = totalUsed,
            savedSec = totalSaved,
            newEndMs = newEndMs,
            deductedSec = mergedDeducted,
            remainingSec = newRemaining,
            finished = newRemaining == 0L,
        )
    }

    /** 雇佣计划：先试谁（已建立的复用对象，或排名第一位）；[active] 非空表示第一位是复用对象。 */
    private data class HirePlan(val candidates: List<HirePolicy.HireCandidate>, val active: Pair<String, String>?)

    private data class StartOutcome(
        val result: PetResult<io.github.juwanhwang.autoqqpet.pet.StartedStory>,
        val hired: Pair<String, String>?,
        val reuse: Boolean,
        val strictHireRejected: Boolean = false,
    )

    /**
     * 雇佣决定：雇人打工不收费（250 是 PK 请保镖的费用，与雇人无关）——每日次数上限按雇佣开工
     * 班次计，新建立与复用都算，达到上限后复用也不再雇；额度内有今天已建立的雇佣就直接复用，
     * 新雇看开关与金币留底，不按工时算回本；能不能雇先由 0x9875 说了算，派工被拒再由排名往下试。
     */
    private fun hirePlan(target: io.github.juwanhwang.autoqqpet.pet.JobInfo?): HirePlan? {
        val excludedUnplayable = cooledDownUnplayableHireUins()
        val active = policy?.activeHire()
        val v = HirePolicy.judge(config.effectiveAutoHireFriend, daily.count("hire"), config.hireMaxPerDay,
            reusable = active != null && active.first !in excludedUnplayable)
        if (!v.hire) { if (config.effectiveAutoHireFriend) log("🤝 本轮不雇佣：${v.reason}"); return null }
        if (v.reuse && active != null) {
            // 先按当前名单复检：人是早些时候挑的，名单可能已经变了（拉黑、移出白名单）——名单说不行就不再复用（2026-11-10 群友实报）
            if (policy.hireReuseAllowed(active.first, service.selfUin()) == false) {
                log("🤝 已建立的雇佣对象已被名单排除，不复用，重新挑人")
                policy.clearActiveHire()
                val v2 = HirePolicy.judge(config.effectiveAutoHireFriend, daily.count("hire"), config.hireMaxPerDay)
                if (!v2.hire) { log("🤝 本轮不雇佣：${v2.reason}"); return null }
            } else {
                val st = PetResult.read { service.friend.status(active.first, active.second) }.getOrNull()
                if (st == null || st.hireable) { log("🤝 ${v.reason}"); return HirePlan(listOf(HirePolicy.HireCandidate(active.first, active.second)), active) }
                log("🤝 已建立的雇佣对象现在不可雇（${st.reason}），不复用"); policy.clearActiveHire()
                val v2 = HirePolicy.judge(config.effectiveAutoHireFriend, daily.count("hire"), config.hireMaxPerDay)
                if (!v2.hire) { log("🤝 本轮不雇佣：${v2.reason}"); return null }
            }
        }
        val first = HirePolicy.rankedHireable(service, policy, service.selfUin(), log = log,
            targetCareer = target?.careerType ?: 0, targetDurationMin = target?.durationMin ?: 0,
            exclude = excludedUnplayable, maxCollect = 1)
        return if (first.isEmpty()) null else HirePlan(first, null)
    }

    /**
     * 打工派单（2026-11-03 用户定）：按排名从上到下逐个试着雇——状态说能雇、派工却被服务器
     * 明确拒绝（群友 ChangLe 实报：同一位好友连拒多轮、整条打工线堵死）就换下一位；
     * 排名里都试遍还雇不成，就不雇了、自己开工。雇佣只是加成，绝不能把开工堵住。
     * 只有“明确拒绝”才换人：回包未确认（可能已生效）绝不叠发第二发，照旧走核对路径。
     */
    private fun startWorkWalking(
        raw: io.github.juwanhwang.autoqqpet.pet.SceneOption,
        plan: HirePlan?,
        target: io.github.juwanhwang.autoqqpet.pet.JobInfo?,
        strictHireTarget: Pair<String, String>? = null,
        strictBonusCaps: Map<Int, Int> = emptyMap(),
        v2701Offer: V2701WorkOffer? = null,
    ): StartOutcome {
        fun dispatchWorkOnce(hired: Pair<String, String>?): PetResult<io.github.juwanhwang.autoqqpet.pet.StartedStory> =
            PetResult.write {
                if (v2701Offer != null) {
                    service.outdoorV2701.startEvent(
                        scene = Proto.SCENE_WORK,
                        eventId = v2701Offer.eventId,
                        hired = hired,
                        name = v2701Offer.name,
                    )
                } else {
                    service.story.startWork(raw, hired)
                }
            }
        if (strictHireTarget != null) {
            // 闸门 2（强约束）：只向指定大号发一发雇佣打工包，被拒绝不顺延换人、绝不降级独自开工！
            // 注意：PK 保镖与打工雇佣完全独立不共用槽位，此处绝不调用 0x9bb3_0！
            val attempt = dispatchWorkOnce(strictHireTarget)
            if (attempt is PetResult.Rejected) {
                log("🤝 强约束雇佣大号 ${strictHireTarget.first} 开工被服务器拒绝（${attempt.describe()}），不换人、绝不独自开工")
                return StartOutcome(attempt, strictHireTarget, reuse = false, strictHireRejected = true)
            }
            if (strictBonusCaps.isNotEmpty()) {
                target?.let { daily.noteBonusCaps(it.careerType, strictBonusCaps) }
            }
            return StartOutcome(attempt, strictHireTarget, reuse = false, strictHireRejected = false)
        }
        val tried = mutableSetOf<String>()
        var queue: List<HirePolicy.HireCandidate> = plan?.candidates ?: emptyList()
        var idx = 0
        var freshLoaded = plan?.active == null   // 第一位是复用对象时，排名名单还没拉
        while (true) {
            val cand: HirePolicy.HireCandidate? = when {
                idx < queue.size -> queue[idx++]
                !freshLoaded -> {
                    freshLoaded = true
                    queue = queue + HirePolicy.rankedHireable(service, policy, service.selfUin(), log = log,
                        targetCareer = target?.careerType ?: 0, targetDurationMin = target?.durationMin ?: 0,
                        exclude = tried + cooledDownUnplayableHireUins())
                    continue
                }
                else -> null   // 候选试遍 → 自己开工（最后一发）
            }
            if (cand != null) tried += cand.uin
            val attempt = dispatchWorkOnce(cand?.let { it.uin to it.petId })
            if (attempt is PetResult.Rejected && cand != null) {
                markHireUnplayableV2701(cand.uin)
                if (plan?.active == (cand.uin to cand.petId)) {
                    policy?.clearActiveHire()
                }
                log("🤝 雇佣 ${cand.uin} 开工被服务器拒绝（${attempt.describe()}），换下一位")
                continue
            }
            if (cand != null && cand.caps.isNotEmpty()) {
                target?.let { daily.noteBonusCaps(it.careerType, cand.caps) }
            }
            if (cand == null && plan != null && tried.isNotEmpty()) log("🤝 排名里能雇的都试过了，没雇成，自己开工")
            return StartOutcome(attempt, cand?.let { it.uin to it.petId }, cand != null && plan?.active == (cand.uin to cand.petId))
        }
    }

    /** 开工成功且带了雇佣：新建立与复用都记一次数（每日上限按雇佣开工班次计）；新雇佣另登记为“已建立”（当天复用靠它）。雇人不花钱，没有扣费可确认。 */
    private fun noteHire(hired: Pair<String, String>, reuse: Boolean) {
        daily.noteHire()
        if (!reuse) policy?.setActiveHire(hired.first, hired.second)
        log("🤝 雇佣 ${hired.first}：${if (reuse) "复用今天已建立的雇佣" else "已建立，今天内可复用"}")
    }

    private fun List<SceneOption>.bySubOrName(sub: Long, name: String): SceneOption? =
        (if (sub > 0) firstOrNull { it.subEventType == sub } else null) ?: firstOrNull { it.name == name }

    private fun noteFeeShortfall(st: Step?, snap: Snapshot) {
        if (st == null || !st.isStudyLike || daily.count(KEY_FEE_ALERT) > 0) return
        daily.increment(KEY_FEE_ALERT)
        val course = snap.courses.firstOrNull { st.sub > 0L && it.subEventType == st.sub }
            ?: snap.courses.firstOrNull { st.itemName.isNotBlank() && it.name == st.itemName }
            ?: snap.courses.filter { (st.attr.isEmpty() || attrCn(it.attr) == st.attr) && (st.dur <= 0 || it.durationMin == st.dur) }.minByOrNull { it.fee }
            ?: snap.courses.filter { st.attr.isEmpty() || attrCn(it.attr) == st.attr }.minByOrNull { it.fee }
        val text = "学费不够：「${course?.name ?: (st.attr.ifBlank { "本学院" } + "的课")}」要 ${course?.fee ?: 0}，金币只有 ${snap.gold}（还要留 ${config.goldReserve}）。已按排班规则继续。"
        log("💰 $text"); alerts.set(Alerts.FEE, text)   // 用户要求：学费不够要弹提醒（ACTION 级 → 通知）
    }

    private fun attrCn(a: Attr): String = when (a) { Attr.STRENGTH -> "力量"; Attr.INTEL -> "智力"; Attr.CHARM -> "魅力"; Attr.RANDOM -> "随机"; else -> "属性" }

    private fun idleWhy(d: Decision, snap: Snapshot): String {
        val reasons = (snap.rawCourses + snap.rawJobs + snap.rawAdventures).map { it.unavailableReason.trim() }.filter { it.isNotEmpty() }.distinct()
        val careNote = when {
            care.feedBlocked() && care.bathBlocked() -> "；喂食/洗澡都被服务端拒收"
            care.feedBlocked() -> "；喂食被服务端拒收"
            care.bathBlocked() -> "；洗澡被服务端拒收"
            else -> ""
        }
        val server = if (reasons.isEmpty()) "" else "；服务器说：" + reasons.joinToString("、").take(70)
        return "${d.reason.take(60)}（体力${snap.stamina}/清洁${snap.clean}/金币${snap.gold}）$careNote$server".take(170)
    }

    /**
     * 主任务进行中/等待期统一 PK 入口：
     *  - Phase 1（最高优先，独立于 `pk_on`，确定性执行）：雇佣大号当保镖打 PK（5 次/日）；
     *  - Phase 2：普通顺带 PK（三分之一概率，受 `effectivePkOn` 与 `pkMaxPerDay` 约束，且绝不拉黑受保护联动账号）；
     *  - Phase 3：每天输给大号 PK（默认收益 PK 达阈值后执行，含防死锁与连赢熔断）。
     */
    internal fun runLinkedPkStep(
        v: io.github.juwanhwang.autoqqpet.pet.PetValues? = null,
        allowNormalPk: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val f = friends ?: return false
        syncLinkProtectedUins()
        if (config.rankMode && !config.rankPkOn) return false
        val self = runCatching { service.selfUin() }.getOrDefault("")
        val protectedUins = config.linkConfig.protectedPkUins(self)
        val curV = v ?: view.values
        val curGold = curV?.gold?.toInt()
        if (linkPkGoldBackoffUntilMs > 0L && curGold != null && linkPkGoldNeeded > 0L && curGold >= linkPkGoldNeeded) {
            linkPkGoldBackoffUntilMs = 0L
            linkPkGoldNeeded = 0L
        }
        val localNow = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
        val action = AccountLinkPolicy.decidePkAction(
            config = config.linkConfig,
            selfUin = self,
            counters = linkCounters(),
            normalPkOn = config.effectivePkOn,
            normalPkMax = config.pkMaxPerDay,
            stamina = curV?.hunger?.toInt(),
            clean = curV?.clean?.toInt(),
            nowMs = nowMs,
            pkHireBackoffUntilMs = linkPkHireBackoffUntilMs,
            lastPkHireAtMs = lastLinkPkHireAtMs,
            lastPkLoseAtMs = lastLinkPkLoseAtMs,
            pkHireThrottleMs = linkPkHireThrottleMs,
            pkLoseThrottleMs = linkPkLoseThrottleMs,
            pkGoldBackoffUntilMs = linkPkGoldBackoffUntilMs,
            localHour = localNow.hour,
            localMinute = localNow.minute,
        )
        when (action) {
            is AccountLinkPolicy.PkAction.SelfRefBlocked -> {
                checkLinkSelfReference()
            }
            is AccountLinkPolicy.PkAction.CancelMainPkGuard -> {
                val (ok, _) = runCatching { f.cancelPkBodyguard(action.mainUin) }
                    .onFailure { log("⚠️ 取消大号 PK 保镖异常：${it.message}") }
                    .getOrDefault(false to "异常")
                if (ok) {
                    linkPkHireBackoffUntilMs = 0L
                    return true
                }
                linkPkHireBackoffUntilMs = nowMs + 60_000L
                return false
            }
            is AccountLinkPolicy.PkAction.HireMainPk -> {
                val res = runCatching {
                    f.pkWithBodyguard(
                        mainUin = action.mainUin,
                        marginPct = config.pkMarginPct,
                        currentGold = curGold ?: Int.MAX_VALUE,
                        protectedUins = protectedUins,
                        cancelAfterMatch = action.cancelAfterMatch,
                        requireFreshContract = action.requireFreshContract,
                        reuseFinalContract = action.reuseFinalContract,
                    )
                }.onFailure { log("🛡️ 雇大号 PK 执行异常：${it.message}") }.getOrNull()
                when (res) {
                    is FriendManager.BodyguardPkResult.Played -> {
                        lastLinkPkHireAtMs = nowMs
                        linkPkHireBackoffUntilMs = 0L
                        linkPkGoldBackoffUntilMs = 0L
                        linkPkGoldNeeded = 0L
                        linkPkHireThrottleMs = if (action.reuseFinalContract) {
                            kotlin.random.Random.nextLong(
                                AccountLinkPolicy.PK_REUSE_THROTTLE_MIN_MS,
                                AccountLinkPolicy.PK_REUSE_THROTTLE_MAX_MS + 1L,
                            )
                        } else {
                            kotlin.random.Random.nextLong(
                                AccountLinkPolicy.PK_HIRE_THROTTLE_MIN_MS,
                                AccountLinkPolicy.PK_HIRE_THROTTLE_MAX_MS + 1L,
                            )
                        }
                        return true
                    }
                    is FriendManager.BodyguardPkResult.CappedToday -> {
                        alerts.set(
                            Alerts.LINK_WAIT,
                            "今日雇大号 PK 已达上限（${res.reason}），明天自动恢复。",
                            Alerts.Level.INFO,
                            incident = "pk_hire_capped_${io.github.juwanhwang.autoqqpet.pet.Day.today()}",
                        )
                        return false
                    }
                    is FriendManager.BodyguardPkResult.InsufficientGold -> {
                        linkPkGoldNeeded = res.needGold
                        linkPkGoldBackoffUntilMs = nowMs + AccountLinkPolicy.PK_GOLD_RETRY_MS
                        return false
                    }
                    is FriendManager.BodyguardPkResult.Busy -> {
                        linkPkHireBackoffUntilMs = nowMs + res.retryAfterMs
                        return false
                    }
                    is FriendManager.BodyguardPkResult.Skipped -> {
                        linkPkHireBackoffUntilMs = nowMs + 2 * 60_000L
                        return false
                    }
                    null -> return false
                }
            }
            is AccountLinkPolicy.PkAction.DeferNormalPk -> {
                return false
            }
            is AccountLinkPolicy.PkAction.LoseToMainPk -> {
                val res = runCatching {
                    f.pkToLoseToMain(action.mainUin, config.linkConfig.displayMainName)
                }.onFailure { log("🏳️ 送败 PK 执行异常：${it.message}") }.getOrNull()
                when (res) {
                    is FriendManager.LosePkResult.Lost -> {
                        lastLinkPkLoseAtMs = nowMs
                        linkPkLoseThrottleMs = kotlin.random.Random.nextLong(
                            AccountLinkPolicy.PK_LOSE_THROTTLE_MIN_MS,
                            AccountLinkPolicy.PK_LOSE_THROTTLE_MAX_MS + 1L,
                        )
                        return true
                    }
                    is FriendManager.LosePkResult.UnexpectedWin,
                    is FriendManager.LosePkResult.UnknownOutcome,
                    -> {
                        lastLinkPkLoseAtMs = nowMs
                        linkPkLoseThrottleMs = kotlin.random.Random.nextLong(
                            AccountLinkPolicy.PK_LOSE_THROTTLE_MIN_MS,
                            AccountLinkPolicy.PK_LOSE_THROTTLE_MAX_MS + 1L,
                        )
                        AccountLinkPolicy.loseCircuitBrokenReason(config.linkPkLoseTarget, linkCounters())?.let { reason ->
                            alerts.set(
                                Alerts.LINK_WARN,
                                reason,
                                Alerts.Level.INFO,
                                incident = "pk_lose_breaker_${io.github.juwanhwang.autoqqpet.pet.Day.today()}",
                            )
                            log("🛑 $reason")
                        }
                        return false
                    }
                    is FriendManager.LosePkResult.CappedToday -> {
                        alerts.set(
                            Alerts.LINK_WAIT,
                            "今日向大号送败 PK 已达上限（${res.reason}），明天自动恢复。",
                            Alerts.Level.INFO,
                            incident = "pk_lose_capped_${io.github.juwanhwang.autoqqpet.pet.Day.today()}",
                        )
                        return false
                    }
                    is FriendManager.LosePkResult.Busy -> {
                        lastLinkPkLoseAtMs = nowMs
                        return false
                    }
                    null -> return false
                }
            }
            is AccountLinkPolicy.PkAction.CircuitBroken -> {
                alerts.set(
                    Alerts.LINK_WARN,
                    action.reason,
                    Alerts.Level.INFO,
                    incident = "pk_lose_breaker_${io.github.juwanhwang.autoqqpet.pet.Day.today()}",
                )
            }
            is AccountLinkPolicy.PkAction.Wait,
            is AccountLinkPolicy.PkAction.None,
            -> Unit
        }
        if (!allowNormalPk || !config.effectivePkOn || java.util.Random().nextInt(3) != 0) return false
        return runCatching { f.pkOnce(config.pkMaxPerDay, config.pkMarginPct, protectedUins = protectedUins) }.getOrDefault(false)
    }

    /** 主任务进行中顺带 PK（兼容旧入口，统一委托 [runLinkedPkStep]）。 */
    private fun bypassPk() {
        runLinkedPkStep(allowNormalPk = true)
    }

    private fun pullSettingsIfStale() {
        val now = System.currentTimeMillis()
        if (now - lastSettingsPull < 5 * 60_000L) return
        lastSettingsPull = now
        runCatching { pullSettings() }
    }

    // ———————————————— 疲劳与快照 ————————————————

    private fun assessPay(courses: List<io.github.juwanhwang.autoqqpet.pet.CourseInfo>, jobs: List<io.github.juwanhwang.autoqqpet.pet.JobInfo>): PayMonitor.Assessment {
        val base = PayMonitor.assess(courses, jobs, emptySet()) { k, v -> runCatching { daily.payFirst(k, v) }.getOrDefault(0) }
        return PayMonitor.withText(base, textTired, courses, jobs, daily.fatigueMinutes())
    }

    /** 服务器疲劳文案命中的档位（sub → 原文）：**只代表这一档会跨 8 小时线**。当日有效，跨 runner 重建保留在 DailyStore。 */
    private val textTired: Map<Long, String>
        get() = daily.settleDrops().associateWith { "（今日已记录）" } + textTiredMem

    private val textTiredMem = HashMap<Long, String>()

    /** 记一条疲劳文案：只标那一档（会跨线），绝不据此判全部学工疲劳。不知道是哪一档（sub<=0）就只记日志。 */
    private fun noteTiredText(sub: Long, text: String, where: String) {
        if (sub <= 0) { log("💤 服务器疲劳提示（$where，档位未知）：「$text」——只记录，不判整体疲劳"); return }
        if (textTiredMem.containsKey(sub)) return
        textTiredMem[sub] = text
        daily.markSettleDrop(sub)
        log("💤 服务器疲劳提示（$where）：「$text」→ 档位 #$sub 做完会跨 8 小时线，降权（其它短档照常）")
    }

    /** 降效只作展示（见 [PayMonitor.displayOnly]）：决策直接按当前目录报酬排序，疲劳已经体现在读数里。 */
    private fun applyPay(pay: PayMonitor.Assessment) {
        lastPenalizedSubs = pay.penalized
        view.payTired = pay.allDropped; view.penalizedCount = pay.droppedCount
        daily.setCount(KEY_PAY_TIRED_NOW, if (pay.allDropped) 1 else 0)
        if (pay.notes == lastPayNotes) return
        lastPayNotes = pay.notes
        if (pay.notes.isEmpty()) { alerts.clear(Alerts.PAY_TIRED); return }
        log("💤 目录报酬比今日首读低（展示统计，决策已按当前报酬排序）：${pay.notes.joinToString("；")}")
        if (pay.allDropped && !config.rankMode && daily.count(KEY_PAY_TIRED_NOTICE) == 0) {
            daily.increment(KEY_PAY_TIRED_NOTICE)
            alerts.set(Alerts.PAY_TIRED, "今日学工报酬都比早上低了（宠物疲劳），会按当前报酬自动在学工与冒险之间取舍；明天自动恢复。", Alerts.Level.INFO)
        }
    }

    private fun buildSnapshot(
        v: io.github.juwanhwang.autoqqpet.pet.PetValues,
        owner: String = currentOwnerKey(),
        includeAllAux: Boolean = false,
    ): Snapshot {
        check(service.session.matchesCareerOwner(owner)) { "读取宠物状态期间账号或宠物已切换" }
        val io0 = io.github.juwanhwang.autoqqpet.pet.IoStats.snap()
        // 排班步骤点名的职业必须进决策快照：打工方向钉子与单焦点现读是给最优调度的收窄，
        // 漏进排班会让步骤的职业永远不在名单里、整表判 NO_SUCH_SUB 停摆（2026-10-30 群友实报）
        val requiredCareers = when {
            scheduleActive -> schedule.steps.filter { it.kind == StepKind.WORK }
                .mapNotNull { it.career.takeIf { c -> c > 0 } }.toSet()
            config.careerMode && currentOwnerKey() == view.jobTreeOwner ->
                view.jobTree?.let { CareerPlanner.workCareers(it, config.careerTarget) }.orEmpty()
            (config.cardMode || config.fatigueCollectCardsOn) && config.cardCareer > 0L ->
                setOf(config.cardCareer)
            else -> emptySet()
        }
        val cat = catalogReader.read(requiredCareers)
        val catalogOwner = currentOwnerKey()
        check(service.session.matchesCareerOwner(owner)) { "读取学工目录期间账号或宠物已切换" }
        view.stage = cat.stage
        view.catalogPackets = cat.packets
        // 极致冲榜绝不派冒险，开启自动补货时 canFeedNow/canBathNow 亦不依赖库存数 → 跳过 3 个无关读包
        val skipRankAux = config.effectiveRankTurbo && !includeAllAux
        val rawAdv = if (skipRankAux) emptyList() else PetResult.read { service.story.adventures() }.getOrNull().orEmpty()
        val adventures = rawAdv.map { SceneEconomics.parseAdventure(it) }
        val skipSupplyRead = skipRankAux && config.autoBuySupplies
        val biscuits = if (skipSupplyRead) 0 else PetResult.read { service.inventory.biscuits().toInt() }.getOrNull() ?: 0
        val soap = if (skipSupplyRead) 0 else PetResult.read { service.inventory.soap().toInt() }.getOrNull() ?: 0
        check(currentOwnerKey() == catalogOwner) { "读取冒险和补给期间账号或宠物已切换" }
        val advLeft = if (config.adventureMaxPerDay > 0) (config.adventureMaxPerDay - daily.count("adventure")).coerceAtLeast(0) else Int.MAX_VALUE
        (cat.rawCourses + cat.rawJobs).forEach { o ->
            val tiredHit = io.github.juwanhwang.autoqqpet.pet.FatigueText.detect(o)
                ?: if (o.isFatigue) (o.unavailableReason.ifBlank { "v2701服务端疲劳" }) else null
            tiredHit?.let { noteTiredText(o.subEventType, it, "目录") }
        }
        val pay = assessPay(cat.courses, cat.jobs)
        applyPay(pay)
        val serverTiredNow = isServerAllFatigued(
            studyOffers = cat.v2701StudyOffers.values,
            jobs = cat.jobs,
            fatigueMin = daily.fatigueMinutes(),
            payTiredNow = view.payTired || pay.allGone,
        )
        if (serverTiredNow && !view.payTired) {
            view.payTired = true
            daily.setCount(KEY_PAY_TIRED_NOW, 1)
        }
        if (cat.courses.isNotEmpty()) {
            view.noteCourses(cat.courses, cat.stage, daily.fatigueMinutes()) { k ->
                runCatching { daily.payFirstOf(k) }.getOrDefault(0)
            }
        }
        val now = System.currentTimeMillis()
        val needV2701UpgradePush = view.v2701Enabled && !lastCatalogPushV2701
        if (cat.fullRefresh || needV2701UpgradePush || now - lastCatalogPush >= 30 * 60_000L) {
            lastCatalogPush = now
            runCatching {
                // 直接复用本轮 CatalogReader 已读到的 v2701 课程目录（0 额外读包）；未带时再兜底补读一次
                val v2701Cat = cat.v2701StudyCatalog ?: if (view.v2701Enabled) {
                    PetResult.read { service.outdoorV2701.studyCatalog(forceHighest = true) }.getOrNull()
                } else null
                val v2701Courses = v2701Cat?.takeIf { it.offers.isNotEmpty() }
                    ?.let { JobCatalog.ofV2701Catalog(it) }
                    .orEmpty()
                lastCatalogPushV2701 = v2701Courses.isNotEmpty()
                val restoredBySub = view.cachedCourses.associateBy { it.subEventType }
                val uiCourses = v2701Courses.ifEmpty {
                    cat.rawCourses.map { raw ->
                        val parsed = SceneEconomics.parseCourse(raw)
                        val peakGain = restoredBySub[parsed.subEventType]?.attrGain ?: parsed.attrGain
                        JobCatalog.ofCourse(parsed.copy(attrGain = maxOf(parsed.attrGain, peakGain)), raw.duration, cat.stage)
                    }
                }
                // 与界面共用一个数据源：岗位用 runner 维护的 v2701 委托结构缓存（全部职业），课程同步推送新版目录
                pushCatalog(
                    catalogReader.cachedTiers(catalogOwner),
                    uiCourses,
                    rawAdv.map { JobCatalog.ofAdventure(SceneEconomics.parseAdventure(it), it.duration) },
                    catalogOwner,
                )
            }
        }
        val io = io.github.juwanhwang.autoqqpet.pet.IoStats.snap() - io0
        view.decisionPackets = io.readOk + io.readFail
        log("📦 本轮决策读包 ${io.readOk + io.readFail} 个（目录 ${cat.packets}${if (cat.fullRefresh) "，结构全量刷新" else "，结构走缓存"}）")
        return Snapshot(
            gold = v.gold.toInt(), stamina = v.hunger.toInt(), clean = v.clean.toInt(), feel = v.feel.toInt(),
            fatigueMin = daily.fatigueMinutes(), courses = cat.courses, jobs = cat.jobs,
            biscuits = biscuits, soap = soap,
            rawCourses = cat.rawCourses, rawJobs = cat.rawJobs,
            adventures = adventures, rawAdventures = rawAdv, adventureLeft = advLeft,
            advGoldCapped = daily.advGoldCapped(),
            feedBlocked = care.feedBlocked() || care.noFood(), bathBlocked = care.bathBlocked() || care.noSoap(),
            penalizedSubs = pay.penalized, studyWorkTired = pay.allGone,
            fatigueTextSubs = textTired.keys,
            v2701StudyCatalog = cat.v2701StudyCatalog,
            v2701StudyOffers = cat.v2701StudyOffers,
            v2701WorkCatalogs = cat.v2701WorkCatalogs,
        )
    }

    /** 诊断快照（只读只算，不开任务不结算）。 */
    fun diagnose(): String {
        val snap = runCatching { buildSnapshot(service.readValues(), includeAllAux = true) }.getOrNull()
        val stageVal = snap?.v2701StudyCatalog?.stage?.takeIf { it > 0 }?.toLong()
            ?: view.stage.takeIf { it > 0L }
            ?: runCatching { service.story.schoolStage() }.getOrNull()
        return RunnerDiagnostics.render(
            config, daily, planner, scheduleActive, schedule, scheduleStatus(),
            snapshot = snap,
            stage = stageVal,
            careerSnapshot = view.careerSnapshot,
            unlockSummary = currentUnlockSummary(),
            rankSnapshot = view.rankSnapshot,
            view = view,
        )
    }

    /** 给 dry-run `plan` 用：用循环同一套快照与规划器口径算一次（不落盘、不执行）。 */
    fun dryRun(): Pair<Decision, Snapshot> {
        val snap = buildSnapshot(service.readValues())
        val d = when {
            config.careerMode -> dryRunCareer(snap)
            config.rankMode -> dryRunRank(snap)
            config.cardMode -> Decision(
                Kind.WORK,
                view.cardSnapshot?.activeCareerName.orEmpty(),
                view.cardSnapshot?.reason?.ifBlank { "纪念卡收集模式" } ?: "纪念卡收集模式",
                cause = "纪念卡",
            )
            config.adventureOnly -> decideAdventureOnly(snap)
            config.solverMode -> solverDecision(feasibleTasks(snap))
            scheduleActive -> SchedulePlanner(planner).decide(schedule, daily.scheduleCursor(), { st -> daily.stepProgress(st.id, expectedTag = st.kind.ledgerTag) }, snap).decision
            else -> planner.decide(snap)
        }
        return d to snap
    }

    private fun dryRunCareer(snap: Snapshot): Decision {
        val owner = currentOwnerKey()
        view.ensureJobTreeOwner(owner)
        val tree = jobTreeGateway.fetchTree().getOrNull()
        if (!service.session.matchesCareerOwner(owner)) {
            view.ensureJobTreeOwner(currentOwnerKey())
            return Decision(Kind.IDLE, "", "读取职业树期间账号或宠物已切换", cause = "开职业·待重读")
        }
        tree?.let { view.noteJobTree(it, owner = currentOwnerKey()) }
        val etaCourses = view.cachedCourses.ifEmpty {
            CareerPlanner.restoreFullRateCourses(snap.courses, snap.fatigueMin) { k ->
                runCatching { daily.payFirstOf(k) }.getOrDefault(0)
            }
        }
        val plan = CareerPlanner.decide(
            CareerPlanner.Input(
                target = config.careerTarget,
                tree = tree,
                courses = snap.courses,
                gold = snap.gold,
                goldReserve = config.goldReserve,
                fatigueMin = snap.fatigueMin,
                studyBrake = config.studyBrake,
                hiddenPushTired = config.careerHiddenPushTired,
                stamina = snap.stamina,
                clean = snap.clean,
                feedBlocked = !canFeedNow(snap),
                bathBlocked = !canBathNow(snap),
                readyWorkCareers = pointsJobs(snap, -1).mapTo(HashSet()) { it.careerType.toInt() },
                etaCourses = etaCourses,
            ),
        )
        return when (val dec = plan.decision) {
            is CareerPlanner.CareerDecision.Study ->
                Decision(Kind.STUDY, dec.course.name, dec.reason, sub = dec.course.subEventType, cause = "开职业")
            is CareerPlanner.CareerDecision.StudyRequiredCourse ->
                Decision(
                    kind = Kind.STUDY,
                    detail = dec.course.displayLabel,
                    reason = dec.reason,
                    cause = "开职业·前置必修课",
                    targetAttr = dec.targetAttr.takeIf { it != Attr.NONE },
                    v2701EventId = dec.course.eventId,
                    schoolStage = dec.course.schoolStage,
                    schoolGrade = dec.course.schoolGrade,
                    pinExactEvent = true,
                )
            is CareerPlanner.CareerDecision.NeedPreCare -> when {
                snap.stamina < dec.needStamina && canFeedNow(snap) ->
                    Decision(Kind.FEED, "biscuit", dec.reason, cause = "开职业·课前补给")
                snap.clean < dec.needClean && canBathNow(snap) ->
                    Decision(Kind.BATH, "soap", dec.reason, cause = "开职业·课前补给")
                else ->
                    Decision(Kind.IDLE, "", dec.reason, cause = "开职业·课前补给受限")
            }
            is CareerPlanner.CareerDecision.FallbackEarnGold ->
                resolveCareerEarnGoldDecision(snap, dec.reason, dryRun = true)
            is CareerPlanner.CareerDecision.NeedUnlock ->
                Decision(Kind.IDLE, dec.node.displayName, "待解锁：${dec.reason}", cause = "开职业·待解锁")
            is CareerPlanner.CareerDecision.WaitingManualUnlock ->
                careerWorkDecision(snap, dec, -1)
                    ?: Decision(Kind.IDLE, dec.node.displayName, dec.reason, cause = "开职业·待手动解锁")
            is CareerPlanner.CareerDecision.RetryRead ->
                Decision(Kind.IDLE, "", dec.reason, cause = "开职业·待重读")
            is CareerPlanner.CareerDecision.Completed ->
                Decision(Kind.IDLE, "", "已完成：${dec.reason}", cause = "开职业·已完成")
        }
    }

    private fun dryRunRank(snap: Snapshot): Decision {
        val studyAttr = if (config.balancedStudy) {
            StudyRotation.orderFrom(daily.studyRotationNext()).firstOrNull() ?: config.targetAttr
        } else {
            config.targetAttr
        }
        val plan = RankPlanner.decide(
            RankPlanner.Input(
                track = config.rankTrack,
                nowMs = System.currentTimeMillis(),
                targetWeekMonday = config.rankTargetWeekMonday,
                gold = snap.gold,
                stamina = snap.stamina,
                clean = snap.clean,
                canFeed = canFeedNow(snap),
                canBath = canBathNow(snap),
                targetAttr = studyAttr,
                balancedStudy = false,
                courses = snap.courses,
                jobs = snap.jobs,
                preferredCareerType = config.activeWorkCareer,
                todayRounds = rankTodayRounds(),
            ),
        )
        return when (val dec = plan.decision) {
            is RankPlanner.RankDecision.DispatchWork ->
                Decision(Kind.WORK, dec.job.name, dec.reason, sub = dec.job.subEventType, cause = "冲榜")
            is RankPlanner.RankDecision.DispatchStudy ->
                Decision(Kind.STUDY, dec.course.name, dec.reason, sub = dec.course.subEventType, cause = "冲榜")
            is RankPlanner.RankDecision.NeedPreCare -> when {
                snap.stamina < dec.needStamina && canFeedNow(snap) ->
                    Decision(Kind.FEED, "biscuit", dec.reason, cause = "冲榜·补给")
                snap.clean < dec.needClean && canBathNow(snap) ->
                    Decision(Kind.BATH, "soap", dec.reason, cause = "冲榜·补给")
                else ->
                    Decision(Kind.IDLE, "", dec.reason, cause = "冲榜·补给受限")
            }
            is RankPlanner.RankDecision.WaitUntil ->
                Decision(Kind.IDLE, "", dec.reason, cause = "冲榜·等待")
            is RankPlanner.RankDecision.Blocked ->
                Decision(Kind.IDLE, "", dec.reason, cause = "冲榜·暂缓")
            is RankPlanner.RankDecision.Done ->
                Decision(Kind.IDLE, "", "已定榜：${dec.reason}", cause = "冲榜·已定榜")
        }
    }
}

/**
 * 任务间隔的精确唤醒时刻（纯逻辑，单测覆盖）：上一件结案时刻 + 设定间隔秒数。
 * 没设间隔（<= 0）或还没有结案时刻（<= 0）→ null，调用方走原有兜底排程。
 * 算出的时刻已过也原样返回——armAt/调度侧会按已到期处理、马上唤醒，不在这里吞掉，
 * 否则结案处理本身耗时超过间隔时又要多等一轮。
 */
internal object TaskGapWake {
    fun atMillis(lastEndMs: Long, gapSec: Int): Long? =
        if (lastEndMs > 0 && gapSec > 0) lastEndMs + gapSec * 1000L else null
}

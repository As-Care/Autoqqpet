package io.github.juwanhwang.autoqqpet.optimizer

import android.content.SharedPreferences
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.HireFeedPlan
import io.github.juwanhwang.autoqqpet.store.SettingKeys as K

/**
 * 循环的全部可调参数。**只有 [fromPrefs] 一处读设置**（v1 在 ApplicationHook.rebuildRunner 与 runPlan 各读一份，口径会漂）。
 * 改设置 → 重建 runner（[io.github.juwanhwang.autoqqpet.hook.HostRuntime.rebuildRunner]），排班 JSON 例外：每轮现读。
 */
data class RunnerConfig(
    val targetAttr: Attr = Attr.STRENGTH,
    /** 目标属性选了「均衡」：学习在力量/智力/魅力之间轮转（见 [StudyRotation]）；[targetAttr] 此时只是占位。 */
    val balancedStudy: Boolean = false,
    val goldReserve: Int = 300,
    /** 属性优先今日可亏金币（设置 attr_loss_budget）：期末金币底线放宽用，见 [OptimalPlanner]。 */
    val attrLossBudget: Int = 0,
    val staminaFloor: Int = 30,
    val cleanFloor: Int = 30,
    /** 低心情自动穿插短冒险恢复阈值（0=关闭，默认 30；30 分钟内最多触发一次）。 */
    val moodAdvFloor: Int = 30,
    /** 饱食不足马上喂（#23，默认关）：开时照顾检查的喂食目标是喂满（100），不是地板。 */
    val feedFullOn: Boolean = false,
    val maxStartRetry: Int = 3,
    /** 到期后多等一会再结算（学工）；秒数来自设置「结算等待」（settle_buffer_s，默认 5），毫秒在 fromPrefs 换算。 */
    val settleBufferMs: Long = 5_000,
    /** 冒险专用缓冲：固定 3 秒，不随「结算等待」走，45 秒的短趟等不起。 */
    val adventureSettleBufferMs: Long = 3_000,
    val adventureMaxPerDay: Int = 0,
    val recallEnabled: Boolean = true,
    val recallMode: String = "best_split",
    /** 不是本模块开的打工（被雇、用户亲手开的）也按召回时机处理，不等通知确认（默认关）。 */
    val recallExternalOn: Boolean = false,
    val autoHireFriend: Boolean = false,
    val hireMaxPerDay: Int = -1,
    val hireFeed: HireFeedPlan = HireFeedPlan(),
    val autoBuySupplies: Boolean = true,
    val goldPerAttr: Double = 40.0,
    val adventureOnly: Boolean = false,
    /** 只冒险模式固定刷的冒险名（空=自动）；见 SettingKeys.ADV_ONLY_NAME。 */
    val adventureOnlyName: String = "",
    /** 最优调度需要冒险时固定派的冒险名（空=自动按时薪选）；低心情恢复仍走短冒险。见 SettingKeys.AUTO_ADV_NAME。 */
    val autoAdvName: String = "",
    /** 天色不对自动召回（模块派出的冒险都查，含排班；手动/外部故事不经派出路径，不查）。 */
    val weatherRecallOn: Boolean = true,
    /** 最优调度（adv_mode=auto）：自动挡走数学求解器，目标见 [autoGoal]。 */
    val solverMode: Boolean = false,
    val autoGoal: AutoGoal = AutoGoal.ATTR,
    /** 求解器算账用的补给单价（设置可改，游戏改价不用等发版）。 */
    val biscuitPrice: Int = 5,
    val soapPrice: Int = 2,
    /** 属性优先的停课线（设置 study_brake 原文 none/full/no10，求解输入时映射成最低收益系数）。 */
    val studyBrake: String = "no10",
    val workFirst: Boolean = false,
    /** 打工方向（职业 type）；0=自动。时间档位不由用户定，每轮按实时读数选。 */
    val workCareerType: Long = 0,
    /** “疑似被雇佣→提醒手动召回”（默认关：协议分不出被雇佣与用户手动开的打工）。 */
    val hireReminder: Boolean = false,
    val scheduleJson: String = "",
    val scheduleMode: Boolean = false,
    /** 最优排班（adv_mode=preset）：直接执行内置低风控预设排班，方案见 [presetSchedule]。 */
    val presetMode: Boolean = false,
    val presetSchedule: String = io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_GOLD_SAFE,
    val pkOn: Boolean = true,
    val pkMaxPerDay: Int = 10,
    val settleViewOn: Boolean = true,
    val learnRewardsOn: Boolean = true,
    val progressOn: Boolean = true,
    val mailCheckOn: Boolean = false,
    val checkinFoodOn: Boolean = true,
    val mailClaimOn: Boolean = true,
    val settleClaimOn: Boolean = true,
    val attrReadOn: Boolean = true,
    val expReadOn: Boolean = true,
    val pkMarginPct: Int = 90,
    val sparkOn: Boolean = true,
    val sparkMaxPerDay: Int = -1,
    val sparkPerRound: Int = 6,
    val sparkRemindOn: Boolean = true,
    val sparkReturnOn: Boolean = false,
    val sparkTonightOn: Boolean = true,
    val sparkTonightAtMin: Int = 21 * 60,
    val hiredPollOn: Boolean = true,
    val feedPushOn: Boolean = false,
    val coinBagOn: Boolean = false,
    val coinBagMaxPerDay: Int = -1,
    val coinBagEveryMin: Int = 5,
    val coinBagShareDoubleOn: Boolean = false,
    val coinBagShareTargetUin: String = "",
    /** 每日白捡：自动领 SVIP 礼包（0x9bd4 读状态 + WebSSO 0x9377 领取）。 */
    val svipGiftOn: Boolean = false,
    /** 每日白捡：给最近几篇日记点赞（0x9762 列表 + 0x9ba3 点赞）。 */
    val diaryLikeOn: Boolean = false,
    /** 每日白捡：每日免费学习道具（0x9e9c）。 */
    val dailyItemOn: Boolean = false,
    /** 每日白捡：看广告领「每日广告免费福利」（rewardType 61）。 */
    val adGiftOn: Boolean = false,
    /** 结算页看广告加金币（rewardType 60），目前只对打工结算尝试。 */
    val adCoinOn: Boolean = false,
    /** 广告奖励后台领取：领取时不打开播放页。 */
    val adBackgroundClaimOn: Boolean = false,
    /** 强力唤醒（系统闹钟级别，Doze 下不节流）。 */
    val alarmClockOn: Boolean = false,
    /** 开工后自动用任务加成道具（0x9bd5 查背包 + 0x9d9e 使用）：打工族 357。 */
    val workItemOn: Boolean = false,
    /** 开工后自动用任务加成道具：学习族 356（每趟限 1 杯）。 */
    val studyItemOn: Boolean = false,
    /** 火花类：自动摸好友（0x96a6，好友心情 +2），名单口径与火花一致。 */
    val patOn: Boolean = false,
    /** 只摸有火花的好友。 */
    val patSparkOnly: Boolean = false,
    val friendCareOn: Boolean = false,
    val friendCareMaxPerDay: Int = 10,
    val friendCareFloor: Int = 60,
    val friendOneClickOn: Boolean = false,
    val friendOneClickMaxPerDay: Int = 3,
    val dailyReportOn: Boolean = true,
    /** 两次短冒险之间的最小间隔（秒）。 */
    val taskGapSec: Int = 10,
    /** 每次学习/打工自动鼓励几次（0x9c44）；默认 1 与旧行为一致，0=不鼓励。 */
    val encourageTimes: Int = 1,
    /** 息屏时暂停（#11，默认关）：屏幕熄灭期间 runner 不发任何包。 */
    val screenPauseOn: Boolean = false,
    /** 夜间暂停（#11，默认关）：在自定时段内 runner 不发任何包。 */
    val nightPauseOn: Boolean = false,
    /** 夜间暂停时段起止（当天第几分钟，本机时间）：默认 01:30–06:30；开始 > 结束表示跨零点。 */
    val nightPauseStartMin: Int = PauseGate.DEFAULT_START_MIN,
    val nightPauseEndMin: Int = PauseGate.DEFAULT_END_MIN,
    /** 开职业模式（adv_mode=career）：按职业树冲刺三隐藏与万象宗师。 */
    val careerMode: Boolean = false,
    /** 开职业冲刺目标（hidden / master / all_in_one）。 */
    val careerTarget: CareerPlanner.CareerTarget = CareerPlanner.CareerTarget.ALL_IN_ONE,
    /** 开完职业后的动作（prev / preset / auto / only / custom / notify）。 */
    val careerAfterDone: String = "prev",
    /** 进入开职业前所使用的模式（供 careerAfterDone=prev 切回）。 */
    val careerPrevMode: String = "auto",
    /** 仅三隐藏一层生效：过了学习停课线但金币足够时是否强推最短目标属性课。 */
    val careerHiddenPushTired: Boolean = false,
    /** 职业树自动解锁总开关（默认关，防止未授权花金币）。 */
    val jobAutoUnlockOn: Boolean = false,
    /** 自动解锁范围：target=仅当前开职业冲刺目标；all=全模式自动解锁 1~4 层与万象宗师。 */
    val jobAutoUnlockScope: String = JobAutoUnlocker.SCOPE_TARGET,
    /** 单次自动解锁允许消耗的最高金币数（0=不限，仍受金币预留保护）。 */
    val jobUnlockMaxSingle: Int = 0,
    /** 每日自动解锁累计允许消耗的最高金币数（0=不限，跨天清零）。 */
    val jobUnlockMaxDaily: Int = 0,
    /** 一键冲榜模式（adv_mode=rank）：全自动周榜冲刺（周日卡分 + 周一~周六 24h×45m + 周日尾盘精准定榜）。 */
    val rankMode: Boolean = false,
    /** 一键冲榜赛道（work=工分榜 / study=学分榜）。 */
    val rankTrack: RankPlanner.Track = RankPlanner.Track.WORK,
    /** 本周定榜完成后的动作（prev / preset / auto / only / custom / notify）。 */
    val rankAfterDone: String = "prev",
    /** 进入冲榜模式前使用的模式（供 rankAfterDone=prev 切回）。 */
    val rankPrevMode: String = "auto",
    /** 冲榜期间是否顺便打 PK（默认关，避免分心或被反雇影响节奏）。 */
    val rankPkOn: Boolean = false,
    /** 极致冲榜开关（默认关）：开启后启用全部冲榜衔接提速优化，风险由用户自行判断。 */
    val rankTurboOn: Boolean = false,
    /** 本轮冲榜锁定的目标周周一（本地纪元日号；0=按当前日期自动判定）。 */
    val rankTargetWeekMonday: Int = 0,
    /** 定时自动切回触发时刻（毫秒；0=未开启）。 */
    val modeReturnAt: Long = 0L,
    /** 定时自动切回的目标模式（preset/auto/only/custom/career/mix/work）。 */
    val modeReturnTo: String = "",
    /** 定时自动切回绑定的发起模式（如 rank / custom），提前手动切换其它模式后自动失效。 */
    val modeReturnFrom: String = "",
    // —— 大小号联动配置 ——
    val linkOn: Boolean = false,
    val linkRole: String = AccountLinkPolicy.ROLE_AUTO,
    val linkMainUin: String = "",
    val linkMainName: String = "",
    val linkPkHireOn: Boolean = true,
    val linkPkHireTarget: Int = 5,
    val linkPkCycleRehireOn: Boolean = false,
    val linkPkFillTenOn: Boolean = true,
    val linkWorkHireOn: Boolean = true,
    val linkWorkWaitPolicy: String = AccountLinkPolicy.WAIT_POLICY_WAIT,
    val linkWorkCapFallback: Boolean = true,
    val linkPkLoseOn: Boolean = true,
    val linkPkLoseTarget: Int = 3,
    val linkPkLoseTiming: String = AccountLinkPolicy.LOSE_TIMING_AFTER_REWARD,
    val linkPartnerUins: String = "",
    val linkPartnerRecallMode: String = AccountLinkPolicy.PARTNER_RECALL_BEST_SPLIT,
    // —— v2701 打工委托刷新 & 加速沙漏 & 学习结算广告 ——
    val workRefreshOn: Boolean = false,
    val workRefreshFreeOn: Boolean = true,
    val workRefreshTicketOn: Boolean = false,
    val workOfferStrategy: String = WorkOfferPolicy.Strategy.NET_GOLD_HR.key,
    val workRefreshMinQuality: String = WorkOfferPolicy.MinQuality.GOLD.key,
    val workRefreshMaxTickets: Int = 3,
    val workRefreshTicketReserve: Int = 5,
    val workAllowMoodCost: Boolean = false,
    val adStudyOn: Boolean = false,
    val hourglassOn: Boolean = false,
    val hourglassScope: String = HourglassPolicy.Scope.WORK.key,
    val hourglassStrategy: String = HourglassPolicy.Strategy.MIN_REMAIN.key,
    val hourglassFatigueMode: String = HourglassPolicy.FatigueMode.ANTI_OVERFLOW.key,
    val hourglassMinRemainMin: Int = 30,
    val hourglassReserve: Int = 0,
    val hourglassMaxPerTask: Int = 10,
    // —— 疲劳后动作（支持 8h 疲劳线与 12h 重度疲劳线双档接管，优先级仅低于冲榜与手动纪念册模式） ——
    val fatigueAction: String = FATIGUE_ACTION_NONE,
    val heavyFatigueAction: String = FATIGUE_ACTION_NONE,
    val fatigueStudyAttr: String = FATIGUE_ATTR_AUTO,
    // —— 纪念册收集模式（打工职业纪念卡 / 学习成长纪念册 / 全部双轨） ——
    val cardMode: Boolean = false,
    val cardTrack: String = CardCollectPolicy.Track.WORK.key,
    val cardCareer: Long = 0L,
    val cardSchoolStage: Int = 0,
    val cardSchoolGrade: Int = 0,
    val cardStudyAttr: String = FATIGUE_ATTR_AUTO,
    val cardStudyGraduateOn: Boolean = true,
    val cardStrategy: String = CardCollectPolicy.Strategy.SHORTEST.key,
    val cardFreeRefresh: Boolean = true,
    val cardTicketRefresh: Boolean = false,
    val cardAfterDone: String = "prev",
    val cardPrevMode: String = "auto",
) {
    /** 聚合后的大小号联动策略配置快照。 */
    val linkConfig: AccountLinkPolicy.Config
        get() = AccountLinkPolicy.Config(
            enabled = linkOn,
            role = linkRole,
            mainUin = linkMainUin,
            mainName = linkMainName,
            pkHireOn = linkPkHireOn,
            pkHireTarget = linkPkHireTarget,
            pkCycleRehireOn = linkPkCycleRehireOn,
            pkFillTenOn = linkPkFillTenOn,
            workHireOn = linkWorkHireOn,
            workWaitPolicy = linkWorkWaitPolicy,
            workCapFallback = linkWorkCapFallback,
            pkLoseOn = linkPkLoseOn,
            pkLoseTarget = linkPkLoseTarget,
            pkLoseTiming = linkPkLoseTiming,
            partnerUinsCsv = linkPartnerUins,
            partnerRecallMode = linkPartnerRecallMode,
        )
    /** 当前是否已到「定时自动切回」触发时刻：命中返回目标模式键，否则 null。 */
    fun timedModeReturnDue(nowMs: Long): String? {
        if (modeReturnAt <= 0L || nowMs < modeReturnAt) return null
        val target = modeReturnTo.trim()
        if (target.isEmpty() || target == mode) return null
        if (modeReturnFrom.isNotBlank() && modeReturnFrom != mode) return null
        return target
    }

    /** 未来尚未到点的「定时自动切回」时刻（毫秒；0=无有效定时）。 */
    fun pendingTimedReturnAt(nowMs: Long): Long {
        if (modeReturnAt <= nowMs) return 0L
        val target = modeReturnTo.trim()
        if (target.isEmpty() || target == mode) return 0L
        if (modeReturnFrom.isNotBlank() && modeReturnFrom != mode) return 0L
        return modeReturnAt
    }

    /** 任务模式原文（preset/auto/career/rank/card/mix/work/only/custom）。 */
    val mode: String get() = when {
        presetMode -> "preset"
        careerMode -> "career"
        rankMode -> "rank"
        cardMode -> "card"
        adventureOnly -> "only"
        scheduleMode -> "custom"
        solverMode -> "auto"
        workFirst -> "work"
        else -> "mix"
    }

    /** 与首页职业选择器的可见范围一致。其他模式只保留用户设置，不限制候选岗位。 */
    val activeWorkCareer: Long get() = when (mode) {
        "work" -> workCareerType
        "auto" -> if (autoGoal == AutoGoal.POINTS) workCareerType else 0L
        "preset" -> if (presetSchedule == io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_POINTS_SAFE) workCareerType else 0L
        "rank" -> if (rankTrack == RankPlanner.Track.WORK) workCareerType else 0L
        else -> 0L
    }

    // ———— 冲榜运行时有效护栏（绝不覆写用户持久化日常设置，退出冲榜立即无痕恢复） ————
    val effectiveStaminaFloor: Int get() = if (rankMode) maxOf(staminaFloor, 60) else staminaFloor
    val effectiveCleanFloor: Int get() = if (rankMode) maxOf(cleanFloor, 60) else cleanFloor
    val effectiveScreenPauseOn: Boolean get() = !rankMode && screenPauseOn
    val effectiveNightPauseOn: Boolean get() = !rankMode && nightPauseOn
    val effectiveRecallEnabled: Boolean get() = rankMode || recallEnabled
    val effectiveRecallMode: String get() = if (rankMode) "immediate" else recallMode
    val effectiveAutoHireFriend: Boolean get() = !rankMode && autoHireFriend
    /** 强约束雇大号打工在冲榜模式与大号模式下自动挂起防卡死（与 effectiveAutoHireFriend 口径一致）。 */
    val effectiveLinkWorkHireOn: Boolean get() = !rankMode && linkOn && !linkConfig.isMainRole && linkWorkHireOn && linkConfig.cleanMainUin.isNotEmpty()
    /** 当前是否处于「极致冲榜」（仅冲榜模式且用户显式打开极致冲榜开关时生效）。 */
    val effectiveRankTurbo: Boolean get() = rankMode && rankTurboOn
    val effectivePkOn: Boolean get() = if (rankMode) rankPkOn else pkOn
    /** 极致冲榜期间屏蔽结算广告（避免每轮 15~45s 阻塞；事后可通过「历史广告补领」补回金币）。 */
    val effectiveAdCoinOn: Boolean get() = !effectiveRankTurbo && adCoinOn
    /** 极致冲榜期间同步屏蔽 v2701 学习结算广告，保持冲刺衔接节奏。 */
    val effectiveAdStudyOn: Boolean get() = !effectiveRankTurbo && adStudyOn
    /** 聚合后的 v2701 打工委托刷新与选单策略配置。 */
    val workOfferConfig: WorkOfferPolicy.Config
        get() = WorkOfferPolicy.Config(
            refreshEnabled = workRefreshOn,
            freeRefreshEnabled = workRefreshFreeOn,
            ticketRefreshEnabled = workRefreshTicketOn,
            strategy = WorkOfferPolicy.Strategy.of(workOfferStrategy),
            minQuality = WorkOfferPolicy.MinQuality.of(workRefreshMinQuality),
            maxTicketsPerRound = workRefreshMaxTickets,
            ticketReserve = workRefreshTicketReserve,
            allowMoodCost = workAllowMoodCost,
            biscuitPrice = biscuitPrice,
            soapPrice = soapPrice,
        )
    /** 聚合后的 v2701 加速沙漏策略配置。 */
    val hourglassConfig: HourglassPolicy.Config
        get() = HourglassPolicy.Config(
            enabled = hourglassOn,
            scope = HourglassPolicy.Scope.of(hourglassScope),
            strategy = HourglassPolicy.Strategy.of(hourglassStrategy),
            minRemainMin = hourglassMinRemainMin,
            reserve = hourglassReserve,
            maxPerTask = hourglassMaxPerTask,
            fatigueMode = HourglassPolicy.FatigueMode.of(hourglassFatigueMode),
        )
    /** 极致冲榜期间关键唤醒升级为强力闹钟，抵抗息屏 Doze 节流。 */
    val effectiveAlarmClockOn: Boolean get() = effectiveRankTurbo || alarmClockOn
    val effectiveSettleBufferMs: Long
        get() = when {
            effectiveRankTurbo -> RANK_TURBO_SETTLE_BUFFER_MS
            rankMode -> RANK_SETTLE_BUFFER_MS
            else -> settleBufferMs
        }
    val effectiveTaskGapSec: Int get() = if (rankMode) 0 else taskGapSec
    val effectiveWorkItemOn: Boolean get() = workItemOn || (rankMode && rankTrack == RankPlanner.Track.WORK)
    val effectiveStudyItemOn: Boolean get() = studyItemOn || (rankMode && rankTrack == RankPlanner.Track.STUDY)
    val effectiveHiredPollOn: Boolean get() = hiredPollOn || rankMode

    /** 聚合后的 v2701 纪念册收集策略配置（手动纪念册模式与疲劳后刷纪念册共用）。 */
    val cardCollectConfig: CardCollectPolicy.Config
        get() = CardCollectPolicy.Config(
            track = CardCollectPolicy.Track.of(cardTrack),
            targetCareerType = cardCareer.coerceAtLeast(0L),
            targetSchoolStage = cardSchoolStage.coerceAtLeast(0),
            targetSchoolGrade = if (cardSchoolStage > 0) cardSchoolGrade.coerceAtLeast(0) else 0,
            studyAttr = cardStudyAttr.ifBlank { FATIGUE_ATTR_AUTO },
            studyGraduateOn = cardStudyGraduateOn,
            strategy = CardCollectPolicy.Strategy.of(cardStrategy),
            freeRefreshEnabled = cardFreeRefresh,
            ticketRefreshEnabled = cardTicketRefresh,
            maxTicketsPerRound = workRefreshMaxTickets,
            ticketReserve = workRefreshTicketReserve,
            allowMoodCost = workAllowMoodCost,
            biscuitPrice = biscuitPrice,
            soapPrice = soapPrice,
        )

    /** 疲劳后动作（8h 或 12h 任一档）是否开启「补修未结课课程」（优先级仅低于冲榜与手动纪念册模式）。 */
    val fatigueStudyUnfinishedOn: Boolean
        get() = !rankMode && !cardMode &&
            (fatigueAction == FATIGUE_ACTION_STUDY_UNFINISHED || heavyFatigueAction == FATIGUE_ACTION_STUDY_UNFINISHED)

    /** 疲劳后动作（8h 或 12h 任一档）是否开启「刷纪念册」。 */
    val fatigueCollectCardsOn: Boolean
        get() = !rankMode && !cardMode &&
            (fatigueAction == FATIGUE_ACTION_COLLECT_CARDS || heavyFatigueAction == FATIGUE_ACTION_COLLECT_CARDS)

    /** 疲劳后动作（8h 或 12h 任一档）是否开启「去冒险」。 */
    val fatigueAdventureOn: Boolean
        get() = !rankMode && !cardMode &&
            (fatigueAction == FATIGUE_ACTION_ADVENTURE || heavyFatigueAction == FATIGUE_ACTION_ADVENTURE)

    /** 是否配置了任意一档（8h 或 12h）疲劳后接管动作。 */
    val hasAnyFatiguePostAction: Boolean
        get() = !rankMode && !cardMode &&
            (fatigueAction != FATIGUE_ACTION_NONE || heavyFatigueAction != FATIGUE_ACTION_NONE)

    /** 是否应由结算后/定时杂事触发职业树自动解锁。 */
    fun shouldRunPeriodicJobUnlock(): Boolean =
        jobAutoUnlockOn && (jobAutoUnlockScope == JobAutoUnlocker.SCOPE_ALL || careerMode)

    companion object {
        /** 常规冲榜模式结算缓冲（ms）。 */
        const val RANK_SETTLE_BUFFER_MS: Long = 2_000L
        /** 极致冲榜模式结算缓冲（ms）：配合 135004 短重试将每轮衔接压缩至 3~5s。 */
        const val RANK_TURBO_SETTLE_BUFFER_MS: Long = 1_200L

        const val FATIGUE_ACTION_NONE = "none"
        const val FATIGUE_ACTION_STUDY_UNFINISHED = "study_unfinished"
        const val FATIGUE_ACTION_COLLECT_CARDS = "collect_cards"
        const val FATIGUE_ACTION_ADVENTURE = "adventure"
        const val FATIGUE_ATTR_AUTO = "auto"

        fun attrOf(name: String): Attr = when (name) { "智力" -> Attr.INTEL; "魅力" -> Attr.CHARM; else -> Attr.STRENGTH }

        fun hireFeedFromPrefs(sp: SharedPreferences) = HireFeedPlan(
            mode = K.string(sp, K.HIRE_FEED_MODE),
            count = K.int(sp, K.HIRE_FEED_COUNT),
            target = K.int(sp, K.HIRE_FEED_TARGET),
        )

        fun fromPrefs(sp: SharedPreferences): RunnerConfig {
            val mode = K.string(sp, K.ADV_MODE).let { if (it == "off") "mix" else it }
            val attrName = K.string(sp, K.ATTR)
            return RunnerConfig(
                targetAttr = attrOf(attrName),
                balancedStudy = attrName == "均衡",
                goldReserve = K.int(sp, K.GOLD_RESERVE),
                attrLossBudget = K.int(sp, K.ATTR_LOSS_BUDGET),
                staminaFloor = K.int(sp, K.STAMINA_FLOOR),
                cleanFloor = K.int(sp, K.CLEAN_FLOOR),
                moodAdvFloor = K.int(sp, K.MOOD_ADV_FLOOR),
                feedFullOn = K.bool(sp, K.FEED_FULL_ON),
                adventureMaxPerDay = K.int(sp, K.ADV_MAX),
                recallEnabled = K.bool(sp, K.RECALL_ON),
                recallMode = K.string(sp, K.RECALL_MODE),
                recallExternalOn = K.bool(sp, K.RECALL_EXTERNAL_ON),
                autoHireFriend = K.bool(sp, K.HIRE_ON),
                hireMaxPerDay = K.int(sp, K.HIRE_MAX),
                hireFeed = hireFeedFromPrefs(sp),
                autoBuySupplies = K.bool(sp, K.AUTO_BUY),
                adventureOnly = mode == "only",
                adventureOnlyName = K.string(sp, K.ADV_ONLY_NAME),
                autoAdvName = K.string(sp, K.AUTO_ADV_NAME),
                weatherRecallOn = K.bool(sp, K.ADV_WEATHER_RECALL_ON),
                solverMode = mode == "auto",
                autoGoal = when (K.string(sp, K.AUTO_GOAL)) { "gold" -> AutoGoal.GOLD; "points" -> AutoGoal.POINTS; else -> AutoGoal.ATTR },
                biscuitPrice = K.int(sp, K.BISCUIT_PRICE),
                soapPrice = K.int(sp, K.SOAP_PRICE),
                studyBrake = K.string(sp, K.STUDY_BRAKE),
                workFirst = mode == "work",
                workCareerType = K.long(sp, K.WORK_CAREER),
                hireReminder = K.bool(sp, K.HIRE_ALERT_ON),
                scheduleJson = K.string(sp, K.SCHEDULE_JSON),
                scheduleMode = mode == "custom",
                presetMode = mode == "preset",
                presetSchedule = K.string(sp, K.PRESET_SCHEDULE),
                pkOn = K.bool(sp, K.PK_ON),
                pkMaxPerDay = K.int(sp, K.PK_MAX),
                settleViewOn = K.bool(sp, K.SETTLE_VIEW_ON),
                learnRewardsOn = K.bool(sp, K.LEARN_REWARDS_ON),
                progressOn = K.bool(sp, K.PROGRESS_ON),
                mailCheckOn = K.bool(sp, K.MAIL_CHECK_ON),
                checkinFoodOn = K.bool(sp, K.CHECKIN_FOOD_ON),
                coinBagOn = K.bool(sp, K.COINBAG_ON),
                coinBagMaxPerDay = K.int(sp, K.COINBAG_MAX),
                coinBagEveryMin = K.int(sp, K.COINBAG_EVERY_MIN),
                coinBagShareDoubleOn = K.bool(sp, K.COINBAG_SHARE_DOUBLE_ON),
                coinBagShareTargetUin = K.string(sp, K.COINBAG_SHARE_TARGET_UIN),
                svipGiftOn = K.bool(sp, K.SVIP_GIFT_ON),
                diaryLikeOn = K.bool(sp, K.DIARY_LIKE_ON),
                dailyItemOn = K.bool(sp, K.DAILY_ITEM_ON),
                adGiftOn = K.bool(sp, K.AD_GIFT_ON),
                adCoinOn = K.bool(sp, K.AD_COIN_ON),
                adBackgroundClaimOn = K.bool(sp, K.AD_BACKGROUND_CLAIM_ON),
                alarmClockOn = K.bool(sp, K.ALARM_CLOCK_ON),
                workItemOn = K.bool(sp, K.WORK_ITEM_ON),
                studyItemOn = K.bool(sp, K.STUDY_ITEM_ON),
                patOn = K.bool(sp, K.PAT_ON),
                patSparkOnly = K.bool(sp, K.PAT_SPARK_ONLY),
                friendCareOn = K.bool(sp, K.FRIEND_CARE_ON),
                friendCareMaxPerDay = K.int(sp, K.FRIEND_CARE_MAX),
                friendCareFloor = K.int(sp, K.FRIEND_CARE_FLOOR),
                friendOneClickOn = K.bool(sp, K.FRIEND_ONECLICK_ON),
                friendOneClickMaxPerDay = K.int(sp, K.FRIEND_ONECLICK_MAX),
                dailyReportOn = K.bool(sp, K.DAILY_REPORT_ON),
                mailClaimOn = K.bool(sp, K.MAIL_CLAIM_ON),
                settleClaimOn = K.bool(sp, K.SETTLE_CLAIM_ON),
                attrReadOn = K.bool(sp, K.ATTR_READ_ON),
                expReadOn = K.bool(sp, K.EXP_READ_ON),
                pkMarginPct = K.int(sp, K.PK_MARGIN),
                sparkOn = K.bool(sp, K.SPARK_ON),
                sparkMaxPerDay = K.int(sp, K.SPARK_MAX),
                sparkPerRound = K.int(sp, K.SPARK_PER_ROUND),
                sparkRemindOn = K.bool(sp, K.SPARK_REMIND_ON),
                sparkReturnOn = K.bool(sp, K.SPARK_RETURN_ON),
                sparkTonightOn = K.bool(sp, K.SPARK_TONIGHT_ON),
                sparkTonightAtMin = K.int(sp, K.SPARK_TONIGHT_AT),
                hiredPollOn = K.bool(sp, K.HIRED_POLL_ON),
                feedPushOn = K.bool(sp, K.FEED_PUSH_ON),
                taskGapSec = K.int(sp, K.SHORT_ADV_GAP_S),
                settleBufferMs = K.int(sp, K.SETTLE_BUFFER_S) * 1000L,
                encourageTimes = K.int(sp, K.ENCOURAGE_TIMES),
                screenPauseOn = K.bool(sp, K.SCREEN_PAUSE_ON),
                nightPauseOn = K.bool(sp, K.NIGHT_PAUSE_ON),
                nightPauseStartMin = K.int(sp, K.NIGHT_PAUSE_START),
                nightPauseEndMin = K.int(sp, K.NIGHT_PAUSE_END),
                careerMode = mode == "career",
                careerTarget = CareerPlanner.CareerTarget.of(K.string(sp, K.CAREER_TARGET)),
                careerAfterDone = K.string(sp, K.CAREER_AFTER_DONE),
                careerPrevMode = K.string(sp, K.CAREER_PREV_MODE),
                careerHiddenPushTired = K.bool(sp, K.CAREER_HIDDEN_PUSH_TIRED),
                jobAutoUnlockOn = K.bool(sp, K.JOB_AUTO_UNLOCK_ON),
                jobAutoUnlockScope = K.string(sp, K.JOB_AUTO_UNLOCK_SCOPE),
                jobUnlockMaxSingle = K.int(sp, K.JOB_UNLOCK_MAX_SINGLE),
                jobUnlockMaxDaily = K.int(sp, K.JOB_UNLOCK_MAX_DAILY),
                rankMode = mode == "rank",
                rankTrack = RankPlanner.Track.of(K.string(sp, K.RANK_TRACK)),
                rankAfterDone = K.string(sp, K.RANK_AFTER_DONE),
                rankPrevMode = K.string(sp, K.RANK_PREV_MODE),
                rankPkOn = K.bool(sp, K.RANK_PK_ON),
                rankTurboOn = K.bool(sp, K.RANK_TURBO_ON),
                rankTargetWeekMonday = K.int(sp, K.RANK_TARGET_WEEK),
                modeReturnAt = K.long(sp, K.MODE_RETURN_AT),
                modeReturnTo = K.string(sp, K.MODE_RETURN_TO),
                modeReturnFrom = K.string(sp, K.MODE_RETURN_FROM),
                linkOn = K.bool(sp, K.LINK_ON),
                linkRole = K.string(sp, K.LINK_ROLE),
                linkMainUin = K.string(sp, K.LINK_MAIN_UIN),
                linkMainName = K.string(sp, K.LINK_MAIN_NAME),
                linkPkHireOn = K.bool(sp, K.LINK_PK_HIRE_ON),
                linkPkHireTarget = K.int(sp, K.LINK_PK_HIRE_TARGET),
                linkPkCycleRehireOn = K.bool(sp, K.LINK_PK_CYCLE_REHIRE_ON),
                linkPkFillTenOn = K.bool(sp, K.LINK_PK_FILL_TEN_ON),
                linkWorkHireOn = K.bool(sp, K.LINK_WORK_HIRE_ON),
                linkWorkWaitPolicy = K.string(sp, K.LINK_WORK_WAIT_POLICY),
                linkWorkCapFallback = K.bool(sp, K.LINK_WORK_CAP_FALLBACK),
                linkPkLoseOn = K.bool(sp, K.LINK_PK_LOSE_ON),
                linkPkLoseTarget = K.int(sp, K.LINK_PK_LOSE_TARGET),
                linkPkLoseTiming = K.string(sp, K.LINK_PK_LOSE_TIMING),
                linkPartnerUins = K.string(sp, K.LINK_PARTNER_UINS),
                linkPartnerRecallMode = K.string(sp, K.LINK_PARTNER_RECALL_MODE),
                workRefreshOn = K.bool(sp, K.WORK_REFRESH_ON),
                workRefreshFreeOn = K.bool(sp, K.WORK_REFRESH_FREE_ON),
                workRefreshTicketOn = K.bool(sp, K.WORK_REFRESH_TICKET_ON),
                workOfferStrategy = K.string(sp, K.WORK_OFFER_STRATEGY),
                workRefreshMinQuality = K.string(sp, K.WORK_REFRESH_MIN_QUALITY),
                workRefreshMaxTickets = K.int(sp, K.WORK_REFRESH_MAX_TICKETS),
                workRefreshTicketReserve = K.int(sp, K.WORK_REFRESH_TICKET_RESERVE),
                workAllowMoodCost = K.bool(sp, K.WORK_ALLOW_MOOD_COST),
                adStudyOn = K.bool(sp, K.AD_STUDY_ON),
                hourglassOn = K.bool(sp, K.HOURGLASS_ON),
                hourglassScope = K.string(sp, K.HOURGLASS_SCOPE),
                hourglassStrategy = K.string(sp, K.HOURGLASS_STRATEGY),
                hourglassFatigueMode = K.string(sp, K.HOURGLASS_FATIGUE_MODE),
                hourglassMinRemainMin = K.int(sp, K.HOURGLASS_MIN_REMAIN_MIN),
                hourglassReserve = K.int(sp, K.HOURGLASS_RESERVE),
                hourglassMaxPerTask = K.int(sp, K.HOURGLASS_MAX_PER_TASK),
                fatigueAction = K.string(sp, K.FATIGUE_ACTION),
                heavyFatigueAction = K.string(sp, K.HEAVY_FATIGUE_ACTION),
                fatigueStudyAttr = K.string(sp, K.FATIGUE_STUDY_ATTR),
                cardMode = mode == "card",
                cardTrack = K.string(sp, K.CARD_TRACK),
                cardCareer = K.long(sp, K.CARD_CAREER),
                cardSchoolStage = K.int(sp, K.CARD_SCHOOL_STAGE),
                cardSchoolGrade = K.int(sp, K.CARD_SCHOOL_GRADE),
                cardStudyAttr = K.string(sp, K.CARD_STUDY_ATTR),
                cardStudyGraduateOn = K.bool(sp, K.CARD_STUDY_GRADUATE_ON),
                cardStrategy = K.string(sp, K.CARD_STRATEGY),
                cardFreeRefresh = K.bool(sp, K.CARD_FREE_REFRESH),
                cardTicketRefresh = K.bool(sp, K.CARD_TICKET_REFRESH),
                cardAfterDone = K.string(sp, K.CARD_AFTER_DONE),
                cardPrevMode = K.string(sp, K.CARD_PREV_MODE),
            )
        }
    }

    /** 一行人读摘要（启动日志/诊断）。 */
    fun summary(): String =
        "目标=${if (balancedStudy) "均衡" else targetAttr.toString()} 模式=$mode${if (solverMode && autoAdvName.isNotBlank()) " 最优冒险=$autoAdvName" else ""} 打工方向=${if (activeWorkCareer > 0) "type=$activeWorkCareer" else "自动"} 预留=$goldReserve 地板=$staminaFloor/$cleanFloor " +
            "召回=${if (effectiveRecallEnabled) effectiveRecallMode else "关"}${if (recallExternalOn) "+外部" else ""} 雇佣=${if (!effectiveAutoHireFriend) "关" else if (hireMaxPerDay < 0) "开·不限" else "开≤$hireMaxPerDay 次/天"} PK=${if (effectivePkOn) "≤$pkMaxPerDay/天" else "关"} " +
            "结算明细=$settleViewOn 实收校准=$learnRewardsOn 信箱=${if (mailClaimOn) "领" else if (mailCheckOn) "提醒" else "关"} 签到=$checkinFoodOn 福袋=$coinBagOn SVIP礼包=$svipGiftOn 日记点赞=$diaryLikeOn 每日道具=$dailyItemOn 广告福利=$adGiftOn 结算广告=$effectiveAdCoinOn 打工道具=$effectiveWorkItemOn 学习道具=$effectiveStudyItemOn 代照顾=$friendCareOn 一键照顾=$friendOneClickOn " +
            "火花=${if (sparkOn) "全部好友 ${sparkPerRound}人/轮" + (if (sparkMaxPerDay > 0) " ≤$sparkMaxPerDay/天" else "") else "关"} 摸好友=${if (patOn) (if (patSparkOnly) "只摸火花好友" else "全部好友") else "关"} 回踩=$sparkReturnOn PK余量=$pkMarginPct% 查被雇=$effectiveHiredPollOn 鼓励=${encourageTimes}次/趟 " +
            "雇佣喂食=${hireFeed.summary()} " +
            "开职业=${careerTarget.key}/${careerAfterDone}/${careerPrevMode}${if (careerHiddenPushTired) "/疲惫强推" else ""} " +
            "冲榜=${rankTrack.key}/${rankAfterDone}/${rankPrevMode}${if (rankPkOn) "/带PK" else ""}${if (rankTurboOn) "/极致" else ""}${if (rankTargetWeekMonday > 0) "/周=$rankTargetWeekMonday" else ""} " +
            "纪念册=${cardTrack}/${if (cardCareer > 0) "职业=$cardCareer" else "职业自动"}/${if (cardSchoolStage > 0) "学园=$cardSchoolStage${if (cardSchoolGrade > 0) "-${cardSchoolGrade}年级" else ""}" else "学园自动"}/$cardStudyAttr/冲毕业=$cardStudyGraduateOn/$cardStrategy/免费刷=$cardFreeRefresh/券刷=$cardTicketRefresh/$cardAfterDone " +
            "职业自动解锁=${if (!jobAutoUnlockOn) "关" else "$jobAutoUnlockScope(单≤$jobUnlockMaxSingle/日≤$jobUnlockMaxDaily)"} " +
            "大小号联动=${if (!linkOn) "关" else when (linkConfig.normalizedRole) {
                AccountLinkPolicy.ROLE_MAIN -> "开(大号 伙伴=${linkConfig.partnerUinSet().size}/$linkPartnerRecallMode)"
                AccountLinkPolicy.ROLE_ALT -> "开(小号 大号=${linkConfig.cleanMainUin.ifEmpty { "无" }} 保镖PK=${if (linkPkHireOn) "$linkPkHireTarget${if (linkPkCycleRehireOn) if (linkPkFillTenOn) "/刷金满10" else "/刷金" else ""}" else "0"} 强雇打工=${if (effectiveLinkWorkHireOn) "$linkWorkWaitPolicy${if (linkWorkCapFallback) "/上限放行" else ""}" else "关"} 送败=${if (linkPkLoseOn) "$linkPkLoseTarget/$linkPkLoseTiming" else "关"})"
                else -> "开(大号=${linkConfig.cleanMainUin.ifEmpty { "无" }} 保镖PK=${if (linkPkHireOn) "$linkPkHireTarget${if (linkPkCycleRehireOn) if (linkPkFillTenOn) "/刷金满10" else "/刷金" else ""}" else "0"} 强雇打工=${if (effectiveLinkWorkHireOn) "$linkWorkWaitPolicy${if (linkWorkCapFallback) "/上限放行" else ""}" else "关"} 送败=${if (linkPkLoseOn) "$linkPkLoseTarget/$linkPkLoseTiming" else "关"} 伙伴=${linkConfig.partnerUinSet().size}/$linkPartnerRecallMode)"
            }} " +
            "v2701=(刷单=${if (workRefreshOn) "$workOfferStrategy/$workRefreshMinQuality/券=${if (workRefreshTicketOn) "≤$workRefreshMaxTickets(留$workRefreshTicketReserve)" else "关"}" else "关"} 沙漏=${if (hourglassOn) "$hourglassScope/$hourglassStrategy/$hourglassFatigueMode(留$hourglassReserve/${if (HourglassPolicy.Strategy.of(hourglassStrategy) == HourglassPolicy.Strategy.FILL_TASK) "能堆满秒结" else "趟≤$hourglassMaxPerTask"})" else "关"} 学广告=$effectiveAdStudyOn 疲劳动作=8h:${when (fatigueAction) { FATIGUE_ACTION_STUDY_UNFINISHED -> "补未结课/$fatigueStudyAttr"; FATIGUE_ACTION_COLLECT_CARDS -> "刷纪念册/$cardTrack"; FATIGUE_ACTION_ADVENTURE -> "去冒险"; else -> "关" }}/12h:${when (heavyFatigueAction) { FATIGUE_ACTION_STUDY_UNFINISHED -> "补未结课/$fatigueStudyAttr"; FATIGUE_ACTION_COLLECT_CARDS -> "刷纪念册/$cardTrack"; FATIGUE_ACTION_ADVENTURE -> "去冒险"; else -> "延续" }})"
}

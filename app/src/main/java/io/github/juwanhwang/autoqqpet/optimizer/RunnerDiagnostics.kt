package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.Wrap

/**
 * 诊断快照文本（设置页“反馈问题”附带）。“此刻会怎么选”是真调了一次决策（纯函数，不发包不改状态），
 * 所以能直接回答“为什么不学习/为什么一直冒险”。
 */
object RunnerDiagnostics {

    fun render(
        config: RunnerConfig, daily: DailyStore, planner: DayPlanner,
        scheduleActive: Boolean, schedule: Schedule, scheduleStatus: String,
        snapshot: Snapshot?, stage: Long?,
        careerSnapshot: CareerPlanner.CareerProgressSnapshot? = null,
        unlockSummary: CareerPlanner.UnlockSummary? = null,
        rankSnapshot: RankPlanner.RankProgressSnapshot? = null,
        view: RunnerView? = null,
    ): String = buildString {
        appendLine("【设置】${config.summary()}")
        if (snapshot == null) appendLine("【读数】快照读失败（下面只有当日计数）")
        else {
            val s = snapshot
            appendLine("【读数】金币=${s.gold} 体力=${s.stamina} 清洁=${s.clean} 饼干=${s.biscuits} 香皂=${s.soap}")
            appendLine("        目录：课程 ${s.courses.size} / 岗位 ${s.jobs.size} / 冒险 ${s.adventures.size}（可做 ${s.adventures.count { it.canDo }}）被削档=${s.penalizedSubs.size}")
            runCatching {
                if (config.rankMode) {
                    val p = RankPlanner.decide(
                        RankPlanner.Input(
                            track = config.rankTrack,
                            nowMs = System.currentTimeMillis(),
                            targetWeekMonday = config.rankTargetWeekMonday,
                            gold = s.gold,
                            stamina = s.stamina,
                            clean = s.clean,
                            canFeed = !s.feedBlocked,
                            canBath = !s.bathBlocked,
                            targetAttr = config.targetAttr,
                            balancedStudy = config.balancedStudy,
                            courses = s.courses,
                            jobs = s.jobs,
                            preferredCareerType = config.activeWorkCareer,
                            todayRounds = if (config.rankTrack == RankPlanner.Track.WORK) daily.count("work") else daily.count("study"),
                        ),
                    )
                    appendLine("【此刻会怎么选】冲榜(${config.rankTrack.label}) ${p.snapshot.phase} —— ${p.snapshot.reason}")
                } else if (scheduleActive) {
                    val r = SchedulePlanner(planner).decide(schedule, daily.scheduleCursor(), { st -> daily.stepProgress(st.id) }, s)
                    appendLine("【此刻会怎么选】${r.decision.kind} ${r.decision.detail} —— ${r.decision.reason}")
                    val wrapDesc = when (schedule.wrap) {
                        Wrap.LOOP -> "回到第一步"
                        Wrap.STOP -> "停下"
                        Wrap.NEXT_SCHEDULE -> "切到下一个排班(${schedule.nextScheduleId.ifBlank { "未指定" }})"
                    }
                    appendLine("【依据】排班第 ${r.cursor + 1}/${schedule.steps.size} 步（第 ${daily.scheduleRound() + 1} 轮）；阻塞=${r.blocked}；跑完一轮=$wrapDesc")
                    schedule.steps.forEachIndexed { i, st ->
                        val (c, mn) = daily.stepProgress(st.id)
                        appendLine("  步 ${i + 1} ${st.summary()} → 已 ${st.progressText(c, mn)}${if (!st.enabled) "（已禁用）" else ""}${if (i == r.cursor) " ← 当前" else ""}")
                    }
                } else {
                    val d = planner.decide(s)
                    appendLine("【此刻会怎么选】${d.kind} ${d.detail} —— ${d.reason}")
                    if (d.trace.isNotEmpty()) appendLine("【依据】${d.trace}")
                }
            }
            s.courses.take(12).forEach {
                val v27Tag = if (it.v2701EventId.isNotEmpty()) "[v2701]" else ""
                val creditTag = if (it.credit > 0) " 学分${it.credit}" else ""
                appendLine("  课$v27Tag ${it.name} ${it.durationMin}min +${it.attrGain}${it.attr}$creditTag 学费${it.fee} can=${it.canDo} rate=${"%.1f".format(planner.courseRate(it))}")
            }
            s.jobs.take(16).forEach {
                val v27Tag = if (it.v2701EventId.isNotEmpty()) "[v2701/${io.github.juwanhwang.autoqqpet.pet.V2701Proto.qualityLabel(it.quality)}]" else ""
                appendLine("  岗$v27Tag ${it.name} ${it.durationMin}min 金币${if (it.incomeKnown) it.income.toString() + (if (it.incomeLearned) "(实收均值)" else "") else "?"} 工分${it.points} can=${it.canDo} rate=${"%.1f".format(planner.jobRate(it))}")
            }
            s.adventures.forEach { appendLine("  冒险 ${it.name} ${if (it.durationSec in 1..299) "${it.durationSec}s" else "${it.durationMin}min"} can=${it.canDo} rate=${"%.1f".format(planner.adventureRate(it))}") }
        }
        appendLine("【学园阶段】${stage ?: "?"}")
        val hasUnlockActivity = unlockSummary != null && (unlockSummary.todayCount > 0 || unlockSummary.pendingCount > 0 || unlockSummary.lastAt > 0L)
        if (config.careerMode || config.jobAutoUnlockOn || careerSnapshot != null || hasUnlockActivity) {
            appendLine("【开职业与自动解锁】模式=${if (config.careerMode) "开职业(${config.careerTarget.cn}, 完成后=${config.careerAfterDone}, 原模式=${config.careerPrevMode}, 三隐藏疲惫强推=${config.careerHiddenPushTired})" else config.mode}")
            val u = unlockSummary ?: CareerPlanner.UnlockSummary(
                enabled = config.jobAutoUnlockOn,
                scope = config.jobAutoUnlockScope,
                todaySpent = daily.jobUnlockSpentToday(),
                todayCount = daily.jobUnlockCountToday(),
                pendingCount = daily.jobUnlockPending().size,
                lastText = daily.lastJobUnlockText(),
                lastAt = daily.lastJobUnlockAt(),
            )
            appendLine("        自动解锁=${if (u.enabled) "开(${u.scope}, 单次≤${config.jobUnlockMaxSingle}, 每日≤${config.jobUnlockMaxDaily})" else "关"} 今日已解锁=${u.todayCount}次/花${u.todaySpent}金币 待确认=${u.pendingCount}${if (u.lastText.isNotBlank()) " 最近=${u.lastText}" else ""}")
            careerSnapshot?.let { cs ->
                appendLine("        开职业进度：阶段=${cs.phase} 目标=${cs.target} 当前=${cs.activeName.ifBlank { "-" }}(${cs.activeAttr.ifBlank { "-" }}) 原因=${cs.reason}")
                if (cs.hidden.isNotEmpty()) {
                    appendLine("        三隐藏：" + cs.hidden.joinToString(" | ") { h ->
                        "${h.name}(${h.attr}${h.cur})=${if (h.unlocked) "已解锁" else if (h.canUnlock) "可解锁(${h.price}金)" else "未解锁"}${if (h.active) "*" else ""}"
                    })
                }
                cs.master?.let { m ->
                    if (m.pointsText.isNotBlank()) appendLine("        ${m.pointsText}")
                    appendLine("        万象宗师：${if (m.unlocked) "已解锁" else if (m.canUnlock) "可解锁(${m.price}金)" else "未解锁"} 力量${m.strength}/智力${m.intel}/魅力${m.charm} (目标${m.goal})")
                }
            }
        }
        if (config.rankMode || rankSnapshot != null) {
            appendLine("【一键冲榜】赛道=${config.rankTrack.label} 定榜后=${config.rankAfterDone}(原=${config.rankPrevMode}) 目标周=${config.rankTargetWeekMonday} 冲榜PK=${config.rankPkOn} 极致冲榜=${config.rankTurboOn}")
            rankSnapshot?.let { rs ->
                appendLine("        冲榜进度：阶段=${rs.phase} 第${rs.dayIndex}天 今日${rs.todayRounds}轮 里程碑=${rs.nextMilestoneText} 原因=${rs.reason}")
            }
        }
        val linkPkHireDone = daily.count(AccountLinkPolicy.KEY_PK_HIRE_DONE)
        val linkWorkHireDone = daily.count(AccountLinkPolicy.KEY_WORK_HIRE_DONE)
        val linkPkLoseLosses = daily.count(AccountLinkPolicy.KEY_PK_LOSE_LOSSES)
        val linkPkLoseAttempts = daily.count(AccountLinkPolicy.KEY_PK_LOSE_ATTEMPTS)
        val linkPkLoseStreak = daily.count(AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK)
        if (config.linkOn || linkPkHireDone > 0 || linkWorkHireDone > 0 || linkPkLoseLosses > 0 || linkPkLoseAttempts > 0) {
            val lc = config.linkConfig
            appendLine(
                "【大小号联动】开关=${if (config.linkOn) "开" else "关"} 角色=${when (lc.normalizedRole) {
                    AccountLinkPolicy.ROLE_MAIN -> "大号"
                    AccountLinkPolicy.ROLE_ALT -> "小号"
                    else -> "兼容自动"
                }} 目标大号=${lc.cleanMainUin.ifBlank { "未设" }} " +
                    "雇PK=${!lc.isMainRole && lc.pkHireOn}($linkPkHireDone/${lc.pkHireTarget}${if (lc.pkCycleRehireOn) ",刷金合约=${daily.count(AccountLinkPolicy.KEY_PK_HIRE_CONTRACTS)}/${lc.pkHireTarget}${if (lc.pkFillTenOn) "·满10" else ""}" else ""}${if (daily.count(AccountLinkPolicy.KEY_PK_HIRE_CAPPED) > 0) "·上限" else ""}) " +
                    "强雇工=${!lc.isMainRole && lc.workHireOn}($linkWorkHireDone 次,策略=${lc.workWaitPolicy},上限放行=${lc.workCapFallback}${if (AccountLinkPolicy.isMainCappedToday(lc.cleanMainUin, daily.workMainCappedUin(), daily.count(AccountLinkPolicy.KEY_WORK_MAIN_CAPPED) > 0)) "·大号上限" else ""}) " +
                    "送败=${!lc.isMainRole && lc.pkLoseOn}($linkPkLoseLosses/${lc.pkLoseTarget},试$linkPkLoseAttempts,连赢$linkPkLoseStreak,时机=${lc.pkLoseTiming}${if (daily.count(AccountLinkPolicy.KEY_PK_LOSE_CAPPED) > 0) "·上限" else ""}) " +
                    "伙伴=${lc.partnerUinSet().size}人(召回=${lc.partnerRecallMode})",
            )
        }
        val todayFreeRefresh = daily.count(DailyStore.COUNT_WORK_REFRESH_FREE)
        val todayTicketRefresh = daily.count(DailyStore.COUNT_WORK_REFRESH_TICKET)
        val todayHgUsed = daily.count(DailyStore.COUNT_HOURGLASS_USED)
        val todayHgSavedSec = daily.count(DailyStore.COUNT_HOURGLASS_SAVED_SEC)
        val v27Detected = view?.v2701Enabled == true || view?.story?.isV2701 == true
        if (v27Detected || config.workRefreshOn || config.hourglassOn || config.adStudyOn ||
            todayFreeRefresh > 0 || todayTicketRefresh > 0 || todayHgUsed > 0
        ) {
            val freeLeft = view?.v2701FreeRefreshLeft?.takeIf { it >= 0 }?.toString() ?: "?"
            val tickets = view?.v2701RefreshTickets?.takeIf { it >= 0L }?.toString() ?: "?"
            val hgCount = view?.v2701HourglassCount?.takeIf { it >= 0L }?.toString() ?: "?"
            appendLine(
                "【v2701 委托与沙漏】协议=${if (v27Detected) "v2701" else "未检出"} " +
                    "刷单=${if (config.workRefreshOn) "开(${config.workOfferStrategy}/${config.workRefreshMinQuality},免费=${config.workRefreshFreeOn},券=${config.workRefreshTicketOn}≤${config.workRefreshMaxTickets}/留${config.workRefreshTicketReserve})" else "关"} " +
                    "沙漏=${if (config.hourglassOn) "开(${config.hourglassScope}/${config.hourglassStrategy}/${config.hourglassFatigueMode},留${config.hourglassReserve},${if (config.hourglassStrategy == HourglassPolicy.Strategy.FULL_45.key) "整批${HourglassPolicy.FULL_BATCH_TARGET}" else "趟≤${config.hourglassMaxPerTask}"})" else "关"} " +
                    "学广告=${config.adStudyOn}",
            )
            appendLine(
                "        库存与今日：免费剩$freeLeft / 刷新券$tickets / 沙漏$hgCount ｜ 今日免费刷$todayFreeRefresh / 用券$todayTicketRefresh / 沙漏$todayHgUsed 颗(省${todayHgSavedSec}s)",
            )
        }
        appendLine("【当日计数】${daily.snapshot()}")
        appendLine("【今日实收】${daily.rewards().entries.joinToString(" ") { "${it.key}+${it.value}" }.ifBlank { "暂无" }} ｜ 起始金币 ${daily.goldStart()}")
        appendLine("【历史实收均值】${daily.learnedSummary()}")
        appendLine("【当日决策统计】${daily.decisionStatsText()}")
        appendLine("【台账】${daily.ledgerSummary()}")
        if (scheduleStatus.isNotEmpty()) appendLine("【$scheduleStatus】")
        appendLine("【当日日志】共 ${daily.logLines()} 行（末尾见下）")
        append(daily.logTailChars(100_000))
    }
}

package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs

/**
 * 【一键冲榜】纯函数周榜状态机（零 Android/网络依赖，100% 可单测）。
 *
 * 贴合 QQ 宠物周榜规则（周一 00:00 ～ 周日 22:00）：
 *  1. **周日开启自动卡分冲下周**：周日白天保持满状态不出门（每 5 分钟巡检被雇秒召回），
 *     动态按目录最长可做长档反推开跑时刻（`24:00 - 时长 + 2 分钟余量`，如 4h 工 20:02、135m 课 21:47、120m 课 22:02），
 *     精准跨过周一 00:00 结算吃满卡分且不占周一疲劳；
 *  2. **周一 ～ 周六 24h × 45m 连轴**：无视学习停课线、无视亏本停工、无视夜间息屏暂停、不走午夜截断，全力 45 分钟档连轴刷满 32 轮/天；
 *  3. **冲榜周周日**：每轮按实际剩余时间挑选可完成的任务，预留两分钟结算。
 *  4. **周日 22:00 定榜**：22:01 按设置切换模式或仅提醒。
 */
object RankPlanner {

    /** 冲榜推荐打底金币（低于此值在 UI 给出温和提醒，不阻断运行）。 */
    const val RECOMMENDED_GOLD = 50_000
    /** 卡分跨零点安全余量（分钟）：保证结算落在周一 00:02，绝不因几秒误差提前在周日 23:59 结算翻车。 */
    const val CROSS_MIDNIGHT_BUFFER_MIN = 2
    /** 周日卡分最晚派单时刻（23:55）：已临近零点 5 分钟内则直接等周一 00:00:05 起跑。 */
    const val CROSS_MIDNIGHT_LATEST_LAUNCH_MIN = 23 * 60 + 55
    const val RANK_LOCK_MIN = 22 * 60
    const val FINAL_END_MIN = RANK_LOCK_MIN - 2
    private const val AFTER_LOCK_ACTION_MIN = RANK_LOCK_MIN + 1
    private const val FINALE_MILESTONE = "尾盘按剩余时间选单 · 22:00 定榜"
    /** 周日蓄力期每 5 分钟唤醒巡检一次被雇佣状态（发现即秒召回），临近卡分前自动对齐精确时刻。 */
    const val PREP_POLL_MS = 5 * 60_000L
    /** 异常/缺金币/缺补给重试间隔（60s）。 */
    const val BLOCKED_WAIT_MS = 60_000L

    enum class Track(val key: String, val label: String) {
        WORK("work", "工分榜"),
        STUDY("study", "学分榜"),
        ;

        companion object {
            fun of(raw: String?): Track = when (raw?.trim()?.lowercase()) {
                STUDY.key -> STUDY
                else -> WORK
            }
        }
    }

    enum class Phase(val key: String, val label: String) {
        PREP_WAIT("prep_wait", "周日蓄力等卡分"),
        CROSS_MIDNIGHT("cross_midnight", "跨零点卡分"),
        RUSHING("rushing", "冲榜连轴中"),
        TAIL_FINISHER("tail_finisher", "尾盘收尾"),
        WAIT_LOCK("wait_lock", "等待定榜"),
        DONE("done", "本周已定榜"),
        BLOCKED("blocked", "暂缓等待"),
        ;

        companion object {
            fun of(raw: String?): Phase = entries.firstOrNull { it.key == raw } ?: RUSHING
        }
    }

    /** 实时冲榜进度快照（供首页冲榜卡与空闲主舞台展示）。 */
    data class RankProgressSnapshot(
        val at: Long = 0L,
        val track: String = Track.WORK.key,
        val phase: String = Phase.RUSHING.key,
        val targetWeekMonday: Int = 0,
        /** 0=开榜前周日卡分；1..7=冲榜周周一..周日；8=已定榜。 */
        val dayIndex: Int = 1,
        val nextMilestoneText: String = "",
        val nextMilestoneAt: Long = 0L,
        val reason: String = "",
        val goldWarning: Boolean = false,
        val currentGold: Int = 0,
        val todayRounds: Int = 0,
    )

    sealed interface RankDecision {
        data class DispatchWork(
            val job: JobInfo,
            val isCrossMidnight: Boolean = false,
            val isTailFinisher: Boolean = false,
            val reason: String,
        ) : RankDecision

        data class DispatchStudy(
            val course: CourseInfo,
            val isCrossMidnight: Boolean = false,
            val isTailFinisher: Boolean = false,
            val reason: String,
        ) : RankDecision

        data class NeedPreCare(
            val needStamina: Int,
            val needClean: Int,
            val taskName: String,
            val reason: String,
        ) : RankDecision

        data class WaitUntil(
            val untilMs: Long,
            val checkEveryMs: Long = PREP_POLL_MS,
            val reason: String,
        ) : RankDecision

        data class Done(val reason: String) : RankDecision
        data class Blocked(val waitMs: Long = BLOCKED_WAIT_MS, val reason: String) : RankDecision
    }

    data class PlanResult(
        val decision: RankDecision,
        val snapshot: RankProgressSnapshot,
    )

    data class Input(
        val track: Track,
        val nowMs: Long,
        val zone: ZoneId = ZoneId.systemDefault(),
        /** 持久化目标冲榜周周一的本地纪元日号；0=按当前星期自动判定（周日→下周一，周一~周六→本周一）。 */
        val targetWeekMonday: Int = 0,
        val gold: Int = 0,
        val stamina: Int = 100,
        val clean: Int = 100,
        val canFeed: Boolean = true,
        val canBath: Boolean = true,
        val targetAttr: Attr = Attr.STRENGTH,
        val balancedStudy: Boolean = false,
        val courses: List<CourseInfo> = emptyList(),
        val jobs: List<JobInfo> = emptyList(),
        val preferredCareerType: Long = 0L,
        val todayRounds: Int = 0,
    )

    /** 计算给定时刻默认锁定的目标冲榜周周一：周日切入默认卡分冲下周，周一～周六切入立即冲本周。 */
    fun defaultTargetWeekMonday(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val date = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val targetMonday = if (date.dayOfWeek == DayOfWeek.SUNDAY) {
            date.plusDays(1)
        } else {
            date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        }
        return targetMonday.toEpochDay().toInt()
    }

    /** 校验并解析有效目标周：若未存或比今天还超前超过 7 天（如设备时钟倒拨）则按当前日期重算。 */
    fun resolveTargetWeekMonday(stored: Int, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toEpochDay().toInt()
        if (stored <= 0 || stored - today > 7) return defaultTargetWeekMonday(nowMs, zone)
        return stored
    }

    /** 按目录最长档位动态反推周日卡分时刻（分钟）：24:00 - 时长 + 2 分钟余量，确保周一 00:02 结算。 */
    fun crossMidnightLaunchMin(durationMin: Int): Int =
        (24 * 60 - durationMin.coerceIn(10, 300) + CROSS_MIDNIGHT_BUFFER_MIN)
            .coerceIn(19 * 60, CROSS_MIDNIGHT_LATEST_LAUNCH_MIN)

    fun formatHm(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, 23 * 60 + 59)
        return "%02d:%02d".format(clamped / 60, clamped % 60)
    }

    /** 构造零目录依赖的实时预览快照（供暂停态、进行中长任务、切模式即时展示）。 */
    fun buildPreviewSnapshot(
        track: Track,
        nowMs: Long,
        targetWeekMonday: Int,
        gold: Int = 0,
        todayRounds: Int = 0,
        busyLabel: String = "",
        reasonOverride: String? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): RankProgressSnapshot {
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val date = zdt.toLocalDate()
        val todayDay = date.toEpochDay().toInt()
        val nowMin = zdt.hour * 60 + zdt.minute
        val weekMonday = resolveTargetWeekMonday(targetWeekMonday, nowMs, zone)
        val diff = todayDay - weekMonday
        val goldWarn = gold in 0 until RECOMMENDED_GOLD
        val defaultLaunchMin = if (track == Track.WORK) 20 * 60 + 2 else 21 * 60 + 47
        val (phase, dayIdx, milestoneText, milestoneAt, defaultReason) = when {
            diff < 0 -> {
                val launchAt = epochAt(date, defaultLaunchMin, zone)
                if (nowMin < defaultLaunchMin) {
                    Quintuple(
                        Phase.PREP_WAIT, 0,
                        "今晚约 ${formatHm(defaultLaunchMin)} 跨零点卡分",
                        launchAt,
                        if (busyLabel.isNotBlank()) "进行中「$busyLabel」· 结束后保留满状态等今晚卡分"
                        else "周日白天保持满状态不出门，约 ${formatHm(defaultLaunchMin)} 自动跨零点卡分",
                    )
                } else {
                    val monAt = epochAt(date.plusDays(1), 0, zone) + 5_000L
                    Quintuple(
                        Phase.CROSS_MIDNIGHT, 0,
                        "跨过周一 00:00 结算入新周榜",
                        monAt,
                        if (busyLabel.isNotBlank()) "跨零点卡分进行中「$busyLabel」" else "已到卡分窗口，准备派出跨零点长单",
                    )
                }
            }
            diff in 0..5 -> {
                val dayNum = diff + 1
                Quintuple(
                    Phase.RUSHING, dayNum,
                    "第 $dayNum/7 天 · 全天 45 分钟连轴（目标 32 轮/天）",
                    0L,
                    if (busyLabel.isNotBlank()) "第 $dayNum/7 天冲榜中「$busyLabel」（今日已完成 $todayRounds 轮）"
                    else "第 $dayNum/7 天冲榜连轴中（今日已完成 $todayRounds 轮）",
                )
            }
            diff == 6 && nowMin >= FINAL_END_MIN -> finaleWait(date, nowMs, zone, track)
            diff == 6 -> Quintuple(
                Phase.RUSHING, 7, FINALE_MILESTONE, epochAt(date, RANK_LOCK_MIN, zone),
                if (busyLabel.isNotBlank()) "周日冲刺「$busyLabel」· 预留 2 分钟结算"
                else "周日冲刺中（今日 $todayRounds 轮）· 预留 2 分钟结算",
            )
            else -> Quintuple(Phase.DONE, 8, "本周已定榜", 0L, "目标冲榜周已结束")
        }
        return RankProgressSnapshot(
            at = nowMs,
            track = track.key,
            phase = phase.key,
            targetWeekMonday = weekMonday,
            dayIndex = dayIdx,
            nextMilestoneText = milestoneText,
            nextMilestoneAt = milestoneAt,
            reason = reasonOverride?.takeIf { it.isNotBlank() } ?: defaultReason,
            goldWarning = goldWarn,
            currentGold = gold,
            todayRounds = todayRounds,
        )
    }

    /** 核心纯决策：给定当前时间、目标周与目录，产出下一步精准动作与进度快照。 */
    fun decide(input: Input): PlanResult {
        val zdt = Instant.ofEpochMilli(input.nowMs).atZone(input.zone)
        val date = zdt.toLocalDate()
        val todayDay = date.toEpochDay().toInt()
        val nowMin = zdt.hour * 60 + zdt.minute
        val weekMonday = resolveTargetWeekMonday(input.targetWeekMonday, input.nowMs, input.zone)
        val diff = todayDay - weekMonday
        val goldWarn = input.gold in 0 until RECOMMENDED_GOLD

        fun snap(
            phase: Phase,
            dayIdx: Int,
            milestoneText: String,
            milestoneAt: Long,
            reason: String,
        ) = RankProgressSnapshot(
            at = input.nowMs,
            track = input.track.key,
            phase = phase.key,
            targetWeekMonday = weekMonday,
            dayIndex = dayIdx,
            nextMilestoneText = milestoneText,
            nextMilestoneAt = milestoneAt,
            reason = reason,
            goldWarning = goldWarn,
            currentGold = input.gold,
            todayRounds = input.todayRounds,
        )

        // 1. 已超过目标冲榜周（例如离线跨过周日 22:00）→ 立即结束，不自动续烧第二周金币
        if (diff > 6) {
            val reason = "目标冲榜周已定榜结束"
            return PlanResult(RankDecision.Done(reason), snap(Phase.DONE, 8, "已定榜", 0L, reason))
        }

        // 2. 开榜前周日（diff == -1）：跨零点卡分蓄力 + 精准起跑
        if (diff < 0) {
            return decidePrepSunday(input, date, nowMin, weekMonday, ::snap)
        }

        // 3. 冲榜周周日（diff == 6）：22:00 定榜，22:01 执行定榜后的操作
        if (diff == 6) {
            return decideFinaleSunday(input, date, ::snap)
        }

        // 4. 冲榜周周一 ～ 周六（diff in 0..5）：24h × 45m 连轴冲刺
        val dayNum = diff + 1
        val milestone = "第 $dayNum/7 天 · 全天 45 分钟连轴（目标 32 轮/天）"
        return when (input.track) {
            Track.WORK -> {
                val job = pickWork45(input.jobs, input.preferredCareerType)
                dispatchOrBlockWork(input, job, isCrossMidnight = false, isTailFinisher = false, dayIdx = dayNum, milestone = milestone, milestoneAt = 0L, snap = ::snap)
            }
            Track.STUDY -> {
                val course = pickStudy45(input.courses, input.targetAttr, input.balancedStudy)
                dispatchOrBlockStudy(input, course, isCrossMidnight = false, isTailFinisher = false, dayIdx = dayNum, milestone = milestone, milestoneAt = 0L, snap = ::snap)
            }
        }
    }

    private fun decidePrepSunday(
        input: Input,
        date: LocalDate,
        nowMin: Int,
        weekMonday: Int,
        snap: (Phase, Int, String, Long, String) -> RankProgressSnapshot,
    ): PlanResult {
        val nextMondayZeroMs = epochAt(date.plusDays(1), 0, input.zone) + 5_000L
        if (nowMin >= CROSS_MIDNIGHT_LATEST_LAUNCH_MIN) {
            val reason = "临近周一 00:00 开榜，00:00 立即开始 45 分钟连轴冲榜"
            return PlanResult(
                RankDecision.WaitUntil(nextMondayZeroMs, checkEveryMs = 30_000L, reason = reason),
                snap(Phase.PREP_WAIT, 0, "周一 00:00 准时起跑", nextMondayZeroMs, reason),
            )
        }
        return when (input.track) {
            Track.WORK -> {
                val job = pickCrossMidnightWork(input.jobs, input.preferredCareerType, nowMin)
                if (job == null) {
                    val reason = if (input.jobs.isEmpty()) {
                        "周日卡分未读到可用长档打工岗位，60 秒后重读目录"
                    } else {
                        "临近周一 00:00 开榜，保留满状态待 00:00 立即 45 分钟连轴"
                    }
                    return if (input.jobs.isEmpty()) {
                        PlanResult(
                            RankDecision.Blocked(BLOCKED_WAIT_MS, reason),
                            snap(Phase.BLOCKED, 0, "等待读取长档打工目录", 0L, reason),
                        )
                    } else {
                        PlanResult(
                            RankDecision.WaitUntil(nextMondayZeroMs, checkEveryMs = 60_000L, reason = reason),
                            snap(Phase.PREP_WAIT, 0, "周一 00:00 准时起跑", nextMondayZeroMs, reason),
                        )
                    }
                }
                val launchMin = crossMidnightLaunchMin(job.durationMin)
                val launchAt = epochAt(date, launchMin, input.zone)
                if (nowMin < launchMin) {
                    val reason = "周日蓄力不出门保留满状态，${formatHm(launchMin)} 自动派「${job.name}（${job.durationMin}分）」跨零点卡分"
                    PlanResult(
                        RankDecision.WaitUntil(launchAt, checkEveryMs = PREP_POLL_MS, reason = reason),
                        snap(Phase.PREP_WAIT, 0, "今晚 ${formatHm(launchMin)} 跨零点卡分（${job.durationMin}分）", launchAt, reason),
                    )
                } else {
                    val settleMin = (nowMin + job.durationMin) % (24 * 60)
                    val milestone = "预计周一 ${formatHm(settleMin)} 结算入新周榜"
                    dispatchOrBlockWork(
                        input, job, isCrossMidnight = true, isTailFinisher = false,
                        dayIdx = 0, milestone = milestone, milestoneAt = nextMondayZeroMs, snap = snap,
                    )
                }
            }
            Track.STUDY -> {
                val course = pickCrossMidnightStudy(input.courses, input.targetAttr, input.balancedStudy, nowMin)
                if (course == null) {
                    val reason = if (input.courses.isEmpty()) {
                        "周日卡分未读到可用长档课程，60 秒后重读目录"
                    } else {
                        "临近周一 00:00 开榜，保留满状态待 00:00 立即 45 分钟连轴"
                    }
                    return if (input.courses.isEmpty()) {
                        PlanResult(
                            RankDecision.Blocked(BLOCKED_WAIT_MS, reason),
                            snap(Phase.BLOCKED, 0, "等待读取长档课程目录", 0L, reason),
                        )
                    } else {
                        PlanResult(
                            RankDecision.WaitUntil(nextMondayZeroMs, checkEveryMs = 60_000L, reason = reason),
                            snap(Phase.PREP_WAIT, 0, "周一 00:00 准时起跑", nextMondayZeroMs, reason),
                        )
                    }
                }
                val launchMin = crossMidnightLaunchMin(course.durationMin)
                val launchAt = epochAt(date, launchMin, input.zone)
                if (nowMin < launchMin) {
                    val reason = "周日蓄力不出门保留满状态，${formatHm(launchMin)} 自动派「${course.name}（${course.durationMin}分）」跨零点卡分"
                    PlanResult(
                        RankDecision.WaitUntil(launchAt, checkEveryMs = PREP_POLL_MS, reason = reason),
                        snap(Phase.PREP_WAIT, 0, "今晚 ${formatHm(launchMin)} 跨零点卡分（${course.durationMin}分）", launchAt, reason),
                    )
                } else {
                    val settleMin = (nowMin + course.durationMin) % (24 * 60)
                    val milestone = "预计周一 ${formatHm(settleMin)} 结算入新周榜"
                    dispatchOrBlockStudy(
                        input, course, isCrossMidnight = true, isTailFinisher = false,
                        dayIdx = 0, milestone = milestone, milestoneAt = nextMondayZeroMs, snap = snap,
                    )
                }
            }
        }
    }

    /** 22:00 起已定榜，下一分钟才切换或提醒。进度卡和后台都按下一个时间点唤醒。 */
    private fun finaleWait(date: LocalDate, nowMs: Long, zone: ZoneId, track: Track): Quintuple<Phase, Int, String, Long, String> {
        val lockAt = epochAt(date, RANK_LOCK_MIN, zone)
        val actionAt = epochAt(date, AFTER_LOCK_ACTION_MIN, zone)
        return when {
            nowMs < lockAt -> Quintuple(
                Phase.WAIT_LOCK, 7, "等待 22:00 定榜", lockAt, "剩余时间不足以再完成一轮，已停止派单",
            )
            nowMs < actionAt -> Quintuple(
                Phase.DONE, 8, "22:00 已定榜", actionAt, "22:01 按设置切换模式或提醒",
            )
            else -> Quintuple(Phase.DONE, 8, "22:00 已定榜", 0L, "本周${track.label}已在周日 22:00 定榜")
        }
    }

    /** 目录有精确秒数时按秒计算，只有分钟数时保守折算，时长未知不派单。 */
    private fun fitsFinale(remainingMs: Long, durationMin: Int, durationSec: Long): Boolean {
        val seconds = if (durationSec > 0L) durationSec else durationMin * 60L
        return seconds in 1L..(remainingMs / 1_000L)
    }

    /** 写前探活和补给可能耗掉余量，实际发送前按原目标周重新核对。 */
    internal fun canStillStart(
        nowMs: Long, targetWeekMonday: Int, durationMin: Int, durationSec: Long, zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        val monday = resolveTargetWeekMonday(targetWeekMonday, nowMs, zone)
        val sunday = LocalDate.ofEpochDay(monday + 6L)
        if (Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate() < sunday) return true
        return fitsFinale(epochAt(sunday, FINAL_END_MIN, zone) - nowMs, durationMin, durationSec)
    }

    private fun decideFinaleSunday(
        input: Input,
        date: LocalDate,
        snap: (Phase, Int, String, Long, String) -> RankProgressSnapshot,
    ): PlanResult {
        val lockAt = epochAt(date, RANK_LOCK_MIN, input.zone)
        val remainingMs = epochAt(date, FINAL_END_MIN, input.zone) - input.nowMs
        fun waitForLock(): PlanResult {
            val (phase, day, text, nextAt, reason) = finaleWait(date, input.nowMs, input.zone, input.track)
            val decision = if (nextAt > 0L) RankDecision.WaitUntil(nextAt, reason = reason) else RankDecision.Done(reason)
            return PlanResult(decision, snap(phase, day, text, nextAt, reason))
        }
        if (remainingMs <= 0) return waitForLock()

        // 先按时间筛选再选档。目录读取失败沿用 60 秒重试，避免把空目录当成今天已经跑完。
        val shortWindow = remainingMs < 45 * 60_000L
        return when (input.track) {
            Track.WORK -> {
                val fitting = scopedJobs(input.jobs, input.preferredCareerType)
                    .filter { fitsFinale(remainingMs, it.durationMin, it.durationSec) }
                if (fitting.isEmpty() && input.jobs.isNotEmpty()) return waitForLock()
                val job = if (shortWindow) fitting.minWithOrNull(jobScoreComparator()) else pickWork45(fitting)
                dispatchOrBlockWork(input, job, false, shortWindow, 7, FINALE_MILESTONE, lockAt, snap)
            }
            Track.STUDY -> {
                val fitting = input.courses.filter { fitsFinale(remainingMs, it.durationMin, it.durationSec) }
                if (fitting.isEmpty() && input.courses.isNotEmpty()) return waitForLock()
                val affordable = fitting.filter { it.fee <= input.gold }.ifEmpty { fitting }
                val course = if (shortWindow) {
                    affordable.minWithOrNull(
                        compareByDescending<CourseInfo> { it.canDo }
                            .thenByDescending { it.durationMin }
                            .then(coursePrefComparator(input.targetAttr, input.balancedStudy)),
                    )
                } else {
                    pickStudy45(affordable, input.targetAttr, input.balancedStudy)
                }
                dispatchOrBlockStudy(input, course, false, shortWindow, 7, FINALE_MILESTONE, lockAt, snap)
            }
        }
    }

    private fun dispatchOrBlockWork(
        input: Input,
        job: JobInfo?,
        isCrossMidnight: Boolean,
        isTailFinisher: Boolean,
        dayIdx: Int,
        milestone: String,
        milestoneAt: Long,
        snap: (Phase, Int, String, Long, String) -> RankProgressSnapshot,
    ): PlanResult {
        if (job == null) {
            val reason = "未读到可用打工岗位，60 秒后重读目录"
            return PlanResult(RankDecision.Blocked(BLOCKED_WAIT_MS, reason), snap(Phase.BLOCKED, dayIdx, milestone, milestoneAt, reason))
        }
        val needStamina = job.staminaCost
        val needClean = job.cleanCost
        val lowStamina = needStamina > 0 && input.stamina < needStamina
        val lowClean = needClean > 0 && input.clean < needClean
        if (!job.canDo || job.ownerNeedCare || lowStamina || lowClean) {
            if ((lowStamina && input.canFeed) || (lowClean && input.canBath)) {
                val reason = "冲榜开工「${job.name}」前先补给（需体力$needStamina/清洁$needClean）"
                return PlanResult(
                    RankDecision.NeedPreCare(needStamina, needClean, job.name, reason),
                    snap(if (isCrossMidnight) Phase.CROSS_MIDNIGHT else Phase.RUSHING, dayIdx, milestone, milestoneAt, reason),
                )
            }
            if (!job.canDo || lowStamina || lowClean) {
                val why = buildString {
                    append("岗位「${job.name}」暂不可做")
                    if (lowStamina && !input.canFeed) append("（体力不足且无法喂食）")
                    else if (lowClean && !input.canBath) append("（清洁不足且无法洗澡）")
                    append("，60 秒后复查")
                }
                return PlanResult(RankDecision.Blocked(BLOCKED_WAIT_MS, why), snap(Phase.BLOCKED, dayIdx, milestone, milestoneAt, why))
            }
        }
        val phase = when {
            isCrossMidnight -> Phase.CROSS_MIDNIGHT
            isTailFinisher -> Phase.TAIL_FINISHER
            else -> Phase.RUSHING
        }
        val pts = maxOf(job.points, job.credit)
        val ptsTag = if (pts > 0) " +${pts}工分" else ""
        val reason = when {
            isCrossMidnight -> "周日跨零点卡分「${job.name}（${job.durationMin}分$ptsTag）」"
            isTailFinisher -> "尾盘补单「${job.name}（${job.durationMin}分$ptsTag）」冲刺定榜"
            else -> "冲榜连轴「${job.name}（${job.durationMin}分$ptsTag）」"
        }
        return PlanResult(
            RankDecision.DispatchWork(job, isCrossMidnight = isCrossMidnight, isTailFinisher = isTailFinisher, reason = reason),
            snap(phase, dayIdx, milestone, milestoneAt, reason),
        )
    }

    private fun dispatchOrBlockStudy(
        input: Input,
        course: CourseInfo?,
        isCrossMidnight: Boolean,
        isTailFinisher: Boolean,
        dayIdx: Int,
        milestone: String,
        milestoneAt: Long,
        snap: (Phase, Int, String, Long, String) -> RankProgressSnapshot,
    ): PlanResult {
        if (course == null) {
            val reason = "未读到可用学院课程，60 秒后重读目录"
            return PlanResult(RankDecision.Blocked(BLOCKED_WAIT_MS, reason), snap(Phase.BLOCKED, dayIdx, milestone, milestoneAt, reason))
        }
        if (course.fee > 0 && input.gold < course.fee) {
            val gap = course.fee - input.gold
            val reason = "金币不足学费（需 ${course.fee}，当前 ${input.gold}，差 $gap），请补充金币后继续冲榜"
            return PlanResult(RankDecision.Blocked(BLOCKED_WAIT_MS, reason), snap(Phase.BLOCKED, dayIdx, milestone, milestoneAt, reason))
        }
        val needStamina = course.staminaCost
        val needClean = course.cleanCost
        val lowStamina = needStamina > 0 && input.stamina < needStamina
        val lowClean = needClean > 0 && input.clean < needClean
        if (!course.canDo || course.ownerNeedCare || lowStamina || lowClean) {
            if ((lowStamina && input.canFeed) || (lowClean && input.canBath)) {
                val reason = "冲榜开课「${course.name}」前先补给（需体力$needStamina/清洁$needClean）"
                return PlanResult(
                    RankDecision.NeedPreCare(needStamina, needClean, course.name, reason),
                    snap(if (isCrossMidnight) Phase.CROSS_MIDNIGHT else Phase.RUSHING, dayIdx, milestone, milestoneAt, reason),
                )
            }
            if (!course.canDo || lowStamina || lowClean) {
                val why = buildString {
                    append("课程「${course.name}」暂不可上")
                    if (lowStamina && !input.canFeed) append("（体力不足且无法喂食）")
                    else if (lowClean && !input.canBath) append("（清洁不足且无法洗澡）")
                    append("，60 秒后复查")
                }
                return PlanResult(RankDecision.Blocked(BLOCKED_WAIT_MS, why), snap(Phase.BLOCKED, dayIdx, milestone, milestoneAt, why))
            }
        }
        val phase = when {
            isCrossMidnight -> Phase.CROSS_MIDNIGHT
            isTailFinisher -> Phase.TAIL_FINISHER
            else -> Phase.RUSHING
        }
        val reason = when {
            isCrossMidnight -> "周日跨零点卡分「${course.name}（${course.durationMin}分）」"
            isTailFinisher -> "尾盘短课「${course.name}（${course.durationMin}分）」冲刺定榜"
            else -> "冲榜连轴「${course.name}（${course.durationMin}分）」"
        }
        return PlanResult(
            RankDecision.DispatchStudy(course, isCrossMidnight = isCrossMidnight, isTailFinisher = isTailFinisher, reason = reason),
            snap(phase, dayIdx, milestone, milestoneAt, reason),
        )
    }

    // ———————————————— 选档纯函数 ————————————————

    private fun scopedJobs(jobs: List<JobInfo>, preferredCareer: Long): List<JobInfo> {
        if (preferredCareer <= 0L) return jobs
        val filtered = jobs.filter { it.careerType == preferredCareer }
        return filtered.ifEmpty { jobs }
    }

    private fun jobScoreComparator(): Comparator<JobInfo> =
        compareByDescending<JobInfo> { it.canDo }
            .thenByDescending { maxOf(it.points, it.credit) }
            .thenByDescending { it.pointsPerHour }
            .thenByDescending { it.income }
            .thenBy { it.staminaCost + it.cleanCost }

    internal fun pickWork45(jobs: List<JobInfo>, preferredCareer: Long = 0L): JobInfo? {
        val pool = scopedJobs(jobs, preferredCareer).filter { it.durationMin > 0 }
        if (pool.isEmpty()) return null
        // v2701 动态委托按品质波动：优先选工分/小时最高的委托，时薪并列时贴近 45m 档
        if (pool.any { it.v2701EventId.isNotEmpty() }) {
            return pool.sortedWith(
                compareByDescending<JobInfo> { it.canDo }
                    .thenByDescending { kotlin.math.round(it.pointsPerHour * 10.0) }
                    .thenBy { abs(it.durationMin - 45) }
                    .thenByDescending { maxOf(it.points, it.credit) }
                    .thenByDescending { it.income }
                    .thenBy { it.staminaCost + it.cleanCost },
            ).first()
        }
        val exact = pool.filter { it.durationMin == 45 }
        if (exact.isNotEmpty()) return exact.sortedWith(jobScoreComparator()).first()
        val near = pool.filter { it.durationMin in 40..50 }
        if (near.isNotEmpty()) return near.sortedWith(compareBy<JobInfo> { abs(it.durationMin - 45) }.then(jobScoreComparator())).first()
        val mid = pool.filter { it.durationMin in 25..65 }
        if (mid.isNotEmpty()) return mid.sortedWith(compareBy<JobInfo> { abs(it.durationMin - 45) }.then(jobScoreComparator())).first()
        return pool.sortedWith(jobScoreComparator()).first()
    }

    /**
     * 判断在 [nowMin] 时刻是否值得选用时长为 [durationMin] 的任务跨零点卡分：
     *  - 若当前早于该档位的理想卡分时刻（`24:00 - durationMin + 2`），直接锁定它并等到该时刻开跑（只溢出 2 分钟到周一）；
     *  - 若已经晚于理想时刻，则要求至少一半时长由周日白天吸收（溢出到周一 `<= durationMin / 2`），
     *    且确实能跨过周一 00:02，避免深夜 23:30 还开 4 小时工反噬周一黄金 45m 窗口。
     */
    private fun fitsCrossMidnight(durationMin: Int, nowMin: Int): Boolean {
        if (durationMin < 30) return false
        val launchMin = crossMidnightLaunchMin(durationMin)
        if (nowMin <= launchMin) return true
        val remToday = (24 * 60 - nowMin).coerceAtLeast(0)
        val spillMon = durationMin - remToday
        return spillMon >= CROSS_MIDNIGHT_BUFFER_MIN && spillMon <= durationMin / 2
    }

    internal fun pickCrossMidnightWork(jobs: List<JobInfo>, preferredCareer: Long = 0L, nowMin: Int = 0): JobInfo? {
        val pool = scopedJobs(jobs, preferredCareer).filter { it.durationMin > 0 }
        if (pool.isEmpty()) return null
        val eligible = pool.filter { fitsCrossMidnight(it.durationMin, nowMin) }
        if (eligible.isEmpty()) return null
        // 优先选 4 小时档（180~260m 内最长档），若周日深夜已来不及再自动退而选 2 小时 / 45m 跨零点档
        val longTier = eligible.filter { it.durationMin in 180..260 }
        val chosen = if (longTier.isNotEmpty()) longTier else eligible.filter { it.durationMin >= 45 }.ifEmpty { eligible }
        return chosen.sortedWith(
            compareByDescending<JobInfo> { it.durationMin }
                .thenByDescending { it.canDo }
                .thenByDescending { maxOf(it.points, it.credit) }
                .thenByDescending { it.income },
        ).first()
    }

    private fun coursePrefComparator(targetAttr: Attr, balanced: Boolean): Comparator<CourseInfo> =
        compareByDescending<CourseInfo> { it.canDo }
            .thenByDescending { kotlin.math.round(it.creditPerHour * 10.0) }
            .thenByDescending { it.hasCompletionBonus }
            .thenBy { if (it.hasCompletionBonus && it.remainingLessons > 0) it.remainingLessons else Int.MAX_VALUE }
            .thenByDescending { if (!balanced && targetAttr != Attr.NONE && targetAttr != Attr.RANDOM) it.attr == targetAttr else false }
            .thenByDescending { it.credit }
            .thenByDescending { it.attrGain }
            .thenBy { it.fee }

    internal fun pickStudy45(courses: List<CourseInfo>, targetAttr: Attr = Attr.STRENGTH, balanced: Boolean = false): CourseInfo? {
        val pool = courses.filter { it.durationMin > 0 }
        if (pool.isEmpty()) return null
        // v2701 新版课程自带精确学分：按学分时薪最高优先，同学分时薪下优先未结课课程（不降冲榜速度且顺手解锁后续课），再贴近 45m 档
        if (pool.any { it.v2701EventId.isNotEmpty() && it.credit > 0 }) {
            return pool.sortedWith(
                compareByDescending<CourseInfo> { it.canDo }
                    .thenByDescending { kotlin.math.round(it.creditPerHour * 10.0) }
                    .thenByDescending { it.hasCompletionBonus }
                    .thenBy { if (it.hasCompletionBonus && it.remainingLessons > 0) it.remainingLessons else Int.MAX_VALUE }
                    .thenBy { abs(it.durationMin - 45) }
                    .thenByDescending { if (!balanced && targetAttr != Attr.NONE && targetAttr != Attr.RANDOM) it.attr == targetAttr else false }
                    .thenByDescending { it.credit }
                    .thenByDescending { it.attrGain }
                    .thenBy { it.fee },
            ).first()
        }
        val exact = pool.filter { it.durationMin == 45 }
        if (exact.isNotEmpty()) return exact.sortedWith(coursePrefComparator(targetAttr, balanced)).first()
        val near = pool.filter { it.durationMin in 40..50 }
        if (near.isNotEmpty()) return near.sortedWith(compareBy<CourseInfo> { abs(it.durationMin - 45) }.then(coursePrefComparator(targetAttr, balanced))).first()
        val mid = pool.filter { it.durationMin in 25..65 }
        if (mid.isNotEmpty()) return mid.sortedWith(compareBy<CourseInfo> { abs(it.durationMin - 45) }.then(coursePrefComparator(targetAttr, balanced))).first()
        return pool.sortedWith(coursePrefComparator(targetAttr, balanced)).first()
    }

    internal fun pickCrossMidnightStudy(courses: List<CourseInfo>, targetAttr: Attr = Attr.STRENGTH, balanced: Boolean = false, nowMin: Int = 0): CourseInfo? {
        val pool = courses.filter { it.durationMin > 0 }
        if (pool.isEmpty()) return null
        val eligible = pool.filter { fitsCrossMidnight(it.durationMin, nowMin) }
        if (eligible.isEmpty()) return null
        // 动态匹配学院里最长的 ≤240m 课程（如 135m / 120m 2 小时档），深夜过晚时自动退选 45m 跨零点或等 00:00
        val longTier = eligible.filter { it.durationMin in 90..240 }
        val chosen = if (longTier.isNotEmpty()) longTier else eligible.filter { it.durationMin >= 45 }.ifEmpty { eligible }
        return chosen.sortedWith(
            compareByDescending<CourseInfo> { it.durationMin }
                .then(coursePrefComparator(targetAttr, balanced)),
        ).first()
    }

    private fun epochAt(date: LocalDate, minuteOfDay: Int, zone: ZoneId): Long {
        val h = (minuteOfDay / 60).coerceIn(0, 23)
        val m = (minuteOfDay % 60).coerceIn(0, 59)
        return date.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
    }

    private data class Quintuple<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)
}

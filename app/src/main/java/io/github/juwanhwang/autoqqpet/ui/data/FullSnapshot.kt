package io.github.juwanhwang.autoqqpet.ui.data

import androidx.compose.runtime.Immutable
import io.github.juwanhwang.autoqqpet.pet.parse.RichText
import org.json.JSONArray
import org.json.JSONObject

/**
 * 后端心跳里的完整快照（STATUS 广播 extra `snapshot`，结构见 docs/CONTRACT.md §2.2）。
 *
 * 这是界面的**首选数据源**：后端算好的任务、今日收益、提醒、昨日报告都在这里。
 * 每个字段都可能缺（旧后端、QQ 没起来、刚跨天），缺的一律是 null / 空，界面降级显示，绝不抛异常。
 */
@Immutable
data class FullSnapshot(
    val version: Int,
    val at: Long,
    val pet: PetValues?,
    val task: SnapTask?,
    val today: Earnings?,
    val yesterday: DayReport?,
    val alerts: List<SnapAlert>,
    val health: Health,
    val activityText: String?,
    val decision: String?,
    /** 召回相关设置（显式字段，界面不许去解析摘要字符串猜）；旧快照没有就 null。 */
    val config: SnapConfig? = null,
    /** 「开职业」实时进度与自动解锁统计（可选，兼容旧快照）。 */
    val career: CareerSnap? = null,
    /** 「一键冲榜」实时进度快照（可选，兼容旧快照）。 */
    val rank: RankSnap? = null,
    /** 「纪念卡」收集实时进度快照（可选，兼容旧快照）。 */
    val card: CardSnap? = null,
    /** 近 30 天归档战报（按日期降序，兼容旧快照自动回退 [yesterday]）。 */
    val reportHistory: List<DayReport> = emptyList(),
    /** 大小号联动实时进度快照（可选，兼容旧快照）。 */
    val link: LinkSnap? = null,
    /** v2701 委托刷新与加速沙漏状态快照（可选，兼容旧快照）。 */
    val v2701: V2701Snap? = null,
) {
    @Immutable
    data class V2701Snap(
        val enabled: Boolean = false,
        val freeRefreshLeft: Int = -1,
        val refreshTickets: Long = -1L,
        val hourglassCount: Long = -1L,
        val hourglassSpeedupSec: Int = 0,
        val hourglassRecoverAt: Long = 0L,
        val todayRefreshFree: Int = 0,
        val todayRefreshTicket: Int = 0,
        val todayHourglassUsed: Int = 0,
        val todayHourglassSavedSec: Int = 0,
    )
    @Immutable
    data class LinkSnap(
        val enabled: Boolean,
        val role: String = "",
        val mainUin: String,
        val mainName: String,
        val selfRef: Boolean,
        val pkHireOn: Boolean,
        val pkHireDone: Int,
        val pkHireTarget: Int,
        val pkHireCapped: Boolean,
        val workHireOn: Boolean,
        val workHireSuspendedByRank: Boolean,
        val workWaitPolicy: String,
        val workHireDone: Int,
        val workMainCapped: Boolean,
        val pkLoseOn: Boolean,
        val pkLoseLosses: Int,
        val pkLoseTarget: Int,
        val pkLoseAttempts: Int,
        val pkLoseWinStreak: Int,
        val pkLoseCapped: Boolean,
        val partnerCount: Int,
        val partnerRecallMode: String,
    )
    @Immutable
    data class PetValues(
        val name: String?,
        val feel: Double?,
        val hunger: Double?,
        val clean: Double?,
        val total: Double?,
        val gold: Long?,
        val stage: Int?,
        /** 三属性总量（0x9b62）；没读过为 null。 */
        val attrs: Attrs? = null,
        /** 今日经验（0x9abe）；没读过为 null。 */
        val exp: Exp? = null,
    )

    @Immutable
    data class Attrs(val strength: Long, val intel: Long, val charm: Long, val power: Long, val at: Long)

    @Immutable
    data class ExpTask(val name: String, val done: Long, val cap: Long, val exp: Long, val full: Boolean)

    @Immutable
    data class Exp(val today: Long, val cap: Long, val mult: Double, val selfCareFull: Boolean, val tasks: List<ExpTask>)

    @Immutable
    data class SnapTask(
        val kind: TaskKind?,
        val rawKind: String,
        val name: String?,
        val totalSec: Long,
        val progress: Float?,
        val startedAt: Long?,
        val endsAt: Long?,
        /** true=本模块开的；false=外来（被雇佣或你在 QQ 里手动开的）；null=不知道。 */
        val mine: Boolean?,
        val recallable: Boolean,
        val narrative: String?,
        /** 已确认是被好友雇走的（state=51 + 0x994a 通知）。 */
        val hired: Boolean = false,
        /** 雇主好友昵称（读不到为空）。 */
        val hiredBy: String? = null,
        /** 预计 71% 自动召回的墙钟时刻（毫秒；null=无定时召回）。 */
        val recallAt: Long? = null,
        /** 加速沙漏已扣减秒数（0=未加速或旧快照缺失）。 */
        val deductedSec: Long = 0L,
    )

    /** 快照 config 里与召回有关的设置原值（缺字段 = null，界面据此决定文案，不猜摘要）。 */
    @Immutable
    data class SnapConfig(
        val recallOn: Boolean?,
        val recallMode: String?,
        val hireAlertOn: Boolean?,
    )

    @Immutable
    data class Earnings(
        val day: String,
        val counts: Map<String, Int>,
        val studyWorkMin: Int,
        val adventureMin: Int,
        val goldStart: Long?,
        val goldNow: Long?,
        val goldDelta: Long,
        val hireSpent: Int,
        val rewards: List<Pair<String, Long>>,
        /** 金币曲线 [(墙钟毫秒, 金币)]，按时间升序。 */
        val curve: List<Pair<Long, Long>>,
        /** 已完成任务精确秒数（-1 = 旧版没给）。短冒险 45 秒，不能用分钟口径。 */
        val studyWorkSec: Int = -1,
        val adventureSec: Int = -1,
        /** 规划口径的当日自家学工疲劳分钟（含进行中与人工校准偏移，不含被雇佣；-1 = 旧版没给）。 */
        val planningStudyWorkMin: Int = -1,
        /** 今日已完成的被雇佣打工次数、总秒数与独立被雇累计分钟（上限 4h = 240 分，不计入自家学工疲劳）。 */
        val hiredWork: Int = 0,
        val hiredSec: Int = 0,
        val hiredPlanningMin: Int = 0,
        /** 今日累计场外/活动支出（已从收益口径剔除）。 */
        val goldExternalOut: Long = 0L,
    ) {
        fun count(k: String): Int = counts[k] ?: 0
        val cardDropStudy: Int get() = count(io.github.juwanhwang.autoqqpet.pet.DailyStore.COUNT_CARD_DROP_STUDY).coerceAtLeast(0)
        val cardDropWork: Int get() = count(io.github.juwanhwang.autoqqpet.pet.DailyStore.COUNT_CARD_DROP_WORK).coerceAtLeast(0)
        val cardDropTotal: Int get() = maxOf(count(io.github.juwanhwang.autoqqpet.pet.DailyStore.COUNT_CARD_DROP).coerceAtLeast(0), cardDropStudy + cardDropWork)
    }

    @Immutable
    data class DayReport(
        val day: String,
        val study: Int,
        val work: Int,
        val adventure: Int,
        val pk: Int,
        val pkWin: Int,
        val hire: Int,
        val hireSpent: Int,
        val friendCare: Int,
        val coinbag: Int,
        val studyWorkMin: Int,
        val adventureMin: Int,
        val goldDelta: Long,
        val goldEnd: Long?,
        val rewards: List<Pair<String, Long>>,
        /** 当日累计场外/活动支出（已从收益口径剔除）。 */
        val goldExternalOut: Long = 0L,
        /** 当日掉落纪念卡总数与学习/打工分项数（旧归档默认 0）。 */
        val cardDrop: Int = 0,
        val cardDropStudy: Int = 0,
        val cardDropWork: Int = 0,
    ) {
        val effectiveCardDropTotal: Int get() = maxOf(cardDrop.coerceAtLeast(0), cardDropStudy.coerceAtLeast(0) + cardDropWork.coerceAtLeast(0))
        fun rewardGain(name: String): Long =
            rewards.filter { io.github.juwanhwang.autoqqpet.pet.parse.Parsers.cleanRewardName(it.first) == name }
                .sumOf { it.second }

        fun attrGainTotal(): Long = rewardGain("力量") + rewardGain("智力") + rewardGain("魅力")
    }

    enum class Level { ACTION, INFO }

    @Immutable
    data class SnapAlert(
        val id: String,
        val level: Level,
        val text: String,
        val at: Long,
        /** 事件键：划掉时回传给 QQ（同一事件不再出现）。旧后端没有 → 空。 */
        val incident: String = "",
        /** 来源（信箱只认 `0x9c19`）。 */
        val src: String = "",
    )

    /** 配置一致性自检（R10）：磁盘 prefs / 进程缓存 / runner 配置。 */
    @Immutable
    data class CfgCheckView(val ok: Boolean, val text: String, val at: Long)

    @Immutable
    data class Health(
        val feedBlocked: Boolean,
        val bathBlocked: Boolean,
        val payTired: Boolean,
        val penalized: Int,
        val mailClaimable: Int,
        val lastError: String?,
        val petReady: Boolean?,
        val cfgCheck: CfgCheckView? = null,
        /** 发这帧快照的 QQ 进程（R10：应只有主进程）。 */
        val process: String? = null,
        val pid: Int = 0,
        /** QQ 侧最近一次用的闹钟种类（alarmClock/exactIdle/idle），以及 QQ 能否排精确闹钟（null=旧版没报）。 */
        val alarmKind: String? = null,
        val exactAlarmOk: Boolean? = null,
        val lastTickAt: Long = 0,
        /** QQ 侧“连续请求回不来”起始时刻（墙钟 ms；0 = 正常）。 */
        val netBadAt: Long = 0L,
        /** 注入模式：zygisk / xposed（旧版没报为 null）。 */
        val loader: String? = null,
        /** QQ 进程内实际运行的模块版本（用于识别装了新版但未强制重启 QQ）。 */
        val modVersion: String? = null,
        val modCode: Int = 0,
    )

    /** 偏好立即生效，QQ 的新进度稍后才到。切换期间只保留与目标无关的解锁统计。 */
    fun forCareerTarget(target: String): FullSnapshot {
        val previous = career ?: return this
        if (previous.target == target) return this
        return copy(
            career = CareerSnap(
                at = 0L, target = target, phase = "syncing", activeAttr = "", activeName = "",
                reason = "正在同步职业进度…", unlock = previous.unlock,
            ),
            alerts = alerts.filterNot { it.id == "career_done" },
        )
    }

    /** 新赛道、新目标周不复用旧进度。定榜或切换时刻已到时，先用本地时钟预览，等新心跳。 */
    fun forRankTrack(track: String, targetWeekMonday: Int = 0, now: Long = System.currentTimeMillis()): FullSnapshot {
        val previous = rank ?: return this
        if (previous.track == track && (targetWeekMonday <= 0 || previous.targetWeekMonday == targetWeekMonday)) {
            if (previous.dayIndex >= 7 && previous.nextMilestoneAt in 1L..now) return copy(rank = null)
            return this
        }
        return copy(
            rank = null,
            alerts = alerts.filterNot { it.id == "rank_done" },
        )
    }

    /** 切换纪念册收集类型、目标职业、目标学园或目标年级时不误展示旧目标的完成提醒。 */
    fun forCardConfig(
        track: String,
        targetCareer: Long,
        targetSchool: Int,
        targetSchoolGrade: Int = 0,
    ): FullSnapshot {
        val previous = card ?: return this
        val effGrade = if (targetSchool > 0) targetSchoolGrade.coerceAtLeast(0) else 0
        if (previous.track == track &&
            previous.targetCareer == targetCareer &&
            previous.targetSchool == targetSchool &&
            previous.targetSchoolGrade == effGrade
        ) {
            return this
        }
        return copy(
            card = previous.copy(
                track = track,
                targetCareer = targetCareer,
                targetSchool = targetSchool,
                targetSchoolGrade = effGrade,
                phase = "syncing",
                reason = "正在同步纪念册进度…",
            ),
            alerts = alerts.filterNot { it.id == "card_done" },
        )
    }

    /** 兼容旧调用：切换纪念册目标职业时不误展示旧目标的完成提醒。 */
    fun forCardCareer(targetCareer: Long): FullSnapshot =
        forCardConfig(card?.track ?: "work", targetCareer, card?.targetSchool ?: 0, card?.targetSchoolGrade ?: 0)

    companion object {
        /** 解析失败返回 null（交给旧数据源兜底），绝不抛。 */
        fun parse(raw: String?): FullSnapshot? {
            if (raw.isNullOrBlank()) return null
            return runCatching { from(JSONObject(raw)) }.getOrNull()
        }

        private fun from(o: JSONObject): FullSnapshot {
            val act = o.optJSONObject("activity")
            val yest = o.optJSONObject("report_last")?.let(::report)
            val hist = o.optJSONArray("report_history")?.let { arr ->
                (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::report) }
                    .filter { it.day.isNotBlank() }
                    .distinctBy { it.day }
                    .sortedByDescending { it.day }
            }.orEmpty().ifEmpty { listOfNotNull(yest) }
            return FullSnapshot(
                version = o.optInt("v", 0),
                at = o.optLong("at", 0),
                pet = o.optJSONObject("pet")?.let(::pet),
                task = o.optJSONObject("task")?.let(::task),
                today = o.optJSONObject("today")?.let(::earnings),
                yesterday = yest,
                alerts = o.optJSONArray("alerts")?.let(::alerts).orEmpty(),
                health = health(o.optJSONObject("health")),
                activityText = act?.str("text")?.let(RichText::career),
                decision = act?.str("decision"),
                config = o.optJSONObject("config")?.let(::config),
                career = o.optJSONObject("career")?.let(::career),
                rank = o.optJSONObject("rank")?.let(::rank),
                card = o.optJSONObject("card")?.let(::card),
                reportHistory = hist,
                link = o.optJSONObject("link")?.let(::link),
                v2701 = o.optJSONObject("v2701")?.let(::v2701),
            )
        }

        private fun v2701(o: JSONObject): V2701Snap? = runCatching {
            V2701Snap(
                enabled = o.optBoolean("enabled", false),
                freeRefreshLeft = o.optInt("free_refresh_left", -1),
                refreshTickets = o.optLong("refresh_tickets", -1L),
                hourglassCount = o.optLong("hourglass_count", -1L),
                hourglassSpeedupSec = o.optInt("hourglass_speedup_sec", 0).coerceAtLeast(0),
                hourglassRecoverAt = o.optLong("hourglass_recover_at", 0L).coerceAtLeast(0L),
                todayRefreshFree = o.optInt("today_refresh_free", 0).coerceAtLeast(0),
                todayRefreshTicket = o.optInt("today_refresh_ticket", 0).coerceAtLeast(0),
                todayHourglassUsed = o.optInt("today_hourglass_used", 0).coerceAtLeast(0),
                todayHourglassSavedSec = o.optInt("today_hourglass_saved_sec", 0).coerceAtLeast(0),
            )
        }.getOrNull()

        private fun link(o: JSONObject): LinkSnap? = runCatching {
            if (!o.optBoolean("enabled", false)) return@runCatching null
            LinkSnap(
                enabled = true,
                role = o.strOrEmpty("role"),
                mainUin = o.strOrEmpty("main_uin"),
                mainName = o.strOrEmpty("main_name"),
                selfRef = o.optBoolean("self_ref", false),
                pkHireOn = o.optBoolean("pk_hire_on", false),
                pkHireDone = o.optInt("pk_hire_done", 0),
                pkHireTarget = o.optInt("pk_hire_target", 5),
                pkHireCapped = o.optBoolean("pk_hire_capped", false),
                workHireOn = o.optBoolean("work_hire_on", false),
                workHireSuspendedByRank = o.optBoolean("work_hire_suspended_by_rank", false),
                workWaitPolicy = o.strOrEmpty("work_wait_policy").ifEmpty { "wait" },
                workHireDone = o.optInt("work_hire_done", 0),
                workMainCapped = o.optBoolean("work_main_capped", false),
                pkLoseOn = o.optBoolean("pk_lose_on", false),
                pkLoseLosses = o.optInt("pk_lose_losses", 0),
                pkLoseTarget = o.optInt("pk_lose_target", 3),
                pkLoseAttempts = o.optInt("pk_lose_attempts", 0),
                pkLoseWinStreak = o.optInt("pk_lose_win_streak", 0),
                pkLoseCapped = o.optBoolean("pk_lose_capped", false),
                partnerCount = o.optInt("partner_count", 0),
                partnerRecallMode = o.strOrEmpty("partner_recall_mode").ifEmpty { "best_split" },
            )
        }.getOrNull()

        private fun rank(o: JSONObject): RankSnap? = runCatching {
            val track = o.strOrEmpty("track")
            val phase = o.strOrEmpty("phase")
            if (track.isEmpty() && phase.isEmpty()) return@runCatching null
            RankSnap(
                at = o.optLong("at", 0L),
                track = track.ifEmpty { "work" },
                phase = phase.ifEmpty { "rushing" },
                targetWeekMonday = o.optInt("target_week", 0),
                dayIndex = o.optInt("day_index", 1),
                nextMilestoneText = o.strOrEmpty("next_milestone_text"),
                nextMilestoneAt = o.optLong("next_milestone_at", 0L),
                reason = o.strOrEmpty("reason"),
                goldWarning = o.optBoolean("gold_warning", false),
                currentGold = o.optInt("current_gold", 0),
                todayRounds = o.optInt("today_rounds", 0),
            )
        }.getOrNull()

        private fun card(o: JSONObject): CardSnap? = runCatching {
            val offersArr = o.optJSONArray("offers")
            val offers = if (offersArr == null) emptyList() else (0 until offersArr.length()).mapNotNull { i ->
                val x = offersArr.optJSONObject(i) ?: return@mapNotNull null
                val name = x.strOrEmpty("name")
                if (name.isEmpty()) return@mapNotNull null
                CardOfferSnap(
                    name = name,
                    durationMin = x.optInt("dur", 0),
                    collected = x.optInt("collected", 0),
                    maxCount = x.optInt("max", 0),
                    done = x.optBoolean("done", false),
                )
            }
            val careersArr = o.optJSONArray("careers")
            val careers = if (careersArr == null) emptyList() else (0 until careersArr.length()).mapNotNull { i ->
                val x = careersArr.optJSONObject(i) ?: return@mapNotNull null
                val type = x.optLong("type", 0L)
                if (type <= 0L) return@mapNotNull null
                CardCareerSnap(
                    careerType = type,
                    careerName = RichText.career(x.strOrEmpty("name")),
                    albumId = x.strOrEmpty("album_id"),
                    albumName = x.strOrEmpty("album_name"),
                    collected = x.optInt("collected", -1),
                    total = x.optInt("total", -1),
                    offerUncollected = x.optInt("offer_uncollected", -1),
                    offerTotal = x.optInt("offer_total", 0),
                )
            }
            val studyOffersArr = o.optJSONArray("study_offers")
            val studyOffers = if (studyOffersArr == null) emptyList() else (0 until studyOffersArr.length()).mapNotNull { i ->
                val x = studyOffersArr.optJSONObject(i) ?: return@mapNotNull null
                val name = x.strOrEmpty("name")
                if (name.isEmpty()) return@mapNotNull null
                CardOfferSnap(
                    name = name,
                    durationMin = x.optInt("dur", 0),
                    collected = x.optInt("collected", 0),
                    maxCount = x.optInt("max", 0),
                    done = x.optBoolean("done", false),
                )
            }
            val studySchoolsArr = o.optJSONArray("study_schools")
            val studySchools = if (studySchoolsArr == null) emptyList() else (0 until studySchoolsArr.length()).mapNotNull { i ->
                val x = studySchoolsArr.optJSONObject(i) ?: return@mapNotNull null
                val stage = x.optInt("stage", 0)
                val name = x.strOrEmpty("name")
                if (stage <= 0 && name.isEmpty()) return@mapNotNull null
                val gradesArr = x.optJSONArray("grades")
                val grades = if (gradesArr == null) emptyList() else (0 until gradesArr.length()).mapNotNull { j ->
                    val g = gradesArr.optJSONObject(j) ?: return@mapNotNull null
                    val gr = g.optInt("grade", 0)
                    if (gr <= 0) return@mapNotNull null
                    CardGradeSnap(
                        grade = gr,
                        gradeName = g.strOrEmpty("name"),
                        albumId = g.strOrEmpty("album_id"),
                        collected = g.optInt("collected", 0),
                        total = g.optInt("total", 0),
                        totalGroups = g.optInt("total_groups", 0),
                        exact = g.optBoolean("exact", true),
                        unlocked = g.optBoolean("unlocked", false),
                    )
                }
                CardSchoolSnap(
                    stage = stage,
                    schoolName = name,
                    collected = x.optInt("collected", 0),
                    total = x.optInt("total", 0),
                    diplomaUnlocked = x.optBoolean("diploma", false),
                    hasDiploma = x.optBoolean("has_diploma", false),
                    unlocked = x.optBoolean("unlocked", false),
                    exact = x.optBoolean("exact", true),
                    totalGroups = x.optInt("total_groups", 0),
                    grades = grades,
                )
            }
            CardSnap(
                at = o.optLong("at", 0L),
                targetCareer = o.optLong("target_career", 0L),
                activeCareer = o.optLong("active_career", 0L),
                activeCareerName = RichText.career(o.strOrEmpty("active_career_name")),
                activeAlbumName = o.strOrEmpty("active_album_name"),
                phase = o.strOrEmpty("phase"),
                reason = o.strOrEmpty("reason"),
                albumCollected = o.optInt("album_collected", -1),
                albumTotal = o.optInt("album_total", -1),
                totalCollected = o.optInt("total_collected", -1),
                totalCards = o.optInt("total_cards", -1),
                totalGroups = o.optInt("total_groups", 0),
                todayDrops = o.optInt("today_drops", 0),
                lastDropText = o.strOrEmpty("last_drop"),
                offers = offers,
                careers = careers,
                track = o.strOrEmpty("track").ifEmpty { "work" },
                targetSchool = o.optInt("target_school", 0),
                targetSchoolGrade = o.optInt("target_school_grade", 0),
                activeSchool = o.optInt("active_school", 0),
                activeSchoolGrade = o.optInt("active_school_grade", 0),
                activeSchoolName = o.strOrEmpty("active_school_name"),
                activeGradeName = o.strOrEmpty("active_grade_name"),
                studyAlbumCollected = o.optInt("study_album_collected", -1),
                studyAlbumTotal = o.optInt("study_album_total", -1),
                studyTotalCollected = o.optInt("study_total_collected", -1),
                studyTotalCards = o.optInt("study_total_cards", -1),
                studyDiplomasCollected = o.optInt("study_diplomas_collected", 0),
                studyDiplomasTotal = o.optInt("study_diplomas_total", 0),
                studyOffers = studyOffers,
                studySchools = studySchools,
            )
        }.getOrNull()

        private fun career(o: JSONObject): CareerSnap? = runCatching {
            val at = o.optLong("at", 0L)
            val target = o.strOrEmpty("target")
            val phase = o.strOrEmpty("phase")
            val activeAttr = RichText.career(o.strOrEmpty("active_attr"))
            val activeName = RichText.career(o.strOrEmpty("active_name"))
            val reason = RichText.careerMessage(o.strOrEmpty("reason"))
            val hiddenArr = o.optJSONArray("hidden")
            val hidden = if (hiddenArr == null) emptyList() else (0 until hiddenArr.length()).mapNotNull { i ->
                val h = hiddenArr.optJSONObject(i) ?: return@mapNotNull null
                val type = h.optInt("type", 0)
                val name = RichText.career(h.strOrEmpty("name"))
                if (type <= 0 && name.isEmpty()) return@mapNotNull null
                CareerHiddenItem(
                    type = type,
                    name = name,
                    attr = RichText.career(h.strOrEmpty("attr")),
                    cur = h.optLong("cur", 0L),
                    unlocked = h.optBoolean("unlocked", false),
                    active = h.optBoolean("active", false),
                    canUnlock = h.optBoolean("can_unlock", false),
                    price = h.optLong("price", 0L),
                    goalMin = h.optLong("goal_min", 0L),
                    goalMax = h.optLong("goal_max", 0L),
                    needMin = h.optLong("need_min", 0L),
                    needMax = h.optLong("need_max", 0L),
                    etaDaysMin = h.optInt("eta_days_min", -1),
                    etaDaysMax = h.optInt("eta_days_max", -1),
                    dailyGain = h.optLong("daily_gain", 0L),
                    needText = h.strOrEmpty("need_text"),
                    etaText = h.strOrEmpty("eta_text"),
                )
            }
            val master = o.optJSONObject("master")?.let { m ->
                val name = RichText.career(m.strOrEmpty("name")).ifEmpty { "万象宗师" }
                CareerMasterSnap(
                    name = name,
                    unlocked = m.optBoolean("unlocked", false),
                    canUnlock = m.optBoolean("can_unlock", false),
                    price = m.optLong("price", 0L),
                    strength = m.optLong("strength", 0L),
                    intel = m.optLong("intel", 0L),
                    charm = m.optLong("charm", 0L),
                    goal = m.optLong("goal", 2500L).takeIf { it > 0L } ?: 2500L,
                    pointsText = RichText.career(m.strOrEmpty("points_text")),
                    totalNeed = m.optLong("total_need", 0L),
                    etaDays = m.optInt("eta_days", -1),
                    dailyGain = m.optLong("daily_gain", 0L),
                    etaText = m.strOrEmpty("eta_text"),
                )
            }
            val unlock = o.optJSONObject("unlock")?.let { u ->
                CareerUnlockSnap(
                    enabled = u.optBoolean("enabled", false),
                    scope = u.strOrEmpty("scope").ifEmpty { "target" },
                    todaySpent = u.optLong("today_spent", 0L),
                    todayCount = u.optInt("today_count", 0),
                    pendingCount = u.optInt("pending_count", 0),
                    lastText = RichText.career(u.strOrEmpty("last_text")),
                    lastAt = u.optLong("last_at", 0L),
                )
            } ?: CareerUnlockSnap()
            if (at <= 0L && target.isEmpty() && phase.isEmpty() && hidden.isEmpty() && master == null) {
                return@runCatching null
            }
            CareerSnap(
                at = at,
                target = target,
                phase = phase,
                activeAttr = activeAttr,
                activeName = activeName,
                reason = reason,
                hidden = hidden,
                master = master,
                unlock = unlock,
            )
        }.getOrNull()

        private fun config(o: JSONObject) = SnapConfig(
            recallOn = if (o.has("recall_on")) o.optBoolean("recall_on") else null,
            recallMode = o.str("recall_mode"),
            hireAlertOn = if (o.has("hire_alert_on")) o.optBoolean("hire_alert_on") else null,
        )

        private fun pet(o: JSONObject) = PetValues(
            name = o.str("name"),
            feel = o.num("feel"),
            hunger = o.num("hunger"),
            clean = o.num("clean"),
            total = o.num("total"),
            gold = o.num("gold")?.toLong(),
            stage = if (o.has("stage")) o.optInt("stage") else null,
            attrs = o.optJSONObject("attrs")?.let { a ->
                Attrs(a.optLong("strength"), a.optLong("intel"), a.optLong("charm"),
                    a.optLong("power", a.optLong("strength") + a.optLong("intel") + a.optLong("charm")), a.optLong("at"))
            },
            exp = o.optJSONObject("exp")?.let { e ->
                val ts = e.optJSONArray("tasks")
                Exp(
                    e.optLong("today"), e.optLong("cap"), e.optDouble("mult", 1.0).takeIf { !it.isNaN() } ?: 1.0, e.optBoolean("self_care_full"),
                    if (ts == null) emptyList() else (0 until ts.length()).mapNotNull { i ->
                        ts.optJSONObject(i)?.let { t -> ExpTask(t.optString("name"), t.optLong("done"), t.optLong("cap"), t.optLong("exp"), t.optBoolean("full")) }
                    },
                )
            },
        )

        private fun task(o: JSONObject): SnapTask {
            val raw = o.optString("kind")
            val prog = o.optDouble("progress", -1.0)
            return SnapTask(
                kind = TaskKind.ofTag(raw),
                rawKind = raw,
                name = o.str("name"),
                totalSec = o.optLong("total_sec", 0),
                progress = if (prog in 0.0..1.0) prog.toFloat() else null,
                startedAt = o.optLong("started_at", 0).takeIf { it > 0 },
                endsAt = o.optLong("ends_at", 0).takeIf { it > 0 },
                mine = if (o.isNull("mine") || !o.has("mine")) null else o.optBoolean("mine"),
                recallable = o.optBoolean("recallable", false),
                // 老版本 QQ 侧可能还在发没清洗的富文本（装新版后没 force-stop QQ），界面再洗一次
                narrative = o.str("narrative")?.let { io.github.juwanhwang.autoqqpet.pet.parse.RichText.clean(it) }
                    ?.takeIf { io.github.juwanhwang.autoqqpet.pet.parse.RichText.isNarrative(it) }
                    ?.let { io.github.juwanhwang.autoqqpet.pet.parse.RichText.truncate(it, 80) },
                hired = o.optBoolean("hired", false),
                hiredBy = o.str("hired_by"),
                recallAt = o.optLong("recall_at", 0L).takeIf { it > 0L },
                deductedSec = o.optLong("deducted_sec", 0L).coerceAtLeast(0L),
            )
        }

        private fun earnings(o: JSONObject): Earnings {
            val counts = HashMap<String, Int>()
            o.optJSONObject("counts")?.let { c -> c.keys().forEach { k -> counts[k] = c.optInt(k, 0) } }
            val start = o.optLong("gold_start", -1).takeIf { it >= 0 }
            val now = o.optLong("gold_now", -1).takeIf { it >= 0 }
            return Earnings(
                day = o.optString("day"),
                counts = counts,
                studyWorkMin = o.optInt("study_work_min", 0),
                adventureMin = o.optInt("adventure_min", 0),
                goldStart = start,
                goldNow = now,
                goldDelta = o.optLong("gold_delta", 0),
                hireSpent = o.optInt("hire_spent", 0),
                rewards = rewards(o.optJSONObject("rewards")),
                curve = curve(o.optJSONArray("gold_curve")),
                studyWorkSec = if (o.has("study_work_sec")) o.optInt("study_work_sec") else -1,
                adventureSec = if (o.has("adventure_sec")) o.optInt("adventure_sec") else -1,
                planningStudyWorkMin = if (o.has("planning_study_work_min")) o.optInt("planning_study_work_min") else -1,
                hiredWork = o.optInt("hired_work", 0).coerceAtLeast(0),
                hiredSec = o.optInt("hired_sec", 0).coerceAtLeast(0),
                hiredPlanningMin = o.optInt("hired_planning_min", 0).coerceAtLeast(0),
                goldExternalOut = o.optLong("gold_external_out", 0L).coerceAtLeast(0L),
            )
        }

        private fun report(o: JSONObject) = DayReport(
            day = o.optString("day"),
            study = o.optInt("study"),
            work = o.optInt("work"),
            adventure = o.optInt("adventure"),
            pk = o.optInt("pk"),
            pkWin = o.optInt("pk_win"),
            hire = o.optInt("hire"),
            hireSpent = o.optInt("hire_spent"),
            friendCare = o.optInt("friend_care"),
            coinbag = o.optInt("coinbag"),
            studyWorkMin = o.optInt("study_work_min"),
            adventureMin = o.optInt("adventure_min"),
            goldDelta = o.optLong("gold_delta"),
            goldEnd = o.optLong("gold_end", -1).takeIf { it >= 0 },
            rewards = rewards(o.optJSONObject("rewards")),
            goldExternalOut = o.optLong("gold_external_out", 0L).coerceAtLeast(0L),
            cardDrop = o.optInt("card_drop", 0).coerceAtLeast(0),
            cardDropStudy = o.optInt("card_drop_study", 0).coerceAtLeast(0),
            cardDropWork = o.optInt("card_drop_work", 0).coerceAtLeast(0),
        )

        private fun alerts(a: JSONArray): List<SnapAlert> = (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val text = o.str("text") ?: return@mapNotNull null
            SnapAlert(
                id = o.optString("id"),
                level = if (o.optString("level") == "action") Level.ACTION else Level.INFO,
                text = if (o.optString("id") == "career_done") RichText.careerMessage(text) else text,
                at = o.optLong("at", 0),
                incident = o.optString("incident"),
                src = o.optString("src"),
            )
        }
            // R7：信箱提醒只认 0x9c19 一键领取的结果；旧版按附件数挂的（没有 src）一律不显示
            .filter { it.id != "mail" || it.src == "mailclaim" }
            .sortedWith(compareBy<SnapAlert> { it.level.ordinal }.thenByDescending { it.at })

        private fun health(o: JSONObject?) = Health(
            feedBlocked = o?.optBoolean("feed_blocked") == true,
            bathBlocked = o?.optBoolean("bath_blocked") == true,
            payTired = o?.optBoolean("pay_tired") == true,
            penalized = o?.optInt("penalized", 0) ?: 0,
            mailClaimable = o?.optInt("mail_claimable", -1) ?: -1,
            lastError = o?.str("last_error"),
            petReady = if (o == null || !o.has("pet_ready")) null else o.optBoolean("pet_ready"),
            cfgCheck = o?.optJSONObject("cfg_check")?.let { c -> CfgCheckView(c.optBoolean("ok"), c.optString("text"), c.optLong("at")) },
            process = o?.str("process"),
            pid = o?.optInt("pid", 0) ?: 0,
            alarmKind = o?.str("alarm_kind"),
            exactAlarmOk = if (o == null || !o.has("exact_alarm_ok") || o.isNull("exact_alarm_ok")) null else o.optBoolean("exact_alarm_ok"),
            lastTickAt = o?.optLong("last_tick_at", 0) ?: 0,
            netBadAt = o?.optLong("net_bad_at", 0L)?.takeIf { it > 0L } ?: 0L,
            loader = o?.str("loader"),
            modVersion = o?.str("mod_ver"),
            modCode = o?.optInt("mod_code", 0) ?: 0,
        )

        private fun rewards(o: JSONObject?): List<Pair<String, Long>> {
            o ?: return emptyList()
            val out = ArrayList<Pair<String, Long>>()
            o.keys().forEach { k -> out += k to o.optLong(k, 0) }
            return out.filter { it.second != 0L }.sortedByDescending { it.second }
        }

        private fun curve(a: JSONArray?): List<Pair<Long, Long>> {
            a ?: return emptyList()
            return (0 until a.length()).mapNotNull { i ->
                val p = a.optJSONArray(i) ?: return@mapNotNull null
                if (p.length() < 2) null else p.optLong(0) to p.optLong(1)
            }.sortedBy { it.first }
        }

        private fun JSONObject.str(k: String): String? =
            if (isNull(k)) null else optString(k).trim().takeIf { it.isNotEmpty() && it != "null" }

        private fun JSONObject.strOrEmpty(k: String): String = str(k).orEmpty()

        private fun JSONObject.num(k: String): Double? =
            if (!has(k) || isNull(k)) null else optDouble(k).takeIf { !it.isNaN() && !it.isInfinite() }
    }
}

/**
 * 主页「被好友雇去打工了」的副标题：跟着召回设置走，不许承诺设置里没有的事。
 * 旧快照没有 config 字段（null）时沿用召回开着的说法（升级前的默认状态）。
 */
fun employedSubtitle(cfg: FullSnapshot.SnapConfig?): String = when {
    cfg?.recallOn == false && cfg.hireAlertOn == true ->
        "进度到 71% 会提醒你去召回，之后接着干自己的"
    cfg?.recallOn == false ->
        "自动召回已关，之后接着干自己的"
    cfg?.recallMode == "immediate" ->
        "会按设置立即召回，之后接着干自己的"
    else ->
        "进度到 71% 按设置召回（分成最高），之后接着干自己的"
}

/** 带任务名与预计召回时刻的被雇佣副标题（不增加任何通知，仅主页卡片展示）。 */
fun employedSubtitle(cfg: FullSnapshot.SnapConfig?, task: CurrentTask?, now: Long): String {
    val jobPrefix = task?.name?.trim()?.takeIf { it.isNotEmpty() }?.let { "打工「$it」· " }.orEmpty()
    val recallAt = task?.recallAt
    val base = when {
        cfg?.recallOn != false && cfg?.recallMode != "immediate" && recallAt != null && recallAt > 0L ->
            if (recallAt > now) "预计 ${io.github.juwanhwang.autoqqpet.ui.Copy.clock(recallAt)}（71%）自动召回"
            else "已到 71% 召回点，即将自动召回"
        else -> employedSubtitle(cfg)
    }
    return jobPrefix + base
}

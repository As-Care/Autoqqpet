package io.github.juwanhwang.autoqqpet.ui.data

import androidx.compose.runtime.Immutable
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** 宠物在做的事。颜色、图标、文案都按它取（DESIGN.md「状态即颜色」）。 */
enum class TaskKind { STUDY, WORK, ADVENTURE, CARE, REST;

    companion object {
        fun ofTag(tag: String?): TaskKind? = when (tag?.trim()) {
            "study" -> STUDY
            "work" -> WORK
            "adventure" -> ADVENTURE
            else -> null
        }
    }
}

/**
 * 仪表盘的“此刻”是哪一种局面。顺序即优先级：越靠前越需要用户知道。
 */
enum class Phase {
    CHECKING,    // 刚启动，模块启用状态还没回来
    MODULE_OFF,  // LSPosed 里没启用
    PAUSED,      // 托管关着
    CONNECTING,  // 托管开着但还没收到过心跳
    LOST,        // 心跳断了
    OFFLINE,     // QQ 活着但请求连续回不来
    TASK,        // 有一条进行中的任务（学习/打工/冒险）
    CARE,        // 正在喂食/洗澡
    EMPLOYED,    // 被好友雇去打工
    OUTING,      // 有一条不是本模块开的任务
    IDLE,        // 托管中、手上没任务，等下一次醒来
}

@Immutable
data class CurrentTask(
    val kind: TaskKind,
    val name: String?,
    val startAt: Long?,
    val endAt: Long?,
    /** 服务器给的此刻叙事（“宠物正在…”），没有就是 null。 */
    val narrative: String? = null,
    /** true=本模块开的；false=外来；null=不知道。 */
    val mine: Boolean? = null,
    /** 雇主昵称（仅被好友雇佣时有值）。 */
    val hiredBy: String? = null,
    /** 预计 71% 自动召回时刻（毫秒）。 */
    val recallAt: Long? = null,
    /** 加速沙漏已扣减秒数（>0 时首页展示「已加速 Xm」轻量标签）。 */
    val deductedSec: Long = 0L,
) {
    fun progress(now: Long): Float? {
        val s = startAt ?: return null
        val e = endAt ?: return null
        if (e <= s) return null
        return ((now - s).toFloat() / (e - s)).coerceIn(0f, 1f)
    }

    fun remainingMs(now: Long): Long? = endAt?.let { (it - now).coerceAtLeast(0) }
}

@Immutable
data class LedgerEntry(
    val at: Long,
    val clock: String,       // HH:mm
    val kind: TaskKind,
    val minutes: Int,
    val duplicate: Boolean,
    /** 精确秒数（短冒险 45 秒不能按 1 分钟算）；旧台账只有分钟时 = minutes×60。 */
    val seconds: Int = minutes * 60,
)

/**
 * 时间线展示分组：连续同类事件合并成一行（用户 2026-10-16 提：一上午几十条 45 秒冒险逐条列，
 * 早上的正经记录被冲到几十条开外翻不着）。只影响展示，台账原文与计数口径不动。
 */
@Immutable
data class TimelineGroup(
    /** 组内最新一条（倒序展示时排在最前）。 */
    val head: LedgerEntry,
    /** 组内最早一条。 */
    val tail: LedgerEntry,
    val count: Int,
    val totalSeconds: Int,
) {
    val kind: TaskKind get() = head.kind
    val merged: Boolean get() = count > 1
}

/** 把已按展示顺序（最新在前）排好的条目按“连续同类”分组；不连续的同类不合并。 */
fun groupTimeline(entries: List<LedgerEntry>): List<TimelineGroup> {
    val out = ArrayList<TimelineGroup>()
    for (e in entries) {
        val last = out.lastOrNull()
        if (last != null && last.kind == e.kind) {
            out[out.lastIndex] = TimelineGroup(head = last.head, tail = e, count = last.count + 1, totalSeconds = last.totalSeconds + e.seconds)
        } else {
            out += TimelineGroup(head = e, tail = e, count = 1, totalSeconds = e.seconds)
        }
    }
    return out
}

@Immutable
data class TodayStats(
    val study: Int,
    val work: Int,
    val adventure: Int,
    val studyWorkMinutes: Int,
    val adventureMinutes: Int,
    val recalls: Int,
    val tired: Boolean,
    /** 已完成任务的精确秒数（区分“0”与“不到 1 分钟”）；-1 = 旧版没给。 */
    val studyWorkSec: Int = -1,
    val adventureSec: Int = -1,
    /** 规划口径的当日自家学工疲劳分钟（不含被雇佣；-1 = 旧版没给）。 */
    val planningStudyWorkMinutes: Int = -1,
    /** 今日被雇佣打工完成次数、总秒数与被雇独立疲劳分钟（上限 4h，不计入自家学工疲劳）。 */
    val hiredWork: Int = 0,
    val hiredSec: Int = 0,
    val hiredPlanningMinutes: Int = 0,
) {
    val hiredMinutes: Int get() = maxOf(hiredPlanningMinutes, hiredSec / 60)
}

/** 三隐藏职业单项进度（对齐 `CareerPlanner.HiddenProgress.toJson()`）。 */
@Immutable
data class CareerHiddenItem(
    val type: Int,
    val name: String,
    val attr: String,
    val cur: Long,
    val unlocked: Boolean,
    val active: Boolean,
    val canUnlock: Boolean = false,
    val price: Long = 0L,
    val goalMin: Long = 0L,
    val goalMax: Long = 0L,
    val needMin: Long = 0L,
    val needMax: Long = 0L,
    val etaDaysMin: Int = -1,
    val etaDaysMax: Int = -1,
    val dailyGain: Long = 0L,
    val needText: String = "",
    val etaText: String = "",
)

/** 万象宗师进度（对齐 `CareerPlanner.MasterProgress.toJson()`）。 */
@Immutable
data class CareerMasterSnap(
    val name: String,
    val unlocked: Boolean,
    val canUnlock: Boolean,
    val price: Long,
    val strength: Long,
    val intel: Long,
    val charm: Long,
    val goal: Long = 2500L,
    val pointsText: String = "",
    val totalNeed: Long = 0L,
    val etaDays: Int = -1,
    val dailyGain: Long = 0L,
    val etaText: String = "",
)

/** 职业树自动解锁汇总（对齐 `CareerPlanner.UnlockSummary.toJson()`）。 */
@Immutable
data class CareerUnlockSnap(
    val enabled: Boolean = false,
    val scope: String = "target",
    val todaySpent: Long = 0L,
    val todayCount: Int = 0,
    val pendingCount: Int = 0,
    val lastText: String = "",
    val lastAt: Long = 0L,
)

/** 「开职业」实时进度快照（对齐 `CareerPlanner.CareerProgressSnapshot.toJson()`）。 */
@Immutable
data class CareerSnap(
    val at: Long,
    val target: String,
    val phase: String,
    val activeAttr: String,
    val activeName: String,
    val reason: String,
    val hidden: List<CareerHiddenItem> = emptyList(),
    val master: CareerMasterSnap? = null,
    val unlock: CareerUnlockSnap = CareerUnlockSnap(),
)

/** 「一键冲榜」实时进度快照（对齐 `StatusSnapshot.buildRankJson()`）。 */
@Immutable
data class RankSnap(
    val at: Long = 0L,
    val track: String = "work",
    val phase: String = "rushing",
    val targetWeekMonday: Int = 0,
    val dayIndex: Int = 1,
    val nextMilestoneText: String = "",
    val nextMilestoneAt: Long = 0L,
    val reason: String = "",
    val goldWarning: Boolean = false,
    val currentGold: Int = 0,
    val todayRounds: Int = 0,
)

/** 当前板面单张打工委托的纪念卡摘要。 */
@Immutable
data class CardOfferSnap(
    val name: String,
    val durationMin: Int = 0,
    val collected: Int = 0,
    val maxCount: Int = 0,
    val done: Boolean = false,
)

/** 单个职业线的纪念卡图鉴进度。 */
@Immutable
data class CardCareerSnap(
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

/** 单个年级的学习成长纪念册进度（每门课纪念/珍藏/鎏金 3 档单卡）。 */
@Immutable
data class CardGradeSnap(
    val grade: Int,
    val gradeName: String = "",
    val albumId: String = "",
    val collected: Int = 0,
    val total: Int = 0,
    val totalGroups: Int = 0,
    val exact: Boolean = true,
    val unlocked: Boolean = false,
) {
    val isComplete: Boolean get() = total > 0 && exact && collected >= total
    val displayTitle: String
        get() = gradeName.ifBlank { io.github.juwanhwang.autoqqpet.pet.JobCatalog.V2701Schools.chineseGradeName(grade) }
            .ifBlank { "${grade}年级" }
}

/** 单个学园的学习成长纪念册进度。 */
@Immutable
data class CardSchoolSnap(
    val stage: Int,
    val schoolName: String,
    val collected: Int = 0,
    val total: Int = 0,
    val diplomaUnlocked: Boolean = false,
    val hasDiploma: Boolean = false,
    val unlocked: Boolean = false,
    val exact: Boolean = true,
    val totalGroups: Int = 0,
    val grades: List<CardGradeSnap> = emptyList(),
) {
    val isCoursesComplete: Boolean get() = total > 0 && exact && collected >= total
    val isComplete: Boolean get() = isCoursesComplete && (!hasDiploma || diplomaUnlocked)
    val displayTitle: String
        get() = schoolName.ifBlank { io.github.juwanhwang.autoqqpet.pet.JobCatalog.V2701Schools.nameOf(stage) }
            .ifBlank { "学园$stage" }

    fun gradeProgress(grade: Int): CardGradeSnap? =
        if (grade > 0) grades.firstOrNull { it.grade == grade } else null
}

/** 「纪念册」收集实时进度快照（对齐 `StatusSnapshot.buildCardJson()`，涵盖职业纪念卡与学习纪念册）。 */
@Immutable
data class CardSnap(
    val at: Long = 0L,
    val targetCareer: Long = 0L,
    val activeCareer: Long = 0L,
    val activeCareerName: String = "",
    val activeAlbumName: String = "",
    val phase: String = "",
    val reason: String = "",
    val albumCollected: Int = -1,
    val albumTotal: Int = -1,
    val totalCollected: Int = -1,
    val totalCards: Int = -1,
    val totalGroups: Int = 0,
    val todayDrops: Int = 0,
    val lastDropText: String = "",
    val offers: List<CardOfferSnap> = emptyList(),
    val careers: List<CardCareerSnap> = emptyList(),
    val track: String = "work",
    val targetSchool: Int = 0,
    val targetSchoolGrade: Int = 0,
    val activeSchool: Int = 0,
    val activeSchoolGrade: Int = 0,
    val activeSchoolName: String = "",
    val activeGradeName: String = "",
    val studyAlbumCollected: Int = -1,
    val studyAlbumTotal: Int = -1,
    val studyTotalCollected: Int = -1,
    val studyTotalCards: Int = -1,
    val studyDiplomasCollected: Int = 0,
    val studyDiplomasTotal: Int = 0,
    val studyOffers: List<CardOfferSnap> = emptyList(),
    val studySchools: List<CardSchoolSnap> = emptyList(),
)

/**
 * 界面看到的一切（只读快照）。每个字段都可能缺：后端没发、还没到、或旧版本根本没有。
 * 缺的一律是 null / 空，由界面降级成骨架或“—”，绝不抛异常。
 */
@Immutable
data class PetSnapshot(
    val moduleEnabled: Boolean?,
    val agreed: Boolean,
    val autoOn: Boolean,
    val attr: String,
    val mode: String,
    val status: String?,
    val lastHeartbeatAt: Long,
    val nextWakeAt: Long,
    val netBadAt: Long,
    val alert: String,
    val task: CurrentTask?,
    val phase: Phase,
    val today: TodayStats?,
    val timeline: List<LedgerEntry>,
    /** 心跳里的全部字段（含今后新增的），由 [HeartbeatFields] 注册表决定怎么显示。 */
    val heartbeat: Map<String, Any?>,
    val heartbeatAt: Long,
    /** 连续多次 QQ 请求失败/未登录触发的掉线自动停机标记。 */
    val offlineStopped: Boolean = false,
    /** 后端完整快照（v2）；旧后端或还没收到时为 null。 */
    val full: FullSnapshot? = null,
    /** 只冒险模式固定刷的冒险名（空=自动），主页「刷哪个」用。 */
    val advOnlyName: String = "",
    /** 最优调度需要冒险时固定派的冒险名（空=自动），主页「冒险选哪个」用。 */
    val autoAdvName: String = "",
    /** 最优调度的目标（gold/points/attr），主页「优先什么」用。 */
    val autoGoal: String = "attr",
    /** 最优排班所选方案（gold_safe/points_safe/attr_fast/attr_self/work_4h），主页「优先什么」用。 */
    val presetSchedule: String = "gold_safe",
    /** 「开职业」实时进度快照（来自 `full?.career`）；旧快照或未读到时为 null。 */
    val career: CareerSnap? = null,
    /** 「开职业」冲刺目标（hidden/master/all_in_one）。 */
    val careerTarget: String = "all_in_one",
    /** 「开职业」完成后动作（prev/preset/auto/only/custom/notify）。 */
    val careerAfterDone: String = "prev",
    /** 进入「开职业」前的原模式（供“切回原模式”展示）。 */
    val careerPrevMode: String = "auto",
    /** 隐藏职业疲劳期冲点亮开关。 */
    val careerHiddenPushTired: Boolean = false,
    /** 职业树自动解锁总开关。 */
    val jobAutoUnlockOn: Boolean = false,
    /** 职业树自动解锁范围（target/all）。 */
    val jobAutoUnlockScope: String = "target",
    /** 职业树自动解锁单次金币上限（0=不限）。 */
    val jobUnlockMaxSingle: Int = 0,
    /** 职业树自动解锁每日金币上限（0=不限）。 */
    val jobUnlockMaxDaily: Int = 0,
    /** 「一键冲榜」实时进度快照（来自 `full?.rank` 或本地即时预览）。 */
    val rank: RankSnap? = null,
    /** 「一键冲榜」赛道（work/study）。 */
    val rankTrack: String = "work",
    /** 「一键冲榜」定榜后动作（prev/preset/auto/only/custom/notify）。 */
    val rankAfterDone: String = "prev",
    /** 进入「一键冲榜」前的原模式。 */
    val rankPrevMode: String = "auto",
    /** 冲榜期间是否顺便打 PK（默认关）。 */
    val rankPkOn: Boolean = false,
    /** 极致冲榜开关（默认关）：开启后启用冲榜速度专项优化，风险由用户自行判断。 */
    val rankTurboOn: Boolean = false,
    /** 锁定的冲榜目标周周一纪元日号（0=自动）。 */
    val rankTargetWeek: Int = 0,
    /** 到点定时自动切回时刻（毫秒；0=关闭）。 */
    val modeReturnAt: Long = 0L,
    /** 到点定时自动切回目标模式。 */
    val modeReturnTo: String = "",
    /** 定时切回绑定的当前模式。 */
    val modeReturnFrom: String = "",
    /** 8h 疲劳线后动作（none=跟随原模式 / study_unfinished=补修未结课 / collect_cards=刷纪念册 / adventure=去冒险）。 */
    val fatigueAction: String = "none",
    /** 12h 重度疲劳线后动作（none=延续当前 / study_unfinished=补修未结课 / collect_cards=刷纪念册 / adventure=去冒险）。 */
    val heavyFatigueAction: String = "none",
    /** 疲劳后补修未结课课程的属性范围（auto=全属性 / 力量 / 智力 / 魅力）。 */
    val fatigueStudyAttr: String = "auto",
    /** 「纪念册」实时进度快照（来自 `full?.card`）。 */
    val card: CardSnap? = null,
    /** 纪念册收集类型（work=打工职业 / study=学习学园 / both=全部）。 */
    val cardTrack: String = "work",
    /** 纪念册目标职业（0=不指定自动巡检；>0=指定职业）。 */
    val cardCareer: Long = 0L,
    /** 学习纪念册目标学园（0=不指定自动巡检；1..4=初级/中级/高级/进修）。 */
    val cardSchoolStage: Int = 0,
    /** 学习纪念册目标年级（仅在选定学园时生效；0=全部年级；1..16=指定年级）。 */
    val cardSchoolGrade: Int = 0,
    /** 学习纪念册补修属性筛选（auto=全部 / 力量 / 智力 / 魅力）。 */
    val cardStudyAttr: String = "auto",
    /** 学习纪念册课程全结课但未毕业时是否继续修学分冲毕业证。 */
    val cardStudyGraduateOn: Boolean = true,
    /** 职业纪念卡选单偏好（shortest / most_missing / net_gold）。 */
    val cardStrategy: String = "shortest",
    /** 4 张委托均已集齐时自动消耗免费刷新。 */
    val cardFreeRefresh: Boolean = true,
    /** 4 张委托均已集齐时自动消耗刷新券（默认关）。 */
    val cardTicketRefresh: Boolean = false,
    /** 纪念册集齐后动作（prev / preset / auto / only / custom / notify）。 */
    val cardAfterDone: String = "prev",
    /** 进入「纪念册」前的原模式。 */
    val cardPrevMode: String = "auto",
) {
    companion object {
        val EMPTY = PetSnapshot(
            moduleEnabled = null, agreed = false, autoOn = false, attr = "力量", mode = "auto",
            status = null, lastHeartbeatAt = 0, nextWakeAt = 0, netBadAt = 0, alert = "",
            task = null, phase = Phase.CHECKING, today = null, timeline = emptyList(),
            heartbeat = emptyMap(), heartbeatAt = 0,
        )

        /** 与看门狗同一个口径：超过 3 分钟没心跳 = 失联。 */
        const val STALE_MS = 180_000L
    }
}

/** 状态文本里能读出的信息（后端 tick 的返回串，格式见 AutoRunner）。 */
internal data class StatusHint(
    val startedTag: String? = null,
    val startedDetail: String? = null,
    val busy: Boolean = false,
    val busyRemainSec: Long? = null,
    val employed: Boolean = false,
    val care: Boolean = false,
    val paused: Boolean = false,
    val notReady: Boolean = false,
)

internal object StatusParser {
    private val remain = Regex("剩(\\d+)s")

    fun parse(raw: String?): StatusHint {
        if (raw.isNullOrBlank()) return StatusHint()
        // “续跑·…” “启动·…” 只是前缀
        val s = raw.trim().let { t ->
            if (t.startsWith("续跑·") || t.startsWith("启动·")) t.substring(3).trim() else t
        }
        return when {
            s.startsWith("started:") -> {
                val rest = s.removePrefix("started:")
                StatusHint(startedTag = rest.substringBefore(':'), startedDetail = rest.substringAfter(':', "").ifBlank { null })
            }
            s.startsWith("busy:") -> StatusHint(busy = true, busyRemainSec = remain.find(s)?.groupValues?.get(1)?.toLongOrNull())
            s.startsWith("employed-wait") -> StatusHint(employed = true)
            s.contains("喂食") || s.contains("洗澡") -> StatusHint(care = true)
            s.contains("已暂停") -> StatusHint(paused = true)
            s.startsWith("not-ready") -> StatusHint(notReady = true)
            else -> StatusHint()
        }
    }
}

/** 台账一行：`HH:mm:ss|tag|Nm 或 Ns|storyId[|重复进账]`（2026-10-16 起不足整分的记秒，如“附近走走”45s）。 */
internal object LedgerParser {
    fun parse(lines: List<String>, take: Int, zone: ZoneId = ZoneId.systemDefault()): List<LedgerEntry> {
        val today = LocalDate.now(zone)
        // 与「今天」计数同一套去重（TodayTally.dedupe）：没被保留的行标成 duplicate，时间线与计数永远一致
        val kept = io.github.juwanhwang.autoqqpet.pet.TodayTally.dedupe(
            lines.mapNotNull { io.github.juwanhwang.autoqqpet.pet.TodayTally.parse(it, today, zone) },
        ).map { it.startMs to it.tag }.toMutableList()
        val all = lines.mapNotNull { line ->
            val f = line.split('|')
            if (f.size < 3) return@mapNotNull null
            val kind = TaskKind.ofTag(f[1]) ?: return@mapNotNull null
            val time = runCatching { LocalTime.parse(f[0].trim()) }.getOrNull() ?: return@mapNotNull null
            val dur = f[2].trim()
            val seconds = if (dur.endsWith("s")) dur.removeSuffix("s").toIntOrNull() ?: 0 else (dur.removeSuffix("m").toIntOrNull() ?: 0) * 60
            val minutes = (seconds + 59) / 60
            val at = today.atTime(time).atZone(zone).toInstant().toEpochMilli()
            val keep = kept.remove(at to f[1].trim())
            LedgerEntry(
                at = at,
                clock = "%02d:%02d".format(time.hour, time.minute),
                kind = kind,
                minutes = minutes,
                duplicate = !keep || f.drop(4).any { it.contains("重复") || it.trim() == "提前召回" || it.trim() == "被拒" },
                seconds = seconds,
            )
        }.sortedBy { it.at }
        return if (take <= 0) all else all.takeLast(take.coerceAtMost(all.size))
    }
}

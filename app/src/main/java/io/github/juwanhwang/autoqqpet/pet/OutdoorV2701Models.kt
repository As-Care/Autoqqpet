package io.github.juwanhwang.autoqqpet.pet

/**
 * 新版出门协议（v2701，`OUTDOOR_V2701 = 4`）核心常量与独立数据模型。
 *
 * 字段映射均对照 QQ 9.3.95 真机反编译（`pet_outdoor.apk` / `pet_home.apk` / `pet_outdoor_study_settle.apk`）核实：
 * - 委托刷新券固定 `familyId = 357`、`itemId = 6`（`d7/a.java:768,2486`）；
 * - 加速沙漏**不硬编码 itemId**，必须从 `0x975f_1` `repeated f16` 动态识别 `f6.f3.f1 (speedupSec) > 0`。
 */
object V2701Proto {
    const val OUTDOOR_V2701 = 4L

    const val SCENE_SCHOOL = 6100L
    const val SCENE_WORK = 6400L

    /** 委托刷新券道具族与 SKU ID（`d7/a.java:768,2486` 实锤）。 */
    const val REFRESH_TICKET_FAMILY = 357L
    const val REFRESH_TICKET_ITEM_ID = 6L

    /** `0x9d9e_0` 道具使用相关业务返回码。 */
    const val CODE_ITEM_BUSY = 135105
    const val CODE_ITEM_CONFLICT = 133111
    const val CODE_BOOST_LIMIT = 135109

    /** `0x9760_1` v2701 结算/召回动作参数（`i6/o0.java:296`, `i6/a0.java:258`）。 */
    const val SETTLE_ACTION_V2701 = 6000L
    const val SETTLE_F4_NATURAL = 0L
    const val SETTLE_F4_RECALL = 3L

    /** 打工委托品质档位（`e7/c.java`：`f6 = WorkEventLevel`）。 */
    const val QUALITY_ANY = 0
    const val QUALITY_BLUE = 2
    const val QUALITY_PURPLE = 3
    const val QUALITY_GOLD = 4
    const val QUALITY_RED = 5

    fun qualityLabel(quality: Int): String = when (quality) {
        QUALITY_BLUE -> "蓝"
        QUALITY_PURPLE -> "紫"
        QUALITY_GOLD -> "金"
        QUALITY_RED -> "红"
        else -> "品质$quality"
    }
}

/** 消耗条目（`z5/j`：`f1=name`, `f3=amount`，回包里为补码负数 varint，解析层已 `abs()` 转正）。 */
data class V2701CostItem(
    val name: String,
    val amount: Long,
)

/**
 * 奖励条目（`z5/a1`：`f1=code`, `f2=name`, `f4=totalValue`, `f7=label`, `f10=rewardType`, `f12=hireValue`）。
 *
 * `d7/a.java:853-856` 实锤：`f4`（[totalAmount]）已经包含雇佣加成 `f12`（[hireBonusAmount]），
 * 因此未雇佣时的基础收益为 `(totalAmount - hireBonusAmount).coerceAtLeast(0L)`。
 */
data class V2701RewardItem(
    val code: String,
    val name: String,
    val totalAmount: Long,
    val hireBonusAmount: Long = 0L,
    val rewardType: Int = 0,
    val label: String = "",
) {
    /** 剥离雇佣加成后的基础收益。 */
    val baseAmount: Long get() = (totalAmount - hireBonusAmount.coerceAtLeast(0L)).coerceAtLeast(0L)

    val isGold: Boolean get() = rewardType == 1 || code == "gold" || name.contains("金币")
    val isWorkCredit: Boolean get() = code == "work_credit" || name.contains("工分")
    val isStudyCredit: Boolean get() = code == "study_credit" || name.contains("学分")
}

/**
 * v2701 打工委托单（`0x9fc2_0` `f10[]`，对应 `z5/v2` + `z5/g1` + `z5/d1`）。
 *
 * `e7/c.java` 实锤：`f3 = eventId`，`f1 = name`，`f6 = quality`（2蓝/3紫/4金/5红），`f7 = durationSec`。
 */
data class V2701WorkOffer(
    val eventId: String,
    val name: String,
    val quality: Int,
    val durationText: String = "",
    val durationSec: Long = 0L,
    val costs: List<V2701CostItem> = emptyList(),
    val rewards: List<V2701RewardItem> = emptyList(),
    val isFatigue: Boolean = false,
    val isSick: Boolean = false,
    val fatigueDesc: String = "",
    val canDo: Boolean = true,
    val ownerNeedCare: Boolean = false,
    val hireeNeedCare: Boolean = false,
    val toastMsg: String = "",
    val buttonText: String = "",
    val uiTheme: String = "",
    val progressText: String = "",
) {
    val goldTotal: Long get() = rewards.filter { it.isGold }.sumOf { it.totalAmount }
    val goldHireBonus: Long get() = rewards.filter { it.isGold }.sumOf { it.hireBonusAmount.coerceAtLeast(0L) }
    val goldBase: Long get() = rewards.filter { it.isGold }.sumOf { it.baseAmount }
    val workCredit: Long get() = rewards.filter { it.isWorkCredit }.sumOf { it.totalAmount }

    val staminaCost: Long get() = costs.filter { it.name.contains("体力") }.sumOf { it.amount }
    val cleanCost: Long get() = costs.filter { it.name.contains("清洁") }.sumOf { it.amount }
    val moodCost: Long get() = costs.filter { it.name.contains("心情") }.sumOf { it.amount }

    val durationMin: Int get() = if (durationSec > 0L) ((durationSec + 30L) / 60L).toInt().coerceAtLeast(1) else 0
    val qualityLabel: String get() = V2701Proto.qualityLabel(quality)
}

/** v2701 打工委托目录（`0x9fc2_0` 回包 `z5/c0`）。 */
data class V2701WorkCatalog(
    val careerName: String = "",
    val starText: String = "",
    val careerType: Long = 0L,
    val careerLevel: Int = 0,
    val freeRefreshLeft: Int = 0,
    val refreshTicketCount: Long = 0L,
    val offers: List<V2701WorkOffer> = emptyList(),
    val refreshTicketFamily: Long = V2701Proto.REFRESH_TICKET_FAMILY,
    val refreshTicketItemId: Long = V2701Proto.REFRESH_TICKET_ITEM_ID,
)

/** v2701 课程前置要求（`f10.f16.f11`）。 */
data class V2701PrereqCourse(
    val eventId: String,
    val stage: Int,
    val grade: Int,
    val name: String,
)

/** v2701 学园年级进度（`0x9fc1_0` `f1.f2[]` / `f1.f3`）。 */
data class V2701SchoolGrade(
    val name: String,
    val locked: Boolean = false,
    val currentCredit: Long = 0L,
    val targetCredit: Long = 0L,
    val grade: Int = 0,
)

/** v2701 学习课程条目（`0x9fc1_0` `f10[]`，对应 `z5/g2` + `z5/g1`）。 */
data class V2701StudyOffer(
    val eventId: String,
    val name: String,
    val locked: Boolean = false,
    val attrTagIds: List<Int> = emptyList(),
    val durationText: String = "",
    val durationSec: Long = 0L,
    val costs: List<V2701CostItem> = emptyList(),
    val rewards: List<V2701RewardItem> = emptyList(),
    val totalLessons: Int = 0,
    val prereq: V2701PrereqCourse? = null,
    val canDo: Boolean = !locked,
    val ownerNeedCare: Boolean = false,
    val toastMsg: String = "",
    val buttonText: String = "",
    val recommended: Boolean = false,
    val uiTheme: String = "",
    val careerHint: String = "",
    val progressText: String = "",
) {
    val goldCost: Long get() = costs.filter { it.name.contains("金币") }.sumOf { it.amount }
    val staminaCost: Long get() = costs.filter { it.name.contains("体力") }.sumOf { it.amount }
    val cleanCost: Long get() = costs.filter { it.name.contains("清洁") }.sumOf { it.amount }
    val moodCost: Long get() = costs.filter { it.name.contains("心情") }.sumOf { it.amount }
    val studyCredit: Long get() = rewards.filter { it.isStudyCredit }.sumOf { it.totalAmount }
    val durationMin: Int get() = if (durationSec > 0L) ((durationSec + 30L) / 60L).toInt().coerceAtLeast(1) else 0
}

/** v2701 学习课程目录（`0x9fc1_0` 回包 `z5/a0`）。 */
data class V2701StudyCatalog(
    val schoolName: String = "",
    val stage: Int = 0,
    val currentGrade: V2701SchoolGrade? = null,
    val grades: List<V2701SchoolGrade> = emptyList(),
    val forceHighest: Boolean = false,
    val offers: List<V2701StudyOffer> = emptyList(),
)

/**
 * v2701 进度计时详情（`0x975f_1` `f19` `z5/x1`：`f10..f14`）。
 *
 * 官方客户端优先序（`i6/o0.java:118`）：`realEndAtSec (f13)` > `expectedEndAtSec (f11) - deductedSec (f12)` > `now + remainingSec (f14)`。
 */
data class V2701ProgressTiming(
    val startedAtSec: Long = 0L,
    val expectedEndAtSec: Long = 0L,
    val deductedSec: Long = 0L,
    val realEndAtSec: Long = 0L,
    val remainingSec: Long = 0L,
    val hasRemainingField: Boolean = false,
) {
    /**
     * 按官方口径推算真实结束时刻（毫秒）。
     * 若回包显式报告 `remainingSec == 0`，视为立即结束返回 [nowMs]。
     */
    fun resolveEndAtMs(nowMs: Long): Long = when {
        hasRemainingField && remainingSec == 0L -> nowMs
        realEndAtSec > 1_000_000_000L -> realEndAtSec * 1000L
        expectedEndAtSec > 1_000_000_000L ->
            (expectedEndAtSec - deductedSec.coerceAtLeast(0L)).coerceAtLeast(startedAtSec.coerceAtLeast(0L)) * 1000L
        remainingSec > 0L -> nowMs + remainingSec * 1000L
        else -> nowMs
    }

    /** 推算当前剩余秒数（优先采用服务端下发 `f14`，缺失时由 [resolveEndAtMs] 反推）。 */
    fun resolveRemainingSec(nowMs: Long): Long = when {
        hasRemainingField && remainingSec == 0L -> 0L
        remainingSec > 0L -> remainingSec
        else -> ((resolveEndAtMs(nowMs) - nowMs + 999L) / 1000L).coerceAtLeast(0L)
    }
}

/**
 * 独立加速沙漏库存模型（源自 `0x975f_1` `repeated f16[].f2[]` 动态识别，不硬编码 itemId / familyId）。
 */
data class V2701HourglassStock(
    val familyId: Long,
    val itemId: Long,
    val name: String,
    val desc: String = "",
    val effectLabel: String = "",
    val count: Long,
    val usable: Boolean = true,
    val unusableReason: Int = 0,
    val useLimit: Long = 0L,
    val usedCount: Long = 0L,
    val speedupSec: Int = 0,
    val hasRecover: Boolean = false,
    val recoverEndTsSec: Long = 0L,
) {
    val isHourglass: Boolean get() = speedupSec > 0

    /** 当前是否可直接发 `0x9d9e_0` 消耗（非隐藏、无不可用原因且库存 > 0）。 */
    val canUseNow: Boolean get() = isHourglass && usable && unusableReason == 0 && count > 0L

    /** 本趟任务内剩余可用上限；`useLimit <= 0` 表示无单趟上限约束。 */
    val remainingUseLimit: Long
        get() = if (useLimit > 0L) (useLimit - usedCount.coerceAtLeast(0L)).coerceAtLeast(0L) else Long.MAX_VALUE

    /** 支持定时自动恢复，且当前已达恢复上限（恢复倒计时已停 / <=0）。 */
    val isRecoverPausedFull: Boolean get() = hasRecover && recoverEndTsSec <= 0L
}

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

    /** v2701 事件映射到稳定正整数合成 subEventType 的基址（避开旧版小整数 subEventType，供 PayMonitor/规划器唯一标识）。 */
    const val SYNTHETIC_SUB_BASE = 9_000_000_000L
    private const val SYNTHETIC_SUB_MOD = 999_999_937L

    fun syntheticSub(eventId: String): Long {
        if (eventId.isBlank()) return 0L
        var h = 1125899906842597L
        for (ch in eventId) {
            h = h * 31L + ch.code.toLong()
        }
        val positive = (h and Long.MAX_VALUE) % SYNTHETIC_SUB_MOD
        return SYNTHETIC_SUB_BASE + positive + 1L
    }

    fun isSyntheticSub(sub: Long): Boolean = sub > SYNTHETIC_SUB_BASE

    /** 成长图鉴页签（`0x9fbf_0` `o5/g.f2`：`CollectionTab`）。 */
    const val COLLECTION_TAB_STUDY = 1
    const val COLLECTION_TAB_JOB = 2
    const val COLLECTION_TAB_ACTIVITY = 3

    fun qualityLabel(quality: Int): String = when (quality) {
        QUALITY_BLUE -> "蓝"
        QUALITY_PURPLE -> "紫"
        QUALITY_GOLD -> "金"
        QUALITY_RED -> "红"
        else -> "品质$quality"
    }

    /** 纪念卡品级标签（`pet_outdoor.apk` `b2/h.java:463-479` 实证：`1101..1105`）。 */
    fun cardQualityLabel(quality: Int): String = when (quality) {
        1101, 1 -> "纪念"
        1102, 2 -> "珍藏"
        1103, 3 -> "鎏金"
        1104 -> "闪耀"
        1105 -> "璀璨"
        else -> if (quality > 0) "品级$quality" else ""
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

    /** 从奖励条目的名称、代码或文案中识别所属三维属性（力量/智力/魅力）。 */
    val attrLabel: String?
        get() = when {
            name.contains("力量") || label.contains("力量") ||
                code.contains("strength", ignoreCase = true) || code.equals("str", ignoreCase = true) -> "力量"
            name.contains("智力") || label.contains("智力") ||
                code.contains("intel", ignoreCase = true) || code.equals("int", ignoreCase = true) ||
                code.equals("iq", ignoreCase = true) -> "智力"
            name.contains("魅力") || label.contains("魅力") ||
                code.contains("charm", ignoreCase = true) || code.equals("cha", ignoreCase = true) -> "魅力"
            else -> null
        }
}

/**
 * v2701 单张打工委托的纪念卡收集进度（`0x9fc2_0` `detail.f17` = `z5/s2` `WorkEventCollect`）。
 *
 * QQ 9.3.95 `pet_outdoor.apk`（`d7/a.java:1024-1062`、`c7/v1.java:36-47`）实证：
 * - `f3[]`（`z5/u2` `WorkPostCard`）中 `u2.f2 == true` 表示未获得/锁定，`!u2.f2` 为已获得数（`f3` 空时回退 `f1`）；
 * - `f4`（[canCollect]）为反向布尔：`true` = 还可继续收集、`false` = 已集齐或不可收集；
 * - 官方集齐判定公式：`isCollected = (!canCollect) || (maxCount > 0 && collectedCount >= maxCount)`。
 */
data class V2701WorkCollect(
    val collectedCount: Int = 0,
    val maxCount: Int = 0,
    /** `z5/s2.f4`：服务端是否允许继续收集（`false` 时直接显示「已集齐」）。 */
    val canCollect: Boolean = false,
    /** `z5/s2.f5`：点击「纪念卡 X/Y >」跳转图鉴详情的 URL，含 `album_id=...`。 */
    val jumpUrl: String = "",
    /** 是否在 `0x9fc2_0` 中实际解析到了 `detail.f17` 或「纪念卡 X/Y」文案。 */
    val present: Boolean = false,
) {
    /** 从 [jumpUrl] 提取的精确图鉴 ID（用于关联 `0x9fbf_0` 总览进度，避免职业名与图鉴名不一致）。 */
    val albumId: String
        get() = ALBUM_ID_RE.find(jumpUrl)?.groupValues?.getOrNull(1)?.trim().orEmpty()

    /** 该委托是否拥有纪念卡收集轨道。 */
    val hasCards: Boolean get() = present && (maxCount > 0 || canCollect || jumpUrl.isNotEmpty())

    /** 官方口径：是否已集齐（不硬编码 `/3`）。 */
    val isCollected: Boolean
        get() = !hasCards || !canCollect || (maxCount > 0 && collectedCount >= maxCount)

    /** 是否尚未集齐、仍可通过做这趟委托概率抽到新卡。 */
    val needsCollect: Boolean get() = hasCards && !isCollected

    /** 距离本委托集齐还差几张卡（已集齐返回 0）。 */
    val missingCount: Int
        get() = when {
            !needsCollect -> 0
            maxCount > 0 -> (maxCount - collectedCount.coerceAtLeast(0)).coerceAtLeast(1)
            else -> 1
        }

    /** 简短进度文案（如 `0/3`、`已集齐`）。 */
    val shortLabel: String
        get() = when {
            !hasCards -> ""
            isCollected -> "已集齐"
            maxCount > 0 -> "${collectedCount.coerceAtLeast(0)}/$maxCount"
            else -> "未集齐"
        }

    companion object {
        private val ALBUM_ID_RE = Regex("""(?:[?&]|^)album_id=([^&#]+)""")
    }
}

/**
 * v2701 打工委托单（`0x9fc2_0` `f10[]`，对应 `z5/v2` + `z5/g1` + `z5/d1` + `z5/s2`）。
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
    val collect: V2701WorkCollect = V2701WorkCollect(),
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

    /** 纪念卡收集便捷属性（源自 `detail.f17` `WorkEventCollect`）。 */
    val cardCollected: Boolean get() = collect.isCollected
    val needsCardCollect: Boolean get() = collect.needsCollect
    val cardMissingCount: Int get() = collect.missingCount
    val cardProgressLabel: String get() = collect.shortLabel
    val albumId: String get() = collect.albumId

    /** 转为规划器与目录缓存共用的 [SceneOption]，完整保留金币、工分、消耗、雇佣加成、品质与疲劳标记。 */
    fun toSceneOption(): SceneOption {
        val playableOrCare = !isSick && durationSec > 0L && (canDo || ownerNeedCare) && buttonText != "未解锁"
        val durText = durationText.ifBlank { if (durationMin > 0) "${durationMin}分钟" else "" }
        val wage = if (goldHireBonus > 0L) {
            "${goldBase}～${goldTotal}（雇佣金币加成：0～${goldHireBonus}）"
        } else ""
        return SceneOption(
            name = name,
            subEventType = V2701Proto.syntheticSub(eventId),
            canDo = playableOrCare,
            cost = "体力$staminaCost 清洁$cleanCost",
            duration = durText,
            reward = "金币$goldBase",
            unavailableReason = fatigueDesc.ifBlank { toastMsg },
            extra = if (workCredit > 0L) "+${workCredit}点" else "",
            wageRange = wage,
            v2701EventId = eventId,
            quality = quality,
            moodCost = moodCost.toInt(),
            isFatigue = isFatigue,
            ownerNeedCare = ownerNeedCare,
            durationSecOverride = durationSec,
        )
    }

    /** 转为结构化 [JobInfo]，供全模式规划器（OptimalPlanner/SchedulePlanner/RankPlanner/CareerPlanner/DayPlanner）直接使用。 */
    fun toJobInfo(careerType: Long): JobInfo {
        val playableOrCare = !isSick && durationSec > 0L && (canDo || ownerNeedCare) && buttonText != "未解锁"
        return JobInfo(
            name = name,
            careerType = careerType,
            subEventType = V2701Proto.syntheticSub(eventId),
            income = goldBase.toInt(),
            incomeKnown = true,
            points = workCredit.toInt(),
            staminaCost = staminaCost.toInt(),
            cleanCost = cleanCost.toInt(),
            durationMin = durationMin,
            durationSec = durationSec,
            credit = workCredit.toInt(),
            canDo = playableOrCare,
            hireBonusCap = if (goldHireBonus > 0L) goldHireBonus.toInt() else -1,
            v2701EventId = eventId,
            quality = quality,
            moodCost = moodCost.toInt(),
            isFatigue = isFatigue,
            ownerNeedCare = ownerNeedCare,
        )
    }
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
) {
    /** 本职业目录关联的成长图鉴 albumId（从任意委托的 `collect.jumpUrl` 提取）。 */
    val albumId: String get() = offers.firstNotNullOfOrNull { it.albumId.takeIf(String::isNotEmpty) }.orEmpty()

    /** 当前 4 张委托中尚未集齐纪念卡的张数。 */
    val uncollectedOfferCount: Int get() = offers.count { it.needsCardCollect }

    /** 是否已从回包中观测到纪念卡收集字段。 */
    val hasCardMetadata: Boolean get() = offers.any { it.collect.hasCards }
}

/** 成长图鉴单册总览（`0x9fbf_0` `o5/h.f1[].f3[]` = `o5/a` `AlbumSummary`）。 */
data class V2701AlbumSummary(
    val albumId: String,
    val name: String,
    val unlocked: Boolean = false,
    val collectedCount: Int = 0,
    val totalCount: Int = 0,
    val sectionName: String = "",
) {
    val isComplete: Boolean get() = totalCount > 0 && collectedCount >= totalCount
    val missingCount: Int get() = (totalCount - collectedCount).coerceAtLeast(0)
}

/** 成长图鉴总览回包（`0x9fbf_0` `o5/h`）。 */
data class V2701AlbumList(
    val tab: Int = V2701Proto.COLLECTION_TAB_JOB,
    val albums: List<V2701AlbumSummary> = emptyList(),
) {
    val totalCollected: Int get() = albums.sumOf { it.collectedCount.coerceAtLeast(0) }
    val totalCards: Int get() = albums.sumOf { it.totalCount.coerceAtLeast(0) }
    fun findById(albumId: String): V2701AlbumSummary? =
        albumId.takeIf { it.isNotBlank() }?.let { id -> albums.firstOrNull { it.albumId == id } }
    fun findByName(name: String): V2701AlbumSummary? =
        name.trim().takeIf { it.isNotEmpty() }?.let { n ->
            albums.firstOrNull { it.name == n } ?: albums.firstOrNull { it.name.contains(n) || n.contains(it.name) }
        }
}

/** 结算掉落的新纪念卡（`0x9760_1` `body.f1.f19` `w5/b0.f11/f12` `p5/a` `CollectionCard`）。 */
data class V2701DroppedCard(
    val albumId: String = "",
    val cardId: String = "",
    val name: String = "",
    val quality: Int = 0,
    val cardType: Int = 0,
) {
    val qualityLabel: String get() = V2701Proto.cardQualityLabel(quality)
    val displayText: String
        get() = buildString {
            append(name.ifBlank { "纪念卡" })
            qualityLabel.takeIf { it.isNotEmpty() }?.let { append("（$it）") }
        }
}

/** v2701 课程前置要求（`f10.f16.f11`）。 */
data class V2701PrereqCourse(
    val eventId: String,
    val stage: Int,
    val grade: Int,
    val name: String,
)

/** v2701 学园年级进度（`0x9fc1_0` `f1.f2[]` / `f1.f3`，对应 `z5/b1`）。 */
data class V2701SchoolGrade(
    val name: String,
    val locked: Boolean = false,
    val graduated: Boolean = false,
    val currentCredit: Long = 0L,
    val targetCredit: Long = 0L,
    val grade: Int = 0,
)

/** v2701 学习课程条目（`0x9fc1_0` `f10[]`，对应 `z5/g2` + `z5/g1` + `z5/d2`）。 */
data class V2701StudyOffer(
    val eventId: String,
    val name: String,
    val locked: Boolean = false,
    val attrTagIds: List<Int> = emptyList(),
    val durationText: String = "",
    val durationSec: Long = 0L,
    val costs: List<V2701CostItem> = emptyList(),
    val rewards: List<V2701RewardItem> = emptyList(),
    /** `detail.f14.f1`（`StudyEventProcess`）：当前已完成课时数（如 `1/2` 中的 `1`）。 */
    val completedLessons: Int = 0,
    /** `detail.f14.f2`（`StudyEventProcess`）：该课结课所需总课时数（如 `1/2` 中的 `2`）。 */
    val totalLessons: Int = 0,
    /** `detail.f14.f4`（`StudyEventProcess`）：是否已结课（`true` = QQ 官方显示「已结课」，不再有首次结课属性奖励）。 */
    val isCompleted: Boolean = false,
    val prereq: V2701PrereqCourse? = null,
    val canDo: Boolean = !locked,
    val ownerNeedCare: Boolean = false,
    val toastMsg: String = "",
    val buttonText: String = "",
    val recommended: Boolean = false,
    val uiTheme: String = "",
    val careerHint: String = "",
    val progressText: String = "",
    /** `detail.f20`（`z5/g1`）：服务端疲劳标记（与打工委托共用同一 detail 结构）。 */
    val isFatigue: Boolean = false,
    /** `detail.f22`（`z5/g1`）：服务端疲劳提示文案。 */
    val fatigueDesc: String = "",
) {
    val goldCost: Long get() = costs.filter { it.name.contains("金币") }.sumOf { it.amount }
    val staminaCost: Long get() = costs.filter { it.name.contains("体力") }.sumOf { it.amount }
    val cleanCost: Long get() = costs.filter { it.name.contains("清洁") }.sumOf { it.amount }
    val moodCost: Long get() = costs.filter { it.name.contains("心情") }.sumOf { it.amount }
    val studyCredit: Long get() = rewards.filter { it.isStudyCredit }.sumOf { it.totalAmount }
    val durationMin: Int get() = if (durationSec > 0L) ((durationSec + 30L) / 60L).toInt().coerceAtLeast(1) else 0

    /**
     * 解析 `progressText` 中的 `X/Y` 课时进度（用于兜底兼容服务端省略 `f14.f1/f2` 的场景）。
     */
    private fun parsedFraction(): Pair<Int, Int>? {
        val m = LESSON_FRACTION_RE.find(progressText) ?: return null
        val done = m.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
        val total = m.groupValues.getOrNull(2)?.toIntOrNull() ?: return null
        if (total <= 0) return null
        return done.coerceAtLeast(0) to total
    }

    /** 有效总课时数：取 `f14.f2` 与 `progressText` 分母的最大值，兼容服务端省略或降格 `f14.f2` 为标志位 `1` 的实包。 */
    val effectiveTotalLessons: Int
        get() = maxOf(totalLessons.coerceAtLeast(0), parsedFraction()?.second ?: 0)

    /**
     * 有效已结课判定（防已结课课程反复死循环补修）：
     * - `detail.f14.f4 == true`（`StudyEventProcess.isCompleted`）；
     * - `buttonText` 为「进阶学习」或含「重修」（487 门实盘课程：未结课一律「去学习」/「未解锁」，结课后变为「进阶学习」）；
     * - `progressText` 含「已结课」；
     * - 有效已完成课时 >= 有效总课时（兼容 `f14.f1` 缺省而 `progressText` 已写「已完成课时 1/1」的实包）。
     */
    val effectiveIsCompleted: Boolean
        get() {
            if (isCompleted) return true
            if (buttonText == "进阶学习" || buttonText.contains("重修")) return true
            if (progressText.contains("已结课")) return true
            val tot = effectiveTotalLessons
            if (tot <= 0) return false
            val done = maxOf(completedLessons.coerceAtLeast(0), parsedFraction()?.first ?: 0)
            return done >= tot
        }

    /** 有效已完成课时数：已结课取总课时，否则取 `f14.f1` 与 `progressText` 分子的最大值。 */
    val effectiveCompletedLessons: Int
        get() {
            val tot = effectiveTotalLessons
            if (effectiveIsCompleted && tot > 0) return tot
            val best = maxOf(completedLessons.coerceAtLeast(0), parsedFraction()?.first ?: 0)
            return if (tot > 0) best.coerceIn(0, tot) else best
        }

    /** 距离结课还差几节（已结课或无结课进度轨道时返回 `0`）。 */
    val remainingLessons: Int
        get() {
            if (effectiveIsCompleted) return 0
            val tot = effectiveTotalLessons
            if (tot <= 0) return 0
            return (tot - effectiveCompletedLessons).coerceAtLeast(0)
        }

    /** 是否尚未结课、学完仍可领取结课额外属性奖励（如 `0/2`、`1/2`）。 */
    val hasCompletionBonusRemaining: Boolean
        get() = !effectiveIsCompleted && remainingLessons > 0

    companion object {
        private val LESSON_FRACTION_RE = Regex("(\\d+)\\s*/\\s*(\\d+)")
    }

    /**
     * 提取课程关联属性（力量/智力/魅力）：
     * - 优先读取奖励项显式属性（`name` / `code` / `label`）；
     * - 兜底按 QQ 9.3.95 `0x9fc1_0` 官方 `attrTagIds` 实包口径映射：**`1=智力`、`2=力量`、`3=魅力`**。
     */
    fun attrLabels(): Set<String> {
        val out = LinkedHashSet<String>()
        rewards.forEach { r -> r.attrLabel?.let { out += it } }
        if (out.isEmpty()) {
            attrTagIds.forEach { id ->
                when (id) {
                    1 -> out += "智力"
                    2 -> out += "力量"
                    3 -> out += "魅力"
                }
            }
        }
        return out
    }

    val primaryAttrLabel: String? get() = attrLabels().firstOrNull()

    /**
     * 读取课程对应的单次属性加成值：
     * 优先匹配显式属性奖励项；若服务端省略该条奖励的名称/代码（仅带数值），则当课程属性与 [attr] 吻合时
     * 回退取非学分/非工分/非金币奖励项数值，避免属性收益被误算为 0。
     */
    fun attrGain(attr: String = ""): Long {
        val explicit = rewards.filter { r ->
            val lbl = r.attrLabel ?: return@filter false
            attr.isEmpty() || lbl == attr
        }.sumOf { it.totalAmount }
        if (explicit > 0L) return explicit
        val labels = attrLabels()
        if (labels.isEmpty()) return 0L
        if (attr.isNotEmpty() && attr !in labels) return 0L
        return rewards.filter { r ->
            !r.isStudyCredit && !r.isWorkCredit && !r.isGold && r.totalAmount > 0L
        }.sumOf { it.totalAmount }
    }

    /** 转为规划器与快照共用的 [SceneOption]（未锁定且非未解锁且可做或仅需补给时 `canDo=true`）。 */
    fun toSceneOption(): SceneOption {
        val attrCn = primaryAttrLabel.orEmpty()
        val gain = attrGain(attrCn)
        val unlockedDoable = eventId.isNotBlank() && !locked && buttonText != "未解锁" && durationSec > 0L && (canDo || ownerNeedCare)
        val durText = durationText.ifBlank { if (durationMin > 0) "${durationMin}分钟" else "" }
        return SceneOption(
            name = name,
            subEventType = V2701Proto.syntheticSub(eventId),
            canDo = unlockedDoable,
            cost = "金币${goldCost}(当前 体力$staminaCost 清洁$cleanCost",
            duration = durText,
            reward = if (attrCn.isNotEmpty() && gain > 0L) "${attrCn}+${gain}" else "",
            unavailableReason = toastMsg.ifBlank { if (locked) "未解锁" else "" },
            extra = if (studyCredit > 0L) "+${studyCredit}点" else "",
            v2701EventId = eventId,
            moodCost = moodCost.toInt(),
            isFatigue = isFatigue,
            ownerNeedCare = ownerNeedCare,
            durationSecOverride = durationSec,
        )
    }

    /** 转为结构化 [CourseInfo]，直接喂给全模式规划器（OptimalPlanner/SchedulePlanner/CareerPlanner/RankPlanner/DayPlanner）。 */
    fun toCourseInfo(): CourseInfo {
        val attrCn = primaryAttrLabel.orEmpty()
        val attrEnum = when (attrCn) {
            "力量" -> Attr.STRENGTH
            "智力" -> Attr.INTEL
            "魅力" -> Attr.CHARM
            else -> Attr.NONE
        }
        val gain = attrGain(attrCn).toInt()
        val unlockedDoable = eventId.isNotBlank() && !locked && buttonText != "未解锁" && durationSec > 0L && (canDo || ownerNeedCare)
        return CourseInfo(
            name = name,
            subEventType = V2701Proto.syntheticSub(eventId),
            attr = attrEnum,
            attrGain = gain,
            fee = goldCost.toInt(),
            staminaCost = staminaCost.toInt(),
            cleanCost = cleanCost.toInt(),
            durationMin = durationMin,
            durationSec = durationSec,
            canDo = unlockedDoable,
            v2701EventId = eventId,
            credit = studyCredit.toInt(),
            ownerNeedCare = ownerNeedCare,
        )
    }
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
    /** `BagItem.f12`（`additionalDescText`，常含定时恢复与存储上限说明）。 */
    val additionalDesc: String = "",
    val effectLabel: String = "",
    val count: Long,
    val usable: Boolean = true,
    val unusableReason: Int = 0,
    val useLimit: Long = 0L,
    val usedCount: Long = 0L,
    val speedupSec: Int = 0,
    /**
     * `f6.f1`（`BagItemExtraInfo`）：QQ 9.3.95 真机 `j1/r.java:104-116` 实证，
     * 服务端在沙漏**正在倒计时恢复**时置 `true` 且带 `recoverEndTsSec > now`，
     * 一旦**满仓暂停恢复**服务端会置为 `false` 且 `recoverEndTsSec = 0`！
     */
    val hasRecover: Boolean = false,
    val recoverEndTsSec: Long = 0L,
) {
    val isHourglass: Boolean get() = speedupSec > 0

    /** 当前是否可直接发 `0x9d9e_0` 消耗（非隐藏、无不可用原因且库存 > 0）。 */
    val canUseNow: Boolean get() = isHourglass && usable && unusableReason == 0 && count > 0L

    /** 本趟任务内剩余可用上限；`useLimit <= 0` 表示无单趟上限约束。 */
    val remainingUseLimit: Long
        get() = if (useLimit > 0L) (useLimit - usedCount.coerceAtLeast(0L)).coerceAtLeast(0L) else Long.MAX_VALUE

    /**
     * 判定该沙漏是否属于「可定时自动恢复」的沙漏（如晨光沙漏）：
     * - 本次处于恢复倒计时（`hasRecover || recoverEndTsSec > 0`）；
     * - 或本号历史曾经观察到该 SKU 恢复倒计时（[knownRecoverable]）；
     * - 或文案/名称明确标识可自动恢复（解决冷启动首次即已满仓 10/10 时 `f6.f1=false` 的识别问题）；
     * - 严格排除商城购买的不可自动恢复大沙漏。
     */
    fun isRecoverable(knownRecoverable: Boolean = false): Boolean =
        hasRecover ||
            recoverEndTsSec > 0L ||
            knownRecoverable ||
            name.contains("晨光沙漏") ||
            desc.contains("恢复") ||
            additionalDesc.contains("恢复") ||
            effectLabel.contains("恢复")

    /**
     * 判定该可恢复沙漏当前是否已**满仓暂停恢复**（应触发「防满仓溢出」消耗 1 颗重启倒计时）：
     * - 必须是可自动恢复型沙漏且当前库存 > 0；
     * - 且当前没有尚未到期的恢复倒计时（`!hasRecover || recoverEndTsSec <= 0L || (nowSec > 0L && recoverEndTsSec <= nowSec)`）。
     */
    fun isRecoverPausedFull(knownRecoverable: Boolean = false, nowSec: Long = 0L): Boolean {
        if (count <= 0L || !isRecoverable(knownRecoverable)) return false
        val recoveringNow = hasRecover && recoverEndTsSec > 0L && (nowSec <= 0L || recoverEndTsSec > nowSec)
        return !recoveringNow
    }

    /** 兼容无参读取：支持冷启动满仓（文案/晨光沙漏）与旧口径（`hasRecover && recoverEndTsSec <= 0`）。 */
    val isRecoverPausedFull: Boolean get() = isRecoverPausedFull(knownRecoverable = false, nowSec = 0L)
}

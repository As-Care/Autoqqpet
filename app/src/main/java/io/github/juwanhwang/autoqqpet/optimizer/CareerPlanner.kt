package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredCourse
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.parse.RichText
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * 「开职业」纯决策引擎（无网络/Android I/O 依赖，可独立单测）。
 *
 * 支持三档目标：
 * - [CareerTarget.HIDDEN]：冲刺三隐藏职业一层（5=武术家/力量、6=梦境旅人/智力、7=大明星/魅力）；
 * - [CareerTarget.MASTER]：冲刺万象宗师（三属性各满 2500 并确认 `8_400` 已拥有）；
 * - [CareerTarget.ALL_IN_ONE]：先开齐三隐藏，齐了之后同一轮无缝切入万象宗师。
 */
object CareerPlanner {

    const val MASTER_ATTR_GOAL = 2500L
    const val RETRY_WAIT_MS = 60_000L
    const val WAITING_MANUAL_RECHECK_MS = 5 * 60_000L

    private const val EPS = 1e-9
    // 玩家整理的二星晋升参考值。只在 QQ 隐藏分母时估算，不能据此认定可解锁。
    private const val ESTIMATED_TWO_STAR_POINTS = 4400
    private val STAR_POINTS = Regex("""工分\s*[:：]?\s*(\d+)\s*[/／]\s*(\d+|[?？]+)(?![\d?？]|[.,，]\d)""")

    val HIDDEN_GROUPS: List<Pair<Int, Attr>> = listOf(
        5 to Attr.STRENGTH,
        6 to Attr.INTEL,
        7 to Attr.CHARM,
    )

    private val MASTER_ATTR_ORDER: List<Attr> = listOf(Attr.STRENGTH, Attr.INTEL, Attr.CHARM)

    enum class CareerTarget(val key: String, val cn: String) {
        HIDDEN("hidden", "三隐藏"),
        MASTER("master", "万象宗师"),
        ALL_IN_ONE("all_in_one", "一条龙"),
        ;

        companion object {
            fun of(key: String): CareerTarget = entries.firstOrNull { it.key == key } ?: ALL_IN_ONE
        }
    }

    enum class Stage { HIDDEN, MASTER }

    data class Input(
        val target: CareerTarget,
        val tree: JobTree?,
        val courses: List<CourseInfo>,
        val gold: Int,
        val goldReserve: Int,
        val fatigueMin: Int,
        val studyBrake: String = "no10",
        val hiddenPushTired: Boolean = false,
        val nowMs: Long = System.currentTimeMillis(),
        val stamina: Int = 100,
        val clean: Int = 100,
        val feedBlocked: Boolean = false,
        val bathBlocked: Boolean = false,
        /** 同时有多项等待工分时，优先选择这轮能实际开工的职业。 */
        val readyWorkCareers: Set<Int> = emptySet(),
        /** 用于估算「日均属性产能与预计天数」的满额课程参考表（默认同 [courses]；实时选课仍用 [courses]）。 */
        val etaCourses: List<CourseInfo> = courses,
    )

    sealed interface CareerDecision {
        /** 选定一门课立即学习。 */
        data class Study(
            val course: CourseInfo,
            val targetAttr: Attr,
            val stage: Stage,
            val activeCareerName: String,
            val reason: String,
            val pushedThroughTired: Boolean = false,
        ) : CareerDecision

        /**
         * v2701 职业晋升存在未达成的前置必修课（如武术家需初三《站桩》刷至鎏金）：
         * 优先去指定学园/年级学习该课程（哪怕课程已结课进入「进阶学习」，也要继续学习直至服务端 `finished=true`）；
         * 若对应学园/年级尚未解锁，执行器自动回退执行 [fallbackDecision]（继续常规刷属性与学分，解锁后自动切入必修课）。
         */
        data class StudyRequiredCourse(
            val node: CareerNode,
            val course: CareerRequiredCourse,
            val targetAttr: Attr,
            val stage: Stage,
            val activeCareerName: String,
            val reason: String,
            val fallbackDecision: CareerDecision,
            val pushedThroughTired: Boolean = false,
        ) : CareerDecision

        /** 目标课程仅因当前体力/清洁低于课耗（高于照顾地板）导致 `canDo=false`：先预补给，避免 60s 死循环重读。 */
        data class NeedPreCare(
            val course: CourseInfo,
            val targetAttr: Attr,
            val stage: Stage,
            val activeCareerName: String,
            val needStamina: Int,
            val needClean: Int,
            val reason: String,
        ) : CareerDecision

        /** 目标职业节点已满足解锁条件（`isUnlockable == true`），先走解锁，禁止继续学习溢出。 */
        data class NeedUnlock(
            val node: CareerNode,
            val stage: Stage,
            val reason: String,
        ) : CareerDecision

        /** 触发停课线或学费/解锁金币不足：本轮回退赚钱（`AutoGoal.GOLD`）。 */
        data class FallbackEarnGold(
            val stage: Stage,
            val targetAttr: Attr?,
            val activeCareerName: String,
            val reason: String,
        ) : CareerDecision

        /** 仍缺打工、晋升或前置解锁条件，继续刷属性无法推进。 */
        data class WaitingManualUnlock(
            val node: CareerNode,
            val reason: String,
            val prerequisiteNode: CareerNode? = null,
            val work: BeggarPoints? = null,
        ) : CareerDecision

        /** 职业树缺失/读取异常或无可用课程：等待重试，绝不误判已完成。 */
        data class RetryRead(
            val reason: String,
            val retryAfterMs: Long = RETRY_WAIT_MS,
        ) : CareerDecision

        /** 当前目标已全部达成（服务端职业树确认 `isOwned == true`）。 */
        data class Completed(
            val target: CareerTarget,
            val reason: String,
        ) : CareerDecision
    }

    data class HiddenProgress(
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
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("type", type)
            .put("name", name)
            .put("attr", attr)
            .put("cur", cur)
            .put("unlocked", unlocked)
            .put("active", active)
            .put("can_unlock", canUnlock)
            .put("price", price)
            .put("goal_min", goalMin)
            .put("goal_max", goalMax)
            .put("need_min", needMin)
            .put("need_max", needMax)
            .put("eta_days_min", etaDaysMin)
            .put("eta_days_max", etaDaysMax)
            .put("daily_gain", dailyGain)
            .put("need_text", needText)
            .put("eta_text", etaText)
    }

    data class BeggarPoints(
        val type: Int,
        val stars: Int,
        val current: Int,
        val goal: Int,
        val estimated: Boolean,
    ) {
        val label: String get() = buildString {
            append("小乞丐 $stars 星 · 工分 $current/$goal")
            if (estimated) append("（目标为估算值）")
        }
    }

    /** 只读取小乞丐本星级的升星字段，优先采用 v2701 结构化 `detail.requiredCredit`，属性条件及宗师自己的工分均不能代替。 */
    private fun beggarPoints(node: CareerNode?): BeggarPoints? {
        if (node == null || !node.isOwned || node.curStars !in 1..2) return null
        node.detail.requiredCredit?.takeIf { it.target > 0L }?.let { rc ->
            return BeggarPoints(
                type = node.careerType,
                stars = node.curStars,
                current = rc.current.coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                goal = rc.target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                estimated = false,
            )
        }
        val text = RichText.career(node.detail.upgradeText)
        val match = STAR_POINTS.findAll(text).singleOrNull() ?: return null
        val current = match.groupValues[1].toIntOrNull() ?: return null
        val denominator = match.groupValues[2]
        val estimated = denominator.first() in "?？"
        val goal = when {
            !estimated -> denominator.toIntOrNull()?.takeIf { it > 0 } ?: return null
            node.curStars == 2 -> ESTIMATED_TWO_STAR_POINTS
            else -> return null
        }
        return BeggarPoints(node.careerType, node.curStars, current, goal, estimated)
    }

    data class MasterProgress(
        val name: String,
        val unlocked: Boolean,
        val canUnlock: Boolean,
        val price: Long,
        val strength: Long,
        val intel: Long,
        val charm: Long,
        val goal: Long = MASTER_ATTR_GOAL,
        val pointsText: String = "",
        val totalNeed: Long = 0L,
        val etaDays: Int = -1,
        val dailyGain: Long = 0L,
        val etaText: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("name", name)
            .put("unlocked", unlocked)
            .put("can_unlock", canUnlock)
            .put("price", price)
            .put("strength", strength)
            .put("intel", intel)
            .put("charm", charm)
            .put("goal", goal)
            .put("points_text", pointsText)
            .put("total_need", totalNeed)
            .put("eta_days", etaDays)
            .put("daily_gain", dailyGain)
            .put("eta_text", etaText)
    }

    private const val HIDDEN_FIRST_MIN = 36L
    private const val HIDDEN_FIRST_MAX = 2100L
    private val EXPLICIT_ATTR_PAIR = Regex("""(力量|智力|魅力)\s*[:：]?\s*\d+\s*[/／]\s*(\d{2,6})""")

    /** 从服务端条件文案提取明文属性门槛（例如 `力量 120/750` 返回 `750`；遇到 `???` 返回 null）。 */
    internal fun explicitAttrGoal(conditionText: String, targetAttr: Attr): Long? {
        if (conditionText.isBlank()) return null
        val cn = attrCn(targetAttr)
        if (cn.isEmpty()) return null
        val match = EXPLICIT_ATTR_PAIR.findAll(conditionText).firstOrNull { it.groupValues[1] == cn } ?: return null
        return match.groupValues[2].toLongOrNull()?.takeIf { it > 0L }
    }

    /** 优先采用 v2701 结构化 `detail.requiredAttrs` 目标值，缺失时回退 [conditionText] 正则解析。 */
    internal fun explicitAttrGoal(node: CareerNode, targetAttr: Attr): Long? {
        val structured = node.detail.requiredAttrs
            .firstOrNull { it.attr == targetAttr && it.target > 0L }
            ?.target
        if (structured != null) return structured
        return explicitAttrGoal(node.detail.conditionText, targetAttr)
    }

    /**
     * 将课程目录还原为「满额期单课属性收益」，供日均属性产能与预计解锁天数估算使用（绝不用于实时排课决策）：
     * - 宠物进入 8~12h（五折）或 12h+（一折）疲劳期后，服务端下发的 `CourseInfo.attrGain` 已按当前疲劳折算；
     * - 若今日首读（`DailyStore.pay_first`）记录过更高满额读数，优先按精确首读还原；
     * - 若当日首次启动即处于疲劳期（首读本身已折算），按当前学工疲劳档位（8~12h ×2，12h+ ×10）兜底还原。
     */
    internal fun restoreFullRateCourses(
        courses: List<CourseInfo>,
        fatigueMin: Int,
        alreadyFullRate: Boolean = false,
        firstPerHourX100: (String) -> Int = { 0 },
    ): List<CourseInfo> {
        if (courses.isEmpty() || alreadyFullRate) return courses
        val fallbackScale = when {
            fatigueMin >= 12 * 60 -> 10
            fatigueMin >= 8 * 60 -> 2
            else -> 1
        }
        return courses.map { c ->
            if (c.attrGain <= 0 || c.durationMin <= 0) return@map c
            val firstX100 = if (c.subEventType > 0L) firstPerHourX100("s${c.subEventType}") else 0
            val firstGain = if (firstX100 > 0) {
                kotlin.math.round(firstX100.toDouble() * c.durationMin.toDouble() / 6000.0).toInt()
            } else 0
            val restored = when {
                firstGain > c.attrGain -> firstGain
                fallbackScale > 1 -> c.attrGain * fallbackScale
                else -> c.attrGain
            }
            if (restored == c.attrGain) c else c.copy(attrGain = restored)
        }
    }

    /**
     * 估算每日单属性有效学习产能（点/天）：
     * - `full`：前 8h 满额（480 等效分钟）；
     * - `no10`：前 8h 满额 + 8~12h 五折（480 + 120 = 600 等效分钟）；
     * - 不停课或开启隐藏职业疲惫强推：额外按保守 6h 一折计（+36 = 636 等效分钟）。
     */
    internal fun estimateDailyAttrGain(
        courses: List<CourseInfo>,
        targetAttr: Attr,
        studyBrake: String = "no10",
        pushTired: Boolean = false,
    ): Long {
        val valid = courses.filter { it.attrGain > 0 && it.durationMin > 0 }
        if (valid.isEmpty()) return 0L
        val pool = valid.filter { it.attr == targetAttr }
            .ifEmpty { valid.filter { it.attr == Attr.RANDOM } }
            .ifEmpty { valid }
        val bestPerMin = pool.maxOf { it.attrGain.toDouble() / it.durationMin.toDouble() }
        if (bestPerMin <= 0.0) return 0L
        val effectiveMin = when {
            pushTired || studyBrake == "never" || studyBrake == "off" -> 636.0
            studyBrake == "full" -> 480.0
            else -> 600.0
        }
        return kotlin.math.round(bestPerMin * effectiveMin).toLong().coerceAtLeast(1L)
    }

    /**
     * 计算三隐藏职业一层的属性缺口与预计解锁天数（依据八大职业进阶路线规则）：
     * - 已解锁 0 个隐藏（第 1 个）：参考触发区间 `36 ~ 2100`；
     * - 已解锁 1~2 个隐藏（第 2/3 个）：参考触发区间 `(另外两属性之和) × 2 ~ 6`；
     * - 若服务端返回明文分母则直接按明文精确值计算。
     */
    internal fun computeHiddenEstimate(
        node: CareerNode,
        targetAttr: Attr,
        attrs: Attributes,
        unlockedHiddenCount: Int,
        dailyGain: Long,
    ): HiddenProgress {
        val cur = attrs.of(targetAttr)
        if (node.isOwned || node.isUnlockable) {
            return HiddenProgress(
                type = node.careerType,
                name = node.displayName,
                attr = attrCn(targetAttr),
                cur = cur,
                unlocked = node.isOwned,
                active = false,
                canUnlock = node.isUnlockable,
                price = node.unlockCost,
                dailyGain = dailyGain,
            )
        }
        val explicit = explicitAttrGoal(node, targetAttr)
        val (refMin, refMax) = if (unlockedHiddenCount <= 0) {
            HIDDEN_FIRST_MIN to HIDDEN_FIRST_MAX
        } else {
            val otherSum = (attrs.strength + attrs.intel + attrs.charm - cur).coerceAtLeast(0L)
            val lo = (otherSum * 2L).coerceAtLeast(HIDDEN_FIRST_MIN)
            val hi = (otherSum * 6L).coerceAtLeast(lo)
            lo to hi
        }
        // 节点仍处于未解锁且不可解锁状态时，服务端 conditionText 若包含 ≤cur 的基础/占位分母
        // （例如第 2/3 个隐藏职业仍写静态基础分母，实际触发门槛是动态偏科比例 otherSum×2~6），
        // 绝不能误判成「属性已达标」；仅当明文分母严格高于当前值且不低于规则门槛下限时才采纳明文。
        val trustedExplicit = explicit?.takeIf { goal ->
            goal > cur && if (unlockedHiddenCount <= 0) goal >= refMax else goal >= refMin
        }
        val (goalMin, goalMax) = if (trustedExplicit != null) {
            trustedExplicit to trustedExplicit
        } else {
            refMin to refMax
        }
        val needMin = (goalMin - cur).coerceAtLeast(0L)
        val needMax = (goalMax - cur).coerceAtLeast(0L)
        val daysMin = if (dailyGain > 0L) {
            if (needMin == 0L) 0 else kotlin.math.ceil(needMin.toDouble() / dailyGain.toDouble()).toInt().coerceAtLeast(1)
        } else -1
        val daysMax = if (dailyGain > 0L) {
            if (needMax == 0L) 0 else kotlin.math.ceil(needMax.toDouble() / dailyGain.toDouble()).toInt().coerceAtLeast(1)
        } else -1

        val (rawNeedText, rawEtaText) = when {
            goalMin == goalMax -> {
                val nt = if (needMax == 0L) "已超参考上限($goalMax)" else "差 $needMax"
                val et = when {
                    needMax == 0L -> "持续冲刺中"
                    daysMax < 0 -> ""
                    daysMax <= 1 -> "预计今日可达"
                    else -> "约 $daysMax 天"
                }
                nt to et
            }
            cur < goalMin -> {
                val nt = "差约 ${needMin}~${needMax}"
                val et = when {
                    daysMax < 0 -> ""
                    daysMax <= 1 -> "预计今日可入区间"
                    daysMin == daysMax -> "约 $daysMax 天"
                    else -> "约 ${daysMin}~${daysMax} 天"
                }
                nt to et
            }
            cur <= goalMax -> {
                val nt = "已入区间 · 上限差 $needMax"
                val et = when {
                    daysMax < 0 -> "随时可触发"
                    daysMax <= 1 -> "随时可出 · 上限今日"
                    else -> "随时可出 · 上限约 $daysMax 天"
                }
                nt to et
            }
            else -> {
                "已超参考上限($goalMax)" to "持续冲刺中"
            }
        }
        val unfinishedCourse = node.detail.unfinishedRequiredCourses.firstOrNull()
        val attrSatisfiedByServer = node.detail.requiredAttrs.isNotEmpty() &&
            node.detail.requiredAttrs.all { it.satisfied }
        val (needText, etaText) = if (unfinishedCourse != null) {
            if (attrSatisfiedByServer) {
                "属性已达标 · 待完成必修「${unfinishedCourse.displayLabel}」" to "需完成必修课"
            } else {
                "$rawNeedText · 必修「${unfinishedCourse.name.ifBlank { unfinishedCourse.eventId }}」" to rawEtaText
            }
        } else {
            rawNeedText to rawEtaText
        }
        return HiddenProgress(
            type = node.careerType,
            name = node.displayName,
            attr = attrCn(targetAttr),
            cur = cur,
            unlocked = false,
            active = false,
            canUnlock = false,
            price = node.unlockCost,
            goalMin = goalMin,
            goalMax = goalMax,
            needMin = needMin,
            needMax = needMax,
            etaDaysMin = daysMin,
            etaDaysMax = daysMax,
            dailyGain = dailyGain,
            needText = needText,
            etaText = etaText,
        )
    }

    private fun masterProgress(
        node: CareerNode?,
        attrs: Attributes,
        points: BeggarPoints?,
        courses: List<CourseInfo> = emptyList(),
        studyBrake: String = "no10",
    ): MasterProgress {
        val unlocked = node?.isOwned == true
        val canUnlock = node?.isUnlockable == true
        val needStr = (MASTER_ATTR_GOAL - attrs.strength).coerceAtLeast(0L)
        val needInt = (MASTER_ATTR_GOAL - attrs.intel).coerceAtLeast(0L)
        val needCha = (MASTER_ATTR_GOAL - attrs.charm).coerceAtLeast(0L)
        val totalNeed = needStr + needInt + needCha
        var etaDays = -1
        var avgDaily = 0L
        var etaText = ""
        if (!unlocked && !canUnlock) {
            if (totalNeed == 0L) {
                etaDays = 0
                etaText = "三属性已达标"
            } else {
                val gStr = estimateDailyAttrGain(courses, Attr.STRENGTH, studyBrake, pushTired = false)
                val gInt = estimateDailyAttrGain(courses, Attr.INTEL, studyBrake, pushTired = false)
                val gCha = estimateDailyAttrGain(courses, Attr.CHARM, studyBrake, pushTired = false)
                val validGains = listOf(gStr, gInt, gCha).filter { it > 0L }
                if (validGains.isNotEmpty()) {
                    avgDaily = validGains.average().toLong().coerceAtLeast(1L)
                    val dSum = (if (needStr > 0L && gStr > 0L) needStr.toDouble() / gStr else if (needStr > 0L) needStr.toDouble() / avgDaily else 0.0) +
                        (if (needInt > 0L && gInt > 0L) needInt.toDouble() / gInt else if (needInt > 0L) needInt.toDouble() / avgDaily else 0.0) +
                        (if (needCha > 0L && gCha > 0L) needCha.toDouble() / gCha else if (needCha > 0L) needCha.toDouble() / avgDaily else 0.0)
                    etaDays = kotlin.math.ceil(dSum).toInt().coerceAtLeast(1)
                    val dayStr = if (etaDays <= 1) "预计今日可达" else "约 $etaDays 天"
                    etaText = "三属性共差 $totalNeed · $dayStr（日均 +$avgDaily）"
                } else {
                    etaText = "三属性共差 $totalNeed"
                }
            }
        }
        return MasterProgress(
            name = node?.displayName ?: CareerNode.defaultCareerName(CareerNode.MASTER_TYPE),
            unlocked = unlocked,
            canUnlock = canUnlock,
            price = node?.unlockCost ?: 0L,
            strength = attrs.strength,
            intel = attrs.intel,
            charm = attrs.charm,
            pointsText = if (unlocked || canUnlock) "" else points?.label.orEmpty(),
            totalNeed = totalNeed,
            etaDays = etaDays,
            dailyGain = avgDaily,
            etaText = etaText,
        )
    }

    data class UnlockSummary(
        val enabled: Boolean = false,
        val scope: String = JobAutoUnlocker.SCOPE_TARGET,
        val todaySpent: Long = 0L,
        val todayCount: Int = 0,
        val pendingCount: Int = 0,
        val lastText: String = "",
        val lastAt: Long = 0L,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("enabled", enabled)
            .put("scope", scope)
            .put("today_spent", todaySpent)
            .put("today_count", todayCount)
            .put("pending_count", pendingCount)
            .put("last_text", lastText)
            .put("last_at", lastAt)
    }

    /** 跨进程进度快照（与 `StatusSnapshot` / `FullSnapshot` IPC 契约严格对齐）。 */
    data class CareerProgressSnapshot(
        val at: Long,
        val target: String,
        val phase: String,
        val activeAttr: String,
        val activeName: String,
        val reason: String,
        val hidden: List<HiddenProgress>,
        val master: MasterProgress?,
        val unlock: UnlockSummary = UnlockSummary(),
    ) {
        fun toJson(unlockOverride: UnlockSummary? = null): JSONObject {
            val u = unlockOverride ?: unlock
            val obj = JSONObject()
                .put("at", at)
                .put("target", target)
                .put("phase", phase)
                .put("active_attr", activeAttr)
                .put("active_name", activeName)
                .put("reason", reason)
                .put("hidden", JSONArray().apply { hidden.forEach { put(it.toJson()) } })
                .put("unlock", u.toJson())
            if (master != null) obj.put("master", master.toJson())
            return obj
        }
    }

    data class PlanResult(
        val decision: CareerDecision,
        val snapshot: CareerProgressSnapshot,
    )

    /** 停课线映射（与 `AutoRunner` 保持同一口径）。 */
    fun studyMinFactor(studyBrake: String): Double = when (studyBrake) {
        "full" -> 0.99
        "no10" -> 0.24
        else -> 0.0
    }

    /**
     * 从 `detail.conditionText` 中提取唯一出现的属性（力量/智力/魅力）；
     * 若未出现或出现多个不同属性则回退该分组默认属性。
     */
    fun attrFromConditionText(conditionText: String, fallback: Attr): Attr {
        if (conditionText.isBlank()) return fallback
        val found = ArrayList<Attr>(3)
        if (conditionText.contains("力量")) found += Attr.STRENGTH
        if (conditionText.contains("智力")) found += Attr.INTEL
        if (conditionText.contains("魅力")) found += Attr.CHARM
        return if (found.size == 1) found[0] else fallback
    }

    private fun attrFromNode(node: CareerNode?, fallback: Attr): Attr {
        if (node == null) return fallback
        val structAttrs = node.detail.requiredAttrs.mapNotNull { it.attr }.distinct()
        if (structAttrs.size == 1) return structAttrs[0]
        return attrFromConditionText(node.detail.conditionText, fallback)
    }

    fun attrCn(attr: Attr?): String = when (attr) {
        Attr.STRENGTH -> "力量"
        Attr.INTEL -> "智力"
        Attr.CHARM -> "魅力"
        Attr.RANDOM -> "随机"
        else -> ""
    }

    /**
     * 计算当前开职业目标对应的合法 `nodeKey` 集合（供 `JobAutoUnlocker` `scope=target` 使用）。
     */
    fun targetNodeKeys(target: CareerTarget, tree: JobTree?): Set<String> {
        val out = LinkedHashSet<String>()
        if (target == CareerTarget.HIDDEN || target == CareerTarget.ALL_IN_ONE) {
            for ((type, _) in HIDDEN_GROUPS) {
                val node = tree?.hiddenTier1(type)
                if (node != null) out += node.nodeKey else out += "${type}_${CareerNode.LEVEL_APPRENTICE}"
            }
        }
        if (target == CareerTarget.MASTER || target == CareerTarget.ALL_IN_ONE) {
            val master = tree?.masterNode()
            out += master?.nodeKey ?: "${CareerNode.MASTER_TYPE}_${CareerNode.MASTER_LEVEL}"
        }
        return out
    }

    /** 无职业树兜底时的目标对应默认阶段标识。 */
    fun defaultPhaseForTarget(target: CareerTarget?): String =
        if (target == CareerTarget.MASTER) "master" else "hidden"

    /** 目录默认只现读一个职业，额外带上当前目标需要积累工分的路线。 */
    internal fun workCareers(tree: JobTree, target: CareerTarget): Set<Long> {
        val hidden = CareerNode.HIDDEN_TYPES.mapNotNull(tree::hiddenTier1)
        val hiddenDone = hidden.size == CareerNode.HIDDEN_TYPES.size && hidden.all { it.isOwned }
        if (target == CareerTarget.HIDDEN || (target == CareerTarget.ALL_IN_ONE && !hiddenDone)) {
            return hidden.filter { !it.isOwned && it.canGoWork && !it.canGoStudy }
                .map { it.careerType.toLong() }.toSet()
        }
        val master = tree.masterNode() ?: return emptySet()
        val attrs = tree.attrs ?: return emptySet()
        if (master.isOwned || master.isUnlockable || master.canGoStudy ||
            MASTER_ATTR_ORDER.any { attrs.of(it) < MASTER_ATTR_GOAL }) return emptySet()
        val points = beggarPoints(tree.beggarNode()?.takeUnless { it.canGoStudy }) ?: return emptySet()
        return if (points.current < points.goal) setOf(points.type.toLong()) else emptySet()
    }

    /**
     * 无课程目录依赖的纯进度快照构建器：
     * 供切入开职业、切换冲刺目标、右上角「同步」、长任务 `BUSY`/照顾早退期间与 `SideTasks.readAttrs()` 复用最新职业树，
     * 避免 `careerSnapshot` 长期滞留在「等待读取职业树」。
     */
    fun buildProgressSnapshot(
        tree: JobTree,
        target: CareerTarget,
        unlock: UnlockSummary = UnlockSummary(),
        reasonOverride: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        courses: List<CourseInfo> = emptyList(),
        studyBrake: String = "no10",
        hiddenPushTired: Boolean = false,
    ): CareerProgressSnapshot {
        val attrs = tree.attrs
        val masterNode = tree.masterNode()
        val masterName = masterNode?.displayName ?: CareerNode.defaultCareerName(CareerNode.MASTER_TYPE)
        val hiddenResolved = HIDDEN_GROUPS.map { (type, defAttr) ->
            val node = tree.hiddenTier1(type)
            val attr = attrFromNode(node, defAttr)
            Triple(type, attr, node)
        }
        if (attrs == null) {
            return CareerProgressSnapshot(
                at = nowMs,
                target = target.key,
                phase = "error",
                activeAttr = "",
                activeName = "",
                reason = reasonOverride?.takeIf { it.isNotBlank() } ?: "职业树缺少三属性，等待重读",
                hidden = emptyList(),
                master = null,
                unlock = unlock,
            )
        }

        val unlockedHiddenCount = hiddenResolved.count { it.third?.isOwned == true }

        fun buildHiddenProgress(activeType: Int?): List<HiddenProgress> =
            hiddenResolved.mapNotNull { (type, attr, node) ->
                if (node == null) return@mapNotNull null
                val dailyGain = estimateDailyAttrGain(courses, attr, studyBrake, pushTired = hiddenPushTired)
                computeHiddenEstimate(node, attr, attrs, unlockedHiddenCount, dailyGain).copy(active = (type == activeType))
            }

        val points = beggarPoints(tree.beggarNode())
        val masterProgress = masterProgress(masterNode, attrs, points, courses, studyBrake)

        fun finish(
            phase: String,
            activeAttr: String,
            activeName: String,
            defaultReason: String,
            activeHiddenType: Int? = null,
        ): CareerProgressSnapshot = CareerProgressSnapshot(
            at = nowMs,
            target = target.key,
            phase = phase,
            activeAttr = activeAttr,
            activeName = activeName,
            reason = reasonOverride?.takeIf { it.isNotBlank() } ?: defaultReason,
            hidden = buildHiddenProgress(activeHiddenType),
            master = masterProgress,
            unlock = unlock,
        )

        if (target == CareerTarget.HIDDEN || target == CareerTarget.ALL_IN_ONE) {
            if (hiddenResolved.any { it.third == null }) {
                val missing = hiddenResolved.filter { it.third == null }
                    .joinToString("/") { CareerNode.defaultCareerName(it.first) }
                return finish("error", "", "", "职业树缺少隐藏职业分组（$missing），等待重读")
            }
            val presentHidden = hiddenResolved.map { Triple(it.first, it.second, it.third!!) }
            val remaining = presentHidden.filter { !it.third.isOwned }
            if (remaining.isEmpty()) {
                if (target == CareerTarget.HIDDEN) {
                    return finish("done", "", "", "三隐藏职业（武术家/梦境旅人/大明星）已全部解锁")
                }
            } else {
                val unlockable = remaining.filter { it.third.isUnlockable }
                if (unlockable.isNotEmpty()) {
                    val pick = unlockable.sortedWith(
                        compareByDescending<Triple<Int, Attr, CareerNode>> { attrs.of(it.second) }
                            .thenBy { it.first },
                    ).first()
                    val node = pick.third
                    return finish(
                        phase = "waiting_unlock",
                        activeAttr = attrCn(pick.second),
                        activeName = node.displayName,
                        defaultReason = "${node.displayName}已满足解锁条件（需 ${node.unlockCost} 金币）",
                        activeHiddenType = pick.first,
                    )
                }
                val pick = remaining.sortedWith(
                    compareBy<Triple<Int, Attr, CareerNode>> { hiddenWaitReason(it.third) != null }
                        .thenByDescending { attrs.of(it.second) }
                        .thenBy { it.first },
                ).first()
                val node = pick.third
                val wait = hiddenWaitReason(node)
                val reqCourse = node.detail.unfinishedRequiredCourses.firstOrNull()
                return finish(
                    phase = if (wait != null) "waiting_unlock" else "hidden",
                    activeAttr = attrCn(pick.second),
                    activeName = node.displayName,
                    defaultReason = when {
                        wait != null -> wait
                        reqCourse != null -> "冲刺${node.displayName}必修课「${reqCourse.displayLabel}」"
                        else -> "冲刺${node.displayName}（${attrCn(pick.second)} ${attrs.of(pick.second)}）"
                    },
                    activeHiddenType = pick.first,
                )
            }
        }

        if (masterNode != null && masterNode.isOwned) {
            return finish(
                phase = "done",
                activeAttr = "",
                activeName = masterName,
                defaultReason = "万象宗师已解锁（力量 ${attrs.strength} / 智力 ${attrs.intel} / 魅力 ${attrs.charm}）",
            )
        }
        val unreached = MASTER_ATTR_ORDER
            .map { it to attrs.of(it) }
            .filter { it.second < MASTER_ATTR_GOAL }
        if (unreached.isNotEmpty()) {
            val (targetAttr, curVal) = unreached.sortedWith(
                compareByDescending<Pair<Attr, Long>> { it.second }
                    .thenBy { MASTER_ATTR_ORDER.indexOf(it.first) },
            ).first()
            return finish(
                phase = "master",
                activeAttr = attrCn(targetAttr),
                activeName = masterName,
                defaultReason = "冲刺$masterName（${attrCn(targetAttr)} $curVal/$MASTER_ATTR_GOAL）",
            )
        }
        if (masterNode == null) {
            return finish("error", "", masterName, "三属性已满 $MASTER_ATTR_GOAL，但职业树缺少万象宗师节点")
        }
        if (masterNode.isUnlockable) {
            return finish(
                phase = "waiting_unlock",
                activeAttr = "",
                activeName = masterName,
                defaultReason = "三属性已满 $MASTER_ATTR_GOAL，万象宗师可解锁（需 ${masterNode.unlockCost} 金币）",
            )
        }
        masterNode.detail.unfinishedRequiredCourses.firstOrNull()?.let { reqCourse ->
            return finish(
                phase = "master",
                activeAttr = "",
                activeName = masterName,
                defaultReason = "三属性已满 $MASTER_ATTR_GOAL，冲刺${masterName}必修课「${reqCourse.displayLabel}」",
            )
        }
        val wait = analyzeMasterBlocked(tree, masterNode, hiddenResolved, points)
        return finish(
            phase = if (wait.work != null) "work" else "waiting_unlock",
            activeAttr = "",
            activeName = masterName,
            defaultReason = wait.reason,
        )
    }

    private fun hiddenWaitReason(node: CareerNode): String? = when {
        node.detail.hasUnfinishedRequiredCourse -> null
        node.canGoWork && !node.canGoStudy -> "「${node.displayName}」仍需打工积累工分，暂停该项学习"
        node.unlocked && !node.promoted && !node.isUnlockable -> "「${node.displayName}」仍需晋升，请检查职业树中的晋升条件"
        else -> null
    }

    /** 两个阶段都优先能直接开课的目标，相同条件沿用属性优先级。 */
    private fun coursePriority(decision: CareerDecision): Int = when (decision) {
        is CareerDecision.Study, is CareerDecision.StudyRequiredCourse -> 0
        is CareerDecision.NeedPreCare -> 1
        is CareerDecision.FallbackEarnGold -> 2
        is CareerDecision.WaitingManualUnlock -> 4
        else -> 5
    }

    /** 分析三属性满 2500 但万象宗师暂未 `isUnlockable` 时的缺失前置与可推进前置节点。 */
    private fun analyzeMasterBlocked(
        tree: JobTree,
        masterNode: CareerNode,
        hiddenResolved: List<Triple<Int, Attr, CareerNode?>>,
        points: BeggarPoints?,
    ): CareerDecision.WaitingManualUnlock {
        val beggar = tree.beggarNode()
        if (points != null && points.current < points.goal && !masterNode.canGoStudy && beggar?.canGoStudy == false) {
            val gap = points.goal - points.current
            val gapText = if (points.estimated) "预计还差 $gap 工分" else "还差 $gap 工分"
            return CareerDecision.WaitingManualUnlock(
                masterNode, "三属性已达标，小乞丐$gapText", work = points,
            )
        }
        val missingHidden = hiddenResolved.mapNotNull { it.third }.filter { !it.isOwned }
        val unlockableHidden = missingHidden
            .filter { it.isUnlockable }
            .sortedWith(compareBy<CareerNode> { it.level }.thenBy { it.unlockCost }.thenBy { it.careerType })
        // 识别到小乞丐或 QQ 明确隐藏条件时，不把其它列碰巧可买的职业误作宗师前置。
        val prereq = unlockableHidden.firstOrNull() ?: when {
            beggar != null -> beggar.takeIf { it.isUnlockable }
            masterNode.detail.conditionText.any { it == '?' || it == '？' } -> null
            else -> tree.unlockableNodes().minWithOrNull(
                compareBy<CareerNode> { it.level }.thenBy { it.unlockCost }.thenBy { it.careerType },
            )
        }
        val reason = when {
            prereq != null -> {
                val costText = if (prereq.unlockCost > 0L) "（需 ${prereq.unlockCost} 金币）" else ""
                "三属性已满 $MASTER_ATTR_GOAL，万象宗师需先解锁前置职业「${prereq.displayName}」$costText"
            }
            missingHidden.isNotEmpty() -> {
                val names = missingHidden.joinToString("、") { it.displayName }
                "三属性已满 $MASTER_ATTR_GOAL，缺少前置隐藏职业（$names），可切「一条龙」或先解锁前置"
            }
            masterNode.canGoStudy -> "三属性已达标，QQ 提示仍需学习，请查看职业树中的学习条件"
            points != null && points.current >= points.goal ->
                "三属性已达标，小乞丐工分已达到${if (points.estimated) "参考值" else "目标"}，等待 QQ 确认晋升资格"
            masterNode.canGoWork -> "三属性已达标，QQ 提示仍需打工，请核对小乞丐的星级和工分"
            else ->
                "三属性已达标，万象宗师暂不可解锁，请在「小乞丐」详情中核对星级和工分"
        }
        return CareerDecision.WaitingManualUnlock(masterNode, reason, prerequisiteNode = prereq)
    }

    /** 根据当前树、属性、课程目录与疲劳状态，给出本轮开职业决策与进度快照。 */
    fun decide(input: Input): PlanResult {
        val tree = input.tree
        val attrs = tree?.attrs
        if (tree == null || attrs == null) {
            val reason = "职业树读取失败或缺少三属性，60秒后重读"
            return PlanResult(
                decision = CareerDecision.RetryRead(reason),
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = "error",
                    activeAttr = "",
                    activeName = "",
                    reason = reason,
                    hidden = emptyList(),
                    master = null,
                ),
            )
        }

        val masterNode = tree.masterNode()
        val hiddenResolved = HIDDEN_GROUPS.map { (type, defAttr) ->
            val node = tree.hiddenTier1(type)
            val attr = attrFromNode(node, defAttr)
            Triple(type, attr, node)
        }

        val unlockedHiddenCount = hiddenResolved.count { it.third?.isOwned == true }

        val etaCourses = input.etaCourses.ifEmpty { input.courses }

        fun buildHiddenProgress(activeType: Int?): List<HiddenProgress> =
            hiddenResolved.mapNotNull { (type, attr, node) ->
                if (node == null) return@mapNotNull null
                val dailyGain = estimateDailyAttrGain(etaCourses, attr, input.studyBrake, pushTired = input.hiddenPushTired)
                computeHiddenEstimate(node, attr, attrs, unlockedHiddenCount, dailyGain).copy(active = (type == activeType))
            }

        val points = beggarPoints(tree.beggarNode())
        val masterProgress = masterProgress(masterNode, attrs, points, etaCourses, input.studyBrake)

        // —— 阶段 1：三隐藏（hidden / all_in_one）——
        if (input.target == CareerTarget.HIDDEN || input.target == CareerTarget.ALL_IN_ONE) {
            if (hiddenResolved.any { it.third == null }) {
                val missing = hiddenResolved.filter { it.third == null }
                    .joinToString("/") { CareerNode.defaultCareerName(it.first) }
                val reason = "职业树缺少隐藏职业分组（$missing），60秒后重读"
                return PlanResult(
                    decision = CareerDecision.RetryRead(reason),
                    snapshot = CareerProgressSnapshot(
                        at = input.nowMs,
                        target = input.target.key,
                        phase = "error",
                        activeAttr = "",
                        activeName = "",
                        reason = reason,
                        hidden = buildHiddenProgress(null),
                        master = masterProgress,
                    ),
                )
            }

            val presentHidden = hiddenResolved.map { Triple(it.first, it.second, it.third!!) }
            val remaining = presentHidden.filter { !it.third.isOwned }

            if (remaining.isEmpty()) {
                if (input.target == CareerTarget.HIDDEN) {
                    val reason = "三隐藏职业（武术家/梦境旅人/大明星）已全部解锁"
                    return PlanResult(
                        decision = CareerDecision.Completed(CareerTarget.HIDDEN, reason),
                        snapshot = CareerProgressSnapshot(
                            at = input.nowMs,
                            target = input.target.key,
                            phase = "done",
                            activeAttr = "",
                            activeName = "",
                            reason = reason,
                            hidden = buildHiddenProgress(null),
                            master = masterProgress,
                        ),
                    )
                }
                // all_in_one：三隐藏全部拥有后，同一轮无缝进入万象宗师阶段
            } else {
                // 任意未拥有一层若已满足解锁条件，先解锁绝不溢出学习
                val unlockable = remaining.filter { it.third.isUnlockable }
                if (unlockable.isNotEmpty()) {
                    val pick = unlockable.sortedWith(
                        compareByDescending<Triple<Int, Attr, CareerNode>> { attrs.of(it.second) }
                            .thenBy { it.first },
                    ).first()
                    val node = pick.third
                    val reason = "${node.displayName}已满足解锁条件（需 ${node.unlockCost} 金币）"
                    return PlanResult(
                        decision = CareerDecision.NeedUnlock(node, Stage.HIDDEN, reason),
                        snapshot = CareerProgressSnapshot(
                            at = input.nowMs,
                            target = input.target.key,
                            phase = "waiting_unlock",
                            activeAttr = attrCn(pick.second),
                            activeName = node.displayName,
                            reason = reason,
                            hidden = buildHiddenProgress(pick.first),
                            master = masterProgress,
                        ),
                    )
                }

        val (pick, courseDecision) = remaining.sortedWith(
            compareByDescending<Triple<Int, Attr, CareerNode>> { attrs.of(it.second) }
                .thenBy { it.first },
        ).map { group ->
            val node = group.third
            val wait = hiddenWaitReason(node)
            val dec = if (wait != null) {
                CareerDecision.WaitingManualUnlock(node, wait)
            } else {
                val normalDec = pickHiddenCourse(input, attrs, group.second, node.displayName)
                val reqCourse = node.detail.unfinishedRequiredCourses.firstOrNull()
                val onlyMissingGold = reqCourse == null &&
                    node.detail.requiredAttrs.isNotEmpty() &&
                    node.detail.requiredAttrs.all { it.satisfied } &&
                    (node.detail.requiredCredit == null || node.detail.requiredCredit.satisfied) &&
                    node.unlockCost > 0L &&
                    input.gold.toLong() - node.unlockCost < input.goldReserve.toLong()
                when {
                    reqCourse != null -> buildRequiredCourseDecision(
                        input = input,
                        node = node,
                        reqCourse = reqCourse,
                        targetAttr = group.second,
                        stage = Stage.HIDDEN,
                        activeCareerName = node.displayName,
                        fallbackDecision = normalDec,
                    )
                    onlyMissingGold -> {
                        val deficit = (node.unlockCost + input.goldReserve.toLong() - input.gold.toLong()).coerceAtLeast(1L)
                        CareerDecision.FallbackEarnGold(
                            stage = Stage.HIDDEN,
                            targetAttr = group.second,
                            activeCareerName = node.displayName,
                            reason = "「${node.displayName}」前置条件已达标，解锁金币不足（还差 $deficit），先赚钱",
                        )
                    }
                    else -> normalDec
                }
            }
            group to dec
        }.minBy { (group, decision) ->
            val workNow = decision is CareerDecision.WaitingManualUnlock &&
                group.third.canGoWork && !group.third.canGoStudy && group.first in input.readyWorkCareers
            if (workNow) 3 else coursePriority(decision)
        }
                val (activeType, targetAttr, activeNode) = pick
                val activeName = activeNode.displayName
                val hiddenSnap = buildHiddenProgress(activeType)
                val phase = when (courseDecision) {
                    is CareerDecision.RetryRead -> "error"
                    is CareerDecision.WaitingManualUnlock -> "waiting_unlock"
                    else -> "hidden"
                }
                val reason = decisionReason(courseDecision)
                return PlanResult(
                    decision = courseDecision,
                    snapshot = CareerProgressSnapshot(
                        at = input.nowMs,
                        target = input.target.key,
                        phase = phase,
                        activeAttr = attrCn(targetAttr),
                        activeName = activeName,
                        reason = reason,
                        hidden = hiddenSnap,
                        master = masterProgress,
                    ),
                )
            }
        }

        // —— 阶段 2：万象宗师（master / all_in_one 三隐藏完成后）——
        val hiddenSnap = buildHiddenProgress(null)
        val masterName = masterNode?.displayName ?: CareerNode.defaultCareerName(CareerNode.MASTER_TYPE)

        if (masterNode != null && masterNode.isOwned) {
            val reason = "万象宗师已解锁（力量 ${attrs.strength} / 智力 ${attrs.intel} / 魅力 ${attrs.charm}）"
            return PlanResult(
                decision = CareerDecision.Completed(input.target, reason),
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = "done",
                    activeAttr = "",
                    activeName = masterName,
                    reason = reason,
                    hidden = hiddenSnap,
                    master = masterProgress,
                ),
            )
        }

        val unreached = MASTER_ATTR_ORDER
            .map { it to attrs.of(it) }
            .filter { it.second < MASTER_ATTR_GOAL }

        if (unreached.isNotEmpty()) {
            val sortedUnreached = unreached.sortedWith(
                compareByDescending<Pair<Attr, Long>> { it.second }
                    .thenBy { MASTER_ATTR_ORDER.indexOf(it.first) },
            )
            val (chosenAttr, finalDecision) = sortedUnreached.map { (attr, curVal) ->
                attr to pickMasterCourse(input, attr, curVal, masterName)
            }.minBy { coursePriority(it.second) }
            val phase = if (finalDecision is CareerDecision.RetryRead) "error" else "master"
            val reason = decisionReason(finalDecision)
            return PlanResult(
                decision = finalDecision,
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = phase,
                    activeAttr = attrCn(chosenAttr),
                    activeName = masterName,
                    reason = reason,
                    hidden = hiddenSnap,
                    master = masterProgress,
                ),
            )
        }

        // 三属性均已 >= 2500
        if (masterNode == null) {
            val reason = "三属性已满 $MASTER_ATTR_GOAL，但职业树缺少万象宗师节点，60秒后重读"
            return PlanResult(
                decision = CareerDecision.RetryRead(reason),
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = "error",
                    activeAttr = "",
                    activeName = masterName,
                    reason = reason,
                    hidden = hiddenSnap,
                    master = masterProgress,
                ),
            )
        }

        if (masterNode.isUnlockable) {
            val reason = "三属性已满 $MASTER_ATTR_GOAL，万象宗师可解锁（需 ${masterNode.unlockCost} 金币）"
            return PlanResult(
                decision = CareerDecision.NeedUnlock(masterNode, Stage.MASTER, reason),
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = "waiting_unlock",
                    activeAttr = "",
                    activeName = masterName,
                    reason = reason,
                    hidden = hiddenSnap,
                    master = masterProgress,
                ),
            )
        }

        // 三属性满 2500 但万象宗师仍有未完成的 v2701 前置必修课：优先完成必修课而非陷入手动等待
        masterNode.detail.unfinishedRequiredCourses.firstOrNull()?.let { reqCourse ->
            val fallbackWait = analyzeMasterBlocked(tree, masterNode, hiddenResolved, points)
            val reqDec = buildRequiredCourseDecision(
                input = input,
                node = masterNode,
                reqCourse = reqCourse,
                targetAttr = Attr.NONE,
                stage = Stage.MASTER,
                activeCareerName = masterName,
                fallbackDecision = fallbackWait,
            )
            return PlanResult(
                decision = reqDec,
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = "master",
                    activeAttr = "",
                    activeName = masterName,
                    reason = decisionReason(reqDec),
                    hidden = hiddenSnap,
                    master = masterProgress,
                ),
            )
        }

        // 服务端在金币不足解锁费时可能直接将 canUnlock 置为 false：先查金币缺口，不足直接攒钱而非死等
        if (masterNode.unlockCost > 0L && input.gold.toLong() - masterNode.unlockCost < input.goldReserve.toLong()) {
            val deficit = (masterNode.unlockCost + input.goldReserve.toLong() - input.gold.toLong()).coerceAtLeast(1L)
            val reason = "三属性已满 $MASTER_ATTR_GOAL，解锁金币不足（还差 $deficit），先赚钱"
            return PlanResult(
                decision = CareerDecision.FallbackEarnGold(
                    stage = Stage.MASTER,
                    targetAttr = null,
                    activeCareerName = masterName,
                    reason = reason,
                ),
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = "master",
                    activeAttr = "",
                    activeName = masterName,
                    reason = reason,
                    hidden = hiddenSnap,
                    master = masterProgress,
                ),
            )
        }

        val wait = analyzeMasterBlocked(tree, masterNode, hiddenResolved, points)
        val prereqNode = wait.prerequisiteNode
        // 即使只允许手动解锁，仍要先攒够前置职业费用，避免带着金币缺口无限等待。
        if (prereqNode != null && prereqNode.unlockCost > 0 &&
            input.gold.toLong() - prereqNode.unlockCost < input.goldReserve
        ) {
            val deficit = prereqNode.unlockCost + input.goldReserve - input.gold
            val reason = "正在攒前置「${prereqNode.displayName}」解锁金币（还差 $deficit）"
            return PlanResult(
                CareerDecision.FallbackEarnGold(Stage.MASTER, null, masterName, reason),
                CareerProgressSnapshot(input.nowMs, input.target.key, "master", "", masterName, reason, hiddenSnap, masterProgress),
            )
        }
        return PlanResult(
            decision = wait,
            snapshot = CareerProgressSnapshot(
                at = input.nowMs,
                target = input.target.key,
                phase = if (wait.work != null) "work" else "waiting_unlock",
                activeAttr = "",
                activeName = masterName,
                reason = wait.reason,
                hidden = hiddenSnap,
                master = masterProgress,
            ),
        )
    }

    /**
     * 目标属性（或随机）课程全部 `canDo=false` 时区分根因：
     * 1. 金币不足学费/预留 → [CareerDecision.FallbackEarnGold] 立刻去赚钱；
     * 2. 仅因当前体力/清洁低于高阶课消耗（且未触发照顾封禁）→ [CareerDecision.NeedPreCare] 预补给；
     * 3. 其余服务端条件限制 → [CareerDecision.RetryRead]。
     */
    private fun resolveUnavailableReason(
        input: Input,
        rawPool: List<CourseInfo>,
        targetAttr: Attr,
        stage: Stage,
        activeName: String,
    ): CareerDecision {
        val affordableRaw = rawPool.filter { input.gold >= it.fee && input.gold - it.fee >= input.goldReserve }
        if (affordableRaw.isEmpty()) {
            val minFee = rawPool.minOf { it.fee }
            val need = (minFee + input.goldReserve - input.gold).coerceAtLeast(1)
            return CareerDecision.FallbackEarnGold(
                stage = stage,
                targetAttr = targetAttr,
                activeCareerName = activeName,
                reason = "学费不足（还差 $need 金币），先赚钱",
            )
        }
        val minFactor = studyMinFactor(input.studyBrake)
        val withinBrake = affordableRaw.filter {
            OptimalPlanner.tierFactor(input.fatigueMin, it.durationMin) >= minFactor - EPS
        }
        val tiredPush = withinBrake.isEmpty() && stage == Stage.HIDDEN && input.hiddenPushTired
        val studyableByBrake = if (tiredPush) affordableRaw else withinBrake
        if (studyableByBrake.isEmpty()) {
            return CareerDecision.FallbackEarnGold(
                stage = stage,
                targetAttr = targetAttr,
                activeCareerName = activeName,
                reason = "已达到学习停课线，先赚钱",
            )
        }
        val careBlocked = studyableByBrake.filter { c ->
            val needFeed = c.staminaCost > input.stamina
            val needBath = c.cleanCost > input.clean
            (needFeed || needBath) && c.staminaCost <= 100 && c.cleanCost <= 100 &&
                !(needFeed && input.feedBlocked) && !(needBath && input.bathBlocked)
        }
        if (careBlocked.isNotEmpty()) {
            val best = careBlocked.minWith(if (tiredPush) TIRED_PUSH_ORDER else NORMAL_COURSE_ORDER)
            return CareerDecision.NeedPreCare(
                course = best,
                targetAttr = targetAttr,
                stage = stage,
                activeCareerName = activeName,
                needStamina = best.staminaCost,
                needClean = best.cleanCost,
                reason = "「${best.name}」需体力 ${best.staminaCost}/清洁 ${best.cleanCost}（当前 ${input.stamina}/${input.clean}），先预补给",
            )
        }
        val blocked = studyableByBrake.any { c ->
            (c.staminaCost > input.stamina && input.feedBlocked) ||
                (c.cleanCost > input.clean && input.bathBlocked)
        }
        return if (blocked) CareerDecision.RetryRead("${attrCn(targetAttr)}课程补给受限，请检查饼干、香皂库存和照顾冷却")
        else CareerDecision.RetryRead("目录中${attrCn(targetAttr)}课程暂不可选，稍后重试")
    }

    /** 目录标注可学也要核对当前耗量。反之，定向课全锁时仍检查随机课是否只缺预补给。 */
    private fun canStudyNow(input: Input, course: CourseInfo): Boolean =
        course.canDo && course.staminaCost <= input.stamina && course.cleanCost <= input.clean

    private fun unavailableCourse(
        input: Input,
        validCourses: List<CourseInfo>,
        targetAttr: Attr,
        stage: Stage,
        activeName: String,
    ): CareerDecision {
        val candidates = listOf(targetAttr, Attr.RANDOM).mapNotNull { attr ->
            val pool = validCourses.filter { it.attr == attr }
            if (pool.isEmpty()) null else resolveUnavailableReason(input, pool, targetAttr, stage, activeName)
        }
        return candidates.minByOrNull(::coursePriority)
            ?: CareerDecision.RetryRead("目录中无${attrCn(targetAttr)}或随机属性课程，稍后重试")
    }

    private fun pickHiddenCourse(
        input: Input,
        attrs: Attributes,
        targetAttr: Attr,
        activeName: String,
    ): CareerDecision {
        val validCourses = input.courses.filter { it.attrGain > 0 && it.durationMin > 0 }
        if (validCourses.isEmpty()) {
            return CareerDecision.RetryRead("课程目录为空或暂无可学课程，稍后重试")
        }
        val learnable = validCourses.filter { canStudyNow(input, it) }
        val exact = learnable.filter { it.attr == targetAttr }
        val pool = if (exact.isNotEmpty()) exact else learnable.filter { it.attr == Attr.RANDOM }
        if (pool.isEmpty()) {
            return unavailableCourse(input, validCourses, targetAttr, Stage.HIDDEN, activeName)
        }

        val affordable = pool.filter { input.gold - it.fee >= input.goldReserve }
        if (affordable.isEmpty()) {
            val minFee = pool.minOf { it.fee }
            val need = (minFee + input.goldReserve - input.gold).coerceAtLeast(1)
            return CareerDecision.FallbackEarnGold(
                stage = Stage.HIDDEN,
                targetAttr = targetAttr,
                activeCareerName = activeName,
                reason = "学费不足（还差 $need 金币），先赚钱",
            )
        }

        val minFactor = studyMinFactor(input.studyBrake)
        val withinBrake = affordable.filter {
            OptimalPlanner.tierFactor(input.fatigueMin, it.durationMin) >= minFactor - EPS
        }

        if (withinBrake.isNotEmpty()) {
            val best = pickBestNormalCourse(withinBrake)
            return CareerDecision.Study(
                course = best,
                targetAttr = targetAttr,
                stage = Stage.HIDDEN,
                activeCareerName = activeName,
                reason = "冲刺$activeName（${attrCn(targetAttr)} ${attrs.of(targetAttr)}）→ ${best.name}",
                pushedThroughTired = false,
            )
        }

        if (input.hiddenPushTired) {
            val best = affordable.sortedWith(TIRED_PUSH_ORDER).first()
            return CareerDecision.Study(
                course = best,
                targetAttr = targetAttr,
                stage = Stage.HIDDEN,
                activeCareerName = activeName,
                reason = "三隐藏疲惫强推$activeName → 最短课 ${best.name}",
                pushedThroughTired = true,
            )
        }

        return CareerDecision.FallbackEarnGold(
            stage = Stage.HIDDEN,
            targetAttr = targetAttr,
            activeCareerName = activeName,
            reason = "已达到学习停课线，先赚钱",
        )
    }

    private fun pickMasterCourse(
        input: Input,
        targetAttr: Attr,
        curVal: Long,
        masterName: String,
    ): CareerDecision {
        val validCourses = input.courses.filter { it.attrGain > 0 && it.durationMin > 0 }
        if (validCourses.isEmpty()) {
            return CareerDecision.RetryRead("课程目录为空或暂无可学课程，稍后重试")
        }
        val learnable = validCourses.filter { canStudyNow(input, it) }
        val exact = learnable.filter { it.attr == targetAttr }
        val pool = if (exact.isNotEmpty()) exact else learnable.filter { it.attr == Attr.RANDOM }
        if (pool.isEmpty()) {
            return unavailableCourse(input, validCourses, targetAttr, Stage.MASTER, masterName)
        }

        val affordable = pool.filter { input.gold - it.fee >= input.goldReserve }
        if (affordable.isEmpty()) {
            val minFee = pool.minOf { it.fee }
            val need = (minFee + input.goldReserve - input.gold).coerceAtLeast(1)
            return CareerDecision.FallbackEarnGold(
                stage = Stage.MASTER,
                targetAttr = targetAttr,
                activeCareerName = masterName,
                reason = "学费不足（还差 $need 金币），先赚钱",
            )
        }

        // 万象宗师阶段严格遵守 study_brake，绝不使用 hiddenPushTired
        val minFactor = studyMinFactor(input.studyBrake)
        val withinBrake = affordable.filter {
            OptimalPlanner.tierFactor(input.fatigueMin, it.durationMin) >= minFactor - EPS
        }
        if (withinBrake.isEmpty()) {
            return CareerDecision.FallbackEarnGold(
                stage = Stage.MASTER,
                targetAttr = targetAttr,
                activeCareerName = masterName,
                reason = "已达到学习停课线，先赚钱",
            )
        }

        // 接近 2500 防溢出：目录返回的 attrGain 已按当前疲劳折算，直接与缺口比较，不再二次乘疲劳系数
        val gap = (MASTER_ATTR_GOAL - curVal).toDouble()
        val covering = withinBrake.filter { c ->
            c.attrGain.toDouble() >= gap - EPS
        }
        val best = if (covering.isNotEmpty()) {
            covering.sortedWith(ANTI_OVERFLOW_ORDER).first()
        } else {
            pickBestNormalCourse(withinBrake)
        }

        return CareerDecision.Study(
            course = best,
            targetAttr = targetAttr,
            stage = Stage.MASTER,
            activeCareerName = masterName,
            reason = "冲刺$masterName（${attrCn(targetAttr)} $curVal/$MASTER_ATTR_GOAL）→ ${best.name}",
            pushedThroughTired = false,
        )
    }

    private fun buildRequiredCourseDecision(
        input: Input,
        node: CareerNode,
        reqCourse: CareerRequiredCourse,
        targetAttr: Attr,
        stage: Stage,
        activeCareerName: String,
        fallbackDecision: CareerDecision,
    ): CareerDecision {
        val minFactor = studyMinFactor(input.studyBrake)
        val withinBrake = OptimalPlanner.tierFactor(input.fatigueMin, 10) >= minFactor - EPS
        val pushedThroughTired = !withinBrake && stage == Stage.HIDDEN && input.hiddenPushTired
        if (!withinBrake && !pushedThroughTired) {
            return CareerDecision.FallbackEarnGold(
                stage = stage,
                targetAttr = targetAttr.takeIf { it != Attr.NONE },
                activeCareerName = activeCareerName,
                reason = "已达到学习停课线（待完成必修课「${reqCourse.displayLabel}」），先赚钱",
            )
        }
        val why = when {
            pushedThroughTired -> "三隐藏疲惫强推${activeCareerName}必修课「${reqCourse.displayLabel}」"
            stage == Stage.MASTER -> "三属性已达标，冲刺${activeCareerName}必修课「${reqCourse.displayLabel}」"
            else -> "冲刺${activeCareerName}必修课「${reqCourse.displayLabel}」"
        }
        return CareerDecision.StudyRequiredCourse(
            node = node,
            course = reqCourse,
            targetAttr = targetAttr,
            stage = stage,
            activeCareerName = activeCareerName,
            reason = why,
            fallbackDecision = fallbackDecision,
            pushedThroughTired = pushedThroughTired,
        )
    }

    private fun decisionReason(d: CareerDecision): String = when (d) {
        is CareerDecision.Study -> d.reason
        is CareerDecision.StudyRequiredCourse -> d.reason
        is CareerDecision.NeedPreCare -> d.reason
        is CareerDecision.NeedUnlock -> d.reason
        is CareerDecision.FallbackEarnGold -> d.reason
        is CareerDecision.WaitingManualUnlock -> d.reason
        is CareerDecision.RetryRead -> d.reason
        is CareerDecision.Completed -> d.reason
    }

    /**
     * 常规冲刺选课：在纯属性效率不低于全池最优 90% 的范围内，优先选择未结课课程（且差课时最少），
     * 拿结课额外属性奖励并自动顺延解锁后续高阶课程；无未结课课程或效率落后过多时回退 [NORMAL_COURSE_ORDER]。
     */
    private fun pickBestNormalCourse(pool: List<CourseInfo>): CourseInfo {
        val maxRate = pool.maxOf { it.attrGain.toDouble() / it.durationMin }
        val unfinished = pool.filter { c ->
            c.hasCompletionBonus && (c.attrGain.toDouble() / c.durationMin) >= maxRate * 0.90 - EPS
        }
        return if (unfinished.isNotEmpty()) {
            unfinished.sortedWith(UNFINISHED_NORMAL_COURSE_ORDER).first()
        } else {
            pool.sortedWith(NORMAL_COURSE_ORDER).first()
        }
    }

    private fun remainingLessonsKey(c: CourseInfo): Int =
        if (c.hasCompletionBonus && c.remainingLessons > 0) c.remainingLessons else Int.MAX_VALUE

    /** 未结课常规冲刺排序：`remainingLessons ASC, attrGain/durationMin DESC, durationMin ASC, fee ASC`。 */
    private val UNFINISHED_NORMAL_COURSE_ORDER = Comparator<CourseInfo> { a, b ->
        val remCmp = remainingLessonsKey(a).compareTo(remainingLessonsKey(b))
        if (remCmp != 0) return@Comparator remCmp
        NORMAL_COURSE_ORDER.compare(a, b)
    }

    /** 常规课程排序：`attrGain/durationMin DESC, 未结课优先, durationMin ASC, attrGain DESC, fee ASC`。 */
    private val NORMAL_COURSE_ORDER = Comparator<CourseInfo> { a, b ->
        val ra = a.attrGain.toDouble() / a.durationMin
        val rb = b.attrGain.toDouble() / b.durationMin
        if (abs(ra - rb) > EPS) return@Comparator if (ra > rb) -1 else 1
        if (a.hasCompletionBonus != b.hasCompletionBonus) return@Comparator if (a.hasCompletionBonus) -1 else 1
        if (a.hasCompletionBonus) {
            val remCmp = remainingLessonsKey(a).compareTo(remainingLessonsKey(b))
            if (remCmp != 0) return@Comparator remCmp
        }
        if (a.durationMin != b.durationMin) return@Comparator a.durationMin.compareTo(b.durationMin)
        if (a.attrGain != b.attrGain) return@Comparator b.attrGain.compareTo(a.attrGain)
        if (a.fee != b.fee) return@Comparator a.fee.compareTo(b.fee)
        a.subEventType.compareTo(b.subEventType)
    }

    /** 三隐藏疲惫强推排序：`durationMin ASC, 未结课优先（固定结课奖励不打折）, attrGain/durationMin DESC, fee ASC`。 */
    private val TIRED_PUSH_ORDER = Comparator<CourseInfo> { a, b ->
        if (a.durationMin != b.durationMin) return@Comparator a.durationMin.compareTo(b.durationMin)
        if (a.hasCompletionBonus != b.hasCompletionBonus) return@Comparator if (a.hasCompletionBonus) -1 else 1
        if (a.hasCompletionBonus) {
            val remCmp = remainingLessonsKey(a).compareTo(remainingLessonsKey(b))
            if (remCmp != 0) return@Comparator remCmp
        }
        val ra = a.attrGain.toDouble() / a.durationMin
        val rb = b.attrGain.toDouble() / b.durationMin
        if (abs(ra - rb) > EPS) return@Comparator if (ra > rb) -1 else 1
        if (a.fee != b.fee) return@Comparator a.fee.compareTo(b.fee)
        a.subEventType.compareTo(b.subEventType)
    }

    /** 接近 2500 防溢出排序：`durationMin ASC, 未结课优先, fee ASC, attrGain ASC`。 */
    private val ANTI_OVERFLOW_ORDER = Comparator<CourseInfo> { a, b ->
        if (a.durationMin != b.durationMin) return@Comparator a.durationMin.compareTo(b.durationMin)
        if (a.hasCompletionBonus != b.hasCompletionBonus) return@Comparator if (a.hasCompletionBonus) -1 else 1
        if (a.fee != b.fee) return@Comparator a.fee.compareTo(b.fee)
        if (a.attrGain != b.attrGain) return@Comparator a.attrGain.compareTo(b.attrGain)
        a.subEventType.compareTo(b.subEventType)
    }
}

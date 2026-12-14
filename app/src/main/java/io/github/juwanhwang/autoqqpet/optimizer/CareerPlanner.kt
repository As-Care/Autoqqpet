package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.JobTree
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

        /** 目标职业节点已满足解锁条件（`isUnlockable == true`），先走解锁，禁止继续学习溢出。 */
        data class NeedUnlock(
            val node: CareerNode,
            val stage: Stage,
            val reason: String,
        ) : CareerDecision

        /** 触发停课线或学费不足：本轮回退赚钱（`AutoGoal.GOLD`）。 */
        data class FallbackEarnGold(
            val stage: Stage,
            val targetAttr: Attr?,
            val activeCareerName: String,
            val reason: String,
        ) : CareerDecision

        /** 三属性已满 2500 但万象宗师尚未拥有且暂未可解锁：停学不溢出，等待开放或手动解锁。 */
        data class WaitingManualUnlock(
            val node: CareerNode,
            val reason: String,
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
            val attr = if (node != null) attrFromConditionText(node.detail.conditionText, defAttr) else defAttr
            Triple(type, attr, node)
        }

        fun buildHiddenProgress(activeType: Int?): List<HiddenProgress> =
            hiddenResolved.mapNotNull { (type, attr, node) ->
                if (node == null) return@mapNotNull null
                HiddenProgress(
                    type = type,
                    name = node.displayName,
                    attr = attrCn(attr),
                    cur = attrs.of(attr),
                    unlocked = node.isOwned,
                    active = (type == activeType),
                    canUnlock = node.isUnlockable,
                    price = node.unlockCost,
                )
            }

        val masterProgress = MasterProgress(
            name = masterNode?.displayName ?: CareerNode.defaultCareerName(CareerNode.MASTER_TYPE),
            unlocked = masterNode?.isOwned == true,
            canUnlock = masterNode?.isUnlockable == true,
            price = masterNode?.unlockCost ?: 0L,
            strength = attrs.strength,
            intel = attrs.intel,
            charm = attrs.charm,
            goal = MASTER_ATTR_GOAL,
        )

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

                // 选当前对应属性最高的一组（同分按 5 → 6 → 7）
                val pick = remaining.sortedWith(
                    compareByDescending<Triple<Int, Attr, CareerNode>> { attrs.of(it.second) }
                        .thenBy { it.first },
                ).first()
                val activeType = pick.first
                val targetAttr = pick.second
                val activeNode = pick.third
                val activeName = activeNode.displayName
                val hiddenSnap = buildHiddenProgress(activeType)

                val courseDecision = pickHiddenCourse(input, attrs, targetAttr, activeName)
                val phase = if (courseDecision is CareerDecision.RetryRead) "error" else "hidden"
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
            val (targetAttr, curVal) = unreached.sortedWith(
                compareByDescending<Pair<Attr, Long>> { it.second }
                    .thenBy { MASTER_ATTR_ORDER.indexOf(it.first) },
            ).first()

            val courseDecision = pickMasterCourse(input, targetAttr, curVal, masterName)
            val phase = if (courseDecision is CareerDecision.RetryRead) "error" else "master"
            val reason = decisionReason(courseDecision)
            return PlanResult(
                decision = courseDecision,
                snapshot = CareerProgressSnapshot(
                    at = input.nowMs,
                    target = input.target.key,
                    phase = phase,
                    activeAttr = attrCn(targetAttr),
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

        val reason = "三属性已满 $MASTER_ATTR_GOAL，等待万象宗师解锁条件就绪或手动解锁"
        return PlanResult(
            decision = CareerDecision.WaitingManualUnlock(masterNode, reason),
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

    private fun pickHiddenCourse(
        input: Input,
        attrs: Attributes,
        targetAttr: Attr,
        activeName: String,
    ): CareerDecision {
        val learnable = input.courses.filter { it.canDo && it.attrGain > 0 && it.durationMin > 0 }
        if (learnable.isEmpty()) {
            return CareerDecision.RetryRead("课程目录为空或暂无可学课程，稍后重试")
        }
        val exact = learnable.filter { it.attr == targetAttr }
        val pool = if (exact.isNotEmpty()) exact else learnable.filter { it.attr == Attr.RANDOM }
        if (pool.isEmpty()) {
            return CareerDecision.RetryRead("目录中无${attrCn(targetAttr)}或随机属性课程，稍后重试")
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
            val best = withinBrake.sortedWith(NORMAL_COURSE_ORDER).first()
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
            reason = "已达学习停课线（${input.studyBrake}），先赚钱",
        )
    }

    private fun pickMasterCourse(
        input: Input,
        targetAttr: Attr,
        curVal: Long,
        masterName: String,
    ): CareerDecision {
        val learnable = input.courses.filter { it.canDo && it.attrGain > 0 && it.durationMin > 0 }
        if (learnable.isEmpty()) {
            return CareerDecision.RetryRead("课程目录为空或暂无可学课程，稍后重试")
        }
        val exact = learnable.filter { it.attr == targetAttr }
        val pool = if (exact.isNotEmpty()) exact else learnable.filter { it.attr == Attr.RANDOM }
        if (pool.isEmpty()) {
            return CareerDecision.RetryRead("目录中无${attrCn(targetAttr)}或随机属性课程，稍后重试")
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
                reason = "已达学习停课线（${input.studyBrake}），先赚钱",
            )
        }

        // 接近 2500 防溢出：若有可负担课程的有效增量 >= 缺口，优先最短耗时、最低学费、最小增益
        val gap = (MASTER_ATTR_GOAL - curVal).toDouble()
        val covering = withinBrake.filter { c ->
            val effGain = c.attrGain * OptimalPlanner.tierFactor(input.fatigueMin, c.durationMin)
            effGain >= gap - EPS
        }
        val best = if (covering.isNotEmpty()) {
            covering.sortedWith(ANTI_OVERFLOW_ORDER).first()
        } else {
            withinBrake.sortedWith(NORMAL_COURSE_ORDER).first()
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

    private fun decisionReason(d: CareerDecision): String = when (d) {
        is CareerDecision.Study -> d.reason
        is CareerDecision.NeedUnlock -> d.reason
        is CareerDecision.FallbackEarnGold -> d.reason
        is CareerDecision.WaitingManualUnlock -> d.reason
        is CareerDecision.RetryRead -> d.reason
        is CareerDecision.Completed -> d.reason
    }

    /** 常规课程排序：`attrGain/durationMin DESC, durationMin ASC, attrGain DESC, fee ASC`。 */
    private val NORMAL_COURSE_ORDER = Comparator<CourseInfo> { a, b ->
        val ra = a.attrGain.toDouble() / a.durationMin
        val rb = b.attrGain.toDouble() / b.durationMin
        if (abs(ra - rb) > EPS) return@Comparator if (ra > rb) -1 else 1
        if (a.durationMin != b.durationMin) return@Comparator a.durationMin.compareTo(b.durationMin)
        if (a.attrGain != b.attrGain) return@Comparator b.attrGain.compareTo(a.attrGain)
        if (a.fee != b.fee) return@Comparator a.fee.compareTo(b.fee)
        a.subEventType.compareTo(b.subEventType)
    }

    /** 三隐藏疲惫强推排序：`durationMin ASC, attrGain/durationMin DESC, fee ASC`。 */
    private val TIRED_PUSH_ORDER = Comparator<CourseInfo> { a, b ->
        if (a.durationMin != b.durationMin) return@Comparator a.durationMin.compareTo(b.durationMin)
        val ra = a.attrGain.toDouble() / a.durationMin
        val rb = b.attrGain.toDouble() / b.durationMin
        if (abs(ra - rb) > EPS) return@Comparator if (ra > rb) -1 else 1
        if (a.fee != b.fee) return@Comparator a.fee.compareTo(b.fee)
        a.subEventType.compareTo(b.subEventType)
    }

    /** 接近 2500 防溢出排序：`durationMin ASC, fee ASC, attrGain ASC`。 */
    private val ANTI_OVERFLOW_ORDER = Comparator<CourseInfo> { a, b ->
        if (a.durationMin != b.durationMin) return@Comparator a.durationMin.compareTo(b.durationMin)
        if (a.fee != b.fee) return@Comparator a.fee.compareTo(b.fee)
        if (a.attrGain != b.attrGain) return@Comparator a.attrGain.compareTo(b.attrGain)
        a.subEventType.compareTo(b.subEventType)
    }
}

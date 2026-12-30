package io.github.juwanhwang.autoqqpet.optimizer

import kotlin.math.min
import kotlin.math.roundToLong

/** 自动挡的优化目标（设置 auto_goal）：金币优先 / 工分优先 / 属性优先。 */
enum class AutoGoal { GOLD, POINTS, ATTR }

/**
 * 数学最优调度求解器（纯函数，无 Android 依赖，可单测）。
 *
 * 模型（全部参数由调用方从**实时目录 + 结算学习值**喂入，这里不写死任何单趟产出——
 * 每个人等级/进度不同、升级后目录立刻变，靠每趟结算后重解来跟上）：
 * - 时间只规划到当日 24:00；学习/打工的时长共同累计疲劳，按官方三档（0–480 分钟 100%、
 *   480–720 是 25%、720 后 10%）对跨档任务做分钟级分段折算，作用于课程属性增益与岗位的金币/工分。
 * - 冒险不占疲劳；金币按期望值计，共享一个当日金币池（池深由观测标定），池子见底就不再排。
 * - 补给只有饼干（+10 体力）与香皂片（+10 清洁）参与求解（单价已证最优，价格由设置喂入）；
 *   补给不单独占动作：每个动作执行前按需即时补到够用（封顶 100），花销计入金币——
 *   补早补晚同价、晚补只会更灵活，即时补给不损失最优性，还免得补给分支把状态空间撑爆。
 * - 目标：GOLD=期末金币最大；POINTS/ATTR=对应总量最大，但期末金币不得低于基线
 * - POINTS 另有净亏刹车：某趟工按其所处疲劳档折算后的收入盖不住补给耗费就不排（收入未知的工豁免）
 *   （今日起始金币与预留金取大）；任何时刻金币不得为负。若基线本身已达不到（今天已经花超），
 *   退而求期末金币最大（先回血），不硬凑目标。
 *
 * 算法：按学工累计分钟分层的动态规划，每层只留 Pareto 非支配集（同等或更优的局面只留一个），
 * 带硬上限防爆；触顶时用已找到的最优可行解（滚动时域下每趟重解，近似误差会被下一趟修正）。
 * 冒险在搜索里**按批展开**（一趟转移 = 连刷至多 [ADV_BATCH] 趟）：45 秒一趟的冒险若逐趟展开，
 * 一个疲劳层就能塞下上千个只差一趟冒险的中间局面，预算全耗在冒险链上、学工组合反而算不完
 * （2026-10-17 工分优先实测：240 次求解全部触顶，计划里工永远排在几百趟冒险之后，
 * 执行层只走第一步，于是第一步永远是冒险、整个上午没打过工）。整批的金币期望、补给消耗、
 * 池子扣减都按批算，批大小还会被池子余量与剩余时间自动收小，边界精度不丢。
 * 终局排名在目标值之后先比先手（学/工在前、冒险在后），然后才比金币：冒险不占
 * 疲劳，先冒险后打工的计划工分不减、金币还更多，若先手只在完全同分时才比，
 * 这类计划会一直压过先打工的计划，而执行层只走第一步，正事会被一再顺延。
 *
 * 2026-10-18 两道防线（冒险收益高、池子满时搜索触顶退化，第一步会选错岗位）：
 * 一是目标感知的金币封顶比较——POINTS/ATTR 下金币只需过基线，超出「基线 + 剩余时间
 * 最多还能花掉的学费与补给」的部分在支配与排名里不再产生差异（只钳比较值，真实记账
 * 与基线判定不动），冒险靠多刷金币撑出来的近似局面互相支配、前沿塌缩；
 * 二是贪心保底——求解前先按单位时间收益（POINTS 纯工分/分钟、ATTR 目标属性/分钟、
 * GOLD 金币/分钟）滚动一条完整可行计划垫底，DP 再触顶也不会返回比它差的计划。
 */
object OptimalPlanner {

    data class CourseIn(
        val name: String, val sub: Long, val targetGain: Double,
        val fee: Int, val staminaCost: Int, val cleanCost: Int, val durationMin: Int,
        /** v2701 该课是否尚未结课（学完可解锁后续课程并拿结课奖励）；默认 false 兼容旧版与单测。 */
        val hasCompletionBonus: Boolean = false,
        /** v2701 距离结课还差几节（正数越小越优先结课解锁下一门）。 */
        val remainingLessons: Int = 0,
    )

    data class JobIn(
        val name: String, val sub: Long, val income: Double, val points: Double,
        val staminaCost: Int, val cleanCost: Int, val durationMin: Int,
        /** 收入有没有实数（目录已知或结算学到）。未知时求解器按 0 估，净亏刹车不拦——先跑出数据再说。 */
        val incomeKnown: Boolean = true,
    )

    data class AdventureIn(
        val name: String, val sub: Long, val evGold: Double, val cycleMin: Double,
        val staminaCost: Int = 0, val cleanCost: Int = 0,
    )

    data class Input(
        val goal: AutoGoal,
        val nowMin: Int,
        val fatigueMin: Int,
        val gold: Int,
        val stamina: Int,
        val clean: Int,
        val dayStartGold: Int,
        val reserveGold: Int,
        /** 属性优先今日可亏金币（用户设置 attr_loss_budget）：期末金币底线从 dayStartGold 放宽这个数，
         *  但不穿 reserveGold。其他目标不用。 */
        val lossBudget: Int = 0,
        val courses: List<CourseIn>,
        val jobs: List<JobIn>,
        val adventures: List<AdventureIn>,
        val advPoolLeft: Double,
        val biscuitPrice: Int,
        val soapPrice: Int,
        val endMin: Int = 1440,
        /** 属性优先的停课线：一节课按所处时段折算的平均收益系数低于它就不排（0=不设线）。用户设置 study_brake 映射而来。 */
        val studyMinFactor: Double = 0.0,
    )

    enum class ActKind { STUDY, WORK, ADVENTURE, FEED, BATH }
    data class Act(val kind: ActKind, val sub: Long, val name: String)

    data class Plan(
        val first: Act?,
        val studies: Int, val works: Int, val adventures: Int, val feeds: Int, val baths: Int,
        val endGold: Double, val totalPoints: Double, val totalAttr: Double,
        val summary: String,
    )

    /** 冒险按批展开时一趟转移最多连刷的趟数（45 秒一趟时约 15 分钟一格）。 */
    const val ADV_BATCH = 20

    /** 总展开预算默认值：触顶就用已找到的最优（滚动重解会修正）。 */
    const val MAX_OFFERS = 2_000_000

    /** 单个疲劳层的 Pareto 集上限默认值：超出按终局排名截断。 */
    const val MAX_LAYER = 3_000

    /** [fromFatigue, fromFatigue+durMin) 落在三档里的加权平均倍率。 */
    fun tierFactor(fromFatigue: Int, durMin: Int): Double {
        if (durMin <= 0) return 1.0
        fun overlap(a0: Int, a1: Int, b0: Int, b1: Int): Int =
            maxOf(0, minOf(a1, b1) - maxOf(a0, b0))
        val end = fromFatigue + durMin
        val weighted = overlap(fromFatigue, end, 0, 480) * 1.0 +
            overlap(fromFatigue, end, 480, 720) * 0.25 +
            overlap(fromFatigue, end, 720, Int.MAX_VALUE) * 0.10
        return weighted / durMin
    }

    /**
     * 结算金币按这趟占用的疲劳段还原为满档值（岗位收入学习的入账口径）：实收是被疲劳档
     * 折过的（低至一折），不还原就入账会把满档收益系统性低估，求解时还要再乘一次
     * [tierFactor]，等于折两道。段信息不全（时长未知/起点为负）或倍率过低（噪声放大）时不还原。
     */
    fun fullTierEquivalent(gold: Long, fatigueStart: Int, durMin: Int): Long {
        if (durMin <= 0 || fatigueStart < 0) return gold
        val f = tierFactor(fatigueStart, durMin)
        return if (f >= 0.05) (gold / f).roundToLong() else gold
    }

    /**
     * 将服务器实时目录返回的“已按当前疲劳折算的读数”（岗位本金 f8、工分 f15、课程属性等）
     * 还原为满档（100%）基准值再喂入求解器，避免求解器内部再乘一次 [tierFactor] 造成双重折算
     * （如 12h 后被折成 10% × 10% = 1%，导致净亏刹车误杀全部岗位）。
     */
    fun fullTierValue(observed: Double, fatigueStart: Int, durMin: Int): Double {
        if (durMin <= 0 || fatigueStart < 0 || observed <= 0.0) return observed
        val f = tierFactor(fatigueStart, durMin)
        return if (f >= 0.05) observed / f else observed
    }

    /**
     * 计算规划截止时刻（分钟）：严格贴近当日 24:00（默认预留 5 分钟结算缓冲 → 1435），
     * 绝不在临近零点时把截止时间延后到次日而派发跨零点长任务（避免白白占用次日满档窗口）；
     * 当距离零点已不足 5 分钟时退回 1440，仅放行可在零点前完成的短冒险或干净等待跨天刷新。
     */
    fun effectiveEndMin(
        nowMin: Int,
        minTaskMin: Int = 0,
        baseEndMin: Int = 1440,
        bufferMin: Int = 5,
    ): Int {
        val cutoff = (baseEndMin - bufferMin.coerceAtLeast(0)).coerceAtLeast(0)
        return if (nowMin < cutoff) cutoff else baseEndMin
    }

    /**
     * 求解器给一个岗位定的工分：目录标称（服务器现读的满档值）优先。
     * 实收学习值是被疲劳档折过的原始均值——拿它当满档值喂进来，求解时还要再乘一次
     * [tierFactor]，等于折两道，长档被压得最狠（2026-11-06 群友实报：工分优先全天跑
     * 10 分钟短工，目录里 45 分档明明 72 点/小时却排不上；且不跑就没新样本，永远纠不回来）。
     * 目录没给工分（0）时才回退学习值，保住「先跑出数据再说」的老口径。
     */
    fun jobPoints(catalogPoints: Int, learned: Double?): Double =
        if (catalogPoints > 0) catalogPoints.toDouble() else learned ?: 0.0

    private data class State(
        val t: Double, val fatigue: Int, val gold: Double, val stamina: Int, val clean: Int,
        val pool: Double, val points: Double, val attr: Double,
        val first: Act?, val studies: Int, val works: Int, val advs: Int, val feeds: Int, val baths: Int,
        val firstUnfinished: Boolean = false,
        val firstRemLessons: Int = Int.MAX_VALUE,
    )

    /** 单动作补给折算成本（金币）：体力按饼干单价、清洁按香皂单价折算。 */
    private fun supplyCost(staminaCost: Int, cleanCost: Int, biscuitPrice: Int, soapPrice: Int): Double =
        staminaCost / 10.0 * biscuitPrice + cleanCost / 10.0 * soapPrice

    /**
     * 输入课程同档预剪枝（仅属性优先需要课程）：
     *  - 剔除无效时长或 0 目标属性收益的课程（在属性优先下只烧钱/烧疲劳、零增益）；
     *  - 同 durationMin 内被其他课程在「收益≥、学费≤、耗体≤、耗洁≤」上全面支配的课程直接剔除；
     *  - **已结课课程绝不支配未结课课程**，同参数时未结课支配已结课（同未结课则剩余课时更少优先），确保学完一门自动顺延学下一门。
     */
    private fun pruneCourses(goal: AutoGoal, courses: List<CourseIn>): List<CourseIn> {
        if (goal != AutoGoal.ATTR) return emptyList()
        val valid = courses.filter { it.durationMin > 0 && it.targetGain > 0.0 }
        val out = ArrayList<CourseIn>(valid.size)
        for (i in valid.indices) {
            val b = valid[i]
            val dominated = valid.indices.any { j ->
                if (i == j) return@any false
                val a = valid[j]
                val aRem = if (a.hasCompletionBonus && a.remainingLessons > 0) a.remainingLessons else Int.MAX_VALUE
                val bRem = if (b.hasCompletionBonus && b.remainingLessons > 0) b.remainingLessons else Int.MAX_VALUE
                val bonusCovers = (a.hasCompletionBonus || !b.hasCompletionBonus) &&
                    (!a.hasCompletionBonus || !b.hasCompletionBonus || aRem <= bRem)
                val bonusStrict = (a.hasCompletionBonus && !b.hasCompletionBonus) ||
                    (a.hasCompletionBonus && b.hasCompletionBonus && aRem < bRem)
                a.durationMin == b.durationMin &&
                    bonusCovers &&
                    a.targetGain >= b.targetGain - 1e-9 &&
                    a.fee <= b.fee &&
                    a.staminaCost <= b.staminaCost &&
                    a.cleanCost <= b.cleanCost &&
                    (a.targetGain > b.targetGain + 1e-9 || a.fee < b.fee || a.staminaCost < b.staminaCost ||
                        a.cleanCost < b.cleanCost || bonusStrict || j < i)
            }
            if (!dominated) out += b
        }
        return out
    }

    /**
     * 输入岗位同档预剪枝：剔除同一时长下被其他岗位全面支配的候选，大幅压缩多职业并发分支数。
     *  - ATTR：打工只负责赚学费，剔除无已知正收入或净收益≤0的岗位，按「收入≥、耗体≤、耗洁≤」去劣；
     *  - GOLD：按「收入≥、耗体≤、耗洁≤、工分≥」去劣（保留未知收入项交由外部学习）；
     *  - POINTS：按「工分≥、收入≥、耗体≤、耗洁≤、incomeKnown 覆盖」去劣。
     */
    private fun pruneJobs(goal: AutoGoal, jobs: List<JobIn>, biscuitPrice: Int, soapPrice: Int): List<JobIn> {
        val valid = jobs.filter { j ->
            if (j.durationMin <= 0) return@filter false
            when (goal) {
                AutoGoal.ATTR -> j.incomeKnown && j.income > supplyCost(j.staminaCost, j.cleanCost, biscuitPrice, soapPrice) + 1e-9
                AutoGoal.GOLD -> !j.incomeKnown || j.income > supplyCost(j.staminaCost, j.cleanCost, biscuitPrice, soapPrice) + 1e-9
                AutoGoal.POINTS -> j.points > 0.0 || (j.incomeKnown && j.income > 0.0)
            }
        }
        val out = ArrayList<JobIn>(valid.size)
        for (i in valid.indices) {
            val b = valid[i]
            val dominated = valid.indices.any { j ->
                if (i == j) return@any false
                val a = valid[j]
                if (a.durationMin != b.durationMin) return@any false
                val covers = when (goal) {
                    AutoGoal.ATTR -> a.income >= b.income - 1e-9 && a.staminaCost <= b.staminaCost && a.cleanCost <= b.cleanCost
                    AutoGoal.GOLD -> a.incomeKnown == b.incomeKnown && a.income >= b.income - 1e-9 &&
                        a.points >= b.points - 1e-9 && a.staminaCost <= b.staminaCost && a.cleanCost <= b.cleanCost
                    AutoGoal.POINTS -> a.points >= b.points - 1e-9 && a.income >= b.income - 1e-9 &&
                        a.staminaCost <= b.staminaCost && a.cleanCost <= b.cleanCost && (a.incomeKnown || !b.incomeKnown)
                }
                if (!covers) return@any false
                val strict = a.income > b.income + 1e-9 || a.points > b.points + 1e-9 ||
                    a.staminaCost < b.staminaCost || a.cleanCost < b.cleanCost
                strict || j < i
            }
            if (!dominated) out += b
        }
        return out
    }

    /** 输入冒险预剪枝：只保留扣除补给后净盈利（evGold > 补给成本）且不被其他冒险全面支配的候选。 */
    private fun pruneAdventures(advs: List<AdventureIn>, biscuitPrice: Int, soapPrice: Int): List<AdventureIn> {
        val valid = advs.filter { a ->
            a.evGold > 0.0 && a.cycleMin > 0.0 &&
                a.evGold > supplyCost(a.staminaCost, a.cleanCost, biscuitPrice, soapPrice) + 1e-9
        }
        val out = ArrayList<AdventureIn>(valid.size)
        for (i in valid.indices) {
            val b = valid[i]
            val dominated = valid.indices.any { j ->
                if (i == j) return@any false
                val a = valid[j]
                a.cycleMin <= b.cycleMin + 1e-9 &&
                    a.evGold >= b.evGold - 1e-9 &&
                    a.staminaCost <= b.staminaCost &&
                    a.cleanCost <= b.cleanCost &&
                    (a.cycleMin < b.cycleMin - 1e-9 || a.evGold > b.evGold + 1e-9 ||
                        a.staminaCost < b.staminaCost || a.cleanCost < b.cleanCost || j < i)
            }
            if (!dominated) out += b
        }
        return out
    }

    fun solve(inp: Input, maxOffers: Int = MAX_OFFERS, maxLayer: Int = MAX_LAYER, timeBudgetMs: Long = 3000): Plan? {
        if (inp.courses.isEmpty() && inp.jobs.isEmpty() && inp.adventures.isEmpty()) return null
        val horizon = (inp.endMin - inp.nowMin).toDouble()
        if (horizon <= 0) return null

        val courses = pruneCourses(inp.goal, inp.courses)
        val jobs = pruneJobs(inp.goal, inp.jobs, inp.biscuitPrice, inp.soapPrice)
        val adventures = pruneAdventures(inp.adventures, inp.biscuitPrice, inp.soapPrice)
        val bestTailAdv: AdventureIn? = adventures.maxByOrNull { a ->
            (a.evGold - supplyCost(a.staminaCost, a.cleanCost, inp.biscuitPrice, inp.soapPrice)) / a.cycleMin
        }
        // 单趟正事（学习/打工）最多可能需要垫付的现金（学费 + 补给），高于此值时无需在 DP 中途提前穿插冒险凑钱
        val maxActionCashNeed: Double = run {
            val cMax = courses.maxOfOrNull { c ->
                c.fee + ((c.staminaCost + 9) / 10) * inp.biscuitPrice + ((c.cleanCost + 9) / 10) * inp.soapPrice
            } ?: 0
            val jMax = jobs.maxOfOrNull { j ->
                ((j.staminaCost + 9) / 10) * inp.biscuitPrice + ((j.cleanCost + 9) / 10) * inp.soapPrice
            } ?: 0
            maxOf(cMax, jMax).toDouble()
        }

        // 期末金币底线：默认不低于 max(早上金币, 预留金)；属性优先填了可亏额度就放宽到
        // 早上金币减去额度——拿金币换属性，不再为了守底线先去赚钱；预留金是绝对底线，放宽不穿它。
        val floorGold = if (inp.goal == AutoGoal.ATTR)
            maxOf(inp.reserveGold, inp.dayStartGold - inp.lossBudget).toDouble()
        else maxOf(inp.dayStartGold, inp.reserveGold).toDouble()

        val start = State(0.0, inp.fatigueMin, inp.gold.toDouble(), inp.stamina, inp.clean,
            inp.advPoolLeft, 0.0, 0.0, null, 0, 0, 0, 0, 0)

        // —— 目标感知的金币封顶（只钳比较用的值，State 里的真实记账、基线可行性判定一律不动）——
        val feeRate = if (inp.goal == AutoGoal.ATTR) {
            courses.maxOfOrNull { it.fee.toDouble() / it.durationMin } ?: 0.0
        } else 0.0
        val courseBurnRate = if (inp.goal == AutoGoal.ATTR) {
            courses.maxOfOrNull { (it.staminaCost + it.cleanCost).toDouble() / it.durationMin } ?: 0.0
        } else 0.0
        val jobBurnRate = jobs.maxOfOrNull { (it.staminaCost + it.cleanCost).toDouble() / it.durationMin } ?: 0.0
        val burnRateSW = maxOf(courseBurnRate, jobBurnRate)
        val advMinEv = adventures.minOfOrNull { it.evGold }
        val advMinCycle = adventures.minOfOrNull { it.cycleMin }
        val advMaxBurn = adventures.maxOfOrNull { it.staminaCost + it.cleanCost } ?: 0
        val priceMax = maxOf(inp.biscuitPrice, inp.soapPrice)
        val goldCapGlobal: Double = run {
            var spend = horizon * feeRate + (horizon * burnRateSW / 10.0 + 2.0) * priceMax
            if (advMinEv != null && advMinCycle != null && advMaxBurn > 0) {
                val trips = min(horizon / advMinCycle, inp.advPoolLeft / advMinEv)
                spend += (trips * advMaxBurn / 10.0 + 2.0) * priceMax
            }
            floorGold + spend
        }
        fun cappedGold(s: State): Double =
            if (inp.goal == AutoGoal.GOLD) s.gold else min(s.gold, goldCapGlobal)

        /** A 在每个当前目标关心的维度都不差于 B 且时间/疲劳不更多 → B 没必要再展开。金币按封顶口径比（见上）；属性优先下已结课首步不支配未结课首步。 */
        fun dominates(a: State, b: State): Boolean =
            a.t <= b.t && a.fatigue <= b.fatigue && cappedGold(a) >= cappedGold(b) && a.stamina >= b.stamina &&
                a.clean >= b.clean && a.pool >= b.pool &&
                (inp.goal == AutoGoal.ATTR || a.points >= b.points) &&
                (inp.goal != AutoGoal.ATTR || (a.attr >= b.attr && (a.firstUnfinished || !b.firstUnfinished)))

        // 先手偏好：学/工是正事，冒险是填充。排名里排在金币之前（见 rank）——
        // 只在终局完全同分时才比先手的话，「先冒险后打工」的计划工分不减、
        // 金币更多，会一直压过先打工的计划，而执行层只走第一步，正事被无限期
        // 顺延（靠「最后总能塞下」兜底太脆，不算修好）。
        // 属性优先例外：打工在这一挡只是凑学费的手段，和冒险同类，而冒险凑钱更快、
        // 又不占疲劳——先手只认学习，其次冒险，打工排最后。否则属性涨幅清零时
        // （比如课程被停课线剔光），同分计划永远打工开局，执行层只走第一步、
        // 重解又得同一计划，一整天卡在打工上（2026-10-29 真机实测：疲劳 755 分后
        // 连续三轮决策都是同一趟 10 分钟工、计划里 605 趟冒险一趟没跑）。
        fun firstPref(s: State): Int =
            if (inp.goal == AutoGoal.ATTR) when (s.first?.kind) {
                ActKind.STUDY -> 2
                ActKind.ADVENTURE -> 1
                else -> 0
            } else when (s.first?.kind) {
                ActKind.WORK -> 2
                ActKind.ADVENTURE -> 1
                else -> 0
            }
        /** 首步学习偏好：同等总属性下优先未结课课程，同未结课优先剩余课时更少（更快结课解锁下一门）。 */
        fun studyFirstTieRank(s: State): Double =
            if (inp.goal == AutoGoal.ATTR && s.first?.kind == ActKind.STUDY && s.firstUnfinished) {
                10_000.0 - s.firstRemLessons.coerceIn(0, 9_999).toDouble()
            } else 0.0
        // 终局排名：先比可行性（POINTS/ATTR 的期末基线，用真实金币判），再比目标，
        // 然后比先手（正事先行；属性优先同分时首步优先未结课课程），最后才比金币（先封顶、后真实）；不可行时仍按
        // 真实金币比回血进度，次序不变。
        fun rank(s: State): DoubleArray {
            val feasible = if (inp.goal == AutoGoal.GOLD) 1.0 else if (s.gold >= floorGold - 1e-9) 1.0 else 0.0
            return when (inp.goal) {
                AutoGoal.GOLD -> doubleArrayOf(1.0, s.gold, s.attr, s.points)
                AutoGoal.POINTS -> if (feasible > 0) doubleArrayOf(feasible, s.points, firstPref(s).toDouble(), cappedGold(s), s.gold)
                    else doubleArrayOf(feasible, s.gold, s.points, s.attr, s.attr)
                AutoGoal.ATTR -> if (feasible > 0) doubleArrayOf(feasible, s.attr, firstPref(s).toDouble(), studyFirstTieRank(s), cappedGold(s), s.gold)
                    else doubleArrayOf(feasible, s.gold, s.attr, s.points, s.points, 0.0)
            }
        }
        fun better(a: State, b: State): Boolean {
            val ra = rank(a); val rb = rank(b)
            for (i in ra.indices) {
                if (ra[i] > rb[i] + 1e-9) return true
                if (rb[i] > ra[i] + 1e-9) return false
            }
            if (firstPref(a) != firstPref(b)) return firstPref(a) > firstPref(b)
            return studyFirstTieRank(a) > studyFirstTieRank(b) + 1e-9
        }

        var best: State = start
        var truncated = false
        var offers = 0

        // 按“学工累计分钟（疲劳）”分层做动态规划：学习/打工只会把层数往大推，冒险/补给留在本层。
        // 每层只留 Pareto 集，新局面入层时与全层比支配——跨代支配也一并生效，
        // 不会像按动作数逐代展开那样把深处的均衡最优解饿死或淹没在展开预算里。
        val layers = java.util.TreeMap<Int, ArrayList<State>>()
        val pending = java.util.TreeMap<Int, java.util.ArrayDeque<State>>()

        // 即时补给：把体力/清洁按需补到够做这个动作（封顶 100），学费与补给钱一并扣；
        // 金币不够（含补给）返回 null，这个动作在当前局面下做不了。
        fun withSupplies(s: State, costSt: Int, costCl: Int, fee: Int): State? {
            var st = s.stamina; var cl = s.clean; var gold = s.gold; var f = 0; var b = 0
            while (st < costSt) {
                if (gold < inp.biscuitPrice || st >= 100) return null
                gold -= inp.biscuitPrice; st = min(100, st + 10); f++
            }
            while (cl < costCl) {
                if (gold < inp.soapPrice || cl >= 100) return null
                gold -= inp.soapPrice; cl = min(100, cl + 10); b++
            }
            if (gold < fee) return null
            return s.copy(gold = gold - fee, stamina = st, clean = cl, feeds = s.feeds + f, baths = s.baths + b)
        }

        // 整批补给：总量可以超过 100（中途分批喂/洗），按缺口向上取整买齐，钱不够整批做不了。
        // 中途不饿着的前提是单趟消耗 ≤ 100（目录实测远小于此），按需在趟间补即可。
        fun withBatchSupplies(s: State, totalSt: Int, totalCl: Int): State? {
            var gold = s.gold; var f = 0; var b = 0
            if (totalSt > s.stamina) { f = (totalSt - s.stamina + 9) / 10; gold -= f * inp.biscuitPrice }
            if (totalCl > s.clean) { b = (totalCl - s.clean + 9) / 10; gold -= b * inp.soapPrice }
            if (gold < 0) return null
            return s.copy(gold = gold, stamina = s.stamina + f * 10, clean = s.clean + b * 10,
                feeds = s.feeds + f, baths = s.baths + b)
        }

        /**
         * 冒险尾段快速结算（O(1) 替代每层展开几十步冒险链）：
         * 冒险不占学工疲劳，在学工安排后用净时薪最高的冒险把剩余时间/冒险池填满，
         * 与中间穿插冒险的最终金币/目标完全等价，且彻底消除冒险链造成的状态爆炸。
         */
        fun withAdventureTail(s: State): State {
            val a = bestTailAdv ?: return s
            if (s.pool <= 0.01) return s
            val remMin = horizon - s.t
            if (remMin < a.cycleMin) return s
            val poolTrips = kotlin.math.ceil(s.pool / a.evGold).toInt()
            val timeTrips = (remMin / a.cycleMin).toInt()
            val n = minOf(poolTrips, timeTrips)
            if (n <= 0) return s
            val direct = withBatchSupplies(s, a.staminaCost * n, a.cleanCost * n)
            if (direct != null) {
                val gain = min(a.evGold * n, s.pool)
                val after = direct.copy(
                    t = s.t + a.cycleMin * n,
                    gold = direct.gold + gain,
                    pool = s.pool - gain,
                    stamina = direct.stamina - a.staminaCost * n,
                    clean = direct.clean - a.cleanCost * n,
                    first = s.first ?: Act(ActKind.ADVENTURE, a.sub, a.name),
                    advs = s.advs + n,
                )
                return if (after.gold > s.gold + 1e-9) after else s
            }
            // 极低起始金币无法一次性垫付全量补给时，按批滚雪球推进
            var cur = s
            var left = n
            while (left > 0 && cur.pool > 0.01) {
                val step = minOf(ADV_BATCH, left)
                val b = withBatchSupplies(cur, a.staminaCost * step, a.cleanCost * step)
                if (b != null) {
                    val gain = min(a.evGold * step, cur.pool)
                    val next = b.copy(
                        t = cur.t + a.cycleMin * step, gold = b.gold + gain, pool = cur.pool - gain,
                        stamina = b.stamina - a.staminaCost * step, clean = b.clean - a.cleanCost * step,
                        first = cur.first ?: Act(ActKind.ADVENTURE, a.sub, a.name), advs = cur.advs + step,
                    )
                    if (next.gold <= cur.gold + 1e-9) break
                    cur = next
                    left -= step
                } else {
                    val b1 = withBatchSupplies(cur, a.staminaCost, a.cleanCost) ?: break
                    val g1 = min(a.evGold, cur.pool)
                    val next1 = b1.copy(
                        t = cur.t + a.cycleMin, gold = b1.gold + g1, pool = cur.pool - g1,
                        stamina = b1.stamina - a.staminaCost, clean = b1.clean - a.cleanCost,
                        first = cur.first ?: Act(ActKind.ADVENTURE, a.sub, a.name), advs = cur.advs + 1,
                    )
                    if (next1.gold <= cur.gold + 1e-9) break
                    cur = next1
                    left--
                }
            }
            return cur
        }

        fun insert(ns: State) {
            offers++
            if (better(ns, best)) best = ns
            val tailed = withAdventureTail(ns)
            if (tailed !== ns && better(tailed, best)) best = tailed
            val set = layers.getOrPut(ns.fatigue) { ArrayList() }
            for (e in set) if (dominates(e, ns)) {
                val replaceTie = dominates(ns, e) && (
                    firstPref(ns) > firstPref(e) ||
                        (firstPref(ns) == firstPref(e) && studyFirstTieRank(ns) > studyFirstTieRank(e) + 1e-9)
                )
                if (replaceTie) {
                    set.remove(e); set += ns
                    pending.getOrPut(ns.fatigue) { java.util.ArrayDeque() } += ns
                }
                return
            }
            set.removeAll { dominates(ns, it) }
            if (set.size >= maxLayer) {
                truncated = true
                val worst = set.minWithOrNull { a, b -> if (better(a, b)) 1 else if (better(b, a)) -1 else 0 } ?: return
                if (!better(ns, worst)) return
                set.remove(worst)
            }
            set += ns
            pending.getOrPut(ns.fatigue) { java.util.ArrayDeque() } += ns
        }

        // —— 贪心保底种子：按单位时间「净收益」先滚动一条完整可行计划，给 best 垫底 ——
        fun greedySeed(): State {
            var s = start
            var guard = 0
            while (guard++ < 20000) {
                var next: State? = null
                var bestRate = 0.0
                var bestUnfinished = false
                var bestRemLessons = Int.MAX_VALUE
                if (inp.goal == AutoGoal.ATTR) for (c in courses) {
                    if (s.t + c.durationMin > horizon) continue
                    val tf = tierFactor(s.fatigue, c.durationMin)
                    if (tf < inp.studyMinFactor - 1e-9) continue
                    val rate = c.targetGain * tf / c.durationMin
                    val cRem = if (c.hasCompletionBonus && c.remainingLessons > 0) c.remainingLessons else Int.MAX_VALUE
                    val beatsRate = rate > bestRate + 1e-9
                    val tiesRateWithBetterBonus = kotlin.math.abs(rate - bestRate) <= 1e-9 && bestRate > 0.0 && (
                        (c.hasCompletionBonus && !bestUnfinished) ||
                            (c.hasCompletionBonus && bestUnfinished && cRem < bestRemLessons)
                    )
                    if (!beatsRate && !tiesRateWithBetterBonus) continue
                    val base = withSupplies(s, c.staminaCost, c.cleanCost, c.fee) ?: continue
                    bestRate = rate
                    bestUnfinished = c.hasCompletionBonus
                    bestRemLessons = cRem
                    next = base.copy(
                        t = s.t + c.durationMin, fatigue = s.fatigue + c.durationMin,
                        stamina = base.stamina - c.staminaCost, clean = base.clean - c.cleanCost,
                        attr = s.attr + c.targetGain * tf,
                        first = s.first ?: Act(ActKind.STUDY, c.sub, c.name), studies = s.studies + 1,
                        firstUnfinished = if (s.first == null) c.hasCompletionBonus else s.firstUnfinished,
                        firstRemLessons = if (s.first == null) cRem else s.firstRemLessons,
                    )
                }
                for (j in jobs) {
                    if (s.t + j.durationMin > horizon) continue
                    val tf = tierFactor(s.fatigue, j.durationMin)
                    val sCost = supplyCost(j.staminaCost, j.cleanCost, inp.biscuitPrice, inp.soapPrice)
                    if (inp.goal == AutoGoal.POINTS && j.incomeKnown && j.income * tf < sCost - 1e-9) continue
                    val rate = when (inp.goal) {
                        AutoGoal.POINTS -> j.points * tf / j.durationMin
                        // 金币优先按扣除饼干/香皂后的「净收益/分钟」比价，防止疲劳后高耗体岗位虚高
                        AutoGoal.GOLD -> if (j.incomeKnown) (j.income * tf - sCost) / j.durationMin else 0.0
                        AutoGoal.ATTR -> 0.0
                    }
                    if (rate <= bestRate) continue
                    val base = withSupplies(s, j.staminaCost, j.cleanCost, 0) ?: continue
                    bestRate = rate
                    next = base.copy(
                        t = s.t + j.durationMin, fatigue = s.fatigue + j.durationMin,
                        gold = base.gold + j.income * tf,
                        stamina = base.stamina - j.staminaCost, clean = base.clean - j.cleanCost,
                        points = s.points + j.points * tf,
                        first = s.first ?: Act(ActKind.WORK, j.sub, j.name), works = s.works + 1,
                    )
                }
                if (inp.goal == AutoGoal.GOLD) for (a in adventures) {
                    if (s.t + a.cycleMin > horizon || s.pool <= 0.01) continue
                    val netEv = a.evGold - supplyCost(a.staminaCost, a.cleanCost, inp.biscuitPrice, inp.soapPrice)
                    val rate = netEv / a.cycleMin
                    if (rate <= bestRate) continue
                    val n = minOf(ADV_BATCH, kotlin.math.ceil(s.pool / a.evGold).toInt(), ((horizon - s.t) / a.cycleMin).toInt())
                    if (n <= 0) continue
                    val base = withBatchSupplies(s, a.staminaCost * n, a.cleanCost * n) ?: continue
                    val gain = min(a.evGold * n, s.pool)
                    bestRate = rate
                    next = base.copy(
                        t = s.t + a.cycleMin * n, gold = base.gold + gain, pool = s.pool - gain,
                        stamina = base.stamina - a.staminaCost * n, clean = base.clean - a.cleanCost * n,
                        first = s.first ?: Act(ActKind.ADVENTURE, a.sub, a.name), advs = s.advs + n,
                    )
                }
                if (next != null) { s = next; continue }
                val earnForBaseline = inp.goal != AutoGoal.GOLD && s.gold < floorGold - 1e-9
                val earnForCourse = inp.goal == AutoGoal.ATTR && courses.any { c ->
                    s.t + c.durationMin <= horizon &&
                        tierFactor(s.fatigue, c.durationMin) >= inp.studyMinFactor - 1e-9 &&
                        withSupplies(s, c.staminaCost, c.cleanCost, c.fee) == null
                }
                if ((!earnForBaseline && !earnForCourse) || s.pool <= 0.01) break
                val a = bestTailAdv ?: break
                if (s.t + a.cycleMin > horizon) break
                val n = minOf(ADV_BATCH, kotlin.math.ceil(s.pool / a.evGold).toInt(), ((horizon - s.t) / a.cycleMin).toInt())
                if (n <= 0) break
                val base = withBatchSupplies(s, a.staminaCost * n, a.cleanCost * n) ?: break
                val gain = min(a.evGold * n, s.pool)
                s = base.copy(
                    t = s.t + a.cycleMin * n, gold = base.gold + gain, pool = s.pool - gain,
                    stamina = base.stamina - a.staminaCost * n, clean = base.clean - a.cleanCost * n,
                    first = s.first ?: Act(ActKind.ADVENTURE, a.sub, a.name), advs = s.advs + n,
                )
            }
            return withAdventureTail(s)
        }

        val greedy = greedySeed()
        if (better(greedy, best)) best = greedy

        val deadlineNs = System.nanoTime() + timeBudgetMs * 1_000_000L
        var timeCheckedOffers = 0
        fun timeExpired(): Boolean {
            if (offers - timeCheckedOffers < 1024) return false
            timeCheckedOffers = offers
            return System.nanoTime() >= deadlineNs
        }
        var timeUp = false

        insert(start)
        while (pending.isNotEmpty() && offers < maxOffers && !timeUp) {
            val m = pending.firstKey()
            val q = pending[m]!!
            while (q.isNotEmpty() && offers < maxOffers) {
                if (timeExpired()) { timeUp = true; truncated = true; break }
                val s = q.removeFirst()
                val surplusGold = inp.goal != AutoGoal.GOLD && s.gold >= goldCapGlobal - 1e-9
                var expandedCourse = false
                // —— 学习（仅属性优先展开；已做 0 收益与同档预剪枝）——
                if (inp.goal == AutoGoal.ATTR) for (c in courses) {
                    if (s.t + c.durationMin > horizon) continue
                    val f = tierFactor(s.fatigue, c.durationMin)
                    if (f < inp.studyMinFactor - 1e-9) continue
                    val base = withSupplies(s, c.staminaCost, c.cleanCost, c.fee) ?: continue
                    expandedCourse = true
                    val cRem = if (c.hasCompletionBonus && c.remainingLessons > 0) c.remainingLessons else Int.MAX_VALUE
                    insert(base.copy(
                        t = s.t + c.durationMin, fatigue = s.fatigue + c.durationMin,
                        stamina = base.stamina - c.staminaCost, clean = base.clean - c.cleanCost,
                        attr = s.attr + c.targetGain * f,
                        first = s.first ?: Act(ActKind.STUDY, c.sub, c.name), studies = s.studies + 1,
                        firstUnfinished = if (s.first == null) c.hasCompletionBonus else s.firstUnfinished,
                        firstRemLessons = if (s.first == null) cRem else s.firstRemLessons,
                    ))
                }
                // —— 打工（属性优先且金币已足够覆蓋全天开销且有课可上时，跳过无意义的打工分支）——
                val expandJobs = !(inp.goal == AutoGoal.ATTR && surplusGold && expandedCourse)
                if (expandJobs) for (j in jobs) {
                    if (s.t + j.durationMin > horizon) continue
                    val f = tierFactor(s.fatigue, j.durationMin)
                    val sCost = supplyCost(j.staminaCost, j.cleanCost, inp.biscuitPrice, inp.soapPrice)
                    // 净亏刹车：POINTS 保持原口径；GOLD 与 ATTR 同样拦截折后净亏岗位（绝不贴钱打工）
                    if (j.incomeKnown && j.income * f < sCost - 1e-9) {
                        if (inp.goal == AutoGoal.POINTS || inp.goal == AutoGoal.GOLD || inp.goal == AutoGoal.ATTR) continue
                    }
                    val base = withSupplies(s, j.staminaCost, j.cleanCost, 0) ?: continue
                    insert(base.copy(
                        t = s.t + j.durationMin, fatigue = s.fatigue + j.durationMin,
                        gold = base.gold + j.income * f,
                        stamina = base.stamina - j.staminaCost, clean = base.clean - j.cleanCost,
                        points = s.points + j.points * f,
                        first = s.first ?: Act(ActKind.WORK, j.sub, j.name), works = s.works + 1,
                    ))
                }
                // —— 冒险：日常由 insert() 的 withAdventureTail O(1) 结算，仅在手头现金不足以垫付正事时才在 DP 中途展开 ——
                if (s.pool > 0.01 && s.gold < maxActionCashNeed - 1e-9) {
                    val a = bestTailAdv
                    if (a != null && s.t + a.cycleMin <= horizon) {
                        val poolTrips = kotlin.math.ceil(s.pool / a.evGold).toInt()
                        val timeTrips = ((horizon - s.t) / a.cycleMin).toInt()
                        val n = minOf(ADV_BATCH, poolTrips, timeTrips)
                        if (n > 0) {
                            val totalSt = a.staminaCost * n; val totalCl = a.cleanCost * n
                            val base = withBatchSupplies(s, totalSt, totalCl)
                            if (base != null) {
                                val gain = min(a.evGold * n, s.pool)
                                insert(base.copy(
                                    t = s.t + a.cycleMin * n, gold = base.gold + gain, pool = s.pool - gain,
                                    stamina = base.stamina - totalSt, clean = base.clean - totalCl,
                                    first = s.first ?: Act(ActKind.ADVENTURE, a.sub, a.name), advs = s.advs + n,
                                ))
                            }
                        }
                    }
                }
            }
            if (q.isEmpty()) pending.remove(m)
        }
        if (offers >= maxOffers) truncated = true

        val b = best
        val summary = "学×${b.studies} 工×${b.works} 冒险×${b.advs} 饼干×${b.feeds} 香皂×${b.baths}" +
            "｜预计最终金币 ${b.gold.toInt()} 工分 ${b.points.toInt()} 目标属性 +${(b.attr * 10).toInt() / 10.0}" +
            (if (truncated) "（搜索触顶，近似解）" else "")
        return Plan(b.first, b.studies, b.works, b.advs, b.feeds, b.baths, b.gold, b.points, b.attr, summary)
    }
}

package io.github.juwanhwang.autoqqpet.pet

import org.json.JSONArray
import org.json.JSONObject

/** 排班步骤做什么。PK/访问/踩踩不在序列里：它们一直是 AutoRunner.maybeBypass() 的旁路，与排班无关。 */
enum class StepKind(val cn: String, val ledgerTag: String) {
    WORK("打工", "work"),
    STUDY("学习", "study"),
    STUDY_UNFINISHED("补修未结课", "study"),
    ADVENTURE("冒险", "adventure"),
}

/** 做到什么程度算这一步完成。FOREVER 只允许出现在最后一步（中间的能循环就永远轮不到后面的）。 */
enum class GoalType(val cn: String) { COUNT("次数"), MINUTES("时长"), FOREVER("无限循环") }

/** 例外规则的触发条件。 */
enum class RuleWhen(val cn: String) {
    GOLD_BELOW("金币低于"),
    STUDY_FEE_UNAFFORDABLE("学费不够"),
    STAMINA_BELOW("体力低于"),
    CLEAN_BELOW("清洁低于"),
    STEP_UNAVAILABLE("这一步当前做不了"),
    PAY_TIRED("到达 8h 疲劳线"),
    HEAVY_TIRED("到达 12h 重度疲劳线"),
}

/** 例外规则的处理方式。 */
enum class RuleThen(val cn: String) {
    PAUSE("停下来"),
    ADVENTURE("去冒险"),
    WORK("去打工"),
    STUDY("去学习"),
    CARE("先照顾"),
    SKIP_STEP("跳过这一步"),
}

/** 跑完一整轮之后怎么办。 */
enum class Wrap(val cn: String, val shortCn: String) {
    LOOP("回到第一步继续", "回到第一步"),
    STOP("停下来等明天", "等明天"),
    NEXT_SCHEDULE("切到下一个排班", "切下一套"),
}

/**
 * 一步：做【什么】直到【满足什么】。
 *
 * 打工与学习都是“先选一组、再选具体做哪一条”两级（用户要求：所有岗位/课程平铺在一步里太多，
 * 而第二级必须带课程名与收获，不能只给一个分钟数）：
 *  - [career]：打工的职业 type（0 = 任意职业）；
 *  - [attr]：学习要加的属性（力量/智力/魅力/随机；空串 = 任意）。学园阶段不选：只能往上走、不能回去；
 *  - [sub]：选条目时那一条的编号（subEventType）；0 = 自动，在本组里按本轮实时读数选最划算的一条。
 *  - [dur]：选条目时那一条的时长（分钟）。**钉住的其实是组＋时长，不是那一条本身**（用户 2026-10-27 定）：
 *    学园升级会把整套课程同名换编号、换数值，编号认不到就整步停摆；按组＋时长认，升级后同组同时长的
 *    条目直接接上，组内选哪一条仍按本轮实时读数取最划算的（与最优调度选条目的口径一致）。
 * [groupName] / [itemName] 是选条目时的名字快照：显示用；外加给没有 [dur] 的旧排班做一次性迁移
 * （编号已失效时，按当年选中的名字在当前目录里读出它的时长，见 SchedulePlanner）。
 */
data class Step(
    val id: String,
    val kind: StepKind,
    val career: Long = 0,
    val attr: String = "",
    val sub: Long = 0,
    val groupName: String = "",
    val itemName: String = "",
    val goal: GoalType = GoalType.COUNT,
    val n: Int = 1,
    /** 钉住的时长（分钟）；0 = 没钉时长（自动步，或还没迁移的旧排班）。 */
    val dur: Int = 0,
    /** 临时禁用：关掉的步执行时整步跳过，配置与当日进度都留着，重新打开接着算（免得切换配置要删了重加）。 */
    val enabled: Boolean = true,
    /** v2701 学习钉住的学园阶段（1初级/2中级/3高级/4进修；0 = 自动跟随宠物当前最高学园）。 */
    val schoolStage: Int = 0,
    /** v2701 学习钉住的学园年级（1..16；0 = 跟随目标学园当前年级）。 */
    val schoolGrade: Int = 0,
    /** v2701 学园/年级展示名快照（如 `进修学院 1年级`）；空串时按阶段/年级自动推导。 */
    val schoolLabel: String = "",
    /** v2701 钉住的具体课程事件 ID（如 `advanced-g01-02`）；空串 = 该学院该属性自动择优。 */
    val eventId: String = "",
) {
    val hasPinnedSchool: Boolean get() = kind == StepKind.STUDY && (schoolStage > 0 || schoolGrade > 0)
    val hasPinnedCourse: Boolean get() = kind == StepKind.STUDY && eventId.isNotBlank()
    val isStudyLike: Boolean get() = kind == StepKind.STUDY || kind == StepKind.STUDY_UNFINISHED

    /** 学园与年级的友好展示名（如 `进修学院 1年级`）。 */
    fun schoolDisplayLabel(): String {
        if (schoolLabel.isNotBlank()) return schoolLabel.trim()
        return JobCatalog.V2701Schools.formatStageGrade(schoolStage, schoolGrade)
    }

    /** 界面上的一行，例：`学习 · 进修学院 1年级 · 力量 · 古法机构原理 45分钟 · 3 次`。 */
    fun summary(): String {
        val group = when (kind) {
            StepKind.WORK -> groupName.ifBlank { if (career > 0) "type=$career" else "任意职业" }
            StepKind.STUDY -> {
                val attrText = attr.ifBlank { "任意属性" }
                val schText = if (hasPinnedSchool) schoolDisplayLabel() else ""
                if (schText.isNotEmpty()) "$schText · $attrText" else attrText
            }
            StepKind.STUDY_UNFINISHED -> attr.ifBlank { "全部属性" }
            StepKind.ADVENTURE -> "冒险"
        }
        val what = when {
            kind == StepKind.STUDY_UNFINISHED -> "自动跨学园巡检"
            eventId.isNotBlank() && itemName.isNotBlank() && dur > 0 -> "$itemName ${dur}分钟"
            eventId.isNotBlank() && itemName.isNotBlank() -> itemName
            eventId.isNotBlank() -> eventId
            dur > 0 && itemName.isNotBlank() -> "$itemName ${dur}分钟"
            dur > 0 -> "${dur}分钟"
            hasPinnedSchool -> itemName.ifBlank { "自动（未结课优先）" }
            else -> itemName.ifBlank { if (sub > 0) "#$sub" else "自动（取最划算的一条）" }
        }
        return "${kind.cn} · $group · $what · " + when (goal) {
            GoalType.FOREVER -> "无限循环"
            GoalType.COUNT -> "$n 次"
            GoalType.MINUTES -> "$n 分钟"
        }
    }

    /** 进度后缀（界面卡片显示"还差 3 次"用）；无限循环没有目标值。 */
    fun progressText(count: Int, minutes: Int): String = when (goal) {
        GoalType.FOREVER -> "已 $count 次"
        GoalType.COUNT -> "$count/$n 次"
        GoalType.MINUTES -> "$minutes/$n 分钟"
    }
}

/** 一条例外规则：条件命中就按 [then] 办。规则按顺序匹配，第一条命中生效。 */
data class Rule(
    val id: String,
    val cond: RuleWhen,
    val value: Int = 0,
    val then: RuleThen = RuleThen.SKIP_STEP,
) {
    fun summary(): String = when (cond) {
        RuleWhen.GOLD_BELOW, RuleWhen.STAMINA_BELOW, RuleWhen.CLEAN_BELOW -> "${cond.cn} $value → ${then.cn}"
        else -> "${cond.cn} → ${then.cn}"
    }
}

/**
 * 自定义排班：一条流水线 + 一组例外规则。
 *
 * 心智模型：按顺序做「什么 → 做到什么程度」，做完进下一步；出岔子时按用户定的规则处理，
 * 而不是程序自己猜。照顾（喂食/洗澡）永远优先于排班 —— 不喂就干不动活，所以它不进序列，
 * 只作为规则里的一个可选动作。
 *
 * **没有自己的开关**：启用与否完全由“怎么干活”里的「自定义排班」那一挡决定（`adv_mode=custom`），
 * 免得两个开关指向同一件事、状态不同步。
 *
 * 持久化在 `autoqqpet_settings` 的 [PREF_KEY] 键里（整份 JSON），并随设置一起镜像进模块主存，
 * 所以 QQ 被重装也不会把排班丢掉。
 */
data class Schedule(
    val wrap: Wrap = Wrap.LOOP,
    val steps: List<Step> = emptyList(),
    val rules: List<Rule> = emptyList(),
    /** [wrap] 为 [Wrap.NEXT_SCHEDULE] 时，本轮完成后自动切入的目标排班 ID。 */
    val nextScheduleId: String = "",
) {
    /** 排班里有可执行的步骤吗（没步骤、或步骤全被禁用时，即使选了“自定义”也要回退自动择优）。 */
    val usable: Boolean get() = steps.any { it.enabled }

    /** 一行摘要（设置页入口用）。 */
    fun summary(): String = when {
        steps.isEmpty() -> "还没有步骤"
        else -> steps.size.toString() + " 步 · " + steps.joinToString(" → ") { it.summary() }
    }

    /**
     * 收输入：把不该有的东西挡在执行之外（界面已经限制了，这里再校验一次，不信任输入）。
     * - 非最后一步的"无限循环"降级成"1 次"；
     * - 步数**不设上限**（2026-10-15 用户要求去掉 12 步上限）；规则上限 [MAX_RULES]；
     * - 步骤 id 去重（id 撞号会让界面列表的 key 冲突而崩，长排班里复制/添加更容易撞）；
     * - 次数/分钟越界的钳回范围；空 label 保留（"自动"就是这个意思）。
     */
    fun sanitized(): Schedule {
        if (steps.isEmpty()) return copy(rules = rules.take(MAX_RULES))
        val seen = HashSet<String>()
        val fixed = steps.mapIndexed { i, s0 ->
            var id = s0.id.ifBlank { "s$i" }
            if (!seen.add(id)) { var k = 2; while (!seen.add("$id-$k")) k++; id = "$id-$k" }
            val s = if (id == s0.id) s0 else s0.copy(id = id)
            val forever = s.goal == GoalType.FOREVER && i == steps.size - 1
            when {
                forever -> s.copy(goal = GoalType.FOREVER, n = 0)
                s.goal == GoalType.COUNT -> s.copy(n = s.n.coerceIn(1, 99))
                s.goal == GoalType.MINUTES -> s.copy(n = s.n.coerceIn(5, 1440))
                else -> s.copy(goal = GoalType.COUNT, n = 1)
            }
        }
        return copy(steps = fixed, rules = rules.take(MAX_RULES))
    }

    /**
     * 克隆排班并为所有步骤/规则分配全新唯一 ID：
     * 套用或切换预设模板时避免与静态 `t1/t2/t3` 或当前排班撞号，防止新模板步骤继承当天旧进度。
     */
    fun cloneWithFreshIds(taken: Set<String> = emptySet()): Schedule {
        val usedSteps = HashSet<String>(taken.size + steps.size * 2)
        usedSteps.addAll(taken)
        steps.forEach { usedSteps.add(it.id) }
        val freshSteps = steps.map { st ->
            val id = freshStepId(usedSteps)
            usedSteps.add(id)
            st.copy(id = id)
        }
        val usedRules = HashSet<String>(rules.size * 2)
        rules.forEach { usedRules.add(it.id) }
        val freshRules = rules.map { r ->
            val id = "r" + freshStepId(usedRules).removePrefix("s")
            usedRules.add(id)
            r.copy(id = id)
        }
        return copy(steps = freshSteps, rules = freshRules)
    }

    companion object {
        private val idSeq = java.util.concurrent.atomic.AtomicLong(0L)

        /** 生成不与 [taken] 冲突的新步骤 ID（不含台账/进度分隔符 `|@;:`，同毫秒连续调用也互不撞号）。 */
        fun freshStepId(taken: Set<String> = emptySet()): String {
            var candidate: String
            do {
                val seq = idSeq.incrementAndGet()
                val base = (System.currentTimeMillis() % 1_000_000L) * 100L + (seq % 100L)
                candidate = "s" + base.toString(36)
            } while (candidate in taken)
            return candidate
        }

        const val PREF_KEY = "schedule_json"
        const val SCHEMA_V = 1
        /** 规则上限：规则是“从上往下第一条命中生效”，6 种条件 × 少量阈值已足够；8 条之后几乎不可能被匹配到，留着上限防误操作。 */
        const val MAX_RULES = 8

        /** 关掉排班 = 完全走现有自动模式（默认值，老用户升级零变化）。 */
        val OFF = Schedule()

        /** 解析：格式不对、版本不认识、字段缺失一律退回 [OFF]，绝不崩也绝不瞎跑。 */
        fun parse(text: String?): Schedule {
            if (text.isNullOrBlank()) return OFF
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return OFF
            if (o.optInt("v", -1) > SCHEMA_V) return OFF      // 新版写的排班，旧程序不猜
            val steps = arrayListOf<Step>()
            o.optJSONArray("steps").orEmpty().let { arr ->
                for (i in 0 until arr.length()) {
                    val st = arr.optJSONObject(i) ?: continue
                    val kind = st.optString("kind").toEnumOrNull<StepKind>() ?: continue
                    val goal = st.optString("goal").toEnumOrNull<GoalType>() ?: GoalType.COUNT
                    steps += Step(
                        id = st.optString("id").ifBlank { "s$i" },
                        kind = kind,
                        career = st.optLong("career", 0L),
                        attr = st.optString("attr", ""),
                        sub = st.optLong("sub", 0L),
                        groupName = st.optString("group", ""),
                        itemName = st.optString("item", ""),
                        goal = goal,
                        n = st.optInt("n", 1),
                        dur = st.optInt("dur", 0).coerceIn(0, 1440),
                        enabled = st.optBoolean("enabled", true),
                        schoolStage = st.optInt("school_stage", 0).coerceIn(0, 8),
                        schoolGrade = st.optInt("school_grade", 0).coerceIn(0, 32),
                        schoolLabel = st.optString("school_label", "").trim(),
                        eventId = st.optString("event_id", "").trim(),
                    )
                }
            }
            val rules = arrayListOf<Rule>()
            o.optJSONArray("rules").orEmpty().let { arr ->
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    val cond = r.optString("cond").toEnumOrNull<RuleWhen>() ?: continue
                    val then = r.optString("then").toEnumOrNull<RuleThen>() ?: RuleThen.SKIP_STEP
                    rules += Rule(id = r.optString("id").ifBlank { "r$i" }, cond = cond, value = r.optInt("value", 0), then = then)
                }
            }
            return Schedule(
                wrap = o.optString("wrap").toEnumOrNull<Wrap>() ?: Wrap.LOOP,
                steps = steps, rules = rules,
                nextScheduleId = o.optString("next_id", "").trim(),
            ).sanitized()
        }

        fun encode(s: Schedule): String {
            val o = toJsonObject(s)
            o.put("v", SCHEMA_V)
            return o.toString()
        }

        internal fun toJsonObject(s: Schedule): JSONObject {
            val o = JSONObject()
            o.put("wrap", s.wrap.name.lowercase())
            if (s.nextScheduleId.isNotBlank()) o.put("next_id", s.nextScheduleId.trim())
            o.put("steps", JSONArray().apply {
                s.steps.forEach {
                    put(
                        JSONObject().put("id", it.id).put("kind", it.kind.name)
                            .put("career", it.career).put("attr", it.attr).put("sub", it.sub)
                            .put("group", it.groupName).put("item", it.itemName)
                            .put("goal", it.goal.name).put("n", it.n).put("dur", it.dur)
                            .put("enabled", it.enabled)
                            .apply {
                                if (it.schoolStage > 0) put("school_stage", it.schoolStage)
                                if (it.schoolGrade > 0) put("school_grade", it.schoolGrade)
                                if (it.schoolLabel.isNotBlank()) put("school_label", it.schoolLabel.trim())
                                if (it.eventId.isNotBlank()) put("event_id", it.eventId.trim())
                            },
                    )
                }
            })
            o.put("rules", JSONArray().apply {
                s.rules.forEach {
                    put(JSONObject().put("id", it.id).put("cond", it.cond.name)
                        .put("value", it.value).put("then", it.then.name))
                }
            })
            return o
        }

        internal fun parseFromObject(o: JSONObject): Schedule {
            val steps = arrayListOf<Step>()
            o.optJSONArray("steps").orEmpty().let { arr ->
                for (i in 0 until arr.length()) {
                    val st = arr.optJSONObject(i) ?: continue
                    val kind = st.optString("kind").toEnumOrNull<StepKind>() ?: continue
                    val goal = st.optString("goal").toEnumOrNull<GoalType>() ?: GoalType.COUNT
                    steps += Step(
                        id = st.optString("id").ifBlank { "s$i" },
                        kind = kind,
                        career = st.optLong("career", 0L),
                        attr = st.optString("attr", ""),
                        sub = st.optLong("sub", 0L),
                        groupName = st.optString("group", ""),
                        itemName = st.optString("item", ""),
                        goal = goal,
                        n = st.optInt("n", 1),
                        dur = st.optInt("dur", 0).coerceIn(0, 1440),
                        enabled = st.optBoolean("enabled", true),
                        schoolStage = st.optInt("school_stage", 0).coerceIn(0, 8),
                        schoolGrade = st.optInt("school_grade", 0).coerceIn(0, 32),
                        schoolLabel = st.optString("school_label", "").trim(),
                        eventId = st.optString("event_id", "").trim(),
                    )
                }
            }
            val rules = arrayListOf<Rule>()
            o.optJSONArray("rules").orEmpty().let { arr ->
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    val cond = r.optString("cond").toEnumOrNull<RuleWhen>() ?: continue
                    val then = r.optString("then").toEnumOrNull<RuleThen>() ?: RuleThen.SKIP_STEP
                    rules += Rule(id = r.optString("id").ifBlank { "r$i" }, cond = cond, value = r.optInt("value", 0), then = then)
                }
            }
            return Schedule(
                wrap = o.optString("wrap").toEnumOrNull<Wrap>() ?: Wrap.LOOP,
                steps = steps,
                rules = rules,
                nextScheduleId = o.optString("next_id", "").trim(),
            ).sanitized()
        }

        /** 界面"添加一步"的默认值：加在末尾，所以允许无限循环。 */
        fun newStep(kind: StepKind = StepKind.WORK) =
            Step(id = "s" + System.currentTimeMillis() % 100000, kind = kind, goal = GoalType.COUNT, n = 3)

        /** 预设模板条目（名称 + 一句话说明 + 排班模型）。 */
        data class TemplateSpec(val name: String, val desc: String, val schedule: Schedule)

        /** 主页「最优排班」可选的 5 套低风控方案。 */
        data class PresetOption(val key: String, val label: String, val shortDesc: String)

        const val PRESET_GOLD_SAFE = "gold_safe"
        const val PRESET_POINTS_SAFE = "points_safe"
        const val PRESET_ATTR_FAST = "attr_fast"
        const val PRESET_ATTR_SELF = "attr_self"
        const val PRESET_WORK_4H = "work_4h"

        val PRESET_OPTIONS: List<PresetOption> = listOf(
            PresetOption(PRESET_GOLD_SAFE, "金币优先·最优排班", "前8小时自动跑最高效打工，疲劳后切45分钟（不跨0点）"),
            PresetOption(PRESET_POINTS_SAFE, "工分优先·最优排班", "前8小时自动跑工分最高档，疲劳后切45分钟（不跨0点）"),
            PresetOption(PRESET_ATTR_FAST, "属性优先·速冲版", "前8小时自动选最优课，疲劳后切45分钟打工（不跨0点）"),
            PresetOption(PRESET_ATTR_SELF, "属性优先·自给版", "45分工×4 + 学习5小时，疲劳后切45分钟打工（不跨0点）"),
            PresetOption(PRESET_WORK_4H, "极简低频·4小时档", "全天 4小时慢工，离0点不足4小时自动降档不跨天"),
        )

        fun isAttrPreset(key: String): Boolean = key == PRESET_ATTR_FAST || key == PRESET_ATTR_SELF

        /**
         * 最优排班的步进度换算：前置步（非 FOREVER）只服务于前 8 小时（480 分钟）满档窗口；
         * 当日总学工疲劳已满 480 分钟时（例如上午先跑了其他模式/方案，中午切进最优排班），
         * 视同前置步已达标，直接平滑衔接到末尾 4 小时慢工，避免顶着疲劳再重跑一轮前 8 小时。
         */
        fun presetProgress(step: Step, raw: Pair<Int, Int>, totalFatigueMin: Int, fatigueCapMin: Int = 480): Pair<Int, Int> {
            if (step.goal == GoalType.FOREVER || totalFatigueMin < fatigueCapMin) return raw
            return maxOf(raw.first, step.n) to maxOf(raw.second, step.n)
        }

        /**
         * 为「工分优先·低风控」解析生效的职业方向：指定职业在当前目录不可用（如换号/未解锁）时，
         * 自动回退为 0（全职业横比），避免排班两步全部报 NO_SUCH_SUB 停摆。
         */
        fun resolvePresetCareer(key: String, preferredCareer: Long, doableCareers: Set<Long>): Long {
            if (key != PRESET_POINTS_SAFE || preferredCareer <= 0L) return 0L
            return if (doableCareers.isEmpty() || preferredCareer in doableCareers) preferredCareer else 0L
        }

        /**
         * 根据主页「最优排班」所选方案 + 目标属性（力量/智力/魅力/均衡）+ 可选职业方向，
         * 动态生成对应的排班流水线。
         * 注意：
         *  1. 疲劳后承接 4 小时打工的方案故意不写 PAY_TIRED 规则，避免 8 小时后把 4 小时慢工拦住；
         *  2. 学习步不写死 90/30 分钟（高阶学院课程是 45/135 分钟，写死时长会导致升学后匹配不到课、直接跳过进入 4h 打工），
         *     统一用 `dur = 0`（同属性组内自动挑单位收益最高的课）+ `GoalType.MINUTES` 吃满 8 小时窗口。
         */
        fun presetSchedule(key: String, studyAttr: String = "", workCareer: Long = 0L): Schedule = when (key) {
            PRESET_POINTS_SAFE -> Schedule(
                wrap = Wrap.STOP,
                steps = listOf(
                    Step("p1", StepKind.WORK, career = workCareer, dur = 0, goal = GoalType.MINUTES, n = 480),
                    Step("p2", StepKind.WORK, career = workCareer, dur = 45, goal = GoalType.FOREVER, n = 0),
                ),
            )
            PRESET_ATTR_FAST -> Schedule(
                wrap = Wrap.STOP,
                steps = listOf(
                    Step("a1", StepKind.STUDY, attr = studyAttr, dur = 0, goal = GoalType.MINUTES, n = 480),
                    Step("a2", StepKind.WORK, dur = 45, goal = GoalType.FOREVER, n = 0),
                ),
                rules = listOf(
                    Rule("r1", RuleWhen.STUDY_FEE_UNAFFORDABLE, then = RuleThen.WORK),
                    Rule("r2", RuleWhen.GOLD_BELOW, value = 1000, then = RuleThen.WORK),
                ),
            )
            PRESET_ATTR_SELF -> Schedule(
                wrap = Wrap.STOP,
                steps = listOf(
                    Step("s1", StepKind.WORK, dur = 45, goal = GoalType.COUNT, n = 4),
                    Step("s2", StepKind.STUDY, attr = studyAttr, dur = 0, goal = GoalType.MINUTES, n = 300),
                    Step("s3", StepKind.WORK, dur = 45, goal = GoalType.FOREVER, n = 0),
                ),
                rules = listOf(
                    Rule("r1", RuleWhen.STUDY_FEE_UNAFFORDABLE, then = RuleThen.WORK),
                ),
            )
            PRESET_WORK_4H -> Schedule(
                wrap = Wrap.STOP,
                steps = listOf(
                    Step("u1", StepKind.WORK, dur = 240, goal = GoalType.FOREVER, n = 0),
                ),
            )
            else -> Schedule(
                wrap = Wrap.STOP,
                steps = listOf(
                    Step("g1", StepKind.WORK, dur = 0, goal = GoalType.MINUTES, n = 480),
                    Step("g2", StepKind.WORK, dur = 45, goal = GoalType.FOREVER, n = 0),
                ),
            )
        }

        /**
         * 预设模板（空态与"套用预设模板"共用）。
         * 顺序：5 套低风控新模板放前面，原有 3 套通用模板保留在后面；
         * 每步只钉时长（dur）、不写死职业/课程编号，自动适配所有账号等级与职业。
         */
        fun templateSpecs(): List<TemplateSpec> =
            PRESET_OPTIONS.map { opt -> TemplateSpec(opt.label, opt.shortDesc, presetSchedule(opt.key)) } + listOf(
                TemplateSpec(
                    name = "学满 12 小时后补修未结课",
                    desc = "先学满 12 小时主课，再自动跨学园巡检补修全部未结课课程拿结课奖励",
                    schedule = Schedule(
                        wrap = Wrap.STOP,
                        steps = listOf(
                            Step("t1", StepKind.STUDY, goal = GoalType.MINUTES, n = 720),
                            Step("t2", StepKind.STUDY_UNFINISHED, goal = GoalType.FOREVER, n = 0),
                        ),
                    ),
                ),
                TemplateSpec(
                    name = "打工为主",
                    desc = "原有通用模板：6 次自动打工 + 2 次自动学习循环",
                    schedule = Schedule(
                        wrap = Wrap.LOOP,
                        steps = listOf(
                            Step("t1", StepKind.WORK, goal = GoalType.COUNT, n = 6),
                            Step("t2", StepKind.STUDY, goal = GoalType.COUNT, n = 2),
                        ),
                    ),
                ),
                TemplateSpec(
                    name = "学习为主",
                    desc = "原有通用模板：6 次自动学习 + 2 次自动打工循环",
                    schedule = Schedule(
                        wrap = Wrap.LOOP,
                        steps = listOf(
                            Step("t1", StepKind.STUDY, goal = GoalType.COUNT, n = 6),
                            Step("t2", StepKind.WORK, goal = GoalType.COUNT, n = 2),
                        ),
                    ),
                ),
                TemplateSpec(
                    name = "学工与冒险轮换",
                    desc = "原有通用模板：90 分钟学习 + 60 分钟打工 + 5 次冒险循环",
                    schedule = Schedule(
                        wrap = Wrap.LOOP,
                        steps = listOf(
                            Step("t1", StepKind.STUDY, goal = GoalType.MINUTES, n = 90),
                            Step("t2", StepKind.WORK, goal = GoalType.MINUTES, n = 60),
                            Step("t3", StepKind.ADVENTURE, goal = GoalType.COUNT, n = 5),
                        ),
                    ),
                ),
            )

        /** 兼容旧调用方（如截图单测）。 */
        fun templates(): List<Pair<String, Schedule>> = templateSpecs().map { it.name to it.schedule }

        private inline fun <reified T : Enum<T>> String.toEnumOrNull(): T? = runCatching {
            enumValueOf<T>(trim().uppercase())
        }.getOrNull()

        private fun JSONArray?.orEmpty(): JSONArray = this ?: JSONArray()
    }
}

/** 一套命名的自定义排班（多套排班方案库中的一项）。 */
data class NamedSchedule(
    val id: String,
    val name: String,
    val schedule: Schedule = Schedule(),
)

/**
 * 多套排班方案库：
 *  - 兼容存放在原有的 `schedule_json` 键中（顶层仍镜像 `startPlan` 的 `wrap/steps/rules` 字段，老版本零破坏）；
 *  - 支持最多 [MAX_PLANS] 套命名排班、指定每日起始排班 [startId]，以及跑完一套自动串联切入下一套（[Wrap.NEXT_SCHEDULE]）。
 */
data class ScheduleLibrary(
    val startId: String,
    val plans: List<NamedSchedule>,
) {
    val startPlan: NamedSchedule
        get() = plans.firstOrNull { it.id == startId } ?: plans.first()

    fun planById(id: String): NamedSchedule? =
        id.trim().takeIf { it.isNotEmpty() }?.let { clean -> plans.firstOrNull { it.id == clean } }

    /** 解析当日当前应运行的排班：优先用当日串联切入的 [runtimePlanId]，不存在或为空则用每日起始排班。 */
    fun resolveActivePlan(runtimePlanId: String): NamedSchedule =
        planById(runtimePlanId) ?: startPlan

    fun sanitized(): ScheduleLibrary {
        if (plans.isEmpty()) {
            return ScheduleLibrary(DEFAULT_ID, listOf(NamedSchedule(DEFAULT_ID, DEFAULT_NAME, Schedule.OFF)))
        }
        val seenIds = HashSet<String>()
        val normalized = plans.take(MAX_PLANS).mapIndexed { idx, p ->
            var id = p.id.trim().ifBlank { "p${idx + 1}" }
            if (!seenIds.add(id)) {
                var k = 2
                while (!seenIds.add("$id-$k")) k++
                id = "$id-$k"
            }
            val name = p.name.trim().ifBlank { "排班 ${idx + 1}" }.take(24)
            NamedSchedule(id = id, name = name, schedule = p.schedule.sanitized())
        }
        val validIds = normalized.map { it.id }.toSet()
        val fixedPlans = normalized.map { p ->
            val nextId = p.schedule.nextScheduleId.trim()
            if (nextId.isNotEmpty() && (nextId == p.id || nextId !in validIds)) {
                p.copy(schedule = p.schedule.copy(nextScheduleId = ""))
            } else p
        }
        val resolvedStart = startId.takeIf { it in validIds } ?: fixedPlans.first().id
        return ScheduleLibrary(resolvedStart, fixedPlans)
    }

    fun updatePlan(id: String, transform: (NamedSchedule) -> NamedSchedule): ScheduleLibrary =
        copy(plans = plans.map { if (it.id == id) transform(it) else it }).sanitized()

    fun addPlan(name: String, schedule: Schedule = Schedule()): Pair<ScheduleLibrary, NamedSchedule> {
        val used = plans.map { it.id }.toSet()
        var idx = plans.size + 1
        while ("p$idx" in used) idx++
        val id = "p$idx"
        val cleanName = name.trim().ifBlank { "排班 $idx" }.take(24)
        val created = NamedSchedule(id, cleanName, schedule.cloneWithFreshIds())
        val lib = copy(plans = plans + created).sanitized()
        return lib to (lib.planById(id) ?: lib.startPlan)
    }

    fun deletePlan(id: String): ScheduleLibrary {
        if (plans.size <= 1) return this
        val remain = plans.filterNot { it.id == id }
        val nextStart = if (startId == id) remain.first().id else startId
        return ScheduleLibrary(nextStart, remain).sanitized()
    }

    companion object {
        const val DEFAULT_ID = "p1"
        const val DEFAULT_NAME = "默认排班"
        const val MAX_PLANS = 10
        const val MAX_CHAIN_HOPS_PER_DAY = 32

        fun single(schedule: Schedule = Schedule.OFF, name: String = DEFAULT_NAME): ScheduleLibrary =
            ScheduleLibrary(DEFAULT_ID, listOf(NamedSchedule(DEFAULT_ID, name, schedule.sanitized())))

        fun parse(text: String?): ScheduleLibrary {
            if (text.isNullOrBlank()) return single()
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return single()
            if (o.optInt("v", -1) > Schedule.SCHEMA_V) return single()
            val plansArr = o.optJSONArray("plans")
            if (plansArr != null && plansArr.length() > 0) {
                val list = ArrayList<NamedSchedule>(plansArr.length())
                for (i in 0 until plansArr.length()) {
                    val po = plansArr.optJSONObject(i) ?: continue
                    val id = po.optString("id", "").trim().ifBlank { "p${i + 1}" }
                    val name = po.optString("name", "").trim().ifBlank { "排班 ${i + 1}" }
                    val sch = Schedule.parseFromObject(po)
                    list += NamedSchedule(id, name, sch)
                }
                if (list.isNotEmpty()) {
                    val startId = o.optString("start_id", "").trim()
                    return ScheduleLibrary(startId, list).sanitized()
                }
            }
            return single(Schedule.parse(text))
        }

        fun encode(library: ScheduleLibrary): String {
            val clean = library.sanitized()
            val start = clean.startPlan
            val o = Schedule.toJsonObject(start.schedule)
            o.put("v", Schedule.SCHEMA_V)
            o.put("start_id", clean.startId)
            o.put("plans", JSONArray().apply {
                clean.plans.forEach { p ->
                    val po = Schedule.toJsonObject(p.schedule)
                    po.put("id", p.id)
                    po.put("name", p.name)
                    put(po)
                }
            })
            return o.toString()
        }

        /** 校验是否为合法单排班或排班库 JSON（用于 `CoreCommands.handleSchedule`）。 */
        fun parseValidOrNull(json: String): ScheduleLibrary? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            if (o.optInt("v", -1) > Schedule.SCHEMA_V) return null
            val plansArr = o.optJSONArray("plans")
            if (plansArr != null && plansArr.length() > 0) {
                val parsed = parse(json)
                for (i in 0 until plansArr.length()) {
                    val po = plansArr.optJSONObject(i) ?: continue
                    val rawSteps = po.optJSONArray("steps")
                    val p = parsed.plans.getOrNull(i)
                    if (rawSteps != null && rawSteps.length() > 0 && (p == null || p.schedule.steps.isEmpty())) {
                        return null
                    }
                }
                return parsed
            }
            val stepsArr = o.optJSONArray("steps") ?: return null
            val single = Schedule.parse(json)
            if (stepsArr.length() > 0 && single.steps.isEmpty()) return null
            return single(single)
        }
    }
}

package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.pet.CareerInfo
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.SceneEconomics
import io.github.juwanhwang.autoqqpet.pet.SceneOption
import org.json.JSONArray
import org.json.JSONObject

/**
 * 学工目录读取（决策与中途复查共用一份读法）。
 *
 * 读失败 ≠ 没课（真机 2026-10-14 06:46：课程读失败被当空目录，“学习优先”凭空去打了工）：
 * 某一类读失败时沿用上一份可用目录并写明。成功但为空才照实下结论。
 *
 * 岗位（R3，真机 2026-10-15：13 次“岗位本轮读失败…沿用上一份 0 档”，打工池饿死）：
 *  - **按职业分别处理**：哪个职业读成功就用哪个的新读数；读失败的职业单独回落到它自己的上一份；部分成功照样合并；
 *  - **回落顺序**：本进程上一份 → 持久化缓存 [JobCache]（QQ 侧落盘，模块 App 的 `work_catalog` 也会灌进来）；
 *    旧版“沿用上一份”取的是进程内 lastJobs，QQ 一重启就是空的；
 *  - 读成功但一条都没有 → 用 f100=3 再试一次（见 StoryApi.jobs 的请求体核对说明）。
 *
 * 复用（2026-10-15）：**静态结构**（学院阶段、已解锁职业、各职业的岗位名/subEvent/时长/消耗）按“游戏日”（每天 5:00 刷新）缓存；
 * **动态读数**（canDo、工分/属性这些会随疲劳被服务器下调的数、学费够不够）不能缓存——
 * 已确认的事实：目录工分是服务器按当日疲劳下调后的读数（DEV-NOTES 10-10/10-11，疲劳判定就靠它），canDo 随体力/清洁/金币变。
 * 所以每轮只读：课程 1 包（学费/属性/可做）+ **只读一个职业**的岗位（钉住的职业，否则缓存里最划算的那个）；
 * 阶段与职业列表当天复用；其余职业的缓存结构只给界面列表用、**不进决策**（决策只用现读的动态数）。每天第一次、阶段变化、职业解锁变化、开工被拒（[invalidate]）时全量重读。
 * 旧版每次决策：阶段 1 + 课程 1 + 职业 1 + 岗位 ≤4 = **≤7 包**；现在常态 **2 包**（课程 + 1 个职业）。
 */
class CatalogReader(
    private val service: QQPetService?,
    private val daily: DailyStore?,
    private val config: RunnerConfig,
    private val log: (String) -> Unit,
    private val cache: JobCache = JobCache.NONE,
    /** 测试注入：按职业读岗位。默认走 service。 */
    private val fetchJobs: (Long, Long) -> List<SceneOption> = { type, ver -> service!!.story.jobs(type, version = ver) },
    private val fetchCareers: () -> List<CareerInfo> = { service!!.story.careers() },
    private val fetchStage: () -> Long = { service!!.story.schoolStage() },
    private val fetchCourses: (Long) -> List<SceneOption> = { service!!.story.courses(it) },
    /** 岗位学习读数：种子/首个真实样本即可用（minSamples=1）——岗位工资近乎固定，攒到 2 个才定价会让新账空窗期里金币优先无工可打。 */
    private val learnedGold: (String) -> Double? = { k -> daily?.learnedGold(k, 1) },
    private val currentOwner: () -> String = { service?.session?.careerOwner() ?: "local" },
) {
    data class Catalog(
        val courses: List<CourseInfo>, val rawCourses: List<SceneOption>,
        val jobs: List<JobInfo>, val rawJobs: List<SceneOption>,
        val stage: Long = 0,
        /** 本轮各职业的来源：fresh / memory / cache / gated / missing（诊断与单测用）。 */
        val jobSources: Map<Long, String> = emptyMap(),
        /** 本次 read 实际发出的读请求数（诊断/回报用）。 */
        val packets: Int = 0,
        /** 本次是否全量刷新了静态结构。 */
        val fullRefresh: Boolean = false,
    )

    /**
     * 岗位目录持久缓存（按职业存原始条目）。QQ 侧实现落在 `autoqqpet_catalog` prefs；单测用内存实现。
     * 格式：`{"at":ms,"careers":{"<type>":{"name":"…","jobs":[{n,s,c,cost,d,r,u,x,desc}]}}}`。
     */
    interface JobCache {
        fun load(): String
        fun save(json: String)

        /** 旧缓存缺少归属时不能推断它属于当前登录账号。 */
        fun loadFor(owner: String): String {
            if (owner.isBlank()) return ""
            val json = runCatching { load() }.getOrDefault("")
            return json.takeIf { runCatching { JSONObject(it).optString("owner") }.getOrNull() == owner }.orEmpty()
        }

        companion object {
            val NONE = object : JobCache { override fun load() = ""; override fun save(json: String) = Unit }

            fun encode(map: Map<Long, Pair<String, List<SceneOption>>>, at: Long): String {
                val careers = JSONObject()
                map.forEach { (type, v) ->
                    val arr = JSONArray()
                    v.second.forEach { o ->
                        arr.put(JSONObject().put("n", o.name).put("s", o.subEventType).put("c", o.canDo).put("cost", o.cost)
                            .put("d", o.duration).put("r", o.reward).put("u", o.unavailableReason).put("x", o.extra).put("desc", o.description)
                            .put("w", o.wageRange))
                    }
                    careers.put(type.toString(), JSONObject().put("name", v.first).put("jobs", arr))
                }
                return JSONObject().put("at", at).put("careers", careers).toString()
            }

            fun decode(json: String): Map<Long, Pair<String, List<SceneOption>>> {
                if (json.isBlank()) return emptyMap()
                val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
                val careers = root.optJSONObject("careers") ?: return emptyMap()
                val out = LinkedHashMap<Long, Pair<String, List<SceneOption>>>()
                careers.keys().forEach { k ->
                    val type = k.toLongOrNull() ?: return@forEach
                    val o = careers.optJSONObject(k) ?: return@forEach
                    val arr = o.optJSONArray("jobs") ?: return@forEach
                    val jobs = (0 until arr.length()).mapNotNull { i ->
                        val j = arr.optJSONObject(i) ?: return@mapNotNull null
                        val sub = j.optLong("s", 0L).takeIf { it > 0 } ?: return@mapNotNull null
                        SceneOption(j.optString("n"), sub, j.optBoolean("c", true), j.optString("cost"), j.optString("d"),
                            j.optString("r"), j.optString("u"), j.optString("x"), j.optString("desc"), j.optString("w"))
                    }
                    if (jobs.isNotEmpty()) out[type] = o.optString("name") to jobs
                }
                return out
            }

            /**
             * 模块 App 那份 `work_catalog`（joblist 全量读回传的 Tier 串）→ 缓存条目。
             * 只有名字、subEvent、时长、工分、体力/清洁消耗，足够开工（startWork 只要名字+subEvent）与比价。
             */
            fun fromTiers(tiers: List<JobCatalog.Tier>): Map<Long, Pair<String, List<SceneOption>>> =
                tiers.filter { it.careerType > 0 && it.subEventType > 0 }.groupBy { it.careerType }.mapValues { (_, list) ->
                    list.first().careerName to list.map { t ->
                        SceneOption(t.jobName, t.subEventType, t.canDo, cost = "体力${t.stamina} 清洁${t.clean}",
                            duration = t.duration.ifBlank { "${t.minutes}分钟" }, extra = "+${t.points}点")
                    }
                }
        }
    }

    companion object {
        /** 调试（`failread what=courses|careers|stage|jobs|none`）：让某类读取必失败，验证沿用分支。 */
        @Volatile
        var failRead: String = ""

        /** 进程内上一份（跨 runner 重建保留：改设置会重建 runner，不该把“上一份”一起丢掉）。 */
        private class Memory(val owner: String) {
            val jobs = HashMap<Long, List<SceneOption>>()
            var careers: List<CareerInfo> = emptyList()
        }

        private var activeMemory: Memory? = null

        @Synchronized
        private fun memoryFor(owner: String): Memory =
            activeMemory?.takeIf { owner.isNotBlank() && it.owner == owner }
                ?: Memory(owner).also { activeMemory = it }

        @Synchronized
        fun resetMemoryForTest() { activeMemory = null; coldReason = "启动" }

        /** 游戏日：每天 5:00（设备本地时区）刷新。 */
        fun gameDay(ms: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Long =
            java.time.Instant.ofEpochMilli(ms).atZone(zone).minusHours(5).toLocalDate().toEpochDay()

        /** 非空 = 下一次 read 必须全量重读结构（原因写日志）。跨 runner 重建保留。 */
        @Volatile private var coldReason: String = "启动"

        /** 让缓存立即失效（开工被拒、职业升级、阶段变化…）。 */
        fun invalidate(reason: String) { coldReason = reason }

        @Volatile private var lastRejectCode = 0
        @Volatile private var lastRejectAtMs = 0L

        /** 开工被拒的同码全量刷新间隔：同一个拒绝码 10 分钟内只让目录全量重读一次。 */
        private const val REJECT_FULL_MS = 10 * 60_000L

        /**
         * 开工被拒专用失效：同一拒绝码短时间内反复出现时只失效第一次，返回这次是否真的标了失效。
         * 2026-10-23 真机：135052 连拒约 76 分钟，每次被拒都全量重读目录，白白多发一串包。
         */
        fun invalidateForReject(code: Int, nowMs: Long): Boolean {
            if (code == lastRejectCode && nowMs - lastRejectAtMs < REJECT_FULL_MS) return false
            lastRejectCode = code; lastRejectAtMs = nowMs
            invalidate("开工被拒 code=$code")
            return true
        }
    }

    /** 时钟（单测注入）。 */
    var clock: () -> Long = System::currentTimeMillis
    private var packets = 0
    private fun <T> counted(what: String, block: () -> T): PetResult<T> { packets++; return guarded(what, block) }

    private var lastOwner = ""
    private var lastStage = 0L
    private var lastCourses: List<CourseInfo> = emptyList()
    private var lastRawCourses: List<SceneOption> = emptyList()

    private fun <T> guarded(what: String, block: () -> T): PetResult<T> =
        if (failRead == what) PetResult.Transport("调试注入：$what 读取失败") else PetResult.read(block)

    /**
     * @param extraFocusCareers 必须进决策的职业（排班步骤点名的职业）：不受 [RunnerConfig.workCareerType]
     * 打工方向收窄、且每轮现读。排班是用户指令——最优调度的选职业逻辑（钉子＋单焦点）若把步骤的职业
     * 挡在快照外，排班每轮都在空名单里找岗位、判 NO_SUCH_SUB 全表停摆（2026-10-30 群友实报）。
     */
    @Synchronized
    fun read(extraFocusCareers: Set<Long> = emptySet()): Catalog {
        packets = 0
        val owner = currentOwner()
        if (owner.isBlank() || lastOwner != owner) {
            lastOwner = owner
            lastStage = 0L
            lastCourses = emptyList()
            lastRawCourses = emptyList()
        }
        val rawCache = cache.loadFor(owner)
        val meta = Meta.decode(rawCache)
        val today = gameDay(clock())
        // 进程重启时若磁盘缓存已是当日完整结构，不再重复发起 9 包全量刷新，减少冷启动发包突刺
        if (coldReason == "启动" && meta.day == today && meta.stage > 0 &&
            meta.careers.isNotEmpty() && JobCache.decode(rawCache).isNotEmpty()
        ) {
            coldReason = ""
        }
        val full = coldReason.isNotEmpty() || meta.day != today
        val why = when { coldReason.isNotEmpty() -> coldReason; meta.day != today -> "新的一天（5:00 刷新）"; else -> "" }
        if (full) {
            counted("stage") { fetchStage() }.getOrNull()?.let { st ->
                if (meta.stage >= 0 && st != meta.stage) log("🎓 学院阶段变化 ${meta.stage}→$st，目录全量重读")
                lastStage = st
            }
        } else if (lastStage <= 0 && meta.stage > 0) lastStage = meta.stage
        val stage = lastStage

        val cr = counted("courses") { fetchCourses(stage) }
        val rawCourses: List<SceneOption>
        val courses: List<CourseInfo>
        if (cr is PetResult.Ok) {
            rawCourses = cr.value
            courses = rawCourses.map { SceneEconomics.parseCourse(it) }
            if (courses.isNotEmpty()) { lastCourses = courses; lastRawCourses = rawCourses }
        } else {
            courses = lastCourses; rawCourses = lastRawCourses
            log("🎓 学院课程本轮读失败（不是没课），沿用上一份 ${courses.size} 门：${cr.describe()}")
        }

        val (rawJobs, sources) = readJobs(full, meta, extraFocusCareers, owner, rawCache, today, stage)
        val jobs = rawJobs.map { (type, o) -> withLearned(SceneEconomics.parseJob(o, type)) }
        if (full) {
            coldReason = ""
            log("📚 目录结构全量刷新（$why）：职业 ${sources.size} 个，读包 $packets 个")
        }
        return Catalog(courses, rawCourses, jobs, rawJobs.map { it.second }, stage, sources, packets, full)
    }

    /** 缓存里的结构元数据：游戏日、阶段、已解锁职业（与岗位缓存同一份 JSON）。 */
    data class Meta(val day: Long = -1, val stage: Long = -1, val careers: List<CareerInfo> = emptyList()) {
        companion object {
            fun decode(json: String): Meta {
                val o = runCatching { JSONObject(json) }.getOrNull() ?: return Meta()
                val arr = o.optJSONArray("career_list")
                val careers = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { c -> CareerInfo(c.optString("name"), c.optLong("t")) }?.takeIf { it.careerType > 0 }
                }
                return Meta(o.optLong("day", -1), o.optLong("stage", -1), careers)
            }
        }
    }

    /** 缓存里所有职业的岗位结构（给界面 work_catalog 用：runner 与界面共用一个数据源）。 */
    fun cachedTiers(owner: String = currentOwner()): List<JobCatalog.Tier> = JobCache.decode(cache.loadFor(owner)).flatMap { (type, v) ->
        v.second.map { o -> JobCatalog.of(SceneEconomics.parseJob(o, type), v.first, o.duration) }
    }

    /** @return (careerType, 条目) 列表（只含 canDo），以及每个职业的来源。 */
    private fun readJobs(
        full: Boolean, meta: Meta, extraFocusCareers: Set<Long>, owner: String,
        rawCache: String, today: Long, stage: Long,
    ): Pair<List<Pair<Long, SceneOption>>, Map<Long, String>> {
        val cached = JobCache.decode(rawCache)
        val memory = memoryFor(owner)
        val careers = if (!full && meta.careers.isNotEmpty()) meta.careers else {
            val response = counted("careers") { fetchCareers() }
            response.getOrNull()?.filter { it.unlocked }
                ?: synchronized(memory) { memory.careers }.ifEmpty {
                    meta.careers.ifEmpty { cached.map { (type, v) -> CareerInfo(v.first, type) } }
                }.also { log("💼 职业列表本轮读失败，沿用上一份 ${it.size} 个：${response.describe()}") }
        }
        val pin = config.activeWorkCareer
        val pinned = careers.firstOrNull { it.careerType == pin }
        val pool = when {
            pin <= 0L -> careers
            pinned != null -> careers.filter { it.careerType == pin || it.careerType in extraFocusCareers }
            careers.isEmpty() -> listOf(CareerInfo(cached[pin]?.first ?: "type=$pin", pin))
            else -> {
                log("⚠️ 指定的打工方向 type=$pin 当前不可用，本轮回到全职业横比")
                careers
            }
        }
        val out = ArrayList<Pair<Long, SceneOption>>()
        val sources = LinkedHashMap<Long, String>()
        val fresh = LinkedHashMap<Long, Pair<String, List<SceneOption>>>()
        val invalid = HashSet<Long>()
        val failedNames = ArrayList<String>()
        // 预设/手动步骤点名的岗位都要现读。其他职业常态下只查单个焦点，失效再扩展。
        val focus = when {
            full -> pool.map { it.careerType }.toSet()
            else -> pool.filter { cached[it.careerType] == null || it.careerType in extraFocusCareers }
                .map { it.careerType }.toSet() + setOfNotNull(pinned?.careerType ?: bestCached(pool, cached) ?: pool.firstOrNull()?.careerType)
        }

        fun readCareer(c: CareerInfo, forDecision: Boolean) {
            val type = c.careerType
            var r = counted("jobs") { fetchJobs(type, Proto.OUTDOOR_V) }
            if (r is PetResult.Ok && r.value.isEmpty()) {
                val r3 = counted("jobs") { fetchJobs(type, Proto.ADVENTURE_CATALOG_V) }
                if (r3 is PetResult.Ok && r3.value.isNotEmpty()) r = r3
            }
            val jobs = when {
                r is PetResult.Ok && r.value.isNotEmpty() -> {
                    fresh[type] = c.name to r.value
                    sources[type] = "fresh"
                    r.value
                }
                r is PetResult.Ok -> {
                    sources[type] = "empty"
                    invalid += type
                    emptyList()
                }
                r is PetResult.Rejected && (r.code in Proto.CAREER_GATE_CODES || r.message.contains("未达到该职业参与要求")) -> {
                    log("💼 「${c.name}」未达参与要求，跳过")
                    sources[type] = "gated"
                    invalid += type
                    emptyList()
                }
                else -> {
                    // 只有传输失败才允许回落本号缓存，明确返回空/未达门槛的旧岗位不能再用。
                    val mem = synchronized(memory) { memory.jobs[type] }
                    val fallback = mem ?: cached[type]?.second
                    sources[type] = when {
                        mem != null -> "memory"
                        fallback != null -> "cache"
                        else -> "missing"
                    }
                    failedNames += "${c.name}(${r.describe().take(30)})"
                    fallback.orEmpty()
                }
            }
            if (forDecision) jobs.filter { it.canDo }.forEach { out += type to it }
        }

        pool.filter { it.careerType in focus }.forEach { readCareer(it, forDecision = true) }
        val rest = careers.filter { it.careerType !in sources }
        when {
            out.isEmpty() && rest.isNotEmpty() -> {
                log("💼 首选职业暂无可做岗位，本轮改查其他已解锁职业")
                rest.forEach { readCareer(it, forDecision = true) }
            }
            // 保持全量界面目录，但指定职业可用时不把其他职业混入决策。
            full -> rest.forEach { readCareer(it, forDecision = false) }
            else -> rest.forEach { sources[it.careerType] = "cache" }
        }
        if (failedNames.isNotEmpty()) log("💼 岗位读失败：${failedNames.joinToString("、")}；可用 ${out.size} 档")

        // 所有请求结束后再发布本轮结果，切号期间的混合目录不能进内存或落盘。
        val resolvedOwner = currentOwner()
        if (owner != resolvedOwner && !(owner.isNotBlank() && ':' !in owner && resolvedOwner.startsWith("$owner:"))) {
            lastOwner = ""
            error("读取学工目录期间账号或宠物已切换，请重新读取")
        }
        // 首次读资料时会由 UIN 补齐 petId。本轮结果归到完整身份下。
        lastOwner = resolvedOwner
        val resolvedMemory = if (owner == resolvedOwner) memory else memoryFor(resolvedOwner)
        val types = careers.map { it.careerType }.toSet()
        synchronized(resolvedMemory) {
            resolvedMemory.careers = careers
            resolvedMemory.jobs.keys.retainAll(types)
            invalid.forEach { resolvedMemory.jobs.remove(it) }
            fresh.forEach { (type, v) -> resolvedMemory.jobs[type] = v.second }
        }
        if (resolvedOwner.isNotBlank()) runCatching {
            synchronized(cache) {
                // 保留 joblist 在本轮中途补入的同号数据，清除已失效的岗位。
                val merged = LinkedHashMap(JobCache.decode(cache.loadFor(resolvedOwner)))
                merged.keys.retainAll(types)
                invalid.forEach { merged.remove(it) }
                merged.putAll(fresh)
                val root = JSONObject(JobCache.encode(merged, clock()))
                    .put("owner", resolvedOwner).put("day", today).put("stage", stage)
                    .put("career_list", JSONArray().apply {
                        careers.forEach { put(JSONObject().put("t", it.careerType).put("name", it.name)) }
                    })
                cache.save(root.toString())
            }
        }
        return out to sources
    }

    /** 缓存里工分/小时最高的职业（只看可做的档）。 */
    private fun bestCached(pool: List<CareerInfo>, cached: Map<Long, Pair<String, List<SceneOption>>>): Long? =
        pool.mapNotNull { c ->
            val best = cached[c.careerType]?.second?.filter { it.canDo }?.map { SceneEconomics.parseJob(it, c.careerType) }
                ?.maxOfOrNull { j -> if (j.durationMin > 0) j.points * 60.0 / j.durationMin else 0.0 } ?: return@mapNotNull null
            c.careerType to best
        }.maxByOrNull { it.second }?.first

    /**
     * 目录不报金币时，用结算明细里同一档位的**历史实收均值**补上（定价读数 ≥1 个样本，开关 learn_rewards_on）。
     * 这样打工的金币收益来自服务器真实发放，而不是 0 或拍脑袋的估值。
     * 先读 w2c 键（2.1.7 起按「职业+时长」记账：岗位编号会随职业升级漂移、名字也可能变，
     * 职业与时长档位是游戏的固定结构），编号键 w2 兜底（2.1.4 起的满档还原口径）；
     * 旧 w 键是折后原值的混合均值，不再读。
     */
    private fun withLearned(j: JobInfo): JobInfo {
        if (j.incomeKnown || !config.learnRewardsOn) return j
        val g = learnedGold("w2c${j.careerType}t${j.durationMin}") ?: learnedGold("w2${j.subEventType}") ?: return j
        if (g <= 0) return j
        return j.copy(income = g.toInt(), incomeKnown = true, incomeLearned = true)
    }
}

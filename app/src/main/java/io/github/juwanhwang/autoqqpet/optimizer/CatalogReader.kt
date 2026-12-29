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
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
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
    /** v2701 新版学习课程目录（`0x9fc1_0`）：有 service 时默认优先调用，免去旧版 `0x9ab2` 读包。 */
    private val fetchV2701Study: (() -> V2701StudyCatalog)? = service?.let { s -> { s.outdoorV2701.studyCatalog(forceHighest = true) } },
    private val fetchV2701StudyGrade: ((Int, Int) -> V2701StudyCatalog)? = service?.let { s -> { st, gr -> s.outdoorV2701.studyCatalog(stage = st, grade = gr, forceHighest = false) } },
    /** v2701 新版打工委托目录（`0x9fc2_0`）：有 service 时默认优先调用，直接喂给所有规划器。 */
    private val fetchV2701Work: ((Long) -> V2701WorkCatalog)? = service?.let { s -> { type -> s.outdoorV2701.workCatalog(type) } },
    /** 任一 v2701 目录成功读出时回调（即使宠物启动时处于空闲态，也能第一时间点亮 v2701Enabled）。 */
    private val onV2701Detected: () -> Unit = {},
    /** 每次现读到 v2701 打工委托目录时回调（用于实时更新免费刷新次数与刷新券库存视图）。 */
    private val onV2701WorkCatalog: (V2701WorkCatalog) -> Unit = {},
    /** 外部已确认当前账号为 v2701（如 0x975a 返回 f30/f101>=4）。 */
    private val isV2701Confirmed: () -> Boolean = { false },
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
        /** 本轮现读到的 v2701 最高学园学习目录（用于 UI 课程目录同步，0 额外读包）。 */
        val v2701StudyCatalog: V2701StudyCatalog? = null,
        /** 本轮聚合的 v2701 学习课程映射（按 eventId 索引，含最高年级与补查的前置/上一解锁年级）。 */
        val v2701StudyOffers: Map<String, V2701StudyOffer> = emptyMap(),
        /** 本轮现读到的 v2701 打工委托目录（按 careerType 索引，供 startMain 复用免重复发包）。 */
        val v2701WorkCatalogs: Map<Long, V2701WorkCatalog> = emptyMap(),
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
                        val jo = JSONObject().put("n", o.name).put("s", o.subEventType).put("c", o.canDo).put("cost", o.cost)
                            .put("d", o.duration).put("r", o.reward).put("u", o.unavailableReason).put("x", o.extra).put("desc", o.description)
                            .put("w", o.wageRange)
                        if (o.v2701EventId.isNotEmpty()) jo.put("ev", o.v2701EventId)
                        if (o.quality > 0) jo.put("q", o.quality)
                        if (o.moodCost > 0) jo.put("mc", o.moodCost)
                        if (o.isFatigue) jo.put("ft", true)
                        if (o.ownerNeedCare) jo.put("nc", true)
                        if (o.durationSecOverride > 0L) jo.put("ds", o.durationSecOverride)
                        arr.put(jo)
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
                        val ev = j.optString("ev", "")
                        val rawSub = j.optLong("s", 0L)
                        val sub = when {
                            rawSub > 0L -> rawSub
                            ev.isNotEmpty() -> V2701Proto.syntheticSub(ev)
                            else -> return@mapNotNull null
                        }
                        SceneOption(
                            j.optString("n"), sub, j.optBoolean("c", true), j.optString("cost"), j.optString("d"),
                            j.optString("r"), j.optString("u"), j.optString("x"), j.optString("desc"), j.optString("w"),
                            v2701EventId = ev,
                            quality = j.optInt("q", 0),
                            moodCost = j.optInt("mc", 0),
                            isFatigue = j.optBoolean("ft", false),
                            ownerNeedCare = j.optBoolean("nc", false),
                            durationSecOverride = j.optLong("ds", 0L),
                        )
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
                tiers.filter { it.careerType > 0 && (it.subEventType > 0 || it.eventId.isNotEmpty()) }.groupBy { it.careerType }.mapValues { (_, list) ->
                    list.first().careerName to list.map { t ->
                        val sub = if (t.subEventType > 0L) t.subEventType else V2701Proto.syntheticSub(t.eventId)
                        SceneOption(
                            t.jobName, sub, t.canDo,
                            cost = "体力${t.stamina} 清洁${t.clean}",
                            duration = t.duration.ifBlank { "${t.minutes}分钟" },
                            reward = if (t.goldBase > 0) "金币${t.goldBase}" else "",
                            extra = "+${t.points}点",
                            v2701EventId = t.eventId,
                            quality = t.quality,
                        )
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
    private var lastV2701StudyCatalog: V2701StudyCatalog? = null
    private var lastV2701StudyOffers: Map<String, V2701StudyOffer> = emptyMap()
    private var v2701ConfirmedOwner = ""
    private var v2701StudyUnsupportedOwner = ""
    private var v2701WorkUnsupportedOwner = ""

    private fun isOwnerV2701(owner: String): Boolean =
        (owner.isNotBlank() && v2701ConfirmedOwner == owner) || isV2701Confirmed()

    private fun markOwnerV2701(owner: String) {
        if (owner.isNotBlank()) v2701ConfirmedOwner = owner
        v2701StudyUnsupportedOwner = ""
        v2701WorkUnsupportedOwner = ""
        onV2701Detected()
    }

    /** 委托刷新或开工后回写指定职业的最新 v2701 委托列表到内存与磁盘缓存，保持后续焦点职业评分鲜活。 */
    @Synchronized
    fun updateV2701WorkCache(careerType: Long, catalog: V2701WorkCatalog, owner: String = currentOwner()) {
        if (careerType <= 0L || catalog.offers.isEmpty()) return
        val opts = catalog.offers.map { it.toSceneOption() }
        val memory = memoryFor(owner)
        synchronized(memory) {
            memory.jobs[careerType] = opts
        }
        if (owner.isNotBlank()) runCatching {
            synchronized(cache) {
                val raw = cache.loadFor(owner)
                val meta = Meta.decode(raw)
                val merged = LinkedHashMap(JobCache.decode(raw))
                val name = catalog.careerName.ifBlank { merged[careerType]?.first ?: "type=$careerType" }
                merged[careerType] = name to opts
                val root = JSONObject(JobCache.encode(merged, clock()))
                    .put("owner", owner)
                    .put("day", if (meta.day >= 0) meta.day else gameDay(clock()))
                    .put("stage", if (meta.stage >= 0) meta.stage else lastStage)
                    .put("career_list", JSONArray().apply {
                        meta.careers.forEach { put(JSONObject().put("t", it.careerType).put("name", it.name)) }
                    })
                cache.save(root.toString())
            }
        }
    }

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
            lastV2701StudyCatalog = null
            lastV2701StudyOffers = emptyMap()
            v2701StudyUnsupportedOwner = ""
            v2701WorkUnsupportedOwner = ""
        }
        val rawCache = cache.loadFor(owner)
        val meta = Meta.decode(rawCache)
        val today = gameDay(clock())
        val cachedBefore = JobCache.decode(rawCache)
        // 进程重启时若磁盘缓存已是当日完整结构，不再重复发起 9 包全量刷新，减少冷启动发包突刺
        if (coldReason == "启动" && meta.day == today && meta.stage > 0 &&
            meta.careers.isNotEmpty() && cachedBefore.isNotEmpty()
        ) {
            coldReason = ""
        }
        var full = coldReason.isNotEmpty() || meta.day != today
        var why = when { coldReason.isNotEmpty() -> coldReason; meta.day != today -> "新的一天（5:00 刷新）"; else -> "" }

        // —— 1) 学习课程：v2701 优先（0x9fc1_0），仅在旧账号/未实现 v2701 时回退旧版 0x9ab2 ——
        var stage = if (lastStage > 0) lastStage else meta.stage.coerceAtLeast(0L)
        var rawCourses: List<SceneOption> = emptyList()
        var courses: List<CourseInfo> = emptyList()
        var v27StudyCat: V2701StudyCatalog? = null
        var v27StudyMap: Map<String, V2701StudyOffer> = emptyMap()
        var usedV27Study = false

        val studyFetcher = fetchV2701Study
        val tryV27Study = studyFetcher != null && (isOwnerV2701(owner) || v2701StudyUnsupportedOwner != owner)
        if (tryV27Study) {
            val vr = counted("courses") { studyFetcher.invoke() }
            if (vr is PetResult.Ok && vr.value.offers.isNotEmpty()) {
                usedV27Study = true
                markOwnerV2701(owner)
                val topCat = vr.value
                val st = topCat.stage.toLong()
                if (st > 0L) {
                    if (meta.stage >= 0 && st != meta.stage && full) log("🎓 学院阶段变化 ${meta.stage}→$st，目录全量重读")
                    lastStage = st
                    stage = st
                }
                val merged = LinkedHashMap<String, V2701StudyOffer>()
                topCat.offers.forEach { o -> if (o.eventId.isNotBlank()) merged.putIfAbsent(o.eventId, o) }
                // 若最高年级缺失任一基础属性（力/智/魅）的已解锁课，按缺失属性补读对应前置年级或上一已解锁年级（最多 2 次），
                // 防止开职业/排班/最优调度在多属性前置分散在不同年级时缺课停摆
                val unlockedAttrs = merged.values
                    .filter { !it.locked && it.buttonText != "未解锁" && it.durationSec > 0L }
                    .flatMap { it.attrLabels() }
                    .toMutableSet()
                val missingAttrs = listOf("力量", "智力", "魅力").filter { it !in unlockedAttrs }.toSet()
                if (missingAttrs.isNotEmpty() && fetchV2701StudyGrade != null) {
                    val targets = LinkedHashSet<Pair<Int, Int>>()
                    for (attr in missingAttrs) {
                        val pr = topCat.offers.firstOrNull { o ->
                            o.locked && o.prereq != null && attr in o.attrLabels()
                        }?.prereq
                        if (pr != null && pr.stage > 0 && pr.grade > 0) {
                            targets += pr.stage to pr.grade
                        }
                    }
                    if (targets.isEmpty()) {
                        topCat.offers.firstOrNull { it.locked && it.prereq != null }?.prereq
                            ?.takeIf { it.stage > 0 && it.grade > 0 }
                            ?.let { targets += it.stage to it.grade }
                    }
                    if (topCat.stage > 0) {
                        val curGrade = topCat.currentGrade?.grade ?: 0
                        topCat.grades
                            .filter { !it.locked && it.grade > 0 && (curGrade <= 0 || it.grade < curGrade) }
                            .maxByOrNull { it.grade }
                            ?.let { targets += topCat.stage to it.grade }
                    }
                    var fetchedExtra = 0
                    for ((altStage, altGrade) in targets) {
                        if (fetchedExtra >= 2 || listOf("力量", "智力", "魅力").all { it in unlockedAttrs }) break
                        if (altStage == topCat.stage && altGrade == (topCat.currentGrade?.grade ?: 0)) continue
                        fetchedExtra++
                        val altRes = counted("courses") { fetchV2701StudyGrade.invoke(altStage, altGrade) }
                        altRes.getOrNull()?.offers?.forEach { o ->
                            if (o.eventId.isNotBlank() && !o.locked && o.buttonText != "未解锁") {
                                merged.putIfAbsent(o.eventId, o)
                                if (o.durationSec > 0L) unlockedAttrs += o.attrLabels()
                            }
                        }
                    }
                }
                val allOffers = merged.values.toList()
                rawCourses = allOffers.map { it.toSceneOption() }
                courses = allOffers.map { it.toCourseInfo() }
                v27StudyCat = topCat
                v27StudyMap = merged
                if (courses.isNotEmpty()) {
                    lastCourses = courses
                    lastRawCourses = rawCourses
                    lastV2701StudyCatalog = topCat
                    lastV2701StudyOffers = merged
                }
            } else if (vr is PetResult.Ok || (vr is PetResult.Rejected && !isOwnerV2701(owner))) {
                // 旧版账号或未模拟 v2701 的单测环境：静默回退旧版目录
                if (!isOwnerV2701(owner) && owner.isNotBlank()) v2701StudyUnsupportedOwner = owner
            } else if (isOwnerV2701(owner)) {
                // 已确认 v2701 账号遇瞬时网络失败：沿用上一份 v2701 课程，绝不混入旧版 0x9ab2
                usedV27Study = true
                courses = lastCourses
                rawCourses = lastRawCourses
                v27StudyCat = lastV2701StudyCatalog
                v27StudyMap = lastV2701StudyOffers
                log("🎓 v2701 学院课程本轮读失败（不是没课），沿用上一份 ${courses.size} 门：${vr.describe()}")
            }
        }

        if (!usedV27Study) {
            if (full) {
                counted("stage") { fetchStage() }.getOrNull()?.let { st ->
                    if (meta.stage >= 0 && st != meta.stage) log("🎓 学院阶段变化 ${meta.stage}→$st，目录全量重读")
                    lastStage = st
                }
            } else if (lastStage <= 0 && meta.stage > 0) lastStage = meta.stage
            stage = lastStage

            val cr = counted("courses") { fetchCourses(stage) }
            if (cr is PetResult.Ok) {
                rawCourses = cr.value
                courses = rawCourses.map { SceneEconomics.parseCourse(it) }
                if (courses.isNotEmpty()) { lastCourses = courses; lastRawCourses = rawCourses }
            } else {
                courses = lastCourses; rawCourses = lastRawCourses
                log("🎓 学院课程本轮读失败（不是没课），沿用上一份 ${courses.size} 门：${cr.describe()}")
            }
        }

        // 若本号已确认 v2701 但磁盘岗位缓存仍是旧版（缺少 v2701EventId），立即升级全量刷新一次全部已解锁职业的 v2701 委托
        if (!full && isOwnerV2701(owner) && fetchV2701Work != null && cachedBefore.isNotEmpty() &&
            cachedBefore.values.none { (_, list) -> list.any { it.v2701EventId.isNotEmpty() } }
        ) {
            full = true
            why = "升级 v2701 动态委托目录"
        }

        val workRead = readJobs(full, meta, extraFocusCareers, owner, rawCache, today, stage)
        val rawJobs = workRead.rawJobs
        val sources = workRead.sources
        val jobs = rawJobs.map { (type, o) -> withLearned(SceneEconomics.parseJob(o, type)) }
        if (full) {
            coldReason = ""
            log("📚 目录结构全量刷新（$why）：职业 ${sources.size} 个，读包 $packets 个")
        }
        return Catalog(
            courses = courses,
            rawCourses = rawCourses,
            jobs = jobs,
            rawJobs = rawJobs.map { it.second },
            stage = stage,
            jobSources = sources,
            packets = packets,
            fullRefresh = full,
            v2701StudyCatalog = v27StudyCat,
            v2701StudyOffers = v27StudyMap,
            v2701WorkCatalogs = workRead.v2701Catalogs,
        )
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

    private data class WorkReadResult(
        val rawJobs: List<Pair<Long, SceneOption>>,
        val sources: Map<Long, String>,
        val v2701Catalogs: Map<Long, V2701WorkCatalog>,
    )

    /** 过滤本职业进决策的条目：v2701 下未允许耗心情时优先剥离耗心情委托（全耗心情才兜底）。 */
    private fun filterJobsForDecision(jobs: List<SceneOption>): List<SceneOption> {
        val doable = jobs.filter { it.canDo }
        if (doable.isEmpty() || config.workAllowMoodCost || doable.none { it.v2701EventId.isNotEmpty() }) {
            return doable
        }
        val noMood = doable.filter { it.moodCost <= 0 }
        return noMood.ifEmpty { doable }
    }

    /** @return (careerType, 条目) 列表（只含可做项），每个职业来源及本轮现读的 v2701 委托目录。 */
    private fun readJobs(
        full: Boolean, meta: Meta, extraFocusCareers: Set<Long>, owner: String,
        rawCache: String, today: Long, stage: Long,
    ): WorkReadResult {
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
        val v2701Catalogs = LinkedHashMap<Long, V2701WorkCatalog>()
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
            val workFetcher = fetchV2701Work
            val tryV27 = workFetcher != null && (isOwnerV2701(owner) || v2701WorkUnsupportedOwner != owner)
            if (tryV27) {
                val vr = counted("jobs") { workFetcher.invoke(type) }
                when {
                    vr is PetResult.Ok && vr.value.offers.isNotEmpty() -> {
                        markOwnerV2701(owner)
                        onV2701WorkCatalog(vr.value)
                        v2701Catalogs[type] = vr.value
                        val opts = vr.value.offers.map { it.toSceneOption() }
                        fresh[type] = (vr.value.careerName.ifBlank { c.name }) to opts
                        sources[type] = "fresh"
                        if (forDecision) filterJobsForDecision(opts).forEach { out += type to it }
                        return
                    }
                    vr is PetResult.Rejected && (vr.code in Proto.CAREER_GATE_CODES || vr.message.contains("未达到该职业参与要求")) -> {
                        log("💼 「${c.name}」未达参与要求，跳过")
                        sources[type] = "gated"
                        invalid += type
                        return
                    }
                    vr is PetResult.Ok && isOwnerV2701(owner) -> {
                        sources[type] = "empty"
                        invalid += type
                        return
                    }
                    vr is PetResult.Ok || (vr is PetResult.Rejected && !isOwnerV2701(owner)) -> {
                        if (!isOwnerV2701(owner) && owner.isNotBlank()) v2701WorkUnsupportedOwner = owner
                        // 回落旧版 0x9ab2
                    }
                    isOwnerV2701(owner) -> {
                        // 已确认 v2701 账号遇传输异常：仅回落本号 v2701 缓存，绝不退回旧版 0x9ab2
                        val mem = synchronized(memory) { memory.jobs[type] }
                        val fallback = mem ?: cached[type]?.second
                        sources[type] = when {
                            mem != null -> "memory"
                            fallback != null -> "cache"
                            else -> "missing"
                        }
                        failedNames += "${c.name}(${vr.describe().take(30)})"
                        if (forDecision) filterJobsForDecision(fallback.orEmpty()).forEach { out += type to it }
                        return
                    }
                }
            }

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
            if (forDecision) filterJobsForDecision(jobs).forEach { out += type to it }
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
        return WorkReadResult(out, sources, v2701Catalogs)
    }

    /**
     * 按当前调度目标从缓存中挑出最划算的焦点职业（只看可做的档）：
     * - 工分导向（工分优先 / 冲榜工分榜 / 最优排班工分方案 / 打工优先）：按「工分/小时」降序，
     *   **工分并列时按「净金币/小时」降序决胜**（防止同为 72 工分/h 时落到排首位的低星职业如涂鸦小徒）；
     * - 金币/属性/日常导向（金币优先 / 属性优先 / 最优排班金币方案 / 开职业）：按「扣补给净金币/小时」降序，
     *   确保满级高星职业（如 4 星织梦师）稳稳胜出，不再误锁低级职业。
     */
    private fun bestCached(pool: List<CareerInfo>, cached: Map<Long, Pair<String, List<SceneOption>>>): Long? {
        val preferPoints = config.workFirst ||
            (config.solverMode && config.autoGoal == AutoGoal.POINTS) ||
            (config.presetMode && config.presetSchedule == io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_POINTS_SAFE) ||
            (config.rankMode && config.rankTrack == RankPlanner.Track.WORK)
        val hirePriced = config.effectiveAutoHireFriend || config.effectiveLinkWorkHireOn
        val biscuitPrice = config.biscuitPrice.coerceAtLeast(0)
        val soapPrice = config.soapPrice.coerceAtLeast(0)

        data class CareerMetric(val careerType: Long, val pointsHr: Double, val netGoldHr: Double, val hasGold: Boolean)

        val metrics = pool.mapNotNull { c ->
            val rawList = filterJobsForDecision(cached[c.careerType]?.second.orEmpty())
            val jobs = rawList
                .map { withLearned(SceneEconomics.parseJob(it, c.careerType)) }
                .filter { it.durationMin > 0 }
            if (jobs.isEmpty()) return@mapNotNull null
            val ptsHr = jobs.maxOfOrNull { j -> j.points * 60.0 / j.durationMin } ?: 0.0
            val priced = jobs.filter { it.incomeKnown }
            val netGoldHr = priced.maxOfOrNull { j ->
                val bonus = if (hirePriced) {
                    val cap = if (j.hireBonusCap > 0) j.hireBonusCap else (daily?.bonusCap(j.careerType, j.durationMin) ?: 0)
                    cap
                } else 0
                val supply = j.staminaCost / 10.0 * biscuitPrice + j.cleanCost / 10.0 * soapPrice
                (j.income + bonus - supply) * 60.0 / j.durationMin
            } ?: Double.NEGATIVE_INFINITY
            CareerMetric(c.careerType, ptsHr, netGoldHr, priced.isNotEmpty())
        }
        if (metrics.isEmpty()) return null

        val cmp = Comparator<CareerMetric> { a, b ->
            if (preferPoints) {
                val pCmp = compareDouble(b.pointsHr, a.pointsHr)
                if (pCmp != 0) return@Comparator pCmp
                val gAvailCmp = b.hasGold.compareTo(a.hasGold)
                if (gAvailCmp != 0) return@Comparator gAvailCmp
                compareDouble(b.netGoldHr, a.netGoldHr)
            } else {
                val gAvailCmp = b.hasGold.compareTo(a.hasGold)
                if (gAvailCmp != 0) return@Comparator gAvailCmp
                val gCmp = compareDouble(b.netGoldHr, a.netGoldHr)
                if (gCmp != 0) return@Comparator gCmp
                compareDouble(b.pointsHr, a.pointsHr)
            }
        }
        return metrics.sortedWith(cmp).first().careerType
    }

    private fun compareDouble(a: Double, b: Double): Int = when {
        a == b -> 0
        a.isNaN() && b.isNaN() -> 0
        a.isNaN() -> -1
        b.isNaN() -> 1
        a.isInfinite() || b.isInfinite() -> a.compareTo(b)
        kotlin.math.abs(a - b) <= 1e-6 -> 0
        a > b -> 1
        else -> -1
    }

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

package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.AutoGoal
import io.github.juwanhwang.autoqqpet.optimizer.CatalogReader
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.pet.CareerInfo
import io.github.juwanhwang.autoqqpet.pet.SceneOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 排班步骤的职业必须进决策（2026-10-30 群友实报）：打工方向钉子把目录池收窄到单个职业后，
 * 排班第一步点名的另一个职业永远不在快照里，每轮判 NO_SUCH_SUB 全表停摆、无限「稍作休息」。
 * 修法：read(extraFocusCareers) 传入步骤职业——不受钉子收窄、每轮现读。
 */
class CatalogReaderRosterFocusTest {

    private class MemCache : CatalogReader.JobCache {
        var v = ""
        override fun load() = v
        override fun save(json: String) { v = json }
    }

    private fun at(h: Int, m: Int = 0) =
        ZonedDateTime.of(2026, 10, 30, h, m, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun reader(cache: MemCache, now: () -> Long, calls: MutableList<String>) =
        CatalogReader(
            null, null, RunnerConfig(workCareerType = 1L, workFirst = true), {}, cache,
            fetchJobs = { t, _ -> calls += "jobs$t"; listOf(SceneOption("岗$t", 6400000L + t, true, duration = "45分钟", extra = "+14点")) },
            fetchCareers = { calls += "careers"; listOf(CareerInfo("A", 1), CareerInfo("B", 2)) },
            fetchStage = { calls += "stage"; 2L },
            fetchCourses = { calls += "courses"; emptyList() },
            learnedGold = { null },
        ).also { it.clock = now }

    @Test fun pinnedCareerHidesRosterCareerUntilForced() {
        CatalogReader.resetMemoryForTest()
        val cache = MemCache(); val calls = ArrayList<String>(); var now = at(9)
        val r = reader(cache, { now }, calls)
        r.read() // 全量首读：暖缓存
        calls.clear(); now = at(9, 30)

        // 常态（钉子=职业1）：决策里只有职业 1 的岗位——排班点名职业 2 时必然 NO_SUCH_SUB
        val pinned = r.read()
        assertFalse(pinned.fullRefresh)
        assertEquals(listOf("岗1"), pinned.jobs.map { it.name })

        // 传入排班步骤的职业 2：不受钉子收窄、且本轮现读（calls 里有 jobs2）
        calls.clear()
        val forced = r.read(extraFocusCareers = setOf(2L))
        assertTrue(calls.contains("jobs2"))
        assertTrue(forced.jobs.any { it.name == "岗2" && it.careerType == 2L })
    }

    @Test fun onlyModesWithACareerPickerApplyTheSavedDirection() {
        val base = RunnerConfig(workCareerType = 2L)
        for (cfg in listOf(base, base.copy(careerMode = true), base.copy(adventureOnly = true),
            base.copy(solverMode = true), base.copy(solverMode = true, autoGoal = AutoGoal.GOLD),
            base.copy(presetMode = true), base.copy(scheduleMode = true)
        )) assertEquals(cfg.mode, 0L, cfg.activeWorkCareer)
        for (cfg in listOf(base.copy(workFirst = true), base.copy(solverMode = true, autoGoal = AutoGoal.POINTS),
            base.copy(presetMode = true, presetSchedule = Schedule.PRESET_POINTS_SAFE)
        )) assertEquals(cfg.mode, 2L, cfg.activeWorkCareer)
    }

    @Test fun gatedEmptyAndDisabledJobsAllTriggerFreshFallbackEvenOnWarmCache() {
        for (pin in listOf(0L, 1L)) for (reason in listOf("gated", "empty", "disabled")) {
            CatalogReader.resetMemoryForTest()
            var warm = false
            var freshReads = 0
            val r = CatalogReader(null, null, RunnerConfig(workFirst = true, workCareerType = pin), {}, MemCache(),
                fetchJobs = { type, _ ->
                    when {
                        type == 2L -> {
                            freshReads++
                            listOf(SceneOption("可用$freshReads", 6402L, true, duration = "45分钟", extra = "+10点"))
                        }
                        !warm -> listOf(SceneOption("旧首选", 6401L, true, duration = "45分钟", extra = "+20点"))
                        reason == "gated" -> throw QQPetBridge.ServerError(14561, "未达到该职业参与要求")
                        reason == "empty" -> emptyList()
                        else -> listOf(SceneOption("不可做", 6401L, false, duration = "45分钟"))
                    }
                },
                fetchCareers = { listOf(CareerInfo("A", 1), CareerInfo("B", 2)) },
                fetchStage = { 2L }, fetchCourses = { emptyList() },
            )
            r.read()
            warm = true
            val next = r.read()
            assertFalse(next.fullRefresh)
            assertEquals("$pin/$reason", "可用2", next.jobs.single().name)
            assertEquals("fresh", next.jobSources[2L])
        }
    }

    @Test fun switchingAccountsDropsPriorCareersJobsAndCourseFallbacks() {
        CatalogReader.resetMemoryForTest()
        val cache = MemCache()
        var owner = "a:1"
        var fail = false
        val r = CatalogReader(null, null, RunnerConfig(careerMode = true, workCareerType = 5L), {}, cache,
            fetchJobs = { type, _ ->
                if (fail) error("读取失败")
                listOf(SceneOption("$owner-岗$type", 6400L + type, true, duration = "45分钟"))
            },
            fetchCareers = {
                if (fail) error("读取失败")
                if (owner == "a:1") listOf(CareerInfo("隐藏", 5)) else listOf(CareerInfo("普通", 1))
            },
            fetchStage = { if (owner == "a:1") 3L else 1L },
            fetchCourses = { if (fail) error("读取失败") else listOf(SceneOption("旧课程", 6101L, true)) },
            currentOwner = { owner },
        )
        assertEquals("a:1-岗5", r.read().jobs.single().name)
        owner = "b:2"
        fail = true
        assertTrue(r.cachedTiers().isEmpty())
        val noLeak = r.read()
        assertTrue(noLeak.fullRefresh)
        assertTrue(noLeak.jobs.isEmpty())
        assertTrue(noLeak.courses.isEmpty())
        assertEquals(1L, noLeak.stage)
        fail = false
        val b = r.read()
        assertEquals("b:2-岗1", b.jobs.single().name)
        assertEquals(listOf(1L), r.cachedTiers().map { it.careerType })
        fail = true
        assertEquals("b:2-岗1", r.read().jobs.single().name)
    }

    @Test fun firstReadMayBindThePetButCannotPublishAResultForAnotherAccount() {
        CatalogReader.resetMemoryForTest()
        val cache = MemCache()
        var owner = "a"
        var newOwner = "a:1"
        val r = CatalogReader(null, null, RunnerConfig(), {}, cache,
            fetchJobs = { _, _ ->
                owner = newOwner
                listOf(SceneOption("普通岗", 6401L, true, duration = "45分钟"))
            },
            fetchCareers = { listOf(CareerInfo("职业1", 1)) },
            fetchStage = { 1L }, fetchCourses = { emptyList() }, currentOwner = { owner },
        )
        assertEquals("普通岗", r.read().jobs.single().name)
        assertTrue(cache.loadFor("a:1").isNotBlank())
        newOwner = "b:2"
        assertTrue(runCatching { r.read() }.isFailure)
        assertTrue(cache.loadFor("b:2").isBlank())
        assertTrue(r.cachedTiers().isEmpty())
    }

    @Test fun goldGoalAndPointsTieBreakerPreferHigherGoldCareerOverFirstListedLowStarCareer() {
        // 复现真机实测：彩虹画室(type=1, 1星涂鸦小徒) 排第 1 位，云朵梦舍(type=6, 4星织梦师) 排后面，
        // 两者 45 分钟工分均为 +54 点(72/h)，但云朵梦舍 45 分钟 484 金币远高于彩虹画室 288 金币。
        val careers = listOf(CareerInfo("彩虹画室", 1), CareerInfo("迷雾侦探所", 2), CareerInfo("云朵梦舍", 6))
        fun jobsOf(type: Long): List<SceneOption> = when (type) {
            1L -> listOf(
                SceneOption("帮店主补招牌", 6411201L, true, cost = "体力5，清洁2", duration = "10分钟", reward = "71", extra = "+10点"),
                SceneOption("公园写生摆摊", 6411202L, true, cost = "体力10，清洁4", duration = "45分钟", reward = "288", extra = "+54点"),
            )
            2L -> listOf(
                SceneOption("跟踪可疑目标", 6421002L, true, cost = "体力10，清洁4", duration = "45分钟", reward = "263", extra = "+54点"),
            )
            6L -> listOf(
                SceneOption("定制造梦剧场", 6464501L, true, cost = "体力5，清洁2", duration = "10分钟", reward = "119", extra = "+10点"),
                SceneOption("解救失控噩梦", 6464502L, true, cost = "体力10，清洁4", duration = "45分钟", reward = "484", extra = "+54点"),
            )
            else -> emptyList()
        }

        // 1) 金币优先（solverMode=true, autoGoal=GOLD）：常态焦点必须选中云朵梦舍(type=6)，绝不落到涂鸦小徒(type=1)
        CatalogReader.resetMemoryForTest()
        val cacheGold = MemCache()
        var now = at(9)
        val goldReader = CatalogReader(
            null, null,
            RunnerConfig(solverMode = true, autoGoal = AutoGoal.GOLD, workCareerType = 0L),
            {}, cacheGold,
            fetchJobs = { t, _ -> jobsOf(t) },
            fetchCareers = { careers },
            fetchStage = { 4L },
            fetchCourses = { emptyList() },
            learnedGold = { null },
        ).also { it.clock = { now } }
        goldReader.read() // 全量首读暖缓存
        now = at(9, 30)
        val goldWarm = goldReader.read()
        assertFalse(goldWarm.fullRefresh)
        assertTrue(goldWarm.jobs.isNotEmpty())
        assertTrue("金币优先应只拉最高净时薪职业云朵梦舍(type=6)，实际=${goldWarm.jobs.map { it.careerType }}", goldWarm.jobs.all { it.careerType == 6L })

        // 2) 工分优先（solverMode=true, autoGoal=POINTS, workCareerType=0 自动）：工分并列 72/h 时按净金币决胜，同样优先云朵梦舍(type=6)
        CatalogReader.resetMemoryForTest()
        val cachePts = MemCache()
        val ptsReader = CatalogReader(
            null, null,
            RunnerConfig(solverMode = true, autoGoal = AutoGoal.POINTS, workCareerType = 0L),
            {}, cachePts,
            fetchJobs = { t, _ -> jobsOf(t) },
            fetchCareers = { careers },
            fetchStage = { 4L },
            fetchCourses = { emptyList() },
            learnedGold = { null },
        ).also { it.clock = { now } }
        ptsReader.read()
        now = at(10, 0)
        val ptsWarm = ptsReader.read()
        assertFalse(ptsWarm.fullRefresh)
        assertTrue("工分并列时应按净金币决胜选中云朵梦舍(type=6)，实际=${ptsWarm.jobs.map { it.careerType }}", ptsWarm.jobs.all { it.careerType == 6L })
    }
}

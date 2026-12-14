package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.optimizer.CfgCheck
import io.github.juwanhwang.autoqqpet.optimizer.DayPlanner
import io.github.juwanhwang.autoqqpet.optimizer.Decision
import io.github.juwanhwang.autoqqpet.optimizer.JobAutoUnlocker
import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerDiagnostics
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.SideTasks
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.UnlockOutcome
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
import io.github.juwanhwang.autoqqpet.store.MapPrefs
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CareerIntegrationTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var daily: DailyStore
    private lateinit var service: QQPetService
    private lateinit var scheduler: RecordingScheduler

    interface DummyCb {
        fun onResult(code: Int, data: ByteArray?, extras: android.os.Bundle?)
    }

    class DummyDelegate {
        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: DummyCb) = Unit
    }

    private fun testBridgeClassLoader(): ClassLoader =
        object : ClassLoader(CareerIntegrationTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") DummyDelegate::class.java
                else super.loadClass(name, resolve)
        }

    private class RecordingScheduler : Scheduler {
        val scheduled = ArrayList<Pair<Long, String>>()
        override fun scheduleAt(wallMillis: Long, tag: String) {
            scheduled += (wallMillis - System.currentTimeMillis()).coerceAtLeast(0L) to tag
        }
        override fun scheduleAfter(delayMillis: Long, tag: String) {
            scheduled += delayMillis.coerceAtLeast(0L) to tag
        }
        override fun cancel() = Unit
    }

    private class FakeJobTreeGateway(
        var treeProvider: () -> PetResult<JobTree>,
        var unlockHandler: (Int, Int) -> PetResult<UnlockOutcome> = { _, _ -> PetResult.Ok(UnlockOutcome(0, "")) },
    ) : JobTreeGateway {
        var fetchCalls = 0
        val unlockCalls = ArrayList<Pair<Int, Int>>()

        override fun fetchTree(): PetResult<JobTree> {
            fetchCalls++
            return treeProvider()
        }

        override fun unlockCareer(careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> {
            unlockCalls += careerType to careerLevel
            return unlockHandler(careerType, careerLevel)
        }
    }

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE).edit().clear().commit()
        SideTasks.resetDueForTest()
        HostRuntime.testContextOverride = app
        HostRuntime.alerts.clear(Alerts.CAREER_DONE)
        HostRuntime.alerts.forgetDismissed(Alerts.CAREER_DONE)
        HostRuntime.view.careerSnapshot = null
        HostRuntime.view.unlockSummary = null
        HostRuntime.view.attrs = null
        HostRuntime.autoEnabled = false
        daily = DailyStore(app)
        service = QQPetService(QQPetBridge(testBridgeClassLoader()))
        scheduler = RecordingScheduler()
    }

    @After
    fun tearDown() {
        HostRuntime.testContextOverride = null
        HostRuntime.runner = null
        HostRuntime.daily = null
        HostRuntime.service = null
        HostRuntime.scheduler = null
        HostRuntime.alerts.clear(Alerts.CAREER_DONE)
        HostRuntime.alerts.forgetDismissed(Alerts.CAREER_DONE)
        HostRuntime.view.careerSnapshot = null
        HostRuntime.view.unlockSummary = null
        SideTasks.resetDueForTest()
    }

    private fun node(
        type: Int,
        level: Int,
        name: String,
        owned: Boolean = false,
        canUnlock: Boolean = false,
        cost: Long = 0L,
        canGoStudy: Boolean = false,
        canGoWork: Boolean = false,
    ) = CareerNode(
        careerType = type,
        careerName = name,
        name = name,
        level = level,
        unlocked = owned,
        promoted = owned,
        canUnlock = canUnlock,
        unlockCost = cost,
        canGoStudy = canGoStudy,
        canGoWork = canGoWork,
    )

    private fun buildTree(
        str: Long,
        intel: Long,
        charm: Long,
        h5Owned: Boolean = false,
        h5Unlockable: Boolean = false,
        h5Cost: Long = 5000L,
        h6Owned: Boolean = false,
        h7Owned: Boolean = false,
        masterOwned: Boolean = false,
        masterUnlockable: Boolean = false,
        masterCost: Long = 50000L,
        extraNodes: List<CareerNode> = emptyList(),
    ): JobTree {
        val cols = mutableListOf(
            CareerColumn(5, careerName = "武术家", nodes = listOf(node(5, 100, "武术家", owned = h5Owned, canUnlock = h5Unlockable, cost = h5Cost))),
            CareerColumn(6, careerName = "梦境旅人", nodes = listOf(node(6, 100, "梦境旅人", owned = h6Owned))),
            CareerColumn(7, careerName = "大明星", nodes = listOf(node(7, 100, "大明星", owned = h7Owned))),
            CareerColumn(8, careerName = "万象宗师", nodes = listOf(node(8, 400, "万象宗师", owned = masterOwned, canUnlock = masterUnlockable, cost = masterCost))),
        )
        if (extraNodes.isNotEmpty()) {
            extraNodes.groupBy { it.careerType }.forEach { (type, list) ->
                cols += CareerColumn(type, careerName = list.first().careerName, nodes = list)
            }
        }
        return JobTree(
            title = "职业树",
            attrs = Attributes(strength = str, intel = intel, charm = charm),
            columns = cols,
        )
    }

    private fun testSnapshot(gold: Int = 60_000, fatigueMin: Int = 0): Snapshot {
        val courses = listOf(
            CourseInfo("力量课", 6101L, Attr.STRENGTH, attrGain = 20, fee = 100, staminaCost = 10, cleanCost = 5, durationMin = 60, durationSec = 3600, canDo = true),
            CourseInfo("智力短课", 6102L, Attr.INTEL, attrGain = 15, fee = 50, staminaCost = 5, cleanCost = 5, durationMin = 30, durationSec = 1800, canDo = true),
            CourseInfo("智力长课", 6103L, Attr.INTEL, attrGain = 60, fee = 200, staminaCost = 15, cleanCost = 10, durationMin = 120, durationSec = 7200, canDo = true),
            CourseInfo("魅力课", 6104L, Attr.CHARM, attrGain = 20, fee = 100, staminaCost = 10, cleanCost = 5, durationMin = 60, durationSec = 3600, canDo = true),
        )
        val jobs = listOf(
            JobInfo(name = "高薪打工", careerType = 1L, subEventType = 6401L, income = 800, incomeKnown = true, points = 100, staminaCost = 10, cleanCost = 10, durationMin = 60, durationSec = 3600, credit = 100, canDo = true),
        )
        return Snapshot(
            gold = gold,
            stamina = 90,
            clean = 90,
            feel = 80,
            fatigueMin = fatigueMin,
            courses = courses,
            jobs = jobs,
            biscuits = 10,
            soap = 10,
        )
    }

    @Test
    fun endToEndCareerFlowHiddenToMasterAutoUnlockAndAutoSwitch() {
        // 先设置初始模式为 preset，再手动切入 career -> 自动保存 career_prev_mode = preset
        assertTrue(HostRuntime.setManualAdvMode("preset"))
        assertTrue(HostRuntime.setManualAdvMode("career"))
        val sp = HostRuntime.settings()!!
        assertEquals("career", SettingKeys.string(sp, SettingKeys.ADV_MODE))
        assertEquals("preset", SettingKeys.string(sp, SettingKeys.CAREER_PREV_MODE))
        val epochAtStart = HostRuntime.modeEpoch.get()

        var masterUnlocked = false
        var currentTree = buildTree(str = 1200, intel = 900, charm = 800)
        val gateway = FakeJobTreeGateway(
            treeProvider = { PetResult.Ok(currentTree) },
            unlockHandler = { type, level ->
                if (type == 8 && level == 400) {
                    masterUnlocked = true
                    currentTree = buildTree(str = 2500, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true, masterOwned = true)
                    PetResult.Ok(UnlockOutcome(0, ""))
                } else {
                    PetResult.Rejected(100, "unexpected")
                }
            },
        )

        var coins = 60_000L
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.ALL_IN_ONE,
            careerAfterDone = "prev",
            careerPrevMode = "preset",
            jobAutoUnlockOn = true,
            jobAutoUnlockScope = JobAutoUnlocker.SCOPE_TARGET,
            goldReserve = 300,
        )
        val alerts = Alerts()
        val view = RunnerView()
        var switchCalls = 0
        val runner = AutoRunner(
            service = service,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = scheduler,
            config = cfg,
            log = {},
            alerts = alerts,
            view = view,
            jobTreeGateway = gateway,
            modeEpoch = epochAtStart,
            onCareerDone = { targetMode, expectedEpoch, reason ->
                switchCalls++
                HostRuntime.autoSwitchFromCareer(targetMode, expectedEpoch, reason)
            },
            readCoinsForUnlock = { coins },
        )

        val executed = ArrayList<Decision>()
        val execStub: (Decision, Snapshot) -> String = { d, _ -> executed += d; "started:${d.kind}:${d.detail}" }

        // 第 1 轮：三隐藏均未拥有，力量最高（1200）→ 学力量课冲刺武术家
        val r1 = runner.runCareerTick(testSnapshot(gold = coins.toInt()), execStub)
        assertEquals("started:STUDY:力量课", r1)
        assertEquals("hidden", view.careerSnapshot?.phase)
        assertEquals("武术家", view.careerSnapshot?.activeName)
        assertEquals("力量", view.careerSnapshot?.activeAttr)

        // 第 2 轮：武术家点亮 → 立刻切换至智力最高的梦境旅人
        currentTree = buildTree(str = 1220, intel = 900, charm = 800, h5Owned = true)
        val r2 = runner.runCareerTick(testSnapshot(gold = coins.toInt()), execStub)
        assertEquals("started:STUDY:智力短课", r2) // 15/30 = 0.5 == 60/120 = 0.5 -> durationMin ASC -> 30m 智力短课
        assertEquals("梦境旅人", view.careerSnapshot?.activeName)

        // 第 3 轮：三隐藏全部拥有，自动无缝切入万象宗师，智力差 10 分 → 防溢出选 30m 智力短课
        currentTree = buildTree(str = 2500, intel = 2490, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true)
        val r3 = runner.runCareerTick(testSnapshot(gold = coins.toInt()), execStub)
        assertEquals("started:STUDY:智力短课", r3)
        assertEquals("master", view.careerSnapshot?.phase)
        assertEquals("万象宗师", view.careerSnapshot?.activeName)

        // 第 4 轮：三属性全满 2500 且万象宗师可解锁 → 自动发 0x9c1d_0(8,400) → 重读确认拥有 → 同轮触发 Completed & 自动切回 preset
        currentTree = buildTree(str = 2500, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true, masterUnlockable = true, masterCost = 50_000L)
        val r4 = runner.runCareerTick(testSnapshot(gold = coins.toInt()), execStub)
        assertEquals("career-done:switched:preset", r4)
        assertTrue(masterUnlocked)
        assertEquals(listOf(8 to 400), gateway.unlockCalls)
        assertEquals(1, switchCalls)
        assertEquals("preset", SettingKeys.string(sp, SettingKeys.ADV_MODE))
        assertEquals(1, daily.jobUnlockCountToday())
        assertEquals(50_000L, daily.jobUnlockSpentToday())
        assertEquals("done", view.careerSnapshot?.phase)
        assertNotNull(HostRuntime.alerts.get(Alerts.CAREER_DONE))
        assertTrue(HostRuntime.alerts.get(Alerts.CAREER_DONE)!!.text.contains("最优排班"))
    }

    @Test
    fun antiClobberGuardSkipsAutoSwitchAfterManualModeChange() {
        assertTrue(HostRuntime.setManualAdvMode("preset"))
        assertTrue(HostRuntime.setManualAdvMode("career"))
        val staleEpoch = HostRuntime.modeEpoch.get()

        // 模拟 tick 执行期间用户手动切换到 auto
        assertTrue(HostRuntime.setOption(SettingKeys.ADV_MODE.key, "auto"))
        assertTrue(HostRuntime.modeEpoch.get() > staleEpoch)

        // 过期的完成回调绝不能把用户的 auto 覆写回 preset
        assertFalse(HostRuntime.autoSwitchFromCareer("preset", staleEpoch, "万象宗师已解锁"))
        assertEquals("auto", SettingKeys.string(HostRuntime.settings()!!, SettingKeys.ADV_MODE))
        assertNull(HostRuntime.alerts.get(Alerts.CAREER_DONE))

        // 即使用户又手动切回 career，旧代号 staleEpoch 依然不能误切新的一轮冲刺
        assertTrue(HostRuntime.setManualAdvMode("career"))
        assertFalse(HostRuntime.autoSwitchFromCareer("preset", staleEpoch, "万象宗师已解锁"))
        assertEquals("career", SettingKeys.string(HostRuntime.settings()!!, SettingKeys.ADV_MODE))
    }

    @Test
    fun unauthorizedNeedUnlockStopsStudyingAndAlertsWithoutSendingUnlockPacket() {
        val tree = buildTree(str = 1500, intel = 900, charm = 800, h5Unlockable = true, h5Cost = 5000L)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.HIDDEN,
            jobAutoUnlockOn = false, // 未授权自动解锁
        )
        val alerts = Alerts()
        val view = RunnerView()
        var executedAny = false
        val runner = AutoRunner(
            service = service,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = scheduler,
            config = cfg,
            log = {},
            alerts = alerts,
            view = view,
            jobTreeGateway = gateway,
            readCoinsForUnlock = { 50_000L },
        )

        val res = runner.runCareerTick(testSnapshot(gold = 50_000)) { _, _ ->
            executedAny = true
            "started"
        }

        assertEquals("career-waiting-manual:5_100", res)
        assertFalse("未授权时必须停学防止属性溢出", executedAny)
        assertTrue("未授权时绝不能发 0x9c1d_0", gateway.unlockCalls.isEmpty())
        assertEquals("waiting_unlock", view.careerSnapshot?.phase)
        val alert = alerts.get(Alerts.CAREER_DONE)
        assertNotNull(alert)
        assertTrue(alert!!.text.contains("武术家"))
        assertTrue(alert.text.contains("手动解锁"))
        assertEquals("career-manual-unlock", scheduler.scheduled.last().second)
    }

    @Test
    fun needUnlockInsufficientCoinsDelegatesToEarnGoldAndSingleCapIdlesSafely() {
        val tree = buildTree(
            str = 2500, intel = 2500, charm = 2500,
            h5Owned = true, h6Owned = true, h7Owned = true,
            masterUnlockable = true, masterCost = 50_000L,
        )
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })

        // 1) 金币不足 → 回退赚钱（AutoGoal.GOLD），快照说明缺口，不发 0x9c1d_0
        val cfgLowGold = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            jobAutoUnlockOn = true,
            goldReserve = 300,
        )
        val view1 = RunnerView()
        val alerts1 = Alerts()
        val runner1 = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgLowGold, log = {}, alerts = alerts1, view = view1,
            jobTreeGateway = gateway, readCoinsForUnlock = { 10_000L },
        )
        var goldDecision: Decision? = null
        val r1 = runner1.runCareerTick(testSnapshot(gold = 10_000)) { d, _ -> goldDecision = d; "gold:${d.kind}" }
        assertEquals("gold:WORK", r1)
        assertEquals(Kind.WORK, goldDecision?.kind)
        assertTrue(gateway.unlockCalls.isEmpty())
        assertTrue(view1.careerSnapshot!!.reason.contains("还差 40300"))

        // 2) 超出单次上限 → 挂提醒并等待 5 分钟，不误切模式、不继续学习
        val cfgCap = cfgLowGold.copy(jobUnlockMaxSingle = 20_000)
        val view2 = RunnerView()
        val alerts2 = Alerts()
        var switched = false
        val runner2 = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgCap, log = {}, alerts = alerts2, view = view2,
            jobTreeGateway = gateway,
            onCareerDone = { _, _, _ -> switched = true; true },
            readCoinsForUnlock = { 80_000L },
        )
        val r2 = runner2.runCareerTick(testSnapshot(gold = 80_000)) { _, _ -> error("上限拦截时不应学习或打工") }
        assertEquals("career-unlock-cap:8_400", r2)
        assertFalse(switched)
        assertTrue(gateway.unlockCalls.isEmpty())
        assertNotNull(alerts2.get(Alerts.CAREER_DONE))
        assertTrue(alerts2.get(Alerts.CAREER_DONE)!!.text.contains("单次上限"))
    }

    @Test
    fun careerAfterDoneNotifyStaysInCareerModeAndAlerts() {
        val tree = buildTree(str = 2500, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true, masterOwned = true)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.ALL_IN_ONE,
            careerAfterDone = "notify",
        )
        val alerts = Alerts()
        val view = RunnerView()
        var switchInvoked = false
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, alerts = alerts, view = view,
            jobTreeGateway = gateway,
            onCareerDone = { _, _, _ -> switchInvoked = true; true },
        )

        val r = runner.runCareerTick(testSnapshot()) { _, _ -> error("完成后仅提醒不应再学习") }
        assertEquals("career-done:notify", r)
        assertFalse(switchInvoked)
        assertEquals("done", view.careerSnapshot?.phase)
        assertTrue(alerts.get(Alerts.CAREER_DONE)?.text?.contains("仅提醒未切模式") == true)
    }

    @Test
    fun crossModeAutoUnlockTriggersOnlyWhenAuthorizedForScopeAll() {
        val normalNode = node(type = 1, level = 200, name = "初级厨师", owned = false, canUnlock = true, cost = 1000L)
        var unlocked = false
        val gateway = FakeJobTreeGateway(
            treeProvider = {
                PetResult.Ok(
                    buildTree(
                        str = 100, intel = 100, charm = 100,
                        extraNodes = listOf(normalNode.copy(unlocked = unlocked, promoted = unlocked, canUnlock = !unlocked)),
                    ),
                )
            },
            unlockHandler = { type, level ->
                if (type == 1 && level == 200) {
                    unlocked = true
                    PetResult.Ok(UnlockOutcome(0, ""))
                } else {
                    PetResult.Rejected(100, "unexpected")
                }
            },
        )

        // 1) jobAutoUnlockOn = false → 结算后与 SideTasks 都不触发
        val cfgOff = RunnerConfig(presetMode = true, jobAutoUnlockOn = false, jobAutoUnlockScope = JobAutoUnlocker.SCOPE_ALL)
        val runnerOff = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgOff, log = {},
            jobTreeGateway = gateway, readCoinsForUnlock = { 10_000L },
        )
        assertNull(runnerOff.maybeAutoUnlockAfterSettle("work", stale = false, abortedEarly = false))
        assertEquals(0, gateway.fetchCalls)
        assertTrue(gateway.unlockCalls.isEmpty())

        // 2) jobAutoUnlockOn = true 但 scope = target 且不在 career 模式（preset 模式）→ 不触发
        val cfgTargetInPreset = RunnerConfig(presetMode = true, jobAutoUnlockOn = true, jobAutoUnlockScope = JobAutoUnlocker.SCOPE_TARGET)
        val runnerTarget = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgTargetInPreset, log = {},
            jobTreeGateway = gateway, readCoinsForUnlock = { 10_000L },
        )
        assertNull(runnerTarget.maybeAutoUnlockAfterSettle("study", stale = false, abortedEarly = false))
        val sideTarget = SideTasks(service, daily, null, cfgTargetInPreset, RunnerView(), Alerts(), {}, jobUnlocker = runnerTarget.jobUnlocker)
        assertNull(sideTarget.runJobUnlock())
        assertEquals(0, gateway.fetchCalls)

        // 3) jobAutoUnlockOn = true 且 scope = all 在 preset 模式：stale/aborted/adventure 不触发，正常 work 结算触发
        val cfgAllInPreset = RunnerConfig(presetMode = true, jobAutoUnlockOn = true, jobAutoUnlockScope = JobAutoUnlocker.SCOPE_ALL)
        val view = RunnerView()
        var statusPushed = ""
        val runnerAll = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgAllInPreset, log = {}, view = view,
            jobTreeGateway = gateway,
            onStatusChanged = { statusPushed = it },
            readCoinsForUnlock = { 10_000L },
        )
        assertNull(runnerAll.maybeAutoUnlockAfterSettle("adventure", stale = false, abortedEarly = false))
        assertNull(runnerAll.maybeAutoUnlockAfterSettle("work", stale = true, abortedEarly = false))
        assertNull(runnerAll.maybeAutoUnlockAfterSettle("work", stale = false, abortedEarly = true))
        assertTrue(gateway.unlockCalls.isEmpty())

        val rep = runnerAll.maybeAutoUnlockAfterSettle("work", stale = false, abortedEarly = false)
        assertNotNull(rep)
        assertTrue(rep!!.anyUnlocked)
        assertEquals(listOf(1 to 200), gateway.unlockCalls)
        assertEquals(1, daily.jobUnlockCountToday())
        assertEquals(1000L, daily.jobUnlockSpentToday())
        assertTrue(statusPushed.contains("初级厨师"))
        assertEquals(100L, view.attrs?.strength)

        // 4) SideTasks 周期性触发（scope = all 在 auto 模式下）
        SideTasks.resetDueForTest()
        unlocked = false
        val normalNode2 = node(type = 2, level = 200, name = "初级画家", owned = false, canUnlock = true, cost = 1200L)
        val gateway2 = FakeJobTreeGateway(
            treeProvider = {
                PetResult.Ok(
                    buildTree(
                        str = 150, intel = 200, charm = 250,
                        extraNodes = listOf(normalNode2.copy(unlocked = unlocked, promoted = unlocked, canUnlock = !unlocked)),
                    ),
                )
            },
            unlockHandler = { type, level ->
                if (type == 2 && level == 200) { unlocked = true; PetResult.Ok(UnlockOutcome(0, "")) }
                else PetResult.Rejected(100, "unexpected")
            },
        )
        val cfgAllAuto = RunnerConfig(
            solverMode = true,
            jobAutoUnlockOn = true,
            jobAutoUnlockScope = JobAutoUnlocker.SCOPE_ALL,
            checkinFoodOn = false, svipGiftOn = false, diaryLikeOn = false, dailyItemOn = false,
            adGiftOn = false, mailClaimOn = false, mailCheckOn = false, attrReadOn = false, expReadOn = false, hiredPollOn = false,
        )
        val sideView = RunnerView()
        var sideNotified = false
        val unlocker2 = JobAutoUnlocker(gateway2, daily, readCoins = { 10_000L })
        val sideAll = SideTasks(service, daily, null, cfgAllAuto, sideView, Alerts(), {}, jobUnlocker = unlocker2) {
            sideNotified = true
        }
        val doneList = sideAll.runDue()
        assertTrue(doneList.any { it.contains("初级画家") })
        assertTrue(sideNotified)
        assertEquals(listOf(2 to 200), gateway2.unlockCalls)
        assertEquals(200L, sideView.attrs?.intel)
        assertEquals(2, sideView.unlockSummary?.todayCount)
    }

    @Test
    fun statusSnapshotSerializesCareerJsonAndPreservesBackwardCompatibility() {
        val view = RunnerView()

        // 1) 非 career 模式、未开自动解锁且无近期解锁活动 → 不输出 career 顶层键（向后兼容）
        val cfgNormal = RunnerConfig(solverMode = true, jobAutoUnlockOn = false)
        assertNull(StatusSnapshot.buildCareerJson(cfgNormal, view, daily, now = 1_000L))

        // 2) career 模式 → 输出完整 career JSON（字段与 CareerPlanner.CareerProgressSnapshot.toJson 对齐）
        val cfgCareer = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.ALL_IN_ONE,
            jobAutoUnlockOn = true,
            jobAutoUnlockScope = JobAutoUnlocker.SCOPE_TARGET,
        )
        daily.addJobUnlockSpend(5000L)
        daily.noteLastJobUnlock("已自动解锁「武术家」（消耗 5000 金币）", 999_000L)
        val plan = CareerPlanner.decide(
            CareerPlanner.Input(
                target = CareerPlanner.CareerTarget.ALL_IN_ONE,
                tree = buildTree(str = 1280, intel = 900, charm = 650, h5Owned = false),
                courses = testSnapshot().courses,
                gold = 10_000,
                goldReserve = 300,
                fatigueMin = 0,
                nowMs = 1_700_000_000_000L,
            ),
        )
        view.careerSnapshot = plan.snapshot

        val careerJson = StatusSnapshot.buildCareerJson(cfgCareer, view, daily, now = 1_700_000_000_000L)
        assertNotNull(careerJson)
        assertEquals(1_700_000_000_000L, careerJson!!.getLong("at"))
        assertEquals("all_in_one", careerJson.getString("target"))
        assertEquals("hidden", careerJson.getString("phase"))
        assertEquals("力量", careerJson.getString("active_attr"))
        assertEquals("武术家", careerJson.getString("active_name"))
        assertEquals(3, careerJson.getJSONArray("hidden").length())
        assertEquals(2500L, careerJson.getJSONObject("master").getLong("goal"))
        val unlockJson = careerJson.getJSONObject("unlock")
        assertTrue(unlockJson.getBoolean("enabled"))
        assertEquals("target", unlockJson.getString("scope"))
        assertEquals(5000L, unlockJson.getLong("today_spent"))
        assertEquals(1, unlockJson.getInt("today_count"))
        assertEquals(999_000L, unlockJson.getLong("last_at"))

        // 3) 整帧 StatusSnapshot.build 包含 career 键与 alerts（含 career_done）
        HostRuntime.daily = daily
        HostRuntime.view.careerSnapshot = plan.snapshot
        HostRuntime.alerts.set(Alerts.CAREER_DONE, "三隐藏已解锁，已自动切换为【最优排班】", Alerts.Level.INFO)
        HostRuntime.runner = AutoRunner(service, daily, null, null, scheduler, cfgCareer, {}, HostRuntime.alerts, HostRuntime.view)
        val full = JSONObject(StatusSnapshot.build(HostRuntime, nextWakeAt = 1234L, netBadAt = 0L))
        assertEquals(StatusSnapshot.VERSION, full.getInt("v"))
        assertEquals("career", full.getJSONObject("config").getString("mode"))
        assertTrue(full.has("career"))
        val extracted = KeepAliveService.extractCareerAlert(full.toString())
        assertNotNull(extracted)
        assertEquals("开职业完成 · 已自动切换模式", KeepAliveService.careerNotificationTitle(extracted!!.second))
    }

    @Test
    fun runnerConfigFromPrefsCfgCheckAndDiagnosticsSupportCareerFields() {
        val prefs = mapOf<String, Any?>(
            SettingKeys.ADV_MODE.key to "career",
            SettingKeys.CAREER_TARGET.key to "master",
            SettingKeys.CAREER_AFTER_DONE.key to "preset",
            SettingKeys.CAREER_PREV_MODE.key to "auto",
            SettingKeys.CAREER_HIDDEN_PUSH_TIRED.key to true,
            SettingKeys.JOB_AUTO_UNLOCK_ON.key to true,
            SettingKeys.JOB_AUTO_UNLOCK_SCOPE.key to "all",
            SettingKeys.JOB_UNLOCK_MAX_SINGLE.key to 10_000,
            SettingKeys.JOB_UNLOCK_MAX_DAILY.key to 50_000,
        )
        val cfg = RunnerConfig.fromPrefs(MapPrefs(prefs))
        assertEquals("career", cfg.mode)
        assertTrue(cfg.careerMode)
        assertEquals(CareerPlanner.CareerTarget.MASTER, cfg.careerTarget)
        assertEquals("preset", cfg.careerAfterDone)
        assertEquals("auto", cfg.careerPrevMode)
        assertTrue(cfg.careerHiddenPushTired)
        assertTrue(cfg.jobAutoUnlockOn)
        assertEquals("all", cfg.jobAutoUnlockScope)
        assertEquals(10_000, cfg.jobUnlockMaxSingle)
        assertEquals(50_000, cfg.jobUnlockMaxDaily)
        assertEquals("开职业", HostRuntime.advModeCn("career"))

        // CfgCheck 能精确检测出 career/unlock 配置不一致
        val ok = CfgCheck.compare(prefs, prefs, cfg, 1L)
        assertTrue(ok.ok)
        val mismatch = CfgCheck.compare(prefs, prefs, cfg.copy(jobAutoUnlockOn = false), 1L)
        assertFalse(mismatch.ok)
        assertTrue(mismatch.runnerVsDisk.any { it.contains("职业自动解锁=关") })

        // Diagnostics 包含开职业与自动解锁段落
        val diag = RunnerDiagnostics.render(
            config = cfg,
            daily = daily,
            planner = DayPlanner(targetAttr = Attr.STRENGTH),
            scheduleActive = false,
            schedule = Schedule(),
            scheduleStatus = "",
            snapshot = null,
            stage = 2L,
            careerSnapshot = null,
            unlockSummary = CareerPlanner.UnlockSummary(enabled = true, scope = "all", todaySpent = 1000L, todayCount = 1),
        )
        assertTrue(diag.contains("【开职业与自动解锁】"))
        assertTrue(diag.contains("万象宗师"))
        assertTrue(diag.contains("今日已解锁=1次/花1000金币"))
    }

    @Test
    fun unverifiedUnlockMarksPendingAndNeverResendsImmediately() {
        val tree = buildTree(
            str = 2500, intel = 2500, charm = 2500,
            h5Owned = true, h6Owned = true, h7Owned = true,
            masterUnlockable = true, masterCost = 50_000L,
        )
        val gateway = FakeJobTreeGateway(
            treeProvider = { PetResult.Ok(tree) },
            unlockHandler = { _, _ -> PetResult.Unverified("写回包超时") },
        )
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            jobAutoUnlockOn = true,
            goldReserve = 300,
        )
        val view = RunnerView()
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, view = view,
            jobTreeGateway = gateway, readCoinsForUnlock = { 80_000L },
        )

        // 第 1 轮：发 1 次写包返回 Unverified -> 标记 pending，等 60s 重读
        val r1 = runner.runCareerTick(testSnapshot(gold = 80_000)) { _, _ -> error("待确认时不应继续学习") }
        assertEquals("career-unlock-pending:8_400", r1)
        assertEquals(1, gateway.unlockCalls.size)
        assertTrue("8_400" in daily.jobUnlockPending())
        assertEquals("career-unlock-verify", scheduler.scheduled.last().second)

        // 第 2 轮（仍在 10 分钟 pending 窗口内）：绝不重发 0x9c1d_0
        val r2 = runner.runCareerTick(testSnapshot(gold = 80_000)) { _, _ -> error("待确认时不应继续学习") }
        assertEquals("career-unlock-pending:8_400", r2)
        assertEquals("10分钟内绝不能重发写包", 1, gateway.unlockCalls.size)
    }

    @Test
    fun treeReadFailureRetriesWithoutFalselyCompleting() {
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Transport("超时") })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.ALL_IN_ONE,
            careerAfterDone = "preset",
        )
        var switched = false
        val view = RunnerView()
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, view = view,
            jobTreeGateway = gateway,
            onCareerDone = { _, _, _ -> switched = true; true },
        )

        val res = runner.runCareerTick(testSnapshot()) { _, _ -> error("读树失败不应派单") }
        assertTrue(res.startsWith("career-retry:"))
        assertFalse("读树失败绝不可误判完成或切模式", switched)
        assertEquals("error", view.careerSnapshot?.phase)
        assertEquals("career-retry", scheduler.scheduled.last().second)
    }
}

package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.hook.cmd.CmdContext
import io.github.juwanhwang.autoqqpet.hook.cmd.CoreCommands
import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoGoal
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
import io.github.juwanhwang.autoqqpet.pet.AdventureInfo
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CareerNodeDetail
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
        HostRuntime.view.attrsAt = 0L
        HostRuntime.view.jobTree = null
        HostRuntime.view.jobTreeAt = 0L
        HostRuntime.view.jobTreeOwner = ""
        HostRuntime.selfUin = null
        HostRuntime.resetCareerPreviewThrottleForTest()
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
        HostRuntime.view.jobTree = null
        HostRuntime.view.jobTreeAt = 0L
        HostRuntime.view.jobTreeOwner = ""
        HostRuntime.selfUin = null
        HostRuntime.resetCareerPreviewThrottleForTest()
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

    // ==================== 问题 1（卡「等待读取职业树」）回归测试 ====================

    @Test
    fun busyEarlyExitEnsureCareerPreviewPopulatesTreeAndRespectsBackoff() {
        var shouldFail = true
        val tree = buildTree(str = 1400, intel = 900, charm = 800)
        val gateway = FakeJobTreeGateway(
            treeProvider = { if (shouldFail) PetResult.Transport("timeout") else PetResult.Ok(tree) },
        )
        val cfg = RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.HIDDEN, jobAutoUnlockOn = false)
        val view = RunnerView()
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, view = view,
            jobTreeGateway = gateway,
        )

        // 1) 读树失败后进入 60s 退避，不反复刷包
        assertFalse(runner.ensureCareerPreviewIfNeeded(nowMs = 100_000L))
        assertEquals(1, gateway.fetchCalls)
        assertFalse(runner.ensureCareerPreviewIfNeeded(nowMs = 120_000L))
        assertEquals(1, gateway.fetchCalls)

        // 2) 满 60s 后重试成功 → 自动填充 jobTree 与 careerSnapshot，绝不发写包
        shouldFail = false
        assertTrue(runner.ensureCareerPreviewIfNeeded(nowMs = 165_000L))
        assertEquals(2, gateway.fetchCalls)
        assertTrue(gateway.unlockCalls.isEmpty())
        assertNotNull(view.jobTree)
        assertEquals("hidden", view.careerSnapshot?.phase)
        assertEquals("武术家", view.careerSnapshot?.activeName)
        assertEquals(3, view.careerSnapshot?.hidden?.size)
    }

    @Test
    fun refreshCommandReadsJobTreeWhenAutoDisabledAndUnlockDisabled() {
        HostRuntime.daily = daily
        HostRuntime.autoEnabled = false
        assertTrue(HostRuntime.setManualAdvMode("career"))
        assertTrue(HostRuntime.setOption(SettingKeys.CAREER_TARGET.key, "hidden"))
        assertTrue(HostRuntime.setOption(SettingKeys.JOB_AUTO_UNLOCK_ON.key, "false"))

        val tree = buildTree(str = 1350, intel = 1100, charm = 950, h6Owned = true)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val intent = Intent().putExtra("action", "refresh")

        CoreCommands.handleRefresh(CmdContext(intent), gatewayOverride = gateway)

        assertEquals(1, gateway.fetchCalls)
        assertTrue("未授权绝不发解锁包", gateway.unlockCalls.isEmpty())
        assertNotNull(HostRuntime.view.jobTree)
        val snap = HostRuntime.view.careerSnapshot
        assertNotNull(snap)
        assertEquals("hidden", snap!!.target)
        assertEquals("hidden", snap.phase)
        assertEquals("武术家", snap.activeName)
        assertEquals(3, snap.hidden.size)
        assertTrue(snap.hidden.first { it.type == 6 }.unlocked)
    }

    @Test
    fun sideTasksReadAttrsReusesJobTreePacketToPopulateCareerSnapshot() {
        val tree = buildTree(str = 1500, intel = 1200, charm = 1100)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.ALL_IN_ONE)
        val view = RunnerView()
        val side = SideTasks(service, daily, null, cfg, view, Alerts(), {}, jobTreeGateway = gateway)

        side.readAttrs()

        assertEquals(1, gateway.fetchCalls)
        assertNotNull(view.jobTree)
        assertEquals(1500L, view.attrs?.strength)
        assertNotNull(view.careerSnapshot)
        assertEquals("武术家", view.careerSnapshot?.activeName)
        assertEquals(3, view.careerSnapshot?.hidden?.size)
    }

    @Test
    fun switchingCareerTargetImmediatelyRecomputesCareerSnapshotFromCachedTree() {
        HostRuntime.daily = daily
        HostRuntime.service = service
        HostRuntime.scheduler = scheduler
        assertTrue(HostRuntime.setManualAdvMode("career"))
        assertTrue(HostRuntime.setOption(SettingKeys.CAREER_TARGET.key, "hidden"))
        HostRuntime.rebuildRunner()

        val tree = buildTree(str = 1500, intel = 1800, charm = 1200, h5Owned = true)
        HostRuntime.view.noteJobTree(tree, atMs = 2_000_000L)
        assertTrue(HostRuntime.rebuildCareerPreviewFromCache())
        assertEquals("hidden", HostRuntime.view.careerSnapshot?.target)
        assertEquals("hidden", HostRuntime.view.careerSnapshot?.phase)
        assertEquals("梦境旅人", HostRuntime.view.careerSnapshot?.activeName)

        // 切到万象宗师：零发包即时重算 target/phase
        val oldEpoch = HostRuntime.modeEpoch.get()
        assertTrue(HostRuntime.setOption(SettingKeys.CAREER_TARGET.key, "master"))
        HostRuntime.rebuildRunner()
        assertFalse(HostRuntime.autoSwitchFromCareer("auto", oldEpoch, "三隐藏已全部解锁"))
        assertTrue(CoreCommands.refreshCareerPreviewAfterSetOpt(SettingKeys.CAREER_TARGET.key))
        assertEquals("master", HostRuntime.view.careerSnapshot?.target)
        assertEquals("master", HostRuntime.view.careerSnapshot?.phase)
        assertEquals("万象宗师", HostRuntime.view.careerSnapshot?.activeName)
        assertEquals("智力", HostRuntime.view.careerSnapshot?.activeAttr)
    }

    @Test
    fun statusSnapshotFallbackNeverBorrowsStaleAttrsAtAndUsesMasterPhaseOrCachedTree() {
        val cfgMaster = RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.MASTER)
        val view = RunnerView()
        view.attrs = Attributes(strength = 1200, intel = 1300, charm = 1400)
        view.attrsAt = 1_000_000L // 6 分钟前的三属性读取时间

        // 1) 无 careerSnapshot 也无 jobTree：at 必须为 0（不冒充 6 分钟前），phase 必须按 MASTER 映射为 "master"
        val fallbackJson = StatusSnapshot.buildCareerJson(cfgMaster, view, daily, now = 1_360_000L)!!
        assertEquals(0L, fallbackJson.getLong("at"))
        assertEquals("master", fallbackJson.getString("target"))
        assertEquals("master", fallbackJson.getString("phase"))
        assertEquals("等待读取职业树", fallbackJson.getString("reason"))

        // 2) 一旦 view.jobTree 存在（即使 careerSnapshot 仍为 null），零发包直接生成完整预览快照
        view.noteJobTree(buildTree(str = 2400, intel = 2100, charm = 2500), atMs = 1_350_000L)
        val builtFromTree = StatusSnapshot.buildCareerJson(cfgMaster, view, daily, now = 1_360_000L)!!
        assertEquals(1_350_000L, builtFromTree.getLong("at"))
        assertEquals("master", builtFromTree.getString("phase"))
        assertEquals("力量", builtFromTree.getString("active_attr"))
        assertFalse(builtFromTree.getString("reason").contains("等待读取职业树"))
        assertEquals(3, builtFromTree.getJSONArray("hidden").length())
    }

    // ==================== 问题 2（开万象宗师一直「稍作休息」）回归测试 ====================

    @Test
    fun unauthorizedNeedUnlockWithLowGoldEarnsGoldFirstThenWaitsWhenSufficient() {
        val tree = buildTree(
            str = 2500, intel = 2500, charm = 2500,
            h5Owned = true, h6Owned = true, h7Owned = true,
            masterUnlockable = true, masterCost = 80_000L,
        )
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            jobAutoUnlockOn = false, // 默认关！
            goldReserve = 300,
        )
        val view = RunnerView()
        val alerts = Alerts()
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, alerts = alerts, view = view,
            jobTreeGateway = gateway,
        )

        // 1) 金币不足 80,000 + 300 → 即使未开自动解锁，也必须先赚钱攒金币，不卡「稍作休息」也不发解锁包
        var earnedDecision: Decision? = null
        val rEarn = runner.runCareerTickAt(testSnapshot(gold = 10_000), minuteOfDayOverride = 12 * 60) { d, _ ->
            earnedDecision = d
            "earn:${d.kind}"
        }
        assertEquals("earn:WORK", rEarn)
        assertEquals(Kind.WORK, earnedDecision?.kind)
        assertTrue("未授权绝不能发 0x9c1d_0", gateway.unlockCalls.isEmpty())
        assertTrue(view.careerSnapshot!!.reason.contains("还差 70300"))

        // 2) 金币攒够 85,000 后，因 jobAutoUnlockOn=false → 停止学习并清晰提醒手动解锁，依然绝不发 0x9c1d_0
        val rWait = runner.runCareerTickAt(testSnapshot(gold = 85_000), minuteOfDayOverride = 12 * 60) { _, _ ->
            error("金币足够且未授权时应停学等手动解锁")
        }
        assertEquals("career-waiting-manual:8_400", rWait)
        assertTrue(gateway.unlockCalls.isEmpty())
        assertEquals("waiting_unlock", view.careerSnapshot?.phase)
        assertTrue(alerts.get(Alerts.CAREER_DONE)?.text?.contains("手动解锁") == true)
    }

    @Test
    fun masterAt2500NotUnlockableAdvancesPrereqWhenAuthorizedAndWaitsPreciselyWhenOff() {
        var h5Unlocked = false
        var masterUnlocked = false
        val gateway = FakeJobTreeGateway(
            treeProvider = {
                PetResult.Ok(
                    buildTree(
                        str = 2500, intel = 2500, charm = 2500,
                        h5Owned = h5Unlocked, h5Unlockable = !h5Unlocked, h5Cost = 5_000L,
                        h6Owned = true, h7Owned = true,
                        masterOwned = masterUnlocked, masterUnlockable = h5Unlocked && !masterUnlocked, masterCost = 80_000L,
                    ),
                )
            },
            unlockHandler = { type, level ->
                when (type to level) {
                    5 to 100 -> { h5Unlocked = true; PetResult.Ok(UnlockOutcome(0, "")) }
                    8 to 400 -> { masterUnlocked = true; PetResult.Ok(UnlockOutcome(0, "")) }
                    else -> PetResult.Rejected(100, "unexpected")
                }
            },
        )

        // 1) jobAutoUnlockOn = false → 不发写包，精确提示需先解锁前置「武术家」
        val cfgOff = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            jobAutoUnlockOn = false,
            goldReserve = 300,
        )
        val viewOff = RunnerView()
        val runnerOff = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgOff, log = {}, view = viewOff,
            jobTreeGateway = gateway,
        )
        val rOff = runnerOff.runCareerTickAt(testSnapshot(gold = 100_000), minuteOfDayOverride = 12 * 60) { _, _ ->
            error("未授权不应派单")
        }
        assertEquals("career-waiting-manual:8_400", rOff)
        assertTrue(gateway.unlockCalls.isEmpty())
        assertTrue(viewOff.careerSnapshot!!.reason.contains("武术家"))

        // 2) jobAutoUnlockOn = true → 同一轮先解锁前置武术家 5_100，再重读确认万象宗师 8_400 可解锁并直接完成
        val cfgOn = cfgOff.copy(jobAutoUnlockOn = true, careerAfterDone = "notify")
        val viewOn = RunnerView()
        var coins = 100_000L
        val runnerOn = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgOn, log = {}, view = viewOn,
            jobTreeGateway = gateway,
            readCoinsForUnlock = { coins },
        )
        val rOn = runnerOn.runCareerTickAt(testSnapshot(gold = coins.toInt()), minuteOfDayOverride = 12 * 60) { _, _ ->
            error("连解锁完成后不应派学/工")
        }
        assertEquals("career-done:notify", rOn)
        assertEquals(listOf(5 to 100, 8 to 400), gateway.unlockCalls)
        assertTrue(h5Unlocked && masterUnlocked)
        assertEquals("done", viewOn.careerSnapshot?.phase)
    }

    @Test
    fun masterEarnGoldFallbackDispatchesColdStartAdventureAt10PercentFatigueWithNoSamples() {
        val tree = buildTree(str = 2300, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            studyBrake = "no10",
            careerHiddenPushTired = true, // 万象阶段仍严格遵守 studyBrake
            goldReserve = 300,
        )
        val view = RunnerView()
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, view = view,
            jobTreeGateway = gateway,
        )

        // 真实痛点复现：fatigueMin=720 (10% 档) + 低薪岗位目录折后仅 8 金(< 补给成本 40，OptimalPlanner 剪枝净亏) + 冒险目录不报金币且无学习样本
        val snap = Snapshot(
            gold = 2_000,
            stamina = 80,
            clean = 80,
            feel = 90,
            fatigueMin = 720,
            courses = testSnapshot().courses,
            jobs = listOf(
                JobInfo("低薪岗位", careerType = 1L, subEventType = 6401L, income = 8, incomeKnown = true, points = 10, staminaCost = 20, cleanCost = 20, durationMin = 60, durationSec = 3600, credit = 10, canDo = true),
            ),
            adventures = listOf(
                AdventureInfo("附近走走", subEventType = 6701L, income = 0, incomeKnown = false, attr = Attr.NONE, attrGain = 0, points = 0, staminaCost = 2, cleanCost = 2, durationMin = 1, durationSec = 45, canDo = true),
            ),
            biscuits = 10,
            soap = 10,
            adventureLeft = 50,
            advGoldCapped = false,
        )

        var picked: Decision? = null
        val res = runner.runCareerTickAt(snap, minuteOfDayOverride = 12 * 60) { d, _ ->
            picked = d
            "dispatched:${d.kind}:${d.detail}"
        }

        assertEquals("dispatched:ADVENTURE:附近走走", res)
        assertEquals(Kind.ADVENTURE, picked?.kind)
        assertEquals("附近走走", picked?.detail)
        assertTrue(picked?.reason?.contains("冒险冷启动兜底") == true)
    }

    @Test
    fun masterEarnGoldFallbackUsesDayPlannerWorkWhenAdvCappedAndSyncsRealReasonAtMidnight() {
        val tree = buildTree(str = 2300, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            studyBrake = "no10",
            goldReserve = 300,
        )
        val view = RunnerView()
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, view = view,
            jobTreeGateway = gateway,
        )

        val snapAdvCapped = Snapshot(
            gold = 2_000,
            stamina = 80,
            clean = 80,
            feel = 90,
            fatigueMin = 720,
            courses = testSnapshot().courses,
            jobs = listOf(
                JobInfo("普通打工", careerType = 1L, subEventType = 6401L, income = 8, incomeKnown = true, points = 100, staminaCost = 20, cleanCost = 20, durationMin = 60, durationSec = 3600, credit = 100, canDo = true),
            ),
            adventures = listOf(
                AdventureInfo("附近走走", subEventType = 6701L, income = 0, incomeKnown = false, attr = Attr.NONE, attrGain = 0, points = 0, staminaCost = 2, cleanCost = 2, durationMin = 1, durationSec = 45, canDo = true),
            ),
            biscuits = 10,
            soap = 10,
            adventureLeft = 50,
            advGoldCapped = true,
        )

        // 1) 非午夜截断窗口内且冒险已封顶 → OptimalPlanner 剪枝净亏后，回退 DayPlanner 派出打工而非 IDLE
        var dayPicked: Decision? = null
        val rDay = runner.runCareerTickAt(snapAdvCapped, minuteOfDayOverride = 12 * 60) { d, _ ->
            dayPicked = d
            "dispatched:${d.kind}"
        }
        assertEquals("dispatched:WORK", rDay)
        assertEquals(Kind.WORK, dayPicked?.kind)
        assertTrue(dayPicked?.reason?.contains("打工/冒险兜底") == true)

        // 2) 临近零点（23:57）无可行动作 → 真实 IDLE 并把原因同步写入 careerSnapshot.reason
        var midnightPicked: Decision? = null
        val rMidnight = runner.runCareerTickAt(snapAdvCapped, minuteOfDayOverride = 23 * 60 + 57) { d, _ ->
            midnightPicked = d
            "idle:${d.reason}"
        }
        assertTrue(rMidnight.startsWith("idle:"))
        assertEquals(Kind.IDLE, midnightPicked?.kind)
        assertTrue(view.careerSnapshot!!.reason.contains("临近零点"))
    }

    @Test
    fun careerPreCareDispatchesFeedAndOnCareerDoneFalseStillArmsWakeup() {
        val tree = buildTree(str = 2400, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            goldReserve = 300,
        )
        val view = RunnerView()
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, view = view,
            jobTreeGateway = gateway,
        )

        // 1) 课程全部因体力 32 < 课耗 36 标 canDo=false → 派 Kind.FEED 预补给而非 60s RetryRead
        val careSnap = Snapshot(
            gold = 5_000,
            stamina = 32,
            clean = 80,
            feel = 90,
            fatigueMin = 0,
            courses = listOf(
                CourseInfo("高耗力量课", 6101L, Attr.STRENGTH, attrGain = 40, fee = 100, staminaCost = 36, cleanCost = 10, durationMin = 60, durationSec = 3600, canDo = false),
            ),
            jobs = testSnapshot().jobs,
            biscuits = 10,
            soap = 10,
        )
        var careDecision: Decision? = null
        val rCare = runner.runCareerTickAt(careSnap, minuteOfDayOverride = 12 * 60) { d, _ ->
            careDecision = d
            "care:${d.kind}"
        }
        assertEquals("care:FEED", rCare)
        assertEquals(Kind.FEED, careDecision?.kind)

        // 2) onCareerDone 返回 false 时仍必须排唤醒（防漏 arm 丢唤醒）
        val doneTree = buildTree(str = 2500, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true, masterOwned = true)
        val doneGateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(doneTree) })
        val doneRunner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg.copy(careerAfterDone = "preset"), log = {}, view = RunnerView(),
            jobTreeGateway = doneGateway,
            onCareerDone = { _, _, _ -> false },
        )
        val beforeCount = scheduler.scheduled.size
        val rSkip = doneRunner.runCareerTick(testSnapshot()) { _, _ -> error("完成态不应派单") }
        assertEquals("career-done:skipped", rSkip)
        assertEquals(beforeCount + 1, scheduler.scheduled.size)
        assertEquals("career-done-skip", scheduler.scheduled.last().second)
    }

    @Test
    fun noSoapNeedPreCareAndBathNoRiseNeverLoopAt5Seconds() {
        val tree = buildTree(str = 2400, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })

        // 1) 无香皂且关闭自动补货：clean=32 < 课耗 36 → 不返回 Kind.BATH，走 60s RetryRead 避免 5s 死循环
        val cfgNoBuy = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            autoBuySupplies = false,
            goldReserve = 300,
        )
        val view1 = RunnerView()
        val runner1 = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgNoBuy, log = {}, view = view1,
            jobTreeGateway = gateway,
        )
        val cleanBlockedSnap = Snapshot(
            gold = 5_000,
            stamina = 80,
            clean = 32,
            feel = 90,
            fatigueMin = 0,
            courses = listOf(
                CourseInfo("高清洁耗课", 6101L, Attr.STRENGTH, attrGain = 40, fee = 100, staminaCost = 10, cleanCost = 36, durationMin = 60, durationSec = 3600, canDo = false),
            ),
            jobs = testSnapshot().jobs,
            biscuits = 10,
            soap = 0,
        )
        assertFalse(runner1.canBathNow(cleanBlockedSnap))
        val rNoSoap = runner1.runCareerTickAt(cleanBlockedSnap, minuteOfDayOverride = 12 * 60) { _, _ ->
            error("无香皂且不开自动补货时绝不能派 Kind.BATH")
        }
        assertTrue(rNoSoap.startsWith("career-retry:"))
        assertEquals("career-retry", scheduler.scheduled.last().second)

        // 2) 开启自动补货但无香皂且购买未成功（CareManager.bath 返回 true 且清洁度仍 32）→ 不得 arm 5s，改 60s career-precare-wait
        val cfgBuy = cfgNoBuy.copy(autoBuySupplies = true)
        val view2 = RunnerView()
        val runner2 = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgBuy, log = {}, view = view2,
            jobTreeGateway = gateway,
        )
        view2.careerSnapshot = CareerPlanner.buildProgressSnapshot(tree, CareerPlanner.CareerTarget.MASTER)
        val rNoRise = runner2.executeBathAction(
            snap = cleanBlockedSnap,
            bathFn = { true },
            readCleanAfter = { 32.0 },
        )
        assertEquals("care-bath-no-rise", rNoRise)
        assertEquals("career-precare-wait", scheduler.scheduled.last().second)
        assertTrue(view2.careerSnapshot!!.reason.contains("无香皂或清洁未上涨"))

        // 3) 清洁度确实上涨（32→42）时正常 5s 后继续选课
        val rRose = runner2.executeBathAction(
            snap = cleanBlockedSnap,
            bathFn = { true },
            readCleanAfter = { 42.0 },
        )
        assertEquals("care-bath", rRose)
        assertEquals("after-bath", scheduler.scheduled.last().second)
    }

    @Test
    fun multiAccountSwitchIsolatesJobTreeAndCareerSnapshotByOwner() {
        HostRuntime.daily = daily
        HostRuntime.selfUin = "10001"
        assertTrue(HostRuntime.setManualAdvMode("career"))
        assertTrue(HostRuntime.setOption(SettingKeys.CAREER_TARGET.key, "hidden"))

        val treeA = buildTree(str = 1800, intel = 900, charm = 800, h5Owned = true)
        val treeB = buildTree(str = 300, intel = 400, charm = 950, h5Owned = false)
        val gwA = FakeJobTreeGateway(treeProvider = { PetResult.Ok(treeA) })
        val gwB = FakeJobTreeGateway(treeProvider = { PetResult.Ok(treeB) })

        // 账号 A 拉取并缓存职业树
        assertTrue(HostRuntime.refreshCareerPreview(forceFetch = false, sync = true, pushStatus = false, gatewayOverride = gwA))
        assertEquals("10001", HostRuntime.view.jobTreeOwner)
        assertEquals("梦境旅人", HostRuntime.view.careerSnapshot?.activeName)

        // 切换到账号 B：StatusSnapshot 绝不泄漏账号 A 的旧进度
        val cfgHidden = RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.HIDDEN)
        val snapForB = StatusSnapshot.buildCareerJson(cfgHidden, HostRuntime.view, daily, now = 2_000_000L, currentOwner = "20002")!!
        assertEquals(0L, snapForB.getLong("at"))
        assertEquals("等待读取职业树", snapForB.getString("reason"))
        assertEquals(0, snapForB.getJSONArray("hidden").length())

        // 账号 B 调 rebuildCareerPreviewFromCache 清空 A 残留并回 false；随即 refreshCareerPreview 不受 A 的 15s 节流拦截，立即拉取 B 树
        HostRuntime.selfUin = "20002"
        assertFalse(HostRuntime.rebuildCareerPreviewFromCache())
        assertNull(HostRuntime.view.jobTree)
        assertNull(HostRuntime.view.careerSnapshot)

        assertTrue(HostRuntime.refreshCareerPreview(forceFetch = false, sync = true, pushStatus = false, gatewayOverride = gwB))
        assertEquals(1, gwB.fetchCalls)
        assertEquals("20002", HostRuntime.view.jobTreeOwner)
        assertEquals("大明星", HostRuntime.view.careerSnapshot?.activeName)
    }

    @Test
    fun coldStartAdventureFiltersOutUnfeedableHighCostAdventureAndPicksFeasibleOne() {
        val tree = buildTree(str = 2300, intel = 2500, charm = 2500, h5Owned = true, h6Owned = true, h7Owned = true)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val cfg = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            studyBrake = "no10",
            autoBuySupplies = false,
            goldReserve = 300,
        )
        val runner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfg, log = {}, view = RunnerView(),
            jobTreeGateway = gateway,
        )

        // stamina=5 且 feedBlocked=true（且无饼干不开自动购买）：高耗冒险(20体力, 45s)必须被过滤，改选低耗冒险(2体力, 60s)
        val snap = Snapshot(
            gold = 2_000,
            stamina = 5,
            clean = 80,
            feel = 90,
            fatigueMin = 720,
            courses = testSnapshot().courses,
            jobs = listOf(
                JobInfo("低薪岗位", careerType = 1L, subEventType = 6401L, income = 8, incomeKnown = true, points = 10, staminaCost = 20, cleanCost = 20, durationMin = 60, durationSec = 3600, credit = 10, canDo = true),
            ),
            adventures = listOf(
                AdventureInfo("高耗短冒险", subEventType = 6701L, income = 0, incomeKnown = false, attr = Attr.NONE, attrGain = 0, points = 0, staminaCost = 20, cleanCost = 2, durationMin = 1, durationSec = 45, canDo = true),
                AdventureInfo("轻量走走", subEventType = 6702L, income = 0, incomeKnown = false, attr = Attr.NONE, attrGain = 0, points = 0, staminaCost = 2, cleanCost = 2, durationMin = 1, durationSec = 60, canDo = true),
            ),
            biscuits = 0,
            soap = 10,
            adventureLeft = 50,
            advGoldCapped = false,
            feedBlocked = true,
        )
        val dec = runner.resolveCareerEarnGoldDecision(snap, "停课赚钱", minuteOfDayOverride = 12 * 60)
        assertEquals(Kind.ADVENTURE, dec.kind)
        assertEquals("轻量走走", dec.detail)

        // 若所有冒险都超当前体力且不可喂食 → 不得强派不可执行冒险
        val snapOnlyHigh = snap.copy(adventures = listOf(snap.adventures.first()))
        val decOnlyHigh = runner.resolveCareerEarnGoldDecision(snapOnlyHigh, "停课赚钱", minuteOfDayOverride = 12 * 60)
        assertEquals(Kind.IDLE, decOnlyHigh.kind)
    }

    @Test
    fun asyncPreviewSkipsSnapshotWriteAfterLeavingCareerAndPrereqCapLoopArms60sContinue() {
        // 1) refreshCareerPreview 拉树途中切出 career 模式 → 只缓存 jobTree，不覆写 careerSnapshot
        HostRuntime.daily = daily
        HostRuntime.selfUin = "30003"
        assertTrue(HostRuntime.setManualAdvMode("career"))
        HostRuntime.view.careerSnapshot = null
        val tree = buildTree(str = 1200, intel = 900, charm = 800)
        val midFlightSwitchGw = FakeJobTreeGateway(
            treeProvider = {
                HostRuntime.setManualAdvMode("preset")
                PetResult.Ok(tree)
            },
        )
        assertFalse(HostRuntime.refreshCareerPreview(forceFetch = true, sync = true, pushStatus = false, gatewayOverride = midFlightSwitchGw))
        assertNotNull(HostRuntime.view.jobTree)
        assertNull("切出 career 模式后不得覆写 careerSnapshot", HostRuntime.view.careerSnapshot)

        // 2) 万象宗师前置连解锁满 MAX_UNLOCKS_PER_RUN (3) 后仍有第 4 个可解锁前置 → 60s 续跑，不误弹手动解锁告警
        val unlockedKeys = HashSet<String>()
        val extraPrereqs = listOf(
            node(1, 100, "前置1", owned = false, canUnlock = true, cost = 1000),
            node(2, 100, "前置2", owned = false, canUnlock = true, cost = 1000),
            node(3, 100, "前置3", owned = false, canUnlock = true, cost = 1000),
            node(4, 100, "前置4", owned = false, canUnlock = true, cost = 1000),
        )
        val capGw = FakeJobTreeGateway(
            treeProvider = {
                val dynExtras = extraPrereqs.map { n ->
                    val own = n.nodeKey in unlockedKeys
                    n.copy(unlocked = own, promoted = own, canUnlock = !own)
                }
                PetResult.Ok(
                    buildTree(
                        str = 2500, intel = 2500, charm = 2500,
                        h5Owned = true, h6Owned = true, h7Owned = true,
                        masterOwned = false, masterUnlockable = false, masterCost = 80_000L,
                        extraNodes = dynExtras,
                    ),
                )
            },
            unlockHandler = { t, l ->
                unlockedKeys += "${t}_${l}"
                PetResult.Ok(UnlockOutcome(0, ""))
            },
        )
        val cfgAll = RunnerConfig(
            careerMode = true,
            careerTarget = CareerPlanner.CareerTarget.MASTER,
            jobAutoUnlockOn = true,
            jobAutoUnlockScope = JobAutoUnlocker.SCOPE_ALL,
            goldReserve = 300,
        )
        val capAlerts = Alerts()
        val capView = RunnerView()
        val capRunner = AutoRunner(
            service = service, daily = daily, friends = null, policy = null,
            scheduler = scheduler, config = cfgAll, log = {}, alerts = capAlerts, view = capView,
            jobTreeGateway = capGw,
            readCoinsForUnlock = { 200_000L },
        )
        val res = capRunner.runCareerTickAt(testSnapshot(gold = 200_000), minuteOfDayOverride = 12 * 60) { _, _ ->
            error("满单轮上限应等 60s 续跑而非派学/工")
        }
        assertEquals(3, capGw.unlockCalls.size)
        assertEquals("career-unlock-cap-loop:4_100", res)
        assertEquals("career-unlock-next", scheduler.scheduled.last().second)
        assertNull("不应误弹手动解锁告警", capAlerts.get(Alerts.CAREER_DONE))
    }

    @Test fun settleUsesActualFirstTierAndDefersOnlyThisOwnersPeriodicCheck() {
        var owner = "a:pet1"
        val store = DailyStore(app) { owner }
        var owned = false
        val gateway = FakeJobTreeGateway(
            treeProvider = {
                val tree = buildTree(1100, 1200, 1300)
                val hidden = node(5, 200, "武术家", owned, !owned, 200L)
                PetResult.Ok(tree.copy(columns = tree.columns.map {
                    if (it.careerType == 5) it.copy(nodes = listOf(hidden)) else it
                }))
            },
            unlockHandler = { _, _ -> owned = true; PetResult.Ok(UnlockOutcome()) },
        )
        val config = RunnerConfig(
            careerMode = true, careerTarget = CareerPlanner.CareerTarget.HIDDEN, jobAutoUnlockOn = true,
            attrReadOn = false, expReadOn = false, hiredPollOn = false, checkinFoodOn = false, mailClaimOn = false,
        )
        val runner = AutoRunner(service, store, null, null, scheduler, config, {},
            jobTreeGateway = gateway, readCoinsForUnlock = { 5000L })
        val report = runner.maybeAutoUnlockAfterSettle("study", stale = false, abortedEarly = false)
        assertEquals(listOf("5_200"), report?.unlocked?.map { it.nodeKey })
        assertEquals(listOf(5 to 200), gateway.unlockCalls)
        val side = SideTasks(service, store, null, config, RunnerView(), Alerts(), {},
            jobUnlocker = runner.jobUnlocker, jobTreeGateway = gateway)
        val fetched = gateway.fetchCalls
        side.runDue()
        assertEquals(fetched, gateway.fetchCalls)
        owner = "b:pet2"
        owned = false
        side.runDue()
        assertEquals(listOf(5 to 200, 5 to 200), gateway.unlockCalls)
        assertEquals(200L, store.jobUnlockSpentToday())
    }

    @Test fun readAttrsReconcilesWithoutNewUnlockWhenDisabled() {
        val tree = buildTree(1100, 1200, 1300, h5Owned = true,
            extraNodes = listOf(node(1, 100, "厨师", canUnlock = true, cost = 500L)))
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        daily.putJobUnlockPending("5_100", System.currentTimeMillis(), 100L, "武术家")
        val view = RunnerView()
        val alerts = Alerts()
        alerts.set(Alerts.CAREER_DONE, "等待", incident = "manual_unlock_5_100")
        val side = SideTasks(service, daily, null, RunnerConfig(jobAutoUnlockOn = false), view, alerts, {},
            jobTreeGateway = gateway)
        side.readAttrs()
        assertEquals(1, gateway.fetchCalls)
        assertTrue(gateway.unlockCalls.isEmpty())
        assertEquals(100L, daily.jobUnlockSpentToday())
        assertEquals(0, view.unlockSummary?.pendingCount)
        assertNull(alerts.get(Alerts.CAREER_DONE))
    }

    @Test fun unrelatedPendingConfirmationCannotMaskCurrentTargetCap() {
        val tree = buildTree(2500, 2500, 2500, h5Owned = true, h6Owned = true, h7Owned = true,
            masterUnlockable = true, masterCost = 50_000L)
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        daily.putJobUnlockPending("5_100", System.currentTimeMillis(), 100L, "武术家")
        val messages = mutableListOf<String>()
        val runner = AutoRunner(service, daily, null, null, scheduler,
            RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.MASTER,
                jobAutoUnlockOn = true, jobUnlockMaxSingle = 1000),
            {}, jobTreeGateway = gateway, onStatusChanged = { messages += it })
        val result = runner.runCareerTick(testSnapshot()) { _, _ -> error("受限时不应派单") }
        assertEquals("career-unlock-cap:8_400", result)
        assertTrue(messages.none { it.startsWith("已解锁") })
        assertEquals(1, daily.jobUnlockCountToday())
        assertTrue(gateway.unlockCalls.isEmpty())
    }

    @Test fun solverAndCareerFallbackDoNotPrescribeUnavailableCare() {
        val high = testSnapshot().jobs.single().copy(staminaCost = 45, cleanCost = 45)
        val low = high.copy(name = "低耗岗位", subEventType = 6402, income = 150, staminaCost = 10, cleanCost = 10)
        val base = testSnapshot().copy(stamina = 32, clean = 32, jobs = listOf(high, low))
        for (blocked in listOf(
            base.copy(biscuits = 0), base.copy(soap = 0), base.copy(feedBlocked = true), base.copy(bathBlocked = true),
        )) {
            val config = RunnerConfig(solverMode = true, autoGoal = AutoGoal.GOLD, autoBuySupplies = false)
            val runner = AutoRunner(service, daily, null, null, scheduler, config, {})
            val solver = runner.decideForTest(blocked, minuteOfDayOverride = 12 * 60).first
            assertEquals(Kind.WORK, solver.kind)
            assertEquals(low.subEventType, solver.sub)
            val earn = runner.resolveCareerEarnGoldDecision(blocked, "解锁金币不足", 12 * 60)
            assertEquals(Kind.WORK, earn.kind)
            assertEquals(low.subEventType, earn.sub)
            val idle = runner.resolveCareerEarnGoldDecision(blocked.copy(jobs = listOf(high)), "解锁金币不足", 12 * 60)
            assertEquals(Kind.IDLE, idle.kind)
            assertTrue(idle.reason.contains("补给受限"))
        }
        val withSupplies = AutoRunner(service, daily, null, null, scheduler, RunnerConfig(), {})
        val care = withSupplies.resolveCareerEarnGoldDecision(base.copy(jobs = listOf(high)), "解锁金币不足", 12 * 60)
        assertEquals(Kind.FEED, care.kind)
    }

    @Test fun careerDryRunDoesNotConsumeMoodAdventureCooldown() {
        val runner = AutoRunner(service, daily, null, null, scheduler, RunnerConfig(careerMode = true), {})
        val short = AdventureInfo("短冒险", 6701, 0, attr = Attr.NONE, attrGain = 0, staminaCost = 1,
            cleanCost = 1, durationMin = 1, durationSec = 45, canDo = true)
        val snap = testSnapshot().copy(feel = 10, adventures = listOf(short))
        val saved = AutoRunner.lastMoodAdvAt
        try {
            AutoRunner.lastMoodAdvAt = 0L
            val preview = runner.resolveCareerEarnGoldDecision(snap, "停课", 12 * 60, dryRun = true)
            assertEquals(Kind.ADVENTURE, preview.kind)
            assertEquals(0L, AutoRunner.lastMoodAdvAt)
            assertEquals(preview, runner.resolveCareerEarnGoldDecision(snap, "停课", 12 * 60))
            assertTrue(AutoRunner.lastMoodAdvAt > 0L)
        } finally {
            AutoRunner.lastMoodAdvAt = saved
        }
    }

    @Test fun accountChangeDuringCareerTreeReadCannotPublishOrUnlock() {
        var owner = "a:pet1"
        val store = DailyStore(app) { owner }
        val gateway = FakeJobTreeGateway(treeProvider = {
            owner = "b:pet2"
            PetResult.Ok(buildTree(2000, 1000, 500, h5Unlockable = true))
        })
        val cfg = RunnerConfig(careerMode = true, jobAutoUnlockOn = true)
        val runner = AutoRunner(service, store, null, null, scheduler, cfg, {}, jobTreeGateway = gateway)
        val result = runner.runCareerTick(testSnapshot()) { _, _ -> error("切号后不能继续派单") }
        assertTrue(result.startsWith("career-retry:"))
        assertTrue(gateway.unlockCalls.isEmpty())
        assertNull(runner.view.jobTree)
        assertNull(runner.view.careerSnapshot)
        assertEquals("career-owner-changed", scheduler.scheduled.last().second)
    }

    @Test fun hiddenWorkRequiresMatchingCareerSuppliesAndRemainingTime() {
        val base = buildTree(1500, 1000, 600, h6Owned = true, h7Owned = true)
        val tree = base.copy(columns = base.columns.map {
            if (it.careerType == 5) it.copy(nodes = listOf(node(5, 100, "武术家", canGoWork = true))) else it
        })
        val gateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) })
        val runner = AutoRunner(service, daily, null, null, scheduler,
            RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.HIDDEN),
            {}, jobTreeGateway = gateway)
        val snap = testSnapshot()
        val job = snap.jobs.single().copy(name = "武馆", careerType = 5, subEventType = 6450, points = 12)
        val options = snap.copy(jobs = snap.jobs + job)
        fun plan(input: Snapshot, minute: Int = 12 * 60) = runner.runCareerTickAt(input, minute) { d, _ ->
            "${d.kind}:${d.detail}"
        }
        assertEquals("career-waiting-manual:5_100", plan(snap))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("暂无该职业"))
        assertEquals("career-waiting-manual:5_100", plan(options.copy(clean = 1)))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("清洁不足"))
        assertEquals("career-waiting-manual:5_100", plan(options, 23 * 60 + 15))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("剩余时间不足"))
        assertEquals("WORK:武馆", plan(options))
        assertEquals("hidden", runner.view.careerSnapshot!!.phase)
        assertTrue(gateway.unlockCalls.isEmpty())
    }

    @Test fun masterWorksOnlyOnMatchingJobsAndStopsIfPointsStallOrReachEstimate() {
        var points = 3801
        val gateway = FakeJobTreeGateway(treeProvider = {
            val beggar = node(8, 100, "小乞丐", owned = true).copy(
                curStars = 2, detail = CareerNodeDetail(upgradeText = "获得该星级工分 $points/???"),
            )
            val tree = buildTree(2507, 19376, 5807, h5Owned = true, h6Owned = true, h7Owned = true)
            PetResult.Ok(tree.copy(columns = tree.columns.map {
                if (it.careerType == 8) it.copy(nodes = listOf(beggar) + it.nodes) else it
            }))
        })
        val runner = AutoRunner(service, daily, null, null, scheduler,
            RunnerConfig(careerMode = true, careerTarget = CareerPlanner.CareerTarget.MASTER),
            {}, jobTreeGateway = gateway)
        val snap = testSnapshot(gold = 100000)
        val short = snap.jobs.single().copy(name = "短工", careerType = 8, subEventType = 6481, points = 5, durationMin = 10)
        val long = short.copy(name = "长工", subEventType = 6482, points = 45, durationMin = 45)
        val options = snap.copy(jobs = snap.jobs + listOf(short, long))
        fun run(input: Snapshot, minute: Int = 720) = runner.runCareerTickAt(input, minute) { d, _ ->
            assertEquals("WORK", d.kind.name)
            "started:work:${d.detail}"
        }
        assertEquals("career-waiting-manual:8_400", run(snap))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("暂无该职业"))
        assertEquals("career-waiting-manual:8_400", run(options.copy(clean = 0)))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("清洁不足"))
        assertEquals("career-waiting-manual:8_400", run(options, 1439))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("剩余时间不足"))
        assertEquals("started:work:长工", run(options))
        assertEquals("work", runner.view.careerSnapshot!!.phase)
        assertEquals("career-waiting-manual:8_400", run(options))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("尚未上涨"))
        points = 4399
        assertEquals("started:work:短工", run(options))
        points = 4400
        assertEquals("career-waiting-manual:8_400", run(options))
        assertTrue(runner.view.careerSnapshot!!.reason.contains("等待 QQ"))
        assertTrue(gateway.unlockCalls.isEmpty())
        runner.view.ensureJobTreeOwner("new:owner")
        assertNull(runner.view.lastBeggarWork)
    }

    @Test fun hiddenWorkFallsBackWhenOnlySecondTargetHasAvailableJob() {
        val base = buildTree(1500, 1100, 700, h7Owned = true)
        val tree = base.copy(columns = base.columns.map { col ->
            if (col.careerType in 5..6) col.copy(nodes = col.nodes.map { it.copy(canGoWork = true) }) else col
        })
        val runner = AutoRunner(service, daily, null, null, scheduler, RunnerConfig(careerMode = true), {},
            jobTreeGateway = FakeJobTreeGateway(treeProvider = { PetResult.Ok(tree) }))
        val snap = testSnapshot()
        val job = snap.jobs.single().copy(careerType = 6L, name = "梦境岗位")
        val result = runner.runCareerTickAt(snap.copy(jobs = listOf(job)), 720) { d, _ -> "${d.kind}:${d.detail}" }
        assertEquals("WORK:梦境岗位", result)
        assertEquals("梦境旅人", runner.view.careerSnapshot?.activeName)
    }

    @Test fun readAttrsCannotUseOldTreeToReconcileNewOwnersPending() {
        var owner = "1:A"
        val store = DailyStore(app) { owner }
        val gateway = FakeJobTreeGateway(treeProvider = {
            owner = "2:B"
            store.putJobUnlockPending("5_100", System.currentTimeMillis(), 300L, "武术家")
            PetResult.Ok(buildTree(1200, 1300, 1400, h5Owned = true))
        })
        val view = RunnerView()
        SideTasks(service, store, null, RunnerConfig(careerMode = true), view, Alerts(), {},
            jobTreeGateway = gateway).readAttrs()
        assertNull(view.jobTree)
        assertTrue("5_100" in store.jobUnlockPending())
        assertEquals(0L, store.jobUnlockSpentToday())
    }
}

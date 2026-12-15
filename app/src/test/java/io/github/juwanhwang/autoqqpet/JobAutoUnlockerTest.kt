package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.optimizer.JobAutoUnlocker
import io.github.juwanhwang.autoqqpet.optimizer.JobAutoUnlocker.Policy
import io.github.juwanhwang.autoqqpet.optimizer.JobAutoUnlocker.SkipReason
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.UnlockOutcome
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JobAutoUnlockerTest {

    private lateinit var ctx: Context
    private lateinit var daily: DailyStore

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        daily = DailyStore(ctx)
    }

    private fun makeNode(
        type: Int,
        level: Int,
        name: String,
        cost: Long,
        owned: Boolean = false,
        canUnlock: Boolean = !owned,
        isBlank: Boolean = false,
        canGoStudy: Boolean = false,
        canGoWork: Boolean = false,
    ): CareerNode = CareerNode(
        careerType = type,
        careerName = name,
        name = name,
        level = level,
        unlocked = owned,
        promoted = owned,
        isBlank = isBlank,
        canUnlock = canUnlock,
        unlockCost = cost,
        canGoStudy = canGoStudy,
        canGoWork = canGoWork,
    )

    private fun treeOf(vararg nodes: CareerNode): JobTree {
        val cols = nodes.groupBy { it.careerType }.map { (type, list) ->
            CareerColumn(careerType = type, careerName = list.first().careerName, nodes = list)
        }
        return JobTree(title = "职业树", attrs = Attributes(2500, 2500, 2500), columns = cols)
    }

    private class FakeGateway(
        var tree: JobTree,
        var fetchHandler: (() -> PetResult<JobTree>)? = null,
        var unlockHandler: ((Int, Int) -> PetResult<UnlockOutcome>)? = null,
    ) : JobTreeGateway {
        var fetchCount = 0
        val writes = mutableListOf<Pair<Int, Int>>()

        override fun fetchTree(): PetResult<JobTree> {
            fetchCount++
            fetchHandler?.let { return it() }
            return PetResult.Ok(tree)
        }

        override fun unlockCareer(careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> {
            writes += careerType to careerLevel
            unlockHandler?.let { return it(careerType, careerLevel) }
            // 默认把该节点更新为已拥有
            tree = tree.copy(
                columns = tree.columns.map { col ->
                    if (col.careerType != careerType) col
                    else col.copy(
                        nodes = col.nodes.map { n ->
                            if (n.level == careerLevel) n.copy(unlocked = true, promoted = true, canUnlock = false) else n
                        },
                    )
                },
            )
            return PetResult.Ok(UnlockOutcome(0, ""))
        }
    }

    @Test
    fun disabledOrEmptyTargetScopeNeverSendsWriteOrRead() {
        val gw = FakeGateway(treeOf(makeNode(1, 100, "见习厨师", 1000)))
        val unlocker = JobAutoUnlocker(gw, daily, readCoins = { 10000L })

        val r1 = unlocker.run(Policy(enabled = false, scope = JobAutoUnlocker.SCOPE_ALL))
        assertFalse(r1.ran)
        assertEquals(SkipReason.DISABLED, r1.abortReason)
        assertEquals(0, gw.fetchCount)
        assertTrue(gw.writes.isEmpty())

        val r2 = unlocker.run(Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_TARGET, targetKeys = emptySet()))
        assertFalse(r2.ran)
        assertEquals(SkipReason.SCOPE_EMPTY, r2.abortReason)
        assertEquals(0, gw.fetchCount)
        assertTrue(gw.writes.isEmpty())
    }

    @Test
    fun targetScopeOnlyUnlocksTargetKeys() {
        val gw = FakeGateway(
            treeOf(
                makeNode(1, 100, "见习厨师", 1000),
                makeNode(5, 100, "武术家", 5000),
                makeNode(8, 400, "万象宗师", 80000),
            )
        )
        var coins = 100000L
        val catalogReasons = mutableListOf<String>()
        val unlocker = JobAutoUnlocker(
            gateway = gw,
            store = daily,
            readCoins = { coins },
            onCatalogChanged = { catalogReasons += it },
        )

        val rep = unlocker.run(
            Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_TARGET, targetKeys = setOf("5_100"), goldReserve = 300)
        )
        assertTrue(rep.ran)
        assertEquals(listOf(5 to 100), gw.writes)
        assertEquals(1, rep.unlocked.size)
        assertEquals("5_100", rep.unlocked[0].nodeKey)
        assertEquals(5000L, daily.jobUnlockSpentToday())
        assertEquals(1, daily.jobUnlockCountToday())
        assertEquals(1, catalogReasons.size)
    }

    @Test
    fun allScopePrioritizesPreferredThenLevelThenCostAndCapsAt3PerRun() {
        val gw = FakeGateway(
            treeOf(
                makeNode(1, 200, "初级厨师", 2000),
                makeNode(2, 100, "见习画家", 1500),
                makeNode(3, 100, "见习程序员", 1000),
                makeNode(8, 400, "万象宗师", 80000),
                makeNode(4, 500, "未上线大师", 100),           // level 500 必须忽略
                makeNode(4, 100, "占位空节点", 100, isBlank = true), // isBlank 必须忽略
                makeNode(4, 200, "需先学习", 100, canGoStudy = true), // canGoStudy 必须忽略
            )
        )
        var coins = 200000L
        val unlocker = JobAutoUnlocker(
            gateway = gw,
            store = daily,
            readCoins = { coins },
        )

        val rep = unlocker.run(
            Policy(
                enabled = true,
                scope = JobAutoUnlocker.SCOPE_ALL,
                goldReserve = 300,
                preferredKeys = listOf("8_400"),
            )
        )

        // 顺序应为：preferred "8_400" -> level 100 cost 1000 ("3_100") -> level 100 cost 1500 ("2_100")，达到单轮 3 次上限即停
        assertEquals(listOf(8 to 400, 3 to 100, 2 to 100), gw.writes)
        assertEquals(3, rep.unlocked.size)
        assertEquals(82500L, daily.jobUnlockSpentToday())
        assertEquals(3, daily.jobUnlockCountToday())
        // 首次读 1 次 + 每次写后重读 1 次 = 4 次读
        assertEquals(4, gw.fetchCount)
    }

    @Test
    fun enforcesReserveSingleCapAndDailyCapAndCreditsModuleGoldSpend() {
        val gw = FakeGateway(
            treeOf(
                makeNode(1, 100, "便宜职业", 2000),
                makeNode(2, 200, "中价职业", 6000),
                makeNode(3, 300, "高价职业", 15000),
            )
        )
        var coins = 20000L
        // 初始化今日金币基线，验证 noteModuleGoldSpend 能解释解锁扣费而不被误判为手动花销
        daily.noteGold(coins.toInt())

        val unlocker = JobAutoUnlocker(
            gateway = gw,
            store = daily,
            readCoins = { coins },
        )

        // singleCap=10000 拦住 15000；dailyCap=7000 放行 2000 后，6000 累计 8000 超 7000 被拦！
        val rep = unlocker.run(
            Policy(
                enabled = true,
                scope = JobAutoUnlocker.SCOPE_ALL,
                goldReserve = 300,
                maxSingleCost = 10000,
                maxDailyCost = 7000,
            )
        )
        assertEquals(listOf(1 to 100), gw.writes)
        assertEquals(2000L, daily.jobUnlockSpentToday())
        assertTrue(rep.blocked.any { it.nodeKey == "2_200" && it.reason == SkipReason.EXCEEDS_DAILY_CAP })
        assertTrue(rep.blocked.any { it.nodeKey == "3_300" && it.reason == SkipReason.EXCEEDS_SINGLE_CAP })

        // 金币余额减少 2000 后调用 noteGold → unexplained 必须为 0（已被 noteModuleGoldSpend 完整解释）
        coins -= 2000L
        assertEquals(0, daily.noteGold(coins.toInt()))

        // 验证金币预留保护：余额 2299、预留 300、费用 2000 → 2299 - 2000 = 299 < 300 → 拦住
        val gw2 = FakeGateway(treeOf(makeNode(4, 100, "预留测试", 2000)))
        val u2 = JobAutoUnlocker(gw2, daily, readCoins = { 2299L })
        val rep2 = u2.run(Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, goldReserve = 300))
        assertTrue(gw2.writes.isEmpty())
        assertTrue(rep2.blocked.any { it.reason == SkipReason.INSUFFICIENT_COINS })
    }

    @Test
    fun unverifiedWriteMarksPendingNeverResendsWithin10mAndReconcilesOnNextFreshTree() {
        var now = 1_000_000L
        val gw = FakeGateway(
            tree = treeOf(makeNode(5, 100, "武术家", 5000)),
            unlockHandler = { _, _ -> PetResult.Unverified("timeout") },
        )
        val catalogReasons = mutableListOf<String>()
        val unlocker = JobAutoUnlocker(
            gateway = gw,
            store = daily,
            readCoins = { 20000L },
            onCatalogChanged = { catalogReasons += it },
            nowMs = { now },
        )
        daily.noteGold(20000)

        val policy = Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, goldReserve = 300)
        // 第 1 次：写返回 Unverified → 标记 pending，不记花费
        val r1 = unlocker.run(policy)
        assertEquals(1, gw.writes.size)
        assertEquals(listOf("5_100"), r1.pendingMarked)
        assertTrue(daily.jobUnlockPending().containsKey("5_100"))
        assertEquals(0L, daily.jobUnlockSpentToday())
        assertTrue(catalogReasons.isEmpty())

        // 第 2 次（5 分钟后）：仍在 10 分钟窗口内且未解锁 → 绝不重发！
        now += 5 * 60_000L
        val r2 = unlocker.run(policy)
        assertEquals(1, gw.writes.size)
        assertTrue(r2.blocked.any { it.nodeKey == "5_100" && it.reason == SkipReason.PENDING_RECENT })

        // 第 3 次（6 分钟后）：服务端实际成功，最新 0x9b62 显示 isOwned=true → 对账清理 pending、补记花费与 noteModuleGoldSpend、触发目录失效，且绝不发写包！
        now += 60_000L
        gw.tree = treeOf(makeNode(5, 100, "武术家", 5000, owned = true))
        val r3 = unlocker.run(policy)
        assertEquals(1, gw.writes.size)
        assertFalse(daily.jobUnlockPending().containsKey("5_100"))
        assertEquals(1, r3.unlocked.size)
        assertTrue(r3.unlocked[0].fromPendingReconcile)
        assertEquals(5000L, daily.jobUnlockSpentToday())
        assertEquals(1, daily.jobUnlockCountToday())
        assertEquals(1, catalogReasons.size)
        assertEquals(0, daily.noteGold(15000))
    }

    @Test
    fun pendingSurvivesMidnightWhileDailySpendCountAndAttemptsReset() {
        val prefs = ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE)
        daily.putJobUnlockPending("5_100", 1_000_000L, 5000L, "武术家")
        daily.addJobUnlockSpend(5000L)
        daily.incJobUnlockAttempt("5_100")
        daily.noteLastJobUnlock("已解锁武术家", 1_000_000L)

        assertEquals(5000L, daily.jobUnlockSpentToday())
        assertEquals(1, daily.jobUnlockCountToday())
        assertEquals(1, daily.jobUnlockAttemptsToday("5_100"))
        assertTrue(daily.jobUnlockPending().containsKey("5_100"))

        // 拨回昨天触发跨天清零
        prefs.edit().putInt("day", Day.today() - 1).commit()

        assertEquals(0L, daily.jobUnlockSpentToday())
        assertEquals(0, daily.jobUnlockCountToday())
        assertEquals(0, daily.jobUnlockAttemptsToday("5_100"))
        // pending 与最近展示文案必须跨天保留！
        assertTrue(daily.jobUnlockPending().containsKey("5_100"))
        assertEquals("已解锁武术家", daily.lastJobUnlockText())
    }

    @Test
    fun rejectedApplies30MinCooldownMax2AttemptsPerDayAndThrottlesLogs() {
        var now = 10_000_000L
        val logs = mutableListOf<String>()
        val gw = FakeGateway(
            tree = treeOf(makeNode(6, 100, "梦境旅人", 5000)),
            unlockHandler = { _, _ -> PetResult.Rejected(135099, "条件不足") },
        )
        val unlocker = JobAutoUnlocker(
            gateway = gw,
            store = daily,
            readCoins = { 20000L },
            log = { logs += it },
            nowMs = { now },
        )
        val policy = Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, goldReserve = 300)

        // 第 1 次被拒：不进 pending，进入 30 分钟冷却
        unlocker.run(policy)
        assertEquals(1, gw.writes.size)
        assertTrue(daily.jobUnlockPending().isEmpty())

        // 10 分钟后仍在冷却中：不发写包
        now += 10 * 60_000L
        val rCool = unlocker.run(policy)
        assertEquals(1, gw.writes.size)
        assertTrue(rCool.blocked.any { it.reason == SkipReason.REJECT_COOLDOWN })
        val logsBeforeRepeatCool = logs.size
        // 再过 1 分钟重复触发同一冷却原因：日志被 30 分钟节流，不刷屏
        now += 60_000L
        unlocker.run(policy)
        assertEquals(logsBeforeRepeatCool, logs.size)

        // 35 分钟后冷却结束 → 第 2 次尝试也被拒
        now += 35 * 60_000L
        unlocker.run(policy)
        assertEquals(2, gw.writes.size)
        assertEquals(2, daily.jobUnlockAttemptsToday("6_100"))

        // 再过 35 分钟冷却结束 → 已被每日 2 次尝试上限拦住，绝不再发第 3 次！
        now += 35 * 60_000L
        val rCap = unlocker.run(policy)
        assertEquals(2, gw.writes.size)
        assertTrue(rCap.blocked.any { it.reason == SkipReason.DAILY_ATTEMPT_LIMIT })
    }

    @Test
    fun okWriteWithUnownedRereadMarksPendingAndStalePendingClearsAfter10m() {
        var now = 2_000_000L
        val gw = FakeGateway(
            tree = treeOf(makeNode(7, 100, "大明星", 5000)),
            // 写回包成功，但服务端职业树尚未更新（!isOwned）
            unlockHandler = { _, _ -> PetResult.Ok(UnlockOutcome(0, "")) },
        )
        val unlocker = JobAutoUnlocker(gw, daily, readCoins = { 20000L }, nowMs = { now })
        val policy = Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, goldReserve = 300)

        val r1 = unlocker.run(policy)
        assertEquals(1, gw.writes.size)
        assertEquals(listOf("7_100"), r1.pendingMarked)
        assertTrue(r1.blocked.any { it.reason == SkipReason.REREAD_PENDING })
        assertTrue(daily.jobUnlockPending().containsKey("7_100"))
        assertEquals(0L, daily.jobUnlockSpentToday())

        // 5 分钟后仍未满 10 分钟：绝不重发
        now += 5 * 60_000L
        unlocker.run(policy)
        assertEquals(1, gw.writes.size)

        // 满 10 分钟后仍未解锁：清理陈旧 pending，并允许第 2 次尝试（仍受每日 2 次上限约束）
        now += 6 * 60_000L
        gw.unlockHandler = null // 这次服务端真正点亮
        val r3 = unlocker.run(policy)
        assertEquals(2, gw.writes.size)
        assertEquals(1, r3.unlocked.size)
        assertFalse(daily.jobUnlockPending().containsKey("7_100"))
        assertEquals(5000L, daily.jobUnlockSpentToday())
    }

    @Test
    fun unverifiedOrTransportStopsImmediatelyWithoutCascadingToSecondNode() {
        val gw1 = FakeGateway(
            tree = treeOf(
                makeNode(1, 100, "见习厨师", 1000),
                makeNode(2, 100, "见习画家", 1500),
            ),
            unlockHandler = { _, _ -> PetResult.Unverified("socket timeout") },
        )
        val u1 = JobAutoUnlocker(gw1, daily, readCoins = { 50000L })
        val r1 = u1.run(Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, goldReserve = 300))
        assertEquals(1, gw1.writes.size)
        assertEquals(listOf(1 to 100), gw1.writes)
        assertEquals(listOf("1_100"), r1.pendingMarked)
        assertFalse(daily.jobUnlockPending().containsKey("2_100"))

        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        val gw2 = FakeGateway(
            tree = treeOf(
                makeNode(1, 100, "见习厨师", 1000),
                makeNode(2, 100, "见习画家", 1500),
            ),
            unlockHandler = { _, _ -> PetResult.Transport("network down") },
        )
        val u2 = JobAutoUnlocker(gw2, daily, readCoins = { 50000L })
        val r2 = u2.run(Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, goldReserve = 300))
        assertEquals(1, gw2.writes.size)
        assertEquals(listOf(1 to 100), gw2.writes)
        assertEquals(listOf("1_100"), r2.pendingMarked)
        assertFalse(daily.jobUnlockPending().containsKey("2_100"))
    }

    @Test
    fun tryLockPreventsConcurrentReentry() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gw = FakeGateway(
            tree = treeOf(makeNode(1, 100, "厨师", 1000)),
            fetchHandler = {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                PetResult.Ok(treeOf(makeNode(1, 100, "厨师", 1000, owned = true)))
            },
        )
        val unlocker = JobAutoUnlocker(gw, daily, readCoins = { 10000L })
        val policy = Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL)

        val exec = Executors.newSingleThreadExecutor()
        try {
            val f = exec.submit<JobAutoUnlocker.RunReport> { unlocker.run(policy) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val concurrent = unlocker.run(policy)
            assertFalse(concurrent.ran)
            assertEquals(SkipReason.LOCK_BUSY, concurrent.abortReason)
            val rebuilt = JobAutoUnlocker(gw, daily, readCoins = { 10000L })
            assertEquals(SkipReason.LOCK_BUSY, rebuilt.run(policy).abortReason)
            release.countDown()
            assertTrue(f.get(3, TimeUnit.SECONDS).ran)
        } finally {
            release.countDown()
            exec.shutdownNow()
        }
    }

    private fun backup(): JSONObject = JSONObject().also { json ->
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).all.forEach { (k, v) -> json.put(k, v) }
    }

    @Test
    fun pendingSpendAttemptsAndLastResultBelongToOneAccountAndPetOnly() {
        var owner = "100:petA"
        daily = DailyStore(ctx) { owner }
        daily.putJobUnlockPending("5_100", 10_000L, 500L, "武术家")
        daily.incJobUnlockAttempt("5_100")
        daily.addJobUnlockSpend(200L)
        daily.noteLastJobUnlock("之前的确认", 9_000L)
        val gw = FakeGateway(treeOf(makeNode(5, 100, "武术家", 500L, owned = true)))
        val unlocker = JobAutoUnlocker(gw, daily, { error("只读对账无需读金币") }, nowMs = { 11_000L })

        for (other in listOf("200:petB", "100:anotherPet", "200:petA", "", "0")) {
            owner = other
            assertFalse(unlocker.reconcileOnly(gw.tree, owner).anyUnlocked)
            assertTrue(daily.jobUnlockPending().isEmpty())
            assertEquals(0, daily.jobUnlockAttemptsToday("5_100"))
            assertEquals(0L, daily.jobUnlockSpentToday())
            assertEquals(0, daily.jobUnlockCountToday())
            assertEquals("", daily.lastJobUnlockText())
            assertEquals(0L, daily.lastJobUnlockAt())
        }
        owner = "100:petA"
        assertEquals("之前的确认", daily.lastJobUnlockText())
        assertEquals(1, daily.jobUnlockAttemptsToday("5_100"))
        assertEquals(1, unlocker.reconcileOnly(gw.tree, owner).unlocked.size)
        assertEquals(700L, daily.jobUnlockSpentToday())
        assertEquals(2, daily.jobUnlockCountToday())
        assertTrue(daily.jobUnlockPending().isEmpty())
        assertEquals(0, gw.fetchCount)
        assertTrue(gw.writes.isEmpty())
    }

    @Test
    fun switchDuringWriteKeepsOriginalPendingAndRejectsStaleTrees() {
        var owner = "100:A"
        daily = DailyStore(ctx) { owner }
        val gw = FakeGateway(treeOf(makeNode(5, 100, "武术家", 500L)))
        gw.unlockHandler = { _, _ ->
            // 即使在写请求与回包之间进程重启，也已同时保存待确认与尝试次数。
            val reopened = DailyStore(ctx) { owner }
            assertEquals(1, reopened.jobUnlockAttemptsToday("5_100"))
            assertEquals(500L, reopened.jobUnlockPending().getValue("5_100").cost)
            owner = "200:B"
            PetResult.Ok(UnlockOutcome())
        }
        val unlocker = JobAutoUnlocker(gw, daily, { 1_000L })
        val policy = Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL)
        assertEquals(SkipReason.OWNER_CHANGED, unlocker.run(policy).abortReason)
        assertEquals(1, gw.fetchCount)
        assertEquals(SkipReason.OWNER_CHANGED, unlocker.run(policy, initialTree = gw.tree, expectedOwner = "100:A").abortReason)
        assertEquals(0L, daily.jobUnlockSpentToday())
        assertTrue(daily.jobUnlockPending().isEmpty())
        owner = ""
        assertEquals(SkipReason.OWNER_CHANGED, unlocker.run(policy).abortReason)
        assertEquals(1, gw.writes.size)
        owner = "100:A"
        assertEquals(1, daily.jobUnlockPending().size)
        assertEquals(0L, daily.jobUnlockSpentToday())
    }

    @Test
    fun staleBackupsCannotResurrectConfirmedRequestOrUndoAttemptAndCost() {
        val owner = "100:A"
        daily = DailyStore(ctx) { owner }
        daily.noteGold(10_000)
        daily.putJobUnlockPending("5_100", 50_000L, 500L, "武术家")
        daily.incJobUnlockAttempt("5_100")
        daily.noteLastJobUnlock("旧提示", 49_000L)
        val before = backup()
        daily.incJobUnlockAttempt("5_100")
        val gw = FakeGateway(treeOf(makeNode(5, 100, "武术家", 500L, owned = true)))
        val unlocker = JobAutoUnlocker(gw, daily, { error("只读对账无需读金币") }, nowMs = { 55_000L })
        assertTrue(unlocker.reconcileOnly(gw.tree, owner).anyUnlocked)
        val after = backup()
        assertEquals(0, daily.noteGold(9_500))

        val restarted = DailyStore(ctx) { owner }
        restarted.adoptDaily(before)
        assertTrue(restarted.jobUnlockPending().isEmpty())
        assertFalse(unlocker.reconcileOnly(gw.tree, owner).anyUnlocked)
        assertEquals(2, restarted.jobUnlockAttemptsToday("5_100"))
        assertEquals(1, restarted.jobUnlockCountToday())
        assertEquals(500L, restarted.jobUnlockSpentToday())
        assertEquals(0, restarted.noteGold(9_500))
        assertEquals(100, restarted.noteGold(9_400))
        assertTrue(restarted.lastJobUnlockText().contains("武术家"))
        assertEquals(55_000L, restarted.lastJobUnlockAt())

        // 反向恢复时，新主存的核销也优先于本地未确认副本。
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        restarted.adoptDaily(before)
        assertTrue("5_100" in restarted.jobUnlockPending())
        restarted.adoptDaily(after)
        assertTrue(restarted.jobUnlockPending().isEmpty())
        assertEquals(500L, restarted.jobUnlockSpentToday())
        assertEquals(2, restarted.jobUnlockAttemptsToday("5_100"))
    }

    @Test
    fun unobservedUnlockCostDoesNotOffsetAnotherOwnersPurchase() {
        var owner = "100:A"
        daily = DailyStore(ctx) { owner }
        daily.noteGold(10_000)
        daily.addJobUnlockSpend(500L)
        owner = "200:B"
        daily.noteGold(10_000)
        assertEquals(500, daily.noteGold(9_500))
        owner = "100:A"
        assertEquals(0, daily.noteGold(9_000))
        assertEquals(500, daily.noteGold(8_500))
    }

    @Test
    fun mergePendingByNodeAndPreserveCurrentDayWhenOlderBackupArrives() {
        var owner = "100:A"
        daily = DailyStore(ctx) { owner }
        daily.putJobUnlockPending("5_100", 100L, 200, "旧记录")
        daily.putJobUnlockPending("6_100", 120L, 300, "梦境旅人")
        val old = backup()
        daily.putJobUnlockPending("5_100", 210L, 400, "新记录")
        daily.putJobUnlockPending("7_100", 220L, 500, "大明星")
        daily.addJobUnlockSpend(400L)
        daily.increment("coinbag")
        daily.adoptDaily(old) // 空台账不得覆盖非空日账
        assertEquals(setOf("5_100", "6_100", "7_100"), daily.jobUnlockPending().keys)
        assertEquals("新记录", daily.jobUnlockPending().getValue("5_100").name)

        owner = "200:B"
        daily.addJobUnlockSpend(600L)
        daily.adoptDaily(old.put("day", Day.today() - 1))
        assertTrue(daily.jobUnlockPending().isEmpty())
        assertEquals(600L, daily.jobUnlockSpentToday())
        owner = "100:A"
        assertEquals(400L, daily.jobUnlockSpentToday())
        assertEquals(1, daily.count("coinbag"))

        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().putInt("day", Day.today() - 1).commit()
        assertEquals(0L, daily.jobUnlockSpentToday())
        assertEquals(3, daily.jobUnlockPending().size)
        owner = "200:B"
        assertEquals(0L, daily.jobUnlockSpentToday())
    }

    @Test
    fun legacyAnonymousRecordsOnlyGuardLimitsAndNeverReconcileAsCurrentOwner() {
        daily = DailyStore(ctx) { "100:A" }
        val old = JSONObject().put("day", Day.today())
            .put("job_unlock_pending", """{"5_100":{"at":50000,"cost":500,"name":"武术家"}}""")
            .put("job_unlock_attempts", "6_100:2")
            .put("job_unlock_spent", 400)
            .put("job_unlock_count", 1)
            .put("job_unlock_last_text", "旧号")
            .put("job_unlock_last_at", 41000)
        daily.adoptDaily(old)
        val gw = FakeGateway(treeOf(
            makeNode(5, 100, "武术家", 500L, owned = true),
            makeNode(6, 100, "梦境旅人", 50L),
            makeNode(7, 100, "大明星", 700L),
        ))
        val unlocker = JobAutoUnlocker(gw, daily, { 10_000L }, nowMs = { 60_000L })
        val report = unlocker.run(Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, maxDailyCost = 1_000))
        assertTrue(gw.writes.isEmpty())
        assertTrue(report.blocked.any { it.reason == SkipReason.DAILY_ATTEMPT_LIMIT })
        assertTrue(report.blocked.any { it.reason == SkipReason.EXCEEDS_DAILY_CAP })
        assertFalse(report.anyUnlocked)
        assertEquals(0L, daily.jobUnlockSpentToday())
        assertEquals(0, daily.jobUnlockCountToday())
        assertEquals("", daily.lastJobUnlockText())
        assertTrue(daily.jobUnlockPending().isEmpty())
    }

    @Test
    fun differentAccountDoesNotInheritRejectionAndLiveTreeCanResolveNonStandardTarget() {
        var owner = "100:A"
        daily = DailyStore(ctx) { owner }
        val gw = FakeGateway(treeOf(makeNode(5, 200, "武术家", 500L)))
        val unlocker = JobAutoUnlocker(gw, daily, { 1_000L })
        val policy = Policy(enabled = true, targetKeys = setOf("5_100"))
        fun runTarget() = unlocker.run(policy) { tree ->
            policy.copy(targetKeys = setOf(tree.hiddenTier1(5)!!.nodeKey))
        }
        gw.unlockHandler = { _, _ -> PetResult.Rejected(135099, "条件不足") }
        assertTrue(runTarget().blocked.any { it.reason == SkipReason.WRITE_REJECTED })
        owner = "200:B"
        gw.unlockHandler = null
        assertEquals("5_200", runTarget().unlocked.single().nodeKey)
        assertEquals(2, gw.writes.size)
        assertEquals(3, gw.fetchCount) // 每轮一次，加第二轮成功后的复读
        assertEquals(1, daily.jobUnlockAttemptsToday("5_200"))
    }

    @Test
    fun pendingCostReservesBudgetAndPartialTreeCannotClearIt() {
        val owner = "100:A"
        daily = DailyStore(ctx) { owner }
        daily.putJobUnlockPending("5_100", 1_000L, 600, "武术家")
        val gw = FakeGateway(treeOf(makeNode(6, 100, "梦境旅人", 500L)))
        val unlocker = JobAutoUnlocker(gw, daily, { 5_000L }, nowMs = { 1_000_000L })
        val policy = Policy(enabled = true, scope = JobAutoUnlocker.SCOPE_ALL, maxDailyCost = 1_000)
        val result = unlocker.run(policy)
        assertTrue(result.blocked.any { it.reason == SkipReason.EXCEEDS_DAILY_CAP })
        assertTrue(gw.writes.isEmpty())
        assertTrue("5_100" in daily.jobUnlockPending())
        assertEquals(0L, daily.jobUnlockSpentToday())
    }
}

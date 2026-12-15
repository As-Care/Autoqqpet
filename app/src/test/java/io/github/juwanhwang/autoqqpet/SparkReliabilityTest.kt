package io.github.juwanhwang.autoqqpet

import android.app.AlarmManager
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.cmd.ManualCommands
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.SparkEntry
import io.github.juwanhwang.autoqqpet.pet.SparkPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkStage
import io.github.juwanhwang.autoqqpet.pet.service.FriendApi
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.ui.data.SparkModel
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
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SparkReliabilityTest {

    private lateinit var ctx: Context

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE).edit().clear().commit()
        DailySparkScheduler.resetForTest()
        ManualCommands.setSparkRunningForTest(false)
        HostRuntime.testContextOverride = null
        HostRuntime.service = null
        HostRuntime.selfUin = null
        HostRuntime.policy = null
        HostRuntime.friends = null
        HostRuntime.daily = null
        HostRuntime.autoEnabled = false
        HostRuntime.view.sparkProgress = 0 to 0
    }

    @After fun tearDown() {
        DailySparkScheduler.resetForTest()
        ManualCommands.setSparkRunningForTest(false)
        HostRuntime.testContextOverride = null
        HostRuntime.service = null
        HostRuntime.selfUin = null
        HostRuntime.policy = null
        HostRuntime.friends = null
        HostRuntime.daily = null
        HostRuntime.autoEnabled = false
        HostRuntime.view.sparkProgress = 0 to 0
    }

    interface DummyCb {
        fun onResult(code: Int, data: ByteArray?, extras: android.os.Bundle?)
    }

    class DummyDelegate {
        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: DummyCb) {
            cb.onResult(-1, null, null)
        }
    }

    private fun testService(): QQPetService {
        val cl = object : ClassLoader(SparkReliabilityTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") DummyDelegate::class.java
                else super.loadClass(name, resolve)
        }
        return QQPetService(QQPetBridge(cl))
    }

    private fun buildPkPageBytes(uins: List<Long>, nextCursor: Long?, hasMore: Boolean): ByteArray = pb {
        for (u in uins) {
            msg(1) {
                msg(1) {
                    str(1, "友$u")
                    str(8, "pet_$u")
                }
                msg(2) {
                    num(1, u)
                    str(2, "友$u")
                }
            }
        }
        if (nextCursor != null) num(2, nextCursor)
        num(3, if (hasMore) 1 else 0)
    }

    @Test fun poolWithStatusRetriesTransientPageErrorsAndCompletes250Friends() {
        val totalPages = 25
        val failCounts = mutableMapOf(11L to 2, 20L to 2)
        val res = FriendApi.paginatePool(
            readPage = { reqBody ->
                val cursor = ProtoBuf.firstVarint(ProtoBuf.parseMessage(reqBody), 1)
                val pageNo = cursor + 1
                val left = failCounts[pageNo] ?: 0
                if (left > 0) {
                    failCounts[pageNo] = left - 1
                    error("transient timeout on page $pageNo")
                }
                val start = (pageNo - 1) * 10 + 1
                val uins = (start until start + 10).map { 100_000L + it }
                val hasMore = pageNo < totalPages
                buildPkPageBytes(uins, if (hasMore) pageNo else null, hasMore)
            },
            maxPages = 300,
            pageRetries = 3,
            retryDelayMs = 0L,
        )

        assertTrue(res.complete)
        assertEquals(250, res.friends.size)
    }

    @Test fun poolWithStatusMarksIncompleteWhenPageHardFailsAfterRetries() {
        val res = FriendApi.paginatePool(
            readPage = { reqBody ->
                val pageNo = ProtoBuf.firstVarint(ProtoBuf.parseMessage(reqBody), 1) + 1
                if (pageNo == 11L) error("hard fail on page 11")
                val start = (pageNo - 1) * 10 + 1
                val uins = (start until start + 10).map { 200_000L + it }
                buildPkPageBytes(uins, pageNo, true)
            },
            maxPages = 300,
            pageRetries = 3,
            retryDelayMs = 0L,
        )

        assertFalse(res.complete)
        assertEquals(100, res.friends.size)
    }

    @Test fun poolWithStatusSurvivesSingleOverlappingDuplicatePage() {
        val res = FriendApi.paginatePool(
            readPage = { reqBody ->
                val pageNo = ProtoBuf.firstVarint(ProtoBuf.parseMessage(reqBody), 1) + 1
                when (pageNo) {
                    1L -> buildPkPageBytes((1L..10L).toList(), 1L, true)
                    // 第 2 页恰好与第 1 页完全重叠（服务端排序微调），但 cursor 仍在推进且 hasMore=true
                    2L -> buildPkPageBytes((1L..10L).toList(), 2L, true)
                    3L -> buildPkPageBytes((11L..20L).toList(), null, false)
                    else -> error("unexpected page $pageNo")
                }
            },
            maxPages = 300,
            pageRetries = 2,
            retryDelayMs = 0L,
        )

        assertTrue(res.complete)
        assertEquals(20, res.friends.size)
    }

    @Test fun incompleteRosterMergeNeverShrinksFull500FriendCache() {
        val policy = FriendPolicy(ctx)

        val full500 = (1..500).map { "${300_000 + it}" to "友$it" }
        policy.rememberRoster(full500, full = true)
        val fullAtBefore = policy.fullRosterAt()
        assertEquals(500, policy.roster().size)
        assertTrue(fullAtBefore > 0L)

        // 模拟翻页残缺只读到前 100 人（full=false）：不得覆盖缩小为 100 人，且不刷新 fullRosterAt
        policy.rememberRoster(full500.take(100), full = false)
        assertEquals(500, policy.roster().size)
        assertEquals(fullAtBefore, policy.fullRosterAt())
    }

    @Test fun yesterdaySparkSnapshotResetsPokedTodayAfterMidnight() {
        val policy = FriendPolicy(ctx)

        val entries = listOf(
            SparkEntry("1001", "A", "p1", SparkStage.LIT, 10, pokedToday = true),
            SparkEntry("1002", "B", "p2", SparkStage.LIT, 8, pokedToday = true),
        )
        val yesterdayMs = System.currentTimeMillis() - 36 * 3600_000L
        policy.rememberSparks(entries, at = yesterdayMs)

        // 跨天后旧快照里的 pokedToday 必须归零，避免把昨天互踩的好友误跳过今天
        val read = policy.sparks()
        assertEquals(2, read.size)
        assertTrue(read.all { !it.pokedToday })

        // 当天快照保持 pokedToday=true
        policy.rememberSparks(entries, at = System.currentTimeMillis())
        assertTrue(policy.sparks().all { it.pokedToday })
    }

    @Test fun whitelistTargetsIncludeWhitelistUinsMissingFromPool() {
        val targets = SparkPolicy.manualTargets(
            roster = listOf("1001", "1002"),
            sparks = emptyList(),
            mode = FriendPolicy.MODE_WL,
            list = setOf("1002", "99999"),
            self = "1000",
            poked = emptySet(),
            skipped = emptySet(),
            lastDays = emptyMap(),
        )
        assertEquals(listOf("1002", "99999"), targets)
    }

    // ---------- Bug 1：火花页按账号读 spark_poked_<selfUin> + ManualCommands 刷新 view.sparkProgress ----------

    @Test fun sparkModelReadsPerAccountPokedKeyAndIsolatesAccounts() {
        val today = Day.today()
        val policy = FriendPolicy(ctx)
        policy.rememberRoster(listOf("10001" to "小团子", "10002" to "二号", "10003" to "三号"), full = true)
        policy.markPoked("10001", "235703780")
        policy.markPoked("10002", "235703780")

        val sp = ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE)
        assertEquals("235703780", sp.getString(FriendPolicy.KEY_SPARK_SELF_UIN, ""))
        val json = JSONObject().apply {
            sp.all.forEach { (k, v) -> if (v != null) put(k, v) }
        }.toString()

        // 默认按副本内 spark_self_uin 读取当前账号 235703780 的今日已踩
        val modelA = SparkModel.parse(json, today = today)
        assertEquals(2, modelA.pokedToday)
        assertEquals(3, modelA.target)
        assertTrue(modelA.rows.first { it.uin == "10001" }.pokedToday)
        assertTrue(modelA.rows.first { it.uin == "10002" }.pokedToday)
        assertFalse(modelA.rows.first { it.uin == "10003" }.pokedToday)

        // 切到未踩过的账号 B：隔离生效，不误把 A 的记录算到 B 上
        val modelB = SparkModel.parse(json, today = today, selfUin = "1603088717")
        assertEquals(0, modelB.pokedToday)
        assertEquals(3, modelB.target)
        assertTrue(modelB.rows.none { it.pokedToday })
    }

    @Test fun sparkModelSupportsLegacyBareKeyAndScopedAutoDetectWithoutSelfUin() {
        val today = Day.today()
        val roster = "10001⋄甲~10002⋄乙~10003⋄丙"

        // 1. 旧版裸键 spark_poked 回退兼容
        val legacyJson = JSONObject()
            .put("roster", roster)
            .put(FriendPolicy.KEY_SPARK_POKED, "$today;10001")
            .toString()
        val legacyModel = SparkModel.parse(legacyJson, today = today, selfUin = "235703780")
        assertEquals(1, legacyModel.pokedToday)
        assertEquals(3, legacyModel.target)
        assertTrue(legacyModel.rows.first { it.uin == "10001" }.pokedToday)

        // 2. v2.2.20 已按账号写了 spark_poked_<uin> 但尚未带 spark_self_uin：自动识别今日记录，不再显示 0/N
        val v2220Json = JSONObject()
            .put("roster", roster)
            .put("${FriendPolicy.KEY_SPARK_POKED}_235703780", "$today;10001;10002")
            .toString()
        val recovered = SparkModel.parse(v2220Json, today = today)
        assertEquals(2, recovered.pokedToday)
        assertEquals(3, recovered.target)

        // 3. 昨日数据不计入今日
        val staleJson = JSONObject()
            .put("roster", roster)
            .put(FriendPolicy.KEY_SPARK_SELF_UIN, "235703780")
            .put("${FriendPolicy.KEY_SPARK_POKED}_235703780", "${today - 1};10001;10002")
            .toString()
        val stale = SparkModel.parse(staleJson, today = today)
        assertEquals(0, stale.pokedToday)
        assertEquals(3, stale.target)
    }

    @Test fun manualSparkRefreshesViewSparkProgressAndDoesNotLockDailySparkDone() {
        val acct = "235703780"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        policy.rememberRoster(listOf("10001" to "甲", "10002" to "乙"), full = true)
        policy.markPoked("10001", acct)
        policy.markPoked("10002", acct)

        val svc = testService()
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acct
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acct, daily)
        HostRuntime.view.sparkProgress = 0 to 0

        val sp = ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE)
        val zone = ZoneId.systemDefault()
        val tenAm = LocalDate.now(zone).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        sp.edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 14 * 60)
            .commit()
        DailySparkScheduler.clockMillis = { tenAm }

        var finalMsg = ""
        ManualCommands.startSpark(report = { text, finished -> if (finished) finalMsg = text })

        // 1. view.sparkProgress 同步刷新，不再停留在 0/0
        assertEquals(2 to 2, HostRuntime.view.sparkProgress)
        assertTrue(finalMsg.contains("今天没有待踩的好友"))
        // 2. 手动一键踩踩不得把 daily_spark_done_<selfUin> 写死，避免锁死当天后续定时踩踩
        assertEquals(0, daily.count(DailySparkScheduler.doneKey(acct)))

        DailySparkScheduler.sync(ctx)
        val scheduledDate = Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate()
        assertEquals(LocalDate.now(zone), scheduledDate)
    }

    @Test fun customQuickSparkWithoutRosterUpdatesViewSparkProgress() {
        val acct = "1603088717"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        // 副号无宠物名册，只配置专属踩踩名单且 2 人今日均已踩
        policy.markPoked("30001", acct)
        policy.markPoked("30002", acct)

        val svc = testService()
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acct
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acct, daily)
        HostRuntime.view.sparkProgress = 0 to 0

        val quickJson = """{"$acct":["30001","30002"]}"""
        ManualCommands.startSpark(report = { _, _ -> }, overrideQuickTargets = quickJson)
        assertEquals(2 to 2, HostRuntime.view.sparkProgress)
        assertEquals(0, daily.count(DailySparkScheduler.doneKey(acct)))
    }

    // ---------- Bug 2：定时踩踩空名单不误锁死当天 + 改时间/重开开关/改名单清理 done 并当天重排 ----------

    @Test fun scheduledSparkEmptyEligibleTargetsDoesNotLockDoneTodayWhileAlreadyDoneDoes() {
        val acct = "235703780"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        policy.rememberRoster(listOf("10001" to "甲", "10002" to "乙"), full = true)
        // 把所有好友放进黑名单 -> 有效候选名单为空（eligibleCount == 0）
        policy.setSparkListMode(FriendPolicy.MODE_BL)
        policy.setSparkBlacklist(listOf("10001", "10002"))

        val svc = testService()
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acct
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acct, daily)

        var emptyOutcome: ManualCommands.ScheduledSparkOutcome? = null
        ManualCommands.runScheduledSpark { _, outcome, _ -> emptyOutcome = outcome }
        assertEquals(ManualCommands.ScheduledSparkOutcome.EMPTY_TARGETS, emptyOutcome)
        assertEquals(0, daily.count(DailySparkScheduler.doneKey(acct)))

        // 移出黑名单且两人今日已踩 -> 有效候选非空且已全部踩完，标记 COMPLETED 并写入 doneKey
        policy.setSparkBlacklist(emptyList())
        policy.markPoked("10001", acct)
        policy.markPoked("10002", acct)
        var doneOutcome: ManualCommands.ScheduledSparkOutcome? = null
        ManualCommands.runScheduledSpark { _, outcome, _ -> doneOutcome = outcome }
        assertEquals(ManualCommands.ScheduledSparkOutcome.COMPLETED, doneOutcome)
        assertEquals(1, daily.count(DailySparkScheduler.doneKey(acct)))
    }

    @Test fun settingAndListChangesResetDoneTodayAndRescheduleAccordingly() {
        val acct = "235703780"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        val svc = testService()
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acct
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acct, daily)

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val tenAm = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        DailySparkScheduler.clockMillis = { tenAm }

        val sp = ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 8 * 60 + 20)
            .commit()

        // 1. 当天已完成过，改到今天尚未到达的 14:30 -> 清理 done 并排在今天
        daily.setCount(DailySparkScheduler.doneKey(acct), 1)
        sp.edit().putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 14 * 60 + 30).commit()
        DailySparkScheduler.onSettingChanged(SettingKeys.DAILY_SPARK_AT_MIN.key, valueChanged = true, ctx = ctx)
        assertEquals(0, daily.count(DailySparkScheduler.doneKey(acct)))
        assertEquals(today, Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())

        // 2. 当天已完成过，改到今天已过去的 07:30 -> 保留 done，排到明天，避免无意立即重跑
        daily.setCount(DailySparkScheduler.doneKey(acct), 1)
        sp.edit().putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 7 * 60 + 30).commit()
        DailySparkScheduler.onSettingChanged(SettingKeys.DAILY_SPARK_AT_MIN.key, valueChanged = true, ctx = ctx)
        assertEquals(1, daily.count(DailySparkScheduler.doneKey(acct)))
        assertEquals(today.plusDays(1), Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())

        // 3. 重开「定时自动踩一踩」开关 -> 清理 done 并排回今天
        daily.setCount(DailySparkScheduler.doneKey(acct), 1)
        sp.edit().putBoolean(SettingKeys.DAILY_SPARK_ON.key, true).commit()
        DailySparkScheduler.onSettingChanged(SettingKeys.DAILY_SPARK_ON.key, valueChanged = true, ctx = ctx)
        assertEquals(0, daily.count(DailySparkScheduler.doneKey(acct)))
        assertEquals(today, Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())

        // 4. 修改快捷踩踩多号名单 -> 清理 done 并排回今天
        daily.setCount(DailySparkScheduler.doneKey(acct), 1)
        sp.edit().putString(SettingKeys.QUICK_SPARK_TARGETS.key, """{"$acct":["10001"]}""").commit()
        DailySparkScheduler.onSettingChanged(SettingKeys.QUICK_SPARK_TARGETS.key, valueChanged = true, ctx = ctx)
        assertEquals(0, daily.count(DailySparkScheduler.doneKey(acct)))
        assertEquals(today, Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())

        // 5. 修改火花黑/白名单 -> 清理 done 并排回今天
        daily.setCount(DailySparkScheduler.doneKey(acct), 1)
        DailySparkScheduler.onSparkListChanged(ctx)
        assertEquals(0, daily.count(DailySparkScheduler.doneKey(acct)))
        assertEquals(today, Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())

        // 6. 仅切换强力唤醒开关 -> 不清理 done，维持明日排程
        daily.setCount(DailySparkScheduler.doneKey(acct), 1)
        DailySparkScheduler.onSettingChanged(SettingKeys.ALARM_CLOCK_ON.key, valueChanged = true, ctx = ctx)
        assertEquals(1, daily.count(DailySparkScheduler.doneKey(acct)))
        assertEquals(today.plusDays(1), Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())
    }

    // ---------- Bug 3：未开托管时心跳补触发幂等/防重入 + AlarmClockInfo showIntent=null ----------

    @Test fun catchUpWorksWithoutAutoHostingAndIsIdempotentAndReentrancySafe() {
        val acct = "235703780"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        val svc = testService()
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acct
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acct, daily)
        HostRuntime.autoEnabled = false

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val overdueNow = today.atTime(8, 35).atZone(zone).toInstant().toEpochMilli()
        DailySparkScheduler.clockMillis = { overdueNow }

        val sp = ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 8 * 60 + 20)
            .commit()

        // 防重入：正在踩踩时心跳不重复补排
        ManualCommands.setSparkRunningForTest(true)
        assertFalse(DailySparkScheduler.maybeCatchUpIfOverdue(ctx))
        ManualCommands.setSparkRunningForTest(false)

        // 未开主托管（autoEnabled=false）且已过设定时刻 15 分钟、闹钟被 Doze 吞掉（nextCheckAt=0）：首次心跳立即补排
        assertTrue(DailySparkScheduler.maybeCatchUpIfOverdue(ctx))
        val scheduled = DailySparkScheduler.nextCheckAt
        assertTrue(scheduled > overdueNow)
        assertEquals(today, Instant.ofEpochMilli(scheduled).atZone(zone).toLocalDate())

        // 幂等：60 秒后再次心跳（已排在近期窗口内）不重复补排
        assertFalse(DailySparkScheduler.maybeCatchUpIfOverdue(ctx))

        // 账号/好友模块未就绪时不触发
        DailySparkScheduler.resetForTest()
        DailySparkScheduler.clockMillis = { overdueNow }
        HostRuntime.friends = null
        assertFalse(DailySparkScheduler.maybeCatchUpIfOverdue(ctx))
    }

    @Test fun alarmClockInfoUsesNullShowIntent() {
        val acct = "235703780"
        val daily = DailyStore(ctx)
        HostRuntime.testContextOverride = ctx
        HostRuntime.selfUin = acct
        HostRuntime.daily = daily

        val zone = ZoneId.systemDefault()
        val tenAm = LocalDate.now(zone).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        DailySparkScheduler.clockMillis = { tenAm }

        val sp = ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putBoolean(SettingKeys.ALARM_CLOCK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 15 * 60)
            .commit()

        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
        }

        DailySparkScheduler.sync(ctx)
        val clockInfo = am.nextAlarmClock
        assertNotNull("开启强力唤醒后应通过 setAlarmClock 排程", clockInfo)
        assertNull("AlarmClockInfo.showIntent 必须为 null，不能误传广播 PendingIntent", clockInfo!!.showIntent)
    }
}

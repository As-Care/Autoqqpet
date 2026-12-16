package io.github.juwanhwang.autoqqpet

import android.app.AlarmManager
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.cmd.ManualCommands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.SparkEntry
import io.github.juwanhwang.autoqqpet.pet.SparkPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkStage
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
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

    // ---------- 复验边界回归：退避保护 / 空名单同步 / 多号隔离 / 专属进度 / 弱回退 / 拉名册防重入 ----------

    @Test fun catchUpDoesNotInterruptLongBackoffRetryScheduledLaterToday() {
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
        var nowMs = today.atTime(8, 35).atZone(zone).toInstant().toEpochMilli()
        DailySparkScheduler.clockMillis = { nowMs }

        val sp = ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 8 * 60 + 20)
            .commit()

        // 排入 40 分钟后的当天退避续跑（09:15）
        DailySparkScheduler.scheduleRetryToday(ctx, 40 * 60_000L, "退避续踩")
        val retryAt = DailySparkScheduler.nextCheckAt
        assertEquals(nowMs + 40 * 60_000L, retryAt)

        // 16 分钟后（08:51）心跳检查：距退避续跑还有 24 分钟（>15min），必须豁免，不能覆盖退避闹钟
        nowMs += 16 * 60_000L
        assertFalse(DailySparkScheduler.maybeCatchUpIfOverdue(ctx))
        assertEquals(retryAt, DailySparkScheduler.nextCheckAt)
    }

    @Test fun emptySkipIsPreservedAcrossUnrelatedSyncAndClearedOnSparkConfigChange() {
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
        val nowMs = today.atTime(8, 35).atZone(zone).toInstant().toEpochMilli()
        DailySparkScheduler.clockMillis = { nowMs }

        val sp = ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 8 * 60 + 20)
            .commit()

        DailySparkScheduler.markEmptySkipForTest(acct, Day.of(nowMs))

        // 无关设置同步（如切换 ALARM_CLOCK_ON 或其它主存键恢复）不得重触发空名单，继续排到明天
        DailySparkScheduler.onSettingChanged(SettingKeys.ALARM_CLOCK_ON.key, valueChanged = true, ctx = ctx)
        assertEquals(today.plusDays(1), Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())
        DailySparkScheduler.onSettingsRestored(setOf(SettingKeys.DAILY_SHARE_ON.key), ctx = ctx)
        assertEquals(today.plusDays(1), Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())

        // 真正修改踩踩名单后清理空名单保护并当天重排
        DailySparkScheduler.onSettingChanged(SettingKeys.QUICK_SPARK_TARGETS.key, valueChanged = true, ctx = ctx)
        assertEquals(today, Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())
    }

    @Test fun multiAccountSwitchIsNotBlockedByPreviousAccountCooldownOrRetryCap() {
        val acctA = "235703780"
        val acctB = "1603088717"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        val svc = testService()
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acctA
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acctA, daily)

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val nowMs = today.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        DailySparkScheduler.clockMillis = { nowMs }

        val sp = ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 8 * 60 + 20)
            .commit()

        // 账号 A 刚尝试过且耗尽当日 12 次重试上限
        DailySparkScheduler.markLastAttemptForTest(acctA, nowMs - 2 * 60_000L)
        repeat(13) { DailySparkScheduler.scheduleRetryToday(ctx, 5 * 60_000L, "离线重试") }
        assertFalse(DailySparkScheduler.maybeCatchUpIfOverdue(ctx))

        // 2 分钟内切换到账号 B：不得被账号 A 的冷却或重试计数挡住
        HostRuntime.selfUin = acctB
        HostRuntime.friends = FriendManager(svc, policy, acctB, daily)
        assertTrue(DailySparkScheduler.maybeCatchUpIfOverdue(ctx))
        assertEquals(today, Instant.ofEpochMilli(DailySparkScheduler.nextCheckAt).atZone(zone).toLocalDate())
    }

    @Test fun customQuickSparkPrioritizesCustomTargetsOverCachedMainAccountRoster() {
        val acctB = "1603088717"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        // 主号 A 已经缓存了 3 位宠物好友名册
        policy.rememberRoster(listOf("10001" to "主号友1", "10002" to "主号友2", "10003" to "主号友3"), full = true)
        // 副号 B 踩完了自己专属名单里的 2 人（不在主号名册中）
        policy.markPoked("30001", acctB)
        policy.markPoked("30002", acctB)

        val svc = testService()
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acctB
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acctB, daily)
        HostRuntime.view.sparkProgress = 0 to 0

        val quickJson = """{"$acctB":["30001","30002"]}"""
        ManualCommands.startSpark(report = { _, _ -> }, overrideQuickTargets = quickJson)
        // 必须优先按副号专属名单计算 2/2，不能被主号缓存名册遮挡成 0/3
        assertEquals(2 to 2, HostRuntime.view.sparkProgress)
    }

    @Test fun sparkModelWeakFallbackDoesNotHijackScanAndScopedKeyBlocksLegacyLeak() {
        val today = Day.today()
        val roster = "10001⋄甲~10002⋄乙~10003⋄丙"

        // 5a：旧副本无 spark_self_uin、仅有 spark_poked_A，UI 传入名片赞残留的弱回退账号 B -> 忽略未命中弱回退，扫描命中 A（2/3）
        val noSelfJson = JSONObject()
            .put("roster", roster)
            .put("${FriendPolicy.KEY_SPARK_POKED}_235703780", "$today;10001;10002")
            .toString()
        val model5a = SparkModel.parse(noSelfJson, today = today, fallbackSelfUin = "1603088717")
        assertEquals(2, model5a.pokedToday)
        assertEquals(3, model5a.target)

        // 5b：已升级按号隔离（存在 spark_poked_A）且同日残留旧裸键 spark_poked，切到未踩过的 B -> 不得把旧裸键算到 B
        val mixedJson = JSONObject()
            .put("roster", roster)
            .put(FriendPolicy.KEY_SPARK_SELF_UIN, "1603088717")
            .put("${FriendPolicy.KEY_SPARK_POKED}_235703780", "$today;10001;10002")
            .put(FriendPolicy.KEY_SPARK_POKED, "$today;10001;10002")
            .toString()
        val model5b = SparkModel.parse(mixedJson, today = today)
        assertEquals(0, model5b.pokedToday)
        assertEquals(3, model5b.target)
    }

    class ProbingDelegate {
        companion object {
            @Volatile var sawSparkRunningDuringPlan = false
            @Volatile var catchUpBlockedDuringPlan = false
            @Volatile var ctxForProbe: Context? = null
        }

        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: DummyCb) {
            sawSparkRunningDuringPlan = ManualCommands.isSparkRunning()
            catchUpBlockedDuringPlan = !DailySparkScheduler.maybeCatchUpIfOverdue(ctxForProbe)
            cb.onResult(-1, null, null)
        }
    }

    @Test fun manualSparkMarksRunningDuringRosterFetchAndResetsOnFailure() {
        val acct = "235703780"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        val cl = object : ClassLoader(SparkReliabilityTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") ProbingDelegate::class.java
                else super.loadClass(name, resolve)
        }
        val svc = QQPetService(QQPetBridge(cl))
        HostRuntime.testContextOverride = ctx
        HostRuntime.service = svc
        HostRuntime.selfUin = acct
        HostRuntime.policy = policy
        HostRuntime.daily = daily
        HostRuntime.friends = FriendManager(svc, policy, acct, daily)

        val zone = ZoneId.systemDefault()
        val nowMs = LocalDate.now(zone).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        DailySparkScheduler.clockMillis = { nowMs }
        ctx.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE).edit()
            .putBoolean(SettingKeys.DAILY_SPARK_ON.key, true)
            .putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, 8 * 60 + 20)
            .commit()

        ProbingDelegate.sawSparkRunningDuringPlan = false
        ProbingDelegate.catchUpBlockedDuringPlan = false
        ProbingDelegate.ctxForProbe = ctx

        // 无名册缓存且拉名册失败：拉名册期间 sparkRunning 必须已置位且挡住心跳补触发；抛错后必须可靠复位为 false
        var threw = false
        try {
            ManualCommands.startSpark(report = { _, _ -> })
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue("拉名册期间 sparkRunning 应已置位", ProbingDelegate.sawSparkRunningDuringPlan)
        assertTrue("拉名册期间心跳补触发必须被防重入拦截", ProbingDelegate.catchUpBlockedDuringPlan)
        assertFalse("异常退出后 sparkRunning 必须复位为 false", ManualCommands.isSparkRunning())
    }

    // ---------- 漏踩深度修复回归用例：底部好友栏∪PK池、无petId保留、poke内层校验、频控不永久跳过、手动重试、多号隔离 ----------

    @Test fun pkPageKeepsEmptyPetIdWhenRequirePetIdIsFalseAndParsesFriendBarShape() {
        val body = pb {
            // 新形态底部好友栏记录：缺 petId（f8 为空），但有 uin（f5）与昵称（f1）
            msg(1) {
                msg(1) {
                    str(1, "书瑶")
                    str(5, "555001")
                }
            }
            // 完整记录
            msg(1) {
                msg(1) {
                    str(1, "月亮")
                    str(5, "555002")
                    str(8, "pet_555002")
                }
            }
            num(3, 0)
        }
        val strict = Parsers.pkPage(body, requirePetId = true)
        assertEquals(listOf("555002"), strict.items.map { it.uin })

        val forSpark = Parsers.pkPage(body, requirePetId = false)
        assertEquals(listOf("555001", "555002"), forSpark.items.map { it.uin })
        assertEquals("书瑶", forSpark.items[0].nick)
    }

    @Test fun paginatePoolUsesSource1ForFriendBarAndFiltersOutStrangers() {
        var sawSource = -1L
        var calls = 0
        val res = FriendApi.paginatePool(
            readPage = { reqBody ->
                calls++
                val m = ProtoBuf.parseMessage(reqBody)
                sawSource = ProtoBuf.firstVarint(m, 2)
                when (calls) {
                    1 -> pb {
                        // 真实好友（f8=0/缺省）
                        msg(1) {
                            msg(1) { str(1, "小团"); str(8, "pet_1") }
                            msg(2) { num(1, 888001L); str(2, "书瑶") }
                        }
                        // 同页混入一个推荐陌生人（f8=1）-> 必须过滤掉
                        msg(1) {
                            msg(1) { str(1, "路人宠"); str(8, "pet_stranger") }
                            msg(2) { num(1, 999001L); str(2, "陌生人A") }
                            num(8, 1)
                        }
                        num(2, 1L)
                        num(3, 1)
                    }
                    // 第 2 页整页都是推荐陌生人（f8=1）-> 立即收口并标 complete=true，不白翻几十页
                    else -> pb {
                        msg(1) {
                            msg(1) { str(1, "路人宠2"); str(8, "pet_stranger2") }
                            msg(2) { num(1, 999002L); str(2, "陌生人B") }
                            num(8, 1)
                        }
                        num(2, 2L)
                        num(3, 1)
                    }
                }
            },
            source = FriendApi.SOURCE_FRIEND_BAR,
            maxPages = 10,
            pageRetries = 1,
            retryDelayMs = 0L,
            requirePetId = false,
            excludeStrangers = true,
        )
        assertEquals(1L, sawSource)
        assertEquals("遇到纯陌生人页必须立即停翻", 2, calls)
        assertTrue(res.complete)
        assertEquals(listOf("888001"), res.friends.map { it.uin })
    }

    @Test fun mergeRosterPoolsUnionsFriendBarAndPkPoolAndProtectsCompleteness() {
        val fBarOnly = FriendApi.Friend("1001", "", 0, 0, "书瑶")
        val fSharedBar = FriendApi.Friend("1002", "", 0, 0, "月亮", bagId = "6400-bag")
        val fSharedPk = FriendApi.Friend("1002", "pet_1002", 500, 600, "")
        val fPkOnly = FriendApi.Friend("1003", "pet_1003", 100, 200, "左耳")

        // 1. 两路都完整 → 并集 3 人、保留更丰富字段、complete = true
        val full = FriendApi.mergeRosterPools(
            bar = PetResult.Ok(FriendApi.PoolResult(listOf(fBarOnly, fSharedBar), complete = true)),
            pk = PetResult.Ok(FriendApi.PoolResult(listOf(fSharedPk, fPkOnly), complete = true)),
        )
        assertTrue(full.complete)
        assertEquals(listOf("1001", "1002", "1003"), full.friends.map { it.uin })
        val merged1002 = full.friends.first { it.uin == "1002" }
        assertEquals("pet_1002", merged1002.petId)
        assertEquals("月亮", merged1002.nick)
        assertEquals("6400-bag", merged1002.bagId)
        assertEquals(600L, merged1002.power)

        // 2. 任一路瞬态通信失败 → 仍返回已读到的另一路好友，但 complete = false（绝不缩小全量缓存）
        val partialTransport = FriendApi.mergeRosterPools(
            bar = PetResult.Transport("timeout"),
            pk = PetResult.Ok(FriendApi.PoolResult(listOf(fPkOnly), complete = true)),
        )
        assertFalse(partialTransport.complete)
        assertEquals(listOf("1003"), partialTransport.friends.map { it.uin })

        // 3. 若某旧版 QQ 服务端明确拒绝 source=3，而 PK 池完整返回 → complete = true 避免每 5 分钟空刷 300 页
        val unsupportedBar = FriendApi.mergeRosterPools(
            bar = PetResult.Rejected(150, "no privilege"),
            pk = PetResult.Ok(FriendApi.PoolResult(listOf(fPkOnly), complete = true)),
        )
        assertTrue(unsupportedBar.complete)
        assertEquals(listOf("1003"), unsupportedBar.friends.map { it.uin })
    }

    @Test fun verifyPokeResponseCatchesInnerErrorAndRepeatWithoutBreakingSuccess() {
        // 空回包、code=0、或小正数 count 均放行
        assertEquals("(空回包)", FriendApi.verifyPokeResponse(ByteArray(0)))
        assertTrue(FriendApi.verifyPokeResponse(pb { num(1, 0) }).contains("result=0"))
        assertTrue(FriendApi.verifyPokeResponse(pb { num(1, 312) }).contains("result=312"))

        // 内层 136202 或「今天已踩过」→ ServerError(136202)
        val rep1 = runCatching { FriendApi.verifyPokeResponse(pb { num(1, Proto.CODE_POKE_REPEAT.toLong()) }) }.exceptionOrNull()
        assertTrue(rep1 is QQPetBridge.ServerError && rep1.code == Proto.CODE_POKE_REPEAT)

        val rep2 = runCatching { FriendApi.verifyPokeResponse(pb { num(1, 0); str(3, "今天已经踩过啦") }) }.exceptionOrNull()
        assertTrue(rep2 is QQPetBridge.ServerError && rep2.code == Proto.CODE_POKE_REPEAT)

        // 内层 QQ 宠物错误码段（>=100000）→ ServerError（不得假成功标已踩）
        val innerBiz = runCatching { FriendApi.verifyPokeResponse(pb { num(1, 136205); str(3, "操作太频繁") }) }.exceptionOrNull()
        assertTrue(innerBiz is QQPetBridge.ServerError && innerBiz.code == 136205)

        // 内层明确失败文案（即便 f1=1 或 f1=0）→ ServerError
        val innerMsg = runCatching { FriendApi.verifyPokeResponse(pb { num(1, 1); str(3, "非好友无法踩踩") }) }.exceptionOrNull()
        assertTrue(innerMsg is QQPetBridge.ServerError)

        // 内层负码 → NotReady（瞬态，可重试）
        val innerNeg = runCatching { FriendApi.verifyPokeResponse(pb { num(1, -1001L); str(3, "timeout") }) }.exceptionOrNull()
        assertTrue(innerNeg is QQPetBridge.NotReady)
    }

    @Test fun classifyPokeRejectionSeparatesRepeatRateLimitAndPermanentSkip() {
        assertEquals(FriendManager.PokeRejectKind.REPEAT, FriendManager.classifyPokeRejection(Proto.CODE_POKE_REPEAT, ""))
        assertEquals(FriendManager.PokeRejectKind.REPEAT, FriendManager.classifyPokeRejection(1, "今天已踩过该好友"))
        assertEquals(FriendManager.PokeRejectKind.TRANSIENT_RATE_LIMIT, FriendManager.classifyPokeRejection(136205, "操作太频繁，请稍后再试"))
        assertEquals(FriendManager.PokeRejectKind.TRANSIENT_RATE_LIMIT, FriendManager.classifyPokeRejection(100001, "系统繁忙"))
        assertEquals(FriendManager.PokeRejectKind.PERMANENT_SKIP, FriendManager.classifyPokeRejection(136201, "非好友无法踩踩"))
        assertEquals(FriendManager.PokeRejectKind.PERMANENT_SKIP, FriendManager.classifyPokeRejection(136209, "今日踩踩次数已达上限"))
    }

    @Test fun manualSparkRetriesSkippedFriendsAndMarkPokedClearsSkip() {
        val acct = "772567663"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        policy.rememberRoster(listOf("10001" to "书瑶", "10002" to "月亮", "10003" to "左耳"), full = true, accountUin = acct)
        policy.markPoked("10003", acct)
        policy.markSparkSkip("10001", acct)
        policy.markSparkSkip("10002", acct)

        val svc = testService()
        val friends = FriendManager(svc, policy, acct, daily)

        // 1. 后台定时计划（includeSkipped=false）：跳过被拒好友，并如实报告 skippedCount = 2
        val scheduledPlan = friends.manualSparkPlan(includeSkipped = false)
        assertTrue(scheduledPlan.targets.isEmpty())
        assertEquals(3, scheduledPlan.eligibleCount)
        assertEquals(2, scheduledPlan.skippedCount)

        // 2. 手动点击「手动踩踩」（includeSkipped=true）：必须把被拒跳过的书瑶、月亮重新拉出来补踩
        val manualPlan = friends.manualSparkPlan(includeSkipped = true)
        assertEquals(listOf("10001", "10002"), manualPlan.targets)
        assertEquals(0, manualPlan.skippedCount)

        // 3. 补踩成功后 markPoked 自动清掉 spark_skip 标记
        policy.markPoked("10001", acct)
        assertFalse("10001" in policy.sparkSkipToday(acct))
        assertTrue("10002" in policy.sparkSkipToday(acct))
    }

    @Test fun friendPolicyAndSparkModelIsolateRosterSparksBackoffAndSkipPerAccount() {
        val today = Day.today()
        val policy = FriendPolicy(ctx)

        // 账号 A 落盘自己的名册、火花、已踩、跳过、退避与上限计数
        policy.rememberRoster(listOf("10001" to "A友1", "10002" to "A友2"), full = true, accountUin = "111111")
        policy.rememberSparks(listOf(SparkEntry("10001", "A友1", "p1", SparkStage.REKINDLE, 12, gapDays = 2)), accountUin = "111111")
        policy.markPoked("10001", "111111")
        policy.markSparkSkip("10002", "111111")
        policy.noteSparkFailure(now = 10_000L, accountUin = "111111")
        assertTrue(policy.recordSparkCap(1, "111111"))
        assertFalse(policy.canAcquireSpark(1, "111111"))

        // 切到账号 B：名册、fullRosterAt、火花、退避、每日上限全部隔离，绝不沿用 A 的缓存
        assertTrue(policy.roster("222222").isEmpty())
        assertEquals(0L, policy.fullRosterAt("222222"))
        assertTrue(policy.sparks("222222").isEmpty())
        assertEquals(0L, policy.sparkBackoffUntil("222222"))
        assertTrue(policy.canAcquireSpark(1, "222222"))

        // 账号 B 写入自己的名册后，两号互不干扰
        policy.rememberRoster(listOf("20001" to "B友1"), full = true, accountUin = "222222")
        assertEquals(listOf("10001", "10002"), policy.roster("111111").map { it.first })
        assertEquals(listOf("20001"), policy.roster("222222").map { it.first })

        // SparkModel 按账号读取各自的名册与跳过状态
        val sp = ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE)
        val json = JSONObject().apply { sp.all.forEach { (k, v) -> if (v != null) put(k, v) } }.toString()

        val modelA = SparkModel.parse(json, today = today, selfUin = "111111")
        assertEquals(listOf("10001", "10002"), modelA.rows.map { it.uin })
        assertEquals(1, modelA.pokedToday)
        assertEquals(2, modelA.target)
        assertEquals(1, modelA.skippedToday)
        assertTrue(modelA.rows.first { it.uin == "10002" }.skippedToday)
        assertFalse(modelA.rows.first { it.uin == "10001" }.skippedToday)

        val modelB = SparkModel.parse(json, today = today, selfUin = "222222")
        assertEquals(listOf("20001"), modelB.rows.map { it.uin })
        assertEquals(0, modelB.pokedToday)
        assertEquals(1, modelB.target)
        assertEquals(0, modelB.skippedToday)
    }

    class RateLimitPokeDelegate {
        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: DummyCb) {
            // 0x985b 踩踩返回频控正码：外层 code=0，内层 f1=136205 f3="操作太频繁，请稍后再试"
            val rsp = pb { num(1, 136205); str(3, "操作太频繁，请稍后再试") }
            cb.onResult(0, rsp, null)
        }
    }

    @Test fun rateLimitedPokeTriggersBackoffWithoutAddingToSparkSkip() {
        val acct = "772567663"
        val policy = FriendPolicy(ctx)
        val daily = DailyStore(ctx)
        val cl = object : ClassLoader(SparkReliabilityTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") RateLimitPokeDelegate::class.java
                else super.loadClass(name, resolve)
        }
        val svc = QQPetService(QQPetBridge(cl))
        val friends = FriendManager(svc, policy, acct, daily)

        val res = friends.manualSparkBatchDetailed(
            batch = listOf("10001", "10002"),
            cap = 10,
            day = Day.today(),
            accountUin = acct,
            customMode = false,
            includeSkipped = false,
        )
        assertEquals(0, res.done)
        assertEquals(0, res.processed)
        assertEquals(0, res.skipped)
        assertTrue("频控拒单必须走瞬态失败退避", res.transientFailed)
        assertTrue("频控退避时长必须大于 0", res.backoffMs > 0L)
        assertTrue("频控拒单绝不能记入今日跳过", policy.sparkSkipToday(acct).isEmpty())
        assertTrue("频控拒单绝不能误标已踩", policy.pokedToday(acct).isEmpty())
        assertEquals("频控拒单绝不能消耗每日上限额度", 0, policy.sparkDayCount(acct))
        assertTrue(policy.sparkBackoffUntil(acct) > System.currentTimeMillis())
    }

    @Test fun paginateSparksFollowsExtraCursorAcrossMultiplePages() {
        val seenReqs = mutableListOf<Pair<String, Long>>()
        fun sparkItem(uin: String, petNick: String, stage: Int, days: Int) = pb {
            msg(1) {
                str(1, petNick)
                str(5, uin)
                str(8, "pet_$uin")
            }
            msg(10) {
                num(1, stage)
                num(2, days)
            }
        }
        val items = FriendApi.paginateSparks(
            readPage = { reqBody ->
                val m = ProtoBuf.parseMessage(reqBody)
                val extra = ProtoBuf.firstString(m, 1)
                val type = ProtoBuf.firstVarint(m, 2)
                seenReqs += extra to type
                when (extra) {
                    "" -> pb {
                        bytes(1, sparkItem("10001", "煤球大王", 1, 20))
                        bytes(1, sparkItem("10002", "旺财", 1, 18))
                        str(2, """{"remain":["10003"],"total":3,"version":1}""")
                        num(3, 1)
                        num(4, 3)
                    }
                    """{"remain":["10003"],"total":3,"version":1}""" -> pb {
                        bytes(1, sparkItem("10002", "旺财", 1, 18)) // 重复项应自动去重
                        bytes(1, sparkItem("10003", "糯米团", 2, 12))
                        str(2, "")
                        num(3, 0)
                        num(4, 3)
                    }
                    else -> error("unexpected extra=$extra")
                }
            },
            pageRetries = 1,
            retryDelayMs = 0L,
        )
        assertEquals(listOf("" to 1L, """{"remain":["10003"],"total":3,"version":1}""" to 1L), seenReqs)
        assertEquals(listOf("10001", "10002", "10003"), items.map { it.uin })
        assertEquals(SparkStage.REKINDLE, items[2].stage)
        assertEquals(12, items[2].days)
    }

    @Test fun sparkModelPreservesQqNickAndSearchesBothQqNickAndPetNick() {
        val today = Day.today()
        val policy = FriendPolicy(ctx)
        policy.rememberRoster(listOf("555001" to "书瑶", "555002" to "月亮"), full = true, accountUin = "772567663")
        policy.rememberSparks(
            listOf(
                SparkEntry("555002", "旺财", "pet_555002", SparkStage.REKINDLE, 20, gapDays = 2),
                SparkEntry("555003", "小鱼儿", "pet_555003", SparkStage.LIT, 15),
            ),
            at = System.currentTimeMillis(),
            accountUin = "772567663",
        )
        val sp = ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE)
        val json = JSONObject().apply { sp.all.forEach { (k, v) -> if (v != null) put(k, v) } }.toString()

        val model = SparkModel.parse(json, today = today, selfUin = "772567663")
        val moon = model.rows.first { it.uin == "555002" }
        assertEquals("月亮", moon.nick)
        assertEquals("旺财", moon.petNick)
        assertEquals("月亮（旺财）", moon.displayLabel)

        // 按 QQ 昵称、宠物名、QQ 号都能搜到
        assertEquals(listOf("555002"), SparkModel.filter(model.rows, "月", null, "days").map { it.uin })
        assertEquals(listOf("555002"), SparkModel.filter(model.rows, "旺财", null, "days").map { it.uin })
        assertEquals(listOf("555002"), SparkModel.filter(model.rows, "555002", null, "days").map { it.uin })

        // 仅在火花列表里的好友回退显示宠物名
        val fish = model.rows.first { it.uin == "555003" }
        assertEquals("小鱼儿", fish.nick)
        assertEquals("", fish.petNick)
        assertEquals("小鱼儿", fish.displayLabel)
    }
}

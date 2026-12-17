package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CourseInfo
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.PetValues
import io.github.juwanhwang.autoqqpet.store.Store
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MultiAccountDailyIsolationTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        for (name in listOf(
            DailyStore.LEGACY_PREFS_NAME,
            "${DailyStore.LEGACY_PREFS_NAME}_10001",
            "${DailyStore.LEGACY_PREFS_NAME}_20002",
            Store.FILE,
            ModulePrefs.NAME,
        )) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun switchingAccountsIsolatesFatigueCountsAndScheduleProgress() {
        var liveUin = "10001"
        val daily = DailyStore(app, accountUin = { liveUin })

        // A 账号跑满 8 小时（480 分钟）+ PK 3 次 + 排班推进到第 2 步
        daily.setFatigue(480)
        repeat(3) { daily.increment("pk") }
        daily.setSchedule(cursor = 2, round = 1, planId = "p2", hops = 1)
        assertEquals(480, daily.fatigueMinutes())
        assertEquals(3, daily.count("pk"))
        assertEquals(2, daily.scheduleCursor())
        assertEquals("p2", daily.schedulePlanId())

        // 切到 B 账号：必须从 0 小时、0 次、起始排班重新评估
        liveUin = "20002"
        assertTrue(daily.switchAccount("20002"))
        assertEquals("20002", daily.currentAccountUin())
        assertEquals(0, daily.fatigueMinutes())
        assertEquals(0, daily.count("pk"))
        assertEquals(0, daily.scheduleCursor())
        assertEquals("", daily.schedulePlanId())

        // B 账号记自己的 60 分钟和 1 次签到
        daily.setFatigue(60)
        daily.increment("checkin")
        assertEquals(60, daily.fatigueMinutes())
        assertEquals(1, daily.count("checkin"))

        // 切回 A 账号：A 原来的 480 分钟和排班进度完整保留，且不沾染 B 的签到
        liveUin = "10001"
        assertTrue(daily.switchAccount("10001"))
        assertEquals(480, daily.fatigueMinutes())
        assertEquals(3, daily.count("pk"))
        assertEquals(0, daily.count("checkin"))
        assertEquals(2, daily.scheduleCursor())
        assertEquals("p2", daily.schedulePlanId())
    }

    @Test
    fun legacyDailyMigratesOnceToFirstAccountWithoutLeakingToSecondAccount() {
        // 模拟老版本存在全局 autoqqpet_daily
        val legacy = app.getSharedPreferences(DailyStore.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        legacy.edit()
            .putInt("schema", 2)
            .putBoolean("journal_v2", true)
            .putInt("day", Day.today())
            .putInt("fatigue", 300)
            .putString("counts", "pk:5")
            .commit()

        var liveUin = "10001"
        val dailyA = DailyStore(app, accountUin = { liveUin })
        assertEquals(300, dailyA.fatigueMinutes())
        assertEquals(5, dailyA.count("pk"))

        // 第二个账号 B 切入时不得重复继承老全局账本
        liveUin = "20002"
        assertTrue(dailyA.switchAccount("20002"))
        assertEquals(0, dailyA.fatigueMinutes())
        assertEquals(0, dailyA.count("pk"))
    }

    @Test
    fun adoptDailyRejectsDifferentAccountBackup() {
        val dailyA = DailyStore(app, accountUin = { "10001" })
        dailyA.setFatigue(120)
        val backupB = JSONObject()
            .put(DailyStore.KEY_BACKUP_UIN, "20002")
            .put("day", Day.today())
            .put("fatigue", 480)
            .put("counts", "pk:9")
            .put("ledger", "10:00|study|45m|6100_b")
        assertEquals(0, dailyA.adoptDaily(backupB))
        assertEquals(120, dailyA.fatigueMinutes())
        assertEquals(0, dailyA.count("pk"))
    }

    @Test
    fun storeKeepsPerAccountDailyBackupAndAllowsAccountSwitch() {
        val day = Day.today()
        val jsonA = JSONObject()
            .put("__uin", "10001")
            .put("day", day)
            .put("counts", "pk:4")
            .put("ledger", "09:00|study|240m|6100_a")
            .toString()
        val jsonB = JSONObject()
            .put("__uin", "20002")
            .put("day", day)
            .put("counts", "")
            .put("ledger", "")
            .toString()

        Store.saveBackup(app, Store.EXTRACT_DAILY, jsonA)
        Store.saveBackup(app, Store.EXTRACT_DAILY, jsonB)

        val sp = Store.prefs(app)
        // 当前活跃槽位已切到 B（不被误拦截为同号空覆盖），同时 A 的独立留档完好保留
        val cur = JSONObject(sp.getString(Store.EXTRACT_DAILY, "{}")!!)
        assertEquals("20002", cur.optString("__uin"))
        val savedA = JSONObject(sp.getString("${Store.EXTRACT_DAILY}_10001", "{}")!!)
        assertEquals("pk:4", savedA.optString("counts"))
        assertFalse(Store.dailyOverwriteBlocked(jsonB, jsonA))
    }

    @Test
    fun runnerViewResetClearsOldAccountMemoryState() {
        var ownerChangedCalls = 0
        val view = RunnerView(onCareerOwnerChanged = { ownerChangedCalls++ })
        view.noteValues(PetValues(feel = 90.0, hunger = 80.0, clean = 70.0, gold = 9999.0))
        view.payTired = true
        view.penalizedCount = 3
        view.attrs = Attributes(1000, 1000, 1000)
        view.cachedCourses = listOf(
            CourseInfo(
                name = "格斗", subEventType = 6101, attr = io.github.juwanhwang.autoqqpet.pet.Attr.STRENGTH,
                attrGain = 20, fee = 50, staminaCost = 10, cleanCost = 10, durationMin = 45, canDo = true,
            ),
        )
        view.ensureJobTreeOwner("10001")

        view.resetForAccountSwitch("20002")

        assertNull(view.values)
        assertFalse(view.payTired)
        assertEquals(0, view.penalizedCount)
        assertNull(view.attrs)
        assertTrue(view.cachedCourses.isEmpty())
        assertEquals("idle", view.activity)
        assertEquals(1, ownerChangedCalls)
    }

    @Test
    fun handleAccountChangedSwitchesDailyStoreAndIgnoresSameUin() {
        val prevUin = HostRuntime.selfUin
        val prevDaily = HostRuntime.daily
        val prevService = HostRuntime.service
        val prevAuto = HostRuntime.autoEnabled
        try {
            HostRuntime.service = null
            HostRuntime.autoEnabled = false
            HostRuntime.selfUin = "10001"
            val daily = DailyStore(app, accountUin = { HostRuntime.selfUin.orEmpty() })
            daily.setFatigue(480)
            HostRuntime.daily = daily

            assertFalse(HostRuntime.handleAccountChanged("10001", "test-same"))
            assertTrue(HostRuntime.handleAccountChanged("20002", "test-switch"))
            assertEquals("20002", HostRuntime.selfUin)
            assertEquals("20002", daily.currentAccountUin())
            assertEquals(0, daily.fatigueMinutes())
        } finally {
            HostRuntime.selfUin = prevUin
            HostRuntime.daily = prevDaily
            HostRuntime.service = prevService
            HostRuntime.autoEnabled = prevAuto
        }
    }
}

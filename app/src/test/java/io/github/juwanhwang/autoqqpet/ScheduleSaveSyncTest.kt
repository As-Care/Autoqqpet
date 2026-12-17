package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.cmd.CmdContext
import io.github.juwanhwang.autoqqpet.hook.cmd.CoreCommands
import io.github.juwanhwang.autoqqpet.keepalive.StatusReceiver
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.SideStore
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.SettingsStamp
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScheduleSaveSyncTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private val scheduleOld: String = Schedule.encode(
        Schedule(
            steps = listOf(Step(id = "old1", kind = StepKind.WORK, goal = GoalType.COUNT, n = 2)),
        ),
    )

    private val scheduleNew: String = Schedule.encode(
        Schedule(
            steps = listOf(
                Step(id = "new1", kind = StepKind.STUDY, attr = "智力", goal = GoalType.COUNT, n = 4),
                Step(id = "new2", kind = StepKind.ADVENTURE, goal = GoalType.FOREVER, n = 0),
            ),
        ),
    )

    private val scheduleEmpty: String = Schedule.encode(Schedule.OFF)

    @Before
    fun setUp() {
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).clearBroadcastIntents()
        Store.resetRepushThrottleForTest()
        CoreCommands.resetScheduleStampForTest()
        HostRuntime.testContextOverride = app
        HostRuntime.autoEnabled = false
        HostRuntime.offlineStopped = false
        HostRuntime.runner = null
        HostRuntime.daily = null
        HostRuntime.service = null
        HostRuntime.scheduler = null
    }

    @After
    fun tearDown() {
        HostRuntime.testContextOverride = null
        HostRuntime.autoEnabled = false
        HostRuntime.offlineStopped = false
        Store.resetRepushThrottleForTest()
        CoreCommands.resetScheduleStampForTest()
    }

    @Test
    fun lateManualModeReplyCannotRollBackMoreRecentTabOrClearItsPendingEdit() {
        val ui = Backend(app)
        val key = SettingKeys.ADV_MODE.key
        ui.setMode("preset")
        val first = shadowOf(app).broadcastIntents.last { it.getStringExtra("action") == "adv" }
        ui.setMode("auto")
        val last = shadowOf(app).broadcastIntents.last { it.getStringExtra("action") == "adv" }
        val host = HostRuntime.settings()!!
        val late = System.currentTimeMillis() + 2000L
        fun deliver(intent: Intent, at: Long): String {
            CoreCommands.handleAdv(CmdContext(intent))
            host.edit().putLong(SettingsStamp.KEY, at).commit()
            return SideStore.buildSettingsBackupJson(host, setOf(key))
        }

        // QQ 先处理旧点击，但落盘时刻晚于用户第二次点击。
        val old = deliver(first, late)
        Store.receiveHostSettings(app, old, now = late)
        assertEquals("auto", ui.mode)
        assertEquals("auto", Store.settingsJson(app).getString(key))
        assertTrue(key in Store.pendingKeyAts(app))
        Store.receiveHostSettings(app, deliver(last, late + 10), now = late + 10)
        assertEquals("auto", ui.mode)
        assertFalse(key in Store.pendingKeyAts(app))

        // 晚到的旧回执、旧命令及带着新整包时间的旧备份均不能再改回去。
        val replay = JSONObject(old).put(SettingsStamp.KEY, late + 20).toString()
        Store.receiveHostSettings(app, replay, now = late + 20)
        assertEquals("auto", ui.mode)
        CoreCommands.handleAdv(CmdContext(first))
        assertEquals("auto", SettingKeys.string(host, SettingKeys.ADV_MODE))
        SideStore.applySettings(app, replay)
        assertEquals("auto", SettingKeys.string(host, SettingKeys.ADV_MODE))
    }

    @Test
    fun outOfOrderClicksKeepLastSelectionAndAutoSwitchStillWorksOnce() {
        val backend = Backend(app)
        val key = SettingKeys.ADV_MODE.key
        val host = HostRuntime.settings()!!
        backend.setMode("preset")
        backend.setChoice(key, "auto", Backend.SETOPT)
        backend.setMode("career")
        val clicks = shadowOf(app).broadcastIntents.filter { it.getStringExtra("action") == "adv" }
        assertEquals(3, clicks.size)
        val stamps = clicks.map { it.getLongExtra("stamp", 0) }
        assertTrue(stamps.zipWithNext().all { (a, b) -> a > 0 && a < b })
        clicks.reversed().forEach { CoreCommands.handleAdv(CmdContext(it)) }
        assertEquals("career", SettingKeys.string(host, SettingKeys.ADV_MODE))
        assertEquals("auto", SettingKeys.string(host, SettingKeys.CAREER_PREV_MODE))
        val before = SideStore.buildSettingsBackupJson(host, setOf(key))
        val later = System.currentTimeMillis() + 1000L
        assertTrue(HostRuntime.autoSwitchFromCareer("auto", HostRuntime.modeEpoch.get(), "三隐藏已解锁"))
        host.edit().putLong(SettingsStamp.KEY, later).commit()
        Store.receiveHostSettings(app, SideStore.buildSettingsBackupJson(host, setOf(key)), now = later)
        assertEquals("auto", backend.mode)
        assertFalse(key in Store.pendingKeyAts(app))

        val stale = JSONObject(before).put(SettingsStamp.KEY, later + 1).toString()
        Store.receiveHostSettings(app, stale, now = later + 1)
        SideStore.applySettings(app, stale)
        CoreCommands.handleAdv(CmdContext(clicks.last()))
        assertEquals("auto", backend.mode)
        assertEquals("auto", SettingKeys.string(host, SettingKeys.ADV_MODE))
    }

    @Test
    fun rankCompletionReturnsHomeToPreviousModeAndIgnoresLateRankReply() {
        val backend = Backend(app)
        val key = SettingKeys.ADV_MODE.key
        val week = SettingKeys.RANK_TARGET_WEEK.key
        val host = HostRuntime.settings()!!
        backend.setMode("preset")
        backend.setMode("rank")
        val click = shadowOf(app).broadcastIntents.last { it.getStringExtra("action") == "adv" }
        CoreCommands.handleAdv(CmdContext(click))
        val before = SideStore.buildSettingsBackupJson(host, setOf(key, week))
        Store.receiveHostSettings(app, before)
        assertEquals("rank", backend.mode)
        assertTrue(backend.rankTargetWeek > 0)

        assertTrue(HostRuntime.autoSwitchFromRank("preset", HostRuntime.modeEpoch.get(), "本周工分榜已定榜"))
        val later = System.currentTimeMillis() + 1000L
        host.edit().putLong(SettingsStamp.KEY, later).commit()
        Store.receiveHostSettings(app, SideStore.buildSettingsBackupJson(host, setOf(key, week)), now = later)
        assertEquals("preset", backend.mode)
        assertEquals(0, backend.rankTargetWeek)

        val stale = JSONObject(before).put(SettingsStamp.KEY, later + 1).toString()
        Store.receiveHostSettings(app, stale, now = later + 1)
        SideStore.applySettings(app, stale)
        assertEquals("preset", backend.mode)
        assertEquals(0, backend.rankTargetWeek)
        assertEquals("preset", SettingKeys.string(host, SettingKeys.ADV_MODE))
        assertEquals(0, SettingKeys.int(host, SettingKeys.RANK_TARGET_WEEK))
    }

    @Test
    fun repeatedSameValueNeedsLatestClickAndDoesNotBlockOtherSettings() {
        val backend = Backend(app)
        val key = SettingKeys.ADV_MODE.key
        backend.setMode("preset")
        val old = Store.settingsJson(app)
        backend.setMode("auto")
        backend.setMode("preset")
        val recent = Store.settingsJson(app)
        val now = System.currentTimeMillis() + 1000
        old.put(SettingsStamp.KEY, now).put(SettingKeys.AUTO_GOAL.key, "points")
            .put(Store.KEY_CHANGED_KEYS, JSONArray(listOf(key, SettingKeys.AUTO_GOAL.key)))
        Store.receiveHostSettings(app, old.toString(), now)
        assertTrue(key in Store.pendingKeyAts(app))
        assertEquals(recent.getLong(SettingsStamp.MODE), Store.settingsJson(app).getLong(SettingsStamp.MODE))
        assertEquals("points", backend.autoGoal)
        Store.receiveHostSettings(app, recent.put(SettingsStamp.KEY, now + 1).toString(), now + 1)
        assertFalse(key in Store.pendingKeyAts(app))
        assertEquals("preset", backend.mode)
    }

    @Test
    fun pendingScheduleSurvivesStaleHostBackupAfterTenMinutesWithAndWithoutChangedKeys() {
        val t0 = System.currentTimeMillis() + 1_000L
        val t10Min = t0 + 600_000L // 10 分钟后（远超旧 90s 窗口）

        // 用户本地保存新排班 S_new
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
            .edit().putString(Schedule.PREF_KEY, scheduleNew).commit()
        Store.mergeSettingsLocal(app, mapOf(Schedule.PREF_KEY to scheduleNew), forceTouch = true, now = t0)
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))

        // 场景 A：10 分钟后 QQ 发来带 __changed_keys=["auto_on"] 的陈旧 S_old 备份，且 __at 更新
        val hostWithChangedKeys = JSONObject()
            .put(SettingKeys.AUTO_ON.key, true)
            .put(Schedule.PREF_KEY, scheduleOld)
            .put(SettingsStamp.KEY, t10Min)
            .put(Store.KEY_CHANGED_KEYS, JSONArray().put(SettingKeys.AUTO_ON.key))
            .toString()

        shadowOf(app).clearBroadcastIntents()
        Store.receiveHostSettings(app, hostWithChangedKeys, now = t10Min)

        // S_new 必须原封不动留在主存和 UI，不得被还原为 S_old，且仍保持 pending
        assertEquals(scheduleNew, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertEquals(
            scheduleNew,
            app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).getString(Schedule.PREF_KEY, ""),
        )
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))
        assertTrue(Store.settingsJson(app).getBoolean(SettingKeys.AUTO_ON.key))
        // 且已触发一次回送主存给 QQ
        val repushes1 = shadowOf(app).broadcastIntents.filter { it.action == Store.ACTION }
        assertEquals(1, repushes1.size)
        assertFalse(
            "__changed_keys 元字段不得落盘进主存设置",
            Store.settingsJson(app).has(Store.KEY_CHANGED_KEYS),
        )

        // 场景 B：2 秒后（< 10s 节流窗）旧版宿主（无 __changed_keys）再次发来 S_old
        val hostLegacy = JSONObject()
            .put(SettingKeys.AUTO_ON.key, true)
            .put(Schedule.PREF_KEY, scheduleOld)
            .put(SettingsStamp.KEY, t10Min + 2_000L)
            .toString()

        shadowOf(app).clearBroadcastIntents()
        Store.receiveHostSettings(app, hostLegacy, now = t10Min + 2_000L)

        assertEquals(scheduleNew, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertEquals(
            scheduleNew,
            app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).getString(Schedule.PREF_KEY, ""),
        )
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))
        // 10s 节流窗内不重复发广播风暴
        assertEquals(0, shadowOf(app).broadcastIntents.count { it.action == Store.ACTION })

        // 超过 10s 后再次遇到不一致，恢复回送
        val hostLegacyLater = JSONObject()
            .put(SettingKeys.AUTO_ON.key, true)
            .put(Schedule.PREF_KEY, scheduleOld)
            .put(SettingsStamp.KEY, t10Min + 15_000L)
            .toString()
        Store.receiveHostSettings(app, hostLegacyLater, now = t10Min + 15_000L)
        assertEquals(scheduleNew, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertEquals(1, shadowOf(app).broadcastIntents.count { it.action == Store.ACTION })
    }

    @Test
    fun pendingFlagClearsCleanlyOnceHostAcksMatchingSchedule() {
        val t0 = System.currentTimeMillis() + 1_000L
        Store.mergeSettingsLocal(app, mapOf(Schedule.PREF_KEY to scheduleNew), forceTouch = true, now = t0)
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))

        // QQ 侧同步到 S_new 后回传备份
        val hostAck = JSONObject()
            .put(Schedule.PREF_KEY, scheduleNew)
            .put(SettingsStamp.KEY, t0 + 5_000L)
            .put(Store.KEY_CHANGED_KEYS, JSONArray().put(Schedule.PREF_KEY))
            .toString()

        Store.receiveHostSettings(app, hostAck, now = t0 + 5_000L)

        assertEquals(scheduleNew, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertFalse("收到 QQ 同值 ACK 后应清除 pending 标记", Schedule.PREF_KEY in Store.pendingKeyAts(app))
    }

    @Test
    fun autoSwitchFromCareerAndStopForOfflineUpdateAutonomousKeysWhilePreservingPendingSchedule() {
        val t0 = System.currentTimeMillis() + 1_000L

        // 本地先切入 career 模式并编辑了尚未送达 QQ 的新排班 S_new
        Store.mergeSettingsLocal(
            app,
            mapOf(
                SettingKeys.ADV_MODE.key to "career",
                SettingKeys.AUTO_ON.key to true,
                Schedule.PREF_KEY to scheduleNew,
            ),
            forceTouch = true,
            now = t0,
        )
        assertTrue(SettingKeys.ADV_MODE.key in Store.pendingKeyAts(app))
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))

        // QQ 侧在较晚时刻触发 autoSwitchFromCareer()（带有陈旧的 S_old 与新的 adv_mode=preset）
        assertTrue(HostRuntime.setManualAdvMode("preset"))
        assertTrue(HostRuntime.setManualAdvMode("career"))
        val sp = HostRuntime.settings()!!
        sp.edit().putString(Schedule.PREF_KEY, scheduleOld).commit()
        val epoch = HostRuntime.modeEpoch.get()
        assertTrue(HostRuntime.autoSwitchFromCareer("preset", epoch, "三隐藏已解锁"))
        assertEquals("preset", SettingKeys.string(sp, SettingKeys.ADV_MODE))

        // 构造 QQ 侧该次 persist 生成的备份包（使用真实 buildSettingsBackupJson，确保 __changed_keys 正确）
        val tSwitch = t0 + 600_000L
        sp.edit().putLong(SettingsStamp.KEY, tSwitch).commit()
        val careerBackup = SideStore.buildSettingsBackupJson(sp, setOf(SettingKeys.ADV_MODE.key))
        val parsedBackup = JSONObject(careerBackup)
        assertEquals("preset", parsedBackup.getString(SettingKeys.ADV_MODE.key))
        assertEquals(scheduleOld, parsedBackup.getString(Schedule.PREF_KEY))
        assertEquals(SettingKeys.ADV_MODE.key, parsedBackup.getJSONArray(Store.KEY_CHANGED_KEYS).getString(0))

        Store.receiveHostSettings(app, careerBackup, now = tSwitch)

        // adv_mode 必须采纳 QQ 的自主切挡（preset）并清 pending；schedule_json 必须继续保留本地 S_new！
        assertEquals("preset", Store.settingsJson(app).getString(SettingKeys.ADV_MODE.key))
        assertEquals(
            "preset",
            app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).getString(SettingKeys.ADV_MODE.key, ""),
        )
        assertFalse(SettingKeys.ADV_MODE.key in Store.pendingKeyAts(app))
        assertEquals(scheduleNew, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))

        // 同理，QQ 侧 stopForOffline() 上交 __changed_keys=["auto_on"] 必须把 auto_on 设为 false，同时保留 S_new
        val tOffline = tSwitch + 30_000L
        HostRuntime.stopForOffline()
        sp.edit().putLong(SettingsStamp.KEY, tOffline).commit()
        val offlineBackup = SideStore.buildSettingsBackupJson(sp, setOf(SettingKeys.AUTO_ON.key))
        Store.receiveHostSettings(app, offlineBackup, now = tOffline)

        assertFalse(Store.settingsJson(app).getBoolean(SettingKeys.AUTO_ON.key))
        assertFalse(SettingKeys.AUTO_ON.key in Store.pendingKeyAts(app))
        assertEquals(scheduleNew, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))
    }

    @Test
    fun forceTouchRefreshesPendingProtectionWhenResavingSameSchedule() {
        val t0 = System.currentTimeMillis() + 1_000L
        val t1 = t0 + 300_000L

        Store.mergeSettingsLocal(app, mapOf(Schedule.PREF_KEY to scheduleNew), now = t0)
        // 模拟之前已被清掉 pending（例如从旧版升级上来，主存有 S_new 但 pending 为空）
        Store.prefs(app).edit().remove(Store.SETTINGS_PENDING_KEYS).commit()
        assertFalse(Schedule.PREF_KEY in Store.pendingKeyAts(app))

        // 普通 mergeSettingsLocal（forceTouch=false）在值相同时不改戳
        Store.mergeSettingsLocal(app, mapOf(Schedule.PREF_KEY to scheduleNew), forceTouch = false, now = t1)
        assertEquals(t0, Store.settingsJson(app).getLong(SettingsStamp.KEY))
        assertFalse(Schedule.PREF_KEY in Store.pendingKeyAts(app))

        // forceTouch=true 重存同一份排班：必须刷新 __at、settings_local_keys 与 settings_pending_keys
        Store.mergeSettingsLocal(app, mapOf(Schedule.PREF_KEY to scheduleNew), forceTouch = true, now = t1)
        assertEquals(t1, Store.settingsJson(app).getLong(SettingsStamp.KEY))
        assertEquals(t1, Store.localKeyAts(app)[Schedule.PREF_KEY])
        assertEquals(t1, Store.pendingKeyAts(app)[Schedule.PREF_KEY])
    }

    @Test
    fun coreCommandsScheduleAcceptsValidEmptyRejectsMalformedAndClearWritesExplicitEmpty() {
        val sp = HostRuntime.settings()!!
        // 先写入非空旧排班
        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("json", scheduleOld)
                    .putExtra("stamp", 100L),
            ),
        )
        assertEquals(scheduleOld, sp.getString(Schedule.PREF_KEY, ""))

        // 1) 非法/损坏 JSON 必须被拒绝，不覆盖已有排班
        for (bad in listOf("{broken", "not-json", """{"foo":1}""", """{"v":99,"steps":[]}""", """{"v":1,"steps":[{"kind":"BOGUS"}]}""")) {
            CoreCommands.handleSchedule(
                CmdContext(
                    Intent().putExtra("action", "schedule")
                        .putExtra("json", bad)
                        .putExtra("stamp", 150L),
                ),
            )
            assertEquals("非法输入 $bad 不得覆盖已有排班", scheduleOld, sp.getString(Schedule.PREF_KEY, ""))
        }

        // 2) 合法空排班（steps=[]）必须被接受并持久化
        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("json", scheduleEmpty)
                    .putExtra("stamp", 200L),
            ),
        )
        assertEquals(scheduleEmpty, sp.getString(Schedule.PREF_KEY, ""))

        // 3) 先恢复非空排班，再执行 op=clear：必须显式写入 Schedule.encode(Schedule.OFF) 而非 remove key
        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("json", scheduleNew)
                    .putExtra("stamp", 300L),
            ),
        )
        assertEquals(scheduleNew, sp.getString(Schedule.PREF_KEY, ""))

        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("op", "clear")
                    .putExtra("stamp", 400L),
            ),
        )
        assertTrue("op=clear 必须保留 schedule_json 键以同步清空到主存", sp.contains(Schedule.PREF_KEY))
        assertEquals(scheduleEmpty, sp.getString(Schedule.PREF_KEY, null))

        // backupSettings 必须包含该显式空排班串（才能同步清空 Store）
        val backupObj = JSONObject(SideStore.buildSettingsBackupJson(sp, setOf(Schedule.PREF_KEY)))
        assertTrue(backupObj.has(Schedule.PREF_KEY))
        assertEquals(scheduleEmpty, backupObj.getString(Schedule.PREF_KEY))
    }

    @Test
    fun outOfOrderScheduleStampsNeverOverwriteNewerSchedule() {
        val sp = HostRuntime.settings()!!

        // stamp=200 先到达，写入 S_new
        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("json", scheduleNew)
                    .putExtra("stamp", 200L),
            ),
        )
        assertEquals(scheduleNew, sp.getString(Schedule.PREF_KEY, ""))

        // 乱序迟到的 stamp=100（携带旧 S_old）绝不能覆盖 S_new
        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("json", scheduleOld)
                    .putExtra("stamp", 100L),
            ),
        )
        assertEquals(scheduleNew, sp.getString(Schedule.PREF_KEY, ""))

        // 乱序迟到的 op=clear (stamp=150) 同样不能清空 S_new
        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("op", "clear")
                    .putExtra("stamp", 150L),
            ),
        )
        assertEquals(scheduleNew, sp.getString(Schedule.PREF_KEY, ""))

        // 更高戳 stamp=300 正常覆盖
        CoreCommands.handleSchedule(
            CmdContext(
                Intent().putExtra("action", "schedule")
                    .putExtra("json", scheduleOld)
                    .putExtra("stamp", 300L),
            ),
        )
        assertEquals(scheduleOld, sp.getString(Schedule.PREF_KEY, ""))
    }

    @Test
    fun noopAutoCommandDoesNotTriggerPersistOrBumpStamp() {
        val sp = HostRuntime.settings()!!
        val initialStamp = 123_456L
        sp.edit()
            .putBoolean(SettingKeys.AUTO_ON.key, true)
            .putString(SettingKeys.ATTR.key, "力量")
            .putLong(SettingsStamp.KEY, initialStamp)
            .commit()
        HostRuntime.autoEnabled = true

        // 看门狗补发 CMD("auto")（auto_on 已为 true 且未改 attr）→ 不得 persist、不得盖新 __at
        CoreCommands.handleAuto(
            CmdContext(
                Intent().putExtra("action", "auto")
                    .putExtra("src", "watchdog"),
            ),
        )
        assertEquals(initialStamp, sp.getLong(SettingsStamp.KEY, 0L))

        // 带相同 attr 再发一次同样是无变化 → 不得盖新 __at
        CoreCommands.handleAuto(
            CmdContext(
                Intent().putExtra("action", "auto")
                    .putExtra("attr", "力量"),
            ),
        )
        assertEquals(initialStamp, sp.getLong(SettingsStamp.KEY, 0L))

        // 真正变更 attr="智力" 时才 persist 并更新 __at
        CoreCommands.handleAuto(
            CmdContext(
                Intent().putExtra("action", "auto")
                    .putExtra("attr", "智力"),
            ),
        )
        assertEquals("智力", sp.getString(SettingKeys.ATTR.key, ""))
        assertTrue(sp.getLong(SettingsStamp.KEY, 0L) > initialStamp)
    }

    @Test
    fun setOptionDoesNotPersistOnInvalidOrUnchangedValue() {
        val sp = HostRuntime.settings()!!
        val initialStamp = 100_000L
        sp.edit()
            .putInt(SettingKeys.STAMINA_FLOOR.key, 30)
            .putLong(SettingsStamp.KEY, initialStamp)
            .commit()

        assertFalse(HostRuntime.setOption("unknown_key", "123"))
        assertEquals(initialStamp, sp.getLong(SettingsStamp.KEY, 0L))

        assertFalse(HostRuntime.setOption(SettingKeys.STAMINA_FLOOR.key, "99999"))
        assertEquals(initialStamp, sp.getLong(SettingsStamp.KEY, 0L))

        assertTrue(HostRuntime.setOption(SettingKeys.STAMINA_FLOOR.key, "30"))
        assertEquals(initialStamp, sp.getLong(SettingsStamp.KEY, 0L))

        assertTrue(HostRuntime.setOption(SettingKeys.STAMINA_FLOOR.key, "45"))
        assertEquals(45, sp.getInt(SettingKeys.STAMINA_FLOOR.key, 0))
        assertTrue(sp.getLong(SettingsStamp.KEY, 0L) > initialStamp)
    }

    @Test
    fun freshReinstallRecoversScheduleFromHostWhenLocalMissing() {
        val t0 = System.currentTimeMillis() + 1_000L
        // 全新安装：主存没有任何 schedule_json
        assertFalse(Store.settingsJson(app).has(Schedule.PREF_KEY))

        val hostBackup = JSONObject()
            .put(Schedule.PREF_KEY, scheduleOld)
            .put(SettingsStamp.KEY, t0)
            .toString()

        Store.receiveHostSettings(app, hostBackup, now = t0)
        assertEquals(scheduleOld, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertEquals(
            scheduleOld,
            app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).getString(Schedule.PREF_KEY, ""),
        )
    }

    @Test
    fun backendSaveScheduleCommitsBothPrefsAndSendsMonotonicStamp() {
        val backend = Backend(app)
        val model1 = Schedule.parse(scheduleOld)
        val model2 = Schedule.parse(scheduleNew)

        shadowOf(app).clearBroadcastIntents()
        backend.saveSchedule(model1)
        backend.saveSchedule(model2)

        assertEquals(scheduleNew, app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).getString(Schedule.PREF_KEY, ""))
        assertEquals(scheduleNew, Store.settingsJson(app).getString(Schedule.PREF_KEY))
        assertTrue(Schedule.PREF_KEY in Store.pendingKeyAts(app))

        val cmdIntents = shadowOf(app).broadcastIntents.filter {
            it.action == Backend.ACTION_CMD && it.getStringExtra("action") == "schedule"
        }
        assertEquals(2, cmdIntents.size)
        val stamp1 = cmdIntents[0].getLongExtra("stamp", 0L)
        val stamp2 = cmdIntents[1].getLongExtra("stamp", 0L)
        assertTrue("stamp 必须大于 0 且严格单调递增: $stamp1 vs $stamp2", stamp1 > 0L && stamp2 > stamp1)
    }

    @Test
    fun statusReceiverWrapsAutoOnWriteInApplyingFromHostGuard() {
        val ui = app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        var sawMirrorOutsideHostGuard = false
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ModulePrefs.KEY_AUTO_ON && !Store.applyingFromHost) {
                sawMirrorOutsideHostGuard = true
            }
        }
        ui.registerOnSharedPreferenceChangeListener(listener)
        try {
            val intent = Intent(HostRuntime.ACTION_STATUS)
                .putExtra("state", "运行中")
                .putExtra("auto_on", true)
            StatusReceiver().onReceive(app, intent)
            assertTrue(ui.getBoolean(ModulePrefs.KEY_AUTO_ON, false))
            assertFalse("StatusReceiver 回写 auto_on 时 applyingFromHost 必须为 true", sawMirrorOutsideHostGuard)
            assertFalse("退出 StatusReceiver 后 applyingFromHost 必须复位为 false", Store.applyingFromHost)
        } finally {
            ui.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    @Test
    fun sideStoreApplySettingsIgnoresChangedKeysMetadata() {
        val t0 = System.currentTimeMillis() + 1_000L
        val payload = JSONObject()
            .put(Schedule.PREF_KEY, scheduleNew)
            .put(SettingsStamp.KEY, t0)
            .put(Store.KEY_CHANGED_KEYS, JSONArray().put(Schedule.PREF_KEY))
            .toString()

        val changed = SideStore.applySettings(app, payload)
        assertEquals(1, changed)
        val sp = HostRuntime.settings()!!
        assertEquals(scheduleNew, sp.getString(Schedule.PREF_KEY, ""))
        assertFalse(sp.contains(Store.KEY_CHANGED_KEYS))
        assertNotNull(sp.getString(Schedule.PREF_KEY, null))
    }
}

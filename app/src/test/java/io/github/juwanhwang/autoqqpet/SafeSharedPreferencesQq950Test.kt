package io.github.juwanhwang.autoqqpet

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.SideStore
import io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.SettingsStamp
import io.github.juwanhwang.autoqqpet.store.Store
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 复现并回归验证 QQ 9.5.0 `SharedPreferencesProxy` 把小 `Long` 序列化为 `<int>` 并在 `getLong` 抛 `ClassCastException` 的故障。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafeSharedPreferencesQq950Test {

    /**
     * 模拟 QQ 9.5.0 `com.tencent.mqq.shared_file_accessor.SharedPreferencesProxy`：
     * - `putLong(key, value)` 当值落在 `Int` 范围内时按 `Integer` 存盘（如 `pend.sec = 1800L` 落盘为 `<int value="1800"/>`）；
     * - `getLong` / `getInt` / `getFloat` / `getBoolean` 直接强制类型转换，类型不符必抛 `ClassCastException`。
     */
    private class Qq950ProxyPrefs : SharedPreferences {
        val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            if (map.containsKey(key)) map[key] as String? else defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (map.containsKey(key)) map[key] as MutableSet<String>? else defValues
        override fun getInt(key: String?, defValue: Int): Int =
            if (map.containsKey(key)) map[key] as Int else defValue
        override fun getLong(key: String?, defValue: Long): Long =
            if (map.containsKey(key)) map[key] as Long else defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            if (map.containsKey(key)) map[key] as Float else defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (map.containsKey(key)) map[key] as Boolean else defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var cleared = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) staged[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) staged[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) staged[key] = value }
            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) {
                    // QQ 9.5.0 SharedPreferencesProxy 实机行为：小 Long 被收窄成 Integer
                    staged[key] = if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) value.toInt() else value
                }
            }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) staged[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) staged[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removed += key }
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (cleared) map.clear()
                removed.forEach { map.remove(it) }
                map.putAll(staged)
            }
        }
    }

    private class ProxyPrefsContext(
        base: Context,
        private val buckets: MutableMap<String, Qq950ProxyPrefs> = LinkedHashMap(),
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            buckets.getOrPut(name.orEmpty()) { Qq950ProxyPrefs() }
    }

    @After
    fun tearDown() {
        HostRuntime.daily = null
        HostRuntime.testContextOverride = null
    }

    @Test
    fun safeSharedPreferencesPreventsQq950ClassCastOnAllPrimitiveGetters() {
        val raw = Qq950ProxyPrefs()
        raw.edit()
            .putLong("pend.sec", 1800L)
            .putLong("work_career", 5L)
            .putLong("large_ts", 1_798_681_627_000L)
            .putString("str_num", "42")
            .commit()
        raw.map["int_as_long"] = 77L
        raw.map["bool_as_int"] = 1
        raw.map["float_as_int"] = 3

        // 确认裸 QQ 9.5.0 proxy 对 pend.sec 确实会直接抛 ClassCastException
        try {
            raw.getLong("pend.sec", 0L)
            fail("预期裸 Qq950ProxyPrefs.getLong 抛出 ClassCastException")
        } catch (_: ClassCastException) {
            // expected
        }

        val safe = SafeSharedPreferences.wrap(raw)
        assertEquals(1800L, safe.getLong("pend.sec", 0L))
        assertEquals(5L, safe.getLong("work_career", 0L))
        assertEquals(1_798_681_627_000L, safe.getLong("large_ts", 0L))
        assertEquals(42L, safe.getLong("str_num", 0L))
        assertEquals(77, safe.getInt("int_as_long", 0))
        assertEquals(true, safe.getBoolean("bool_as_int", false))
        assertEquals(3f, safe.getFloat("float_as_int", 0f), 0.001f)
        assertEquals("1800", safe.getString("pend.sec", ""))
        // 包装幂等与 equals 语义保持一致（DailyStore.registeredPrefs 去重依赖）
        assertTrue(SafeSharedPreferences.wrap(safe) === safe)
        assertEquals(safe, SafeSharedPreferences.wrap(raw))
    }

    @Test
    fun dailyStoreSettingKeysSideStoreAndStatusSnapshotSurviveQq950Proxy() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val proxyCtx = ProxyPrefsContext(base)
        HostRuntime.testContextOverride = proxyCtx

        // 1) SettingKeys + SideStore：work_career / card_career / SettingsStamp 均受保护
        val rawSettings = proxyCtx.getSharedPreferences("autoqqpet_settings", Context.MODE_PRIVATE)
        rawSettings.edit()
            .putLong(SettingKeys.WORK_CAREER.key, 5L)
            .putLong(SettingKeys.CARD_CAREER.key, 3L)
            .putLong(SettingsStamp.KEY, 1234L)
            .putLong(SettingsStamp.MODE, 567L)
            .commit()
        assertEquals(5L, SettingKeys.long(rawSettings, SettingKeys.WORK_CAREER))
        assertEquals(3L, SettingKeys.long(rawSettings, SettingKeys.CARD_CAREER))
        val backupJson = JSONObject(SideStore.buildSettingsBackupJson(rawSettings))
        assertEquals(1234L, backupJson.getLong(SettingsStamp.KEY))
        assertEquals(567L, backupJson.getLong(SettingsStamp.MODE))
        assertTrue("pend.sec 必须在 Store.LONG_KEYS 内", "pend.sec" in Store.LONG_KEYS)

        // 2) DailyStore + StatusSnapshot.build：模拟真机 setPending 写入 pend.sec=1800L 落成 <int> 后立即拼快照
        val daily = DailyStore(proxyCtx, accountUin = { "2444767593" })
        val now = System.currentTimeMillis()
        daily.setPending(
            storyId = "6400_10_qq950_test",
            kind = "work",
            expectedEndMillis = now + 1_800_000L,
            durationMin = 30,
            sub = 101L,
            expected = 500,
            name = "打扫书店",
            career = 5L,
            durationSec = 1800L,
            dispatchedAtMs = now,
        )
        assertEquals(1800L, daily.pendingDurationSec())
        assertEquals(101L, daily.pendingSub())
        assertEquals(5L, daily.pendingCareer())
        assertEquals(0L, daily.pendingDeductedSec())

        HostRuntime.daily = daily
        HostRuntime.autoEnabled = true
        HostRuntime.view.story = null
        HostRuntime.view.storyConfirmedIdle = false

        val snapJson = StatusSnapshot.build(HostRuntime, nextWakeAt = now + 60_000L, netBadAt = 0L)
        val snap = JSONObject(snapJson)
        val task = snap.optJSONObject("task")
        assertNotNull("QQ 9.5.0 下 StatusSnapshot.build 不得因 pend.sec 强转崩溃或丢失 task", task)
        assertEquals("6400_10_qq950_test", task!!.getString("story_id"))
        assertEquals(1800L, task.getLong("total_sec"))
        assertEquals("打扫书店", task.getString("name"))
    }
}

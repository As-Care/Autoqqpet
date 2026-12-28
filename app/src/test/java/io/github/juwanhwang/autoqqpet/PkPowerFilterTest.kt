package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.cmd.CmdContext
import io.github.juwanhwang.autoqqpet.hook.cmd.CommandRouter
import io.github.juwanhwang.autoqqpet.hook.cmd.CommandSpec
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.service.FriendApi
import io.github.juwanhwang.autoqqpet.store.SettingKeys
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PkPowerFilterTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var policy: FriendPolicy

    interface DummyCb {
        fun onResult(code: Int, data: ByteArray?, extras: android.os.Bundle?)
    }

    class ScriptedDelegate {
        companion object {
            @Volatile var handler: ((ByteArray, String, Int, Int) -> Pair<Int, ByteArray>)? = null
        }

        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: DummyCb) {
            val h = handler ?: run { cb.onResult(-1, null, null); return }
            val (code, resp) = h(body, oidbName, cmd, sub)
            cb.onResult(code, resp, null)
        }
    }

    private fun scriptedService(handler: (ByteArray, String, Int, Int) -> Pair<Int, ByteArray>): QQPetService {
        ScriptedDelegate.handler = handler
        val cl = object : ClassLoader(PkPowerFilterTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") ScriptedDelegate::class.java
                else super.loadClass(name, resolve)
        }
        return QQPetService(QQPetBridge(cl))
    }

    private fun ownProfileResp(uin: String = "10001", petId: String = "pet_self") = pb {
        msg(1) { str(1, "团子"); str(5, uin); str(8, petId) }
    }

    private fun attrsResp(strVal: Long, intVal: Long, charmVal: Long) = pb {
        msg(1) { str(3, "力量$strVal/0 智力$intVal/0 魅力$charmVal/0") }
    }

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE).edit().clear().commit()
        policy = FriendPolicy(app)
        HostRuntime.testContextOverride = app
        HostRuntime.policy = policy
        HostRuntime.friends = null
        HostRuntime.service = null
        HostRuntime.selfUin = "10001"
        ScriptedDelegate.handler = null
    }

    @After
    fun tearDown() {
        ScriptedDelegate.handler = null
        HostRuntime.testContextOverride = null
        HostRuntime.policy = null
        HostRuntime.friends = null
        HostRuntime.service = null
        HostRuntime.selfUin = null
    }

    @Test
    fun pkMarginDefaultUnchangedAndRangeWidenedTo10000() {
        assertEquals(83, SettingKeys.PK_MARGIN.default)
        assertEquals(50L..10_000L, SettingKeys.PK_MARGIN.range)
        assertNull(SettingKeys.coerce(SettingKeys.PK_MARGIN, "49"))
        assertEquals(50, SettingKeys.coerce(SettingKeys.PK_MARGIN, "50"))
        assertEquals(83, SettingKeys.coerce(SettingKeys.PK_MARGIN, "83"))
        assertEquals(250, SettingKeys.coerce(SettingKeys.PK_MARGIN, "250"))
        assertEquals(10_000, SettingKeys.coerce(SettingKeys.PK_MARGIN, "10000"))
        assertNull(SettingKeys.coerce(SettingKeys.PK_MARGIN, "10001"))
    }

    @Test
    fun designatedWhitelistPredicateRequiresModeWlAndNonEmptyList() {
        policy.setPkListMode(FriendPolicy.MODE_BL)
        policy.setPkList(listOf("20001"))
        assertFalse(policy.isPkDesignatedWhitelist())

        policy.setPkListMode(FriendPolicy.MODE_WL)
        policy.setPkList(emptyList())
        assertFalse("空白名单语义为不限所有人，不应跳过战力过滤", policy.isPkDesignatedWhitelist())

        policy.setPkList(listOf("20001"))
        assertTrue(policy.isPkDesignatedWhitelist())
    }

    @Test
    fun designatedWhitelistBypassesPowerLimitProbeAndProbeTruncation() {
        val powerReads = AtomicInteger(0)
        val svc = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.JOB_TREE.command -> {
                    powerReads.incrementAndGet()
                    0 to attrsResp(100, 100, 100)
                }
                else -> 0 to ByteArray(0)
            }
        }
        policy.setPkListMode(FriendPolicy.MODE_WL)
        policy.setPkList(listOf("20012"))
        val fm = FriendManager(svc, policy, selfUin = "10001")

        // 目标排在第 12 位（超出 PK_PROBE=8），且战力是自身 500 倍
        val pool = (1..12).map { i ->
            FriendApi.Friend("200${i.toString().padStart(2, '0')}", "pet_$i", 0L, if (i == 12) 500_000L else 10L, "友$i")
        }
        val pick = fm.pickOpponent(pool, marginPct = 50)
        assertNotNull(pick)
        assertEquals("20012", pick!!.uin)
        assertEquals("白名单指定好友应跳过战力探测包", 0, powerReads.get())
    }

    @Test
    fun designatedWhitelistFallsBackToFullRosterWhenNotInShortPool() {
        val svc = scriptedService { _, _, cmd, _ ->
            if (cmd == Commands.OWN_PROFILE.command) 0 to ownProfileResp() else 0 to ByteArray(0)
        }
        policy.setPkListMode(FriendPolicy.MODE_WL)
        policy.setPkList(listOf("90001"))
        val fm = FriendManager(svc, policy, selfUin = "10001")

        val shortPool = listOf(FriendApi.Friend("20001", "pet_1", 0, 100, "甲"))
        val fullRoster = listOf(FriendApi.Friend("90001", "pet_90001", 0, 9_999_999L, "大号"))
        val pick = fm.pickOpponent(shortPool, marginPct = 83, fallbackPool = { fullRoster })
        assertNotNull(pick)
        assertEquals("90001", pick!!.uin)
    }

    @Test
    fun emptyWhitelistAndBlacklistStillEnforcePkMarginUpTo10000() {
        val svc = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.JOB_TREE.command -> 0 to attrsResp(100, 100, 100) // 我方战力 = 300
                else -> 0 to ByteArray(0)
            }
        }
        val fm = FriendManager(svc, policy, selfUin = "10001")
        val strongOpp = listOf(FriendApi.Friend("30001", "pet_30001", 0L, 15_000L, "强者")) // 50 倍于我方（5000%）

        // 空白名单：仍受 pk_margin 约束
        policy.setPkListMode(FriendPolicy.MODE_WL)
        policy.setPkList(emptyList())
        assertNull(fm.pickOpponent(strongOpp, marginPct = 83))
        assertEquals("30001", fm.pickOpponent(strongOpp, marginPct = 5_000)?.uin)

        // 黑名单模式：仍受 pk_margin 约束，且允许配到 10000%
        policy.setPkListMode(FriendPolicy.MODE_BL)
        policy.setPkList(emptyList())
        assertNull(fm.pickOpponent(strongOpp, marginPct = 100))
        assertEquals("30001", fm.pickOpponent(strongOpp, marginPct = 10_000)?.uin)
    }

    @Suppress("UNCHECKED_CAST")
    private fun runCommandSync(action: String, intent: Intent) {
        val field = CommandRouter::class.java.getDeclaredField("table").apply { isAccessible = true }
        val table = field.get(CommandRouter) as Map<String, CommandSpec>
        table.getValue(action).run(CmdContext(intent))
    }

    @Test
    fun updatingPkMarginOrPkListClears30MinNoOpponentCooldown() {
        val svc = scriptedService { _, _, cmd, _ ->
            if (cmd == Commands.OWN_PROFILE.command) 0 to ownProfileResp() else 0 to ByteArray(0)
        }
        val fm = FriendManager(svc, policy, selfUin = "10001")
        HostRuntime.friends = fm

        fm.pkNoOppUntilMs = System.currentTimeMillis() + 30 * 60_000L
        runCommandSync("setopt", Intent().putExtra("action", "setopt").putExtra("key", SettingKeys.PK_MARGIN.key).putExtra("value", "500"))
        assertEquals("调整 pk_margin 后应立刻清掉无对手冷却", 0L, fm.pkNoOppUntilMs)

        fm.pkNoOppUntilMs = System.currentTimeMillis() + 30 * 60_000L
        runCommandSync("pklist", Intent().putExtra("action", "pklist").putExtra("op", "set").putExtra("uins", "20001").putExtra("mode", "wl"))
        assertEquals("调整 PK 名单后应立刻清掉无对手冷却", 0L, fm.pkNoOppUntilMs)
    }
}

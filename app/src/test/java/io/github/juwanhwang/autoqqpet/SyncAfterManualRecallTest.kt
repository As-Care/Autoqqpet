package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.hook.cmd.CmdContext
import io.github.juwanhwang.autoqqpet.hook.cmd.CommandRouter
import io.github.juwanhwang.autoqqpet.hook.cmd.CommandSpec
import io.github.juwanhwang.autoqqpet.hook.cmd.CoreCommands
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.SideTasks
import io.github.juwanhwang.autoqqpet.optimizer.TaskClock
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.StoryStatus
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
class SyncAfterManualRecallTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var daily: DailyStore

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

    private fun scriptedService(handler: (ByteArray, String, Int, Int) -> Pair<Int, ByteArray>): QQPetService {
        ScriptedDelegate.handler = handler
        val cl = object : ClassLoader(SyncAfterManualRecallTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") ScriptedDelegate::class.java
                else super.loadClass(name, resolve)
        }
        return QQPetService(QQPetBridge(cl))
    }

    private fun f32(field: Int, v: Float): ByteArray {
        val bits = v.toRawBits()
        return byteArrayOf(((field shl 3) or 5).toByte(), bits.toByte(), (bits shr 8).toByte(), (bits shr 16).toByte(), (bits shr 24).toByte())
    }

    private fun ownProfileResp() = pb {
        msg(1) { str(1, "团子"); str(5, "10001"); str(8, "pet_self") }
    }

    private fun valuesResp(hunger: Float = 90f, clean: Float = 90f, gold: Float = 5000f) = pb {
        msg(1) {
            msg(1) { raw(f32(3, 90f)) }
            msg(2) { raw(f32(3, hunger)) }
            msg(3) { raw(f32(3, clean)) }
            msg(4) { raw(f32(3, 90f)) }
            msg(5) { raw(f32(3, gold)) }
        }
    }

    private fun storyStatusResp(
        storyId: String,
        stateCode: Long,
        remainingSec: Long,
        durationSec: Long,
        startedAtSec: Long,
        recallable: Boolean = false,
    ) = pb {
        msg(1) {
            num(1, stateCode)
            num(2, remainingSec)
            num(3, durationSec)
            num(4, startedAtSec)
            num(5, if (recallable) 1L else 0L)
        }
        str(2, storyId)
    }

    private fun settleOkResp(name: String = "数学") = pb {
        msg(1) {
            str(7, name)
            str(12, "未获得完整收益")
        }
    }

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(HostRuntime.SETTINGS, Context.MODE_PRIVATE).edit().clear().commit()
        SideTasks.resetDueForTest()
        daily = DailyStore(app)
        HostRuntime.testContextOverride = app
        HostRuntime.daily = daily
        HostRuntime.service = null
        HostRuntime.runner = null
        HostRuntime.scheduler = null
        HostRuntime.autoEnabled = false
        HostRuntime.lastState = "待命"
        HostRuntime.view.resetForAccountSwitch()
        ScriptedDelegate.handler = null
    }

    @After
    fun tearDown() {
        ScriptedDelegate.handler = null
        HostRuntime.testContextOverride = null
        HostRuntime.daily = null
        HostRuntime.service = null
        HostRuntime.runner = null
        HostRuntime.scheduler = null
        HostRuntime.autoEnabled = false
        HostRuntime.lastState = "待命"
        HostRuntime.view.resetForAccountSwitch()
    }

    @Test
    fun syncAfterManualRecallNeverResurrectsOldStudyCountdownAcrossRefreshAndNextTick() {
        val now = System.currentTimeMillis()
        val startedAtSec = (now - 300_000L) / 1000L
        val runningStudy = StoryStatus("6100_1", stateCode = 50, remainingSeconds = 2400, durationSeconds = 2700, startedAt = startedAtSec, recallable = true)
        daily.setPending("6100_1", "study", now + 2_400_000L, 45, name = "数学", durationSec = 2700, dispatchedAtMs = now - 300_000L)
        daily.noteStarted("6100_1")
        HostRuntime.view.noteStory(runningStudy, true)
        HostRuntime.lastState = "started:study:数学"
        HostRuntime.autoEnabled = true

        val svc = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.DISPLAY.command -> 0 to valuesResp()
                Commands.STORY_STATUS.command -> 0 to storyStatusResp("6100_1", stateCode = 0, remainingSec = 0, durationSec = 2700, startedAtSec = startedAtSec, recallable = false)
                Commands.STORY_SETTLE.command -> 0 to settleOkResp("数学")
                else -> 0 to ByteArray(0)
            }
        }
        HostRuntime.service = svc

        // 断言 ①：handleRefresh 推的第 1 帧快照 task == null 且状态不再是 started:study:...
        CoreCommands.handleRefresh(CmdContext(Intent().putExtra("action", "refresh")), triggerTick = false)
        assertNull(HostRuntime.view.story)
        assertTrue(HostRuntime.view.storyConfirmedIdle)
        assertFalse("刷新确认空闲后状态不得停留在旧上课串", HostRuntime.lastState.startsWith("started:study"))
        val snap1 = JSONObject(StatusSnapshot.build(HostRuntime, 0L, 0L))
        assertTrue("第 1 帧快照 task 必须为 null", snap1.isNull("task"))

        // 断言 ②：紧随其后的 AutoRunner.tick() 走完 settlePhase 并命中 10s task-gap 返回 idle:任务间隔后，
        // view.story 仍为 null，第 2 帧快照 task 绝不复活旧上课倒计时
        val sched = RecordingScheduler()
        val cfg = RunnerConfig(
            taskGapSec = 10,
            settleClaimOn = true,
            settleViewOn = false,
            checkinFoodOn = false,
            mailClaimOn = false,
            attrReadOn = false,
            expReadOn = false,
            hiredPollOn = false,
            sparkOn = false,
            sparkRemindOn = false,
            sparkTonightOn = false,
            coinBagOn = false,
        )
        val runner = AutoRunner(
            service = svc,
            daily = daily,
            friends = null,
            policy = null,
            scheduler = sched,
            config = cfg,
            log = {},
            view = HostRuntime.view,
        )
        val tickRes = runner.tick()
        assertEquals("idle:任务间隔", tickRes)
        assertEquals("", daily.pendingId())
        assertNull(HostRuntime.view.story)
        assertTrue(HostRuntime.view.storyConfirmedIdle)
        val snap2 = JSONObject(StatusSnapshot.build(HostRuntime, 0L, 0L))
        assertTrue("第 2 帧快照 task 必须仍为 null，绝不能复活旧上课倒计时", snap2.isNull("task"))
    }

    @Test
    fun taskClockAndStatusSnapshotRejectZeroRemainingRecalledStory() {
        val now = System.currentTimeMillis()
        val startSec = (now - 300_000L) / 1000L
        // 断言 ③：TaskClock.endAt 与 StatusSnapshot.build 直接喂入 remainingSeconds=0 均不产出未来 ends_at
        assertEquals(now, TaskClock.endAt(startSec, 2700L, now, remainingSec = 0L))

        val deadStory = StoryStatus("6100_dead", stateCode = 0, remainingSeconds = 0, durationSeconds = 2700, startedAt = startSec, recallable = false)
        HostRuntime.view.noteStory(deadStory, true)
        assertNull(HostRuntime.view.story)
        val snap = JSONObject(StatusSnapshot.build(HostRuntime, 0L, 0L))
        assertTrue(snap.isNull("task"))
    }

    @Test
    fun pausedRefreshClearsPendingWhileNetworkErrorPreservesRunningStory() {
        val now = System.currentTimeMillis()
        val startSec = (now - 300_000L) / 1000L
        val active = StoryStatus("6100_2", stateCode = 50, remainingSeconds = 2400, durationSeconds = 2700, startedAt = startSec, recallable = true)

        // 断言 ④a：网络失败（status 超时/错误）不误清正在运行的 view.story
        HostRuntime.autoEnabled = false
        HostRuntime.view.noteStory(active, true)
        HostRuntime.service = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.STORY_STATUS.command -> -1 to ByteArray(0) // 模拟网络失败
                else -> 0 to ByteArray(0)
            }
        }
        CoreCommands.handleRefresh(CmdContext(Intent().putExtra("action", "refresh")))
        assertNotNull("网络失败不应误清进行中的 view.story", HostRuntime.view.story)
        assertFalse(HostRuntime.view.storyConfirmedIdle)

        // 断言 ④b：!autoEnabled 下确认空闲，清空未到期 pending 且快照 task == null
        daily.setPending("6100_2", "study", now + 2_400_000L, 45, name = "数学", durationSec = 2700, dispatchedAtMs = now - 300_000L)
        HostRuntime.service = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.DISPLAY.command -> 0 to valuesResp()
                Commands.STORY_STATUS.command -> 0 to storyStatusResp("6100_2", stateCode = 0, remainingSec = 0, durationSec = 2700, startedAtSec = startSec)
                else -> 0 to ByteArray(0)
            }
        }
        CoreCommands.handleRefresh(CmdContext(Intent().putExtra("action", "refresh")))
        assertEquals("暂停态确认空闲应清空旧 pending", "", daily.pendingId())
        assertTrue("暂停态提前召回后应标记已结算，防止恢复托管后按标称时长覆写台账", daily.isSettled("6100_2"))
        assertTrue(HostRuntime.view.storyConfirmedIdle)
        val snap = JSONObject(StatusSnapshot.build(HostRuntime, 0L, 0L))
        assertTrue(snap.isNull("task"))
    }

    @Test
    fun manualRecallCommandClearsPendingAndColdRestartStillUsesPendingFallback() {
        val now = System.currentTimeMillis()
        val startSec = (now - 300_000L) / 1000L
        // 断言 ⑤a：TaskCommands recall 成功后清 pending、置空 view.story、推帧 task == null
        daily.setPending("6400_9", "work", now + 2_400_000L, 45, name = "商演", durationSec = 2700, dispatchedAtMs = now - 300_000L)
        HostRuntime.view.noteStory(StoryStatus("6400_9", 51, 2400, 2700, startSec, true), true)
        HostRuntime.service = scriptedService { _, _, cmd, _ ->
            when (cmd) {
                Commands.OWN_PROFILE.command -> 0 to ownProfileResp()
                Commands.STORY_STATUS.command -> 0 to storyStatusResp("6400_9", 51, 2400, 2700, startSec, true)
                Commands.STORY_SETTLE.command -> 0 to settleOkResp("商演")
                else -> 0 to ByteArray(0)
            }
        }
        @Suppress("UNCHECKED_CAST")
        val tableField = CommandRouter::class.java.getDeclaredField("table").apply { isAccessible = true }
        val table = tableField.get(CommandRouter) as Map<String, CommandSpec>
        table.getValue("recall").run(CmdContext(Intent().putExtra("action", "recall").putExtra("mode", "immediate")))
        assertEquals("", daily.pendingId())
        assertNull(HostRuntime.view.story)
        assertTrue(HostRuntime.view.storyConfirmedIdle)
        assertTrue(JSONObject(StatusSnapshot.build(HostRuntime, 0L, 0L)).isNull("task"))

        // 断言 ⑤b：冷启动重启（view.story == null && !storyConfirmedIdle && pendingEnd > now）仍用 pending 兜底
        HostRuntime.view.resetForAccountSwitch()
        assertFalse(HostRuntime.view.storyConfirmedIdle)
        daily.setPending("6100_cold", "study", now + 1_800_000L, 45, name = "冷启课", durationSec = 2700, dispatchedAtMs = now - 900_000L)
        val coldSnap = JSONObject(StatusSnapshot.build(HostRuntime, 0L, 0L))
        assertFalse("冷启动兜底不得回归", coldSnap.isNull("task"))
        assertEquals("6100_cold", coldSnap.getJSONObject("task").getString("story_id"))
    }
}

package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.keepalive.StatusReceiver
import io.github.juwanhwang.autoqqpet.keepalive.StatusStore
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.LoginGuard
import io.github.juwanhwang.autoqqpet.optimizer.NetHealth
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeSchedule
import io.github.juwanhwang.autoqqpet.optimizer.TickStatus
import io.github.juwanhwang.autoqqpet.pet.OidbPacer
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.Phase
import io.github.juwanhwang.autoqqpet.ui.screens.lostStageSubtitle
import io.github.juwanhwang.autoqqpet.ui.screens.offlineStageText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineStopAndPacingTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        StatusStore.offlineStopped = false
        StatusStore.autoOn = false
        StatusStore.netBadAt = 0L
        StatusStore.status = "未启动"
    }

    @Test
    fun netHealthTransitionsToStoppedAfterConsecutiveFailuresAndResets() {
        var now = 10_000L
        val net = NetHealth(threshold = 2, stopThreshold = 3, clock = { now })

        // 第 1 轮失败：未告警、未停机
        assertFalse(net.round(true))
        assertEquals(1, net.fails)
        assertEquals(0L, net.staleAt)
        assertFalse(net.stopped)
        assertEquals(90_000L, NetHealth.retryBaseDelayMs(net.fails))

        // 第 2 轮失败：进入 staleAt，仍未停机，退避升至 180s
        now = 110_000L
        assertTrue(net.round(true))
        assertEquals(2, net.fails)
        assertEquals(110_000L, net.staleAt)
        assertFalse(net.stopped)
        assertEquals(180_000L, NetHealth.retryBaseDelayMs(net.fails))

        // 第 3 轮失败：达到停机阈值
        now = 300_000L
        assertFalse(net.round(true))
        assertEquals(3, net.fails)
        assertTrue(net.stopped)

        // 重置或恢复正常后归零
        net.reset()
        assertEquals(0, net.fails)
        assertEquals(0L, net.staleAt)
        assertFalse(net.stopped)
    }

    @Test
    fun notificationShowsOfflineStoppedTitleAndMessageEvenIfOldTaskTextRemains() {
        val stopped = KeepAliveService.formatNotification(
            autoOn = false,
            offlineStopped = true,
            state = "started:work:编织安眠美梦",
            healthy = false,
            hbSec = 5,
            wakeSec = -1,
        )
        assertEquals("QQ 宠物托管 · 已停止", stopped.title)
        assertEquals("QQ貌似掉线了，宠物托管已停止，请检查QQ在线状态", stopped.text)
        assertEquals("QQ貌似掉线了，宠物托管已停止，请检查QQ在线状态", stopped.bigText)

        val running = KeepAliveService.formatNotification(
            autoOn = true,
            offlineStopped = false,
            state = "started:work:编织安眠美梦",
            healthy = true,
            hbSec = 5,
            wakeSec = 300,
        )
        assertEquals("QQ 宠物托管 · 运行中", running.title)
        assertEquals("正在打工 · 编织安眠美梦", running.text)
        assertEquals("正常 · 心跳 5秒前 · 下次唤醒 5分后", running.statusLine)

        val busyRaw = KeepAliveService.formatNotification(
            autoOn = true,
            offlineStopped = false,
            state = "busy:6100_043fdd44-9b71-41ae-a8ce-1e9e97130fea 剩74s（30s 后扫福袋）",
            healthy = true,
            hbSec = 3,
            wakeSec = 52,
        )
        assertFalse(busyRaw.text.contains("6100_"))
        assertEquals("正在上课 · 剩 1分14秒（30s 后扫福袋）", busyRaw.text)

        val snapJson = """{"config":{"mode":"auto"},"task":{"story_id":"6100_abc","kind":"study","name":"格斗训练","remaining_sec":74,"ends_at":1074000}}"""
        val withSnap = KeepAliveService.formatNotification(
            autoOn = true,
            offlineStopped = false,
            state = "busy:6100_abc 剩74s（5min 后复查）",
            healthy = true,
            hbSec = 3,
            wakeSec = 52,
            snapshotJson = snapJson,
            nowMs = 1_000_000L,
        )
        assertEquals("QQ 宠物托管 · 运行中 · 最优调度", withSnap.title)
        assertEquals("正在上课 · 格斗训练 · 剩 1分14秒", withSnap.text)

        val paused = KeepAliveService.formatNotification(
            autoOn = false,
            offlineStopped = false,
            state = "已暂停",
            healthy = false,
            hbSec = 5,
            wakeSec = -1,
        )
        assertEquals("QQ 宠物托管 · 已暂停", paused.title)
        assertEquals("已暂停", paused.text)
    }

    @Test
    fun statusReceiverPersistsOfflineStoppedAndStartAutoClearsIt() {
        val receiver = StatusReceiver()
        receiver.onReceive(
            app,
            Intent("io.github.juwanhwang.autoqqpet.STATUS")
                .putExtra("state", TickStatus.OFFLINE_STOPPED)
                .putExtra("auto_on", false)
                .putExtra("offline_stopped", true)
                .putExtra("next_wake_at", 0L)
                .putExtra("net_bad_at", 123_456L),
        )
        assertTrue(StatusStore.offlineStopped)
        assertFalse(StatusStore.autoOn)
        assertTrue(app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).getBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, false))

        // 手动重新开启托管后清除掉线停机标记
        val backend = Backend(app)
        backend.startAuto()
        assertFalse(StatusStore.offlineStopped)
        assertTrue(StatusStore.autoOn)
        assertFalse(app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).getBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, true))
    }

    @Test
    fun oidbPacerEnforcesSpacingWithoutBursting() {
        var now = 1_000L
        val sleeps = mutableListOf<Long>()
        val pacer = OidbPacer(
            minGapMs = 600L,
            maxGapMs = 600L,
            clock = { now },
            nextGap = { 600L },
            sleeper = { ms ->
                sleeps += ms
                now += ms
            },
        )
        // 首次立即放行
        assertEquals(0L, pacer.awaitSlot())
        // 100ms 后紧接第二发 → 必须等待 500ms
        now += 100L
        assertEquals(500L, pacer.awaitSlot())
        // 静默 1000ms 后第三发 → 无需等待
        now += 1_000L
        assertEquals(0L, pacer.awaitSlot())
        assertEquals(listOf(500L), sleeps)
    }

    @Test
    fun saferDefaultsAreConfiguredForNightPauseCoinBagAndItemRejectLimit() {
        assertEquals(true, SettingKeys.NIGHT_PAUSE_ON.default)
        assertEquals(90, SettingKeys.NIGHT_PAUSE_START.default)
        assertEquals(390, SettingKeys.NIGHT_PAUSE_END.default)
        assertEquals(5, SettingKeys.COINBAG_EVERY_MIN.default)
        assertEquals(10, SettingKeys.PK_MAX.default)
        assertEquals(10, SettingKeys.SHORT_ADV_GAP_S.default)
        assertEquals(30, SettingKeys.MOOD_ADV_FLOOR.default)
        assertEquals(3, AutoRunner.ITEM_REJECT_LIMIT)
    }

    @Test
    fun humanJitterStaysPositiveWithinExpectedHumanRanges() {
        val rng = kotlin.random.Random(42)
        repeat(50) {
            val settle = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("settle", 600_000L, rng)
            assertTrue("settle=$settle", settle in 1_000L until 5_000L)

            val gap = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("task-gap", 10_000L, rng)
            assertTrue("gap=$gap", gap in 1_000L until 6_000L)

            val recheck = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("recheck", 5 * 60_000L, rng)
            assertTrue("recheck=$recheck", recheck in 5_000L until 20_000L)

            val nightWake = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("paused", 4 * 3600_000L, rng)
            assertTrue("nightWake=$nightWake", nightWake in 15_000L until 90_000L)

            val screenWake = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("paused", 60_000L, rng)
            assertTrue("screenWake=$screenWake", screenWake in 2_000L until 10_000L)

            val weather = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("weather-check", 20_000L, rng)
            assertTrue("weather=$weather", weather in 0L until 1_500L)

            val interval = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forInterval(20 * 60_000L, rng)
            assertTrue("interval=$interval", interval in 24_000L until 100_000L)

            val share = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forDailyShare(rng)
            assertTrue("share=$share", share in 5_000L until 30_000L)

            val sleep = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forSleep(800L, 0.85, 1.25, rng)
            assertTrue("sleep=$sleep", sleep in 680L until 1_000L)

            val loginRecheck = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("login-recheck", 60_000L, rng)
            assertTrue("loginRecheck=$loginRecheck", loginRecheck in 3_000L until 10_000L)
        }
    }

    @Test
    fun preTaskCareTargetsPreventStaminaAndCleanDroppingBelowFloorMidTask() {
        // 地板 50 + 4h 任务耗 40 体力 / 20 清洁 → 开工前预补到 90 / 70
        assertEquals(90 to 70, AutoRunner.preTaskCareTargets(50, 50, feedFullOn = false, staminaCost = 40, cleanCost = 20))
        // 超出上限封顶 95（不强求 100 浪费最后一块饼干/香皂）
        assertEquals(95 to 95, AutoRunner.preTaskCareTargets(70, 70, feedFullOn = false, staminaCost = 40, cleanCost = 35))
        // 开了饱食不足马上喂 → 体力目标仍为 100
        assertEquals(100 to 65, AutoRunner.preTaskCareTargets(50, 50, feedFullOn = true, staminaCost = 15, cleanCost = 15))
    }

    @Test
    fun remainingMinutesToMidnightSubtractsBufferAndClampsAtZero() {
        // 22:00 (1320m) 距 24:00 (1440m) 剩 120m，扣 5m 缓冲 = 115m（绝不派 240m 跨零点）
        assertEquals(115, AutoRunner.remainingMinutesToMidnight(22 * 60))
        // 23:57 扣 5m 缓冲归零
        assertEquals(0, AutoRunner.remainingMinutesToMidnight(23 * 60 + 57))
    }

    @Test
    fun loginGuardRequiresTwoConsecutiveLoggedOutChecksAndResetsOnRecovery() {
        val guard = LoginGuard(confirmStrikes = 2)
        // 第 1 次瞬态未登录：不直接停机，进入 60s 复检
        assertFalse(guard.onCheck(loggedIn = false))
        assertEquals(1, guard.streak)
        // 复检恢复在线：立刻清零，后续再次偶发也不会叠加
        assertFalse(guard.onCheck(loggedIn = true))
        assertEquals(0, guard.streak)
        // 连续两次未登录：确认真掉线，停机
        assertFalse(guard.onCheck(loggedIn = false))
        assertEquals(1, guard.streak)
        assertTrue(guard.onCheck(loggedIn = false))
        assertEquals(2, guard.streak)
        // 手动重置清零
        guard.reset()
        assertEquals(0, guard.streak)
    }

    @Test
    fun profileLikeScheduleStaggersAwayFromDailyShareCollision() {
        val shareAt = 1_000_000_000L
        // 撞车（完全同秒）：必须推迟至少 4 分钟 + extraMs
        val collided = ProfileLikeSchedule.staggerAwayFrom(
            targetMillis = shareAt,
            avoidMillis = shareAt,
            minGapMs = 240_000L,
            extraMs = 60_000L,
        )
        assertEquals(shareAt + 300_000L, collided)

        // 相距 2 分钟（不足 4 分钟）：同样推迟到 shareAt + 4 分钟起
        val near = ProfileLikeSchedule.staggerAwayFrom(
            targetMillis = shareAt - 120_000L,
            avoidMillis = shareAt,
            minGapMs = 240_000L,
            extraMs = 30_000L,
        )
        assertEquals(shareAt + 270_000L, near)

        // 原本就相距 30 分钟：保持原排程不变
        val farTarget = shareAt + 30 * 60_000L
        assertEquals(
            farTarget,
            ProfileLikeSchedule.staggerAwayFrom(farTarget, shareAt, minGapMs = 240_000L, extraMs = 60_000L),
        )
    }

    @Test
    fun offlineAndLostStageCopyNeverFormatsZeroTimestampAsEpochDays() {
        val now = 1_798_502_400_000L // 2026-12-29：now - 0L = 20816 天

        // 1) 掉线停机但因竞态仍留有 autoOn=true 且 netBadAt=0L：必须走停机文案，绝不显示 20816 天
        val stoppedRace = PetSnapshot.EMPTY.copy(
            moduleEnabled = true,
            autoOn = true,
            offlineStopped = true,
            netBadAt = 0L,
            phase = Phase.OFFLINE,
        )
        val (stopTitle, stopSub) = offlineStageText(stoppedRace, now)
        assertEquals("QQ 貌似掉线了", stopTitle)
        assertEquals("宠物托管已停止，请检查 QQ 在线状态后重新开启", stopSub)
        assertFalse(stopSub.contains("20816"))

        // 2) 未停机但 netBadAt=0L 或晚于当前时钟：降级文案，绝不算 Unix 零点天数
        val zeroNetBad = PetSnapshot.EMPTY.copy(
            moduleEnabled = true,
            autoOn = true,
            offlineStopped = false,
            netBadAt = 0L,
            phase = Phase.OFFLINE,
        )
        val (zeroTitle, zeroSub) = offlineStageText(zeroNetBad, now)
        assertEquals("QQ 连不上服务器", zeroTitle)
        assertEquals("宠物请求连续超时，连续失败将自动停止托管", zeroSub)
        assertFalse(zeroSub.contains("天"))

        val futureNetBad = zeroNetBad.copy(netBadAt = now + 60_000L)
        assertEquals("宠物请求连续超时，连续失败将自动停止托管", offlineStageText(futureNetBad, now).second)

        // 3) 正常连续超时（15 分钟前起）：精确展示持续时长
        val realTimeout = zeroNetBad.copy(netBadAt = now - 15 * 60_000L)
        assertEquals("已持续 15 分钟，连续失败将自动停止托管", offlineStageText(realTimeout, now).second)

        // 4) Phase.LOST 心跳时间戳为 0 时同样不显示 20816 天
        val lostZero = PetSnapshot.EMPTY.copy(lastHeartbeatAt = 0L, phase = Phase.LOST)
        assertEquals("暂时没有心跳，正在静默尝试接回", lostStageSubtitle(lostZero, now))
        val lostReal = PetSnapshot.EMPTY.copy(lastHeartbeatAt = now - 5 * 60_000L, phase = Phase.LOST)
        assertEquals("已 5 分钟没有心跳，正在静默尝试接回", lostStageSubtitle(lostReal, now))
    }

    @Test
    fun fullSnapshotParsesHealthNetBadAtAndNetHealthRestoresAcrossRebuild() {
        val snap = FullSnapshot.parse(
            """{"v":2,"at":1798502400000,"auto_on":true,"health":{"net_bad_at":1798501500000,"last_tick_at":1798502300000}}""",
        )
        assertEquals(1_798_501_500_000L, snap?.health?.netBadAt)

        val snapZero = FullSnapshot.parse("""{"v":2,"at":1798502400000,"auto_on":true,"health":{}}""")
        assertEquals(0L, snapZero?.health?.netBadAt)

        // NetHealth 快照与恢复：runner 重建后故障计数与起始时刻保留，不被归零
        var now = 100_000L
        val oldNet = NetHealth(threshold = 2, stopThreshold = 3, clock = { now })
        oldNet.round(true)
        now = 200_000L
        oldNet.round(true)
        val (savedFails, savedStaleAt) = oldNet.snapshot()
        assertEquals(2, savedFails)
        assertEquals(200_000L, savedStaleAt)

        val rebuiltNet = NetHealth(threshold = 2, stopThreshold = 3, clock = { now + 50_000L })
        rebuiltNet.restore(savedFails, savedStaleAt)
        assertEquals(2, rebuiltNet.fails)
        assertEquals(200_000L, rebuiltNet.staleAt)
        assertFalse(rebuiltNet.stopped)
        rebuiltNet.round(true)
        assertTrue(rebuiltNet.stopped)
    }

    @Test
    fun applyStoreToUiDoesNotFlipAutoOnBackToTrueWhenOfflineStopped() {
        // 主存残留 auto_on=true
        Store.mergeSettingsLocal(app, mapOf(SettingKeys.AUTO_ON.key to true), forceTouch = true)
        // UI 侧已通过 StatusReceiver 落盘掉线停机（auto_on=false, offline_stopped=true）
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(ModulePrefs.KEY_AUTO_ON, false)
            .putBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, true)
            .commit()

        Store.applyStoreToUi(app)

        val sp = app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        assertFalse(sp.getBoolean(ModulePrefs.KEY_AUTO_ON, true))
        assertTrue(sp.getBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, false))
    }
}

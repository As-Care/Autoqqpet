package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.hook.cmd.CmdContext
import io.github.juwanhwang.autoqqpet.hook.cmd.CoreCommands
import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.keepalive.StatusStore
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CareerPreviewTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val view get() = HostRuntime.view
    private val tree = JobTree(
        attrs = Attributes(101L, 102L, 103L),
        columns = listOf(CareerColumn(5, nodes = listOf(CareerNode(5, "武术家", "武术家", 100, true, promoted = true)))),
    )

    private inner class PreviewGateway(private val duringFetch: () -> Unit = {}) : JobTreeGateway {
        var reads = 0
        override fun fetchTree(): PetResult<JobTree> {
            reads++
            duringFetch()
            return PetResult.Ok(tree)
        }

        override fun unlockCareer(careerType: Int, careerLevel: Int) = error("预览不应解锁")
    }

    @Before
    fun setUp() {
        HostRuntime.testContextOverride = app
        HostRuntime.autoEnabled = false
        HostRuntime.selfUin = "10001"
        HostRuntime.settings()!!.edit().clear().commit()
        HostRuntime.setManualAdvMode("career")
        HostRuntime.resetCareerPreviewThrottleForTest()
        view.ensureJobTreeOwner("10001")
    }

    @After
    fun tearDown() {
        view.ensureJobTreeOwner("reset")
        view.jobTreeOwner = ""
        HostRuntime.selfUin = null
        HostRuntime.alerts.clear(Alerts.CAREER_DONE)
        HostRuntime.testContextOverride = null
        StatusStore.snapshotJson = ""
    }

    @Test
    fun pausedFirstOpenCanReadTreeWithoutMakingPlainSnapshotsOnline() {
        val gateway = PreviewGateway()
        val intent = Intent().putExtra("action", "snapshot")
        CoreCommands.handleSnapshot(CmdContext(intent), syncPreview = true, gatewayOverride = gateway)
        assertEquals(0, gateway.reads)
        val preview = CmdContext(intent.putExtra("op", "career_preview"))
        repeat(2) { CoreCommands.handleSnapshot(preview, syncPreview = true, gatewayOverride = gateway) }
        assertEquals(1, gateway.reads)
        assertEquals(tree, view.jobTree)
        assertNotNull(view.careerSnapshot)
        assertFalse(HostRuntime.autoEnabled)
    }

    @Test
    fun settingChangeShowsOldTreeImmediatelyButAlsoRefreshesStaleCache() {
        val gateway = PreviewGateway()
        val key = SettingKeys.CAREER_TARGET.key
        HostRuntime.setOption(key, "master")
        view.noteJobTree(tree.copy(attrs = Attributes(1, 2, 3)), System.currentTimeMillis() - 3_600_000, "10001")
        val rebuilt = CoreCommands.refreshCareerPreviewAfterSetOpt(key)
        assertTrue(rebuilt)
        assertEquals("master", view.careerSnapshot?.target)
        assertEquals(1L, view.careerSnapshot?.master?.strength)
        repeat(2) { CoreCommands.maybeFetchCareerPreviewAfterSetOpt(key, rebuilt, true, gateway) }
        assertEquals(1, gateway.reads)
        assertEquals(101L, view.careerSnapshot?.master?.strength)
    }

    @Test
    fun failedColdStartShowsRetryAndForcedRefreshRecoversWithoutWaitingForThrottle() {
        val failing = PreviewGateway { error("读取失败") }
        assertFalse(HostRuntime.refreshCareerPreview(sync = true, gatewayOverride = failing))
        assertEquals("error", view.careerSnapshot?.phase)
        assertEquals(0L, view.careerSnapshot?.at)
        assertTrue(view.careerSnapshot?.reason?.contains("同步") == true)
        assertTrue(HostRuntime.refreshCareerPreview(forceFetch = true, sync = true, gatewayOverride = PreviewGateway()))
        assertEquals(tree, view.jobTree)
    }

    @Test
    fun lateReadDoesNotOverwriteNewerTreeFromRunner() {
        val newer = tree.copy(attrs = Attributes(200, 201, 202))
        val delayed = PreviewGateway { view.noteJobTree(newer, owner = "10001") }
        assertFalse(HostRuntime.refreshCareerPreview(sync = true, gatewayOverride = delayed))
        assertEquals(newer, view.jobTree)
    }

    @Test
    fun accountChangedDuringFetchDiscardsResponseAndDoesNotThrottleNewOwner() {
        val gateway = PreviewGateway { HostRuntime.selfUin = "20002" }
        assertFalse(HostRuntime.refreshCareerPreview(sync = true, gatewayOverride = gateway))
        assertNull(view.jobTree)
        assertNull(view.careerSnapshot)
        assertTrue(HostRuntime.refreshCareerPreview(sync = true, gatewayOverride = PreviewGateway()))
        assertEquals("20002", view.jobTreeOwner)
    }

    @Test
    fun snapshotDoesNotExposePreviousAccountsAttrsCountersOrAlert() {
        view.noteJobTree(tree, owner = "10001")
        view.unlockSummary = CareerPlanner.UnlockSummary(todaySpent = 5000L, pendingCount = 1)
        HostRuntime.alerts.set(Alerts.CAREER_DONE, "待手动解锁", Alerts.Level.INFO)
        HostRuntime.selfUin = "20002"
        val full = JSONObject(StatusSnapshot.build(HostRuntime, 0, 0))
        assertFalse(full.getJSONObject("pet").has("attrs"))
        assertFalse(full.has("career"))
        assertNull(KeepAliveService.extractCareerAlert(full.toString()))
        val career = StatusSnapshot.buildCareerJson(RunnerConfig(careerMode = true), view, null, currentOwner = "20002")!!
        assertEquals(0, career.getJSONObject("unlock").getInt("pending_count"))
        view.ensureJobTreeOwner("20002")
        assertEquals("20002", view.jobTreeOwner)
        assertNull(view.unlockSummary)
        assertNull(view.attrs)
        assertNull(HostRuntime.alerts.get(Alerts.CAREER_DONE))
    }

    @Test
    fun resolvedNodeOnlyClearsItsOwnBlockingAlert() {
        val alerts = Alerts()
        for (incident in listOf("manual_unlock_5_100", "cap_5_100_EXCEEDS_SINGLE_CAP", "reject_5_100")) {
            alerts.set(Alerts.CAREER_DONE, "待处理", incident = incident)
            RunnerView.clearResolvedCareerAlert(alerts, tree)
            assertNull(alerts.get(Alerts.CAREER_DONE))
        }
        for (incident in listOf("manual_unlock_5_200", "done_hidden", "switched_auto_1")) {
            alerts.set(Alerts.CAREER_DONE, "保留", incident = incident)
            RunnerView.clearResolvedCareerAlert(alerts, tree)
            assertNotNull(alerts.get(Alerts.CAREER_DONE))
        }
    }

    @Test
    fun changingUnlockPolicyAndLeavingModeBothClearOldAlert() {
        for ((key, value) in listOf(
            SettingKeys.JOB_AUTO_UNLOCK_ON.key to "true",
            SettingKeys.JOB_UNLOCK_MAX_SINGLE.key to "5000",
            SettingKeys.JOB_UNLOCK_MAX_DAILY.key to "30000",
            SettingKeys.ADV_MODE.key to "auto",
        )) {
            HostRuntime.alerts.set(Alerts.CAREER_DONE, "上次解锁受阻")
            assertTrue(HostRuntime.setOption(key, value))
            assertNull(key, HostRuntime.alerts.get(Alerts.CAREER_DONE))
        }
    }

    @Test
    fun careerNotificationSurvivesServiceRecreationWithoutRepostingAndClearsWhenStopped() {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = KeepAliveService.CAREER_NOTIF_ID
        fun posted() = nm.activeNotifications.any { it.id == id }
        fun post(at: Int) {
            StatusStore.snapshotJson = """{"alerts":[{"id":"career_done","at":$at,"text":"职业解锁被拒"}]}"""
            val controller = Robolectric.buildService(KeepAliveService::class.java).create()
            try { controller.get().onStartCommand(Intent(), 0, 1) } finally { controller.destroy() }
        }
        post(1)
        assertTrue(posted())
        nm.cancel(id)
        post(1)
        assertFalse(posted())
        post(2)
        assertTrue(posted())
        StatusStore.snapshotJson = """{"alerts":[]}"""
        KeepAliveService.refresh(app)
        assertFalse(posted())
        assertEquals("职业自动解锁受阻", KeepAliveService.careerNotificationTitle("被拒，请手动解锁"))
        assertEquals("职业自动解锁受阻", KeepAliveService.careerNotificationTitle("服务器拒绝"))
    }
}

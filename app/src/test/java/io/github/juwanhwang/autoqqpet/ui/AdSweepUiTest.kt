package io.github.juwanhwang.autoqqpet.ui

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.AdSweepState
import io.github.juwanhwang.autoqqpet.pet.AdSweepState.Progress
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.screens.AdSweepScreen
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1200dp-xxhdpi")
class AdSweepUiTest {
    @get:Rule val compose = createComposeRule()
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun emit(p: Progress, revision: Long) {
        app.sendBroadcast(Intent(AdSweepState.ACTION).setPackage(app.packageName)
            .putExtra(AdSweepState.EXTRA, p.json()).putExtra(AdSweepState.REVISION, revision))
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    private fun sent(action: String) = shadowOf(app).broadcastIntents.filter { it.getStringExtra("action") == action }

    @Test fun cancelThenRestartIgnoresLateProgressAndRecoversAfterBackground() {
        UiPrefs.init(app)
        val live = LiveState(app)
        live.start()
        try {
            compose.setContent { AevumTheme { AdSweepScreen(live, onBack = {}) } }
            compose.onNodeWithText("开始补领").performClick()
            assertEquals(1, sent("adall").size)
            val running = Progress(running = true, startedAt = 100, total = 3)
            emit(running, 1)
            compose.onNodeWithText("取消补领").performClick()
            assertEquals(100L, sent("adsweepstop").single().getLongExtra("startedAt", 0))
            emit(running.copy(cancelling = true), 2)
            compose.onNodeWithText("正在取消补领").assertExists()
            val stopped = running.copy(running = false, endedAt = 120, stop = "已取消")
            emit(stopped, 4)
            emit(running.copy(done = 1), 3)
            assertEquals(stopped, live.adSweep)
            compose.onNodeWithText("再次补领").assertIsEnabled().performClick()
            assertEquals(2, sent("adall").size)
            emit(running.copy(startedAt = 200), 5)
            compose.onNodeWithText("取消补领").assertIsEnabled()
            live.stop()
            val before = sent(AdSweepState.CMD_STATUS).size
            live.start()
            assertTrue(sent(AdSweepState.CMD_STATUS).size > before)
            emit(Progress(), 6)
            compose.onNodeWithText("开始补领").assertIsEnabled()
        } finally {
            live.stop()
        }
    }

    @Test fun lostStartOrCancelAcknowledgementAllowsRetry() {
        UiPrefs.init(app)
        val live = LiveState(app)
        live.start()
        try {
            compose.setContent { AevumTheme { AdSweepScreen(live, onBack = {}) } }
            compose.onNodeWithText("开始补领").performClick()
            compose.mainClock.advanceTimeBy(6500)
            compose.onNodeWithText("开始补领").assertIsEnabled()
            emit(Progress(running = true, startedAt = 100), 1)
            compose.onNodeWithText("取消补领").performClick()
            compose.mainClock.advanceTimeBy(6500)
            compose.onNodeWithText("取消补领").assertIsEnabled().performClick()
            assertEquals(2, sent("adsweepstop").size)
        } finally {
            live.stop()
        }
    }

    @Test fun scopePickerPassesAllWorkOrStudyKindToAdSweepCommand() {
        UiPrefs.init(app)
        val live = LiveState(app)
        live.start()
        try {
            compose.setContent { AevumTheme { AdSweepScreen(live, onBack = {}) } }
            // 默认「打工 + 学习」→ kind=all
            compose.onNodeWithText("开始补领").performClick()
            assertEquals("all", sent("adall").last().getStringExtra("kind"))
            compose.mainClock.advanceTimeBy(6500)

            // 切换到「仅学习」→ kind=study
            compose.onNodeWithText("仅学习").performClick()
            compose.onNodeWithText("开始补领").performClick()
            assertEquals("study", sent("adall").last().getStringExtra("kind"))
            compose.mainClock.advanceTimeBy(6500)

            // 切换到「仅打工」→ kind=work
            compose.onNodeWithText("仅打工").performClick()
            compose.onNodeWithText("开始补领").performClick()
            assertEquals("work", sent("adall").last().getStringExtra("kind"))
        } finally {
            live.stop()
        }
    }
}

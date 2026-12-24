package io.github.juwanhwang.autoqqpet.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.keepalive.StatusStore
import io.github.juwanhwang.autoqqpet.pet.DailyReport
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.screens.DiagnosticsScreen
import io.github.juwanhwang.autoqqpet.ui.screens.HomeScreen
import io.github.juwanhwang.autoqqpet.ui.screens.ReportHistoryScreen
import io.github.juwanhwang.autoqqpet.ui.screens.SettingsScreen
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.LocalReducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate

/** v2.2.27 新增 6 项功能 + 冲榜二次确认的端到端 UI 与存储回归测试。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2400dp")
class NewFeaturesUiRegressionTest {

    @get:Rule
    val compose = createComposeRule()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        StatusStore.snapshotJson = ""
        StatusStore.status = ""
        StatusStore.lastHeartbeat = 0L
        EulaTerms.markAgreed(ctx)
        UiPrefs.init(ctx)
    }

    @Test
    fun settingsSearchFindsConfigBackupAndReportHistory() {
        var navigated: Route? = null
        val live = LiveState(ctx)
        live.refresh()
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SettingsScreen(live, onBack = {}, onOpen = { navigated = it })
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("搜索设置").performTextInput("配置备份")
        compose.waitForIdle()
        compose.onNodeWithText("配置备份与迁移").assertExists()

        compose.onNodeWithContentDescription("清空搜索").performClick()
        compose.waitForIdle()

        compose.onNodeWithContentDescription("搜索设置").performTextInput("历史战报")
        compose.waitForIdle()
        compose.onNodeWithText("历史战报与趋势").performClick()
        assertEquals(Route.REPORTS, navigated)
    }

    @Test
    fun reportHistoryScreenRendersTrendAndMetricSwitch() {
        val now = System.currentTimeMillis()
        val todayStr = LocalDate.now().toString()
        val yestStr = LocalDate.now().minusDays(1).toString()
        val twoDaysStr = LocalDate.now().minusDays(2).toString()
        val histArr = JSONArray()
            .put(JSONObject().put("day", yestStr).put("study", 5).put("work", 3).put("adventure", 10).put("study_work_min", 240).put("adventure_min", 30).put("gold_delta", 1200).put("rewards", JSONObject().put("魅力", 350).put("工分", 420)))
            .put(JSONObject().put("day", twoDaysStr).put("study", 4).put("work", 4).put("adventure", 8).put("study_work_min", 210).put("adventure_min", 20).put("gold_delta", -300).put("rewards", JSONObject().put("智力", 200).put("工分", 500)))
        val snap = JSONObject()
            .put("v", 2)
            .put("at", now)
            .put("today", JSONObject().put("day", todayStr).put("counts", JSONObject().put("study", 2).put("work", 1)).put("study_work_min", 90).put("adventure_min", 0).put("gold_delta", 500).put("rewards", JSONObject().put("魅力", 120)))
            .put("report_last", histArr.getJSONObject(0))
            .put("report_history", histArr)
            .toString()
        StatusStore.snapshotJson = snap
        StatusStore.lastHeartbeat = now

        val live = LiveState(ctx)
        live.refresh()
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ReportHistoryScreen(live, onBack = {})
                }
            }
        }
        compose.waitForIdle()

        assertTrue(compose.onAllNodesWithText("历史战报与趋势").fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("今天实时").assertExists()
        compose.onNodeWithText(yestStr).assertExists()
        compose.onNodeWithText(twoDaysStr).assertExists()

        // 切换近 30 天与不同指标芯片，确认无崩溃
        compose.onNodeWithText("近 30 天").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("三属性涨幅").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("工分").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("学工时长").performClick()
        compose.waitForIdle()
    }

    @Test
    fun homeScreenShowsHiredEmployerAndRecallClockAndRankConfirmWarning() {
        val now = System.currentTimeMillis()
        val recallAt = now + 45 * 60_000L
        val endsAt = now + 90 * 60_000L
        val snap = JSONObject()
            .put("v", 2)
            .put("at", now)
            .put("task", JSONObject()
                .put("story_id", "6400_test")
                .put("kind", "work")
                .put("name", "宗门特训营驻场")
                .put("total_sec", 14400)
                .put("remaining_sec", 5400)
                .put("started_at", now - 90 * 60_000L)
                .put("ends_at", endsAt)
                .put("mine", false)
                .put("hired", true)
                .put("hired_by", "小茶同学")
                .put("recall_at", recallAt))
            .put("config", JSONObject().put("recall_on", true).put("recall_mode", "split").put("hire_alert_on", true))
            .toString()
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(ModulePrefs.KEY_AUTO_ON, true)
            .putString("adv_mode", "preset")
            .putString(ModulePrefs.KEY_STATUS_SNAPSHOT, snap)
            .commit()
        StatusStore.snapshotJson = snap
        StatusStore.status = "recall-wait:6400_test"
        StatusStore.lastHeartbeat = now

        val live = LiveState(ctx)
        live.refresh()
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    HomeScreen(live, onOpen = {})
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("被「小茶同学」雇去打工").assertExists()
        assertTrue(
            compose.onAllNodesWithText("预计 ${Copy.clock(recallAt)}（71%）自动召回", substring = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )

        // 点击「冲榜」必须先弹二次确认，且标出当前被雇佣警示，不立即切模式
        compose.onNodeWithText("冲榜").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("确认切换到「冲榜」模式？").assertExists()
        assertTrue(
            compose.onAllNodesWithText("立刻召回", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
        compose.onNodeWithText("暂不切换").performClick()
        compose.waitForIdle()
        assertEquals("preset", live.backend.mode)
    }

    @Test
    fun diagnosticsLogFilterFiltersLinesInUi() {
        val sampleDiag = listOf(
            "【设置】模式=preset",
            "08:36:52 ⏳ 被雇打工 6400_abc 进度=0%",
            "09:04:08 ⚠️ 读通知失败：超时",
            "10:15:00 🧧 福袋分享翻倍成功 → 额外 +12 金币",
        ).joinToString("\n")
        Store.saveDiag(ctx, sampleDiag, System.currentTimeMillis())

        val live = LiveState(ctx)
        live.refresh()
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    DiagnosticsScreen(live, onBack = {})
                }
            }
        }
        compose.waitForIdle()

        // 展开全文并按分类过滤
        compose.onNodeWithText("查看全文").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("雇佣与召回").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("命中 1 / ", substring = true).assertExists()
    }

    @Test
    fun dailyStorePersistsConfirmedHiredEmployerWithSpecialChars() {
        val ds = DailyStore(ctx, accountUin = { "888888" })
        ds.markConfirmedHired("6400_special", "A=B;C%D")
        assertTrue(ds.isConfirmedHired("6400_special"))
        assertEquals("A=B;C%D", ds.confirmedHiredEmployer("6400_special"))
    }

    @Test
    fun updateCheckerVerifyApkRejectsBadAndAcceptsMatchingZip() {
        val dir = File(ctx.cacheDir, "updates_test").apply { mkdirs() }
        val small = File(dir, "small.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        val info = UpdateChecker.ReleaseInfo(tag = "v9.9.9", url = "https://example.com")
        assertNotNull("too small must fail", UpdateChecker.verifyApkFile(ctx, small, info))

        val badMagic = File(dir, "bad.apk").apply { writeBytes(ByteArray(70 * 1024) { 0x00 }) }
        assertNotNull("non-zip magic must fail", UpdateChecker.verifyApkFile(ctx, badMagic, info))

        val goodBytes = ByteArray(70 * 1024) { 0x11 }.apply {
            this[0] = 0x50; this[1] = 0x4B; this[2] = 0x03; this[3] = 0x04
        }
        val good = File(dir, "good.apk").apply { writeBytes(goodBytes) }
        val sha = UpdateChecker.sha256Hex(good)
        val validInfo = info.copy(apkSize = good.length(), apkSha256 = sha)
        assertNull("valid header + size + sha256 must pass", UpdateChecker.verifyApkFile(ctx, good, validInfo))

        val wrongShaInfo = validInfo.copy(apkSha256 = "0".repeat(64))
        assertNotNull("wrong sha256 must fail", UpdateChecker.verifyApkFile(ctx, good, wrongShaInfo))
        dir.deleteRecursively()
    }
}

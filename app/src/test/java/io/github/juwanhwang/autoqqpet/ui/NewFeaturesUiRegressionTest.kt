package io.github.juwanhwang.autoqqpet.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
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
            .put(JSONObject().put("day", yestStr).put("study", 5).put("work", 3).put("adventure", 10).put("study_work_min", 240).put("adventure_min", 30).put("gold_delta", 1200).put("card_drop", 4).put("card_drop_study", 1).put("card_drop_work", 3).put("rewards", JSONObject().put("魅力", 350).put("工分", 420)))
            .put(JSONObject().put("day", twoDaysStr).put("study", 4).put("work", 4).put("adventure", 8).put("study_work_min", 210).put("adventure_min", 20).put("gold_delta", -300).put("rewards", JSONObject().put("智力", 200).put("工分", 500)))
        val snap = JSONObject()
            .put("v", 2)
            .put("at", now)
            .put("today", JSONObject().put("day", todayStr).put("counts", JSONObject().put("study", 2).put("work", 1).put("card_drop", 5).put("card_drop_study", 3).put("card_drop_work", 2)).put("study_work_min", 90).put("adventure_min", 0).put("gold_delta", 500).put("rewards", JSONObject().put("魅力", 120)))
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

        // 点击中间柱子（昨天：gold_delta=+1200, 魅力=+350, 工分=+420, 学工=240m=4小时）→ 弹出悬浮定位卡片且图表位置零跳动
        val chartTopBefore = compose.onNodeWithTag("trend_bar_chart").fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithTag("trend_bar_chart").performTouchInput {
            click(Offset(width * 0.5f, height * 0.72f))
        }
        compose.waitForIdle()
        compose.onNode(hasTestTag("trend_bar_callout") and hasText("金币 +1200")).assertExists()
        val chartTopSelected = compose.onNodeWithTag("trend_bar_chart").fetchSemanticsNode().boundsInRoot.top
        assertEquals("悬浮提示卡片脱离文档流，点击柱子后图表不得下移跳动", chartTopBefore, chartTopSelected, 0.5f)

        // 切换近 30 天与不同指标芯片，单日提示同步切换为属性/工分/学工时长
        compose.onNodeWithText("近 30 天").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("三属性涨幅").performClick()
        compose.waitForIdle()
        compose.onNode(hasTestTag("trend_bar_callout") and hasText("属性 +350（魅+350）")).assertExists()
        compose.onNodeWithText("工分").performClick()
        compose.waitForIdle()
        compose.onNode(hasTestTag("trend_bar_callout") and hasText("工分 +420")).assertExists()
        compose.onNodeWithText("学工时长").performClick()
        compose.waitForIdle()
        compose.onNode(hasTestTag("trend_bar_callout") and hasText("学工时长 4 小时")).assertExists()
        compose.onNodeWithText("纪念卡").performClick()
        compose.waitForIdle()
        compose.onNode(hasTestTag("trend_bar_callout") and hasText("纪念卡 4 张（学习1 / 打工3）")).assertExists()
        assertTrue(
            compose.onAllNodesWithText("纪念卡 5 张（学习3 / 打工2）", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )

        // 再点同一柱子取消选中，图表位置依然保持零跳动
        compose.onNodeWithTag("trend_bar_chart").performTouchInput {
            click(Offset(width * 0.5f, height * 0.72f))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("trend_bar_callout").assertDoesNotExist()
        val chartTopAfter = compose.onNodeWithTag("trend_bar_chart").fetchSemanticsNode().boundsInRoot.top
        assertEquals("取消选中后图表位置不得回弹跳动", chartTopBefore, chartTopAfter, 0.5f)
    }

    @Test
    fun dailyStoreSeparatesHiredOutFromOwnFatigueAndAlignFatigueHealsLegacyHiredLines() {
        val ds = DailyStore(ctx, accountUin = { "888889" })
        val startOfToday = LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        // 三段互不重叠的今日任务（00:05 被雇 120m、03:00 自家打工 60m、05:00 被雇 240m）
        val hired2Start = startOfToday + 5 * 60_000L
        val ownStart = startOfToday + 180 * 60_000L
        val hired1Start = startOfToday + 300 * 60_000L

        assertTrue(ds.noteSettledUncounted("6400_hired_legacy_2", "work", hired2Start, 120 * 60L, hiredOut = false))
        ds.markConfirmedHired("6400_hired_legacy_2", "小茶同学")

        assertTrue(ds.noteSettledUncounted("6400_own_test", "work", ownStart, 60 * 60L, hiredOut = false))
        ds.attachRewards("6400_own_test", listOf(io.github.juwanhwang.autoqqpet.pet.Reward("金币", 400), io.github.juwanhwang.autoqqpet.pet.Reward("工分", 50)))

        assertTrue(ds.noteSettledUncounted("6400_hired_explicit", "work", hired1Start, 240 * 60L, hiredOut = true))
        ds.attachRewards("6400_hired_explicit", listOf(io.github.juwanhwang.autoqqpet.pet.Reward("金币", 1967)))

        // 自家疲劳必须只有 60 分钟，不包含 360 分钟被雇时长；被雇独立时长 = 360 分钟；金币总实收包含被雇 1967
        assertEquals(60, ds.fatigueMinutes())
        assertEquals(360, ds.hiredOutMinutes())
        val rewards = ds.rewards()
        assertEquals(2367, rewards["金币"])
        assertEquals(50, rewards["工分"])

        // 疲劳校准自动对齐：不把被雇时长加回自家疲劳，且自动给旧行补打 |被雇 标
        val (before, after) = ds.alignFatigue(-1)
        assertEquals(60, before)
        assertEquals(60, after)
        assertTrue("旧被雇行应自动补打 |被雇 标", ds.ledger().any { it.contains("6400_hired_legacy_2") && it.contains("|被雇") })

        // 手动对齐自家疲劳为 180 分钟：不影响独立被雇时长
        val (_, manualAfter) = ds.alignFatigue(180)
        assertEquals(180, manualAfter)
        assertEquals(360, ds.hiredOutMinutes())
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

    @Test
    fun studyCardPanelShowsGradePickerThreeTierProgressAndResetsGradeOnSchoolSwitch() {
        val now = System.currentTimeMillis()
        val cardObj = JSONObject()
            .put("at", now)
            .put("track", "study")
            .put("target_school", 1)
            .put("target_school_grade", 0)
            .put("active_school", 1)
            .put("active_school_grade", 1)
            .put("active_school_name", "初级学园")
            .put("active_grade_name", "一年级")
            .put("phase", "collecting")
            .put("reason", "「初级学园 · 一年级」还有 1 门已结课课程未集齐 3/3（纪念/珍藏/鎏金）")
            .put("study_album_collected", 18)
            .put("study_album_total", 126)
            .put("study_total_collected", 18)
            .put("study_total_cards", 1461)
            .put(
                "study_offers",
                JSONArray()
                    .put(JSONObject().put("name", "色彩搭配").put("dur", 10).put("collected", 2).put("max", 3).put("done", false))
                    .put(JSONObject().put("name", "基础跨栏").put("dur", 10).put("collected", 3).put("max", 3).put("done", true)),
            )
            .put(
                "study_schools",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("stage", 1)
                            .put("name", "初级学园")
                            .put("collected", 18)
                            .put("total", 126)
                            .put("unlocked", true)
                            .put("exact", true)
                            .put(
                                "grades",
                                JSONArray()
                                    .put(JSONObject().put("grade", 1).put("name", "一年级").put("album_id", "st_1_1").put("collected", 8).put("total", 9).put("exact", true).put("unlocked", true))
                                    .put(JSONObject().put("grade", 2).put("name", "二年级").put("album_id", "st_1_2").put("collected", 10).put("total", 18).put("exact", true).put("unlocked", true)),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("stage", 2)
                            .put("name", "中级学园")
                            .put("collected", 0)
                            .put("total", 150)
                            .put("unlocked", false)
                            .put("exact", true),
                    ),
            )
        val snap = JSONObject()
            .put("v", 2)
            .put("at", now)
            .put("card", cardObj)
            .toString()
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(ModulePrefs.KEY_AUTO_ON, true)
            .putString("adv_mode", "card")
            .putString("card_track", "study")
            .putInt("card_school_stage", 1)
            .putInt("card_school_grade", 0)
            .putString(ModulePrefs.KEY_STATUS_SNAPSHOT, snap)
            .commit()
        StatusStore.snapshotJson = snap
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

        // 选中初级学园后，下方出现年级选择器与每课 0/3 三档卡片进度
        compose.onNodeWithText("收集「初级学园」哪个年级").assertExists()
        compose.onNodeWithText("不指定（全部年级）").assertExists()
        compose.onNodeWithText("一年级 8/9").assertExists()
        compose.onNodeWithText("二年级 10/18").assertExists()
        compose.onNodeWithText("色彩搭配 · 10分 · 2/3").assertExists()
        compose.onNodeWithText("基础跨栏 · 10分 · 已齐").assertExists()

        // 点选「一年级 8/9」→ 写入 card_school_grade=1
        compose.onNodeWithText("一年级 8/9").performClick()
        compose.waitForIdle()
        assertEquals(1, live.backend.cardSchoolGrade)

        // 切换学园至「中级学园 0/150」→ 自动归零 card_school_grade=0 并联动切换年级选择器标题
        compose.onNodeWithText("中级学园 0/150").performClick()
        compose.waitForIdle()
        assertEquals(2, live.backend.cardSchoolStage)
        assertEquals(0, live.backend.cardSchoolGrade)
        compose.onNodeWithText("收集「中级学园」哪个年级").assertExists()
    }

    @Test
    fun settingsLongChoiceRowAvoidsVerticalCrushingAndCoinBagListSavesWhitelist() {
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putString("fatigue_action", "study_unfinished")
            .putString("heavy_fatigue_action", "study_unfinished")
            .putBoolean("coinbag_on", true)
            .commit()
        Store.prefs(ctx).edit().putString(
            Store.EXTRACT_FRIENDS,
            """{"roster":"111⋄小明~222⋄小红"}""",
        ).commit()

        val live = LiveState(ctx)
        live.start()
        live.refresh()
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SettingsScreen(live, onBack = {}, onOpen = {})
                }
            }
        }
        compose.waitForIdle()

        // 1) 长标题 + 长选中值（8h / 12h 疲劳动作）：标题必须在横向舒展显示，绝不被挤成单字竖排！
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("到达 12h 重度疲劳线后动作"))
        compose.waitForIdle()
        val title12Bounds = compose.onNodeWithText("到达 12h 重度疲劳线后动作").fetchSemanticsNode().boundsInRoot
        val title8Bounds = compose.onNodeWithText("到达 8h 疲劳线后动作").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "12h 疲劳动作标题不应被挤成竖排（宽=${title12Bounds.width}px, 高=${title12Bounds.height}px）",
            title12Bounds.width > title12Bounds.height * 2f,
        )
        assertTrue(
            "8h 疲劳动作标题不应被挤成竖排（宽=${title8Bounds.width}px, 高=${title8Bounds.height}px）",
            title8Bounds.width > title8Bounds.height * 2f,
        )
        assertTrue(
            compose.onAllNodesWithText("补修未结课课程（拿结课奖励）").fetchSemanticsNodes().size >= 2,
        )

        // 2) 好友福袋名单：点开 → 切白名单 → 勾选小明 → 保存 → 主存写入 coinbag_list + coinbag_list_mode=wl 且副标题即时刷新
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("好友福袋名单"))
        compose.waitForIdle()
        compose.onNodeWithText("好友福袋名单").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("白名单").performClick()
        compose.onNodeWithText("小明").performClick()
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()
        val saved = Store.prefs(ctx).getString(Store.EXTRACT_FRIENDS, "") ?: ""
        assertTrue("coinbag_list 应保存 111：$saved", saved.contains("\"coinbag_list\":\"111\""))
        assertTrue("coinbag_list_mode 应保存 wl：$saved", saved.contains("\"coinbag_list_mode\":\"wl\""))
        org.robolectric.shadows.ShadowLooper.shadowMainLooper().idleFor(600, java.util.concurrent.TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        compose.onNodeWithText("白名单 · 只抢勾选的 1 位好友福袋").assertExists()
    }

    @Test
    fun dailyEarningsAndYesterdayShowStudyAndWorkCardDropsSeparately() {
        val ds = DailyStore(ctx, accountUin = { "888890" })
        ds.noteCardDrop("色彩搭配（鎏金）", kind = "study")
        ds.noteCardDrop("图形分类（珍藏）", kind = "study")
        ds.noteCardDrop("色彩搭配（纪念）", kind = "study")
        ds.noteCardDrop("占卜失物（鎏金）", kind = "work")
        ds.noteCardDrop("破解幻境（珍藏）", kind = "work")
        assertEquals(5, ds.count(DailyStore.COUNT_CARD_DROP))
        assertEquals(3, ds.count(DailyStore.COUNT_CARD_DROP_STUDY))
        assertEquals(2, ds.count(DailyStore.COUNT_CARD_DROP_WORK))

        val built = JSONObject(ds.todayReport(currentGold = 1500))
        assertEquals(5, built.getInt("card_drop"))
        assertEquals(3, built.getInt("card_drop_study"))
        assertEquals(2, built.getInt("card_drop_work"))
        assertTrue(DailyReport.oneLine(built.toString()).contains("纪念卡5(学3/工2)"))

        val now = System.currentTimeMillis()
        val todayStr = LocalDate.now().toString()
        val yestStr = LocalDate.now().minusDays(1).toString()
        val snap = JSONObject()
            .put("v", 2)
            .put("at", now)
            .put(
                "today",
                JSONObject()
                    .put("day", todayStr)
                    .put(
                        "counts",
                        JSONObject()
                            .put("study", 4)
                            .put("work", 3)
                            .put("card_drop", 5)
                            .put("card_drop_study", 3)
                            .put("card_drop_work", 2),
                    )
                    .put("study_work_min", 120)
                    .put("adventure_min", 0)
                    .put("gold_start", 1000)
                    .put("gold_now", 1500)
                    .put("gold_delta", 500)
                    .put("rewards", JSONObject().put("金币", 500)),
            )
            .put(
                "report_last",
                JSONObject()
                    .put("day", yestStr)
                    .put("study", 6)
                    .put("work", 4)
                    .put("adventure", 2)
                    .put("study_work_min", 240)
                    .put("adventure_min", 10)
                    .put("gold_delta", 800)
                    .put("card_drop", 4)
                    .put("card_drop_study", 1)
                    .put("card_drop_work", 3),
            )
            .toString()
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(ModulePrefs.KEY_AUTO_ON, true)
            .putString("adv_mode", "preset")
            .putString(ModulePrefs.KEY_STATUS_SNAPSHOT, snap)
            .commit()
        StatusStore.snapshotJson = snap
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

        compose.onNodeWithText("共 5 张").assertExists()
        compose.onNodeWithText("学习纪念卡 3 张").assertExists()
        compose.onNodeWithText("打工纪念卡 2 张").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("昨天"))
        compose.waitForIdle()
        assertTrue(
            compose.onAllNodesWithText("纪念卡 4 张（学习1 / 打工3）", substring = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
    }
}

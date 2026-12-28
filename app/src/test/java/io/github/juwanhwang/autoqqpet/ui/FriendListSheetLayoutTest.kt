package io.github.juwanhwang.autoqqpet.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.screens.ManualScreen
import io.github.juwanhwang.autoqqpet.ui.screens.SettingsScreen
import io.github.juwanhwang.autoqqpet.ui.screens.SparkScreen
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.LocalReducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * 好友列表底部弹窗布局与实时刷新回归测试：
 * 覆盖全部 6 个好友列表弹窗（PK / 雇佣 / 照顾 / 福袋分享对象 / 火花名单 / 每日分享好友）在常规屏与小屏下的展示：
 *  - 底部操作按钮保持完整可见高度（>= 48dp），不再被固定 380dp/360dp 列表压扁成蓝条或裁切消失；
 *  - 61 位好友滚到底部时，末条好友完整显示且底边位于底部按钮之上；
 *  - 弹窗打开期间主存收到新名册刷新后，列表即时更新且不丢失已勾选状态。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h740dp")
class FriendListSheetLayoutTest {

    @get:Rule
    val compose = createComposeRule()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        EulaTerms.markAgreed(ctx)
        UiPrefs.init(ctx)
    }

    private fun rosterString(count: Int): String =
        (1..count).joinToString("~") { i -> "${10000 + i}⋄好友$i⋄团子$i" }

    private fun seedFriends(count: Int, extra: Map<String, String> = emptyMap()) {
        val obj = JSONObject().put("roster", rosterString(count))
        extra.forEach { (k, v) -> obj.put(k, v) }
        Store.prefs(ctx).edit().putString(Store.EXTRACT_FRIENDS, obj.toString()).commit()
    }

    private fun sheetScrollNode() = compose.onAllNodes(hasScrollAction()).let { all ->
        all[all.fetchSemanticsNodes().size - 1]
    }

    private fun assertLastItemVisibleAboveButton(lastItemText: String, buttonText: String) {
        val button = compose.onNodeWithText(buttonText)
        button.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        sheetScrollNode().performScrollToNode(hasText(lastItemText))
        compose.waitForIdle()
        val lastItem = compose.onNodeWithText(lastItemText)
        lastItem.assertIsDisplayed()
        val lastBounds = lastItem.fetchSemanticsNode().boundsInRoot
        val btnBounds = button.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "末条好友($lastItemText, bottom=${lastBounds.bottom}) 被底部按钮($buttonText, top=${btnBounds.top}) 遮挡或越界",
            lastBounds.bottom <= btnBounds.top + 1f,
        )
    }

    @Test
    fun pkListSheetOnPhoneShowsFullSaveButtonAndLastFriend() {
        seedFriends(61)
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SettingsScreen(live, onBack = {}, onOpen = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("PK 名单"))
        compose.onNodeWithText("PK 名单").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("已选 0 / 61").assertIsDisplayed()
        assertLastItemVisibleAboveButton("好友61", "保存")

        // 勾选第 61 位后，底部「清空」与「保存」并排且均完整可点
        compose.onNodeWithText("好友61").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("已选 1 / 61").assertIsDisplayed()
        compose.onNodeWithText("清空").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("保存").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()

        val saved = Store.prefs(ctx).getString(Store.EXTRACT_FRIENDS, "").orEmpty()
        assertTrue("第 61 位好友未保存进 PK 名单：$saved", saved.contains("10061"))
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h640dp")
    fun hireAndCareSheetsOnCompactScreenKeepButtonsAndLastFriendVisible() {
        seedFriends(61)
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(SettingKeys.HIRE_ON.key, true)
            .commit()
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SettingsScreen(live, onBack = {}, onOpen = {})
                }
            }
        }
        compose.waitForIdle()

        // 1) 雇佣名单
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("雇佣名单"))
        compose.onNodeWithText("雇佣名单").performClick()
        compose.waitForIdle()
        assertLastItemVisibleAboveButton("好友61", "保存")
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()

        // 2) 照顾名单
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("照顾名单"))
        compose.onNodeWithText("照顾名单").performClick()
        compose.waitForIdle()
        assertLastItemVisibleAboveButton("好友61", "保存")
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h640dp")
    fun singleFriendPickerSheetOnCompactScreenShowsClearButtonAndLastFriend() {
        seedFriends(61)
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(SettingKeys.COINBAG_ON.key, true)
            .putBoolean(SettingKeys.COINBAG_SHARE_DOUBLE_ON.key, true)
            .putString(SettingKeys.COINBAG_SHARE_TARGET_UIN.key, "10001")
            .commit()
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SettingsScreen(live, onBack = {}, onOpen = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("福袋分享对象"))
        compose.onNodeWithText("福袋分享对象").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("选择福袋分享对象").assertIsDisplayed()
        assertLastItemVisibleAboveButton("好友61", "清除已选好友")
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h640dp")
    fun sparkBlacklistSheetOnCompactScreenShowsActionButtonAndLastFriend() {
        seedFriends(61)
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SparkScreen(live, onBack = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("火花名单"))
        compose.onNodeWithText("火花名单").performClick()
        compose.waitForIdle()

        assertLastItemVisibleAboveButton("好友61（团子61）", "加入所选（0）")
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h640dp")
    fun dailyShareFriendSheetOnCompactScreenShowsAllButtonsAndLastFriend() {
        seedFriends(61)
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
            .putString(SettingKeys.DAILY_SHARE_TARGET_UIN.key, "10001")
            .putString(SettingKeys.DAILY_SHARE_TARGET_NAME.key, "好友1")
            .commit()
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ManualScreen(live, onBack = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("分享好友"))
        compose.onNodeWithText("分享好友").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("刷新好友列表").assertIsDisplayed()
        compose.onNodeWithText("清除已选").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        assertLastItemVisibleAboveButton("好友61", "保存")
    }

    @Test
    fun openFriendListSheetRefreshesRosterLiveWithoutLosingSelection() {
        seedFriends(2)
        val live = LiveState(ctx)
        live.start()
        try {
            compose.setContent {
                AevumTheme {
                    CompositionLocalProvider(LocalReducedMotion provides true) {
                        SettingsScreen(live, onBack = {}, onOpen = {})
                    }
                }
            }
            compose.waitForIdle()
            compose.onNode(hasScrollAction()).performScrollToNode(hasText("PK 名单"))
            compose.onNodeWithText("PK 名单").performClick()
            compose.waitForIdle()

            compose.onNodeWithText("已选 0 / 2").assertIsDisplayed()
            compose.onNodeWithText("好友1").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("已选 1 / 2").assertIsDisplayed()

            // 模拟弹窗已打开时 QQ 回传最新全量名册（61 人）
            seedFriends(61)
            ShadowLooper.shadowMainLooper().idleFor(600, TimeUnit.MILLISECONDS)
            compose.waitForIdle()

            compose.onNodeWithText("已选 1 / 61").assertIsDisplayed()
            assertLastItemVisibleAboveButton("好友61", "保存")
        } finally {
            live.stop()
        }
    }
}

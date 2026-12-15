package io.github.juwanhwang.autoqqpet.ui

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.pet.ManualAction
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.screens.ManualScreen
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.LocalReducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1200dp-xxhdpi")
class ManualDailyShareUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val ctx: Context get() = app

    @Before
    fun setUp() {
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        EulaTerms.markAgreed(ctx)
        UiPrefs.init(ctx)
        // 写入模拟好友名册
        val friends = JSONObject().put("roster", "10001⋄小团子~20002⋄测试好友").toString()
        Store.prefs(ctx).edit().putString(Store.EXTRACT_FRIENDS, friends).commit()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h740dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun quickSparkShowsInputsAndCanScrollToLastFriend() {
        val live = LiveState(ctx)
        live.backend.setQuickSparkTargetsFor("90000", (10001..10030).map(Int::toString))
        compose.setContent { AevumTheme { ManualScreen(live, onBack = {}) } }
        compose.onNodeWithText("快捷踩踩多号名单").performClick()

        for (hint in listOf("输入副号 QQ 切换配置", "手填要踩的 QQ 号（可逗号分隔）")) {
            compose.onNode(hasSetTextAction() and hasAnySibling(hasText(hint)))
                .assertIsDisplayed().assertWidthIsAtLeast(120.dp)
        }
        compose.onNodeWithText("10001").assertIsDisplayed()

        val list = compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("输入副号 QQ 切换配置")))
        list.performScrollToKey("10030")
        compose.onNodeWithText("10030").assertIsDisplayed()
    }

    @Test
    fun selectFriendManualShareWorksWhenAutoOffAndToggleSendsSetopt() {
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ManualScreen(live, onBack = {})
                }
            }
        }
        compose.waitForIdle()

        // 1. 选择并保存分享好友
        compose.onNodeWithText("分享好友").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("小团子").performClick()
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()

        assertEquals("10001", live.backend.string(SettingKeys.DAILY_SHARE_TARGET_UIN.key, ""))
        assertEquals("小团子", live.backend.string(SettingKeys.DAILY_SHARE_TARGET_NAME.key, ""))
        assertEquals("10001", Store.settingsJson(ctx).optString(SettingKeys.DAILY_SHARE_TARGET_UIN.key))
        compose.onNodeWithText("小团子（10001）").assertExists()

        // 2. 自动开关关闭状态下，点击「手动分享并领取」照常下发命令并展示分享+领奖结果
        assertFalse(live.backend.bool(SettingKeys.DAILY_SHARE_ON.key, false))
        compose.onNodeWithText("手动分享并领取").performClick()
        compose.waitForIdle()

        val shareIntent = shadowOf(app).broadcastIntents.last {
            it.getStringExtra("action") == ManualAction.COMMAND && it.getStringExtra("op") == ManualAction.DAILY_SHARE.name
        }
        assertEquals("10001", shareIntent.getStringExtra("uin"))
        assertEquals("小团子", shareIntent.getStringExtra("name"))

        val reply = shareIntent.getParcelableExtra("reply", Messenger::class.java)!!
        reply.send(Message.obtain().apply {
            arg1 = 1
            data = Bundle().apply { putString("text", "分享成功（已发给 小团子（10001））；领奖成功（金币×300）") }
        })
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        compose.onNodeWithText("分享成功（已发给 小团子（10001））；领奖成功（金币×300）").assertExists()

        // 3. 切换「自动每日分享」开关会写 prefs 并发送 setopt
        compose.onNodeWithText("自动每日分享").performClick()
        compose.waitForIdle()
        assertTrue(live.backend.bool(SettingKeys.DAILY_SHARE_ON.key, false))
        val setoptIntent = shadowOf(app).broadcastIntents.last {
            it.getStringExtra("action") == Backend.SETOPT && it.getStringExtra("key") == SettingKeys.DAILY_SHARE_ON.key
        }
        assertEquals("true", setoptIntent.getStringExtra("value"))
    }

    @Test
    fun dailySparkToggleAndTimePickerPersistAndBroadcast() {
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ManualScreen(live, onBack = {})
                }
            }
        }
        compose.waitForIdle()

        assertFalse(live.backend.bool(SettingKeys.DAILY_SPARK_ON.key, false))
        compose.onNodeWithText("未开启 · 开启「定时自动踩一踩」后每天 08:20 触发").assertExists()
        compose.onNodeWithText("每天 08:20 触发（自动附加随机抖动，并与名片赞/每日分享错峰）").assertDoesNotExist()

        compose.onNodeWithText("定时自动踩一踩").performClick()
        compose.waitForIdle()
        assertTrue(live.backend.bool(SettingKeys.DAILY_SPARK_ON.key, false))
        compose.onNodeWithText("每天 08:20 触发（自动附加随机抖动，并与名片赞/每日分享错峰）").assertExists()
        val toggleIntent = shadowOf(app).broadcastIntents.last {
            it.getStringExtra("action") == Backend.SETOPT && it.getStringExtra("key") == SettingKeys.DAILY_SPARK_ON.key
        }
        assertEquals("true", toggleIntent.getStringExtra("value"))

        compose.onNodeWithText("定时踩踩时间").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("00:15").performClick()
        compose.onNodeWithText("保存（00:15）").performClick()
        compose.waitForIdle()

        assertEquals(15, live.backend.int(SettingKeys.DAILY_SPARK_AT_MIN.key, 0))
        assertEquals(15, Store.settingsJson(ctx).optInt(SettingKeys.DAILY_SPARK_AT_MIN.key))
        compose.onNodeWithText("每天 00:15 触发（自动附加随机抖动，并与名片赞/每日分享错峰）").assertExists()
        val timeIntent = shadowOf(app).broadcastIntents.last {
            it.getStringExtra("action") == Backend.SETOPT && it.getStringExtra("key") == SettingKeys.DAILY_SPARK_AT_MIN.key
        }
        assertEquals("15", timeIntent.getStringExtra("value"))
    }
}

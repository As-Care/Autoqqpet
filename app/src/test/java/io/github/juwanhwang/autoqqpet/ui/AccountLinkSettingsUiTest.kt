package io.github.juwanhwang.autoqqpet.ui

import android.app.Application
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.screens.SettingsCard
import io.github.juwanhwang.autoqqpet.ui.settings.Group
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsEnv
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.LocalReducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 大小号联动设置页分流验证：
 *  1. 关闭「启用大小号联动」时，隐藏角色选择与全部大号/小号选项；
 *  2. 开启后先只出现「大号配置 / 小号配置」分段选择；
 *  3. 选「大号配置」只显示大号选项（信任小号与召回策略），隐藏全部小号选项；
 *  4. 选「小号配置」只显示小号选项（目标大号、雇大号 PK/打工、送败），隐藏全部大号选项；
 *  5. 老版本已配数据自动归位对应角色；全部文案严防拼音首字母 "hh" 误命中火花搜索。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1400dp-xxhdpi")
class AccountLinkSettingsUiTest {
    @get:Rule val compose = createComposeRule()

    private fun tap(text: String) {
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun freshApp(): Application {
        val app: Application = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        Store.prefs(app).edit().clear().commit()
        EulaTerms.markAgreed(app)
        UiPrefs.init(app)
        return app
    }

    @Test fun toggleAndSwitchBetweenMainAndAltConfigsShowsOnlyRelevantOptions() {
        val app = freshApp()
        val live = LiveState(app)
        val rows = SettingsRegistry.all.filter { it.group == Group.ACCOUNT_LINK }
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SettingsCard(live, rows, note = {})
                }
            }
        }
        compose.waitForIdle()

        // 1. 默认关闭：只看到总开关，其余全部隐藏
        compose.onNodeWithText("启用大小号联动").assertExists()
        compose.onNodeWithText("当前账号配置").assertDoesNotExist()
        compose.onNodeWithText("大号配置").assertDoesNotExist()
        compose.onNodeWithText("小号配置").assertDoesNotExist()
        compose.onNodeWithText("信任的联动小号").assertDoesNotExist()
        compose.onNodeWithText("被联动小号雇佣时召回").assertDoesNotExist()
        compose.onNodeWithText("目标大号").assertDoesNotExist()
        compose.onNodeWithText("每天雇大号 PK").assertDoesNotExist()
        compose.onNodeWithText("雇大号打工（强约束）").assertDoesNotExist()
        compose.onNodeWithText("每天输给大号 PK").assertDoesNotExist()

        // 2. 开启总开关（新用户未选过角色）：仅出现「大号配置 / 小号配置」选择，不倾倒任何子项
        tap("启用大小号联动")
        compose.onNodeWithText("当前账号配置").assertExists()
        compose.onNodeWithText("大号配置").assertExists()
        compose.onNodeWithText("小号配置").assertExists()
        compose.onNodeWithText("信任的联动小号").assertDoesNotExist()
        compose.onNodeWithText("目标大号").assertDoesNotExist()
        compose.onNodeWithText("每天雇大号 PK").assertDoesNotExist()

        // 3. 选择「大号配置」：只出现大号专属两项，小号项全部隐藏
        tap("大号配置")
        assertEquals(AccountLinkPolicy.ROLE_MAIN, RunnerConfig.fromPrefs(live.backend.prefs).linkRole)
        compose.onNodeWithText("信任的联动小号").assertExists()
        compose.onNodeWithText("被联动小号雇佣时召回").assertExists()
        compose.onNodeWithText("目标大号").assertDoesNotExist()
        compose.onNodeWithText("每天雇大号 PK").assertDoesNotExist()
        compose.onNodeWithText("雇大号打工（强约束）").assertDoesNotExist()
        compose.onNodeWithText("每天输给大号 PK").assertDoesNotExist()

        // 4. 切到「小号配置」：只出现小号专属项，大号项全部隐藏
        tap("小号配置")
        assertEquals(AccountLinkPolicy.ROLE_ALT, RunnerConfig.fromPrefs(live.backend.prefs).linkRole)
        compose.onNodeWithText("目标大号").assertExists()
        compose.onNodeWithText("每天雇大号 PK").assertExists()
        compose.onNodeWithText("雇大号打工（强约束）").assertExists()
        compose.onNodeWithText("每天输给大号 PK").assertExists()
        compose.onNodeWithText("信任的联动小号").assertDoesNotExist()
        compose.onNodeWithText("被联动小号雇佣时召回").assertDoesNotExist()

        // 5. 再次关闭总开关：角色选择与全部选项重新隐藏
        tap("启用大小号联动")
        assertFalse(RunnerConfig.fromPrefs(live.backend.prefs).linkOn)
        compose.onNodeWithText("当前账号配置").assertDoesNotExist()
        compose.onNodeWithText("目标大号").assertDoesNotExist()
        compose.onNodeWithText("信任的联动小号").assertDoesNotExist()
    }

    @Test fun legacyConfiguredAccountsAutoInferRoleAndNeverPolluteSparkSearch() {
        val app = freshApp()
        val backend = Backend(app)
        val bools = mutableMapOf<String, Boolean>(SettingKeys.LINK_ON.key to true)
        val strings = mutableMapOf<String, String>()
        val env = object : SettingsEnv {
            override val context: Context = app
            override val backend: Backend = backend
            override fun bool(key: String, def: Boolean): Boolean = bools[key] ?: def
            override fun string(key: String, def: String): String = strings[key] ?: def
            override fun int(key: String, def: Int): Int = def
            override fun navigate(route: Route) {}
            override fun dialog(spec: DialogSpec) {}
            override fun openFriendList(which: String) {}
            override fun note(text: String) {}
        }
        val groupSettings = SettingsRegistry.all.filter { it.group == Group.ACCOUNT_LINK }
        fun byId(id: String) = groupSettings.first { it.id == id }

        // 旧版大号（仅配了 link_partner_uins、无 link_role）：自动展示大号配置
        strings[SettingKeys.LINK_PARTNER_UINS.key] = "10001,10002"
        assertTrue(byId("link_partner_uins").visible(env))
        assertTrue(byId(SettingKeys.LINK_PARTNER_RECALL_MODE.key).visible(env))
        assertFalse(byId("link_main_target").visible(env))
        assertFalse(byId(SettingKeys.LINK_PK_HIRE_ON.key).visible(env))

        // 旧版小号（仅配了 link_main_uin、无 link_role）：自动展示小号配置
        strings.clear()
        strings[SettingKeys.LINK_MAIN_UIN.key] = "88888"
        assertTrue(byId("link_main_target").visible(env))
        assertTrue(byId(SettingKeys.LINK_PK_HIRE_ON.key).visible(env))
        assertFalse(byId("link_partner_uins").visible(env))
        assertFalse(byId(SettingKeys.LINK_PARTNER_RECALL_MODE.key).visible(env))

        // 严防拼音首字母 "hh" 误命中（保护「火花」搜索）
        for (role in listOf("", AccountLinkPolicy.ROLE_MAIN, AccountLinkPolicy.ROLE_ALT)) {
            strings[SettingKeys.LINK_ROLE.key] = role
            for (s in groupSettings) {
                assertFalse(
                    "设置 ${s.id}（role=$role）语料误命中拼音首字母 hh",
                    SettingsRegistry.matches(s, env, "hh"),
                )
            }
        }
    }
}

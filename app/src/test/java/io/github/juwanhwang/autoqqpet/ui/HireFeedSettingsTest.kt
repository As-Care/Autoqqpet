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
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.pet.HireFeedPlan
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.screens.SettingsCard
import io.github.juwanhwang.autoqqpet.ui.settings.Group
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.LocalReducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp-xxhdpi")
class HireFeedSettingsTest {
    @get:Rule val compose = createComposeRule()

    private fun tap(text: String) {
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    @Test fun switchingModesShowsOnlyTheActiveValueAndRemembersBoth() {
        val app: Application = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        Store.prefs(app).edit().clear().commit()
        EulaTerms.markAgreed(app)
        UiPrefs.init(app)
        val live = LiveState(app)
        val rows = SettingsRegistry.all.filter { it.group == Group.MONEY }
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SettingsCard(live, rows, note = {})
                }
            }
        }
        fun saved() = RunnerConfig.fromPrefs(live.backend.prefs).hireFeed
        compose.onNodeWithText("每次喂几块饼干").assertDoesNotExist()
        compose.onNodeWithText("目标饱食度").assertDoesNotExist()
        tap("雇佣后自动喂食")
        tap("固定数量")
        assertEquals(HireFeedPlan("fixed", 1), saved())
        tap("每次喂几块饼干")
        tap("3")
        tap("保存")
        tap("雇佣后自动喂食")
        tap("按饱食度")
        compose.onNodeWithText("每次喂几块饼干").assertDoesNotExist()
        tap("目标饱食度")
        compose.onNodeWithText("70").assertExists()
        compose.onNodeWithText("80").assertExists()
        tap("90")
        tap("保存")
        assertEquals(HireFeedPlan("target", 3, 90), saved())
        tap("雇佣后自动喂食")
        tap("固定数量")
        assertEquals(HireFeedPlan("fixed", 3, 90), saved())
        compose.onNodeWithText("目标饱食度").assertDoesNotExist()
        tap("雇佣后自动喂食")
        tap("关闭")
        compose.onNodeWithText("每次喂几块饼干").assertDoesNotExist()
        assertEquals(false, saved().enabled)
    }
}

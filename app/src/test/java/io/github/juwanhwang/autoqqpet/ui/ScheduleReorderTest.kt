package io.github.juwanhwang.autoqqpet.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.NamedSchedule
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.screens.ScheduleScreen
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.LocalReducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 排班步骤重排序回归测试（修复 As-Care/Autoqqpet #1）：
 *  - 拖拽把手连续跨多张卡片拖动并松手后，最新顺序完整落盘（不被旧 model 闭包覆盖）；
 *  - 无障碍「上移 / 下移」（`onMoveBy`）立刻以实时顺序落盘；
 *  - 将末尾 `FOREVER` 步骤移离末尾时，保存新顺序的同时降级为 1 次并展示提示。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1600dp-xxhdpi")
class ScheduleReorderTest {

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

    private fun seedSchedule(steps: List<Step>) {
        val backend = Backend(ctx)
        val lib = ScheduleLibrary(
            startId = "p1",
            plans = listOf(NamedSchedule(id = "p1", name = "测试排班", schedule = Schedule(steps = steps))),
        )
        backend.saveScheduleLibrary(lib)
    }

    private fun renderSchedule() {
        val live = LiveState(ctx)
        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ScheduleScreen(live, onBack = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasText("添加一步"))
        compose.waitForIdle()
    }

    @Test
    fun dragHandleAcrossMultipleStepsPersistsNewOrder() {
        seedSchedule(
            listOf(
                Step(id = "s1", kind = StepKind.STUDY, attr = "力量", goal = GoalType.COUNT, n = 2),
                Step(id = "s2", kind = StepKind.WORK, goal = GoalType.COUNT, n = 3),
                Step(id = "s3", kind = StepKind.ADVENTURE, goal = GoalType.COUNT, n = 4),
            ),
        )
        renderSchedule()

        // 必须查未合并语义树（useUnmergedTree=true）：父 Row 带 combinedClickable(mergeDescendants=true)，
        // 合并树会把子 Box 的「拖动排序」并入整行卡片，导致 boundsInRoot.center 落在卡片正中而根本点不到左侧 44dp 把手！
        val handles = compose.onAllNodesWithContentDescription("拖动排序", useUnmergedTree = true)
            .fetchSemanticsNodes()
            .sortedBy { it.boundsInRoot.top }
        assertEquals("应展示全部 3 张步骤卡的拖拽把手", 3, handles.size)
        assertTrue("应命中的是左侧 44dp 拖拽把手而非整行卡片", handles[0].boundsInRoot.width < 200f)

        val start = handles[0].boundsInRoot.center
        val totalDy = (handles[2].boundsInRoot.bottom - start.y) + 80f
        val root = compose.onRoot()

        // 关键：down 与首次越过 touchSlop 的位移必须在同一次 performTouchInput 内完成（32ms << 400ms 长按阈值），
        // 否则父 Row 的 combinedClickable 长按计时器会先触发弹出 StepMenu 遮罩并拦截后续移动。
        val slopMove = 48f
        root.performTouchInput {
            down(start)
            moveBy(Offset(0f, slopMove / 2f))
            moveBy(Offset(0f, slopMove / 2f))
        }
        compose.waitForIdle()
        var moved = slopMove
        val stepDy = 24f
        while (moved < totalDy) {
            val dy = minOf(stepDy, totalDy - moved)
            root.performTouchInput { moveBy(Offset(0f, dy)) }
            compose.waitForIdle()
            moved += dy
        }
        root.performTouchInput { up() }
        compose.waitForIdle()

        val persisted = Backend(ctx).loadScheduleLibrary().startPlan.schedule.steps.map { it.id }
        assertEquals("连续跨 2 步拖到底并松手后应完整落盘新顺序", listOf("s2", "s3", "s1"), persisted)
    }

    @Test
    fun accessibilityMoveByPersistsAndDowngradesForeverLeavingEnd() {
        seedSchedule(
            listOf(
                Step(id = "s1", kind = StepKind.STUDY, attr = "力量", goal = GoalType.COUNT, n = 2),
                Step(id = "s2", kind = StepKind.WORK, goal = GoalType.COUNT, n = 3),
                Step(id = "s3", kind = StepKind.ADVENTURE, goal = GoalType.FOREVER, n = 0),
            ),
        )
        renderSchedule()

        // 1. 第 1 步（s1）执行「下移」→ 必须真正落盘为 [s2, s1, s3]（修复旧 move + commit(model) 覆写回旧顺序的 Bug）
        val step1 = compose.onNode(hasContentDescription("第 1 步", substring = true)).fetchSemanticsNode()
        val moveDown = step1.config[SemanticsActions.CustomActions].first { it.label == "下移" }
        compose.runOnUiThread { moveDown.action() }
        compose.waitForIdle()
        assertEquals(
            listOf("s2", "s1", "s3"),
            Backend(ctx).loadScheduleLibrary().startPlan.schedule.steps.map { it.id },
        )

        // 2. 第 3 步（s3，FOREVER）执行「上移」离开末尾 → 落盘为 [s2, s3, s1]，且 s3 降级为 1 次并给出提示
        val step3 = compose.onNode(hasContentDescription("第 3 步", substring = true)).fetchSemanticsNode()
        val moveUp = step3.config[SemanticsActions.CustomActions].first { it.label == "上移" }
        compose.runOnUiThread { moveUp.action() }
        compose.waitForIdle()

        val savedSteps = Backend(ctx).loadScheduleLibrary().startPlan.schedule.steps
        assertEquals(listOf("s2", "s3", "s1"), savedSteps.map { it.id })
        val movedForever = savedSteps[1]
        assertEquals(GoalType.COUNT, movedForever.goal)
        assertEquals(1, movedForever.n)
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasText("无限循环只能留在最后一步", substring = true))
        compose.waitForIdle()
        assertTrue(
            compose.onNodeWithText("无限循环只能留在最后一步", substring = true)
                .fetchSemanticsNode().size.height > 0,
        )
    }
}

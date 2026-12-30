package io.github.juwanhwang.autoqqpet.ui.screens

import io.github.juwanhwang.autoqqpet.ui.theme.animateDpAtLeast
import io.github.juwanhwang.autoqqpet.ui.theme.animateFloatIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.GoalType
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.pet.NamedSchedule
import io.github.juwanhwang.autoqqpet.pet.Rule
import io.github.juwanhwang.autoqqpet.pet.RuleThen
import io.github.juwanhwang.autoqqpet.pet.RuleWhen
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary
import io.github.juwanhwang.autoqqpet.pet.Step
import io.github.juwanhwang.autoqqpet.pet.StepKind
import io.github.juwanhwang.autoqqpet.pet.TodayTally
import io.github.juwanhwang.autoqqpet.pet.Wrap
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumSwitch
import io.github.juwanhwang.autoqqpet.ui.components.AevumDialogHost
import io.github.juwanhwang.autoqqpet.ui.components.AevumSheet
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.components.GlyphBadge
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.components.IconButtonCircle
import io.github.juwanhwang.autoqqpet.ui.components.NumberStepper
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.PetGlyph
import io.github.juwanhwang.autoqqpet.ui.components.PetMood
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.SegmentOption
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedPicker
import io.github.juwanhwang.autoqqpet.ui.components.ToastHost
import io.github.juwanhwang.autoqqpet.ui.components.pressable
import io.github.juwanhwang.autoqqpet.ui.components.rememberToast
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Motion
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics
import io.github.juwanhwang.autoqqpet.ui.theme.reducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.snappySpring
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.LocalDate

// 次数与分钟的可输范围：与 Schedule.sanitized() 的钳位一致（两边不一致会“输了却被改掉”）
private val COUNT_RANGE = 1..99
private val MINUTES_RANGE = 5..1440

/**
 * 排班编辑器。
 *  - 步骤是一叠卡片：按住左侧把手上下拖，其他卡片用弹簧让位；松手才保存（拖拽过程中绝不写盘）。
 *  - 每一步用一个分步面板设置：做什么 → 哪一组 → 哪一条 → 做到什么程度 → 多少；取消不留痕迹。
 *  - 规则读起来是一句话：“体力低于 30 时，先照顾”。
 *  - 只有最后一步能无限循环；被挤离末尾时降为 1 次，并当场说明。
 * 开关只有一个：主页「怎么干活」的「排班」（adv_mode=custom），这里只读它或一键切过去。
 */
@Composable
fun ScheduleScreen(live: LiveState, onBack: () -> Unit) {
    val c = Aevum.colors
    val backend = live.backend
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val toast = rememberToast()
    val list = rememberLazyListState()
    @Suppress("UNUSED_VARIABLE") val v = live.dataVersion

    var lib by remember { mutableStateOf(backend.loadScheduleLibrary()) }
    var selectedPlanId by remember { mutableStateOf(lib.startId) }
    val selectedPlan = lib.planById(selectedPlanId) ?: lib.startPlan
    val model = selectedPlan.schedule
    var note by remember { mutableStateOf("") }
    var dialog by remember { mutableStateOf<DialogSpec?>(null) }
    var wizard by remember { mutableStateOf<Int?>(null) }      // 正在编辑的步骤序号；-1 = 新增
    var stepMenu by remember { mutableStateOf<Int?>(null) }
    var ruleWizard by remember { mutableStateOf(false) }
    var templateSheet by remember { mutableStateOf(false) }
    var nameSheetMode by remember { mutableStateOf<String?>(null) }  // "new" | "rename"
    var nextPlanSheet by remember { mutableStateOf(false) }

    // 拖拽状态
    var dragId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var awaitIndex by remember { mutableIntStateOf(-1) }
    var dragDirty by remember { mutableStateOf(false) }

    val custom = live.snapshot.mode == "custom"
    val runtimePlanId = remember(live.dataVersion, live.now / 5000) {
        readRuntimePlanId(live.dailyRaw(), LocalDate.now())
    }
    val runningPlanId = lib.resolveActivePlan(runtimePlanId).id
    val (cursor, progress) = remember(live.dataVersion, live.now / 5000, model.steps, selectedPlan.id, runningPlanId) {
        if (selectedPlan.id == runningPlanId) readProgress(live, model.steps, live.now) else 0 to emptyMap()
    }
    val finishedToday = remember(model, cursor, progress) {
        isScheduleFinishedForDay(model, cursor, progress)
    }

    // 外部（主存/QQ 同步）变更时刷新内存态：拖拽中或弹窗编辑中不覆盖，避免打断用户操作
    val editing = dragId != null || dragDirty || wizard != null || stepMenu != null ||
        ruleWizard || templateSheet || dialog != null || nameSheetMode != null || nextPlanSheet
    LaunchedEffect(live.dataVersion, editing) {
        if (editing) return@LaunchedEffect
        val disk = backend.loadScheduleLibrary()
        if (disk != lib) {
            lib = disk
            if (disk.planById(selectedPlanId) == null) selectedPlanId = disk.startId
        }
    }

    // 拖拽重排尚未落盘时若页面离开/销毁，强制落盘避免静默丢改动
    val latestLib by rememberUpdatedState(lib)
    val latestDragDirty by rememberUpdatedState(dragDirty)
    DisposableEffect(Unit) {
        onDispose {
            if (latestDragDirty) {
                backend.saveScheduleLibrary(latestLib.sanitized())
            }
        }
    }

    fun activePlanId(): String = lib.planById(selectedPlanId)?.id ?: lib.startPlan.id

    /**
     * 实时读取当前选中排班。拖拽回调由 pointerInput 的长期协程持有，捕获的 model 是
     * 组合期快照；这里直接读 lib 这个 State，保证拿到 move() 之后的最新顺序。
     */
    fun currentSchedule(): Schedule = (lib.planById(selectedPlanId) ?: lib.startPlan).schedule

    fun commitLib(nextLib: ScheduleLibrary, selectId: String = activePlanId(), toastText: String? = null) {
        dragDirty = false
        val clean = nextLib.sanitized()
        lib = clean
        selectedPlanId = clean.planById(selectId)?.id ?: clean.startId
        backend.saveScheduleLibrary(clean)
        if (toastText != null) toast.show(toastText)
    }

    fun commit(next: Schedule, toastText: String? = null) {
        dragDirty = false
        val planId = activePlanId()
        val lost = next.steps.filterIndexed { i, s -> s.goal == GoalType.FOREVER && i != next.steps.size - 1 }
        note = if (lost.isEmpty()) "" else "无限循环只能留在最后一步，已把离开末尾的那一步改成 1 次。想让它循环，拖回最后。"
        val fixed = backend.withUniqueIds(next.sanitized())
        val nextLib = lib.updatePlan(planId) { it.copy(schedule = fixed) }
        commitLib(nextLib, planId, toastText)
    }

    /** 落盘当前 lib 里的排班（不经调用点的 model 快照，避免把拖拽或移动结果写回旧顺序）。 */
    fun commitCurrent(toastText: String? = null) = commit(currentSchedule(), toastText)

    fun move(from: Int, to: Int) {
        val planId = activePlanId()
        val steps = currentSchedule().steps
        if (from == to || from !in steps.indices || to !in steps.indices) return
        val l = steps.toMutableList()
        l.add(to, l.removeAt(from))
        // 拖拽/移动过程中只改内存顺序、不提前 sanitized()：
        // 既避免把 FOREVER 拖出末尾又拖回时误毁，也保证松手 commitCurrent() 能准确检测并弹出降级说明。
        lib = lib.copy(
            plans = lib.plans.map { p ->
                if (p.id == planId) p.copy(schedule = p.schedule.copy(steps = l)) else p
            },
        )
        dragDirty = true
    }

    Box(Modifier.fillMaxSize()) {
        Page(title = "排班", onBack = onBack, state = list, subtitle = "按顺序做，做完一步进下一步。") {
            // ── 启用状态 ──
            item(key = "mode") {
                AevumCard(modifier = Modifier.padding(top = Space.lg), contentPadding = PaddingValues(Space.lg)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GlyphBadge(Glyphs.Calendar, if (custom) c.success else c.inkMuted, size = 38.dp)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text(if (custom) "正在按排班干活" else "排班未启用", style = AevumType.bodyStrong, color = c.ink)
                            Text(
                                if (custom) "主页「怎么干活」选的是排班。" else "现在按「${Copy.modeLabel(live.snapshot.mode)}」干活。",
                                style = AevumType.caption, color = c.inkMuted,
                            )
                        }
                    }
                    AnimatedVisibility(visible = !custom && model.steps.isNotEmpty()) {
                        Column {
                            Spacer(Modifier.height(Space.md))
                            AevumButton("改用排班干活", onClick = {
                                haptics.confirm()
                                backend.setMode("custom")
                                live.refresh()
                                toast.show("已改用排班")
                            }, tone = ButtonTone.SECONDARY)
                        }
                    }
                    AnimatedVisibility(visible = custom) {
                        Column {
                            Spacer(Modifier.height(Space.md))
                            AevumButton("切回最优调度", onClick = {
                                haptics.confirm()
                                backend.setMode("auto")
                                live.refresh()
                                toast.show("已切回最优调度")
                            }, tone = ButtonTone.GHOST)
                        }
                    }
                }
            }
            // ── 多套排班方案切换 ──
            item(key = "plans") {
                Column {
                    SectionLabel(
                        "排班方案 · ${lib.plans.size}/${ScheduleLibrary.MAX_PLANS}",
                        trailing = {
                            if (selectedPlan.id == lib.startId) {
                                Text("每日起始", style = AevumType.micro, color = c.accent)
                            } else if (custom && selectedPlan.id == runningPlanId) {
                                Text("当前运行", style = AevumType.micro, color = c.success)
                            }
                        },
                    )
                    AevumCard(contentPadding = PaddingValues(Space.md)) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            lib.plans.forEach { p ->
                                val isSel = p.id == selectedPlan.id
                                val isStart = p.id == lib.startId
                                val isRunning = custom && p.id == runningPlanId
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(Radius.md))
                                        .background(if (isSel) c.accentSoft else c.sunken)
                                        .border(
                                            if (isSel) 1.5.dp else 1.dp,
                                            if (isSel) c.accent else c.line,
                                            RoundedCornerShape(Radius.md),
                                        )
                                        .clickable {
                                            if (!isSel) {
                                                haptics.segment()
                                                selectedPlanId = p.id
                                            }
                                        }
                                        .padding(horizontal = Space.md, vertical = 8.dp),
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            (if (isStart) "★ " else "") + p.name,
                                            style = if (isSel) AevumType.bodyStrong else AevumType.body,
                                            color = if (isSel) c.accent else c.ink,
                                            maxLines = 1,
                                        )
                                        if (isRunning && lib.plans.size > 1) {
                                            Spacer(Modifier.width(4.dp))
                                            Box(
                                                Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(c.success),
                                            )
                                        }
                                    }
                                }
                            }
                            if (lib.plans.size < ScheduleLibrary.MAX_PLANS) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(Radius.md))
                                        .background(c.sunken)
                                        .border(1.dp, c.line, RoundedCornerShape(Radius.md))
                                        .clickable {
                                            haptics.tick()
                                            nameSheetMode = "new"
                                        }
                                        .padding(horizontal = Space.md, vertical = 8.dp),
                                ) {
                                    Text("+ 新建", style = AevumType.label, color = c.accent)
                                }
                            }
                        }
                        Spacer(Modifier.height(Space.sm))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            if (selectedPlan.id != lib.startId) {
                                PlanActionChip("设为起始") {
                                    haptics.confirm()
                                    commitLib(lib.copy(startId = selectedPlan.id), selectedPlan.id, "已设「${selectedPlan.name}」为每日起始排班")
                                }
                            }
                            PlanActionChip("重命名") {
                                haptics.tick()
                                nameSheetMode = "rename"
                            }
                            if (lib.plans.size < ScheduleLibrary.MAX_PLANS) {
                                PlanActionChip("复制") {
                                    haptics.tick()
                                    val (nextLib, created) = lib.addPlan("${selectedPlan.name} 副本", selectedPlan.schedule)
                                    commitLib(nextLib, created.id, "已复制为「${created.name}」")
                                }
                            }
                            if (lib.plans.size > 1) {
                                PlanActionChip("删除", danger = true) {
                                    dialog = DialogSpec(
                                        title = "删除「${selectedPlan.name}」？",
                                        message = "删除后不可恢复；若有其他排班串联指向它，会自动解除串联。",
                                        confirm = "删除",
                                        dismiss = "取消",
                                        danger = true,
                                        onConfirm = {
                                            val nextLib = lib.deletePlan(selectedPlan.id)
                                            commitLib(nextLib, nextLib.startId, "已删除「${selectedPlan.name}」")
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // ── 跑完一轮后 ──
            item(key = "wrap") {
                Column {
                    SectionLabel("跑完一轮后")
                    SegmentedPicker(
                        options = Wrap.entries.map { SegmentOption(it.name, it.shortCn) },
                        selectedKey = model.wrap.name,
                        onSelect = { k ->
                            val nextWrap = Wrap.valueOf(k)
                            val fallbackNextId = if (nextWrap == Wrap.NEXT_SCHEDULE && model.nextScheduleId.isBlank()) {
                                lib.plans.firstOrNull { it.id != selectedPlan.id }?.id.orEmpty()
                            } else model.nextScheduleId
                            commit(model.copy(wrap = nextWrap, nextScheduleId = fallbackNextId))
                        },
                        contentDescription = "跑完一轮后",
                    )
                    AnimatedVisibility(visible = model.wrap == Wrap.NEXT_SCHEDULE) {
                        val otherPlans = lib.plans.filter { it.id != selectedPlan.id }
                        val targetPlan = lib.planById(model.nextScheduleId)
                        Column {
                            Spacer(Modifier.height(Space.sm))
                            AevumCard(contentPadding = PaddingValues(Space.md)) {
                                if (otherPlans.isEmpty()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            "还没有第二套排班，先新建一套才能串联。",
                                            style = AevumType.caption,
                                            color = c.inkMuted,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Spacer(Modifier.width(Space.sm))
                                        PlanActionChip("+ 新建") {
                                            haptics.tick()
                                            nameSheetMode = "new"
                                        }
                                    }
                                } else {
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                haptics.tick()
                                                nextPlanSheet = true
                                            },
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text("下一套排班", style = AevumType.label, color = c.inkMuted)
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                targetPlan?.name ?: "未指定 · 点击选择下一套排班",
                                                style = AevumType.bodyStrong,
                                                color = if (targetPlan != null) c.accent else c.warning,
                                            )
                                        }
                                        Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                                    }
                                    Spacer(Modifier.height(Space.xs))
                                    Text(
                                        "本套跑完后自动切换执行；次日 00:00 自动回到起始排班「${lib.startPlan.name}」。",
                                        style = AevumType.micro,
                                        color = c.inkFaint,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // ── 步骤 ──
            item(key = "steps_label") {
                SectionLabel(
                    if (model.steps.isEmpty()) "步骤" else "步骤 · ${model.steps.size}",
                    trailing = {
                        if (custom && model.steps.isNotEmpty()) {
                            if (finishedToday) {
                                Text("今日已完成", style = AevumType.label, color = c.success)
                            } else {
                                Text("第 ${(cursor + 1).coerceAtMost(model.steps.size)} 步进行中", style = AevumType.label, color = c.accent)
                            }
                        }
                    },
                )
            }
            item(key = "note") {
                AnimatedVisibility(visible = note.isNotEmpty(), enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = Space.sm)
                            .clip(RoundedCornerShape(Radius.md))
                            .background(c.warning.copy(alpha = 0.10f))
                            .padding(Space.md),
                    ) {
                        Icon(Glyphs.Info, null, tint = c.warning, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.sm))
                        Text(note, style = AevumType.caption, color = c.ink)
                    }
                }
            }
            if (model.steps.isEmpty()) {
                item(key = "empty") {
                    EmptySchedule(onTemplate = { tpl, name ->
                        haptics.confirm()
                        commit(tpl.cloneWithFreshIds(model.steps.map { it.id }.toSet()), "已套用「$name」")
                    })
                }
            }
            itemsIndexed(model.steps, key = { _, s -> "step_" + s.id }) { index, step ->
                val dragging = dragId == step.id
                val lift by animateFloatIn(if (dragging) 1f else 0f, label = "lift")
                val (cnt, mins) = progress[step.id] ?: (0 to 0)
                Box(
                    Modifier
                        .zIndex(if (dragging) 1f else 0f)
                        .then(
                            if (dragging) Modifier else Modifier.animateItem(
                                fadeInSpec = tween(Motion.SHORT), fadeOutSpec = tween(Motion.SHORT),
                                placementSpec = spring(dampingRatio = 0.82f, stiffness = 420f),
                            ),
                        )
                        .graphicsLayer {
                            translationY = if (dragging) dragOffset else 0f
                            val s = 1f + 0.03f * lift
                            scaleX = s; scaleY = s
                        }
                        .padding(bottom = Space.sm),
                ) {
                    StepCard(
                        index = index,
                        step = step,
                        isLast = index == model.steps.lastIndex,
                        current = custom && !finishedToday && step.enabled && index == cursor,
                        count = cnt, minutes = mins,
                        lift = lift,
                        onClick = { wizard = index },
                        onToggle = { on ->
                            val cur = currentSchedule()
                            val curIdx = cur.steps.indexOfFirst { it.id == step.id }
                            if (curIdx >= 0) {
                                val l = cur.steps.toMutableList()
                                l[curIdx] = cur.steps[curIdx].copy(enabled = on)
                                commit(cur.copy(steps = l), if (on) "已启用这一步" else "已禁用这一步")
                            }
                        },
                        onMenu = {
                            haptics.longPress()
                            stepMenu = currentSchedule().steps.indexOfFirst { it.id == step.id }.takeIf { it >= 0 }
                        },
                        onMoveBy = { d ->
                            val steps = currentSchedule().steps
                            val curIdx = steps.indexOfFirst { it.id == step.id }
                            if (curIdx >= 0) {
                                val to = (curIdx + d).coerceIn(0, steps.lastIndex)
                                if (to != curIdx) {
                                    move(curIdx, to)
                                    commitCurrent("已移动")
                                }
                            }
                        },
                        dragHandle = Modifier.reorderHandle(
                            key = "step_" + step.id,
                            onStart = { dragId = step.id; dragOffset = 0f; awaitIndex = -1; haptics.dragStart() },
                            onDrag = { dy ->
                                dragOffset += dy
                                val info = list.layoutInfo.visibleItemsInfo
                                val cur = info.firstOrNull { it.key == "step_" + step.id } ?: return@reorderHandle
                                if (awaitIndex >= 0 && cur.index != awaitIndex) return@reorderHandle   // 上一次交换还没落到布局上
                                awaitIndex = -1
                                val center = cur.offset + dragOffset + cur.size / 2f
                                val liveSteps = currentSchedule().steps
                                val i = liveSteps.indexOfFirst { it.id == step.id }
                                if (i < 0) return@reorderHandle
                                val next = info.firstOrNull { it.index == cur.index + 1 && (it.key as? String)?.startsWith("step_") == true }
                                val prev = info.firstOrNull { it.index == cur.index - 1 && (it.key as? String)?.startsWith("step_") == true }
                                if (next != null && center > next.offset + next.size / 2f && i < liveSteps.lastIndex) {
                                    move(i, i + 1)
                                    dragOffset -= (next.offset + next.size - (cur.offset + cur.size)).toFloat()
                                    awaitIndex = cur.index + 1
                                    haptics.segment()
                                } else if (prev != null && center < prev.offset + prev.size / 2f && i > 0) {
                                    move(i, i - 1)
                                    dragOffset += (cur.offset - prev.offset).toFloat()
                                    awaitIndex = cur.index - 1
                                    haptics.segment()
                                }
                            },
                            onEnd = {
                                haptics.dragEnd()
                                // 松手才落盘；位置差用弹簧收回
                                if (dragDirty) commitCurrent()
                                val from = dragOffset
                                scope.launch {
                                    animate(from, 0f, animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f)) { v, _ -> dragOffset = v }
                                    dragId = null
                                }
                            },
                        ),
                    )
                }
            }
            item(key = "add_step") {
                Column {
                    AevumButton("添加一步", glyph = Glyphs.Plus, tone = ButtonTone.SECONDARY, onClick = {
                        when {
                            model.steps.lastOrNull()?.goal == GoalType.FOREVER -> dialog = DialogSpec(
                                "最后一步是无限循环",
                                "无限循环必须留在最后。先把那一步改成次数或时长，再添加新步骤。", "好",
                            )
                            else -> wizard = -1
                        }
                    })
                    if (model.steps.isNotEmpty()) {
                        Spacer(Modifier.height(Space.sm))
                        AevumButton("切换预设模板", glyph = Glyphs.Calendar, tone = ButtonTone.GHOST, onClick = {
                            templateSheet = true
                        })
                    }
                    if (model.steps.size > 1) {
                        Spacer(Modifier.height(Space.sm))
                        Text(
                            "按住左侧把手拖动排序；轻点编辑，长按更多操作。卡片上的开关能临时禁用一步，配置不用删。",
                            style = AevumType.caption, color = c.inkMuted,
                            modifier = Modifier.padding(horizontal = Space.xs),
                        )
                    }
                }
            }
            // ── 规则 ──
            item(key = "rules") {
                Column {
                    SectionLabel("做不了的时候")
                    AevumCard(contentPadding = PaddingValues(vertical = Space.xs)) {
                        if (model.rules.isEmpty()) {
                            Text(
                                "没有规则时：当前这步做不了，就跳到下一步。",
                                style = AevumType.body, color = c.inkMuted,
                                modifier = Modifier.padding(Space.lg),
                            )
                        }
                        model.rules.forEachIndexed { i, r ->
                            RuleRow(r, onDelete = {
                                dialog = DialogSpec(
                                    title = "删掉这条规则？",
                                    message = ruleSentence(r),
                                    confirm = "删除", danger = true, dismiss = "取消",
                                    onConfirm = { commit(model.copy(rules = model.rules.filterIndexed { k, _ -> k != i }), "已删除") },
                                )
                            })
                        }
                    }
                    Spacer(Modifier.height(Space.sm))
                    AevumButton("添加规则", glyph = Glyphs.Plus, tone = ButtonTone.GHOST, onClick = {
                        if (model.rules.size >= Schedule.MAX_RULES) dialog = DialogSpec("规则已满", "最多 ${Schedule.MAX_RULES} 条。", "好")
                        else ruleWizard = true
                    })
                    Text(
                        "规则从上往下匹配，第一条命中的生效。喂食洗澡永远优先，不用写进排班。",
                        style = AevumType.caption, color = c.inkMuted,
                        modifier = Modifier.padding(horizontal = Space.xs, vertical = Space.sm),
                    )
                }
            }
        }
        ToastHost(toast)
        AevumDialogHost(dialog) { dialog = null }
    }

    // ── 面板 ──
    wizard?.let { idx ->
        val existingIds = model.steps.map { it.id }.toSet()
        val initialStep = if (idx >= 0) model.steps.getOrNull(idx) ?: Schedule.newStep()
        else Schedule.newStep().copy(id = Schedule.freshStepId(existingIds))
        StepWizard(
            live = live,
            initial = initialStep,
            takenIds = existingIds,
            isNew = idx < 0,
            isLast = idx < 0 || idx == model.steps.lastIndex,
            onDismiss = { wizard = null },
            onSave = { savedStep ->
                wizard = null
                val l = model.steps.toMutableList()
                val step = if (idx in l.indices && savedStep.kind != l[idx].kind && savedStep.id == l[idx].id) {
                    savedStep.copy(id = Schedule.freshStepId(l.map { it.id }.toSet()))
                } else {
                    savedStep
                }
                if (idx in l.indices) l[idx] = step else l += step
                commit(model.copy(steps = l), if (idx < 0) "已添加" else "已保存")
            },
        )
    }
    stepMenu?.let { idx ->
        val step = model.steps.getOrNull(idx)
        if (step == null) stepMenu = null else StepMenu(
            step = step,
            onDismiss = { stepMenu = null },
            onToggle = {
                stepMenu = null
                val l = model.steps.toMutableList()
                l[idx] = step.copy(enabled = !step.enabled)
                commit(model.copy(steps = l), if (step.enabled) "已禁用这一步" else "已启用这一步")
            },
            onEdit = { stepMenu = null; wizard = idx },
            onDuplicate = {
                stepMenu = null
                val l = model.steps.toMutableList()
                l.add(idx + 1, step.copy(id = backend.newStepId(l.map { it.id }.toSet())))
                commit(model.copy(steps = l), "已复制")
            },
            onDelete = {
                stepMenu = null
                val l = model.steps.toMutableList().apply { removeAt(idx) }
                commit(model.copy(steps = l), "已删除")
            },
        )
    }
    if (ruleWizard) {
        RuleWizard(onDismiss = { ruleWizard = false }) { r ->
            ruleWizard = false
            commit(model.copy(rules = model.rules + r), "已添加规则")
        }
    }
    if (templateSheet) {
        TemplateSheet(
            onDismiss = { templateSheet = false },
            onSelect = { tpl, name ->
                templateSheet = false
                haptics.confirm()
                commit(tpl.cloneWithFreshIds(model.steps.map { it.id }.toSet()), "已套用「$name」")
            },
        )
    }
    nameSheetMode?.let { mode ->
        PlanNameSheet(
            title = if (mode == "new") "新建排班方案" else "重命名排班",
            initial = if (mode == "new") "排班 ${lib.plans.size + 1}" else selectedPlan.name,
            onDismiss = { nameSheetMode = null },
            onConfirm = { newName ->
                nameSheetMode = null
                if (mode == "new") {
                    val (nextLib, created) = lib.addPlan(newName, Schedule())
                    commitLib(nextLib, created.id, "已新建「${created.name}」")
                } else {
                    val nextLib = lib.updatePlan(selectedPlan.id) { it.copy(name = newName) }
                    commitLib(nextLib, selectedPlan.id, "已重命名为「$newName」")
                }
            },
        )
    }
    if (nextPlanSheet) {
        NextSchedulePickerSheet(
            plans = lib.plans.filter { it.id != selectedPlan.id },
            currentId = model.nextScheduleId,
            onDismiss = { nextPlanSheet = false },
            onPick = { target ->
                nextPlanSheet = false
                commit(model.copy(wrap = Wrap.NEXT_SCHEDULE, nextScheduleId = target.id), "跑完后自动切换至「${target.name}」")
            },
        )
    }
}

@Composable
private fun PlanActionChip(label: String, danger: Boolean = false, onClick: () -> Unit) {
    val c = Aevum.colors
    Box(
        Modifier
            .clip(RoundedCornerShape(Radius.sm))
            .background(if (danger) c.danger.copy(alpha = 0.10f) else c.sunken)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(label, style = AevumType.caption, color = if (danger) c.danger else c.inkMuted)
    }
}

@Composable
private fun PlanNameSheet(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    var text by remember(initial) { mutableStateOf(initial) }
    AevumSheet(onDismiss = onDismiss, title = title, subtitle = "最多 24 个字，便于在多套排班中区分用途。") {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.md))
                .background(c.sunken)
                .padding(horizontal = Space.md, vertical = Space.md),
        ) {
            if (text.isEmpty()) Text("输入排班名称，如：8小时冲属性", style = AevumType.body, color = c.inkMuted)
            BasicTextField(
                value = text,
                onValueChange = { if (it.length <= 24) text = it },
                singleLine = true,
                textStyle = AevumType.body.copy(color = c.ink),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(Space.lg))
        AevumButton(
            "确定",
            enabled = text.trim().isNotEmpty(),
            onClick = {
                haptics.confirm()
                onConfirm(text.trim())
            },
        )
    }
}

@Composable
private fun NextSchedulePickerSheet(
    plans: List<NamedSchedule>,
    currentId: String,
    onDismiss: () -> Unit,
    onPick: (NamedSchedule) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = "选择下一套排班",
        subtitle = "当前排班跑完一轮后，自动切换到所选排班继续执行。",
    ) {
        Column(Modifier.selectableGroup()) {
            plans.forEach { p ->
                val sel = p.id == currentId
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clip(RoundedCornerShape(Radius.md))
                        .background(if (sel) c.accentSoft else c.surfaceRaised)
                        .selectable(selected = sel, role = Role.RadioButton, onClick = {
                            haptics.confirm()
                            onPick(p)
                        })
                        .padding(horizontal = Space.md, vertical = Space.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name, style = AevumType.bodyStrong, color = if (sel) c.accent else c.ink)
                        Spacer(Modifier.height(2.dp))
                        Text(p.schedule.summary(), style = AevumType.caption, color = c.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (sel) Icon(Glyphs.Check, null, tint = c.accent, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

private fun readRuntimePlanId(raw: String?, today: LocalDate): String {
    if (raw.isNullOrBlank()) return ""
    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
    if (obj.optLong("day", -1L) != today.toEpochDay()) return ""
    val st = obj.optString("sch_state").split(';')
    return st.getOrNull(3).orEmpty().trim()
}

/** 当日排班进度（主存里的当日快照）：游标 + 每步 次数/分钟。 */
private fun readProgress(
    live: LiveState,
    steps: List<Step>,
    nowMs: Long,
): Pair<Int, Map<String, Pair<Int, Int>>> =
    parseScheduleProgress(live.dailyRaw(), steps, LocalDate.now(), nowMs)

/**
 * 解析主存当日 JSON 的排班进度：
 *  1. 严格校验 `day == today.toEpochDay()`，跨零点绝不残留昨天进度；
 *  2. 优先直接从 `ledger` 按 `(step.id, step.kind.ledgerTag, round)` 累加精确秒数后整除 60
 *     （排除进行中/被拒/提前召回，与统计页「今天」完全对齐）；
 *  3. 仅当旧快照缺失 `ledger` 且带 `sch_steps` 时回退读取 `sch_steps`。
 */
internal fun parseScheduleProgress(
    raw: String?,
    steps: List<Step>,
    today: LocalDate = LocalDate.now(),
    nowMs: Long = System.currentTimeMillis(),
): Pair<Int, Map<String, Pair<Int, Int>>> {
    if (raw.isNullOrBlank()) return 0 to emptyMap()
    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return 0 to emptyMap()
    if (obj.optLong("day", -1L) != today.toEpochDay()) return 0 to emptyMap()
    val st = obj.optString("sch_state").split(';')
    val round = st.getOrNull(1)?.toIntOrNull() ?: 0
    val cursor = st.getOrNull(2)?.toIntOrNull() ?: 0

    val ledgerRaw = obj.optString("ledger", "")
    val legacyRaw = obj.optString("sch_steps_legacy", "")
    if (ledgerRaw.isNotBlank() || !obj.has("sch_steps")) {
        val entries = TodayTally.dedupe(
            ledgerRaw.split('\n').filter { it.isNotBlank() }.mapNotNull { TodayTally.parse(it, today) },
        )
        val legacyMap = HashMap<String, Pair<Int, Int>>()
        legacyRaw.split(';').forEach { rec ->
            val f = rec.split(':')
            if (f.size >= 4 && f[0].toIntOrNull() == round) {
                legacyMap[f[1]] = (f[2].toIntOrNull() ?: 0) to (f[3].toIntOrNull() ?: 0)
            }
        }
        val map = HashMap<String, Pair<Int, Int>>()
        for (step in steps) {
            val (c, m) = DailyStore.stepProgressFromEntries(
                entries = entries,
                stepId = step.id,
                round = round,
                expectedTag = step.kind.ledgerTag,
                nowMs = nowMs,
                countInProgress = false,
            )
            val leg = legacyMap[step.id] ?: (0 to 0)
            if (c + leg.first > 0 || m + leg.second > 0) {
                map[step.id] = (c + leg.first) to (m + leg.second)
            }
        }
        return cursor to map
    }

    val map = HashMap<String, Pair<Int, Int>>()
    obj.optString("sch_steps").split(';').forEach {
        val f = it.split(':')
        if (f.size >= 4 && f[0].toIntOrNull() == round) map[f[1]] = (f[2].toIntOrNull() ?: 0) to (f[3].toIntOrNull() ?: 0)
    }
    return cursor to map
}

/** `Wrap.STOP` 下所有剩余启用步是否均已达标：避免全部跑完后仍错误显示「第 N 步进行中 / 进行中」胶囊。 */
internal fun isScheduleFinishedForDay(
    schedule: Schedule,
    cursor: Int,
    progress: Map<String, Pair<Int, Int>>,
): Boolean {
    if (schedule.wrap != Wrap.STOP || schedule.steps.isEmpty()) return false
    if (schedule.steps.none { it.enabled }) return false
    if (cursor >= schedule.steps.size) return true
    for (i in cursor.coerceAtLeast(0) until schedule.steps.size) {
        val st = schedule.steps[i]
        if (!st.enabled) continue
        val (c, m) = progress[st.id] ?: (0 to 0)
        val met = when (st.goal) {
            GoalType.FOREVER -> false
            GoalType.COUNT -> c >= st.n
            GoalType.MINUTES -> m >= st.n
        }
        if (!met) return false
    }
    return true
}

// ── 步骤卡 ───────────────────────────────────────

private fun kindTint(k: StepKind, c: io.github.juwanhwang.autoqqpet.ui.theme.AevumColors) = when (k) {
    StepKind.STUDY, StepKind.STUDY_UNFINISHED -> c.study
    StepKind.WORK -> c.work
    StepKind.ADVENTURE -> c.adventure
}

private fun kindGlyph(k: StepKind): ImageVector = when (k) {
    StepKind.STUDY, StepKind.STUDY_UNFINISHED -> Glyphs.Book
    StepKind.WORK -> Glyphs.Briefcase
    StepKind.ADVENTURE -> Glyphs.Compass
}

private fun stepGroup(s: Step): String = when (s.kind) {
    StepKind.WORK -> s.groupName.ifBlank { if (s.career > 0) "type=${s.career}" else "任意职业" }
    StepKind.STUDY -> {
        val attrText = s.attr.ifBlank { "任意属性" }
        if (s.hasPinnedSchool) "${s.schoolDisplayLabel()} · $attrText" else attrText
    }
    StepKind.STUDY_UNFINISHED -> s.attr.ifBlank { "全部属性" }
    StepKind.ADVENTURE -> "冒险"
}

internal fun stepTitle(s: Step): String {
    if (s.kind == StepKind.STUDY_UNFINISHED) return "补修未结课 · ${stepGroup(s)}"
    val kind = Copy.kindLabel(toKind(s.kind))
    val group = stepGroup(s)
    return if (s.kind == StepKind.ADVENTURE && group == kind) kind else "$kind · $group"
}

private fun stepItem(s: Step): String = when {
    s.kind == StepKind.STUDY_UNFINISHED -> "自动跨学园巡检全部已解锁年级（按差几节结课优先）"
    s.hasPinnedCourse -> {
        val base = s.itemName.ifBlank { s.eventId }
        val durPart = if (s.dur > 0) " · ${Copy.duration(s.dur)}" else ""
        "$base$durPart（已钉课程）"
    }
    s.hasPinnedSchool && s.itemName.isBlank() && s.dur == 0 -> "自动（未结课优先）"
    s.itemName.isNotBlank() && s.dur > 0 -> "${s.itemName} · ${Copy.duration(s.dur)}"
    s.itemName.isNotBlank() -> s.itemName
    s.dur > 0 -> "${Copy.duration(s.dur)}档（自动选最划算的）"
    s.sub > 0 -> "#${s.sub}"
    else -> "自动选最划算的"
}

private fun templatePillText(s: Step): String {
    val kind = if (s.kind == StepKind.STUDY_UNFINISHED) "补修未结课" else Copy.kindLabel(toKind(s.kind))
    val dur = if (s.dur > 0) " ${Copy.duration(s.dur).replace(" ", "")}" else ""
    val goal = when (s.goal) {
        GoalType.FOREVER -> "循环"
        GoalType.COUNT -> "×${s.n}"
        GoalType.MINUTES -> Copy.duration(s.n).replace(" ", "")
    }
    return "$kind$dur $goal"
}

private fun stepGoal(s: Step): String = when (s.goal) {
    GoalType.FOREVER -> "一直循环"
    GoalType.COUNT -> "${s.n} 次"
    GoalType.MINUTES -> Copy.duration(s.n)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StepCard(
    index: Int,
    step: Step,
    isLast: Boolean,
    current: Boolean,
    count: Int,
    minutes: Int,
    lift: Float,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onMenu: () -> Unit,
    onMoveBy: (Int) -> Unit,
    dragHandle: Modifier,
) {
    val c = Aevum.colors
    val tint = kindTint(step.kind, c)
    val border by animateColorAsState(if (current) tint else c.line, snappySpring(), label = "step_border")
    val source = remember { MutableInteractionSource() }
    val elevation by animateDpAtLeast(if (lift > 0.01f) 12.dp else 0.dp, label = "elev")   // shadow 不接受负数
    Row(
        Modifier
            .fillMaxWidth()
            .shadow(elevation, RoundedCornerShape(Radius.lg), clip = false)
            .pressable(source, 0.985f)
            .clip(RoundedCornerShape(Radius.lg))
            .background(c.surface)
            .border(BorderStroke(if (current) 1.5.dp else 1.dp, border), RoundedCornerShape(Radius.lg))
            .combinedClickable(
                interactionSource = source,
                indication = LocalIndication.current,
                onClickLabel = "编辑这一步",
                onLongClickLabel = "更多操作",
                onLongClick = onMenu,
                onClick = onClick,
            )
            .semantics {
                contentDescription = "第 ${index + 1} 步，${stepTitle(step)}，${stepItem(step)}，${stepGoal(step)}"
                if (!step.enabled) stateDescription = "已禁用" else if (current) stateDescription = "进行中"
                customActions = listOf(
                    CustomAccessibilityAction("上移") { onMoveBy(-1); true },
                    CustomAccessibilityAction("下移") { onMoveBy(1); true },
                    CustomAccessibilityAction(if (step.enabled) "禁用这一步" else "启用这一步") { onToggle(!step.enabled); true },
                    CustomAccessibilityAction("更多操作") { onMenu(); true },
                )
            }
            .padding(end = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 拖拽把手：48dp 触控区
        Box(
            dragHandle
                .size(width = 44.dp, height = 72.dp)
                .semantics { contentDescription = "拖动排序" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Glyphs.Grip, null, tint = c.inkFaint, modifier = Modifier.size(20.dp))
        }
        Box(
            Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.14f))
                .graphicsLayer { alpha = if (step.enabled) 1f else 0.45f },
            contentAlignment = Alignment.Center,
        ) {
            Icon(kindGlyph(step.kind), null, tint = tint, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(Space.md))
        Column(Modifier.weight(1f).padding(vertical = Space.md).graphicsLayer { alpha = if (step.enabled) 1f else 0.45f }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${index + 1}  ${stepTitle(step)}",
                    style = AevumType.bodyStrong, color = c.ink, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!step.enabled) {
                    Spacer(Modifier.width(Space.sm))
                    Pill("已禁用", c.inkMuted)
                } else if (current) {
                    Spacer(Modifier.width(Space.sm))
                    Pill("进行中", tint, dot = true)
                }
            }
            Text("${stepItem(step)} · ${stepGoal(step)}", style = AevumType.caption, color = c.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            // 进度
            val target = when (step.goal) {
                GoalType.COUNT -> step.n.toFloat()
                GoalType.MINUTES -> step.n.toFloat()
                GoalType.FOREVER -> 0f
            }
            val done = when (step.goal) {
                GoalType.COUNT -> count.toFloat()
                GoalType.MINUTES -> minutes.toFloat()
                GoalType.FOREVER -> 0f
            }
            if (target > 0f && (done > 0f || current)) {
                Spacer(Modifier.height(Space.sm))
                val f by animateFloatIn((done / target).coerceIn(0f, 1f), label = "step_p")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(50)).background(c.sunken)) {
                        Box(Modifier.fillMaxWidth(f).height(4.dp).clip(RoundedCornerShape(50)).background(tint))
                    }
                    Spacer(Modifier.width(Space.sm))
                    Text(step.progressText(count, minutes), style = AevumType.label, color = c.inkMuted)
                }
            } else if (step.goal == GoalType.FOREVER && isLast && count > 0) {
                Text("今天已 $count 次", style = AevumType.label, color = c.inkMuted)
            }
        }
        Box(
            Modifier
                .size(48.dp)
                .clickable { onToggle(!step.enabled) }
                .semantics { contentDescription = if (step.enabled) "禁用这一步" else "启用这一步" },
            contentAlignment = Alignment.Center,
        ) {
            AevumSwitch(checked = step.enabled)
        }
        IconButtonCircle(Glyphs.More, "更多操作", onMenu, background = Color.Transparent, size = 36.dp)
    }
}

private fun toKind(k: StepKind) = when (k) {
    StepKind.STUDY, StepKind.STUDY_UNFINISHED -> io.github.juwanhwang.autoqqpet.ui.data.TaskKind.STUDY
    StepKind.WORK -> io.github.juwanhwang.autoqqpet.ui.data.TaskKind.WORK
    StepKind.ADVENTURE -> io.github.juwanhwang.autoqqpet.ui.data.TaskKind.ADVENTURE
}

/** 把手上的拖拽手势：按下即开始（不需要长按），把位移交给调用方。 */
@Composable
private fun Modifier.reorderHandle(
    key: String,
    onStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onEnd: () -> Unit,
): Modifier {
    // pointerInput 的协程在 key（step id）不变时不会重启，捕获的回调是首次组合的旧引用。
    // rememberUpdatedState 在每次重组时更新 State.value，协程读 .value 即拿到最新回调。
    val start by rememberUpdatedState(onStart)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    return this.then(
        Modifier.pointerInput(key) {
            detectDragGestures(
                onDragStart = { start() },
                onDragEnd = { end() },
                onDragCancel = { end() },
                onDrag = { change, amount ->
                    change.consume()
                    drag(amount.y)
                },
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TemplateCardList(onTemplate: (Schedule, String) -> Unit, animateStagger: Boolean = true) {
    val c = Aevum.colors
    Schedule.templateSpecs().forEachIndexed { i, spec ->
        val card: @Composable () -> Unit = {
            AevumCard(
                modifier = Modifier.fillMaxWidth().padding(bottom = Space.sm),
                onClick = { onTemplate(spec.schedule, spec.name) },
                onClickLabel = "套用${spec.name}",
            ) {
                Text(spec.name, style = AevumType.bodyStrong, color = c.ink)
                if (spec.desc.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(spec.desc, style = AevumType.caption, color = c.inkMuted)
                }
                Spacer(Modifier.height(Space.xs))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    spec.schedule.steps.forEachIndexed { k, s ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (k > 0) {
                                Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                            }
                            Pill(templatePillText(s), kindTint(s.kind, c))
                        }
                    }
                }
            }
        }
        if (animateStagger) Staggered(i) { card() } else card()
    }
}

@Composable
private fun EmptySchedule(onTemplate: (Schedule, String) -> Unit) {
    val c = Aevum.colors
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(Space.lg))
        PetGlyph(PetMood.AWAKE, body = c.surface, face = c.ink, leaf = c.adventure, modifier = Modifier.size(96.dp))
        Spacer(Modifier.height(Space.md))
        Text("还没有排班", style = AevumType.title, color = c.ink)
        Text("从一个模板开始，再按需要改。", style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(Space.lg))
        TemplateCardList(onTemplate = onTemplate, animateStagger = true)
    }
}

@Composable
private fun TemplateSheet(onDismiss: () -> Unit, onSelect: (Schedule, String) -> Unit) {
    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = "预设模板",
        subtitle = "套用后将替换当前自定义排班；也可直接在主页「怎么干活 → 最优排班」里一键切换。",
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
        ) {
            TemplateCardList(onTemplate = onSelect, animateStagger = false)
        }
    }
}

// ── 步骤菜单 ─────────────────────────────────────

@Composable
private fun StepMenu(step: Step, onDismiss: () -> Unit, onToggle: () -> Unit, onEdit: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit) {
    val c = Aevum.colors
    AevumSheet(onDismiss = onDismiss, title = stepTitle(step), subtitle = "${stepItem(step)} · ${stepGoal(step)}") {
        MenuRow(Glyphs.Edit, "编辑", c.ink, onEdit)
        MenuRow(Glyphs.Power, if (step.enabled) "禁用这一步" else "启用这一步", c.ink, onToggle)
        MenuRow(Glyphs.Duplicate, "复制一份", c.ink, onDuplicate)
        MenuRow(Glyphs.Trash, "删除", c.danger, onDelete)
    }
}

@Composable
private fun MenuRow(glyph: ImageVector, text: String, tint: Color, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(Radius.md))
            .combinedClickableCompat(source, onClick)
            .padding(horizontal = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(glyph, null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(Space.lg))
        Text(text, style = AevumType.bodyStrong, color = tint)
    }
}

@Composable
private fun Modifier.combinedClickableCompat(source: MutableInteractionSource, onClick: () -> Unit): Modifier =
    this.clickable(interactionSource = source, indication = LocalIndication.current, role = Role.Button, onClick = onClick)

// ── 规则 ─────────────────────────────────────────

private fun ruleSentence(r: Rule): String {
    val whenText = when (r.cond) {
        RuleWhen.GOLD_BELOW -> "金币低于 ${r.value} 时"
        RuleWhen.STAMINA_BELOW -> "体力低于 ${r.value} 时"
        RuleWhen.CLEAN_BELOW -> "清洁低于 ${r.value} 时"
        RuleWhen.STUDY_FEE_UNAFFORDABLE -> "学费不够时"
        RuleWhen.STEP_UNAVAILABLE -> "这一步做不了时"
        RuleWhen.PAY_TIRED -> "到达 8h 疲劳线时"
        RuleWhen.HEAVY_TIRED -> "到达 12h 重度疲劳线时"
    }
    return "$whenText，${r.then.cn}"
}

private fun ruleGlyph(r: RuleWhen): ImageVector = when (r) {
    RuleWhen.GOLD_BELOW, RuleWhen.STUDY_FEE_UNAFFORDABLE -> Glyphs.Coin
    RuleWhen.STAMINA_BELOW -> Glyphs.Bolt
    RuleWhen.CLEAN_BELOW -> Glyphs.Drop
    RuleWhen.STEP_UNAVAILABLE -> Glyphs.Warning
    RuleWhen.PAY_TIRED, RuleWhen.HEAVY_TIRED -> Glyphs.Moon
}

@Composable
private fun RuleRow(r: Rule, onDelete: () -> Unit) {
    val c = Aevum.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(start = Space.lg, end = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphBadge(ruleGlyph(r.cond), c.inkMuted, size = 30.dp, background = c.sunken)
        Spacer(Modifier.width(Space.md))
        Text(ruleSentence(r), style = AevumType.body, color = c.ink, modifier = Modifier.weight(1f))
        IconButtonCircle(Glyphs.Trash, "删除规则：${ruleSentence(r)}", onDelete, tint = c.inkMuted, background = Color.Transparent, size = 36.dp)
    }
}

@Composable
private fun RuleWizard(onDismiss: () -> Unit, onSave: (Rule) -> Unit) {
    var page by remember { mutableIntStateOf(0) }
    var draft by remember { mutableStateOf(Rule(id = "r" + System.currentTimeMillis() % 100000, cond = RuleWhen.STEP_UNAVAILABLE)) }
    val numeric = draft.cond == RuleWhen.GOLD_BELOW || draft.cond == RuleWhen.STAMINA_BELOW || draft.cond == RuleWhen.CLEAN_BELOW
    val titles = listOf("什么时候", "低于多少", "怎么办")
    AevumSheet(onDismiss = onDismiss, sheetGesturesEnabled = false) {
        WizardHeader(titles[page], page = if (numeric) page else if (page == 2) 1 else 0, total = if (numeric) 3 else 2, onBack = if (page > 0) {
            { page = if (page == 2 && !numeric) 0 else page - 1 }
        } else null)
        WizardPages(page) { p ->
            when (p) {
                0 -> ChoiceList(
                    RuleWhen.entries.map { ChoiceItem(it.name, it.cn, glyph = ruleGlyph(it)) },
                    selected = null,
                ) { k ->
                    val cond = RuleWhen.valueOf(k)
                    val isNum = cond == RuleWhen.GOLD_BELOW || cond == RuleWhen.STAMINA_BELOW || cond == RuleWhen.CLEAN_BELOW
                    draft = draft.copy(
                        cond = cond,
                        value = when (cond) { RuleWhen.GOLD_BELOW -> 500; RuleWhen.STAMINA_BELOW, RuleWhen.CLEAN_BELOW -> 30; else -> 0 },
                    )
                    page = if (isNum) 1 else 2
                }
                1 -> {
                    val gold = draft.cond == RuleWhen.GOLD_BELOW
                    var value by remember { mutableIntStateOf(draft.value) }
                    Column {
                        NumberStepper(
                            value, if (gold) 0..100000 else 1..100, if (gold) "金币" else "点",
                            onChange = { value = it },
                            presets = if (gold) listOf(100, 500, 1000, 5000) else listOf(10, 20, 30, 50),
                            step = if (gold) 100 else 5,
                        )
                        Spacer(Modifier.height(Space.xl))
                        AevumButton("继续", onClick = { draft = draft.copy(value = value); page = 2 })
                    }
                }
                else -> ChoiceList(
                    RuleThen.entries.map { ChoiceItem(it.name, it.cn) },
                    selected = draft.then.name,
                ) { k -> onSave(draft.copy(then = RuleThen.valueOf(k))) }
            }
        }
    }
}

// ── 步骤向导 ─────────────────────────────────────

private enum class WizPage { KIND, SCHOOL, GROUP, ITEM, GOAL, NUMBER }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepWizard(
    live: LiveState,
    initial: Step,
    takenIds: Set<String>,
    isNew: Boolean,
    isLast: Boolean,
    onDismiss: () -> Unit,
    onSave: (Step) -> Unit,
) {
    val c = Aevum.colors
    val backend = live.backend
    val prefs = backend.prefs
    var page by remember { mutableStateOf(WizPage.KIND) }
    var draft by remember { mutableStateOf(initial) }
    val history = remember { mutableListOf<WizPage>() }
    fun go(p: WizPage) { history += page; page = p }
    var works by remember { mutableStateOf(JobCatalog.decode(prefs.getString(JobCatalog.KEY_CATALOG, "").orEmpty())) }
    var courses by remember { mutableStateOf(JobCatalog.decodeCourses(prefs.getString(JobCatalog.KEY_COURSES, "").orEmpty())) }
    var advs by remember { mutableStateOf(JobCatalog.decodeAdventures(prefs.getString(JobCatalog.KEY_ADVENTURES, "").orEmpty())) }

    val topDetectedStage = remember(courses) {
        courses.firstOrNull { it.isV2701 && it.stage > 0L }?.stage?.toInt() ?: 1
    }
    var browsingStage by remember {
        mutableIntStateOf(initial.schoolStage.takeIf { it > 0 } ?: topDetectedStage)
    }
    var pinnedGradeCatalog by remember {
        mutableStateOf(
            if (initial.schoolStage > 0) backend.cachedStudyGradeCatalog(initial.schoolStage, initial.schoolGrade) else null,
        )
    }
    var stageGradesCache by remember {
        mutableStateOf(
            if (browsingStage > 0) backend.cachedStudyStageGrades(browsingStage) else emptyList(),
        )
    }
    var pinnedRefreshing by remember { mutableStateOf(false) }
    var pinnedStatusMsg by remember { mutableStateOf("") }
    var showCompletedCourses by remember { mutableStateOf(false) }

    fun fetchPinnedGrade(stage: Int, grade: Int, updateStatus: Boolean = true) {
        if (stage <= 0) return
        pinnedRefreshing = true
        if (updateStatus) pinnedStatusMsg = "正在向 QQ 读取 ${JobCatalog.V2701Schools.formatStageGrade(stage, grade)} 课程…"
        backend.fetchStudyGradeCatalog(stage, grade) { cat, msg ->
            pinnedRefreshing = false
            if (cat != null) {
                if (draft.schoolStage == stage && (draft.schoolGrade == grade || grade == 0 || cat.grade == draft.schoolGrade)) {
                    pinnedGradeCatalog = cat
                }
                if (browsingStage == cat.stage && cat.grades.isNotEmpty()) {
                    stageGradesCache = cat.grades
                }
            }
            if (updateStatus) pinnedStatusMsg = msg
        }
    }

    // 切换浏览学院时自动带出缓存的年级列表；若尚未缓存则在后台静默探测一次该学园年级解锁情况
    LaunchedEffect(page, browsingStage) {
        if (page == WizPage.SCHOOL && draft.kind == StepKind.STUDY && browsingStage > 0) {
            val cachedGrades = backend.cachedStudyStageGrades(browsingStage)
            stageGradesCache = cachedGrades
            if (cachedGrades.isEmpty() && !pinnedRefreshing) {
                fetchPinnedGrade(browsingStage, 0, updateStatus = false)
            }
        }
    }

    // 进入钉课程页（ITEM）且指定了学院/年级时：若尚未拉取该年级课程，自动向 QQ 请求一次
    LaunchedEffect(page, draft.schoolStage, draft.schoolGrade) {
        if (page == WizPage.ITEM && draft.kind == StepKind.STUDY && draft.schoolStage > 0) {
            showCompletedCourses = false
            val cached = backend.cachedStudyGradeCatalog(draft.schoolStage, draft.schoolGrade)
            pinnedGradeCatalog = cached
            if (cached == null && !pinnedRefreshing) {
                fetchPinnedGrade(draft.schoolStage, draft.schoolGrade, updateStatus = true)
            }
        }
    }

    // 目录原地刷新：点刷新后盯住目录存档时间戳，回传一落盘就重读三份目录，名单当场更新不用重开这一步
    var refreshing by remember { mutableStateOf(false) }
    var refreshStamp by remember { mutableLongStateOf(0L) }
    var refreshCourseStamp by remember { mutableLongStateOf(0L) }
    fun refreshCatalog() {
        if (refreshing) return
        refreshStamp = prefs.getLong(JobCatalog.KEY_CATALOG_AT, 0L)
        refreshCourseStamp = prefs.getLong(JobCatalog.KEY_COURSES_AT, 0L)
        backend.requestCatalog()
        refreshing = true
    }
    LaunchedEffect(refreshing) {
        if (!refreshing) return@LaunchedEffect
        repeat(30) {
            delay(700)
            if (prefs.getLong(JobCatalog.KEY_CATALOG_AT, 0L) != refreshStamp ||
                prefs.getLong(JobCatalog.KEY_COURSES_AT, 0L) != refreshCourseStamp
            ) {
                works = JobCatalog.decode(prefs.getString(JobCatalog.KEY_CATALOG, "").orEmpty())
                courses = JobCatalog.decodeCourses(prefs.getString(JobCatalog.KEY_COURSES, "").orEmpty())
                advs = JobCatalog.decodeAdventures(prefs.getString(JobCatalog.KEY_ADVENTURES, "").orEmpty())
                refreshing = false
                return@LaunchedEffect
            }
        }
        refreshing = false
    }

    val pages = buildList {
        add(WizPage.KIND)
        if (draft.kind == StepKind.STUDY) add(WizPage.SCHOOL)
        if (draft.kind != StepKind.ADVENTURE) add(WizPage.GROUP)
        if (draft.kind != StepKind.STUDY_UNFINISHED) add(WizPage.ITEM)
        add(WizPage.GOAL)
        if (draft.goal != GoalType.FOREVER) add(WizPage.NUMBER)
    }
    val title = when (page) {
        WizPage.KIND -> if (isNew) "新的一步：做什么" else "这一步做什么"
        WizPage.SCHOOL -> "选学院与年级"
        WizPage.GROUP -> when (draft.kind) {
            StepKind.STUDY -> "加哪个属性"
            StepKind.STUDY_UNFINISHED -> "补修哪个属性"
            else -> "去哪打工"
        }
        WizPage.ITEM -> "做哪一条"
        WizPage.GOAL -> "做到什么程度"
        WizPage.NUMBER -> if (draft.goal == GoalType.COUNT) "做几次" else "做多久"
    }
    AevumSheet(onDismiss = onDismiss, sheetGesturesEnabled = false) {
        WizardHeader(title, page = pages.indexOf(page).coerceAtLeast(0), total = pages.size, onBack = if (history.isNotEmpty()) {
            { page = history.removeAt(history.lastIndex) }
        } else null)
        WizardPages(page.ordinal) { k ->
            when (WizPage.entries[k]) {
                WizPage.KIND -> ChoiceList(
                    StepKind.entries.map {
                        val sub = if (it == StepKind.STUDY_UNFINISHED) {
                            "自动跨学园巡检全部已解锁年级的未结课课程，收割结课奖励"
                        } else null
                        ChoiceItem(it.name, it.cn, sub, glyph = kindGlyph(it), tint = kindTint(it, c))
                    },
                    selected = draft.kind.name,
                ) { k ->
                    val kind = StepKind.valueOf(k)
                    // 换种类时丢掉旧种类里的组与条目，并重新生成唯一 stepId（防旧种类台账时长串入）；切回原种类时恢复原 id；禁用状态留着
                    if (kind != draft.kind) {
                        val nextId = if (kind == initial.kind) initial.id else Schedule.freshStepId(takenIds + initial.id + draft.id)
                        draft = Step(id = nextId, kind = kind, goal = draft.goal, n = draft.n, enabled = draft.enabled)
                    }
                    go(
                        when (kind) {
                            StepKind.STUDY -> WizPage.SCHOOL
                            StepKind.STUDY_UNFINISHED, StepKind.WORK -> WizPage.GROUP
                            StepKind.ADVENTURE -> WizPage.ITEM
                        },
                    )
                }
                WizPage.SCHOOL -> {
                    val topGradeLabel = courses.firstOrNull { it.gradeName.isNotBlank() }?.gradeName.orEmpty()
                    val autoDetail = if (topGradeLabel.isNotEmpty()) {
                        "当前：$topGradeLabel · 升学或升年级后自动跟进"
                    } else {
                        "自动跟随宠物当前最高学园，升学后无缝跟进"
                    }
                    val haptics = rememberHaptics()
                    Column {
                        ChoiceList(
                            items = listOf(ChoiceItem("auto", "自动（当前最高学园）", autoDetail)),
                            selected = if (draft.schoolStage <= 0) "auto" else null,
                        ) {
                            draft = if (draft.schoolStage > 0 || draft.schoolGrade > 0) {
                                draft.copy(
                                    schoolStage = 0,
                                    schoolGrade = 0,
                                    schoolLabel = "",
                                    eventId = "",
                                    sub = 0L,
                                    itemName = "",
                                    dur = 0,
                                )
                            } else draft
                            go(WizPage.GROUP)
                        }
                        Spacer(Modifier.height(Space.md))
                        Text(
                            "或指定学院与年级（可进一步钉住该学院未结课课程）",
                            style = AevumType.caption,
                            color = c.inkMuted,
                        )
                        Spacer(Modifier.height(Space.sm))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            JobCatalog.V2701Schools.ALL.forEach { spec ->
                                val active = browsingStage == spec.stage
                                val bg = if (active) c.accentSoft else c.sunken
                                val fg = if (active) c.accent else c.ink
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(Radius.md))
                                        .background(bg)
                                        .border(
                                            BorderStroke(1.dp, if (active) c.accent else c.line),
                                            RoundedCornerShape(Radius.md),
                                        )
                                        .clickable(role = Role.Button) {
                                            haptics.tick()
                                            browsingStage = spec.stage
                                        }
                                        .padding(horizontal = Space.md, vertical = Space.sm),
                                ) {
                                    Text(spec.name, style = AevumType.label, color = fg)
                                }
                            }
                        }
                        Spacer(Modifier.height(Space.md))
                        val schoolSpec = JobCatalog.V2701Schools.ALL.firstOrNull { it.stage == browsingStage }
                            ?: JobCatalog.V2701Schools.ALL.first()
                        val gradeChoices: List<JobCatalog.GradeSummary> = if (stageGradesCache.isNotEmpty()) {
                            stageGradesCache
                        } else {
                            (1..schoolSpec.maxGrade).map { g ->
                                JobCatalog.GradeSummary(
                                    grade = g,
                                    name = JobCatalog.V2701Schools.defaultGradeName(schoolSpec.stage, g),
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            gradeChoices.forEach { g ->
                                val selected = draft.schoolStage == schoolSpec.stage && draft.schoolGrade == g.grade
                                val bg = if (selected) c.accentSoft else c.sunken
                                val fg = when {
                                    selected -> c.accent
                                    g.locked -> c.inkMuted
                                    else -> c.ink
                                }
                                val displayLabel = buildString {
                                    append(g.name.ifBlank { "${g.grade}年级" })
                                    if (g.locked) append("·锁")
                                }
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(Radius.md))
                                        .background(bg)
                                        .border(
                                            BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) c.accent else c.line),
                                            RoundedCornerShape(Radius.md),
                                        )
                                        .clickable(role = Role.Button) {
                                            haptics.tick()
                                            val label = JobCatalog.V2701Schools.formatStageGrade(schoolSpec.stage, g.grade, g.name)
                                            val changed = draft.schoolStage != schoolSpec.stage || draft.schoolGrade != g.grade
                                            draft = if (changed) {
                                                draft.copy(
                                                    schoolStage = schoolSpec.stage,
                                                    schoolGrade = g.grade,
                                                    schoolLabel = label,
                                                    eventId = "",
                                                    sub = 0L,
                                                    itemName = "",
                                                    dur = 0,
                                                )
                                            } else {
                                                draft.copy(schoolLabel = label)
                                            }
                                            pinnedGradeCatalog = backend.cachedStudyGradeCatalog(schoolSpec.stage, g.grade)
                                            if (pinnedGradeCatalog == null) {
                                                fetchPinnedGrade(schoolSpec.stage, g.grade, updateStatus = false)
                                            }
                                            go(WizPage.GROUP)
                                        }
                                        .padding(horizontal = Space.md, vertical = Space.sm),
                                ) {
                                    Text(displayLabel, style = AevumType.label, color = fg)
                                }
                            }
                        }
                    }
                }
                WizPage.GROUP -> if (draft.kind == StepKind.STUDY_UNFINISHED) {
                    val attrs = listOf("", "力量", "智力", "魅力")
                    Column {
                        Text(
                            "会从最高已解锁学园向低学园逐级扫描，优先挑差 1 节结课的短课；全部补完后自动跳过或走规则。",
                            style = AevumType.caption,
                            color = c.inkMuted,
                        )
                        Spacer(Modifier.height(Space.sm))
                        ChoiceList(
                            attrs.map {
                                val label = if (it.isEmpty()) "全部属性（自动）" else it
                                val detail = if (it.isEmpty()) "不限属性，自动清完所有已解锁年级的未结课课程" else "仅补修含「$it」奖励的未结课课程"
                                ChoiceItem(it.ifEmpty { "*" }, label, detail)
                            },
                            selected = draft.attr.ifEmpty { "*" },
                        ) { k ->
                            val nextAttr = if (k == "*") "" else k
                            draft = draft.copy(
                                attr = nextAttr,
                                schoolStage = 0,
                                schoolGrade = 0,
                                schoolLabel = "",
                                eventId = "",
                                sub = 0L,
                                itemName = "",
                                dur = 0,
                            )
                            go(WizPage.GOAL)
                        }
                    }
                } else if (draft.kind == StepKind.STUDY) {
                    val hasRandom = courses.any { !it.isV2701 && it.attrLabel == "随机" } || draft.attr == "随机"
                    val attrs = buildList {
                        add(""); add("力量"); add("智力"); add("魅力"); add("均衡")
                        if (hasRandom) add("随机")
                    }
                    Column {
                        if (draft.schoolStage > 0) {
                            Text(
                                "已选学园：${draft.schoolDisplayLabel()}（下一步将列出该学园对应属性的未结课课程）",
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                            Spacer(Modifier.height(Space.sm))
                        }
                        ChoiceList(
                            attrs.map {
                                val detail = when (it) {
                                    "均衡" -> "力量 / 智力 / 魅力 轮流推进"
                                    "" -> "不限定属性，列出全部属性课程"
                                    else -> null
                                }
                                ChoiceItem(it.ifEmpty { "*" }, it.ifEmpty { "任意属性" }, detail)
                            },
                            selected = draft.attr.ifEmpty { "*" },
                        ) { k ->
                            val nextAttr = if (k == "*") "" else k
                            draft = if (nextAttr != draft.attr) {
                                draft.copy(attr = nextAttr, eventId = "", sub = 0L, itemName = "", dur = 0)
                            } else {
                                draft.copy(attr = nextAttr)
                            }
                            go(WizPage.ITEM)
                        }
                    }
                } else {
                    val careers = listOf(0L to "任意职业") + JobCatalog.careers(works)
                    if (careers.size == 1) {
                        MissingCatalog(onRefresh = { refreshCatalog() }, refreshing = refreshing)
                    } else {
                        Column {
                            ChoiceList(careers.map { ChoiceItem(it.first.toString(), it.second) }, selected = draft.career.toString()) { k ->
                                val type = k.toLongOrNull() ?: 0L
                                val nextGroup = if (type <= 0L) "" else careers.firstOrNull { it.first == type }?.second.orEmpty()
                                draft = if (type != draft.career) {
                                    draft.copy(career = type, groupName = nextGroup, sub = 0L, itemName = "", dur = 0)
                                } else {
                                    draft.copy(career = type, groupName = nextGroup)
                                }
                                go(WizPage.ITEM)
                            }
                            Spacer(Modifier.height(Space.lg))
                            AevumButton(if (refreshing) "正在刷新…" else "刷新打工目录", onClick = { refreshCatalog() }, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh, enabled = !refreshing)
                        }
                    }
                }
                WizPage.ITEM -> if (draft.kind == StepKind.STUDY) {
                    val isPinnedSchool = draft.schoolStage > 0
                    val schoolLabel = if (isPinnedSchool) {
                        draft.schoolDisplayLabel()
                    } else {
                        courses.firstOrNull { it.gradeName.isNotBlank() }?.gradeName.orEmpty()
                    }
                    val sourceCourses = if (isPinnedSchool) {
                        pinnedGradeCatalog?.courses.orEmpty()
                    } else {
                        courses
                    }
                    val filterSingleAttr = draft.attr in setOf("力量", "智力", "魅力", "随机")
                    val attrFiltered = if (filterSingleAttr) {
                        sourceCourses.filter { it.attrLabel == draft.attr }
                    } else {
                        sourceCourses
                    }
                    val unfinished = attrFiltered.filter { it.isUnfinishedCourse }
                    val completed = attrFiltered.filter { !it.isUnfinishedCourse }
                    val showingCompleted = showCompletedCourses ||
                        (unfinished.isEmpty() && completed.isNotEmpty()) ||
                        (draft.eventId.isNotBlank() && completed.any { it.eventId == draft.eventId })
                    val displayed = if (showingCompleted) unfinished + completed else unfinished

                    fun courseChoice(ct: JobCatalog.CourseTier): ChoiceItem {
                        val gainPart = if (ct.attrGain > 0) "+${ct.attrGain}${ct.attrLabel}" else ct.attrLabel
                        val creditPart = if (ct.studyCredit > 0) " · +${ct.studyCredit}学分" else ""
                        val statusPart = when {
                            !ct.canDo -> {
                                val prereq = if (ct.prereqName.isNotBlank()) "（前置：${ct.prereqName}）" else ""
                                " · 当前不可做/未解锁$prereq"
                            }
                            ct.effectiveCompleted -> " · 已结课"
                            ct.totalLessons > 0 -> " · 未结课 ${ct.completedLessons}/${ct.totalLessons}"
                            else -> ""
                        }
                        val key = if (ct.eventId.isNotBlank()) "ev|${ct.eventId}" else "sub|${ct.subEventType}|${ct.name}"
                        return ChoiceItem(
                            key = key,
                            label = ct.name,
                            detail = "${ct.duration} · $gainPart$creditPart · 学费 ${ct.fee}$statusPart",
                        )
                    }

                    val pinnedDurOption = if (!isPinnedSchool && draft.dur > 0 && draft.sub == 0L && draft.itemName.isEmpty() && draft.eventId.isEmpty()) {
                        listOf(ChoiceItem("dur|${draft.dur}", "保持 ${Copy.duration(draft.dur)}档", "只钉住时长偏好，在同组内自动选最划算的一条"))
                    } else emptyList()

                    val autoDetail = if (isPinnedSchool) {
                        "在${schoolLabel}只选所选属性下当前最划算的未结课课程（点名属性就等该属性，不跨属性）"
                    } else {
                        "每轮在这一组里选当时最划算的一条"
                    }

                    val options = pinnedDurOption +
                        listOf(ChoiceItem("auto", "自动", autoDetail)) +
                        displayed.map(::courseChoice)

                    val sel = when {
                        draft.eventId.isNotBlank() -> "ev|${draft.eventId}"
                        pinnedDurOption.isNotEmpty() -> "dur|${draft.dur}"
                        draft.sub == 0L && draft.itemName.isEmpty() -> "auto"
                        else -> "sub|${draft.sub}|${draft.itemName}"
                    }

                    Column {
                        val headerHint = if (isPinnedSchool) {
                            "已指定 $schoolLabel：可点具体课程钉住（职业解锁/拿结课奖励用），也可选「自动」；点名属性时只在该属性未结课课程里择优/等待，不跨属性。"
                        } else if (schoolLabel.isNotEmpty()) {
                            "当前学园：$schoolLabel · 可点具体未结课课程钉住，也可选「自动」；升年级后自动按同属性衔接。"
                        } else {
                            "可点具体课程钉住，也可选「自动」；点下方刷新可从 QQ 拉取最新课程目录。"
                        }
                        Text(headerHint, style = AevumType.caption, color = c.inkMuted)
                        if (isPinnedSchool && pinnedStatusMsg.isNotBlank()) {
                            Spacer(Modifier.height(Space.xs))
                            Text(pinnedStatusMsg, style = AevumType.micro, color = if (pinnedRefreshing) c.accent else c.inkMuted)
                        }
                        if (sourceCourses.isEmpty()) {
                            Spacer(Modifier.height(Space.xs))
                            Text(
                                if (pinnedRefreshing || refreshing) "正在从 QQ 读取该学院课程，请稍候…" else "暂未读到该学院课程，可以先选「自动」，或点击下方按钮向 QQ 刷新。",
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                        } else if (unfinished.isEmpty() && completed.isNotEmpty()) {
                            Spacer(Modifier.height(Space.xs))
                            Text(
                                "该学院当前属性下的课程已全部结课，以下列出已结课课程供参考或进阶重修。",
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                        }
                        Spacer(Modifier.height(Space.sm))
                        ChoiceList(options, selected = sel) { chosenKey ->
                            when {
                                chosenKey == "auto" -> {
                                    draft = draft.copy(sub = 0L, itemName = "", dur = 0, eventId = "")
                                }
                                chosenKey.startsWith("dur|") -> {
                                    val keepDur = chosenKey.substringAfter('|').toIntOrNull() ?: draft.dur
                                    draft = draft.copy(sub = 0L, itemName = "", dur = keepDur, eventId = "")
                                }
                                chosenKey.startsWith("ev|") -> {
                                    val evId = chosenKey.removePrefix("ev|")
                                    val picked = sourceCourses.firstOrNull { it.eventId == evId }
                                    if (picked != null) {
                                        val nextStage = if (draft.schoolStage > 0) draft.schoolStage else picked.stage.toInt().coerceAtLeast(0)
                                        val nextGrade = if (draft.schoolStage > 0) draft.schoolGrade else picked.grade.coerceAtLeast(0)
                                        val nextLabel = if (draft.schoolStage > 0) {
                                            draft.schoolDisplayLabel()
                                        } else {
                                            picked.gradeName.ifBlank { JobCatalog.V2701Schools.formatStageGrade(nextStage, nextGrade) }
                                        }
                                        draft = draft.copy(
                                            schoolStage = nextStage,
                                            schoolGrade = nextGrade,
                                            schoolLabel = nextLabel,
                                            eventId = picked.eventId,
                                            sub = 0L,
                                            itemName = picked.name,
                                            dur = picked.minutes,
                                        )
                                    }
                                }
                                chosenKey.startsWith("sub|") -> {
                                    val rest = chosenKey.removePrefix("sub|")
                                    val sub = rest.substringBefore('|').toLongOrNull() ?: 0L
                                    val itemName = rest.substringAfter('|', "")
                                    val picked = sourceCourses.firstOrNull { it.subEventType == sub && it.name == itemName }
                                        ?: sourceCourses.firstOrNull { itemName.isNotEmpty() && it.name == itemName }
                                    draft = draft.copy(
                                        sub = sub,
                                        itemName = itemName,
                                        dur = picked?.minutes ?: 0,
                                        eventId = picked?.eventId.orEmpty(),
                                    )
                                }
                            }
                            go(WizPage.GOAL)
                        }
                        if (unfinished.isNotEmpty() && completed.isNotEmpty()) {
                            Spacer(Modifier.height(Space.sm))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Radius.md))
                                    .clickable { showCompletedCourses = !showCompletedCourses }
                                    .padding(vertical = Space.xs, horizontal = Space.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (showCompletedCourses) "收起已结课课程（${completed.size} 门）" else "展开已结课课程（${completed.size} 门）",
                                    style = AevumType.label,
                                    color = c.accent,
                                )
                            }
                        }
                        Spacer(Modifier.height(Space.lg))
                        if (isPinnedSchool) {
                            AevumButton(
                                if (pinnedRefreshing) "正在刷新…" else "刷新该学院课程",
                                onClick = { fetchPinnedGrade(draft.schoolStage, draft.schoolGrade, updateStatus = true) },
                                tone = ButtonTone.SECONDARY,
                                glyph = Glyphs.Refresh,
                                enabled = !pinnedRefreshing,
                            )
                        } else {
                            AevumButton(
                                if (refreshing) "正在刷新…" else "刷新课程目录",
                                onClick = { refreshCatalog() },
                                tone = ButtonTone.SECONDARY,
                                glyph = Glyphs.Refresh,
                                enabled = !refreshing,
                            )
                        }
                    }
                } else {
                    val isV2701Work = draft.kind == StepKind.WORK && works.any { it.isV2701 }
                    // (key, 名字, 说明)。冒险与 v2701 条目的 subEventType 在保存时置 0，按名字/时长匹配
                    val items: List<Triple<String, String, String>> = when (draft.kind) {
                        StepKind.WORK -> works.filter { draft.career <= 0L || it.careerType == draft.career }.map {
                            if (it.isV2701) {
                                val qTag = if (it.qualityLabel.isNotEmpty()) "${it.qualityLabel} · " else ""
                                val goldPart = if (it.goldBase > 0) " · +${it.goldBase}金" else ""
                                val careerPart = if (draft.career <= 0L) "${it.careerName} · " else ""
                                Triple(
                                    "0|" + it.jobName,
                                    "$qTag${it.jobName}",
                                    "$careerPart${it.duration}$goldPart · +${it.points}工分" + if (it.canDo) "" else " · 当前不可做",
                                )
                            } else {
                                Triple(
                                    it.subEventType.toString() + "|" + it.jobName,
                                    it.jobName,
                                    "${it.duration} · +${it.points} 点 · 约 ${it.pphText} 点/小时" + if (it.canDo) "" else " · 当前不可做",
                                )
                            }
                        }
                        else -> advs.map {
                            Triple("0|" + it.name, it.name, it.duration.ifBlank { "${it.minutes} 分钟" } + if (it.canDo) "" else " · 当前不可做")
                        }
                    }
                    val pinnedDurOption = if (draft.kind != StepKind.ADVENTURE && draft.dur > 0 && draft.sub == 0L && draft.itemName.isEmpty()) {
                        listOf(ChoiceItem("dur|${draft.dur}", "保持 ${Copy.duration(draft.dur)}档", "只钉住时长偏好，在同组内自动选最划算的一条"))
                    } else emptyList()
                    val autoDesc = if (isV2701Work) {
                        "推荐：每轮按委托策略在当前 4 张动态委托中自动择优/刷新"
                    } else {
                        "每轮在这一组里选当时最划算的一条"
                    }
                    val options = pinnedDurOption +
                        listOf(ChoiceItem("0|", if (isV2701Work) "自动（推荐）" else "自动", autoDesc)) +
                        items.map { ChoiceItem(it.first, it.second, it.third) }
                    val sel = when {
                        draft.kind == StepKind.ADVENTURE -> "0|" + draft.itemName
                        pinnedDurOption.isNotEmpty() -> "dur|${draft.dur}"
                        draft.sub == 0L && draft.itemName.isEmpty() -> "0|"
                        isV2701Work -> "0|" + draft.itemName
                        else -> draft.sub.toString() + "|" + draft.itemName
                    }
                    Column {
                        if (items.isEmpty()) {
                            Text("这一组还没读到可选项，可以先用“自动”，或点下方刷新目录。", style = AevumType.caption, color = c.inkMuted)
                            Spacer(Modifier.height(Space.sm))
                        }
                        if (draft.kind != StepKind.ADVENTURE) {
                            val hint = if (isV2701Work) {
                                "新版打工为动态品质委托（每次 4 张随机刷新）：建议选「自动」，若点选具体委托则作为时长偏好，无该时长时自动择优。"
                            } else {
                                "钉住的是这一条的时长，目录里的条目以后换了名字也能接着做。"
                            }
                            Text(hint, style = AevumType.caption, color = c.inkMuted)
                            Spacer(Modifier.height(Space.sm))
                        }
                        ChoiceList(options, selected = sel) { k ->
                            if (k.startsWith("dur|")) {
                                val keepDur = k.substringAfter('|').toIntOrNull() ?: draft.dur
                                draft = draft.copy(sub = 0L, itemName = "", dur = keepDur)
                                go(WizPage.GOAL)
                                return@ChoiceList
                            }
                            val sub = k.substringBefore('|').toLongOrNull() ?: 0L
                            val itemName = k.substringAfter('|', "")
                            val isAuto = sub == 0L && itemName.isEmpty()
                            val minutes = when (draft.kind) {
                                StepKind.WORK -> works.firstOrNull {
                                    (draft.career <= 0L || it.careerType == draft.career) &&
                                        ((sub > 0L && it.subEventType == sub && it.jobName == itemName) ||
                                            (itemName.isNotEmpty() && it.jobName == itemName))
                                }?.minutes ?: 0
                                else -> 0
                            }
                            draft = draft.copy(sub = sub, itemName = itemName, dur = if (isAuto) 0 else minutes)
                            go(WizPage.GOAL)
                        }
                        if (draft.kind == StepKind.WORK) {
                            Spacer(Modifier.height(Space.lg))
                            AevumButton(
                                if (refreshing) "正在刷新…" else "刷新打工委托",
                                onClick = { refreshCatalog() },
                                tone = ButtonTone.SECONDARY,
                                glyph = Glyphs.Refresh,
                                enabled = !refreshing,
                            )
                        }
                    }
                }
                WizPage.GOAL -> {
                    val goals = buildList {
                        add(ChoiceItem(GoalType.COUNT.name, "做够次数", "例如 6 次后进下一步"))
                        add(ChoiceItem(GoalType.MINUTES.name, "做够时长", "按任务时长累计，单位分钟"))
                        if (isLast) add(
                            ChoiceItem(
                                GoalType.FOREVER.name,
                                "一直循环",
                                if (draft.kind == StepKind.STUDY_UNFINISHED) "全部未结课补完后自动结束或按规则处理" else "只有最后一步可以",
                            ),
                        )
                    }
                    ChoiceList(goals, selected = draft.goal.name) { k ->
                        val g = GoalType.valueOf(k)
                        if (g == GoalType.FOREVER) {
                            onSave(draft.copy(goal = GoalType.FOREVER, n = 0))
                        } else {
                            val range = if (g == GoalType.COUNT) COUNT_RANGE else MINUTES_RANGE
                            val n = if (g == draft.goal) draft.n.coerceIn(range) else if (g == GoalType.COUNT) 3 else 60
                            draft = draft.copy(goal = g, n = n)
                            go(WizPage.NUMBER)
                        }
                    }
                }
                WizPage.NUMBER -> {
                    val count = draft.goal == GoalType.COUNT
                    var n by remember(draft.goal) { mutableIntStateOf(draft.n) }
                    Column {
                        NumberStepper(
                            n, if (count) COUNT_RANGE else MINUTES_RANGE, if (count) "次" else "分钟",
                            onChange = { n = it },
                            presets = if (count) listOf(1, 3, 6, 10) else listOf(60, 240, 480, 720),
                            step = if (count) 1 else 5,
                        )
                        Spacer(Modifier.height(Space.xl))
                        AevumButton(if (isNew) "添加这一步" else "保存", onClick = { onSave(draft.copy(n = n)) })
                    }
                }
            }
        }
    }
}

@Composable
private fun MissingCatalog(onRefresh: () -> Unit, refreshing: Boolean) {
    val c = Aevum.colors
    Column {
        Text("还没有打工目录", style = AevumType.bodyStrong, color = c.ink)
        Spacer(Modifier.height(Space.xs))
        Text("QQ 在运行时，点下面刷新，名单马上就会出现。", style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(Space.lg))
        AevumButton(if (refreshing) "正在刷新…" else "刷新打工目录", onClick = onRefresh, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh, enabled = !refreshing)
    }
}

// ── 向导通用件 ───────────────────────────────────

@Composable
private fun WizardHeader(title: String, page: Int, total: Int, onBack: (() -> Unit)?) {
    val c = Aevum.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AnimatedVisibility(visible = onBack != null) {
            IconButtonCircle(Glyphs.Back, "上一步", { onBack?.invoke() }, background = c.sunken, size = 36.dp)
        }
        Column(Modifier.weight(1f).padding(horizontal = Space.xs)) {
            Text(title, style = AevumType.headline, color = c.ink)
        }
        // 步骤点
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            repeat(total) { i ->
                val w by animateDpAtLeast(if (i == page) 18.dp else 6.dp, label = "dot", min = 1.dp)
                val col by animateColorAsState(if (i <= page) c.accent else c.lineStrong, snappySpring(), label = "dot_c")
                Box(Modifier.height(6.dp).width(w).clip(RoundedCornerShape(50)).background(col))
            }
        }
    }
    Spacer(Modifier.height(Space.lg))
}

@Composable
private fun WizardPages(key: Int, content: @Composable (Int) -> Unit) {
    val reduced = reducedMotion
    AnimatedContent(
        targetState = key,
        transitionSpec = {
            if (reduced) fadeIn(tween(0)) togetherWith fadeOut(tween(0))
            else {
                val dir = if (targetState >= initialState) 1 else -1
                (slideInHorizontally(tween(Motion.MEDIUM, easing = Motion.Emphasized)) { it / 4 * dir } + fadeIn(tween(Motion.SHORT))) togetherWith
                    (slideOutHorizontally(tween(Motion.SHORT, easing = Motion.Emphasized)) { -it / 6 * dir } + fadeOut(tween(Motion.MICRO)))
            }
        },
        label = "wizard",
    ) { k ->
        Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) { content(k) }
    }
}

private data class ChoiceItem(val key: String, val label: String, val detail: String? = null, val glyph: ImageVector? = null, val tint: Color? = null)

@Composable
private fun ChoiceList(items: List<ChoiceItem>, selected: String?, onPick: (String) -> Unit) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    Column(Modifier.selectableGroup()) {
        items.forEach { it0 ->
            val on = it0.key == selected
            val bg by animateColorAsState(if (on) c.accentSoft else c.sunken, snappySpring(), label = "choice")
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .clip(RoundedCornerShape(Radius.md))
                    .background(bg)
                    .selectable(selected = on, role = Role.RadioButton, onClick = { haptics.segment(); onPick(it0.key) })
                    .heightIn(min = 56.dp)
                    .padding(horizontal = Space.lg, vertical = Space.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (it0.glyph != null) {
                    Icon(it0.glyph, null, tint = it0.tint ?: c.ink, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(Space.md))
                }
                Column(Modifier.weight(1f)) {
                    Text(it0.label, style = AevumType.bodyStrong, color = c.ink)
                    if (it0.detail != null) Text(it0.detail, style = AevumType.caption, color = c.inkMuted)
                }
                Icon(Glyphs.ChevronRight, null, tint = if (on) c.accent else c.inkFaint, modifier = Modifier.size(18.dp))
            }
        }
    }
}

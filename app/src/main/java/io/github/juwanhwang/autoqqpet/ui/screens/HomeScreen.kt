package io.github.juwanhwang.autoqqpet.ui.screens

import io.github.juwanhwang.autoqqpet.ui.theme.animateFloatIn
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.ui.AlertActions
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.SettingsAnchor
import io.github.juwanhwang.autoqqpet.ui.Route
import io.github.juwanhwang.autoqqpet.ui.UpdateChecker
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumDialogHost
import io.github.juwanhwang.autoqqpet.ui.components.AevumSwitch
import io.github.juwanhwang.autoqqpet.ui.components.BigToggle
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.components.FadingText
import io.github.juwanhwang.autoqqpet.ui.components.GlyphBadge
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.components.IconButtonCircle
import io.github.juwanhwang.autoqqpet.ui.components.PetGlyph
import io.github.juwanhwang.autoqqpet.ui.components.PetMood
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.components.ProgressRing
import io.github.juwanhwang.autoqqpet.ui.components.PulseDot
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedGridPicker
import io.github.juwanhwang.autoqqpet.ui.components.RollingNumber
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.SegmentOption
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedPicker
import io.github.juwanhwang.autoqqpet.ui.components.SkeletonLine
import io.github.juwanhwang.autoqqpet.ui.components.ToastHost
import io.github.juwanhwang.autoqqpet.ui.components.rememberToast
import io.github.juwanhwang.autoqqpet.ui.components.shimmer
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.HeartbeatFields
import io.github.juwanhwang.autoqqpet.ui.data.LedgerEntry
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.data.Phase
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.TaskKind
import io.github.juwanhwang.autoqqpet.ui.data.employedSubtitle
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumColors
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.reducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics
import io.github.juwanhwang.autoqqpet.ui.theme.snappySpring
import kotlin.math.roundToLong

/**
 * 主页 =「此刻」。只回答三件事：它现在在干什么、托管开没开、按什么方式干。
 * 其余都在设置里。信息自上而下按“需要你知道的程度”排：舞台 → 需要处理的提醒 → 开关 → 方式 → 数值 → 今天。
 */
@Composable
fun HomeScreen(live: LiveState, onOpen: (Route) -> Unit) {
    val snap = live.snapshot
    val now = live.now
    val c = Aevum.colors
    val context = LocalContext.current
    val backend = live.backend
    val list = rememberLazyListState()
    var dialog by remember { mutableStateOf<DialogSpec?>(null) }
    var dismissBump by remember { mutableIntStateOf(0) }
    var restartingQQ by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf(UpdateChecker.cachedUpdate(context)) }
    var updateSheetInfo by remember { mutableStateOf<UpdateChecker.ReleaseInfo?>(null) }
    val toast = rememberToast()
    val haptics = rememberHaptics()
    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val reduced = reducedMotion

    // 静默检查 GitHub 新版本（6 小时缓存，不自动弹窗，有新版本仅在状态卡左上角显示胶囊按钮）
    LaunchedEffect(Unit) {
        UpdateChecker.checkAsync(context) { info, _ ->
            availableUpdate = info
        }
    }

    Box(Modifier.fillMaxSize().background(c.canvas)) {
        LazyColumn(
            state = list,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = Space.maxContent)
                .fillMaxWidth(),
            contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter, top = top + Space.sm, bottom = bottom + Space.section),
        ) {
            item(key = "header") {
                Staggered(0) { Header(snap, onSettings = { onOpen(Route.SETTINGS) }) }
            }
            item(key = "stage") {
                // 滚动视差：舞台以 0.4 倍速上移并轻微淡出
                Box(
                    Modifier.graphicsLayer {
                        if (!reduced && list.firstVisibleItemIndex <= 1) {
                            val off = if (list.firstVisibleItemIndex == 1) list.firstVisibleItemScrollOffset.toFloat() else 0f
                            translationY = off * 0.4f
                            alpha = 1f - (off / 1400f).coerceIn(0f, 0.5f)
                        }
                    },
                ) {
                    Staggered(1) {
                        Stage(
                            snap = snap,
                            now = now,
                            onDiagnose = { onOpen(Route.DIAGNOSTICS) },
                            onSync = {
                                backend.refreshNow()
                                live.refresh()
                                toast.show("正在同步当前状态…")
                            },
                            availableUpdate = availableUpdate,
                            onOpenUpdate = { info -> updateSheetInfo = info },
                        )
                    }
                }
            }
            item(key = "alert") {
                val dismissed = remember(live.dataVersion, dismissBump) { backend.dismissedAlerts() }
                AlertStrip(snap, dismissed, onAct = { b, id, incident ->
                    when (b.act) {
                        AlertActions.Act.MODULE_HELP -> dialog = DialogSpec(
                            title = "如何启用注入模块",
                            message = "【推荐 · Zygisk 零 Hook 模式】\n1. 在 KernelSU / Magisk / APatch 刷入 Autoqqpet Zygisk 模块并重启手机\n2. 请确认已在 LSPosed 中停用或取消勾选 Autoqqpet（避免重复注入）\n3. 打开一次 QQ 并等约 10 秒，回到这里即自动连接\n\n【传统 · LSPosed 模式】\n1. 打开 LSPosed（或 Vector），启用 Autoqqpet 并勾选 QQ\n2. 彻底关掉 QQ 再打开",
                            confirm = "知道了",
                        )
                        AlertActions.Act.DISMISS -> { if (id != null) { backend.dismissAlert(id, incident); dismissBump++ } }
                        AlertActions.Act.OPEN_QQ -> if (!backend.openQQ()) toast.show("打不开 QQ：请手动打开 QQ → 宠物 去领取")
                        AlertActions.Act.RECALL -> { backend.recallNow(); toast.show("已让 QQ 立即召回，结果几秒后更新") }
                        AlertActions.Act.SETTINGS -> { SettingsAnchor.pending = b.group; onOpen(Route.SETTINGS) }
                        AlertActions.Act.SPARK -> onOpen(Route.SPARK)
                        AlertActions.Act.DIAGNOSE -> onOpen(Route.DIAGNOSTICS)
                    }
                })
            }
            item(key = "restart_qq") {
                val mismatchHint = hostVersionMismatchHint(snap, now)
                Staggered(2) {
                    Column {
                        Spacer(Modifier.height(Space.md))
                        ForceRestartQQBar(
                            busy = restartingQQ,
                            mismatchHint = mismatchHint,
                            onClick = {
                                if (restartingQQ) return@ForceRestartQQBar
                                dialog = DialogSpec(
                                    title = "强制重启 QQ",
                                    message = if (mismatchHint != null) {
                                        "$mismatchHint。\n\n将强行停止 QQ 并重新打开（已授予 Root 权限时自动完成；未授予时将打开 QQ 应用详情页供你手动点击「强行停止」）。"
                                    } else {
                                        "将强行停止 QQ 并重新打开，用于让新版本模块生效或恢复卡住状态。\n\n已授予 Root 权限时自动完成；未授予时将打开 QQ 应用详情页供你手动点击「强行停止」。"
                                    },
                                    confirm = "强制重启",
                                    dismiss = "取消",
                                    onConfirm = {
                                        restartingQQ = true
                                        backend.forceRestartQQ { outcome ->
                                            restartingQQ = false
                                            when (outcome) {
                                                Backend.RestartQQOutcome.RESTARTED -> {
                                                    live.refresh()
                                                    toast.show("已强制重启 QQ，约 10 秒后自动重连")
                                                }
                                                Backend.RestartQQOutcome.STOPPED_ONLY -> {
                                                    live.refresh()
                                                    toast.show("已强行停止 QQ，请手动打开一次 QQ")
                                                }
                                                Backend.RestartQQOutcome.OPENED_APP_INFO -> {
                                                    toast.show("未获取 Root 权限，请在打开的页面点「强行停止」后重开 QQ")
                                                }
                                                Backend.RestartQQOutcome.FAILED -> {
                                                    toast.show("无法重启 QQ，请到系统设置 → 应用管理手动强行停止")
                                                }
                                            }
                                        }
                                    },
                                )
                            },
                        )
                    }
                }
            }
            item(key = "toggle") {
                Staggered(2) {
                    Column {
                        Spacer(Modifier.height(Space.md))
                        BigToggle(
                            checked = snap.autoOn,
                            onCheckedChange = { on -> if (on) backend.startAuto() else backend.stopAuto(); live.refresh() },
                            labelOn = "托管中",
                            labelOff = "开启托管",
                            hintOn = "通知栏可随时查看进度",
                            hintOff = "它会按下面的方式自己干活",
                        )
                    }
                }
            }
            item(key = "mode") {
                Staggered(3) {
                    Column {
                        SectionLabel("怎么干活")
                        SegmentedGridPicker(
                            options = Copy.homeModes.map { SegmentOption(it.key, it.label) },
                            selectedKey = snap.mode,
                            onSelect = { next ->
                                if (next == "rank" && snap.mode != "rank") {
                                    val hiredNow = snap.phase == Phase.EMPLOYED || snap.full?.task?.hired == true
                                    val hiredNote = if (hiredNow) {
                                        "⚠️ 检测到宠物当前正被好友雇佣打工，切换后会立刻召回，无法等到 71% 拿大头分成！\n\n"
                                    } else ""
                                    dialog = DialogSpec(
                                        title = "确认切换到「冲榜」模式？",
                                        message = hiredNote +
                                            "开启冲榜后会自动接管以下冲榜护栏（退出冲榜后自动恢复原设置）：\n" +
                                            "• 防被雇秒召回：被好友雇佣会立刻召回（不等 71% 拿大头），且暂停主动雇人\n" +
                                            "• 24h 连轴冲刺：自动无视停课线、息屏暂停与夜间暂停，体力/清洁地板保底 ≥60\n" +
                                            "• 紧凑节奏与自动用道具：零任务间隔、2 秒结算缓冲，自动使用对应加成道具\n" +
                                            "• 参榜提醒：周日新开启默认准备下周；请保持 QQ 宠物地理位置设置开启",
                                        confirm = "确认开启冲榜",
                                        onConfirm = {
                                            backend.setMode("rank")
                                            live.refresh()
                                        },
                                        dismiss = "暂不切换",
                                        danger = hiredNow,
                                    )
                                } else {
                                    backend.setMode(next)
                                    live.refresh()
                                }
                            },
                            columns = 3,
                            rowSizes = listOf(3, 4),
                            contentDescription = "干活方式",
                        )
                        Spacer(Modifier.height(Space.sm))
                        FadingText(
                            Copy.modes.firstOrNull { it.key == snap.mode }?.detail.orEmpty(),
                            AevumType.caption, c.inkMuted,
                            modifier = Modifier.padding(horizontal = Space.xs),
                        )
                        if (snap.mode == "rank") {
                            Row(
                                Modifier.padding(start = Space.xs, end = Space.xs, top = Space.xs),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Icon(Glyphs.Warning, null, tint = c.warning, modifier = Modifier.padding(top = 2.dp).size(14.dp))
                                Spacer(Modifier.width(Space.xs))
                                Text(Copy.rankLocationHint, style = AevumType.caption, color = c.ink)
                            }
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "custom",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            val schLib = remember(live.dataVersion, backend.observe()) { backend.loadScheduleLibrary() }
                            Column {
                                if (schLib.plans.size > 1) {
                                    Spacer(Modifier.height(Space.sm))
                                    Text(
                                        "起始排班（共 ${schLib.plans.size} 套，点按快捷切换）",
                                        style = AevumType.caption,
                                        color = c.inkMuted,
                                        modifier = Modifier.padding(horizontal = Space.xs),
                                    )
                                    Spacer(Modifier.height(Space.xs))
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(Space.xs),
                                    ) {
                                        schLib.plans.forEach { p ->
                                            val sel = p.id == schLib.startId
                                            Box(
                                                Modifier
                                                    .clip(RoundedCornerShape(Radius.md))
                                                    .background(if (sel) c.accentSoft else c.sunken)
                                                    .border(
                                                        1.dp,
                                                        if (sel) c.accent else c.line,
                                                        RoundedCornerShape(Radius.md),
                                                    )
                                                    .clickable {
                                                        if (!sel) {
                                                            haptics.segment()
                                                            backend.saveScheduleLibrary(schLib.copy(startId = p.id))
                                                            live.refresh()
                                                            toast.show("已切起始排班为「${p.name}」")
                                                        }
                                                    }
                                                    .padding(horizontal = Space.md, vertical = 7.dp),
                                            ) {
                                                Text(
                                                    p.name,
                                                    style = if (sel) AevumType.label else AevumType.caption,
                                                    color = if (sel) c.accent else c.ink,
                                                )
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(Space.sm))
                                AevumButton(
                                    if (schLib.plans.size > 1) "编辑排班（${schLib.startPlan.name}）" else "编辑排班",
                                    onClick = { onOpen(Route.SCHEDULE) },
                                    tone = ButtonTone.SECONDARY,
                                    glyph = Glyphs.Calendar,
                                )
                                Spacer(Modifier.height(Space.md))
                                ModeReturnCard(
                                    snap = snap,
                                    now = now,
                                    currentMode = "custom",
                                    defaultTarget = "preset",
                                    backend = backend,
                                    onRefresh = { live.refresh() },
                                )
                            }
                        }
                    }
                }
            }
            item(key = "focus") {
                Staggered(4) {
                    // 学习优先 → “练什么”；打工优先 → 同一位置换成“去哪打工”；只冒险/自定义 → 隐藏
                    Column {
                        AnimatedVisibility(
                            visible = snap.mode == "mix",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            Column {
                                SectionLabel("练什么")
                                SegmentedPicker(
                                    options = Copy.attrs.map { SegmentOption(it, it) },
                                    selectedKey = snap.attr,
                                    onSelect = { backend.setAttr(it); live.refresh() },
                                    contentDescription = "要练的属性",
                                )
                            }
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "work",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            CareerPicker(backend, live.dataVersion) { live.refresh() }
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "preset",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            Column {
                                SectionLabel("优先什么")
                                AevumCard(contentPadding = PaddingValues(vertical = Space.xs)) {
                                    Schedule.PRESET_OPTIONS.forEachIndexed { idx, opt ->
                                        val selected = snap.presetSchedule == opt.key
                                        if (idx > 0) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = Space.lg)
                                                    .height(1.dp)
                                                    .background(c.line),
                                            )
                                        }
                                        val rowSource = remember { MutableInteractionSource() }
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 52.dp)
                                                .selectable(
                                                    selected = selected,
                                                    interactionSource = rowSource,
                                                    indication = LocalIndication.current,
                                                    role = Role.RadioButton,
                                                ) {
                                                    backend.setPresetSchedule(opt.key)
                                                    live.refresh()
                                                }
                                                .padding(horizontal = Space.lg, vertical = Space.sm),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    opt.label,
                                                    style = AevumType.bodyStrong,
                                                    color = if (selected) c.accent else c.ink,
                                                )
                                                Text(
                                                    opt.shortDesc,
                                                    style = AevumType.caption,
                                                    color = c.inkMuted,
                                                )
                                            }
                                            if (selected) {
                                                Spacer(Modifier.width(Space.sm))
                                                Icon(Glyphs.Check, contentDescription = "已选", tint = c.accent, modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    }
                                }
                                AnimatedVisibility(visible = Schedule.isAttrPreset(snap.presetSchedule)) {
                                    Column {
                                        Spacer(Modifier.height(Space.sm))
                                        SectionLabel("练什么")
                                        SegmentedPicker(
                                            options = Copy.attrs.map { SegmentOption(it, it) },
                                            selectedKey = snap.attr,
                                            onSelect = { backend.setAttr(it); live.refresh() },
                                            contentDescription = "要练的属性",
                                        )
                                    }
                                }
                                AnimatedVisibility(visible = snap.presetSchedule == Schedule.PRESET_POINTS_SAFE) {
                                    Column {
                                        Spacer(Modifier.height(Space.sm))
                                        CareerPicker(backend, live.dataVersion) { live.refresh() }
                                    }
                                }
                            }
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "auto",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            Column {
                                SectionLabel("优先什么")
                                SegmentedPicker(
                                    options = Copy.autoGoals.map { SegmentOption(it.key, it.label) },
                                    selectedKey = snap.autoGoal,
                                    onSelect = { backend.setAutoGoal(it); live.refresh() },
                                    contentDescription = "最优调度的目标",
                                )
                                Spacer(Modifier.height(Space.sm))
                                FadingText(
                                    Copy.autoGoals.firstOrNull { it.key == snap.autoGoal }?.detail.orEmpty(),
                                    AevumType.caption, c.inkMuted,
                                    modifier = Modifier.padding(horizontal = Space.xs),
                                )
                                AnimatedVisibility(visible = snap.autoGoal == "attr") {
                                    Column {
                                        Spacer(Modifier.height(Space.sm))
                                        SectionLabel("练什么")
                                        SegmentedPicker(
                                            options = Copy.attrs.map { SegmentOption(it, it) },
                                            selectedKey = snap.attr,
                                            onSelect = { backend.setAttr(it); live.refresh() },
                                            contentDescription = "要练的属性",
                                        )
                                    }
                                }
                                AnimatedVisibility(visible = snap.autoGoal == "points") {
                                    Column {
                                        Spacer(Modifier.height(Space.sm))
                                        CareerPicker(backend, live.dataVersion) { live.refresh() }
                                    }
                                }
                                Spacer(Modifier.height(Space.sm))
                                SectionLabel("冒险选哪个")
                                val autoAdvCatalog = androidx.compose.runtime.remember(live.dataVersion) { backend.adventureCatalog() }
                                val autoAdvOptions = listOf(SegmentOption("", "自动")) +
                                    autoAdvCatalog.map { SegmentOption(it.name, "${it.name}·${it.duration.ifBlank { "${it.minutes}分钟" }}") } +
                                    (if (snap.autoAdvName.isNotBlank() && autoAdvCatalog.none { it.name == snap.autoAdvName })
                                        listOf(SegmentOption(snap.autoAdvName, snap.autoAdvName)) else emptyList())
                                SegmentedPicker(
                                    options = autoAdvOptions,
                                    selectedKey = snap.autoAdvName,
                                    onSelect = { backend.setAutoAdvName(it); live.refresh() },
                                    contentDescription = "最优调度需要冒险时选哪个冒险",
                                )
                                Spacer(Modifier.height(Space.xs))
                                FadingText(
                                    if (snap.autoAdvName.isBlank()) {
                                        "默认按每分钟净金币自动挑；想减少短冒险频次可选「诗和远方·2小时」（低心情恢复仍走短冒险）"
                                    } else {
                                        "最优调度派冒险时只走「${snap.autoAdvName}」（低心情自动恢复仍走短冒险，临近 0 点不跨天）"
                                    },
                                    AevumType.caption, c.inkMuted,
                                    modifier = Modifier.padding(horizontal = Space.xs),
                                )
                            }
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "career",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            CareerModePanel(
                                snap = snap,
                                now = now,
                                backend = backend,
                                onRefresh = { live.refresh() },
                                onOpenSettings = { group ->
                                    SettingsAnchor.pending = group
                                    onOpen(Route.SETTINGS)
                                },
                                onShowDialog = { spec -> dialog = spec },
                            )
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "rank",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            RankModePanel(
                                snap = snap,
                                now = now,
                                dataVersion = live.dataVersion,
                                backend = backend,
                                onRefresh = { live.refresh() },
                                onShowDialog = { spec -> dialog = spec },
                            )
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "card",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            CardModePanel(
                                snap = snap,
                                now = now,
                                dataVersion = live.dataVersion,
                                backend = backend,
                                onRefresh = { live.refresh() },
                            )
                        }
                        AnimatedVisibility(
                            visible = snap.mode == "only",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            Column {
                                SectionLabel("刷哪个")
                                val catalog = androidx.compose.runtime.remember(live.dataVersion) { backend.adventureCatalog() }
                                val advOptions = listOf(SegmentOption("", "自动")) +
                                    catalog.map { SegmentOption(it.name, "${it.name}·${it.duration.ifBlank { "${it.minutes}分钟" }}") } +
                                    (if (snap.advOnlyName.isNotBlank() && catalog.none { it.name == snap.advOnlyName })
                                        listOf(SegmentOption(snap.advOnlyName, snap.advOnlyName)) else emptyList())
                                SegmentedPicker(
                                    options = advOptions,
                                    selectedKey = snap.advOnlyName,
                                    onSelect = { backend.setAdvOnlyName(it); live.refresh() },
                                    contentDescription = "只冒险时固定刷哪个冒险",
                                )
                            }
                        }
                        AnimatedVisibility(
                            visible = snap.mode != "rank" && snap.mode != "card",
                            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
                        ) {
                            FatiguePostActionCard(
                                snap = snap,
                                dataVersion = live.dataVersion,
                                backend = backend,
                                onSelectAction8h = { action ->
                                    backend.setFatigueAction(action)
                                    if (action == "collect_cards") backend.requestCardPreview(force = false)
                                    live.refresh()
                                },
                                onSelectAction12h = { action ->
                                    backend.setHeavyFatigueAction(action)
                                    if (action == "collect_cards") backend.requestCardPreview(force = false)
                                    live.refresh()
                                },
                                onSelectAttr = { attr ->
                                    backend.setFatigueStudyAttr(attr)
                                    live.refresh()
                                },
                                onRefresh = { live.refresh() },
                            )
                        }
                    }
                }
            }
            item(key = "metrics") {
                Staggered(5) { Metrics(snap, now) }
            }
            snap.full?.pet?.takeIf { it.attrs != null || it.exp != null }?.let { p ->
                item(key = "attrs") {
                    val focusAttr = if (snap.mode == "career") snap.career?.activeAttr?.ifBlank { "均衡" } ?: "均衡" else snap.attr
                    Staggered(6) { AttrsCard(p.attrs, p.exp, focusAttr) }
                }
            }
            snap.full?.today?.let { e ->
                item(key = "earnings") {
                    val focusAttr = if (snap.mode == "career") snap.career?.activeAttr?.ifBlank { "均衡" } ?: "均衡" else snap.attr
                    Staggered(6) { Column { Spacer(Modifier.height(Space.sm)); EarningsCard(e, earningsHero(snap.mode, snap.autoGoal, snap.presetSchedule, snap.rankTrack), focusAttr) } }
                }
            }
            item(key = "today") {
                Staggered(7) { Today(snap) }
            }
            item(key = "timeline") {
                Staggered(8) { Timeline(snap, now) }
            }
            snap.full?.yesterday?.let { r ->
                item(key = "yesterday") {
                    Staggered(9) { YesterdayCard(r, onOpenHistory = { onOpen(Route.REPORTS) }) }
                }
            }
            item(key = "footer") {
                Text(
                    "Autoqqpet · v${BuildConfig.VERSION_NAME}",
                    style = AevumType.caption, color = c.inkMuted, textAlign = TextAlign.Center,
                    modifier = Modifier
                        .testTag("footer")
                        .fillMaxWidth()
                        .padding(top = Space.section),
                )
            }
        }
        ToastHost(toast)
        AevumDialogHost(dialog) { dialog = null }
        updateSheetInfo?.let { upd ->
            UpdateSheet(
                info = upd,
                onDismiss = { updateSheetInfo = null },
                onNote = { toast.show(it) },
            )
        }
    }
}

// ── 顶部 ─────────────────────────────────────────

@Composable
private fun Header(snap: PetSnapshot, onSettings: () -> Unit) {
    val c = Aevum.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            val isClone = io.github.juwanhwang.autoqqpet.store.UserSpace.isCloneUser()
            val brandLabel = if (isClone) "AUTOQQPET · 分身空间" else "AUTOQQPET"
            Text(brandLabel, style = AevumType.micro, color = if (isClone) c.accent else c.inkMuted)
            Spacer(Modifier.height(2.dp))
            val name = HeartbeatFields.petName(snap.heartbeat)
            Text(name ?: greeting(), style = AevumType.title, color = c.ink, modifier = Modifier.semantics { heading() })
        }
        IconButtonCircle(Glyphs.Sliders, "设置", onSettings)
    }
}

private fun greeting(): String {
    val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
    return when (h) {
        in 5..10 -> "早上好"
        in 11..13 -> "中午好"
        in 14..18 -> "下午好"
        else -> "晚上好"
    }
}

// ── 舞台 ─────────────────────────────────────────

private data class StageLook(
    val tint: Color,
    val mood: PetMood,
    val title: String,
    val subtitle: String,
    val progress: Float?,
    val showRing: Boolean,
    val countdown: String?,
    val countdownSpoken: String?,
    /** 服务器给的此刻叙事，单独一行斜体灰字。 */
    val narrative: String? = null,
    /** 叙事暂时没有（或洗完只剩垃圾）时的占位，灰字、不加引号。 */
    val narrativePlaceholder: String? = null,
    /** 轻量加速标签（如「已加速 10m」，未加速为 null）。 */
    val acceleratedBadge: String? = null,
)

/** 生成首页任务卡加速沙漏轻量标签（纯函数，可单测）。 */
internal fun acceleratedBadgeText(deductedSec: Long): String? = when {
    deductedSec <= 0L -> null
    deductedSec < 60L -> "已加速 ${deductedSec}s"
    else -> "已加速 ${deductedSec / 60L}m"
}

private fun look(s: PetSnapshot, now: Long, c: AevumColors): StageLook {
    val task = s.task
    return when (stagePhase(s)) {
        Phase.CHECKING -> StageLook(c.rest, PetMood.AWAKE, "正在检查", "确认模块是否已注入 QQ", null, true, null, null)
        Phase.MODULE_OFF -> StageLook(c.danger, PetMood.WORRIED, "模块还没启用", "刷入 Zygisk 模块后打开 QQ，或在 LSPosed 中启用", 0f, false, null, null)
        Phase.PAUSED -> StageLook(c.rest, PetMood.SLEEP, "托管已暂停", "已暂停，不会安排任务", 0f, false, null, null)
        Phase.CONNECTING -> StageLook(c.accent, PetMood.AWAKE, "正在连接 QQ", "等它的第一次心跳，通常不超过一分钟", null, true, null, null)
        Phase.LOST -> StageLook(
            c.warning, PetMood.WORRIED, "QQ 没有回应",
            lostStageSubtitle(s, now), 0f, false, null, null,
        )
        Phase.OFFLINE -> {
            val (title, sub) = offlineStageText(s, now)
            val stopped = s.offlineStopped || !s.autoOn
            StageLook(c.warning, PetMood.WORRIED, title, sub, null, !stopped, null, null)
        }
        Phase.CARE -> StageLook(c.care, PetMood.BUSY, "正在照顾", "喂食、洗澡，吃饱洗净再干活", null, true, null, null)
        Phase.EMPLOYED -> {
            val who = task?.hiredBy?.trim().orEmpty()
            val title = if (who.isNotEmpty()) "被「$who」雇去打工" else "被好友雇去打工了"
            val recallTarget = task?.recallAt?.takeIf {
                it > now && s.full?.config?.recallOn != false && s.full?.config?.recallMode != "immediate"
            }
            val countdownMs = recallTarget?.let { it - now } ?: task?.remainingMs(now)
            StageLook(
                tint = c.accent,
                mood = PetMood.BUSY,
                title = title,
                subtitle = employedSubtitle(s.full?.config, task, now),
                progress = task?.progress(now),
                showRing = true,
                countdown = countdownMs?.let { Copy.countdown(it) },
                countdownSpoken = countdownMs?.let {
                    if (recallTarget != null) "距离自动召回还有 ${Copy.countdownSpoken(it)}" else Copy.countdownSpoken(it)
                },
            )
        }
        Phase.OUTING -> StageLook(c.rest, PetMood.BUSY, "宠物可能在外面", "最近一次状态显示在忙；等 QQ 下一帧快照确认", null, true, null, null)
        Phase.TASK -> {
            val t = task!!
            // v2.1.1：进度环、倒计时、叙事跟主题色走（用户要求“换主题时这些也跟着换”）；
            // 任务种类由标题/图标/今天卡片里的分类色区分，照顾/休息仍用语义色
            val tint = when (t.kind) {
                TaskKind.CARE -> c.care
                TaskKind.REST -> c.rest
                else -> c.accent
            }
            val remain = t.remainingMs(now)
            // 外部任务（用户在 QQ 里手动开的/被雇的）：名字来自服务器详情（0x9874），明确标“外出中”，不冒充托管任务
            val external = t.mine == false
            val sub = if (external) "${Copy.kindLabel(t.kind)}${t.name?.takeIf { it.isNotBlank() }?.let { "「$it」" } ?: ""} · 不是 Autoqqpet 开的，结束后接手"
                else (t.name?.takeIf { it.isNotBlank() } ?: Copy.kindLabel(t.kind))
            StageLook(
                tint, PetMood.BUSY, if (external) "宠物外出中" else Copy.kindDoing(t.kind),
                sub,
                t.progress(now), true,
                remain?.let { Copy.countdown(it) }, remain?.let { Copy.countdownSpoken(it) },
                narrative = t.narrative?.takeIf { io.github.juwanhwang.autoqqpet.pet.parse.RichText.isNarrative(it) },
                narrativePlaceholder = if (t.mine != false) "叙事稍后更新…" else null,
                acceleratedBadge = acceleratedBadgeText(t.deductedSec),
            )
        }
        Phase.IDLE -> {
            val wake = s.nextWakeAt
            val (title, sub, tone) = idleStageLookSpec(s, now)
            val tint = when (tone) {
                "warning" -> c.warning
                "success" -> c.success
                else -> c.accent
            }
            val mood = if (tone == "warning") PetMood.WORRIED else PetMood.AWAKE
            StageLook(tint, mood, title, sub, null, wake <= now, if (wake > now) Copy.countdown(wake - now) else null, null)
        }
    }
}

/** 状态解析器会把含“喂食/洗澡”的重试文案也判成正在照顾。实际已进入退避时显示原因和倒计时。 */
internal fun stagePhase(s: PetSnapshot): Phase =
    if (s.phase == Phase.CARE && (
            (s.mode == "career" && s.career?.reason?.endsWith("后复查") == true) ||
            (s.mode == "rank" && s.rank?.reason?.endsWith("后复查") == true)
        )
    ) {
        Phase.IDLE
    } else s.phase

/** `Phase.LOST` 副标题：严格校验心跳时间戳，避免 `0L` 算出 Unix 零点天数。 */
internal fun lostStageSubtitle(s: PetSnapshot, now: Long): String =
    if (s.lastHeartbeatAt > 0L && now >= s.lastHeartbeatAt) {
        "已 ${Copy.ago(now - s.lastHeartbeatAt).removeSuffix("前")}没有心跳，正在静默尝试接回"
    } else {
        "暂时没有心跳，正在静默尝试接回"
    }

/**
 * `Phase.OFFLINE` 舞台标题与副标题：
 * - 显式识别 `offlineStopped`（即使因同步竞态导致 `autoOn=true` 也按已停机处理）；
 * - 展示连续超时时长前严格校验 `netBadAt > 0L && now >= netBadAt`，彻底杜绝 `now - 0L` 算出 20816 天。
 */
internal fun offlineStageText(s: PetSnapshot, now: Long): Pair<String, String> {
    if (s.offlineStopped || !s.autoOn) {
        return "QQ 貌似掉线了" to "宠物托管已停止，请检查 QQ 在线状态后重新开启"
    }
    val sub = if (s.netBadAt > 0L && now >= s.netBadAt) {
        "已持续 ${Copy.ago(now - s.netBadAt).removeSuffix("前")}，连续失败将自动停止托管"
    } else {
        "宠物请求连续超时，连续失败将自动停止托管"
    }
    return "QQ 连不上服务器" to sub
}

/**
 * 主页 `Phase.IDLE` 舞台文案解析：
 * - 在「开职业 / 冲榜 / 纪念册」模式下优先展示模式自身阶段与真实原因；
 * - 在其他模式（最优排班 / 最优调度 / 自定义排班 / 只冒险等）下同样按真实后端状态与 `activityText` 分类展示
 *   （等待结算 / 已按规则暂停 / 等待雇佣大号 / 等待补给 / 暂缓等待 / 核对开工结果 / 等待 QQ 就绪），
 *   彻底避免各种可解释等待期被笼统隐藏为「稍作休息 · 下一次 HH:mm 醒来」。
 * @return `(主标题, 副标题, 语气色键 accent|warning|success)`
 */
internal fun idleStageLookSpec(s: PetSnapshot, now: Long): Triple<String, String, String> {
    val wake = s.nextWakeAt
    val defaultSub = if (wake > now) "下一次 ${Copy.clock(wake)} 醒来" else "正在安排下一件事"
    if (s.mode == "career") {
        val career = s.career
        val reason = career?.reason?.trim().orEmpty()
        if (reason.contains("补给") || reason.contains("香皂") || reason.contains("饼干") ||
            reason.contains("未上涨") || reason.contains("未生效")
        ) return Triple("等待补给", reason, "warning")
        when (career?.phase) {
            "syncing" -> return Triple("同步职业进度", "正在读取「${Copy.careerTargetLabel(s.careerTarget)}」的进度", "accent")
            "work" -> return Triple("积累工分", reason, "accent")
            "waiting_work" -> return Triple("等待打工", reason, "warning")
            "waiting_unlock" -> return Triple("等待解锁职业", reason.ifEmpty { "已达标，等待解锁职业节点" }, "warning")
            "error" -> return Triple(
                if (reason.isEmpty() || reason.contains("职业树")) "等待重读职业树" else "等待重试",
                reason.ifEmpty { "职业树读取异常，稍后自动重读" }, "warning",
            )
            "done" -> return Triple("开职业已达成", reason.ifEmpty { "开职业目标已全部达成" }, "success")
            else -> if (reason.isNotEmpty()) return Triple("稍作休息", reason, "accent")
        }
    }
    if (s.mode == "rank") {
        val rank = s.rank
        val reason = rank?.reason?.trim().orEmpty()
        when (rank?.phase) {
            "prep_wait" -> return Triple("周日蓄力等卡分", reason.ifEmpty { defaultSub }, "accent")
            "cross_midnight" -> return Triple("跨零点卡分", reason.ifEmpty { defaultSub }, "accent")
            "wait_lock" -> return Triple("等待 22:00 定榜", reason.ifEmpty { "已停止派单，预留结算时间" }, "accent")
            "done" -> return Triple("本周已定榜", reason.ifEmpty { "本周冲榜已定榜完成" }, "success")
            "blocked" -> return Triple(
                if (reason.contains("金币不足")) "金币不足" else "冲榜暂缓",
                reason.ifEmpty { defaultSub },
                "warning",
            )
            else -> if (reason.isNotEmpty()) return Triple("冲榜准备中", reason, "accent")
        }
    }
    if (s.mode == "card") {
        val card = s.card
        val reason = card?.reason?.trim().orEmpty()
        when (card?.phase) {
            "done" -> return Triple("纪念册已集齐", reason.ifEmpty { "目标纪念册已全部集齐" }, "success")
            "blocked" -> return Triple("纪念册暂缓", reason.ifEmpty { defaultSub }, "warning")
            "rotating" -> return Triple("等待换池收集", reason.ifEmpty { defaultSub }, "accent")
            "syncing" -> return Triple("同步纪念册图鉴", reason.ifEmpty { "正在读取成长纪念册进度" }, "accent")
            else -> if (reason.isNotEmpty()) return Triple("收集纪念册", reason, "accent")
        }
    }

    // 上一轮任务刚到 00:00、正等待结算缓冲或 Doze 唤醒结案时，显式提示「等待结算」而非误导成「稍作休息」
    val endedTask = s.full?.task
    val endedAt = endedTask?.endsAt
    if (endedAt != null && endedAt <= now && (now - endedAt) <= 180_000L) {
        val kindLabel = when (endedTask.kind) {
            TaskKind.STUDY -> "学习"
            TaskKind.WORK -> "打工"
            TaskKind.ADVENTURE -> "冒险"
            else -> ""
        }
        val label = endedTask.name?.trim().orEmpty().ifEmpty { kindLabel }
        val sub = if (label.isNotEmpty()) "「$label」刚到期，正在自动结算并衔接下一轮" else "上一轮刚到期，正在自动结算并衔接下一轮"
        return Triple("等待结算", sub, "accent")
    }

    val rawStatus = s.status?.trim().orEmpty().let { t ->
        if (t.startsWith("续跑·") || t.startsWith("启动·")) t.substring(3).trim() else t
    }
    val actText = s.full?.activityText?.trim().orEmpty().takeIf {
        it.isNotEmpty() && !it.startsWith("busy:") && !it.startsWith("进行中")
    }.orEmpty()
    when {
        rawStatus.startsWith("paused:") -> {
            val sub = rawStatus.removePrefix("paused:").trim().ifEmpty { actText }.ifEmpty { defaultSub }
            return Triple("已按规则暂停", sub, "accent")
        }
        rawStatus.startsWith("link-work-wait:") -> {
            val why = rawStatus.removePrefix("link-work-wait:").trim()
            val sub = actText.ifEmpty { if (why.isNotEmpty()) "大号暂不可雇（$why）" else defaultSub }
            return Triple("等待雇佣大号", sub, "accent")
        }
        rawStatus == "care-ban" || rawStatus == "care-bath-no-rise" ||
            rawStatus.contains("喂食未生效") || rawStatus.contains("洗澡未生效") -> {
            val sub = actText.ifEmpty { rawStatus.ifEmpty { defaultSub } }
            return Triple("等待补给", sub, "warning")
        }
        rawStatus.startsWith("v2701-blocked:") -> {
            val why = rawStatus.removePrefix("v2701-blocked:").trim()
            val sub = why.ifEmpty { actText }.ifEmpty { defaultSub }
            return Triple("暂缓等待", sub, "warning")
        }
        rawStatus == "start-failed" || rawStatus == "plan-mismatch" -> {
            val sub = actText.ifEmpty { defaultSub }
            return Triple("暂缓等待", sub, "warning")
        }
        rawStatus == "start-unconfirmed" || rawStatus == "busy-pending" -> {
            val sub = actText.ifEmpty { "开工指令已发出，稍后核对结果" }
            return Triple("核对开工结果", sub, "accent")
        }
        rawStatus.startsWith("not-ready") -> {
            val sub = actText.ifEmpty { "等待 QQ 宠物资料就绪" }
            return Triple("等待 QQ 就绪", sub, "warning")
        }
        rawStatus.startsWith("idle:") -> {
            val why = rawStatus.removePrefix("idle:").trim()
            val sub = actText.ifEmpty { why }.ifEmpty { defaultSub }
            return Triple("稍作休息", sub, "accent")
        }
    }
    return Triple("稍作休息", defaultSub, "accent")
}

@Composable
private fun Stage(
    snap: PetSnapshot,
    now: Long,
    onDiagnose: () -> Unit,
    onSync: () -> Unit = {},
    availableUpdate: UpdateChecker.ReleaseInfo? = null,
    onOpenUpdate: (UpdateChecker.ReleaseInfo) -> Unit = {},
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val l = look(snap, now, c)
    val tint by animateColorAsState(l.tint, snappySpring(), label = "stage_tint")
    var syncCooldownUntil by remember { mutableStateOf(0L) }
    val syncing = now < syncCooldownUntil
    AevumCard(
        modifier = Modifier.fillMaxWidth().padding(top = Space.md),
        shape = RoundedCornerShape(Radius.xl),
        contentPadding = PaddingValues(Space.xl),
    ) {
        Box(Modifier.fillMaxWidth().height(250.dp), contentAlignment = Alignment.Center) {
            Glow(tint, Modifier.size(280.dp), strength = if (c.isDark) 0.28f else 0.20f)
            val ringA by animateFloatIn(if (l.showRing || l.progress != null) 1f else 0f, label = "ring_a")
            Box(
                Modifier
                    .size(220.dp)
                    .graphicsLayer { alpha = ringA }
                    .semantics {
                        if (l.progress != null) progressBarRangeInfo = ProgressBarRangeInfo(l.progress, 0f..1f)
                        contentDescription = l.countdownSpoken ?: l.title
                    },
            ) {
                ProgressRing(l.progress, tint, Modifier.fillMaxSize(), stroke = 12.dp)
            }
            PetGlyph(
                mood = l.mood,
                body = if (c.isDark) Color(0xFFF4F2FA) else Color.White,
                face = Color(0xFF1C1B22),
                leaf = c.adventure,
                modifier = Modifier.size(132.dp),
            )
            availableUpdate?.let { upd ->
                Row(
                    Modifier
                        .align(Alignment.TopStart)
                        .testTag("update_badge")
                        .clip(RoundedCornerShape(50))
                        .background(c.accent.copy(alpha = if (c.isDark) 0.22f else 0.12f))
                        .clickable(role = Role.Button) {
                            haptics.tick()
                            onOpenUpdate(upd)
                        }
                        .semantics { contentDescription = "发现新版本 ${upd.tag}，点击前往下载" }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Glyphs.ArrowUp,
                        contentDescription = null,
                        tint = c.accent,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "${upd.tag} 新版本",
                        style = AevumType.caption,
                        color = c.accent,
                    )
                }
            }
            Row(
                Modifier
                    .align(Alignment.TopEnd)
                    .clip(RoundedCornerShape(50))
                    .background(c.sunken)
                    .clickable(enabled = !syncing, role = Role.Button) {
                        haptics.tick()
                        syncCooldownUntil = System.currentTimeMillis() + 3_000L
                        onSync()
                    }
                    .semantics { contentDescription = "同步当前状态" }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Glyphs.Refresh,
                    contentDescription = null,
                    tint = if (syncing) c.accent else c.inkMuted,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    if (syncing) "同步中" else "同步",
                    style = AevumType.caption,
                    color = if (syncing) c.accent else c.inkMuted,
                )
            }
        }
        Spacer(Modifier.height(Space.md))
        Column(
            Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            FadingText(l.title, AevumType.hero, c.ink)
            Spacer(Modifier.height(Space.xs))
            FadingText(l.subtitle, AevumType.body, c.inkMuted, maxLines = 2)
            l.acceleratedBadge?.let { badge ->
                Spacer(Modifier.height(Space.xs))
                Row(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(c.accentSoft)
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Glyphs.Bolt, contentDescription = null, tint = c.accent, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(badge, style = AevumType.micro, color = c.accent)
                }
            }
            val story = l.narrative
            val placeholder = story == null && l.narrativePlaceholder != null
            AnimatedVisibility(visible = story != null || placeholder, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Text(
                    if (story != null) "“$story”" else l.narrativePlaceholder.orEmpty(),
                    style = AevumType.caption.copy(fontStyle = androidx.compose.ui.text.font.FontStyle.Italic),
                    color = if (story != null) tint else c.inkFaint,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier = Modifier.padding(top = Space.sm, start = Space.lg, end = Space.lg),
                )
            }
            if (l.countdown != null) {
                Spacer(Modifier.height(Space.md))
                Text(
                    l.countdown,
                    style = AevumType.numeralXL,
                    color = tint,
                    modifier = Modifier.clearAndSetSemantics { contentDescription = l.countdownSpoken ?: l.countdown },
                )
            }
        }
        Spacer(Modifier.height(Space.lg))
        Pulse(snap, now, onDiagnose)
    }
}

/** 心跳行：点亮的点 + “心跳 12 秒前 · 下次 21:40”。没有数据时是骨架。 */
@Composable
private fun Pulse(snap: PetSnapshot, now: Long, onDiagnose: () -> Unit) {
    val c = Aevum.colors
    val hbAge = if (snap.lastHeartbeatAt > 0) now - snap.lastHeartbeatAt else -1L
    val healthy = hbAge in 0 until PetSnapshot.STALE_MS && snap.netBadAt == 0L && !snap.offlineStopped
    val color = when {
        snap.offlineStopped -> c.warning
        !snap.autoOn -> c.rest
        hbAge < 0 -> c.inkFaint
        healthy -> c.success
        else -> c.warning
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .background(c.sunken)
            .padding(horizontal = Space.md, vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PulseDot(color, Modifier.size(8.dp), active = snap.autoOn && !snap.offlineStopped && healthy)
        Spacer(Modifier.width(Space.sm))
        if (snap.autoOn && hbAge < 0) {
            SkeletonLine(width = 140.dp, height = 12.dp)
            Spacer(Modifier.weight(1f))
        } else {
            val text = buildString {
                append(if (hbAge >= 0) "心跳 ${Copy.ago(hbAge)}" else "未收到心跳")
                if (snap.autoOn && snap.nextWakeAt > now) append(" · 下次 ${Copy.clock(snap.nextWakeAt)}")
            }
            Text(text, style = AevumType.label, color = c.inkMuted, modifier = Modifier.weight(1f))
        }
        Text(
            "诊断",
            style = AevumType.label,
            color = c.accent,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .linkClick("打开运行诊断", onDiagnose)
                .padding(horizontal = Space.xs),
        )
    }
}

/** 小号文字链接的可点区域（最小 36dp 高，带水波，读屏读作按钮）。 */
@Composable
private fun Modifier.linkClick(label: String, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    return this
        .clickable(
            interactionSource = source,
            indication = LocalIndication.current,
            role = Role.Button,
            onClickLabel = label,
            onClick = onClick,
        )
        .padding(vertical = 8.dp)
}

// ── 去哪打工（打工优先时显示）────────────────────

/** 内联职业选择：复用设置登记表的 careerOptions/careerSummary/careerNote；写入走 backend.setCareer（JobCatalog.KEY_CAREER）。 */
@Composable
internal fun CareerPicker(backend: io.github.juwanhwang.autoqqpet.ui.data.Backend, version: Int, onChanged: () -> Unit) {
    val c = Aevum.colors
    val haptics = io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics()
    var bump by remember { mutableIntStateOf(0) }
    val key = version + bump
    val options = remember(key) { io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry.careerOptions(backend.prefs) }
    val pinned = remember(key) { backend.prefs.getLong(io.github.juwanhwang.autoqqpet.pet.JobCatalog.KEY_CAREER, 0L).toString() }
    val note = remember(key) { io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry.careerNote(backend.prefs) }
    Column {
        SectionLabel("去哪打工", trailing = {
            Text(io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry.careerSummary(backend.prefs), style = AevumType.label, color = c.inkMuted, maxLines = 1)
        })
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            options.forEach { o ->
                val selected = o.value == pinned
                Box(
                    Modifier.heightIn(min = 40.dp).clip(RoundedCornerShape(50)).background(if (selected) c.accentSoft else c.sunken)
                        .selectable(selected = selected, role = Role.RadioButton, onClick = {
                            haptics.segment(); backend.setCareer(o.value.toLongOrNull() ?: 0L); bump++; onChanged()
                        })
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) { Text(o.label, style = AevumType.label, color = if (selected) c.accent else c.ink, maxLines = 1) }
            }
        }
        if (!note.isNullOrBlank()) {
            Spacer(Modifier.height(Space.xs))
            Text(note, style = AevumType.caption, color = c.inkMuted, modifier = Modifier.padding(horizontal = Space.xs))
        }
    }
}

// ── 提醒条 ───────────────────────────────────────

/**
 * 一条提醒的样子与去向。[alertId] 非空 = 可划掉（后端提醒用 id + 事件键；旧文本提醒为 "legacy"）；
 * 模块未启用/失联/请求回不来是实时状态，不是提醒，不给划掉。
 */
private data class AlertLook(
    val glyph: ImageVector,
    val tint: Color,
    val title: String,
    val body: String,
    val buttons: List<AlertActions.Btn>,
    val alertId: String? = null,
    val incident: String = "",
)

internal fun careerAlertTitle(text: String): String = when {
    text.contains("自动切换") -> "开职业完成 · 已自动切换"
    text.contains("被拒") || text.contains("拒绝") -> "职业自动解锁受阻"
    text.contains("手动解锁") || text.contains("等待解锁") -> "开职业等待手动解锁"
    text.contains("上限") -> "职业自动解锁受上限暂停"
    text.contains("达成") || text.contains("已全部解锁") || text.contains("万象宗师已解锁") || text.contains("仅提醒") -> "开职业目标已达成"
    else -> "开职业进度提醒"
}

private fun alertTitle(id: String, text: String = ""): String = when (id) {
    "recall" -> "该召回了"
    "care_blocked" -> "照顾被服务器拒了"
    "fee" -> "学费不够"
    "idle" -> "现在没事可做"
    "pay_tired" -> "宠物今天累了"
    "mail" -> "信箱有东西要手动领"
    "spark" -> "火花快清零了"
    "spark_tonight" -> "今晚火花会熄"
    "career_done" -> careerAlertTitle(text)
    "rank_done" -> when {
        text.contains("金币不足") -> "冲榜金币不足"
        text.contains("自动切换") -> "冲榜已定榜 · 已自动切换"
        else -> "本周冲榜已定榜"
    }
    "card_done" -> when {
        text.contains("自动切换") -> "纪念册已集齐 · 已自动切换"
        else -> "纪念册已集齐"
    }
    else -> "需要你看一眼"
}

private fun alertGlyph(id: String): ImageVector = when (id) {
    "care_blocked", "fee", "idle" -> Glyphs.Warning
    "pay_tired" -> Glyphs.Moon
    "spark", "spark_tonight" -> Glyphs.Flame
    "career_done", "rank_done", "card_done" -> Glyphs.Sparkle
    "recall" -> Glyphs.Users
    else -> Glyphs.Bell
}

private fun pickAlert(snap: PetSnapshot, dismissed: Set<String>, c: AevumColors): AlertLook? {
    if (snap.phase == Phase.MODULE_OFF) return AlertLook(
        Glyphs.Warning, c.danger, "模块未启用", "QQ 里没有加载 Autoqqpet，托管不会生效。",
        listOf(AlertActions.Btn("怎么启用", AlertActions.Act.MODULE_HELP)),
    )
    val full = snap.full
    val top = full?.alerts?.firstOrNull { AlertActions.key(it.id, it.incident) !in dismissed }
    if (top != null) return AlertLook(
        alertGlyph(top.id),
        if (top.level == io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot.Level.ACTION) c.care else c.accent,
        alertTitle(top.id, top.text), top.text, AlertActions.forId(top.id), top.id, top.incident,
    )
    // 旧后端（没有完整快照）才看那一行 alert 文本；新后端的同一条已经在上面的列表里
    if (full == null && snap.alert.isNotBlank() && AlertActions.legacyKey(snap.alert) !in dismissed) return AlertLook(
        Glyphs.Bell, c.care,
        when {
            snap.alert.contains("雇佣") -> "疑似被好友雇佣"
            snap.alert.contains("疲劳") -> "宠物今天累了"
            else -> "需要你看一眼"
        },
        snap.alert, AlertActions.forLegacy(snap.alert), "legacy", AlertActions.legacyKey(snap.alert),
    )
    return when (snap.phase) {
        Phase.LOST -> AlertLook(
            Glyphs.SignalOff, c.warning, "QQ 失联", "常驻失联多半是系统省电冻结了 QQ：把 QQ 的电池设为“不受限制”。",
            listOf(AlertActions.Btn("去诊断", AlertActions.Act.DIAGNOSE)),
        )
        Phase.OFFLINE -> if (snap.offlineStopped || !snap.autoOn) {
            AlertLook(
                Glyphs.SignalOff, c.warning, "已掉线停机", "QQ 连续无响应或已掉线，托管已自动停止。检查 QQ 在线状态后重新开启即可。",
                listOf(AlertActions.Btn("去诊断", AlertActions.Act.DIAGNOSE)),
            )
        } else {
            AlertLook(
                Glyphs.SignalOff, c.warning, "请求回不来", "QQ 进程在，但宠物请求连续超时。通常会自己恢复。",
                listOf(AlertActions.Btn("去诊断", AlertActions.Act.DIAGNOSE)),
            )
        }
        else -> null
    }
}

@Composable
private fun AlertStrip(
    snap: PetSnapshot,
    dismissed: Set<String>,
    onAct: (AlertActions.Btn, String?, String) -> Unit,
) {
    val c = Aevum.colors
    val a = pickAlert(snap, dismissed, c)
    AnimatedVisibility(visible = a != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        if (a != null) {
            Row(
                Modifier
                    .testTag("alert_strip")
                    .fillMaxWidth()
                    .padding(top = Space.md)
                    .clip(RoundedCornerShape(Radius.lg))
                    .background(a.tint.copy(alpha = 0.10f))
                    .border(BorderStroke(1.dp, a.tint.copy(alpha = 0.25f)), RoundedCornerShape(Radius.lg))
                    .padding(start = Space.lg, top = Space.lg, bottom = Space.md, end = Space.sm)
                    .semantics(mergeDescendants = false) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.Top,
            ) {
                Icon(a.glyph, null, tint = a.tint, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(Space.md))
                Column(Modifier.weight(1f)) {
                    Text(a.title, style = AevumType.bodyStrong, color = c.ink)
                    Spacer(Modifier.height(2.dp))
                    Text(a.body, style = AevumType.caption, color = c.inkMuted)
                    Spacer(Modifier.height(Space.xs))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.lg), verticalAlignment = Alignment.CenterVertically) {
                        a.buttons.forEachIndexed { i, b ->
                            val primary = i == 0
                            Text(
                                if (primary && b.act != AlertActions.Act.DISMISS) b.label + " ›" else b.label,
                                style = AevumType.label,
                                color = if (primary) a.tint else c.inkMuted,
                                modifier = Modifier.linkClick(b.label) { onAct(b, a.alertId, a.incident) },
                            )
                        }
                    }
                }
                if (a.alertId != null && !AlertActions.hasDismiss(a.buttons)) {
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(50))
                            .clickable(role = Role.Button, onClickLabel = "划掉这条提醒") {
                                onAct(AlertActions.Btn("划掉", AlertActions.Act.DISMISS), a.alertId, a.incident)
                            }
                            .semantics { contentDescription = "划掉这条提醒" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Glyphs.Close, null, tint = c.inkMuted, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

// ── 数值 ─────────────────────────────────────────

@Composable
private fun Metrics(snap: PetSnapshot, now: Long) {
    val c = Aevum.colors
    val metrics = HeartbeatFields.metrics
    val any = metrics.any { HeartbeatFields.number(snap.heartbeat, it) != null }
    Column {
        SectionLabel("宠物", trailing = {
            if (any && snap.heartbeatAt > 0) Text(Copy.ago(now - snap.heartbeatAt), style = AevumType.label, color = c.inkMuted)
        })
        // 两列网格（LazyColumn 里不嵌套懒网格，直接按行排）
        metrics.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(bottom = Space.sm), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                row.forEach { m ->
                    MetricTile(m, HeartbeatFields.number(snap.heartbeat, m), waiting = !any, modifier = Modifier.weight(1f))
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        if (!any) {
            Text(
                "数值随 QQ 的心跳上报，收到后显示在这里。",
                style = AevumType.caption, color = c.inkMuted,
                modifier = Modifier.padding(horizontal = Space.xs),
            )
        }
    }
}

@Composable
private fun MetricTile(m: HeartbeatFields.Metric, value: Double?, waiting: Boolean, modifier: Modifier) {
    val c = Aevum.colors
    val tint = when (m.key) {
        "hunger" -> c.work
        "clean" -> c.adventure
        "feel" -> c.care
        "gold" -> c.warning
        else -> c.accent
    }
    Column(
        modifier
            .clip(RoundedCornerShape(Radius.lg))
            .background(c.surface)
            .border(BorderStroke(1.dp, c.line), RoundedCornerShape(Radius.lg))
            .padding(Space.lg)
            .semantics(mergeDescendants = true) {
                contentDescription = m.label + "，" + (value?.let { fmt(it) + m.unit } ?: "暂无数据")
            },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(m.glyph, null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(m.label, style = AevumType.label, color = c.inkMuted)
        }
        Spacer(Modifier.height(Space.sm))
        if (value == null && waiting) {
            Box(Modifier.width(56.dp).height(24.dp).shimmer())
        } else {
            RollingNumber(value?.roundToLong(), AevumType.numeral, c.ink, suffix = if (value != null) m.unit else "")
        }
        val max = m.max
        if (max != null) {
            Spacer(Modifier.height(Space.sm))
            val f = ((value ?: 0.0) / max).toFloat().coerceIn(0f, 1f)
            val anim by animateFloatIn(f, label = "meter")
            Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)).background(c.sunken)) {
                Box(Modifier.fillMaxWidth(anim).height(4.dp).clip(RoundedCornerShape(50)).background(tint))
            }
        }
    }
}

private fun fmt(d: Double): String = if (d % 1.0 == 0.0) d.toLong().toString() else "%.1f".format(d)

// ── 今天 ─────────────────────────────────────────

@Composable
private fun Today(snap: PetSnapshot) {
    val c = Aevum.colors
    val t = snap.today
    Column(Modifier.testTag("today")) {
        SectionLabel("今天", trailing = {
            if (t?.tired == true) Pill("学工已疲劳", c.care, glyph = Glyphs.Moon)
        })
        AevumCard(contentPadding = PaddingValues(Space.lg)) {
            Row(Modifier.fillMaxWidth()) {
                CountCell("学习", t?.study, c.study, Glyphs.Book, Modifier.weight(1f))
                CountCell("打工", t?.work, c.work, Glyphs.Briefcase, Modifier.weight(1f))
                CountCell("冒险", t?.adventure, c.adventure, Glyphs.Compass, Modifier.weight(1f))
            }
            Spacer(Modifier.height(Space.lg))
            // 只算已完成：次数与时长同源。某一类次数为 0 且时长为 0 → 不显示它的时长，构成条也不画
            val swSec = t?.let { if (it.studyWorkSec >= 0) it.studyWorkSec else it.studyWorkMinutes * 60 } ?: 0
            val advSec = t?.let { if (it.adventureSec >= 0) it.adventureSec else it.adventureMinutes * 60 } ?: 0
            val hiredWork = t?.hiredWork ?: 0
            val hiredSec = t?.hiredSec ?: 0
            val swShown = t != null && (t.study + t.work > 0 || swSec > 0)
            val advShown = t != null && (t.adventure > 0 || advSec > 0)
            val hiredShown = t != null && (hiredWork > 0 || hiredSec > 0)
            if (t == null) {
                Text("今天的数据还没同步过来", style = AevumType.label, color = c.inkMuted)
            } else if (!swShown && !advShown && !hiredShown) {
                Text("今天还没有完成的任务", style = AevumType.label, color = c.inkMuted)
            } else {
                if (swShown || advShown) {
                    val sw = if (swShown) swSec.toFloat() else 0f
                    val adv = if (advShown) advSec.toFloat() else 0f
                    val total = (sw + adv).coerceAtLeast(1f)
                    Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(50)).background(c.sunken)) {
                        if (sw > 0f) Box(Modifier.weight(sw / total).fillMaxSize().background(c.accent))
                        if (adv > 0f) Box(Modifier.weight(adv / total).fillMaxSize().background(c.adventure))
                    }
                    Spacer(Modifier.height(Space.sm))
                    Row(Modifier.fillMaxWidth()) {
                        if (swShown) Text("学工 ${Copy.durationSec(swSec)}", style = AevumType.label, color = c.inkMuted, modifier = Modifier.weight(1f))
                        else Spacer(Modifier.weight(1f))
                        if (advShown) Text("冒险 ${Copy.durationSec(advSec)}", style = AevumType.label, color = c.inkMuted)
                    }
                }
                if (hiredShown) {
                    if (swShown || advShown) Spacer(Modifier.height(Space.xs))
                    val hiredText = buildString {
                        append("被雇佣")
                        if (hiredWork > 0) append(" ${hiredWork} 次")
                        if (hiredSec > 0) append(" · ${Copy.durationSec(hiredSec)} / 4小时")
                        append("（独立上限，不计入自家学工疲劳）")
                    }
                    Text(hiredText, style = AevumType.caption, color = c.inkMuted)
                }
            }
        }
    }
}

@Composable
private fun CountCell(label: String, value: Int?, tint: Color, glyph: ImageVector, modifier: Modifier) {
    val c = Aevum.colors
    Column(
        modifier.semantics(mergeDescendants = true) { contentDescription = "$label ${value ?: 0} 次" },
        horizontalAlignment = Alignment.Start,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(glyph, null, tint = tint, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
            Text(label, style = AevumType.label, color = c.inkMuted)
        }
        Spacer(Modifier.height(Space.xs))
        Row(verticalAlignment = Alignment.Bottom) {
            RollingNumber(value?.toLong(), AevumType.numeral, c.ink)
            Spacer(Modifier.width(3.dp))
            Text("次", style = AevumType.caption, color = c.inkMuted, modifier = Modifier.padding(bottom = 3.dp))
        }
    }
}

// ── 时间线 ───────────────────────────────────────

@Composable
private fun Timeline(snap: PetSnapshot, now: Long) {
    val c = Aevum.colors
    val entries = snap.timeline.filter { !it.duplicate }.asReversed()
    val groups = io.github.juwanhwang.autoqqpet.ui.data.groupTimeline(entries)
    Column {
        SectionLabel("时间线")
        AevumCard(contentPadding = PaddingValues(vertical = Space.sm)) {
            if (groups.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = Space.xl),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    PetGlyph(PetMood.SLEEP, body = c.sunken, face = c.inkMuted, leaf = c.inkFaint, modifier = Modifier.size(84.dp))
                    Spacer(Modifier.height(Space.md))
                    Text("今天还没开工", style = AevumType.bodyStrong, color = c.ink)
                    Text("开工后每一件事都会记在这里。", style = AevumType.caption, color = c.inkMuted)
                }
            } else {
                groups.take(30).forEachIndexed { i, g ->
                    TimelineRow(g, live = i == 0 && g.head.at + g.head.seconds * 1000L > now, last = i == groups.size.coerceAtMost(30) - 1)
                }
                val shown = groups.take(30).sumOf { it.count }
                if (entries.size > shown) {
                    Text(
                        "还有 ${entries.size - shown} 条更早的记录",
                        style = AevumType.caption, color = c.inkMuted,
                        modifier = Modifier.padding(horizontal = Space.lg, vertical = Space.sm),
                    )
                }
            }
        }
    }
}

@Composable
private fun TimelineRow(g: io.github.juwanhwang.autoqqpet.ui.data.TimelineGroup, live: Boolean, last: Boolean) {
    val e = g.head
    val c = Aevum.colors
    val tint = when (e.kind) {
        TaskKind.STUDY -> c.study
        TaskKind.WORK -> c.work
        TaskKind.ADVENTURE -> c.adventure
        TaskKind.CARE -> c.care
        TaskKind.REST -> c.rest
    }
    val glyph = when (e.kind) {
        TaskKind.STUDY -> Glyphs.Book
        TaskKind.WORK -> Glyphs.Briefcase
        TaskKind.ADVENTURE -> Glyphs.Compass
        TaskKind.CARE -> Glyphs.Heart
        TaskKind.REST -> Glyphs.Moon
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.lg)
            .semantics(mergeDescendants = true) {
                contentDescription = "${e.clock} ${Copy.kindLabel(e.kind)} " +
                    (if (g.merged) "共 ${g.count} 次，合计 ${Copy.durationSecExact(g.totalSeconds)}" else Copy.durationSecExact(e.seconds)) +
                    if (live) "，进行中" else ""
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(e.clock, style = AevumType.label, color = c.inkMuted, modifier = Modifier.width(48.dp))
        Box(Modifier.width(36.dp), contentAlignment = Alignment.Center) {
            // 竖向连接线
            if (!last) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(top = 30.dp)
                        .width(1.5.dp)
                        .height(28.dp)
                        .background(c.line),
                )
            }
            GlyphBadge(glyph, tint, size = 30.dp)
        }
        Spacer(Modifier.width(Space.sm))
        Column(Modifier.weight(1f).padding(vertical = Space.md)) {
            Text(Copy.kindLabel(e.kind), style = AevumType.bodyStrong, color = c.ink)
            Text(
                if (g.merged) "共 ${g.count} 次 · 合计 ${Copy.durationSecExact(g.totalSeconds)}" else Copy.durationSecExact(e.seconds),
                style = AevumType.caption, color = c.inkMuted,
            )
        }
        if (live) Pill("进行中", tint, dot = true)
    }
}

/**
 * 识别「App 已装新版，但 QQ 进程里仍在跑旧版模块」：
 * 仅在收到新鲜快照且 QQ 进程有效（pid > 0）时判定，避免未连接或测试夹具误报。
 */
internal fun hostVersionMismatchHint(
    snap: PetSnapshot,
    now: Long,
    appVersionName: String = BuildConfig.VERSION_NAME,
    appVersionCode: Int = BuildConfig.VERSION_CODE,
): String? {
    val full = snap.full ?: return null
    if (full.at <= 0L || now - full.at > PetSnapshot.STALE_MS) return null
    val h = full.health
    if (h.pid <= 0) return null
    return when {
        h.modCode > 0 && h.modCode != appVersionCode -> {
            val oldVer = h.modVersion?.takeIf { it.isNotBlank() }?.let { " v$it" } ?: ""
            "QQ 仍在运行旧版$oldVer，点此重启使 v$appVersionName 生效"
        }
        h.modCode == 0 -> "QQ 仍在运行旧版模块，点此重启使 v$appVersionName 生效"
        else -> null
    }
}

/** 首页「强制重启 QQ」快捷条：位于顶部状态卡片下方、「托管中」开关正上方。 */
@Composable
private fun ForceRestartQQBar(
    busy: Boolean,
    mismatchHint: String?,
    onClick: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val warn = mismatchHint != null
    val tint = if (warn) c.warning else c.accent
    val bg = if (warn) c.warning.copy(alpha = if (c.isDark) 0.16f else 0.10f) else c.surface
    val borderColor = if (warn) c.warning.copy(alpha = 0.35f) else c.line
    val isClone = io.github.juwanhwang.autoqqpet.store.UserSpace.isCloneUser()
    val qqLabel = if (isClone) "分身 QQ" else "QQ"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_force_restart_qq")
            .clip(RoundedCornerShape(Radius.lg))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(Radius.lg))
            .clickable(
                enabled = !busy,
                role = Role.Button,
                onClickLabel = "强制重启 $qqLabel",
                onClick = { haptics.tick(); onClick() },
            )
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphBadge(Glyphs.Refresh, tint, size = 34.dp)
        Spacer(Modifier.width(Space.md))
        Column(Modifier.weight(1f)) {
            Text(
                if (busy) "正在强制重启 $qqLabel…" else "强制重启 $qqLabel",
                style = AevumType.bodyStrong,
                color = c.ink,
            )
            Text(
                mismatchHint ?: "更新模块或状态异常时一键强停并重开 QQ",
                style = AevumType.caption,
                color = if (warn) c.warning else c.inkMuted,
            )
        }
        Spacer(Modifier.width(Space.sm))
        Pill(if (busy) "处理中" else "重启", tint)
    }
}

/**
 * 首页「疲劳后动作」快捷卡片：挂在「怎么干活」卡片区下方（冲榜与手动【纪念册】模式隐藏，优先级仅低于冲榜与手动纪念册）。
 * 支持双阈值独立配置：
 * - **到达 8h 疲劳线**（满 8 小时，进入轻度疲劳）：`none` 跟随 / `study_unfinished` 补未结课 / `collect_cards` 刷纪念册 / `adventure` 去冒险；
 * - **到达 12h 重度疲劳线**（满 12 小时，进入一折重度疲劳）：`none` 延续 / `study_unfinished` 补未结课 / `collect_cards` 刷纪念册 / `adventure` 去冒险。
 */
@Composable
private fun FatiguePostActionCard(
    snap: PetSnapshot,
    dataVersion: Int,
    backend: Backend,
    onSelectAction8h: (String) -> Unit,
    onSelectAction12h: (String) -> Unit,
    onSelectAttr: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    val c = Aevum.colors
    val reduced = reducedMotion
    val action8 = snap.fatigueAction.ifBlank { "none" }
    val action12 = snap.heavyFatigueAction.ifBlank { "none" }
    val enabled = action8 != "none" || action12 != "none"
    val needsStudyAttr = action8 == "study_unfinished" || action12 == "study_unfinished"
    val needsCards = action8 == "collect_cards" || action12 == "collect_cards"
    val needsAdvHint = action8 == "adventure" || action12 == "adventure"
    val todayMin = snap.today?.planningStudyWorkMinutes ?: snap.today?.studyWorkMinutes ?: 0
    val isHeavyNow = todayMin >= io.github.juwanhwang.autoqqpet.optimizer.HEAVY_FATIGUE_CAP_MIN
    val isTiredNow = isHeavyNow || snap.today?.tired == true || todayMin >= io.github.juwanhwang.autoqqpet.optimizer.FATIGUE_CAP_MIN
    val statusBadge = when {
        !enabled -> null
        isHeavyNow -> "已达 12h 重度疲劳"
        isTiredNow -> if (action12 != "none") "已疲劳 · ${Copy.duration(todayMin)}/12h" else "已疲劳 · 接管中"
        todayMin > 0 -> "今日 ${Copy.duration(todayMin)} / 8h·12h"
        else -> "8h / 12h 自动接管"
    }
    Column {
        SectionLabel(
            "疲劳后动作",
            trailing = {
                statusBadge?.let {
                    Text(it, style = AevumType.label, color = if (isTiredNow) c.accent else c.inkMuted)
                }
            },
        )
        AevumCard(contentPadding = PaddingValues(Space.lg)) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Glyphs.Moon, null, tint = if (isTiredNow && !isHeavyNow) c.accent else c.inkMuted, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text("到达 8h 疲劳线", style = AevumType.label, color = c.ink, modifier = Modifier.weight(1f))
                Text("进入轻度疲劳", style = AevumType.caption, color = c.inkMuted)
            }
            SegmentedPicker(
                options = listOf(
                    SegmentOption("none", "跟随"),
                    SegmentOption("study_unfinished", "补未结课"),
                    SegmentOption("collect_cards", "刷纪念册"),
                    SegmentOption("adventure", "去冒险"),
                ),
                selectedKey = action8,
                onSelect = onSelectAction8h,
                contentDescription = "到达 8h 疲劳线后动作",
            )

            Spacer(Modifier.height(Space.md))
            Row(
                Modifier.fillMaxWidth().padding(bottom = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Glyphs.Moon, null, tint = if (isHeavyNow) c.accent else c.inkMuted, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text("到达 12h 重度疲劳线", style = AevumType.label, color = c.ink, modifier = Modifier.weight(1f))
                Text("进入一折时段", style = AevumType.caption, color = c.inkMuted)
            }
            SegmentedPicker(
                options = listOf(
                    SegmentOption("none", "延续"),
                    SegmentOption("study_unfinished", "补未结课"),
                    SegmentOption("collect_cards", "刷纪念册"),
                    SegmentOption("adventure", "去冒险"),
                ),
                selectedKey = action12,
                onSelect = onSelectAction12h,
                contentDescription = "到达 12h 重度疲劳线后动作",
            )

            if (!enabled) {
                Spacer(Modifier.height(Space.xs))
                Text(
                    "可分别设置学工满 8 小时（轻度疲劳）与满 12 小时（一折重度疲劳）后的自动接管动作；12h 选「延续」则保持 8h 或原模式不变。",
                    style = AevumType.caption,
                    color = c.inkMuted,
                    modifier = Modifier.padding(horizontal = Space.xs),
                )
            } else if (needsAdvHint && !needsStudyAttr && !needsCards) {
                Spacer(Modifier.height(Space.xs))
                val advName = snap.autoAdvName.ifBlank { snap.advOnlyName }
                val advNote = if (advName.isNotBlank()) "优先刷「$advName」" else "自动选时薪最高冒险"
                Text(
                    "达到对应疲劳线后自动改刷冒险（$advNote，不受疲劳打折，受每日上限与不跨 0 点保护）。",
                    style = AevumType.caption,
                    color = c.inkMuted,
                    modifier = Modifier.padding(horizontal = Space.xs),
                )
            }

            AnimatedVisibility(
                visible = needsStudyAttr,
                enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
            ) {
                Column {
                    Spacer(Modifier.height(Space.md))
                    Text(
                        "补修课程属性",
                        style = AevumType.label,
                        color = c.inkMuted,
                        modifier = Modifier.padding(bottom = Space.xs),
                    )
                    val attrOptions = listOf(
                        SegmentOption("auto", "自动"),
                        SegmentOption("力量", "力量"),
                        SegmentOption("智力", "智力"),
                        SegmentOption("魅力", "魅力"),
                    )
                    SegmentedPicker(
                        options = attrOptions,
                        selectedKey = snap.fatigueStudyAttr.ifBlank { "auto" },
                        onSelect = { onSelectAttr(it) },
                        contentDescription = "疲劳后补修课程属性",
                    )
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        when (snap.fatigueStudyAttr) {
                            "力量", "智力", "魅力" -> "仅补修「${snap.fatigueStudyAttr}」属性中尚未结课（有结课奖励）的课程，优先差 1 节结课的短课"
                            else -> "自动：只要是尚未结课、还有结课属性奖励的课程（力/智/魅）都会自动补修，优先差 1 节结课的短课"
                        },
                        style = AevumType.caption,
                        color = c.inkMuted,
                        modifier = Modifier.padding(horizontal = Space.xs),
                    )
                }
            }
            AnimatedVisibility(
                visible = needsCards,
                enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
            ) {
                FatigueCardQuickConfig(
                    snap = snap,
                    dataVersion = dataVersion,
                    backend = backend,
                    onRefresh = onRefresh,
                )
            }
        }
    }
}

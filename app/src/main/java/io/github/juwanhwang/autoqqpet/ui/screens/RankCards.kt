package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.optimizer.RankPlanner
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumSwitch
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.components.FadingText
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.components.Hairline
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.SegmentOption
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedPicker
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.RankSnap
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.reducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

/**
 * 主页「冲榜」展开面板：
 *  - 零复杂配置：选「工分榜 / 学分榜」即开冲，所有 24h 防中断、秒召回防被雇、周日跨零点卡分与尾盘停单定榜全部自动接管；
 *  - 退出冲榜后，用户原有日常设置原封不动恢复。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RankModePanel(
    snap: PetSnapshot,
    now: Long,
    dataVersion: Int,
    backend: Backend,
    onRefresh: () -> Unit,
    onShowDialog: (DialogSpec) -> Unit = {},
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val reduced = reducedMotion
    val rank = snap.rank

    Column {
        // 1. 冲榜赛道（工分榜 / 学分榜）
        SectionLabel("冲榜赛道")
        SegmentedPicker(
            options = Copy.rankTracks.map { SegmentOption(it.key, it.label) },
            selectedKey = snap.rankTrack,
            onSelect = { backend.setRankTrack(it); onRefresh() },
            contentDescription = "冲榜赛道",
        )
        Spacer(Modifier.height(Space.xs))
        FadingText(
            Copy.rankTracks.firstOrNull { it.key == snap.rankTrack }?.detail.orEmpty(),
            AevumType.caption,
            c.inkMuted,
            modifier = Modifier.padding(horizontal = Space.xs),
        )

        // 2. 赛道偏好（工分榜可选职业，默认自动最高工分；学分榜可选属性）
        AnimatedVisibility(
            visible = snap.rankTrack == "work",
            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
        ) {
            Column {
                Spacer(Modifier.height(Space.sm))
                CareerPicker(backend, dataVersion) { onRefresh() }
            }
        }
        AnimatedVisibility(
            visible = snap.rankTrack == "study",
            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
        ) {
            Column {
                Spacer(Modifier.height(Space.sm))
                SectionLabel("练什么")
                SegmentedPicker(
                    options = Copy.attrs.map { SegmentOption(it, it) },
                    selectedKey = snap.attr,
                    onSelect = { backend.setAttr(it); onRefresh() },
                    contentDescription = "学分冲榜要练的属性",
                )
            }
        }

        // 3. 实时冲榜进度卡
        if (rank != null) {
            Spacer(Modifier.height(Space.md))
            RankProgressCard(rank = rank, now = now)
        }

        // 4. 自动接管的冲榜护栏（只读摘要，退出冲榜自动恢复日常配置）
        Spacer(Modifier.height(Space.md))
        SectionLabel("已自动开启冲榜护栏", trailing = {
            Text("退出后恢复原设置", style = AevumType.caption, color = c.inkMuted)
        })
        AevumCard(contentPadding = PaddingValues(Space.md)) {
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                GuardrailLine("24h 连轴冲刺", "自动无视停课线、息屏暂停与夜间暂停")
                GuardrailLine("防被雇秒召回", "被好友雇佣立刻召回，且自动暂停主动雇人")
                GuardrailLine(
                    if (snap.rankTurboOn) "极致冲榜已开启" else "紧凑节奏加成",
                    if (snap.rankTurboOn) "1.2 秒缓冲、强力唤醒、90s 静默禁区与杂事后置，每轮衔接约 3~5 秒"
                    else "零任务间隔、2 秒结算缓冲，自动用加成道具",
                )
                GuardrailLine("日常杂事照常", "保留喂食洗澡、福袋、踩一踩、摸好友与签到")
            }
        }

        // 5. 定榜后自动切换为
        Spacer(Modifier.height(Space.md))
        SectionLabel("周日 22:00 定榜，22:01 执行")
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Copy.rankAfterDoneOptions.forEach { opt ->
                val selected = snap.rankAfterDone == opt.key
                val label = Copy.rankAfterDoneLabel(opt.key, snap.rankPrevMode)
                Box(
                    Modifier
                        .heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) c.accentSoft else c.sunken)
                        .border(
                            BorderStroke(1.dp, if (selected) c.accent.copy(alpha = 0.45f) else c.line),
                            RoundedCornerShape(50),
                        )
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = {
                                if (!selected) {
                                    haptics.segment()
                                    backend.setRankAfterDone(opt.key)
                                    onRefresh()
                                }
                            },
                        )
                        .padding(horizontal = 13.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        style = AevumType.label,
                        color = if (selected) c.accent else c.ink,
                        maxLines = 1,
                    )
                }
            }
        }

        // 6. 可选：冲榜期间是否打 PK（默认关）+ 极致冲榜（默认关，风险自担）
        Spacer(Modifier.height(Space.md))
        AevumCard(contentPadding = PaddingValues(0.dp)) {
            val pkSource = remember { MutableInteractionSource() }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 58.dp)
                    .toggleable(
                        value = snap.rankPkOn,
                        interactionSource = pkSource,
                        indication = LocalIndication.current,
                        role = Role.Switch,
                        onValueChange = { on ->
                            if (on) haptics.toggleOn() else haptics.toggleOff()
                            backend.setRankPkOn(on)
                            onRefresh()
                        },
                    )
                    .padding(horizontal = Space.lg, vertical = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("冲榜期间顺便打 PK", style = AevumType.bodyStrong, color = c.ink)
                    Text(
                        "默认关闭以防干扰冲榜节奏；开启后按设置中的每日 PK 规则自动穿插",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
                Spacer(Modifier.width(Space.sm))
                AevumSwitch(snap.rankPkOn)
            }
            Hairline(inset = Space.lg)
            val turboSource = remember { MutableInteractionSource() }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .toggleable(
                        value = snap.rankTurboOn,
                        interactionSource = turboSource,
                        indication = LocalIndication.current,
                        role = Role.Switch,
                        onValueChange = { on ->
                            if (on) {
                                haptics.tick()
                                onShowDialog(
                                    DialogSpec(
                                        title = "开启极致冲榜？",
                                        message = "开启后将启用全部冲榜速度专项优化，每轮衔接压缩至约 3～5 秒：\n" +
                                            "• 1.2 秒结算缓冲、强力闹钟唤醒与最后 10 分钟 Doze 配额保护\n" +
                                            "• 结算前 90 秒禁跑杂事/PK，空闲衔接跳过杂事与历史同步（延至新单启动后执行）\n" +
                                            "• 合并照顾并精简读包、跳过结算广告（可事后在历史广告补领）\n\n" +
                                            "⚠️ 风险提示：极致缩短衔接间隔与连续紧凑发包可能提高触发账号风控或异常限制的概率，开启风险请自行判断并承担。",
                                        confirm = "我已知晓，开启",
                                        dismiss = "暂不开启",
                                        danger = true,
                                        onConfirm = {
                                            haptics.toggleOn()
                                            backend.setRankTurboOn(true)
                                            onRefresh()
                                        },
                                    ),
                                )
                            } else {
                                haptics.toggleOff()
                                backend.setRankTurboOn(false)
                                onRefresh()
                            }
                        },
                    )
                    .padding(horizontal = Space.lg, vertical = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("极致冲榜", style = AevumType.bodyStrong, color = c.ink)
                    Text(
                        "默认关闭。每轮衔接压至 3~5s（1.2s 缓冲/强力唤醒/90s 禁区/杂事后置/跳结算广告），开启风险自担",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
                Spacer(Modifier.width(Space.sm))
                AevumSwitch(snap.rankTurboOn)
            }
        }

        // 7. 到点定时自动切回（适合临时冲一阵子、到点静默切回日常模式）
        Spacer(Modifier.height(Space.md))
        ModeReturnCard(
            snap = snap,
            now = now,
            currentMode = "rank",
            defaultTarget = snap.rankPrevMode.takeIf { it.isNotBlank() && it != "rank" } ?: "preset",
            backend = backend,
            onRefresh = onRefresh,
        )
    }
}

/**
 * 冲榜 / 自定义排班共用的「到点自动切回」卡片：
 * 到达设定时刻后静默切回目标模式（不发额外通知），手动切离当前模式时自动取消。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModeReturnCard(
    snap: PetSnapshot,
    now: Long,
    currentMode: String,
    defaultTarget: String = "preset",
    backend: Backend,
    onRefresh: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val active = snap.modeReturnAt > now &&
        snap.modeReturnTo.isNotBlank() &&
        snap.modeReturnTo != currentMode &&
        (snap.modeReturnFrom.isBlank() || snap.modeReturnFrom == currentMode)
    val chosenTarget = if (active) snap.modeReturnTo else defaultTarget.takeIf { it != currentMode } ?: "preset"

    val targetOptions = remember(currentMode) {
        listOf("preset" to "最优排班", "auto" to "最优调度", "career" to "开职业", "only" to "只冒险")
            .filter { it.first != currentMode }
    }

    SectionLabel("到点自动切回", trailing = {
        if (active) Pill("${formatReturnClock(snap.modeReturnAt, now)} 切回", c.accent)
        else Text("可选", style = AevumType.caption, color = c.inkMuted)
    })
    AevumCard(contentPadding = PaddingValues(Space.md)) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(
                if (active) {
                    "将于 ${formatReturnClock(snap.modeReturnAt, now)} 自动切回「${Copy.modeLabel(chosenTarget)}」（静默切换，不发额外通知）"
                } else {
                    "适合临时切过来跑一段时间，到点自动切回日常模式（默认不定时）"
                },
                style = AevumType.caption,
                color = if (active) c.ink else c.inkMuted,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                val presets = listOf(
                    "off" to "不定时",
                    "2h" to "2 小时后",
                    "6h" to "6 小时后",
                    "22:00" to "今日 22:00",
                    "00:00" to "明日 00:00",
                )
                presets.forEach { (key, label) ->
                    val isOffChip = key == "off"
                    val selected = isOffChip && !active
                    Box(
                        Modifier
                            .heightIn(min = 34.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (selected) c.accentSoft else c.sunken)
                            .border(
                                BorderStroke(1.dp, if (selected) c.accent.copy(alpha = 0.45f) else c.line),
                                RoundedCornerShape(50),
                            )
                            .selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = {
                                    haptics.segment()
                                    if (isOffChip) {
                                        backend.clearModeReturn()
                                    } else {
                                        val at = computeModeReturnAt(key, System.currentTimeMillis())
                                        backend.setModeReturn(at, chosenTarget, currentMode)
                                    }
                                    onRefresh()
                                },
                            )
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, style = AevumType.caption, color = if (selected) c.accent else c.ink)
                    }
                }
            }
            if (active) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    Text("切回为：", style = AevumType.micro, color = c.inkMuted)
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(Space.xs),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        targetOptions.forEach { (key, label) ->
                            val sel = chosenTarget == key
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (sel) c.accentSoft else c.sunken)
                                    .border(
                                        BorderStroke(1.dp, if (sel) c.accent.copy(alpha = 0.45f) else c.line),
                                        RoundedCornerShape(50),
                                    )
                                    .selectable(selected = sel, role = Role.RadioButton) {
                                        if (!sel) {
                                            haptics.segment()
                                            backend.setModeReturn(snap.modeReturnAt, key, currentMode)
                                            onRefresh()
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(label, style = AevumType.micro, color = if (sel) c.accent else c.ink)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun computeModeReturnAt(presetKey: String, nowMs: Long): Long {
    val zone = java.time.ZoneId.systemDefault()
    val nowDt = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
    return when (presetKey) {
        "2h" -> nowMs + 2L * 3600_000L
        "6h" -> nowMs + 6L * 3600_000L
        "22:00" -> {
            val today22 = nowDt.toLocalDate().atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
            if (today22 > nowMs + 60_000L) today22
            else nowDt.toLocalDate().plusDays(1).atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
        }
        "00:00" -> nowDt.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        else -> 0L
    }
}

private fun formatReturnClock(atMs: Long, nowMs: Long): String {
    val zone = java.time.ZoneId.systemDefault()
    val today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val targetDate = java.time.Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate()
    val clock = Copy.clock(atMs)
    return if (targetDate.isAfter(today)) "明日 $clock" else "今日 $clock"
}

@Composable
private fun RankProgressCard(rank: RankSnap, now: Long) {
    val c = Aevum.colors
    val phaseLabel = rankPhaseLabel(rank)
    val pillColor = when (rank.phase) {
        RankPlanner.Phase.DONE.key -> c.success
        RankPlanner.Phase.BLOCKED.key -> c.warning
        RankPlanner.Phase.PREP_WAIT.key, RankPlanner.Phase.WAIT_LOCK.key -> c.care
        else -> c.accent
    }
    SectionLabel("实时冲榜进度", trailing = {
        Pill(phaseLabel, pillColor)
    })
    AevumCard(contentPadding = PaddingValues(Space.md)) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    rank.nextMilestoneText.ifBlank { "${Copy.rankTrackLabel(rank.track)}自动推进中" },
                    style = AevumType.bodyStrong,
                    color = c.ink,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(Space.sm))
                val rightTag = when {
                    rank.nextMilestoneAt > now && (rank.phase == RankPlanner.Phase.PREP_WAIT.key ||
                        rank.phase == RankPlanner.Phase.WAIT_LOCK.key || rank.phase == RankPlanner.Phase.DONE.key) ->
                        "剩 ${Copy.countdown(rank.nextMilestoneAt - now)}"
                    rank.dayIndex in 1..7 -> "今日 ${rank.todayRounds}/32 轮"
                    else -> Copy.rankTrackLabel(rank.track)
                }
                Text(rightTag, style = AevumType.label, color = pillColor, maxLines = 1)
            }
            if (rank.reason.isNotBlank()) {
                Text(rank.reason, style = AevumType.caption, color = c.inkMuted)
            }
            if (rank.goldWarning && rank.currentGold > 0) {
                Spacer(Modifier.height(2.dp))
                Hairline()
                Spacer(Modifier.height(2.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.sm))
                        .background(c.warning.copy(alpha = 0.10f))
                        .padding(horizontal = Space.sm, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Glyphs.Warning, contentDescription = null, tint = c.warning, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(Space.xs))
                    Text(
                        "当前金币 ${rank.currentGold}，稳冲一周建议打底 5～6 万金币",
                        style = AevumType.caption,
                        color = c.warning,
                    )
                }
            }
        }
    }
}

@Composable
private fun GuardrailLine(title: String, detail: String) {
    val c = Aevum.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Icon(
            Glyphs.Check,
            contentDescription = null,
            tint = c.accent,
            modifier = Modifier.padding(top = 2.dp).size(14.dp),
        )
        Spacer(Modifier.width(Space.xs))
        Text(
            "$title：$detail",
            style = AevumType.caption,
            color = c.inkMuted,
            modifier = Modifier.weight(1f),
        )
    }
}

internal fun rankPhaseLabel(rank: RankSnap): String = when (rank.phase) {
    RankPlanner.Phase.PREP_WAIT.key -> "周日蓄力等卡分"
    RankPlanner.Phase.CROSS_MIDNIGHT.key -> "跨零点卡分"
    RankPlanner.Phase.RUSHING.key -> if (rank.dayIndex in 1..7) "冲榜第 ${rank.dayIndex}/7 天" else "冲榜连轴中"
    RankPlanner.Phase.TAIL_FINISHER.key -> "尾盘收尾冲刺"
    RankPlanner.Phase.WAIT_LOCK.key -> "等待定榜"
    RankPlanner.Phase.DONE.key -> "本周已定榜"
    RankPlanner.Phase.BLOCKED.key -> "暂缓等待"
    else -> "冲榜中"
}

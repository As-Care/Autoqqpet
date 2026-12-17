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
                GuardrailLine("紧凑节奏加成", "零任务间隔、2 秒结算缓冲，自动用加成道具")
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

        // 6. 可选：冲榜期间是否打 PK（默认关）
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
        }
    }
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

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
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.store.SettingKeys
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
import io.github.juwanhwang.autoqqpet.ui.data.CareerHiddenItem
import io.github.juwanhwang.autoqqpet.ui.data.CareerMasterSnap
import io.github.juwanhwang.autoqqpet.ui.data.CareerSnap
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.settings.Group
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.reducedMotion
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

/**
 * 主页「开职业」展开面板：冲刺目标、完成后切换动作、疲劳期冲点亮开关、实时进度卡、自动解锁快捷控制。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CareerModePanel(
    snap: PetSnapshot,
    now: Long,
    backend: Backend,
    onRefresh: () -> Unit,
    onOpenSettings: (Group) -> Unit,
    onShowDialog: (DialogSpec) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val reduced = reducedMotion
    val showHiddenToggle = snap.careerTarget == "hidden" || snap.careerTarget == "all_in_one"

    Column {
        // 1. 冲刺目标（三隐藏 / 万象宗师 / 一条龙）
        SectionLabel("冲刺目标")
        SegmentedPicker(
            options = Copy.careerTargets.map { SegmentOption(it.key, it.label) },
            selectedKey = snap.careerTarget,
            onSelect = { backend.setCareerTarget(it); onRefresh() },
            contentDescription = "开职业冲刺目标",
        )
        Spacer(Modifier.height(Space.xs))
        FadingText(
            Copy.careerTargets.firstOrNull { it.key == snap.careerTarget }?.detail.orEmpty(),
            AevumType.caption,
            c.inkMuted,
            modifier = Modifier.padding(horizontal = Space.xs),
        )

        // 2. 完成后自动切换为
        SectionLabel("完成后自动切换为")
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Copy.careerAfterDoneOptions.forEach { opt ->
                val selected = snap.careerAfterDone == opt.key
                val label = Copy.careerAfterDoneLabel(opt.key, snap.careerPrevMode)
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
                                    backend.setCareerAfterDone(opt.key)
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

        // 3. 隐藏职业疲劳期冲点亮（仅 hidden / all_in_one 显示）
        AnimatedVisibility(
            visible = showHiddenToggle,
            enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
            exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
        ) {
            Column {
                Spacer(Modifier.height(Space.md))
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 58.dp)
                            .toggleable(
                                value = snap.careerHiddenPushTired,
                                role = Role.Switch,
                                onValueChange = { on ->
                                    if (on) haptics.toggleOn() else haptics.toggleOff()
                                    backend.setCareerHiddenPushTired(on)
                                    onRefresh()
                                },
                            )
                            .semantics { stateDescription = if (snap.careerHiddenPushTired) "已开启" else "已关闭" }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("隐藏职业疲劳期冲点亮", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "默认按停课线走并自动打工攒钱；开启后疲劳期仍用短课冲点亮",
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                        }
                        Spacer(Modifier.width(Space.md))
                        AevumSwitch(snap.careerHiddenPushTired)
                    }
                }
            }
        }

        // 4. 实时进度卡片
        CareerProgressCard(snap.career, snap.careerTarget, now)

        // 5. 职业树自动解锁快捷开关
        CareerAutoUnlockCard(
            snap = snap,
            backend = backend,
            onRefresh = onRefresh,
            onOpenSettings = onOpenSettings,
            onShowDialog = onShowDialog,
        )
    }
}

/** 实时进度卡片：三隐藏进度、万象宗师三属性进度、当前原因/状态、自动解锁今日统计。 */
@Composable
internal fun CareerProgressCard(career: CareerSnap?, target: String, now: Long) {
    val c = Aevum.colors
    val phaseInfo = career?.let { phaseBadge(it.phase, c) }
    Column {
        SectionLabel(
            "实时进度",
            trailing = {
                if (phaseInfo != null) {
                    Pill(phaseInfo.first, phaseInfo.second)
                }
            },
        )
        AevumCard(contentPadding = PaddingValues(Space.lg)) {
            if (career == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Glyphs.Sparkle, contentDescription = null, tint = c.inkMuted, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Space.sm))
                    Column {
                        Text("等待读取最新职业树…", style = AevumType.bodyStrong, color = c.ink)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "开启托管或点右上角「同步」后，将展示三隐藏与万象宗师进度。",
                            style = AevumType.caption,
                            color = c.inkMuted,
                        )
                    }
                }
            } else {
                // 当前状态/原因行
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        career.reason.ifBlank { phaseFallbackText(career.phase) },
                        style = AevumType.bodyStrong,
                        color = if (career.phase == "error") c.warning else c.ink,
                        modifier = Modifier.weight(1f),
                    )
                    if (career.at > 0L && now >= career.at) {
                        Spacer(Modifier.width(Space.sm))
                        Text(Copy.ago(now - career.at), style = AevumType.micro, color = c.inkFaint)
                    }
                }

                // 三隐藏进度（hidden / all_in_one 或快照包含隐藏职业）
                val showHidden = career.hidden.isNotEmpty() &&
                    (target != "master" || career.hidden.any { it.active || it.canUnlock })
                if (showHidden) {
                    Spacer(Modifier.height(Space.md))
                    Text("三隐藏（一层）", style = AevumType.label, color = c.inkMuted)
                    Spacer(Modifier.height(Space.sm))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Space.sm),
                    ) {
                        career.hidden.forEach { item ->
                            HiddenCareerTile(item, Modifier.weight(1f))
                        }
                    }
                    val focusHidden = career.hidden.firstOrNull { it.active && !it.unlocked && !it.canUnlock }
                        ?: career.hidden.firstOrNull { !it.unlocked && !it.canUnlock && (it.needText.isNotBlank() || it.etaText.isNotBlank()) }
                    if (focusHidden != null && (focusHidden.needText.isNotBlank() || focusHidden.etaText.isNotBlank())) {
                        Spacer(Modifier.height(Space.xs))
                        val detailLine = buildString {
                            append("估算（${focusHidden.name}·${focusHidden.attr}）：")
                            if (focusHidden.needText.isNotBlank()) append(focusHidden.needText)
                            if (focusHidden.etaText.isNotBlank()) {
                                if (focusHidden.needText.isNotBlank()) append(" · ")
                                append(focusHidden.etaText)
                            }
                            if (focusHidden.dailyGain > 0L) append("（日均 +${focusHidden.dailyGain}）")
                        }
                        Text(
                            detailLine,
                            style = AevumType.micro,
                            color = c.inkMuted,
                        )
                    }
                }

                // 万象宗师三属性进度
                val master = career.master
                if (master != null && (target != "hidden" || master.unlocked)) {
                    Spacer(Modifier.height(Space.md))
                    MasterCareerSection(master, career.activeAttr)
                }

                // 自动解锁今日统计
                val u = career.unlock
                if (u.enabled || u.todayCount > 0 || u.pendingCount > 0 || u.lastText.isNotBlank()) {
                    Spacer(Modifier.height(Space.md))
                    Hairline()
                    Spacer(Modifier.height(Space.sm))
                    val summary = buildString {
                        append("自动解锁")
                        if (u.enabled) append("（${Copy.careerUnlockScopeLabel(u.scope)}）")
                        append(" · 今日 ${u.todayCount} 次 · 花费 ${u.todaySpent} 金币")
                        if (u.pendingCount > 0) append(" · 待确认 ${u.pendingCount}")
                    }
                    Text(summary, style = AevumType.caption, color = c.inkMuted)
                    if (u.lastText.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            u.lastText + if (u.lastAt > 0L && now >= u.lastAt) "（${Copy.ago(now - u.lastAt)}）" else "",
                            style = AevumType.micro,
                            color = c.inkFaint,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HiddenCareerTile(item: CareerHiddenItem, modifier: Modifier) {
    val c = Aevum.colors
    val (badgeText, badgeColor) = when {
        item.unlocked -> "已解锁" to c.success
        item.canUnlock -> "可解锁" to c.warning
        item.active -> "冲刺中" to c.accent
        else -> "待点亮" to c.inkMuted
    }
    val borderColor = when {
        item.active -> c.accent
        item.canUnlock -> c.warning.copy(alpha = 0.65f)
        item.unlocked -> c.success.copy(alpha = 0.45f)
        else -> c.line
    }
    val bgColor = if (item.active) c.accentSoft else c.sunken
    Column(
        modifier
            .clip(RoundedCornerShape(Radius.md))
            .background(bgColor)
            .border(BorderStroke(if (item.active) 1.5.dp else 1.dp, borderColor), RoundedCornerShape(Radius.md))
            .padding(horizontal = Space.sm, vertical = Space.sm)
            .semantics(mergeDescendants = true) {
                contentDescription = "${item.name}，${item.attr} ${item.cur}，$badgeText"
            },
    ) {
        Text(
            item.name.ifBlank { "隐藏职业" },
            style = AevumType.label,
            color = if (item.active) c.accent else c.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "${item.attr} ${item.cur}",
            style = AevumType.caption,
            color = c.inkMuted,
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            if (item.canUnlock && item.price > 0L) "$badgeText·${item.price}" else badgeText,
            style = AevumType.micro,
            color = badgeColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!item.unlocked && !item.canUnlock && item.needText.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                item.needText,
                style = AevumType.micro,
                color = c.inkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.etaText.isNotBlank()) {
                Text(
                    item.etaText,
                    style = AevumType.micro,
                    color = if (item.active) c.accent else c.inkFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MasterCareerSection(master: CareerMasterSnap, activeAttr: String) {
    val c = Aevum.colors
    val statusText = when {
        master.unlocked -> "已解锁"
        master.canUnlock -> if (master.price > 0L) "可解锁 · ${master.price} 金币" else "可解锁"
        else -> "目标三属性各满 ${master.goal}"
    }
    val statusColor = when {
        master.unlocked -> c.success
        master.canUnlock -> c.warning
        else -> c.inkMuted
    }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(master.name.ifBlank { "万象宗师" }, style = AevumType.label, color = c.ink, modifier = Modifier.weight(1f))
            Text(statusText, style = AevumType.micro, color = statusColor)
        }
        Spacer(Modifier.height(Space.sm))
        val goal = master.goal.coerceAtLeast(1L)
        listOf(
            "力量" to master.strength,
            "智力" to master.intel,
            "魅力" to master.charm,
        ).forEachIndexed { idx, (label, value) ->
            if (idx > 0) Spacer(Modifier.height(Space.xs))
            val reached = value >= goal
            val isActive = label == activeAttr && !master.unlocked && !reached
            val barColor = when {
                reached -> c.success
                isActive -> c.accent
                else -> c.inkMuted.copy(alpha = 0.45f)
            }
            val frac = (value.toFloat() / goal.toFloat()).coerceIn(0f, 1f)
            Row(
                Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { contentDescription = "$label $value / $goal" },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    label,
                    style = AevumType.caption,
                    color = if (isActive) c.accent else c.inkMuted,
                    modifier = Modifier.width(36.dp),
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(50))
                        .background(c.sunken),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(frac)
                            .height(6.dp)
                            .clip(RoundedCornerShape(50))
                            .background(barColor),
                    )
                }
                Spacer(Modifier.width(Space.sm))
                Text(
                    "$value/$goal",
                    style = AevumType.micro,
                    color = when {
                        reached -> c.success
                        isActive -> c.accent
                        else -> c.inkMuted
                    },
                )
            }
        }
        if (master.etaText.isNotBlank() && !master.unlocked && !master.canUnlock) {
            Spacer(Modifier.height(Space.xs))
            Text(master.etaText, style = AevumType.micro, color = c.inkMuted)
        }
        if (master.pointsText.isNotBlank()) {
            Spacer(Modifier.height(Space.sm))
            Text(master.pointsText, style = AevumType.caption, color = c.inkMuted)
        }
    }
}

/** 职业树自动解锁快捷开关卡片：开启需二次确认弹窗，展开后可切范围并跳转设置调整上限。 */
@Composable
private fun CareerAutoUnlockCard(
    snap: PetSnapshot,
    backend: Backend,
    onRefresh: () -> Unit,
    onOpenSettings: (Group) -> Unit,
    onShowDialog: (DialogSpec) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val reduced = reducedMotion
    val reserve = backend.int(SettingKeys.GOLD_RESERVE.key, SettingKeys.GOLD_RESERVE.default as Int)

    Column {
        SectionLabel(
            "职业树自动解锁",
            trailing = {
                Pill(
                    if (snap.jobAutoUnlockOn) "已开启" else "默认关",
                    if (snap.jobAutoUnlockOn) c.accent else c.inkMuted,
                )
            },
        )
        AevumCard(contentPadding = PaddingValues(0.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .toggleable(
                        value = snap.jobAutoUnlockOn,
                        role = Role.Switch,
                        onValueChange = { on ->
                            if (on) {
                                onShowDialog(
                                    careerAutoUnlockConfirmSpec(
                                        goldReserve = reserve,
                                        maxSingle = snap.jobUnlockMaxSingle,
                                        maxDaily = snap.jobUnlockMaxDaily,
                                        onConfirm = {
                                            haptics.toggleOn()
                                            backend.setJobAutoUnlockOn(true)
                                            onRefresh()
                                        },
                                    ),
                                )
                            } else {
                                haptics.toggleOff()
                                backend.setJobAutoUnlockOn(false)
                                onRefresh()
                            }
                        },
                    )
                    .semantics { stateDescription = if (snap.jobAutoUnlockOn) "已开启" else "已关闭" }
                    .padding(horizontal = Space.lg, vertical = Space.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("自动花金币解锁职业", style = AevumType.bodyStrong, color = c.ink)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (snap.jobAutoUnlockOn) {
                            "满足晋升条件且金币安全时自动解锁（单次可能消耗 1,000～80,000+ 金币）。"
                        } else {
                            "默认关闭；开启后将自动消耗金币解锁满足条件的职业，遵守金币底线与上限。"
                        },
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
                Spacer(Modifier.width(Space.md))
                AevumSwitch(snap.jobAutoUnlockOn)
            }

            AnimatedVisibility(
                visible = snap.jobAutoUnlockOn,
                enter = if (reduced) fadeIn(androidx.compose.animation.core.snap()) else expandVertically() + fadeIn(),
                exit = if (reduced) fadeOut(androidx.compose.animation.core.snap()) else shrinkVertically() + fadeOut(),
            ) {
                Column(Modifier.padding(start = Space.lg, end = Space.lg, bottom = Space.md)) {
                    Hairline()
                    Spacer(Modifier.height(Space.md))
                    Text("自动解锁范围", style = AevumType.label, color = c.inkMuted)
                    Spacer(Modifier.height(Space.xs))
                    SegmentedPicker(
                        options = Copy.careerUnlockScopes.map { SegmentOption(it.key, it.label) },
                        selectedKey = snap.jobAutoUnlockScope,
                        onSelect = { backend.setJobAutoUnlockScope(it); onRefresh() },
                        contentDescription = "职业树自动解锁范围",
                    )
                    Spacer(Modifier.height(Space.sm))
                    val linkSource = remember { MutableInteractionSource() }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "单次上限 ${fmtGoldCap(snap.jobUnlockMaxSingle)} · 每日上限 ${fmtGoldCap(snap.jobUnlockMaxDaily)}",
                            style = AevumType.caption,
                            color = c.inkMuted,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "调整上限 ›",
                            style = AevumType.label,
                            color = c.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable(
                                    interactionSource = linkSource,
                                    indication = LocalIndication.current,
                                    role = Role.Button,
                                    onClickLabel = "去设置调整解锁金币上限",
                                    onClick = { onOpenSettings(Group.PLAN) },
                                )
                                .padding(horizontal = Space.xs, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 职业树自动解锁开启确认弹窗（主页与设置页共用文案口径）。 */
internal fun careerAutoUnlockConfirmSpec(
    goldReserve: Int,
    maxSingle: Int,
    maxDaily: Int,
    onConfirm: () -> Unit = {},
): DialogSpec = DialogSpec(
    title = "开启职业树自动解锁？",
    message = "开启后，满足晋升条件的职业将自动消耗金币解锁，单次可能消耗 1,000～80,000+ 金币（万象宗师等高阶职业花费更高）。\n\n" +
        "安全保护：严格遵守金币底线（当前预留 $goldReserve 金币），并受单次上限（${fmtGoldCap(maxSingle)}）与每日上限（${fmtGoldCap(maxDaily)}）限制。\n\n" +
        "确定要开启自动解锁吗？",
    confirm = "确认开启",
    onConfirm = onConfirm,
    dismiss = "先不用",
)

private fun fmtGoldCap(cap: Int): String = if (cap <= 0) "不限" else "$cap 金币"

private fun phaseBadge(phase: String, c: io.github.juwanhwang.autoqqpet.ui.theme.AevumColors): Pair<String, Color> = when (phase) {
    "hidden" -> "冲刺三隐藏" to c.accent
    "master" -> "冲刺宗师" to c.accent
    "work" -> "积累工分" to c.accent
    "waiting_work" -> "等待打工" to c.warning
    "syncing" -> "同步中" to c.inkMuted
    "waiting_unlock" -> "待解锁" to c.warning
    "done" -> "已达成" to c.success
    "error" -> "等待重读" to c.warning
    else -> "运行中" to c.inkMuted
}

private fun phaseFallbackText(phase: String): String = when (phase) {
    "hidden" -> "正在冲刺三隐藏职业…"
    "master" -> "正在冲刺万象宗师…"
    "work" -> "正在为小乞丐积累工分"
    "waiting_work" -> "等待小乞丐工分更新或岗位开放"
    "waiting_unlock" -> "已达标，等待解锁职业节点"
    "done" -> "开职业目标已全部达成"
    "error" -> "职业树读取异常，稍后自动重读"
    else -> "正在同步开职业进度…"
}

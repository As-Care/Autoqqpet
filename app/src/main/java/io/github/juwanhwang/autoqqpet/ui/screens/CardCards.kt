package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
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
import io.github.juwanhwang.autoqqpet.ui.data.CardCareerSnap
import io.github.juwanhwang.autoqqpet.ui.data.CardSnap
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

/**
 * 主页「纪念卡」独立模式展开面板：
 *  - 读取当前职业 4 张打工委托的纪念卡进度（非 3/3 即列为目标），结合 `0x9fbf_0` 图鉴总览自动跳过已集齐职业；
 *  - 支持指定职业或自动巡检全部职业、可选多未集齐委托排序策略、4 张全集齐换池开关与集齐后自动切回。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CardModePanel(
    snap: PetSnapshot,
    now: Long,
    dataVersion: Int,
    backend: Backend,
    onRefresh: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()

    Column {
        // 1. 目标职业选择（0=不指定自动巡检，或指定具体职业线）
        CardCareerPicker(
            selectedCareer = snap.cardCareer,
            card = snap.card,
            backend = backend,
            dataVersion = dataVersion,
            onSelect = { ct ->
                backend.setCardCareer(ct)
                onRefresh()
            },
            onForcePreview = {
                backend.requestCardPreview(force = true)
                onRefresh()
            },
        )

        // 2. 实时纪念卡图鉴进度卡
        Spacer(Modifier.height(Space.md))
        CardProgressCard(
            card = snap.card,
            targetCareer = snap.cardCareer,
            onForcePreview = {
                haptics.tick()
                backend.requestCardPreview(force = true)
                onRefresh()
            },
        )

        // 3. 同一职业多张未集齐委托时的选单偏好
        Spacer(Modifier.height(Space.md))
        SectionLabel("多张未集齐委托优先")
        SegmentedPicker(
            options = Copy.cardStrategies.map { SegmentOption(it.key, it.label) },
            selectedKey = snap.cardStrategy,
            onSelect = { backend.setCardStrategy(it); onRefresh() },
            contentDescription = "纪念卡多未集齐委托优先策略",
        )
        Spacer(Modifier.height(Space.xs))
        FadingText(
            Copy.cardStrategies.firstOrNull { it.key == snap.cardStrategy }?.detail.orEmpty(),
            AevumType.caption,
            c.inkMuted,
            modifier = Modifier.padding(horizontal = Space.xs),
        )

        // 4. 当前 4 张委托均已集齐时的换池策略
        Spacer(Modifier.height(Space.md))
        SectionLabel("4 张全集齐时换池")
        AevumCard(contentPadding = PaddingValues(0.dp)) {
            val freeSrc = remember { MutableInteractionSource() }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 58.dp)
                    .toggleable(
                        value = snap.cardFreeRefresh,
                        interactionSource = freeSrc,
                        indication = LocalIndication.current,
                        role = Role.Switch,
                        onValueChange = { on ->
                            if (on) haptics.toggleOn() else haptics.toggleOff()
                            backend.setCardFreeRefresh(on)
                            onRefresh()
                        },
                    )
                    .padding(horizontal = Space.lg, vertical = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("自动消耗免费刷新", style = AevumType.bodyStrong, color = c.ink)
                    Text(
                        "当前职业 4 张委托均已集齐且图鉴未满时，优先用每日免费刷新换出新委托",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
                Spacer(Modifier.width(Space.sm))
                AevumSwitch(snap.cardFreeRefresh)
            }
            Hairline(inset = Space.lg)
            val ticketSrc = remember { MutableInteractionSource() }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 58.dp)
                    .toggleable(
                        value = snap.cardTicketRefresh,
                        interactionSource = ticketSrc,
                        indication = LocalIndication.current,
                        role = Role.Switch,
                        onValueChange = { on ->
                            if (on) haptics.toggleOn() else haptics.toggleOff()
                            backend.setCardTicketRefresh(on)
                            onRefresh()
                        },
                    )
                    .padding(horizontal = Space.lg, vertical = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("自动消耗刷新券", style = AevumType.bodyStrong, color = c.ink)
                    Text(
                        "默认关闭；开启后免费次数用完时继续耗券换池（遵守设置中的刷新券留底与单轮上限）",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
                Spacer(Modifier.width(Space.sm))
                AevumSwitch(snap.cardTicketRefresh)
            }
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            "无刷新可用时：不指定职业会先切去其它未满图鉴职业；若全部职业当前 4 单都已集齐，则挑最短一趟（如 10 分钟）快速换池。",
            style = AevumType.caption,
            color = c.inkMuted,
            modifier = Modifier.padding(horizontal = Space.xs),
        )

        // 5. 目标集齐后自动切换为
        Spacer(Modifier.height(Space.md))
        SectionLabel("纪念卡集齐后")
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Copy.cardAfterDoneOptions.forEach { opt ->
                val selected = snap.cardAfterDone == opt.key
                val label = Copy.cardAfterDoneLabel(opt.key, snap.cardPrevMode)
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
                                    backend.setCardAfterDone(opt.key)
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

        // 6. 到点定时自动切回（适合临时刷一阵纪念卡，到点自动回日常模式）
        Spacer(Modifier.height(Space.md))
        ModeReturnCard(
            snap = snap,
            now = now,
            currentMode = "card",
            defaultTarget = snap.cardPrevMode.takeIf { it.isNotBlank() && it != "card" } ?: "preset",
            backend = backend,
            onRefresh = onRefresh,
        )
    }
}

/** 疲劳后动作选择「刷纪念卡」时嵌入在「疲劳后动作」卡片内部的紧凑配置区。 */
@Composable
internal fun FatigueCardQuickConfig(
    snap: PetSnapshot,
    dataVersion: Int,
    backend: Backend,
    onRefresh: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    Column {
        Spacer(Modifier.height(Space.md))
        CardCareerPicker(
            selectedCareer = snap.cardCareer,
            card = snap.card,
            backend = backend,
            dataVersion = dataVersion,
            compactTitle = true,
            onSelect = { ct ->
                backend.setCardCareer(ct)
                onRefresh()
            },
            onForcePreview = {
                backend.requestCardPreview(force = true)
                onRefresh()
            },
        )
        Spacer(Modifier.height(Space.md))
        Text(
            "多张未集齐委托优先",
            style = AevumType.label,
            color = c.inkMuted,
            modifier = Modifier.padding(bottom = Space.xs),
        )
        SegmentedPicker(
            options = Copy.cardStrategies.map { SegmentOption(it.key, it.label) },
            selectedKey = snap.cardStrategy,
            onSelect = { backend.setCardStrategy(it); onRefresh() },
            contentDescription = "疲劳后刷纪念卡选单策略",
        )
        Spacer(Modifier.height(Space.sm))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            CompactCardToggleChip(
                label = "4单全齐免费刷新",
                checked = snap.cardFreeRefresh,
                onToggle = { on ->
                    if (on) haptics.toggleOn() else haptics.toggleOff()
                    backend.setCardFreeRefresh(on)
                    onRefresh()
                },
                modifier = Modifier.weight(1f),
            )
            CompactCardToggleChip(
                label = "4单全齐用刷新券",
                checked = snap.cardTicketRefresh,
                onToggle = { on ->
                    if (on) haptics.toggleOn() else haptics.toggleOff()
                    backend.setCardTicketRefresh(on)
                    onRefresh()
                },
                modifier = Modifier.weight(1f),
            )
        }
        snap.card?.let { cs ->
            val summary = buildString {
                if (cs.totalCards > 0) append("职业总图鉴 ${cs.totalCollected}/${cs.totalCards}")
                if (cs.todayDrops > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("今日已掉 ${cs.todayDrops} 张")
                }
                if (cs.lastDropText.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append("最近：${cs.lastDropText}")
                }
            }
            if (summary.isNotEmpty()) {
                Spacer(Modifier.height(Space.xs))
                Text(
                    summary,
                    style = AevumType.caption,
                    color = c.accent,
                    modifier = Modifier.padding(horizontal = Space.xs),
                )
            }
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            "前 8 小时照常走原模式赚满收益；满 8 小时疲劳后自动接管刷纪念卡，全部集齐后退回原模式。",
            style = AevumType.caption,
            color = c.inkMuted,
            modifier = Modifier.padding(horizontal = Space.xs),
        )
    }
}

@Composable
private fun CompactCardToggleChip(
    label: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Aevum.colors
    Row(
        modifier
            .heightIn(min = 38.dp)
            .clip(RoundedCornerShape(Radius.md))
            .background(if (checked) c.accentSoft else c.sunken)
            .border(
                1.dp,
                if (checked) c.accent.copy(alpha = 0.4f) else c.line,
                RoundedCornerShape(Radius.md),
            )
            .toggleable(value = checked, role = Role.Switch, onValueChange = onToggle)
            .padding(horizontal = Space.sm, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            if (checked) Glyphs.Check else Glyphs.Refresh,
            contentDescription = null,
            tint = if (checked) c.accent else c.inkMuted,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            label,
            style = AevumType.label,
            color = if (checked) c.accent else c.inkMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CardCareerPicker(
    selectedCareer: Long,
    card: CardSnap?,
    backend: Backend,
    dataVersion: Int,
    compactTitle: Boolean = false,
    onSelect: (Long) -> Unit,
    onForcePreview: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val catalogOpts = remember(dataVersion) { SettingsRegistry.careerOptions(backend.prefs) }
    val snapByType = remember(card?.careers) { card?.careers?.associateBy { it.careerType }.orEmpty() }

    val careerItems = remember(catalogOpts, snapByType, selectedCareer) {
        val merged = LinkedHashMap<Long, CardCareerSnap>()
        card?.careers?.forEach { merged[it.careerType] = it }
        catalogOpts.forEach { opt ->
            val ct = opt.value.toLongOrNull() ?: return@forEach
            if (ct > 0L && ct !in merged) {
                merged[ct] = CardCareerSnap(careerType = ct, careerName = opt.label)
            }
        }
        if (selectedCareer > 0L && selectedCareer !in merged) {
            merged[selectedCareer] = CardCareerSnap(
                careerType = selectedCareer,
                careerName = io.github.juwanhwang.autoqqpet.pet.CareerNode.defaultCareerName(selectedCareer.toInt()),
            )
        }
        merged.values.toList()
    }

    Column {
        if (compactTitle) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("目标职业", style = AevumType.label, color = c.inkMuted, modifier = Modifier.weight(1f))
                Text(
                    "刷新图鉴",
                    style = AevumType.label,
                    color = c.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable {
                            haptics.tick()
                            onForcePreview()
                        }
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        } else {
            SectionLabel(
                "刷哪个职业的纪念卡",
                trailing = {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable {
                                haptics.tick()
                                onForcePreview()
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Glyphs.Refresh, null, tint = c.accent, modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("刷新图鉴", style = AevumType.label, color = c.accent)
                    }
                },
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            val allSelected = selectedCareer <= 0L
            Box(
                Modifier
                    .heightIn(min = 38.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (allSelected) c.accentSoft else c.sunken)
                    .border(
                        BorderStroke(1.dp, if (allSelected) c.accent.copy(alpha = 0.45f) else c.line),
                        RoundedCornerShape(50),
                    )
                    .selectable(
                        selected = allSelected,
                        role = Role.RadioButton,
                        onClick = {
                            if (!allSelected) {
                                haptics.segment()
                                onSelect(0L)
                            }
                        },
                    )
                    .padding(horizontal = 13.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "不指定（自动巡检）",
                    style = AevumType.label,
                    color = if (allSelected) c.accent else c.ink,
                    maxLines = 1,
                )
            }
            careerItems.forEach { item ->
                val sel = selectedCareer == item.careerType
                val suffix = when {
                    item.total > 0 && item.isComplete -> " · 已齐"
                    item.total > 0 -> " ${item.collected}/${item.total}"
                    else -> ""
                }
                Box(
                    Modifier
                        .heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (sel) c.accentSoft else c.sunken)
                        .border(
                            BorderStroke(1.dp, if (sel) c.accent.copy(alpha = 0.45f) else c.line),
                            RoundedCornerShape(50),
                        )
                        .selectable(
                            selected = sel,
                            role = Role.RadioButton,
                            onClick = {
                                if (!sel) {
                                    haptics.segment()
                                    onSelect(item.careerType)
                                }
                            },
                        )
                        .padding(horizontal = 13.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        item.displayTitle + suffix,
                        style = AevumType.label,
                        color = when {
                            sel -> c.accent
                            item.isComplete -> c.inkMuted
                            else -> c.ink
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardProgressCard(
    card: CardSnap?,
    targetCareer: Long,
    onForcePreview: () -> Unit,
) {
    val c = Aevum.colors
    val phaseBadge = when (card?.phase) {
        "done" -> "已集齐" to c.success
        "collecting" -> "收集中" to c.accent
        "rotating" -> "换池中" to c.work
        "blocked" -> "暂缓" to c.warning
        else -> "同步中" to c.inkMuted
    }
    AevumCard(contentPadding = PaddingValues(Space.lg)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val title = when {
                    card == null -> "等待读取纪念卡图鉴"
                    card.activeCareerName.isNotBlank() && card.activeAlbumName.isNotBlank() &&
                        card.activeAlbumName != card.activeCareerName ->
                        "${card.activeCareerName}（${card.activeAlbumName}）"
                    card.activeCareerName.isNotBlank() -> card.activeCareerName
                    targetCareer > 0L -> io.github.juwanhwang.autoqqpet.pet.CareerNode.defaultCareerName(targetCareer.toInt())
                    else -> "全部已解锁职业图鉴"
                }
                Text(title, style = AevumType.title, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (card != null && (card.totalCards > 0 || card.todayDrops > 0)) {
                    Spacer(Modifier.height(2.dp))
                    val meta = buildString {
                        if (card.totalCards > 0) append("职业总图鉴 ${card.totalCollected}/${card.totalCards}")
                        if (card.todayDrops > 0) {
                            if (isNotEmpty()) append(" · ")
                            append("今日已掉 ${card.todayDrops} 张")
                        }
                    }
                    Text(meta, style = AevumType.caption, color = c.inkMuted)
                }
            }
            Spacer(Modifier.width(Space.sm))
            Pill(phaseBadge.first, phaseBadge.second)
        }

        val showCol = card?.albumCollected?.takeIf { it >= 0 } ?: card?.totalCollected?.takeIf { it >= 0 } ?: -1
        val showTot = card?.albumTotal?.takeIf { it > 0 } ?: card?.totalCards?.takeIf { it > 0 } ?: -1
        if (showCol >= 0 && showTot > 0) {
            Spacer(Modifier.height(Space.sm))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (card?.albumTotal ?: -1 > 0) "当前职业图鉴进度" else "全部职业图鉴进度",
                    style = AevumType.caption,
                    color = c.inkMuted,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "$showCol / $showTot",
                    style = AevumType.label,
                    color = if (showCol >= showTot) c.success else c.accent,
                )
            }
            Spacer(Modifier.height(4.dp))
            val frac = (showCol.toFloat() / showTot.toFloat()).coerceIn(0f, 1f)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(50))
                    .background(c.sunken),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(frac)
                        .height(6.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (showCol >= showTot) c.success else c.accent),
                )
            }
        }

        if (card != null && card.offers.isNotEmpty()) {
            Spacer(Modifier.height(Space.md))
            Text("当前职业 4 项工作委托", style = AevumType.caption, color = c.inkMuted)
            Spacer(Modifier.height(Space.xs))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                card.offers.forEach { of ->
                    val prog = when {
                        of.done -> "已齐"
                        of.maxCount > 0 -> "${of.collected}/${of.maxCount}"
                        else -> "未齐"
                    }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(Radius.sm))
                            .background(if (of.done) c.sunken else c.accentSoft)
                            .border(
                                1.dp,
                                if (of.done) c.line else c.accent.copy(alpha = 0.35f),
                                RoundedCornerShape(Radius.sm),
                            )
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    ) {
                        Text(
                            "${of.name} · ${of.durationMin}分 · $prog",
                            style = AevumType.caption,
                            color = if (of.done) c.inkMuted else c.accent,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        if (card != null && card.lastDropText.isNotBlank()) {
            Spacer(Modifier.height(Space.sm))
            Text(
                "最近掉落：${card.lastDropText}",
                style = AevumType.caption,
                color = c.accent,
            )
        }

        val reasonText = card?.reason?.ifBlank { null }
            ?: "点右上角「刷新图鉴」可立即查看各职业纪念卡收集进度。"
        Spacer(Modifier.height(Space.sm))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(reasonText, style = AevumType.caption, color = c.inkMuted, modifier = Modifier.weight(1f))
            if (card == null) {
                Spacer(Modifier.width(Space.sm))
                Text(
                    "立即同步",
                    style = AevumType.label,
                    color = c.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable { onForcePreview() }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}

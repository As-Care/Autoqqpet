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
import io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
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
import io.github.juwanhwang.autoqqpet.ui.data.CardGradeSnap
import io.github.juwanhwang.autoqqpet.ui.data.CardSchoolSnap
import io.github.juwanhwang.autoqqpet.ui.data.CardSnap
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

/**
 * 主页「纪念册」独立模式展开面板：
 *  - 支持在「打工职业（职业纪念卡）」「学习学园（结课证书 + 毕业证书）」「全部（双轨）」之间一键切换；
 *  - 打工轨道：结合 `0x9fbf_0(tab=2)` + `0x9fc0_0` 精确单卡数自动跳过已集齐职业，支持选单偏好与 4 单全齐换池；
 *  - 学习轨道：结合 `0x9fbf_0(tab=1)` 与 `0x9fc1_0` 自动补修未结课课程拿结课证书，并可选未毕业继续修学分冲毕业证书。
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
    val track = CardCollectPolicy.Track.of(snap.cardTrack)

    Column {
        // 0. 收集哪套纪念册（打工职业 / 学习学园 / 全部）
        SectionLabel(
            "收集哪套纪念册",
            trailing = {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable {
                            haptics.tick()
                            backend.requestCardPreview(force = true)
                            onRefresh()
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
        SegmentedPicker(
            options = Copy.cardTracks.map { SegmentOption(it.key, it.label) },
            selectedKey = track.key,
            onSelect = { next ->
                backend.setCardTrack(next)
                backend.requestCardPreview(force = false)
                onRefresh()
            },
            contentDescription = "选择纪念册收集类型",
        )
        Spacer(Modifier.height(Space.xs))
        FadingText(
            Copy.cardTracks.firstOrNull { it.key == track.key }?.detail.orEmpty(),
            AevumType.caption,
            c.inkMuted,
            modifier = Modifier.padding(horizontal = Space.xs),
        )

        // 1. 总图鉴总览（明确区分「总图鉴」与下方单个职业/学园图鉴，避免把全职业总数误看成单职业总数）
        if (snap.card != null) {
            CardTotalOverviewCard(card = snap.card, track = track)
        }

        // 2. 目标选择（紧跟在类型切换与总图鉴下方、当前进度卡上方，选完立刻在下方进度卡看到对应结果）
        if (track.includesStudy) {
            Spacer(Modifier.height(Space.md))
            CardSchoolPicker(
                selectedStage = snap.cardSchoolStage,
                card = snap.card,
                onSelect = { st ->
                    backend.setCardSchoolStage(st)
                    backend.requestCardPreview(force = false)
                    onRefresh()
                },
            )
            if (snap.cardSchoolStage > 0) {
                Spacer(Modifier.height(Space.md))
                CardGradePicker(
                    selectedStage = snap.cardSchoolStage,
                    selectedGrade = snap.cardSchoolGrade,
                    card = snap.card,
                    onSelect = { gr ->
                        backend.setCardSchoolGrade(gr)
                        backend.requestCardPreview(force = false)
                        onRefresh()
                    },
                )
            }
        }
        if (track.includesWork) {
            Spacer(Modifier.height(Space.md))
            CardCareerPicker(
                selectedCareer = snap.cardCareer,
                card = snap.card,
                backend = backend,
                dataVersion = dataVersion,
                showRefreshAction = false,
                onSelect = { ct ->
                    backend.setCardCareer(ct)
                    backend.requestCardPreview(force = false)
                    onRefresh()
                },
                onForcePreview = {
                    backend.requestCardPreview(force = true)
                    onRefresh()
                },
            )
        }

        // 3. 当前选中目标实时进度卡
        Spacer(Modifier.height(Space.md))
        CardProgressCard(
            card = snap.card,
            track = track,
            targetCareer = snap.cardCareer,
            targetSchoolStage = snap.cardSchoolStage,
            targetSchoolGrade = snap.cardSchoolGrade,
            onForcePreview = {
                haptics.tick()
                backend.requestCardPreview(force = true)
                onRefresh()
            },
        )

        // 3. 学习成长纪念册详细设置（study / both 时展示）
        if (track.includesStudy) {
            Spacer(Modifier.height(Space.md))
            SectionLabel("学习纪念册属性筛选")
            val attrOpts = listOf(
                SegmentOption("auto", "全部"),
                SegmentOption("力量", "力量"),
                SegmentOption("智力", "智力"),
                SegmentOption("魅力", "魅力"),
            )
            SegmentedPicker(
                options = attrOpts,
                selectedKey = snap.cardStudyAttr.ifBlank { "auto" },
                onSelect = { attr ->
                    backend.setCardStudyAttr(attr)
                    onRefresh()
                },
                contentDescription = "学习纪念册补修课程属性",
            )
            Spacer(Modifier.height(Space.md))
            AevumCard(contentPadding = PaddingValues(0.dp)) {
                val gradSrc = remember { MutableInteractionSource() }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 58.dp)
                        .toggleable(
                            value = snap.cardStudyGraduateOn,
                            interactionSource = gradSrc,
                            indication = LocalIndication.current,
                            role = Role.Switch,
                            onValueChange = { on ->
                                if (on) haptics.toggleOn() else haptics.toggleOff()
                                backend.setCardStudyGraduateOn(on)
                                onRefresh()
                            },
                        )
                        .padding(horizontal = Space.lg, vertical = Space.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("未毕业继续修学分冲毕业证", style = AevumType.bodyStrong, color = c.ink)
                        Text(
                            "课程三档纪念卡（0/3）都已集齐但学分未满时，自动选最高学分课冲毕业证书并解锁下一年级/学园；关闭则只收集课程纪念卡",
                            style = AevumType.caption,
                            color = c.inkMuted,
                        )
                    }
                    Spacer(Modifier.width(Space.sm))
                    AevumSwitch(snap.cardStudyGraduateOn)
                }
            }
        }

        // 4. 打工职业纪念卡详细设置（work / both 时展示）
        if (track.includesWork) {
            Spacer(Modifier.height(Space.md))
            SectionLabel("多张未集齐委托优先")
            SegmentedPicker(
                options = Copy.cardStrategies.map { SegmentOption(it.key, it.label) },
                selectedKey = snap.cardStrategy,
                onSelect = { backend.setCardStrategy(it); onRefresh() },
                contentDescription = "职业纪念卡多未集齐委托优先策略",
            )
            Spacer(Modifier.height(Space.xs))
            FadingText(
                Copy.cardStrategies.firstOrNull { it.key == snap.cardStrategy }?.detail.orEmpty(),
                AevumType.caption,
                c.inkMuted,
                modifier = Modifier.padding(horizontal = Space.xs),
            )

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
        }

        // 4. 目标集齐后自动切换为
        Spacer(Modifier.height(Space.md))
        SectionLabel("纪念册集齐后")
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

        // 5. 到点定时自动切回（适合临时刷一阵纪念册，到点自动回日常模式）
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

/** 疲劳后动作选择「刷纪念册」时嵌入在「疲劳后动作」卡片内部的紧凑配置区。 */
@Composable
internal fun FatigueCardQuickConfig(
    snap: PetSnapshot,
    dataVersion: Int,
    backend: Backend,
    onRefresh: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val track = CardCollectPolicy.Track.of(snap.cardTrack)
    Column {
        Spacer(Modifier.height(Space.md))
        Row(
            Modifier.fillMaxWidth().padding(bottom = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("纪念册类型", style = AevumType.label, color = c.inkMuted, modifier = Modifier.weight(1f))
            Text(
                "刷新图鉴",
                style = AevumType.label,
                color = c.accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable {
                        haptics.tick()
                        backend.requestCardPreview(force = true)
                        onRefresh()
                    }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        SegmentedPicker(
            options = Copy.cardTracks.map { SegmentOption(it.key, it.label) },
            selectedKey = track.key,
            onSelect = { next ->
                backend.setCardTrack(next)
                backend.requestCardPreview(force = false)
                onRefresh()
            },
            contentDescription = "疲劳后刷纪念册类型",
        )

        if (track.includesStudy) {
            Spacer(Modifier.height(Space.md))
            CardSchoolPicker(
                selectedStage = snap.cardSchoolStage,
                card = snap.card,
                compactTitle = true,
                onSelect = { st ->
                    backend.setCardSchoolStage(st)
                    backend.requestCardPreview(force = false)
                    onRefresh()
                },
            )
            if (snap.cardSchoolStage > 0) {
                Spacer(Modifier.height(Space.sm))
                CardGradePicker(
                    selectedStage = snap.cardSchoolStage,
                    selectedGrade = snap.cardSchoolGrade,
                    card = snap.card,
                    compactTitle = true,
                    onSelect = { gr ->
                        backend.setCardSchoolGrade(gr)
                        backend.requestCardPreview(force = false)
                        onRefresh()
                    },
                )
            }
            Spacer(Modifier.height(Space.sm))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                CompactCardToggleChip(
                    label = "未毕业修学分冲毕业证",
                    checked = snap.cardStudyGraduateOn,
                    onToggle = { on ->
                        if (on) haptics.toggleOn() else haptics.toggleOff()
                        backend.setCardStudyGraduateOn(on)
                        onRefresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (track.includesWork) {
            Spacer(Modifier.height(Space.md))
            CardCareerPicker(
                selectedCareer = snap.cardCareer,
                card = snap.card,
                backend = backend,
                dataVersion = dataVersion,
                compactTitle = true,
                showRefreshAction = false,
                onSelect = { ct ->
                    backend.setCardCareer(ct)
                    backend.requestCardPreview(force = false)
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
                contentDescription = "疲劳后刷纪念册选单策略",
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
        }

        snap.card?.let { cs ->
            val unlockedWorkTot = cs.careers.filter { it.total > 0 }.sumOf { it.total }
            val unlockedWorkCol = cs.careers.filter { it.total > 0 }.sumOf { it.collected.coerceAtLeast(0) }
            val summary = buildString {
                if (track.includesStudy && cs.studyTotalCards > 0) {
                    append("全学园总图鉴 ${cs.studyTotalCollected}/${cs.studyTotalCards}")
                    if (cs.studyDiplomasTotal > 0) append("（毕业证 ${cs.studyDiplomasCollected}/${cs.studyDiplomasTotal}）")
                }
                if (track.includesWork && cs.totalCards > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("全职业总图鉴 ${cs.totalCollected}/${cs.totalCards}")
                    if (unlockedWorkTot in 1 until cs.totalCards) {
                        append("（已解锁 ${unlockedWorkCol}/${unlockedWorkTot}）")
                    }
                }
                if (cs.todayDrops > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("今日已得 ${cs.todayDrops} 张")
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
            "达到上方所选疲劳线（8h 或 12h）后自动接管收集所选纪念册，全部集齐后退回原模式。",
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
private fun CardSchoolPicker(
    selectedStage: Int,
    card: CardSnap?,
    compactTitle: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val schoolItems = remember(card?.studySchools, selectedStage) {
        val merged = LinkedHashMap<Int, CardSchoolSnap>()
        card?.studySchools?.forEach { if (it.stage > 0) merged[it.stage] = it }
        JobCatalog.V2701Schools.ALL.forEach { spec ->
            if (spec.stage !in merged) {
                merged[spec.stage] = CardSchoolSnap(stage = spec.stage, schoolName = spec.name)
            }
        }
        if (selectedStage > 0 && selectedStage !in merged) {
            merged[selectedStage] = CardSchoolSnap(
                stage = selectedStage,
                schoolName = JobCatalog.V2701Schools.nameOf(selectedStage),
            )
        }
        merged.values.sortedBy { it.stage }
    }

    Column {
        if (compactTitle) {
            Text(
                "目标学园",
                style = AevumType.label,
                color = c.inkMuted,
                modifier = Modifier.padding(bottom = Space.xs),
            )
        } else {
            SectionLabel("收集哪个学园的学习纪念册")
        }
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            val allSelected = selectedStage <= 0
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
                                onSelect(0)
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
            schoolItems.forEach { item ->
                val sel = selectedStage == item.stage
                val suffix = buildString {
                    when {
                        item.total > 0 && item.isComplete -> append(" · 已齐")
                        item.total > 0 -> append(" ${item.collected}/${item.total}")
                    }
                    if (item.hasDiploma && item.diplomaUnlocked && !item.isComplete) {
                        append(" · 已毕业")
                    }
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
                                    onSelect(item.stage)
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

@Composable
private fun CardGradePicker(
    selectedStage: Int,
    selectedGrade: Int,
    card: CardSnap?,
    compactTitle: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    if (selectedStage <= 0) return
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val schoolName = JobCatalog.V2701Schools.nameOf(selectedStage)
    val gradeItems = remember(card?.studySchools, selectedStage, selectedGrade) {
        val merged = LinkedHashMap<Int, CardGradeSnap>()
        card?.studySchools?.firstOrNull { it.stage == selectedStage }?.grades?.forEach { g ->
            if (g.grade > 0) merged[g.grade] = g
        }
        val maxGrade = JobCatalog.V2701Schools.maxGradeOf(selectedStage)
        for (gr in 1..maxGrade) {
            if (gr !in merged) {
                merged[gr] = CardGradeSnap(
                    grade = gr,
                    gradeName = JobCatalog.V2701Schools.chineseGradeName(gr),
                )
            }
        }
        if (selectedGrade > 0 && selectedGrade !in merged) {
            merged[selectedGrade] = CardGradeSnap(
                grade = selectedGrade,
                gradeName = JobCatalog.V2701Schools.chineseGradeName(selectedGrade),
            )
        }
        merged.values.sortedBy { it.grade }
    }

    Column {
        if (compactTitle) {
            Text(
                "目标年级（$schoolName）",
                style = AevumType.label,
                color = c.inkMuted,
                modifier = Modifier.padding(bottom = Space.xs),
            )
        } else {
            SectionLabel("收集「$schoolName」哪个年级")
        }
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            val allSelected = selectedGrade <= 0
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
                                onSelect(0)
                            }
                        },
                    )
                    .padding(horizontal = 13.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "不指定（全部年级）",
                    style = AevumType.label,
                    color = if (allSelected) c.accent else c.ink,
                    maxLines = 1,
                )
            }
            gradeItems.forEach { item ->
                val sel = selectedGrade == item.grade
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
                                    onSelect(item.grade)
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

@Composable
private fun CardCareerPicker(
    selectedCareer: Long,
    card: CardSnap?,
    backend: Backend,
    dataVersion: Int,
    compactTitle: Boolean = false,
    showRefreshAction: Boolean = true,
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
                val major = CardCollectPolicy.resolveMajorCareerName(
                    careerType = ct,
                    tierName = opt.label,
                )
                merged[ct] = CardCareerSnap(careerType = ct, careerName = major)
            }
        }
        if (selectedCareer > 0L && selectedCareer !in merged) {
            merged[selectedCareer] = CardCareerSnap(
                careerType = selectedCareer,
                careerName = io.github.juwanhwang.autoqqpet.pet.CareerNode.majorCareerName(selectedCareer.toInt()),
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
                if (showRefreshAction) {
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
            }
        } else {
            SectionLabel(
                "刷哪个职业的纪念卡",
                trailing = if (showRefreshAction) {
                    {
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
                    }
                } else null,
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

@Composable
private fun CardProgressBarRow(
    label: String,
    collected: Int,
    total: Int,
    extraRight: String = "",
) {
    val c = Aevum.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = AevumType.caption,
            color = c.inkMuted,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "$collected / $total$extraRight",
            style = AevumType.label,
            color = if (collected >= total) c.success else c.accent,
        )
    }
    Spacer(Modifier.height(4.dp))
    val frac = (collected.toFloat() / total.toFloat()).coerceIn(0f, 1f)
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
                .background(if (collected >= total) c.success else c.accent),
        )
    }
}

@Composable
private fun CardTotalOverviewCard(
    card: CardSnap,
    track: CardCollectPolicy.Track,
) {
    val c = Aevum.colors
    val hasStudy = track.includesStudy && card.studyTotalCards > 0 && card.studyTotalCollected >= 0
    val hasWork = track.includesWork && card.totalCards > 0 && card.totalCollected >= 0
    if (!hasStudy && !hasWork) return

    val unlockedWorkTotal = card.careers.filter { it.total > 0 }.sumOf { it.total }
    val unlockedWorkCollected = card.careers.filter { it.total > 0 }.sumOf { it.collected.coerceAtLeast(0) }
    val hasWorkLockedTiers = hasWork && unlockedWorkTotal in 1 until card.totalCards

    val barLabel: String
    val barCollected: Int
    val barTotal: Int
    val barExtraRight: String
    when {
        track == CardCollectPolicy.Track.BOTH && hasStudy && hasWork -> {
            barLabel = "成长纪念册总图鉴"
            barCollected = card.studyTotalCollected + card.totalCollected
            barTotal = card.studyTotalCards + card.totalCards
            barExtraRight = ""
        }
        hasStudy && !hasWork -> {
            barLabel = "全学园总图鉴"
            barCollected = card.studyTotalCollected
            barTotal = card.studyTotalCards
            barExtraRight = if (card.studyDiplomasTotal > 0) {
                " · 毕业证 ${card.studyDiplomasCollected}/${card.studyDiplomasTotal}"
            } else ""
        }
        else -> {
            barLabel = if (hasWorkLockedTiers) "全职业总图鉴（含未解锁高阶）" else "全职业总图鉴"
            barCollected = card.totalCollected
            barTotal = card.totalCards
            barExtraRight = ""
        }
    }

    val subLine = buildString {
        if (track == CardCollectPolicy.Track.BOTH && hasStudy && hasWork) {
            append("学习 ${card.studyTotalCollected}/${card.studyTotalCards}")
            if (card.studyDiplomasTotal > 0) {
                append("（毕业证 ${card.studyDiplomasCollected}/${card.studyDiplomasTotal}）")
            }
            append(" · 职业 ${card.totalCollected}/${card.totalCards}")
            if (hasWorkLockedTiers) {
                append("（已解锁 ${unlockedWorkCollected}/${unlockedWorkTotal}）")
            }
        } else if (hasWorkLockedTiers) {
            append("当前已解锁职业合计 ${unlockedWorkCollected}/${unlockedWorkTotal}")
        } else if (hasStudy && card.studySchools.isNotEmpty()) {
            val unlockedSchools = card.studySchools.count { it.unlocked || it.collected > 0 }
            if (unlockedSchools > 0) {
                append("已解锁 $unlockedSchools 所学园（每课纪念/珍藏/鎏金 3 档）")
            }
        }
        if (card.todayDrops > 0) {
            if (isNotEmpty()) append(" · ")
            append("今日已得 ${card.todayDrops} 张")
        }
    }

    Spacer(Modifier.height(Space.sm))
    AevumCard(contentPadding = PaddingValues(horizontal = Space.md, vertical = Space.sm)) {
        CardProgressBarRow(
            label = barLabel,
            collected = barCollected,
            total = barTotal,
            extraRight = barExtraRight,
        )
        if (subLine.isNotEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Text(subLine, style = AevumType.caption, color = c.inkMuted)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardProgressCard(
    card: CardSnap?,
    track: CardCollectPolicy.Track,
    targetCareer: Long,
    targetSchoolStage: Int,
    targetSchoolGrade: Int = 0,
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
    val targetStudyFallback = if (targetSchoolStage > 0) {
        listOf(
            JobCatalog.V2701Schools.nameOf(targetSchoolStage),
            if (targetSchoolGrade > 0) JobCatalog.V2701Schools.chineseGradeName(targetSchoolGrade) else "",
        ).filter { it.isNotBlank() }.joinToString(" · ")
    } else ""
    AevumCard(contentPadding = PaddingValues(Space.lg)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val studyLoc = listOf(card?.activeSchoolName.orEmpty(), card?.activeGradeName.orEmpty())
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                val title = when {
                    card == null -> "等待读取成长纪念册"
                    track == CardCollectPolicy.Track.STUDY -> when {
                        studyLoc.isNotBlank() -> studyLoc
                        targetStudyFallback.isNotBlank() -> targetStudyFallback
                        else -> "全部已解锁学园纪念册"
                    }
                    track == CardCollectPolicy.Track.BOTH -> when {
                        studyLoc.isNotBlank() && card.activeCareerName.isNotBlank() -> "$studyLoc / ${card.activeCareerName}"
                        studyLoc.isNotBlank() -> studyLoc
                        card.activeCareerName.isNotBlank() -> card.activeCareerName
                        else -> "学习 + 职业双轨纪念册"
                    }
                    card.activeCareerName.isNotBlank() && card.activeAlbumName.isNotBlank() &&
                        card.activeAlbumName != card.activeCareerName ->
                        "${card.activeCareerName}（${card.activeAlbumName}）"
                    card.activeCareerName.isNotBlank() -> card.activeCareerName
                    targetCareer > 0L -> io.github.juwanhwang.autoqqpet.pet.CareerNode.majorCareerName(targetCareer.toInt())
                    else -> "全部已解锁职业纪念卡"
                }
                Text(title, style = AevumType.title, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (card != null) {
                    val scopeMeta = when (track) {
                        CardCollectPolicy.Track.WORK -> when {
                            targetCareer > 0L && card.albumTotal > 0 -> "当前指定职业 · 仅统计已解锁阶"
                            targetCareer <= 0L && card.activeCareerName.isNotBlank() -> "自动巡检中 · 当前职业（仅计已解锁阶）"
                            else -> ""
                        }
                        CardCollectPolicy.Track.STUDY -> when {
                            targetSchoolStage > 0 && targetSchoolGrade > 0 -> "当前指定年级 · 三档纪念卡（纪念/珍藏/鎏金）"
                            targetSchoolStage > 0 -> "当前指定学园 · 三档纪念卡（纪念/珍藏/鎏金）"
                            card.activeSchoolName.isNotBlank() -> "自动巡检中 · 当前学园（每课 0/3）"
                            else -> ""
                        }
                        CardCollectPolicy.Track.BOTH -> "双轨收集 · 优先学习学园，再刷打工职业"
                    }
                    if (scopeMeta.isNotEmpty()) {
                        Spacer(Modifier.height(2.dp))
                        Text(scopeMeta, style = AevumType.caption, color = c.inkMuted)
                    }
                }
            }
            Spacer(Modifier.width(Space.sm))
            Pill(phaseBadge.first, phaseBadge.second)
        }

        // 学习纪念册进度条（指定年级时展示该年级单卡进度，否则展示当前聚焦学园单卡进度）
        if (track.includesStudy && card != null && card.studyAlbumCollected >= 0 && card.studyAlbumTotal > 0) {
            Spacer(Modifier.height(Space.sm))
            val sLabel = when {
                targetSchoolStage > 0 && targetSchoolGrade > 0 -> {
                    val loc = listOf(
                        card.activeSchoolName.ifBlank { JobCatalog.V2701Schools.nameOf(targetSchoolStage) },
                        card.activeGradeName.ifBlank { JobCatalog.V2701Schools.chineseGradeName(targetSchoolGrade) },
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    "${loc}纪念卡"
                }
                card.activeSchoolName.isNotBlank() -> "${card.activeSchoolName}纪念卡"
                else -> "当前学园纪念卡"
            }
            CardProgressBarRow(label = sLabel, collected = card.studyAlbumCollected, total = card.studyAlbumTotal)
        }

        // 职业纪念卡进度条（仅展示当前聚焦职业的已解锁阶进度，全职业总览已在上方总图鉴卡呈现）
        if (track.includesWork && card != null && card.albumCollected >= 0 && card.albumTotal > 0) {
            Spacer(Modifier.height(Space.sm))
            val wLabel = if (card.activeCareerName.isNotBlank()) {
                "${card.activeCareerName}已解锁图鉴"
            } else {
                "当前职业已解锁图鉴"
            }
            CardProgressBarRow(label = wLabel, collected = card.albumCollected, total = card.albumTotal)
        }

        // 学习课程芯片列表（每门课显示纪念/珍藏/鎏金 0/3 ~ 3/3 收集进度，对齐打工职业纪念卡芯片口径）
        if (track.includesStudy && card != null && card.studyOffers.isNotEmpty()) {
            Spacer(Modifier.height(Space.md))
            val gradeHead = listOf(card.activeSchoolName, card.activeGradeName).filter { it.isNotBlank() }.joinToString(" · ")
            Text(
                if (gradeHead.isNotBlank()) "当前学园课程（$gradeHead）" else "当前学园课程",
                style = AevumType.caption,
                color = c.inkMuted,
            )
            Spacer(Modifier.height(Space.xs))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                card.studyOffers.take(24).forEach { of ->
                    val prog = when {
                        of.done -> "已齐"
                        of.maxCount > 0 -> "${of.collected}/${of.maxCount}"
                        else -> "待收集"
                    }
                    val muted = of.done
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(Radius.sm))
                            .background(if (muted) c.sunken else c.accentSoft)
                            .border(
                                1.dp,
                                if (muted) c.line else c.accent.copy(alpha = 0.35f),
                                RoundedCornerShape(Radius.sm),
                            )
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    ) {
                        Text(
                            "${of.name} · ${of.durationMin}分 · $prog",
                            style = AevumType.caption,
                            color = if (muted) c.inkMuted else c.accent,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // 打工 4 项工作委托芯片列表（work / both 时展示）
        if (track.includesWork && card != null && card.offers.isNotEmpty()) {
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
                        else -> "无卡"
                    }
                    val muted = of.done || of.maxCount <= 0
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(Radius.sm))
                            .background(if (muted) c.sunken else c.accentSoft)
                            .border(
                                1.dp,
                                if (muted) c.line else c.accent.copy(alpha = 0.35f),
                                RoundedCornerShape(Radius.sm),
                            )
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    ) {
                        Text(
                            "${of.name} · ${of.durationMin}分 · $prog",
                            style = AevumType.caption,
                            color = if (muted) c.inkMuted else c.accent,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        if (card != null && card.lastDropText.isNotBlank()) {
            Spacer(Modifier.height(Space.sm))
            Text(
                "最近获得：${card.lastDropText}",
                style = AevumType.caption,
                color = c.accent,
            )
        }

        val reasonText = card?.reason?.ifBlank { null }
            ?: "点右上角「刷新图鉴」可立即查看成长纪念册收集进度。"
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

package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.Hairline
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.SegmentOption
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedPicker
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class TrendMetric(val key: String, val label: String, val unit: String) {
    GOLD("gold", "金币净变化", ""),
    ATTR("attr", "三属性涨幅", ""),
    POINTS("points", "工分", ""),
    MINUTES("minutes", "学工时长", "分"),
    CARDS("cards", "纪念卡", "张"),
}

internal data class ReportRow(
    val day: String,
    val isToday: Boolean,
    val study: Int,
    val work: Int,
    val adventure: Int,
    val studyWorkMin: Int,
    val adventureMin: Int,
    val goldDelta: Long,
    val charm: Long,
    val intel: Long,
    val strength: Long,
    val points: Long,
    val cardDrop: Int = 0,
    val cardDropStudy: Int = 0,
    val cardDropWork: Int = 0,
) {
    val attrTotal: Long get() = charm + intel + strength
    val effectiveCardDrop: Int get() = maxOf(cardDrop.coerceAtLeast(0), cardDropStudy.coerceAtLeast(0) + cardDropWork.coerceAtLeast(0))

    fun valueOf(metric: TrendMetric): Long = when (metric) {
        TrendMetric.GOLD -> goldDelta
        TrendMetric.ATTR -> attrTotal
        TrendMetric.POINTS -> points
        TrendMetric.MINUTES -> studyWorkMin.toLong()
        TrendMetric.CARDS -> effectiveCardDrop.toLong()
    }
}

internal fun buildReportRows(full: FullSnapshot?, maxDays: Int): List<ReportRow> {
    if (full == null) return emptyList()
    val byDay = LinkedHashMap<String, ReportRow>()
    full.today?.takeIf { it.day.isNotBlank() }?.let { t ->
        byDay[t.day] = ReportRow(
            day = t.day,
            isToday = true,
            study = t.count("study"),
            work = t.count("work"),
            adventure = t.count("adventure"),
            studyWorkMin = t.studyWorkMin,
            adventureMin = t.adventureMin,
            goldDelta = t.goldDelta,
            charm = rewardTotal(t.rewards, "魅力"),
            intel = rewardTotal(t.rewards, "智力"),
            strength = rewardTotal(t.rewards, "力量"),
            points = rewardTotal(t.rewards, "工分"),
            cardDrop = t.cardDropTotal,
            cardDropStudy = t.cardDropStudy,
            cardDropWork = t.cardDropWork,
        )
    }
    val archived = full.reportHistory.ifEmpty { listOfNotNull(full.yesterday) }
    archived.forEach { r ->
        if (r.day.isBlank() || byDay.containsKey(r.day)) return@forEach
        byDay[r.day] = ReportRow(
            day = r.day,
            isToday = false,
            study = r.study,
            work = r.work,
            adventure = r.adventure,
            studyWorkMin = r.studyWorkMin,
            adventureMin = r.adventureMin,
            goldDelta = r.goldDelta,
            charm = r.rewardGain("魅力"),
            intel = r.rewardGain("智力"),
            strength = r.rewardGain("力量"),
            points = r.rewardGain("工分"),
            cardDrop = r.effectiveCardDropTotal,
            cardDropStudy = r.cardDropStudy,
            cardDropWork = r.cardDropWork,
        )
    }
    return byDay.values.sortedByDescending { it.day }.take(maxDays.coerceAtLeast(1))
}

/**
 * 多日历史战报与趋势页（近 7 天 / 近 30 天）：
 *  - 支持按金币净变化、三属性涨幅、工分、学工时长查看区间总计、日均、峰值与柱状趋势图；
 *  - 下方按日期倒序列出每天明细（包含今日实时行与已归档历史天）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReportHistoryScreen(live: LiveState, onBack: () -> Unit) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    @Suppress("UNUSED_VARIABLE") val v = live.dataVersion
    val full = live.snapshot.full
    var rangeDays by remember { mutableIntStateOf(7) }
    var metric by remember { mutableStateOf(TrendMetric.GOLD) }
    var selectedDay by remember { mutableStateOf<String?>(null) }

    val rows = remember(full, rangeDays) { buildReportRows(full, rangeDays) }
    val chartRows = remember(rows) { rows.reversed() } // 图表按时间从左到右升序
    val selectedIndex = remember(chartRows, selectedDay) {
        selectedDay?.let { d -> chartRows.indexOfFirst { it.day == d }.takeIf { it >= 0 } }
    }
    val selectedRow = selectedIndex?.let { chartRows.getOrNull(it) }

    Box(Modifier.fillMaxSize()) {
        Page(title = "历史战报与趋势", onBack = onBack, subtitle = "最多保留近 30 天归档战报") {
            item(key = "range") {
                Spacer(Modifier.height(Space.md))
                SegmentedPicker(
                    options = listOf(SegmentOption("7", "近 7 天"), SegmentOption("30", "近 30 天")),
                    selectedKey = rangeDays.toString(),
                    onSelect = { rangeDays = it.toIntOrNull() ?: 7 },
                    contentDescription = "统计天数区间",
                )
            }

            item(key = "metrics") {
                Spacer(Modifier.height(Space.md))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                    verticalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    TrendMetric.entries.forEach { m ->
                        val selected = metric == m
                        Box(
                            Modifier
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(50))
                                .background(if (selected) c.accentSoft else c.sunken)
                                .border(
                                    BorderStroke(1.dp, if (selected) c.accent.copy(alpha = 0.45f) else c.line),
                                    RoundedCornerShape(50),
                                )
                                .selectable(selected = selected, role = Role.RadioButton) {
                                    if (!selected) {
                                        haptics.segment()
                                        metric = m
                                    }
                                }
                                .padding(horizontal = 13.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(m.label, style = AevumType.label, color = if (selected) c.accent else c.ink)
                        }
                    }
                }
            }

            if (rows.isEmpty()) {
                item(key = "empty") {
                    Spacer(Modifier.height(Space.lg))
                    AevumCard(contentPadding = PaddingValues(Space.xl)) {
                        Text("还没有战报记录", style = AevumType.bodyStrong, color = c.ink)
                        Spacer(Modifier.height(Space.xs))
                        Text(
                            "连上 QQ 并跑完任务后会自动记录今日实时收益；每天零点跨天时自动归档进近 30 天历史。",
                            style = AevumType.caption,
                            color = c.inkMuted,
                        )
                    }
                }
            } else {
                val values = rows.map { it.valueOf(metric) }
                val total = values.sum()
                val avg = total / rows.size.coerceAtLeast(1)
                val peak = values.maxOrNull() ?: 0L
                val metricTint = when (metric) {
                    TrendMetric.GOLD -> if (total >= 0) c.success else c.danger
                    TrendMetric.ATTR -> c.study
                    TrendMetric.POINTS -> c.work
                    TrendMetric.MINUTES -> c.accent
                    TrendMetric.CARDS -> c.care
                }

                item(key = "summary_card") {
                    Spacer(Modifier.height(Space.md))
                    AevumCard(contentPadding = PaddingValues(Space.lg)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${metric.label}（${rows.size} 天样本）", style = AevumType.bodyStrong, color = c.ink)
                            Pill("日均 ${formatMetricValue(avg, metric)}", metricTint)
                        }
                        Spacer(Modifier.height(Space.md))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                            MetricBox("区间合计", formatMetricValue(total, metric), metricTint, Modifier.weight(1f))
                            MetricBox("日均", formatMetricValue(avg, metric), c.ink, Modifier.weight(1f))
                            MetricBox("最高单日", formatMetricValue(peak, metric), c.accent, Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(Space.lg))
                        var chartWidthPx by remember { mutableIntStateOf(0) }
                        var calloutWidthPx by remember { mutableIntStateOf(0) }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .onSizeChanged { chartWidthPx = it.width },
                        ) {
                            TrendBarChart(
                                rows = chartRows,
                                metric = metric,
                                selectedIndex = selectedIndex,
                                positiveTint = metricTint,
                                negativeTint = c.danger,
                                baselineTint = c.lineStrong,
                                trackTint = c.accentSoft,
                                onTapIndex = { idx ->
                                    val day = chartRows.getOrNull(idx)?.day ?: return@TrendBarChart
                                    haptics.tick()
                                    selectedDay = if (selectedDay == day) null else day
                                },
                                onDragIndex = { idx ->
                                    val day = chartRows.getOrNull(idx)?.day ?: return@TrendBarChart
                                    if (selectedDay != day) {
                                        haptics.tick()
                                        selectedDay = day
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(124.dp)
                                    .testTag("trend_bar_chart"),
                            )
                            // 悬浮定位卡片：完全脱离正常文档流，点击/取消选中任意柱子页面绝不上下跳动
                            if (selectedRow != null && selectedIndex != null) {
                                val barCenterX = if (chartWidthPx > 0) {
                                    chartWidthPx * (selectedIndex + 0.5f) / chartRows.size.toFloat()
                                } else {
                                    0f
                                }
                                val targetX = (barCenterX - calloutWidthPx / 2f).roundToInt()
                                    .coerceIn(0, (chartWidthPx - calloutWidthPx).coerceAtLeast(0))
                                SelectedBarCallout(
                                    row = selectedRow,
                                    metric = metric,
                                    positiveTint = metricTint,
                                    negativeTint = c.danger,
                                    onClear = { selectedDay = null },
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .zIndex(2f)
                                        .onSizeChanged { calloutWidthPx = it.width }
                                        .offset { IntOffset(targetX, (-10).dp.roundToPx()) },
                                )
                            }
                        }
                        Spacer(Modifier.height(Space.xs))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(shortDay(chartRows.first().day), style = AevumType.micro, color = c.inkFaint)
                            Text(
                                if (selectedRow == null) "点击柱子查看单日收益" else "再点已选柱子取消",
                                style = AevumType.micro,
                                color = c.inkFaint,
                            )
                            Text(
                                if (chartRows.last().isToday) "今天" else shortDay(chartRows.last().day),
                                style = AevumType.micro,
                                color = c.inkFaint,
                            )
                        }
                    }
                }

                item(key = "list_label") { SectionLabel("每日明细") }
                item(key = "list") {
                    AevumCard(contentPadding = PaddingValues(0.dp)) {
                        rows.forEachIndexed { idx, row ->
                            DailyHistoryRow(
                                r = row,
                                selected = row.day == selectedDay,
                                onClick = {
                                    haptics.tick()
                                    selectedDay = if (selectedDay == row.day) null else row.day
                                },
                            )
                            if (idx != rows.lastIndex) Hairline(inset = Space.lg)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectedBarCallout(
    row: ReportRow,
    metric: TrendMetric,
    positiveTint: Color,
    negativeTint: Color,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Aevum.colors
    val v = row.valueOf(metric)
    val valueTint = if (metric == TrendMetric.GOLD && v < 0L) negativeTint else positiveTint
    val dayTitle = if (row.isToday) "${shortDay(row.day)}（今天）" else row.day
    val readout = formatSelectedBarReadout(row, metric)
    val shape = RoundedCornerShape(Radius.md)
    Column(
        modifier
            .widthIn(min = 124.dp, max = 270.dp)
            .shadow(6.dp, shape, ambientColor = c.ink.copy(alpha = 0.14f), spotColor = c.ink.copy(alpha = 0.18f))
            .clip(shape)
            .background(c.surfaceRaised)
            .border(BorderStroke(1.dp, c.accent.copy(alpha = 0.34f)), shape)
            .clickable(onClick = onClear)
            .padding(horizontal = Space.md, vertical = 7.dp)
            .testTag("trend_bar_callout"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(dayTitle, style = AevumType.micro, color = c.inkMuted, maxLines = 1)
        Text(readout, style = AevumType.label, color = valueTint, maxLines = 1)
    }
}

@Composable
private fun MetricBox(label: String, value: String, tint: Color, modifier: Modifier) {
    val c = Aevum.colors
    Column(
        modifier
            .clip(RoundedCornerShape(Radius.md))
            .background(c.sunken)
            .padding(horizontal = Space.sm, vertical = Space.md),
    ) {
        Text(label, style = AevumType.micro, color = c.inkMuted)
        Spacer(Modifier.height(2.dp))
        Text(value, style = AevumType.bodyStrong, color = tint, maxLines = 1)
    }
}

@Composable
private fun TrendBarChart(
    rows: List<ReportRow>,
    metric: TrendMetric,
    selectedIndex: Int?,
    positiveTint: Color,
    negativeTint: Color,
    baselineTint: Color,
    trackTint: Color,
    onTapIndex: (Int) -> Unit,
    onDragIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val vals = rows.map { it.valueOf(metric) }
    val maxPos = vals.filter { it > 0L }.maxOrNull() ?: 0L
    val maxNeg = vals.filter { it < 0L }.maxOfOrNull { abs(it) } ?: 0L
    val tapCb by rememberUpdatedState(onTapIndex)
    val dragCb by rememberUpdatedState(onDragIndex)
    Canvas(
        modifier
            .pointerInput(rows) {
                if (rows.isEmpty()) return@pointerInput
                detectTapGestures { offset ->
                    val w = size.width.toFloat()
                    if (w <= 0f) return@detectTapGestures
                    val idx = ((offset.x / w) * rows.size).toInt().coerceIn(0, rows.lastIndex)
                    tapCb(idx)
                }
            }
            .pointerInput(rows) {
                if (rows.isEmpty()) return@pointerInput
                detectHorizontalDragGestures { change, _ ->
                    val w = size.width.toFloat()
                    if (w <= 0f) return@detectHorizontalDragGestures
                    val idx = ((change.position.x / w) * rows.size).toInt().coerceIn(0, rows.lastIndex)
                    dragCb(idx)
                }
            },
    ) {
        val w = size.width
        val h = size.height
        if (vals.isEmpty() || w <= 0f || h <= 0f) return@Canvas
        val hasNeg = maxNeg > 0L
        val totalSpan = (maxPos + maxNeg).coerceAtLeast(1L).toFloat()
        val zeroY = if (hasNeg) h * (maxPos.toFloat() / totalSpan).coerceIn(0.2f, 0.85f) else h - 4f
        drawLine(baselineTint, Offset(0f, zeroY), Offset(w, zeroY), strokeWidth = 1.dp.toPx())

        val n = vals.size
        val slotW = w / n.toFloat()
        val barW = (slotW * 0.62f).coerceIn(4.dp.toPx(), 24.dp.toPx())
        val radius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
        // 选中列背景高亮条：30 天细柱也能一眼定位选中的哪一天
        val selIdx = selectedIndex?.takeIf { it in vals.indices }
        val hasSelection = selIdx != null
        if (selIdx != null) {
            val trackW = (barW + 6.dp.toPx()).coerceAtMost(slotW)
            val tx = slotW * selIdx + (slotW - trackW) / 2f
            drawRoundRect(
                color = trackTint,
                topLeft = Offset(tx, 2.dp.toPx()),
                size = Size(trackW, (h - 4.dp.toPx()).coerceAtLeast(0f)),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
            )
        }

        vals.forEachIndexed { i, v ->
            val cx = slotW * i + (slotW - barW) / 2f
            val isSel = selectedIndex == i
            val alpha = when {
                isSel -> 1f
                hasSelection -> 0.38f
                rows[i].isToday -> 0.65f
                else -> 1f
            }
            if (v >= 0L) {
                val frac = if (maxPos > 0L) v.toFloat() / maxPos.toFloat() else 0f
                val barH = (frac * (zeroY - 10.dp.toPx())).coerceAtLeast(if (v > 0L) 3.dp.toPx() else 1.5.dp.toPx())
                drawRoundRect(
                    color = positiveTint.copy(alpha = alpha),
                    topLeft = Offset(cx, zeroY - barH),
                    size = Size(barW, barH),
                    cornerRadius = radius,
                )
                if (isSel) {
                    drawCircle(
                        color = positiveTint,
                        radius = 2.5.dp.toPx(),
                        center = Offset(cx + barW / 2f, (zeroY - barH - 5.dp.toPx()).coerceAtLeast(3.dp.toPx())),
                    )
                }
            } else {
                val frac = abs(v).toFloat() / maxNeg.coerceAtLeast(1L).toFloat()
                val barH = (frac * (h - zeroY - 10.dp.toPx())).coerceAtLeast(3.dp.toPx())
                drawRoundRect(
                    color = negativeTint.copy(alpha = alpha),
                    topLeft = Offset(cx, zeroY),
                    size = Size(barW, barH),
                    cornerRadius = radius,
                )
                if (isSel) {
                    drawCircle(
                        color = negativeTint,
                        radius = 2.5.dp.toPx(),
                        center = Offset(cx + barW / 2f, (zeroY + barH + 5.dp.toPx()).coerceAtMost(h - 3.dp.toPx())),
                    )
                }
            }
        }
    }
}

@Composable
private fun DailyHistoryRow(r: ReportRow, selected: Boolean = false, onClick: () -> Unit = {}) {
    val c = Aevum.colors
    val goldUp = r.goldDelta >= 0L
    Column(
        Modifier
            .fillMaxWidth()
            .background(if (selected) c.accentSoft.copy(alpha = 0.55f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(r.day, style = AevumType.bodyStrong, color = if (selected) c.accent else c.ink)
                if (r.isToday) Pill("今天实时", c.accent)
            }
            Text(
                "金币 ${if (goldUp) "+" else "−"}${abs(r.goldDelta)}",
                style = AevumType.bodyStrong,
                color = if (goldUp) c.success else c.danger,
            )
        }
        val busyMin = r.studyWorkMin + r.adventureMin
        Text(
            "学 ${r.study} · 工 ${r.work} · 冒险 ${r.adventure}" +
                if (busyMin > 0) " · 忙了 ${Copy.duration(busyMin)}" else "",
            style = AevumType.caption,
            color = c.inkMuted,
        )
        Text(
            "魅力 +${r.charm} · 智力 +${r.intel} · 力量 +${r.strength} · 工分 +${r.points}" +
                if (r.effectiveCardDrop > 0) " · ${formatCardDropSummary(r.effectiveCardDrop, r.cardDropStudy, r.cardDropWork)}" else "",
            style = AevumType.micro,
            color = c.inkFaint,
        )
    }
}

internal fun formatSelectedBarReadout(r: ReportRow, m: TrendMetric): String = when (m) {
    TrendMetric.GOLD -> "金币 ${if (r.goldDelta >= 0L) "+" else "−"}${abs(r.goldDelta)}"
    TrendMetric.ATTR -> {
        val parts = buildList {
            if (r.strength > 0L) add("力+${r.strength}")
            if (r.intel > 0L) add("智+${r.intel}")
            if (r.charm > 0L) add("魅+${r.charm}")
        }
        if (parts.isNotEmpty()) "属性 +${r.attrTotal}（${parts.joinToString(" ")}）" else "属性 +${r.attrTotal}"
    }
    TrendMetric.POINTS -> "工分 +${r.points}"
    TrendMetric.MINUTES -> "学工时长 ${if (r.studyWorkMin > 0) Copy.duration(r.studyWorkMin) else "0 分"}"
    TrendMetric.CARDS -> formatCardDropSummary(r.effectiveCardDrop, r.cardDropStudy, r.cardDropWork)
}

private fun formatMetricValue(v: Long, m: TrendMetric): String = when (m) {
    TrendMetric.GOLD -> if (v >= 0L) "+$v" else "−${abs(v)}"
    TrendMetric.ATTR, TrendMetric.POINTS -> "+$v"
    TrendMetric.MINUTES -> if (v >= 60L) "${v / 60}h${if (v % 60L > 0L) "${v % 60}m" else ""}" else "${v}分"
    TrendMetric.CARDS -> "+${v}张"
}

private fun shortDay(day: String): String = if (day.length >= 10) day.substring(5) else day

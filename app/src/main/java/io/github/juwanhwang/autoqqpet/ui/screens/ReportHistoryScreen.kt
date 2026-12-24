package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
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

internal enum class TrendMetric(val key: String, val label: String, val unit: String) {
    GOLD("gold", "金币净变化", ""),
    ATTR("attr", "三属性涨幅", ""),
    POINTS("points", "工分", ""),
    MINUTES("minutes", "学工时长", "分"),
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
) {
    val attrTotal: Long get() = charm + intel + strength

    fun valueOf(metric: TrendMetric): Long = when (metric) {
        TrendMetric.GOLD -> goldDelta
        TrendMetric.ATTR -> attrTotal
        TrendMetric.POINTS -> points
        TrendMetric.MINUTES -> studyWorkMin.toLong()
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

    val rows = remember(full, rangeDays) { buildReportRows(full, rangeDays) }
    val chartRows = remember(rows) { rows.reversed() } // 图表按时间从左到右升序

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
                        TrendBarChart(
                            rows = chartRows,
                            metric = metric,
                            positiveTint = metricTint,
                            negativeTint = c.danger,
                            baselineTint = c.lineStrong,
                            modifier = Modifier.fillMaxWidth().height(124.dp),
                        )
                        Spacer(Modifier.height(Space.xs))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(shortDay(chartRows.first().day), style = AevumType.micro, color = c.inkFaint)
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
                            DailyHistoryRow(row)
                            if (idx != rows.lastIndex) Hairline(inset = Space.lg)
                        }
                    }
                }
            }
        }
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
    positiveTint: Color,
    negativeTint: Color,
    baselineTint: Color,
    modifier: Modifier = Modifier,
) {
    val vals = rows.map { it.valueOf(metric) }
    val maxPos = vals.filter { it > 0L }.maxOrNull() ?: 0L
    val maxNeg = vals.filter { it < 0L }.maxOfOrNull { abs(it) } ?: 0L
    Canvas(modifier) {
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

        vals.forEachIndexed { i, v ->
            val cx = slotW * i + (slotW - barW) / 2f
            if (v >= 0L) {
                val frac = if (maxPos > 0L) v.toFloat() / maxPos.toFloat() else 0f
                val barH = (frac * (zeroY - 6.dp.toPx())).coerceAtLeast(if (v > 0L) 3.dp.toPx() else 1.5.dp.toPx())
                drawRoundRect(
                    color = if (rows[i].isToday) positiveTint.copy(alpha = 0.65f) else positiveTint,
                    topLeft = Offset(cx, zeroY - barH),
                    size = Size(barW, barH),
                    cornerRadius = radius,
                )
            } else {
                val frac = abs(v).toFloat() / maxNeg.coerceAtLeast(1L).toFloat()
                val barH = (frac * (h - zeroY - 6.dp.toPx())).coerceAtLeast(3.dp.toPx())
                drawRoundRect(
                    color = negativeTint,
                    topLeft = Offset(cx, zeroY),
                    size = Size(barW, barH),
                    cornerRadius = radius,
                )
            }
        }
    }
}

@Composable
private fun DailyHistoryRow(r: ReportRow) {
    val c = Aevum.colors
    val goldUp = r.goldDelta >= 0L
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(r.day, style = AevumType.bodyStrong, color = c.ink)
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
            "魅力 +${r.charm} · 智力 +${r.intel} · 力量 +${r.strength} · 工分 +${r.points}",
            style = AevumType.micro,
            color = c.inkFaint,
        )
    }
}

private fun formatMetricValue(v: Long, m: TrendMetric): String = when (m) {
    TrendMetric.GOLD -> if (v >= 0L) "+$v" else "−${abs(v)}"
    TrendMetric.ATTR, TrendMetric.POINTS -> "+$v"
    TrendMetric.MINUTES -> if (v >= 60L) "${v / 60}h${if (v % 60L > 0L) "${v % 60}m" else ""}" else "${v}分"
}

private fun shortDay(day: String): String = if (day.length >= 10) day.substring(5) else day

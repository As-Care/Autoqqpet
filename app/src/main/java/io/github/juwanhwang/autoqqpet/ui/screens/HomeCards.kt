package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.juwanhwang.autoqqpet.pet.DailyReport
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.components.RollingNumber
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Motion
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.reducedMotion
import kotlin.math.abs

/**
 * 主页的两张“账本”卡：今日收益（净变化 + 金币曲线 + 实收奖励）与昨日报告。
 * 数据全部来自后端完整快照；没有快照时整张卡不出现（不画假数据）。
 */

/** 收益卡主数字的口径：跟着当前目标走。 */
internal enum class EarningsHero { GOLD, POINTS, ATTR }

/**
 * 模式 → 主数字口径：最优排班按所选预设方案（金币/工分/属性）；最优调度按自动目标（金币/工分/属性）；
 * 开职业按属性冲刺；老逻辑工作优先按工分、学习优先按属性；只冒险、排班等没有单一目标的模式保持金币。
 */
internal fun earningsHero(
    mode: String,
    autoGoal: String,
    presetSchedule: String = "gold_safe",
    rankTrack: String = "work",
): EarningsHero = when {
    mode == "preset" -> when (presetSchedule) {
        "points_safe" -> EarningsHero.POINTS
        "attr_fast", "attr_self" -> EarningsHero.ATTR
        else -> EarningsHero.GOLD
    }
    mode == "auto" -> when (autoGoal) { "points" -> EarningsHero.POINTS; "gold" -> EarningsHero.GOLD; else -> EarningsHero.ATTR }
    mode == "career" -> EarningsHero.ATTR
    mode == "rank" -> if (rankTrack == "study") EarningsHero.ATTR else EarningsHero.POINTS
    mode == "work" -> EarningsHero.POINTS
    mode == "mix" -> EarningsHero.ATTR
    else -> EarningsHero.GOLD
}

/**
 * 今日某项实发奖励的合计（工分、目标属性都从这里取）。
 * 汇总前先把每个已存名字过一遍与解析同套的归一（剥尾部运算符、折叠基础/奖励/额外变体），
 * 再按归一后的名字精确汇总——存量脏名（「工分 +」）与变体名（「基础魅力」）都能算进本体口径。
 */
internal fun rewardTotal(rewards: List<Pair<String, Long>>, name: String): Long {
    val target = Parsers.foldRewardVariant(name)
    return rewards.sumOf { (n, v) -> if (Parsers.cleanRewardName(n) == target) v else 0L }
}

/** 属性口径合计：指定了目标属性就只算它；没指定或选了「均衡」时是力量+智力+魅力三属性合计。 */
internal fun attrTotal(rewards: List<Pair<String, Long>>, targetAttr: String): Long =
    if (targetAttr.isBlank() || targetAttr == "均衡") {
        rewardTotal(rewards, "力量") + rewardTotal(rewards, "智力") + rewardTotal(rewards, "魅力")
    } else {
        rewardTotal(rewards, targetAttr)
    }

@Composable
internal fun EarningsCard(e: FullSnapshot.Earnings, hero: EarningsHero = EarningsHero.GOLD, targetAttr: String = "") {
    val c = Aevum.colors
    val up = e.goldDelta >= 0
    val goldTint = if (up) c.success else c.danger
    // 主数字：金币口径 = 净变化（可负）；工分/属性口径 = 今日实发合计（只增不减，恒为 +）
    val heroValue = when (hero) {
        EarningsHero.GOLD -> e.goldDelta
        EarningsHero.POINTS -> rewardTotal(e.rewards, "工分")
        // 没指定目标属性时退回三属性合计，别拿一个匹配不到任何奖励的口径显示假 +0
        EarningsHero.ATTR -> attrTotal(e.rewards, targetAttr)
    }
    val heroLabel = when (hero) {
        EarningsHero.GOLD -> "金币"
        EarningsHero.POINTS -> "工分"
        EarningsHero.ATTR -> targetAttr.ifBlank { "属性" }
    }
    val heroTint = if (hero == EarningsHero.GOLD) goldTint else c.success
    val heroDesc = when (hero) {
        EarningsHero.GOLD -> "今日金币净变化 ${if (up) "增加" else "减少"} ${abs(e.goldDelta)}"
        EarningsHero.POINTS -> "今日工分增加 $heroValue"
        EarningsHero.ATTR -> "今日$heroLabel 增加 $heroValue"
    }
    Column {
        SectionLabel("今日收益", trailing = {
            if (e.goldNow != null) Text("现有 ${e.goldNow} 金币", style = AevumType.label, color = c.inkMuted)
        })
        AevumCard(contentPadding = PaddingValues(Space.lg)) {
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.semantics(mergeDescendants = true) {
                    contentDescription = heroDesc
                },
            ) {
                Text(if (heroValue >= 0) "+" else "−", style = AevumType.numeralXL, color = heroTint)
                RollingNumber(abs(heroValue), AevumType.numeralXL, heroTint)
                Spacer(Modifier.width(Space.xs))
                Text(heroLabel, style = AevumType.caption, color = c.inkMuted, modifier = Modifier.padding(bottom = 8.dp))
            }
            Text(
                buildString {
                    // 非金币口径时小字保留金币现状（今日变化 + 起步数），金币信息不丢
                    if (hero != EarningsHero.GOLD) append("今日金币 ${if (up) "+" else "−"}${abs(e.goldDelta)} · ")
                    append(if (e.goldStart != null) "今早 ${e.goldStart} 起步" else "从今天第一次心跳算起")
                    if (e.hireSpent > 0) append(" · 已含雇佣支出 ${e.hireSpent}")
                    if (e.goldExternalOut > 0) append(" · 场外/活动支出 ${e.goldExternalOut}（已剔除）")
                },
                style = AevumType.caption, color = c.inkMuted,
            )
            if (hero == EarningsHero.GOLD && e.curve.size >= 2) {
                Spacer(Modifier.height(Space.lg))
                GoldCurve(e.curve, goldTint, Modifier.fillMaxWidth().height(96.dp))
                Spacer(Modifier.height(Space.xs))
                Row(Modifier.fillMaxWidth()) {
                    Text(Copy.clock(e.curve.first().first), style = AevumType.micro, color = c.inkFaint, modifier = Modifier.weight(1f))
                    Text(Copy.clock(e.curve.last().first), style = AevumType.micro, color = c.inkFaint)
                }
            }
            // 实收明细滤掉心情/体力/清洁：那是暂时状态值、不是收益（记录照记，只是不展示）
            val shownRewards = e.rewards.filter { !DailyReport.isStatusReward(it.first) }
            if (shownRewards.isNotEmpty()) {
                Spacer(Modifier.height(Space.lg))
                Text("服务器实发", style = AevumType.label, color = c.inkMuted)
                Spacer(Modifier.height(Space.sm))
                RewardChips(shownRewards)
            }
            // 今日纪念卡（区分学习与打工，兼容旧版本已记在总量里的未分类张数）
            Spacer(Modifier.height(Space.lg))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("纪念卡", style = AevumType.label, color = c.inkMuted, modifier = Modifier.weight(1f))
                Text(
                    "共 ${e.cardDropTotal} 张",
                    style = AevumType.caption,
                    color = if (e.cardDropTotal > 0) c.accent else c.inkMuted,
                )
            }
            Spacer(Modifier.height(Space.sm))
            CardDropChips(
                total = e.cardDropTotal,
                study = e.cardDropStudy,
                work = e.cardDropWork,
            )
        }
    }
}

/**
 * 属性与经验：三属性总量（服务器 0x9b62 文案里的真值）、战力 = 三者之和、今日经验进度。
 * 两样都没读到时整张卡不出现。[target] = 当前要练的属性（中文），那一格用强调色。
 */
@Composable
internal fun AttrsCard(attrs: FullSnapshot.Attrs?, exp: FullSnapshot.Exp?, target: String) {
    val c = Aevum.colors
    Column {
        SectionLabel("属性与经验", trailing = {
            if (attrs != null) Text("战力 ${attrs.power}", style = AevumType.label, color = c.inkMuted)
        })
        AevumCard(contentPadding = PaddingValues(Space.lg)) {
            if (attrs != null) {
                val attrTiles = buildList {
                    listOf("力量" to attrs.strength, "智力" to attrs.intel, "魅力" to attrs.charm).forEach { (k, v) ->
                        add(StatTile(k, "$v", if (k == target) c.accent else c.ink))
                    }
                    add(StatTile("战力", "${attrs.power}", c.warning))
                }
                ResponsiveStatGrid(items = attrTiles, preferredColumns = 4, compactColumns = 2)
            }
            if (exp != null && exp.cap > 0) {
                if (attrs != null) Spacer(Modifier.height(Space.lg))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    Text("今日经验", style = AevumType.label, color = c.inkMuted, modifier = Modifier.weight(1f))
                    Text("${exp.today} / ${exp.cap}", style = AevumType.bodyStrong, color = c.ink)
                }
                Spacer(Modifier.height(Space.sm))
                val f = (exp.today.toFloat() / exp.cap).coerceIn(0f, 1f)
                Box(
                    Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(c.sunken)
                        .semantics { contentDescription = "今日经验 ${exp.today}，上限 ${exp.cap}" },
                ) {
                    Box(Modifier.fillMaxWidth(f).height(6.dp).clip(RoundedCornerShape(50)).background(c.accent))
                }
                val notes = buildList {
                    if (exp.mult > 1.0) add("今日倍率 ×${"%.1f".format(exp.mult)}")
                    if (exp.selfCareFull) add("自己喂洗的经验已满")
                    exp.tasks.filter { it.cap in 1..9 }.forEach { add("${it.name.take(8)} ${it.done}/${it.cap}") }
                }
                if (notes.isNotEmpty()) {
                    Spacer(Modifier.height(Space.sm))
                    Text(notes.joinToString(" · "), style = AevumType.caption, color = c.inkMuted)
                }
            }
        }
    }
}

/** 昨日报告：一句话总结 + 两排格子（次数/金币 + 实收涨幅）。点击可进入近 7/30 天历史战报趋势。 */
@Composable
internal fun YesterdayCard(r: FullSnapshot.DayReport, onOpenHistory: (() -> Unit)? = null) {
    val c = Aevum.colors
    val up = r.goldDelta >= 0
    Column {
        SectionLabel("昨天", trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = if (onOpenHistory != null) Modifier.clickable(onClick = onOpenHistory) else Modifier,
            ) {
                Text(r.day, style = AevumType.label, color = c.inkMuted)
                if (onOpenHistory != null) {
                    Spacer(Modifier.width(Space.xs))
                    Text("历史趋势 ›", style = AevumType.label, color = c.accent)
                }
            }
        })
        AevumCard(
            modifier = if (onOpenHistory != null) Modifier.clickable(onClick = onOpenHistory) else Modifier,
            contentPadding = PaddingValues(Space.lg),
        ) {
            Text(headline(r), style = AevumType.bodyStrong, color = c.ink)
            Spacer(Modifier.height(Space.md))
            val tiles = listOf(
                StatTile("学习", "${r.study}", c.study, unit = "次"),
                StatTile("打工", "${r.work}", c.work, unit = "次"),
                StatTile("冒险", "${r.adventure}", c.adventure, unit = "次"),
                StatTile("金币", (if (up) "+" else "−") + abs(r.goldDelta), if (up) c.success else c.danger),
                StatTile("魅力", "+${r.rewardGain("魅力")}", c.care),
                StatTile("智力", "+${r.rewardGain("智力")}", c.study),
                StatTile("力量", "+${r.rewardGain("力量")}", c.adventure),
                StatTile("工分", "+${r.rewardGain("工分")}", c.work),
            )
            ResponsiveStatGrid(items = tiles, preferredColumns = 4, compactColumns = 3)
            val extras = buildList {
                if (r.pk > 0) add("PK ${r.pk} 场赢 ${r.pkWin}")
                if (r.hire > 0) add("雇佣 ${r.hire} 次")
                if (r.friendCare > 0) add("帮好友 ${r.friendCare} 次")
                if (r.coinbag > 0) add("福袋 ${r.coinbag} 个")
                if (r.effectiveCardDropTotal > 0) add(formatCardDropSummary(r.effectiveCardDropTotal, r.cardDropStudy, r.cardDropWork))
                if (r.goldExternalOut > 0) add("场外/活动支出 ${r.goldExternalOut}（已剔除）")
            }
            if (extras.isNotEmpty()) {
                Spacer(Modifier.height(Space.md))
                Text(extras.joinToString(" · "), style = AevumType.caption, color = c.inkMuted)
            }
        }
    }
}

/** 昨日某项实收合计（按归一后的名字取：旧报告里的变体名、带尾部运算符的脏名都洗净后算进本体）。 */
private fun headline(r: FullSnapshot.DayReport): String {
    val busy = r.studyWorkMin + r.adventureMin
    val sign = if (r.goldDelta >= 0) "赚了 ${r.goldDelta}" else "花了 ${-r.goldDelta}"
    return if (busy <= 0) "昨天基本在休息，金币$sign。" else "忙了 ${Copy.duration(busy)}，金币$sign。"
}

private data class StatTile(
    val label: String,
    val value: String,
    val tint: Color,
    val unit: String? = null,
) {
    /** 估算单格文本占用字符数（带单位时额外计 2 字符宽）。 */
    val displayChars: Int get() = value.length + if (unit != null) 2 else 0
}

/**
 * 响应式统计格子列数决策（纯函数，可直接单测）：
 * - 大屏（4 列下单格有效宽度足够容纳当前最大数值）保持每行 4 个；
 * - 小屏、系统大字体，或出现 `+40838` 等 6 位以上大数值在 4 列下单格放不下时，自动降为每行 [compactColumns] 个（昨日卡片为 3 个），
 *   彻底避免小屏下金币/战力末尾数字被裁切。
 */
internal fun statGridColumns(
    availableWidthDp: Float,
    fontScale: Float,
    maxDisplayChars: Int,
    preferredColumns: Int = 4,
    compactColumns: Int = 3,
    gapDp: Float = 8f,
): Int {
    if (preferredColumns <= compactColumns) return preferredColumns.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(1f)
    val perTileDp = (availableWidthDp - gapDp * (preferredColumns - 1)) / preferredColumns
    val effectiveTileDp = perTileDp / safeScale
    val minTileFor4 = when {
        maxDisplayChars >= 7 -> 88f
        maxDisplayChars >= 6 -> 80f
        else -> 74f
    }
    return if (effectiveTileDp >= minTileFor4) preferredColumns else compactColumns
}

@Composable
private fun ResponsiveStatGrid(
    items: List<StatTile>,
    preferredColumns: Int = 4,
    compactColumns: Int = 3,
) {
    val fontScale = LocalDensity.current.fontScale
    val maxChars = items.maxOfOrNull { it.displayChars } ?: 0
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = statGridColumns(
            availableWidthDp = maxWidth.value,
            fontScale = fontScale,
            maxDisplayChars = maxChars,
            preferredColumns = preferredColumns,
            compactColumns = compactColumns,
            gapDp = Space.sm.value,
        )
        val rows = items.chunked(cols)
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            rows.forEach { rowItems ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    rowItems.forEach { tile ->
                        Stat(tile.label, tile.value, tile.tint, Modifier.weight(1f), unit = tile.unit)
                    }
                    repeat(cols - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String, tint: Color, modifier: Modifier, unit: String? = null) {
    val c = Aevum.colors
    val baseSp = AevumType.bodyStrong.fontSize.value.takeIf { it > 0f } ?: 15f
    var fontSizeSp by remember(value, unit) { mutableFloatStateOf(baseSp) }
    Column(
        modifier
            .clip(RoundedCornerShape(Radius.md))
            .background(c.sunken)
            .padding(horizontal = Space.sm, vertical = Space.md),
    ) {
        Text(label, style = AevumType.micro, color = c.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = value,
                style = AevumType.bodyStrong.copy(fontSize = fontSizeSp.sp),
                color = tint,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { res ->
                    if (res.didOverflowWidth && fontSizeSp > 11f) {
                        fontSizeSp = (fontSizeSp - 1.5f).coerceAtLeast(11f)
                    }
                },
                modifier = if (unit != null) Modifier.weight(1f, fill = false) else Modifier.fillMaxWidth(),
            )
            if (unit != null) {
                Spacer(Modifier.weight(1f))
                Text(unit, style = AevumType.micro, color = c.inkMuted, maxLines = 1, softWrap = false)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RewardChips(rewards: List<Pair<String, Long>>) {
    val c = Aevum.colors
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        rewards.take(8).forEach { (name, n) ->
            val glyph = when {
                name.contains("金币") -> Glyphs.Coin
                name.contains("力量") || name.contains("智力") || name.contains("魅力") -> Glyphs.Sparkle
                else -> Glyphs.Check
            }
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(c.sunken)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(glyph, null, tint = c.inkMuted, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(5.dp))
                Text("$name +$n", style = AevumType.label, color = c.ink)
            }
        }
    }
}

/** 格式化单日纪念卡摘要（区分学习与打工，并兼容旧记录中未区分来源的余量）。 */
internal fun formatCardDropSummary(total: Int, study: Int, work: Int): String {
    val safeStudy = study.coerceAtLeast(0)
    val safeWork = work.coerceAtLeast(0)
    val safeTotal = maxOf(total.coerceAtLeast(0), safeStudy + safeWork)
    if (safeTotal <= 0) return "纪念卡 0 张"
    val other = (safeTotal - safeStudy - safeWork).coerceAtLeast(0)
    return when {
        safeStudy > 0 || safeWork > 0 -> {
            val detail = buildString {
                append("学习$safeStudy / 打工$safeWork")
                if (other > 0) append(" / 其余$other")
            }
            "纪念卡 $safeTotal 张（$detail）"
        }
        else -> "纪念卡 $safeTotal 张"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardDropChips(total: Int, study: Int, work: Int) {
    val c = Aevum.colors
    val safeStudy = study.coerceAtLeast(0)
    val safeWork = work.coerceAtLeast(0)
    val other = (total.coerceAtLeast(0) - safeStudy - safeWork).coerceAtLeast(0)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Row(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(c.sunken)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Glyphs.Book, null, tint = if (safeStudy > 0) c.study else c.inkMuted, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(5.dp))
            Text(
                "学习纪念卡 $safeStudy 张",
                style = AevumType.label,
                color = if (safeStudy > 0) c.ink else c.inkMuted,
            )
        }
        Row(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(c.sunken)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Glyphs.Briefcase, null, tint = if (safeWork > 0) c.work else c.inkMuted, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(5.dp))
            Text(
                "打工纪念卡 $safeWork 张",
                style = AevumType.label,
                color = if (safeWork > 0) c.ink else c.inkMuted,
            )
        }
        if (other > 0) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(c.sunken)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Glyphs.Sparkle, null, tint = c.accent, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(5.dp))
                Text("其他纪念卡 $other 张", style = AevumType.label, color = c.ink)
            }
        }
    }
}

/**
 * 金币曲线：平滑折线 + 渐隐填充 + 终点呼吸点。首次出现时从左往右“画”出来（减少动效时直接成形）。
 */
@Composable
private fun GoldCurve(points: List<Pair<Long, Long>>, tint: Color, modifier: Modifier) {
    val c = Aevum.colors
    val reduced = reducedMotion
    val reveal = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(points.size) {
        if (!reduced && reveal.value < 1f) reveal.animateTo(1f, tween(Motion.LONG * 2, easing = Motion.Emphasized))
    }
    val t0 = points.first().first
    val t1 = points.last().first.coerceAtLeast(t0 + 1)
    val g0 = points.minOf { it.second }
    val g1 = points.maxOf { it.second }.coerceAtLeast(g0 + 1)
    Box(modifier.semantics { contentDescription = "今日金币曲线，从 ${points.first().second} 到 ${points.last().second}" }) {
        Canvas(Modifier.matchParentSize()) {
            val pad = 6.dp.toPx()
            fun at(p: Pair<Long, Long>) = Offset(
                pad + (size.width - 2 * pad) * ((p.first - t0).toFloat() / (t1 - t0)),
                pad + (size.height - 2 * pad) * (1f - (p.second - g0).toFloat() / (g1 - g0)),
            )
            val pts = points.map(::at)
            val line = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                for (i in 1 until pts.size) {
                    val a = pts[i - 1]; val b = pts[i]
                    val mx = (a.x + b.x) / 2
                    cubicTo(mx, a.y, mx, b.y, b.x, b.y)
                }
            }
            val fill = Path().apply {
                addPath(line)
                lineTo(pts.last().x, size.height)
                lineTo(pts.first().x, size.height)
                close()
            }
            // 基线
            drawLine(c.line, Offset(0f, size.height - 1f), Offset(size.width, size.height - 1f), 1f)
            clipRect(right = size.width * reveal.value) {
                drawPath(fill, Brush.verticalGradient(listOf(tint.copy(alpha = 0.22f), tint.copy(alpha = 0f))))
                drawPath(line, tint, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            if (reveal.value >= 0.999f) {
                val end = pts.last()
                drawCircle(tint.copy(alpha = 0.18f), 9.dp.toPx(), end)
                drawCircle(tint, 4.dp.toPx(), end)
            }
        }
    }
}

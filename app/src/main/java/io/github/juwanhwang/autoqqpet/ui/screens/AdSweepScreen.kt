package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.pet.AdSweepState
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.SegmentOption
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedPicker
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import kotlinx.coroutines.delay

/** 历史广告补领：进度看这里，退出页面后仍在后台继续。 */
@Composable
fun AdSweepScreen(live: LiveState, onBack: () -> Unit) {
    @Suppress("UNUSED_VARIABLE") val dataVersion = live.dataVersion
    val p = live.adSweep
    val c = Aevum.colors
    val sweepKind = live.backend.string(SettingKeys.AD_SWEEP_KIND.key, "all")
    var starting by remember(p.startedAt, p.running) { mutableStateOf(false) }
    var cancelling by remember(p.startedAt, p.running) { mutableStateOf(false) }
    var hint by remember(p.startedAt, p.running) { mutableStateOf("") }
    LaunchedEffect(Unit) { live.backend.queryAdSweep() }
    LaunchedEffect(starting, cancelling, p.running, p.startedAt) {
        if (starting || cancelling) {
            repeat(3) {
                delay(2_000L)
                live.backend.queryAdSweep()
            }
            hint = if (starting) "未收到启动确认，请检查 QQ 是否在运行后重试。" else "尚未确认停止，可再次取消。"
            starting = false
            cancelling = false
        } else if (p.running) {
            // 丢失结束广播时仍能恢复，查询不会启动新的补领。
            while (true) {
                delay(5_000L)
                live.backend.queryAdSweep()
            }
        }
    }

    Page("历史广告", onBack = onBack, subtitle = "结算广告奖励补领（支持打工与新版学习）") {
        item(key = "scope") {
            Spacer(Modifier.height(Space.md))
            AevumCard {
                Text("补领范围", style = AevumType.bodyStrong, color = c.ink)
                Spacer(Modifier.height(Space.sm))
                SegmentedPicker(
                    options = listOf(
                        SegmentOption("all", "打工 + 学习"),
                        SegmentOption("work", "仅打工"),
                        SegmentOption("study", "仅学习"),
                    ),
                    selectedKey = sweepKind,
                    onSelect = { key ->
                        if (!p.running) {
                            live.backend.setChoice(SettingKeys.AD_SWEEP_KIND.key, key, Backend.SETOPT)
                        }
                    },
                    contentDescription = "历史广告补领范围",
                )
                Spacer(Modifier.height(Space.xs))
                Text(
                    when (sweepKind) {
                        "study" -> "仅补领新版学习（6100_10_*）未领的结算广告奖励；旧版学习无结算广告会自动跳过。"
                        "work" -> "仅补领已完成打工未领的结算广告金币奖励。"
                        else -> "同时补领已完成打工（金币）与新版学习（6100_10_*）未领的结算广告奖励；旧版学习与冒险/PK 会自动跳过。"
                    },
                    style = AevumType.caption,
                    color = c.inkMuted,
                )
            }
        }
        item(key = "limit") {
            Spacer(Modifier.height(Space.md))
            SettingsCard(live, SettingsRegistry.adSweepPage, note = {})
        }
        item(key = "progress") {
            Spacer(Modifier.height(Space.md))
            AevumCard {
                Text(headline(p), style = AevumType.title, color = c.ink)
                Spacer(Modifier.height(Space.md))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(c.line),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(p.fraction)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(4.dp))
                            .background(c.accent),
                    )
                }
                Spacer(Modifier.height(Space.sm))
                Text(summary(p), style = AevumType.body, color = c.inkMuted)
                if (hint.isNotEmpty()) Text(hint, style = AevumType.caption, color = c.inkMuted)
                if (p.running && !p.cancelling && p.total > 0 && p.current.isNotEmpty()) {
                    Spacer(Modifier.height(Space.xs))
                    Text(p.current, style = AevumType.caption, color = c.inkMuted)
                }
                Spacer(Modifier.height(Space.lg))
                AevumButton(
                    text = when {
                        starting -> "正在启动…"
                        p.cancelling -> "正在停止…"
                        p.running -> "补领中…"
                        p.endedAt > 0L -> "再次补领"
                        else -> "开始补领"
                    },
                    onClick = {
                        hint = ""
                        starting = true
                        live.backend.startAdSweep()
                    },
                    enabled = !p.running && !starting,
                )
                if (p.running) {
                    Spacer(Modifier.height(Space.sm))
                    AevumButton(
                        text = if (cancelling) "正在取消…" else "取消补领",
                        onClick = {
                            hint = ""
                            cancelling = true
                            live.backend.cancelAdSweep(p.startedAt)
                        },
                        enabled = !cancelling,
                        tone = ButtonTone.SECONDARY,
                    )
                }
                Spacer(Modifier.height(Space.sm))
                Text(
                    "补领会按正常流程加载并播放广告后再上报；跳过广告播放属于伪造曝光，可能触发账号风控或封禁，请自行评估风险。",
                    style = AevumType.caption, color = c.inkMuted,
                )
            }
        }
    }
}

private fun headline(p: AdSweepState.Progress): String = when {
    p.running && p.cancelling -> "正在取消补领"
    p.running && p.total <= 0 -> if (p.scanned > 0) "正在扫描 · 已扫 ${p.scanned} 条" else "正在扫描"
    p.running -> "补领中 ${p.done}/${p.total}"
    p.stop == "已取消" -> "已取消"
    p.endedAt <= 0L -> "未开始"
    p.pending > 0 || p.failed > 0 -> "补领已停止"
    p.stop.isBlank() || p.stop == "本次扫描条数已扫完" || p.stop == "没有可补领的记录" -> "已完成"
    else -> "补领已停止"
}

private fun summary(p: AdSweepState.Progress): String = when {
    p.running && p.cancelling -> "正在停止当前任务，已完成 ${p.done} 条。"
    p.running && p.total <= 0 ->
        (if (p.scanAt > 0) "正从 ${dayStamp(p.scanAt)} 之前的记录往更早扫" else "正在读取《出门记录》") +
            (if (p.pending > 0) " · 已找到 ${p.pending} 条" else "")
    p.running -> "成功 ${p.ok} · 失败 ${p.failed}" +
        (if (p.skippedDone > 0) " · 跳过已领 ${p.skippedDone}" else "") +
        (if (p.pending > 0) " · 已找到待补 ${p.pending} 条" else "")
    p.endedAt > 0L -> buildString {
        if (p.stop.isNotEmpty() && p.stop != "已取消") append(p.stop)
        val parts = mutableListOf<String>()
        if (p.scanned > 0) parts += "本轮扫描 ${p.scanned} 条"
        if (p.scanned > 0 && p.scanAt > 0) parts += "扫到 ${dayStamp(p.scanAt)}"
        if (p.skippedDone > 0) parts += "跳过已领 ${p.skippedDone} 条"
        parts += "成功 ${p.ok} 条"
        if (p.refused > 0) parts += "已领过或被拒 ${p.refused} 条"
        if (p.failed > 0) parts += "失败 ${p.failed} 条"
        if (isNotEmpty()) append(" · ")
        append(parts.joinToString("，"))
        if (p.pending > 0) append(" · 还有 ${p.pending} 条待补，再次补领会接着处理")
    }
    else -> "从《出门记录》补领未领取的结算广告奖励"
}

private fun dayStamp(ms: Long): String =
    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(ms))

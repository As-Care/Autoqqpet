package io.github.juwanhwang.autoqqpet.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketRecord
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumDialogHost
import io.github.juwanhwang.autoqqpet.ui.components.AevumSheet
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.components.Hairline
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.ToastHost
import io.github.juwanhwang.autoqqpet.ui.components.rememberToast
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics
import java.time.LocalDate

/**
 * 抢红包金额统计与历史明细页：按年筛选、汇总总额/笔数/均值/未抢到/今日/本周，支持清空与文本导出。
 */
@Composable
fun RedPacketStatsScreen(live: LiveState, onBack: () -> Unit) {
    val backend = live.backend
    val context = LocalContext.current
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val toast = rememberToast()

    @Suppress("UNUSED_VARIABLE") val dataVersion = live.dataVersion
    var yearFilter by remember { mutableStateOf<Int?>(null) }
    var dialog by remember { mutableStateOf<DialogSpec?>(null) }
    var showExportSheet by remember { mutableStateOf(false) }

    val allRecords = remember(dataVersion) { backend.readRedPacketRecords() }
    val contactSnap = remember(dataVersion) { backend.cachedRedPacketContacts() }
    val groupNames = remember(contactSnap) {
        contactSnap?.groups?.associate { it.id to it.name }.orEmpty()
    }
    val friendNames = remember(contactSnap) {
        contactSnap?.friends?.associate { it.id to it.name }.orEmpty()
    }
    val stats = remember(allRecords, yearFilter, live.now / 60_000L) {
        RedPacketHistory.summarize(allRecords, yearFilter = yearFilter, nowMs = live.now)
    }

    LaunchedEffect(Unit) {
        backend.syncRedPacketRecords()
    }

    val saveTxtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val txt = RedPacketHistory.exportText(
            stats = stats,
            groupNames = groupNames,
            friendNames = friendNames,
        )
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(txt.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("无法打开输出文件")
        }.onSuccess {
            toast.show("已导出 ${stats.records.size} 条记录到 TXT")
        }.onFailure {
            toast.show("导出失败：${it.message ?: it.javaClass.simpleName}")
        }
    }

    Box(Modifier.fillMaxSize()) {
        Page(
            title = "抢红包金额统计",
            onBack = onBack,
        ) {
            // ── 1. 年份筛选胶囊 ──
            item(key = "year_chips") {
                Spacer(Modifier.height(Space.sm))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    YearFilterChip(
                        label = "全部",
                        selected = yearFilter == null,
                        onClick = { haptics.tick(); yearFilter = null },
                    )
                    stats.availableYears.forEach { y ->
                        YearFilterChip(
                            label = "${y} 年",
                            selected = yearFilter == y,
                            onClick = { haptics.tick(); yearFilter = y },
                        )
                    }
                }
            }

            // ── 2. 汇总统计卡 ──
            item(key = "summary_card") {
                Spacer(Modifier.height(Space.md))
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    StatsMetricRow("范围", stats.scopeLabel, emphasize = false, accent = false)
                    Hairline(inset = Space.lg)
                    StatsMetricRow("累计总额", "¥${stats.totalYuanText}", emphasize = true, accent = stats.totalFen > 0L)
                    Hairline(inset = Space.lg)
                    StatsMetricRow("累计数量", "${stats.grabbedCount} 笔", emphasize = true, accent = false)
                    Hairline(inset = Space.lg)
                    StatsMetricRow("单个平均", "¥${stats.averageYuanText}", emphasize = true, accent = false)
                    Hairline(inset = Space.lg)
                    StatsMetricRow("未抢到", "${stats.missedCount} 次", emphasize = false, accent = false)
                    Hairline(inset = Space.lg)
                    StatsMetricRow("今日", "¥${stats.todayYuanText}（${stats.todayCount} 笔）", emphasize = false, accent = stats.todayFen > 0L)
                    Hairline(inset = Space.lg)
                    StatsMetricRow(
                        "本周",
                        if (stats.weekCount > 0) "¥${stats.weekYuanText}（${stats.weekCount} 笔）" else "¥${stats.weekYuanText}",
                        emphasize = false,
                        accent = stats.weekFen > 0L,
                    )
                }
            }

            // ── 3. 清空与导出按钮 ──
            item(key = "actions") {
                Spacer(Modifier.height(Space.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    AevumButton(
                        text = "清空全部记录",
                        onClick = {
                            haptics.tick()
                            dialog = DialogSpec(
                                title = "清空全部抢红包记录？",
                                message = "将永久删除全部 ${allRecords.size} 条抢红包金额与明细记录，统计归零且无法恢复。",
                                confirm = "确认清空",
                                dismiss = "取消",
                                danger = true,
                                onConfirm = {
                                    backend.clearRedPacketRecords()
                                    toast.show("已清空全部抢红包记录")
                                },
                            )
                        },
                        tone = ButtonTone.DANGER,
                        enabled = allRecords.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    )
                    AevumButton(
                        text = "导出文本记录",
                        onClick = {
                            haptics.tick()
                            showExportSheet = true
                        },
                        tone = ButtonTone.PRIMARY,
                        enabled = stats.records.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // ── 4. 领取明细列表 ──
            item(key = "records_label") {
                SectionLabel("领取明细（${stats.records.size} 条）")
            }
            if (stats.records.isEmpty()) {
                item(key = "empty") {
                    AevumCard(contentPadding = PaddingValues(Space.xl)) {
                        Text(
                            if (allRecords.isEmpty()) {
                                "暂无抢红包记录，开启自动抢红包后收到红包会自动记录在这里。"
                            } else {
                                "${stats.scopeLabel} 暂无抢红包记录。"
                            },
                            style = AevumType.body,
                            color = c.inkMuted,
                        )
                    }
                }
            } else {
                items(stats.records, key = { "${it.id}_${it.atMs}" }) { record ->
                    RecordCardItem(
                        record = record,
                        groupNames = groupNames,
                        friendNames = friendNames,
                    )
                    Spacer(Modifier.height(Space.sm))
                }
            }
            item(key = "bottom_pad") { Spacer(Modifier.height(Space.xl)) }
        }
        ToastHost(toast)
        AevumDialogHost(dialog) { dialog = null }
    }

    if (showExportSheet) {
        val exportContent = remember(stats, groupNames, friendNames) {
            RedPacketHistory.exportText(
                stats = stats,
                groupNames = groupNames,
                friendNames = friendNames,
            )
        }
        AevumSheet(
            onDismiss = { showExportSheet = false },
            title = "导出文本记录",
            subtitle = "${stats.scopeLabel} · 共 ${stats.records.size} 条记录（成功 ${stats.grabbedCount} 笔 · ¥${stats.totalYuanText}）",
        ) {
            AevumButton(
                text = "保存为 TXT 文件",
                onClick = {
                    showExportSheet = false
                    saveTxtLauncher.launch("autoqqpet-redpacket-${LocalDate.now()}.txt")
                },
                tone = ButtonTone.PRIMARY,
            )
            Spacer(Modifier.height(Space.sm))
            AevumButton(
                text = "复制全部文本",
                onClick = {
                    showExportSheet = false
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("autoqqpet-redpacket", exportContent))
                    }
                    toast.show("已复制 ${stats.records.size} 条记录到剪贴板")
                },
                tone = ButtonTone.SECONDARY,
            )
            Spacer(Modifier.height(Space.sm))
            AevumButton(
                text = "分享文本",
                onClick = {
                    showExportSheet = false
                    runCatching {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Autoqqpet 抢红包金额统计")
                            putExtra(Intent.EXTRA_TEXT, exportContent)
                        }
                        context.startActivity(Intent.createChooser(sendIntent, "分享抢红包记录").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.onFailure {
                        toast.show("无法拉起系统分享，请改用复制文本")
                    }
                },
                tone = ButtonTone.SECONDARY,
            )
        }
    }
}

@Composable
private fun YearFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = Aevum.colors
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) c.accent else c.surface)
            .then(
                if (selected) Modifier else Modifier.border(BorderStroke(1.dp, c.line), CircleShape),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            label,
            style = if (selected) AevumType.bodyStrong else AevumType.body,
            color = if (selected) c.onAccent else c.inkMuted,
        )
    }
}

@Composable
private fun StatsMetricRow(label: String, value: String, emphasize: Boolean, accent: Boolean) {
    val c = Aevum.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = AevumType.body, color = c.inkMuted, modifier = Modifier.weight(1f))
        Text(
            value,
            style = when {
                accent && emphasize -> AevumType.title
                emphasize -> AevumType.bodyStrong
                else -> AevumType.bodyStrong
            },
            color = when {
                accent -> c.accent
                emphasize -> c.ink
                else -> c.ink
            },
        )
    }
}

@Composable
private fun RecordCardItem(
    record: RedPacketRecord,
    groupNames: Map<String, String>,
    friendNames: Map<String, String>,
) {
    val c = Aevum.colors
    val resolvedPeer = record.peerName.ifBlank {
        if (record.isGroup) groupNames[record.peerUin].orEmpty() else friendNames[record.peerUin].orEmpty()
    }
    val resolvedSender = record.senderName.ifBlank { friendNames[record.senderUin].orEmpty() }
    val sourceText = record.sourceLabel(resolvedPeer)
    val senderText = record.senderLabel(resolvedSender)

    AevumCard(contentPadding = PaddingValues(Space.lg)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    sourceText,
                    style = AevumType.bodyStrong,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(Space.xs))
                Pill(if (record.isGroup) "群聊" else "私聊", c.inkMuted)
            }
            Spacer(Modifier.width(Space.sm))
            if (record.isGrabbed) {
                Text("¥${record.amountYuanText}", style = AevumType.title, color = c.accent)
            } else {
                val badgeColor = when (record.status) {
                    RedPacketRecord.STATUS_RISK -> c.care
                    RedPacketRecord.STATUS_FAIL -> c.danger
                    else -> c.inkMuted
                }
                Pill(record.statusLabel, badgeColor)
            }
        }
        Spacer(Modifier.height(Space.xs))
        val detailLine = buildString {
            append("发送人：")
            append(senderText)
            append(" · ")
            append(record.kindLabel)
            if (record.title.isNotEmpty()) {
                append(" · 「")
                append(record.title)
                append("」")
            }
        }
        Text(detailLine, style = AevumType.body, color = c.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (!record.isGrabbed && record.note.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(record.note, style = AevumType.caption, color = c.inkFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(Space.xs))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(RedPacketHistory.formatTime(record.atMs), style = AevumType.caption, color = c.inkFaint, modifier = Modifier.weight(1f))
            if (record.delayMs > 0L) {
                Text("延迟 ${record.delayMs}ms", style = AevumType.caption, color = c.inkFaint)
            }
        }
    }
}

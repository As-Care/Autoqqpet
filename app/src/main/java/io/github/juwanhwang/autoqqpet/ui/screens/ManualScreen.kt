package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.pet.ManualAction
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumSheet
import io.github.juwanhwang.autoqqpet.ui.components.AevumSwitch
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.FadingText
import io.github.juwanhwang.autoqqpet.ui.components.GlyphBadge
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.components.Hairline
import io.github.juwanhwang.autoqqpet.ui.components.ListRow
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.ToastHost
import io.github.juwanhwang.autoqqpet.ui.components.rememberToast
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

private val QUICK_MANUAL_ACTIONS = listOf(ManualAction.SPARK, ManualAction.FOOD, ManualAction.ITEM)

@Composable
fun ManualScreen(live: LiveState, onBack: () -> Unit, onOpen: (io.github.juwanhwang.autoqqpet.ui.Route) -> Unit = {}) {
    val backend = live.backend
    val context = LocalContext.current
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val toast = rememberToast()
    var showFriendSheet by remember { mutableStateOf(false) }
    var showFatigueSheet by remember { mutableStateOf(false) }

    // 订阅设置与主存名册变化
    val snap = live.snapshot
    val dataVersion = live.dataVersion
    val targetUin = backend.string(SettingKeys.DAILY_SHARE_TARGET_UIN.key, "")
    val savedTargetName = backend.string(SettingKeys.DAILY_SHARE_TARGET_NAME.key, "")
    val autoShareOn = backend.bool(SettingKeys.DAILY_SHARE_ON.key, false)
    val roster = remember(dataVersion) { SettingsRegistry.roster(context) }
    val resolvedName = remember(targetUin, savedTargetName, roster) {
        roster.firstOrNull { it.first == targetUin }?.second?.takeIf { it.isNotBlank() } ?: savedTargetName
    }
    val targetDisplay = when {
        targetUin.isEmpty() -> ""
        resolvedName.isNotBlank() -> "$resolvedName（$targetUin）"
        else -> targetUin
    }

    Box(Modifier.fillMaxSize()) {
        Page("手动操作", onBack = onBack) {
            item(key = "quick_actions") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    QUICK_MANUAL_ACTIONS.forEachIndexed { i, action ->
                        if (i > 0) Hairline(inset = 62.dp)
                        val status = backend.manualStatus(action)
                        ListRow(
                            title = action.title,
                            summary = status?.text ?: action.hint,
                            glyph = when (action) {
                                ManualAction.SPARK -> Glyphs.Flame
                                ManualAction.FOOD -> Glyphs.Check
                                ManualAction.ITEM -> Glyphs.Sparkle
                                ManualAction.DAILY_SHARE -> Glyphs.External
                                ManualAction.PROFILE_LIKE -> Glyphs.Sparkle
                            },
                            enabled = status?.pending != true,
                            onClick = { backend.runManual(action) },
                        )
                    }
                }
            }

            item(key = "fatigue_align_label") { SectionLabel("疲劳值校准") }

            item(key = "fatigue_align_card") {
                val fatigueStatus = backend.alignFatigueStatus
                val today = snap.today
                val planningMin = today?.planningStudyWorkMinutes?.takeIf { it >= 0 }
                val doneMin = today?.studyWorkMinutes ?: 0
                val defaultSummary = when {
                    planningMin != null -> "当前疲劳 ${fmtFatigueMin(planningMin)} · 已完成学工 ${fmtFatigueMin(doneMin)}；可一键按实际对齐或手动校准。"
                    else -> "按今日实际完成与进行中的学工时长对齐疲劳值，清理被拒/召回残留或跨设备校准。"
                }
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ListRow(
                        title = "对齐当日疲劳值",
                        summary = fatigueStatus?.text ?: defaultSummary,
                        glyph = Glyphs.Clock,
                        glyphTint = if (today?.tired == true) c.care else c.accent,
                        enabled = fatigueStatus?.pending != true,
                        onClick = { showFatigueSheet = true },
                        trailing = {
                            Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                        },
                    )
                }
            }

            item(key = "profile_like_label") { SectionLabel("好友名片赞") }

            item(key = "profile_like_card") {
                val likeStatus = backend.manualStatus(ManualAction.PROFILE_LIKE)
                val likeOn = backend.bool(SettingKeys.PROFILE_LIKE_ON.key, false)
                val likeMin = backend.int(SettingKeys.PROFILE_LIKE_AT_MIN.key, 8 * 60 + 30).coerceIn(0, 1439)
                val likeTime = "%02d:%02d".format(likeMin / 60, likeMin % 60)
                val totalLikedCfg = io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets
                    .parse(backend.profileLikeTargetsJson()).values.sumOf { it.size }
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ListRow(
                        title = ManualAction.PROFILE_LIKE.title,
                        summary = likeStatus?.text ?: "立即给当前登录 QQ 已勾选的好友点满名片赞（普通 10 赞 / SVIP 20 赞）。",
                        glyph = Glyphs.Sparkle,
                        glyphTint = c.accent,
                        enabled = likeStatus?.pending != true,
                        onClick = { backend.runManual(ManualAction.PROFILE_LIKE) },
                    )
                    Hairline(inset = 62.dp)
                    ListRow(
                        title = "配置点赞好友与定时",
                        summary = if (likeOn) "自动 $likeTime · 共已勾选 $totalLikedCfg 人（支持主/副号分别配置）"
                        else "当前仅手动 · 共已勾选 $totalLikedCfg 人（支持主/副号分别配置）",
                        glyph = Glyphs.Users,
                        onClick = { onOpen(io.github.juwanhwang.autoqqpet.ui.Route.PROFILE_LIKE) },
                        trailing = {
                            Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                        },
                    )
                }
            }

            item(key = "daily_share_label") { SectionLabel("每日分享") }

            item(key = "daily_share_card") {
                val shareStatus = backend.manualStatus(ManualAction.DAILY_SHARE)
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ListRow(
                        title = "分享好友",
                        summary = if (targetDisplay.isNotEmpty()) targetDisplay else "未选择好友 · 点击从好友列表选择并保存",
                        glyph = Glyphs.Users,
                        glyphTint = c.ink,
                        onClick = {
                            backend.requestRoster()
                            showFriendSheet = true
                        },
                        trailing = {
                            Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                        },
                    )
                    Hairline(inset = 62.dp)
                    ListRow(
                        title = ManualAction.DAILY_SHARE.title,
                        summary = shareStatus?.text
                            ?: if (targetDisplay.isNotEmpty()) "立即向 $targetDisplay 发送分享并领取今日奖励；关闭自动分享时也可用。"
                            else "请先选择并保存分享好友；关闭自动分享时也可手动触发。",
                        glyph = Glyphs.External,
                        glyphTint = c.ink,
                        enabled = shareStatus?.pending != true,
                        onClick = {
                            if (targetUin.isEmpty()) {
                                toast.show("请先选择并保存分享好友")
                                backend.requestRoster()
                                showFriendSheet = true
                            } else {
                                backend.runManual(ManualAction.DAILY_SHARE)
                            }
                        },
                    )
                    Hairline(inset = 62.dp)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .toggleable(
                                value = autoShareOn,
                                role = Role.Switch,
                                onValueChange = { v ->
                                    if (v) haptics.toggleOn() else haptics.toggleOff()
                                    backend.setToggle(SettingKeys.DAILY_SHARE_ON.key, v, Backend.SETOPT)
                                    if (v && targetUin.isEmpty()) toast.show("已开启自动每日分享，请先选择分享好友")
                                },
                            )
                            .semantics { stateDescription = if (autoShareOn) "已开启" else "已关闭" }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlyphBadge(Glyphs.Clock, c.ink, size = 34.dp, background = c.sunken)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text("自动每日分享", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            FadingText(
                                if (autoShareOn) {
                                    "每天 00:10 起每小时第 10 分钟后台检查，领完即停，次日 00:10 恢复" +
                                        if (targetUin.isEmpty()) "（尚未选择好友）" else "。"
                                } else {
                                    "关闭后不再自动查询、发送或领奖；手动分享仍可用。"
                                },
                                AevumType.caption,
                                c.inkMuted,
                            )
                        }
                        Spacer(Modifier.width(Space.md))
                        AevumSwitch(autoShareOn)
                    }
                }
            }
        }
        ToastHost(toast)
    }

    if (showFriendSheet) {
        DailyShareFriendSheet(
            roster = roster,
            currentUin = targetUin,
            onRefresh = {
                backend.requestRoster()
                toast.show("已请求刷新好友列表")
            },
            onDismiss = { showFriendSheet = false },
            onSelect = { uin, name ->
                backend.setDailyShareTarget(uin, name)
                showFriendSheet = false
                toast.show(if (uin.isEmpty()) "已清除分享好友" else "已保存分享好友：${name.ifBlank { uin }}")
            },
        )
    }

    if (showFatigueSheet) {
        val today = snap.today
        val planningMin = today?.planningStudyWorkMinutes?.takeIf { it >= 0 } ?: (today?.studyWorkMinutes ?: 0)
        val doneMin = today?.studyWorkMinutes ?: 0
        AlignFatigueSheet(
            planningMin = planningMin,
            doneMin = doneMin,
            tired = today?.tired == true,
            onDismiss = { showFatigueSheet = false },
            onAutoAlign = {
                showFatigueSheet = false
                backend.alignFatigue(-1) { msg ->
                    live.refresh()
                    toast.show(msg)
                }
            },
            onSetExact = { mins ->
                showFatigueSheet = false
                backend.alignFatigue(mins) { msg ->
                    live.refresh()
                    toast.show(msg)
                }
            },
        )
    }
}

private fun fmtFatigueMin(min: Int): String {
    val m = min.coerceAtLeast(0)
    val h = m / 60
    val rem = m % 60
    return when {
        h == 0 -> "${rem}分钟"
        rem == 0 -> "${h}小时"
        else -> "${h}小时${rem}分"
    }
}

@Composable
private fun AlignFatigueSheet(
    planningMin: Int,
    doneMin: Int,
    tired: Boolean,
    onDismiss: () -> Unit,
    onAutoAlign: () -> Unit,
    onSetExact: (Int) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    var hourText by remember(doneMin) { mutableStateOf((doneMin / 60).toString()) }
    var minText by remember(doneMin) { mutableStateOf((doneMin % 60).toString()) }
    val parsedH = hourText.toIntOrNull()?.coerceIn(0, 24)
    val parsedM = minText.toIntOrNull()?.coerceIn(0, 59)
    val customTotal = if (parsedH != null && parsedM != null) (parsedH * 60 + parsedM).coerceIn(0, 24 * 60) else null

    AevumSheet(
        onDismiss = onDismiss,
        title = "对齐当日疲劳值",
        subtitle = "当前规划疲劳：${fmtFatigueMin(planningMin)}${if (tired) "（已触发 8h 疲劳线）" else ""} · 已完成学工：${fmtFatigueMin(doneMin)}",
    ) {
        AevumButton(
            "按今日实际自动对齐",
            onClick = {
                haptics.confirm()
                onAutoAlign()
            },
            glyph = Glyphs.Refresh,
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            "自动清理历史被拒/提前召回的虚算时长，归零人工偏移，并立即刷新疲劳状态与最优排班进度。",
            style = AevumType.caption,
            color = c.inkMuted,
        )

        Spacer(Modifier.height(Space.lg))
        Text("或手动指定今日已学工时长（跨设备/换号校准）", style = AevumType.label, color = c.inkMuted)
        Spacer(Modifier.height(Space.sm))

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            listOf("归零 0h" to 0, "4 小时" to 240, "满 8h" to 480).forEach { (label, mins) ->
                Box(Modifier.weight(1f)) {
                    AevumButton(
                        label,
                        onClick = {
                            haptics.tick()
                            onSetExact(mins)
                        },
                        tone = ButtonTone.SECONDARY,
                    )
                }
            }
        }

        Spacer(Modifier.height(Space.md))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Radius.md))
                    .background(c.sunken)
                    .padding(horizontal = Space.md, vertical = Space.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = hourText,
                    onValueChange = { s -> hourText = s.filter { it.isDigit() }.take(2) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = AevumType.bodyStrong.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "疲劳小时数" },
                )
                Text("小时", style = AevumType.caption, color = c.inkMuted)
            }
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Radius.md))
                    .background(c.sunken)
                    .padding(horizontal = Space.md, vertical = Space.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = minText,
                    onValueChange = { s -> minText = s.filter { it.isDigit() }.take(2) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = AevumType.bodyStrong.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "疲劳分钟数" },
                )
                Text("分钟", style = AevumType.caption, color = c.inkMuted)
            }
        }
        Spacer(Modifier.height(Space.md))
        AevumButton(
            customTotal?.let { "按 ${fmtFatigueMin(it)} 校准" } ?: "请输入合法时长",
            enabled = customTotal != null,
            tone = ButtonTone.SECONDARY,
            onClick = {
                customTotal?.let {
                    haptics.confirm()
                    onSetExact(it)
                }
            },
        )
    }
}

@Composable
private fun DailyShareFriendSheet(
    roster: List<Pair<String, String>>,
    currentUin: String,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onSelect: (String, String) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    var query by remember { mutableStateOf("") }
    var pickedUin by remember(currentUin) { mutableStateOf(currentUin) }
    val shown = remember(query, roster) {
        if (query.isBlank()) roster
        else roster.filter { it.second.contains(query, ignoreCase = true) || it.first.contains(query) }
    }
    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = "选择每日分享好友",
        subtitle = "每日分享卡片将发送给该好友（单选，保存后手动和自动共用）。",
    ) {
        if (roster.isEmpty()) {
            Text("还没有好友列表。QQ 在运行时点下方按钮刷新，几秒后自动出现。", style = AevumType.body, color = c.inkMuted)
            Spacer(Modifier.height(Space.lg))
            AevumButton("刷新好友列表", onClick = onRefresh, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh)
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.md))
                    .background(c.sunken)
                    .padding(horizontal = Space.md, vertical = Space.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Glyphs.Search, null, tint = c.inkMuted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(Space.sm))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text("搜昵称或 QQ 号", style = AevumType.body, color = c.inkMuted)
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = AevumType.body.copy(color = c.ink),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "搜索分享好友" },
                    )
                }
            }
            Spacer(Modifier.height(Space.sm))
            Text("共 ${roster.size} 位好友", style = AevumType.label, color = c.inkMuted, modifier = Modifier.padding(Space.xs))
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .then(if (shown.size >= 6) Modifier.height(360.dp) else Modifier.heightIn(max = 360.dp)),
            ) {
                items(shown, key = { it.first }) { (uin, name) ->
                    val selected = uin == pickedUin
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clip(RoundedCornerShape(Radius.sm))
                            .selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = {
                                    haptics.tick()
                                    pickedUin = uin
                                },
                            )
                            .padding(horizontal = Space.sm, vertical = Space.sm)
                            .animateItem(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(name.ifBlank { "（无昵称）" }, style = AevumType.bodyStrong, color = c.ink)
                            Text(uin, style = AevumType.caption, color = c.inkMuted)
                        }
                        Radio(selected)
                    }
                }
            }
            Spacer(Modifier.height(Space.lg))
            val pickedName = roster.firstOrNull { it.first == pickedUin }?.second.orEmpty()
            AevumButton(
                "保存",
                enabled = pickedUin.isNotEmpty(),
                onClick = {
                    haptics.confirm()
                    onSelect(pickedUin, pickedName)
                },
            )
            Spacer(Modifier.height(Space.xs))
            AevumButton("刷新好友列表", onClick = onRefresh, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh)
            if (currentUin.isNotEmpty()) {
                Spacer(Modifier.height(Space.xs))
                AevumButton("清除已选", onClick = { haptics.tick(); onSelect("", "") }, tone = ButtonTone.GHOST)
            }
        }
    }
}

package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets
import io.github.juwanhwang.autoqqpet.pet.ManualAction
import io.github.juwanhwang.autoqqpet.pet.service.ProfileFriend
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
import io.github.juwanhwang.autoqqpet.ui.components.NumberStepper
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.ToastHost
import io.github.juwanhwang.autoqqpet.ui.components.rememberToast
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

private fun formatMinutesOfDay(min: Int): String {
    val clamped = min.coerceIn(0, 1439)
    return "%02d:%02d".format(clamped / 60, clamped % 60)
}

@Composable
fun ProfileLikeScreen(live: LiveState, onBack: () -> Unit) {
    val backend = live.backend
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val toast = rememberToast()

    @Suppress("UNUSED_VARIABLE") val dataVersion = live.dataVersion
    var friendSnap by remember { mutableStateOf(backend.cachedProfileFriends(backend.lastProfileLikeUin())) }
    var query by remember { mutableStateOf("") }
    var showTimeSheet by remember { mutableStateOf(false) }
    var showAddUinSheet by remember { mutableStateOf(false) }

    val autoOn = backend.bool(SettingKeys.PROFILE_LIKE_ON.key, false)
    val atMin = backend.int(SettingKeys.PROFILE_LIKE_AT_MIN.key, 8 * 60 + 30)
    val targetsJson = backend.profileLikeTargetsJson()
    val activeUin = friendSnap?.selfUin.orEmpty().ifBlank { backend.lastProfileLikeUin() }
    val selectedSet = remember(targetsJson, activeUin) {
        ProfileLikeTargets.targetsFor(targetsJson, activeUin).toSet()
    }
    val allAccountCounts = remember(targetsJson) {
        ProfileLikeTargets.parse(targetsJson).mapValues { it.value.size }
    }
    val likeStatus = backend.manualStatus(ManualAction.PROFILE_LIKE)
    val fetchStatus = backend.profileLikeFriendsStatus

    // 进入页面自动同步当前登录 QQ 账号与好友列表（切号后进来自动切到当前号）
    LaunchedEffect(Unit) {
        backend.fetchProfileLikeFriends { snap ->
            if (snap != null) friendSnap = snap
        }
    }

    // 合并好友列表中已有好友 + 手动输入过但暂未出现在列表里的 QQ 号，已勾选的排在前面
    val displayFriends = remember(friendSnap, selectedSet, query) {
        val base = LinkedHashMap<String, ProfileFriend>()
        friendSnap?.friends.orEmpty().forEach { base[it.uin] = it }
        selectedSet.forEach { u -> if (u !in base) base[u] = ProfileFriend(u, u) }
        val filtered = if (query.isBlank()) base.values.toList() else {
            base.values.filter { it.name.contains(query, ignoreCase = true) || it.uin.contains(query) }
        }
        filtered.sortedWith(compareByDescending<ProfileFriend> { it.uin in selectedSet }.thenBy { it.name.lowercase() })
    }

    fun toggleFriend(uin: String) {
        if (activeUin.isEmpty()) {
            toast.show("请先点「刷新当前号好友」确认当前登录 QQ")
            return
        }
        val next = selectedSet.toMutableSet()
        if (uin in next) next.remove(uin) else next.add(uin)
        backend.setProfileLikeTargetsFor(activeUin, next)
        live.refresh()
    }

    Box(Modifier.fillMaxSize()) {
        Page("好友名片赞", onBack = onBack, subtitle = "独立于宠物托管，按当前登录 QQ 分别保存勾选名单。") {
            // ── 当前账号与手动一键点赞 ──
            item(key = "account_card") {
                AevumCard(modifier = Modifier.padding(top = Space.md), contentPadding = PaddingValues(Space.lg)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GlyphBadge(Glyphs.Sparkle, c.accent, size = 38.dp)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (activeUin.isNotEmpty()) "当前 QQ：$activeUin" else "尚未读取当前 QQ",
                                style = AevumType.bodyStrong,
                                color = c.ink,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                when {
                                    friendSnap != null -> (if (friendSnap!!.svip) "SVIP · 自动点满 20 赞/人" else "普通号 · 自动点满 10 赞/人") + " · 已勾 ${selectedSet.size} 人"
                                    activeUin.isNotEmpty() -> "已勾 ${selectedSet.size} 人 · 点击下方刷新可自动识别 SVIP"
                                    else -> "请确认 QQ 已登录，然后点下方刷新好友"
                                },
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                        }
                        if (friendSnap != null) {
                            Pill(if (friendSnap!!.svip) "20赞" else "10赞", if (friendSnap!!.svip) c.accent else c.inkMuted)
                        }
                    }
                    if (allAccountCounts.size > 1) {
                        Spacer(Modifier.height(Space.xs))
                        Text(
                            "已保存多号名单：" + allAccountCounts.entries.joinToString(" ｜ ") { "${it.key}（${it.value}人）" },
                            style = AevumType.caption,
                            color = c.inkMuted,
                        )
                    }
                    Spacer(Modifier.height(Space.md))
                    AevumButton(
                        text = if (likeStatus?.pending == true) "正在点赞…" else "立即一键点赞（已勾 ${selectedSet.size} 人）",
                        glyph = Glyphs.Check,
                        enabled = likeStatus?.pending != true,
                        onClick = {
                            if (activeUin.isEmpty()) {
                                toast.show("请先刷新确认当前登录 QQ")
                            } else if (selectedSet.isEmpty()) {
                                toast.show("请先在下方勾选要点赞的好友")
                            } else {
                                haptics.confirm()
                                backend.runManual(ManualAction.PROFILE_LIKE)
                            }
                        },
                    )
                    if (likeStatus != null) {
                        Spacer(Modifier.height(Space.sm))
                        FadingText(likeStatus.text, AevumType.caption, if (likeStatus.pending) c.accent else c.inkMuted)
                    }
                    Spacer(Modifier.height(Space.sm))
                    AevumButton(
                        text = if (fetchStatus?.pending == true) "正在读取 QQ 好友…" else "刷新当前号好友列表",
                        glyph = Glyphs.Refresh,
                        tone = ButtonTone.SECONDARY,
                        enabled = fetchStatus?.pending != true,
                        onClick = {
                            backend.fetchProfileLikeFriends { snap ->
                                if (snap != null) {
                                    friendSnap = snap
                                    toast.show("已同步 ${snap.selfUin} 的好友（${snap.friends.size} 人）")
                                } else {
                                    toast.show(backend.profileLikeFriendsStatus?.text ?: "未能读取好友，请确认 QQ 已登录")
                                }
                            }
                        },
                    )
                    if (fetchStatus != null && !fetchStatus.pending) {
                        Spacer(Modifier.height(Space.xs))
                        Text(fetchStatus.text, style = AevumType.caption, color = c.inkMuted)
                    }
                }
            }

            // ── 每日自动点赞时间 ──
            item(key = "schedule_label") { SectionLabel("自动点赞定时") }
            item(key = "schedule_card") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .toggleable(
                                value = autoOn,
                                role = Role.Switch,
                                onValueChange = { v ->
                                    if (v) haptics.toggleOn() else haptics.toggleOff()
                                    backend.setToggle(SettingKeys.PROFILE_LIKE_ON.key, v, Backend.SETOPT)
                                    live.refresh()
                                },
                            )
                            .semantics { stateDescription = if (autoOn) "已开启" else "已关闭" }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlyphBadge(Glyphs.Clock, c.ink, size = 34.dp, background = c.sunken)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text("开启每日自动点赞", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (autoOn) "独立于宠物托管开关；到点自动给当前登录 QQ 已勾选好友点满赞。"
                                else "关闭后仅通过手动按钮点赞。",
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                        }
                        Spacer(Modifier.width(Space.md))
                        AevumSwitch(autoOn)
                    }
                    Hairline(inset = 62.dp)
                    ListRow(
                        title = "自动点赞时间",
                        summary = "每天 ${formatMinutesOfDay(atMin)}（底层自动加 30～240 秒随机抖动防风控）",
                        glyph = Glyphs.Calendar,
                        onClick = { showTimeSheet = true },
                        trailing = {
                            Text(formatMinutesOfDay(atMin), style = AevumType.bodyStrong, color = c.accent)
                            Spacer(Modifier.width(Space.xs))
                            Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                        },
                    )
                }
            }

            // ── 好友勾选列表 ──
            item(key = "friends_label") {
                SectionLabel(
                    if (activeUin.isNotEmpty()) "点赞好友（$activeUin · 已选 ${selectedSet.size}）" else "点赞好友",
                )
            }
            item(key = "search_bar") {
                Column {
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
                            if (query.isEmpty()) Text("搜备注、昵称或 QQ 号", style = AevumType.body, color = c.inkMuted)
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = AevumType.body.copy(color = c.ink),
                                cursorBrush = SolidColor(c.accent),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    Spacer(Modifier.height(Space.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                        AevumButton(
                            text = "手动加 QQ 号",
                            glyph = Glyphs.Plus,
                            tone = ButtonTone.GHOST,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (activeUin.isEmpty()) toast.show("请先点上方「刷新当前号好友」")
                                else showAddUinSheet = true
                            },
                        )
                        AevumButton(
                            text = "清空已选",
                            glyph = Glyphs.Trash,
                            tone = ButtonTone.GHOST,
                            modifier = Modifier.weight(1f),
                            enabled = selectedSet.isNotEmpty(),
                            onClick = {
                                if (activeUin.isNotEmpty()) {
                                    backend.setProfileLikeTargetsFor(activeUin, emptyList())
                                    live.refresh()
                                    toast.show("已清空当前账号的点赞名单")
                                }
                            },
                        )
                    }
                }
            }

            if (displayFriends.isEmpty()) {
                item(key = "empty_friends") {
                    AevumCard(contentPadding = PaddingValues(Space.lg)) {
                        Text(
                            if (friendSnap == null) "还没有同步到好友列表。请确认 QQ 在运行并已登录，点上方「刷新当前号好友列表」即可加载。"
                            else "没有匹配「$query」的好友。",
                            style = AevumType.body,
                            color = c.inkMuted,
                        )
                    }
                }
            } else {
                itemsIndexed(displayFriends, key = { _, f -> "pl_${f.uin}" }) { idx, f ->
                    val checked = f.uin in selectedSet
                    val src = remember { MutableInteractionSource() }
                    AevumCard(
                        modifier = Modifier.padding(bottom = Space.xs),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .clickable(
                                    interactionSource = src,
                                    indication = LocalIndication.current,
                                    role = Role.Checkbox,
                                ) {
                                    haptics.segment()
                                    toggleFriend(f.uin)
                                }
                                .padding(horizontal = Space.lg, vertical = Space.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    f.name,
                                    style = AevumType.bodyStrong,
                                    color = if (checked) c.accent else c.ink,
                                )
                                Text(f.uin, style = AevumType.caption, color = c.inkMuted)
                            }
                            if (checked) {
                                Icon(Glyphs.Check, contentDescription = "已勾选", tint = c.accent, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
        ToastHost(toast)
    }

    if (showTimeSheet) {
        ProfileLikeTimeSheet(
            initialMin = atMin,
            onDismiss = { showTimeSheet = false },
            onSave = { m ->
                showTimeSheet = false
                backend.setProfileLikeTime(m)
                live.refresh()
                toast.show("自动点赞时间已设为 ${formatMinutesOfDay(m)}")
            },
        )
    }

    if (showAddUinSheet) {
        AddUinSheet(
            onDismiss = { showAddUinSheet = false },
            onAdd = { u ->
                showAddUinSheet = false
                if (u == activeUin) {
                    toast.show("不能添加自己")
                } else {
                    backend.setProfileLikeTargetsFor(activeUin, selectedSet + u)
                    live.refresh()
                    toast.show("已勾选 $u")
                }
            },
        )
    }
}

@Composable
private fun ProfileLikeTimeSheet(initialMin: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    val c = Aevum.colors
    var hour by remember(initialMin) { mutableIntStateOf((initialMin / 60).coerceIn(0, 23)) }
    var minute by remember(initialMin) { mutableIntStateOf((initialMin % 60).coerceIn(0, 59)) }
    val presets = listOf(7 * 60 + 30, 8 * 60 + 30, 12 * 60, 21 * 60)

    AevumSheet(
        onDismiss = onDismiss,
        title = "自动点赞时间",
        subtitle = "到点后会自动附加 30～240 秒随机抖动再执行。",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.sm), modifier = Modifier.fillMaxWidth()) {
            presets.forEach { p ->
                val active = hour * 60 + minute == p
                AevumButton(
                    text = formatMinutesOfDay(p),
                    tone = if (active) ButtonTone.PRIMARY else ButtonTone.SECONDARY,
                    modifier = Modifier.weight(1f),
                    onClick = { hour = p / 60; minute = p % 60 },
                )
            }
        }
        Spacer(Modifier.height(Space.lg))
        Text("小时", style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(Space.xs))
        NumberStepper(hour, 0..23, "时", onChange = { hour = it }, presets = listOf(7, 8, 12, 21), step = 1)
        Spacer(Modifier.height(Space.md))
        Text("分钟", style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(Space.xs))
        NumberStepper(minute, 0..59, "分", onChange = { minute = it }, presets = listOf(0, 15, 30, 45), step = 5)
        Spacer(Modifier.height(Space.lg))
        AevumButton("保存（${formatMinutesOfDay(hour * 60 + minute)}）", onClick = { onSave(hour * 60 + minute) })
    }
}

@Composable
private fun AddUinSheet(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    val c = Aevum.colors
    var text by remember { mutableStateOf("") }
    val valid = text.trim().let { it.length in 5..12 && it.all(Char::isDigit) }
    AevumSheet(onDismiss = onDismiss, title = "手动添加好友 QQ 号", subtitle = "直接输入要勾选点赞的好友 QQ 号。") {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.md))
                .background(c.sunken)
                .padding(horizontal = Space.md, vertical = Space.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                if (text.isEmpty()) Text("输入纯数字 QQ 号", style = AevumType.body, color = c.inkMuted)
                BasicTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit).take(12) },
                    singleLine = true,
                    textStyle = AevumType.body.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Spacer(Modifier.height(Space.lg))
        AevumButton("添加到点赞名单", enabled = valid, onClick = { onAdd(text.trim()) })
    }
}

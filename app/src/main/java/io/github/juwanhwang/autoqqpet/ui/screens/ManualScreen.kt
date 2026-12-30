package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    var showQuickSparkSheet by remember { mutableStateOf(false) }
    var showDailySparkTimeSheet by remember { mutableStateOf(false) }

    // 订阅设置与主存名册变化
    val dataVersion = live.dataVersion
    val quickSparkMap = remember(dataVersion, backend.observe()) {
        ProfileLikeTargets.parse(backend.quickSparkTargetsJson())
    }
    val dailySparkOn = backend.bool(SettingKeys.DAILY_SPARK_ON.key, false)
    val dailySparkMin = backend.int(SettingKeys.DAILY_SPARK_AT_MIN.key, 8 * 60 + 20).coerceIn(0, 1439)
    val dailySparkTime = formatManualMinutes(dailySparkMin)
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
                    Hairline(inset = 62.dp)
                    val quickSummary = if (quickSparkMap.isEmpty()) {
                        "按 QQ 号单独配置要踩的固定好友（适合副号只踩 3~4 人）；留空账号默认沿用宠物好友列表。"
                    } else {
                        "已配专属名单：" + quickSparkMap.entries.joinToString(" ｜ ") { "${it.key}（${it.value.size}人）" } + "；其余账号沿用宠物好友列表。"
                    }
                    ListRow(
                        title = "快捷踩踩多号名单",
                        summary = quickSummary,
                        glyph = Glyphs.Users,
                        glyphTint = c.accent,
                        onClick = { showQuickSparkSheet = true },
                        trailing = {
                            Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                        },
                    )
                    Hairline(inset = 62.dp)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .toggleable(
                                value = dailySparkOn,
                                role = Role.Switch,
                                onValueChange = { v ->
                                    if (v) haptics.toggleOn() else haptics.toggleOff()
                                    backend.setToggle(SettingKeys.DAILY_SPARK_ON.key, v, Backend.SETOPT)
                                    toast.show(if (v) "已开启定时自动踩一踩（每天 $dailySparkTime）" else "已关闭定时自动踩一踩")
                                },
                            )
                            .semantics { stateDescription = if (dailySparkOn) "已开启" else "已关闭" }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlyphBadge(Glyphs.Flame, if (dailySparkOn) c.accent else c.ink, size = 34.dp, background = c.sunken)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text("定时自动踩一踩", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            FadingText(
                                if (dailySparkOn) {
                                    "每天 $dailySparkTime 自动踩一踩（独立于托管；已配专属名单优先按名单踩，自动跳过今天已踩好友）。"
                                } else {
                                    "关闭后仅手动触发；开启后每天到点自动踩一踩，不受主托管开关影响。"
                                },
                                AevumType.caption,
                                c.inkMuted,
                            )
                        }
                        Spacer(Modifier.width(Space.md))
                        AevumSwitch(dailySparkOn)
                    }
                    Hairline(inset = 62.dp)
                    ListRow(
                        title = "定时踩踩时间",
                        summary = if (dailySparkOn) {
                            "每天 $dailySparkTime 触发（自动附加随机抖动，并与名片赞/每日分享错峰）"
                        } else {
                            "未开启 · 开启「定时自动踩一踩」后每天 $dailySparkTime 触发"
                        },
                        glyph = Glyphs.Clock,
                        glyphTint = if (dailySparkOn) c.accent else c.inkMuted,
                        onClick = { showDailySparkTimeSheet = true },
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

    if (showQuickSparkSheet) {
        QuickSparkTargetsSheet(
            backend = backend,
            onDismiss = { showQuickSparkSheet = false },
            onSaved = { msg ->
                live.refresh()
                toast.show(msg)
            },
        )
    }

    if (showDailySparkTimeSheet) {
        DailySparkTimeSheet(
            initialMin = dailySparkMin,
            onDismiss = { showDailySparkTimeSheet = false },
            onSave = { m ->
                showDailySparkTimeSheet = false
                backend.setDailySparkTime(m)
                live.refresh()
                toast.show(
                    if (dailySparkOn) {
                        "定时踩踩时间已设为 ${formatManualMinutes(m)}"
                    } else {
                        "定时踩踩时间已设为 ${formatManualMinutes(m)}（未开启定时，打开上方开关后生效）"
                    },
                )
            },
        )
    }
}

private fun formatManualMinutes(min: Int): String {
    val clamped = min.coerceIn(0, 1439)
    return "%02d:%02d".format(clamped / 60, clamped % 60)
}

@Composable
private fun DailySparkTimeSheet(initialMin: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    val c = Aevum.colors
    var hour by remember(initialMin) { mutableIntStateOf((initialMin / 60).coerceIn(0, 23)) }
    var minute by remember(initialMin) { mutableIntStateOf((initialMin % 60).coerceIn(0, 59)) }
    val presets = listOf(15, 7 * 60 + 30, 8 * 60 + 20, 21 * 60)

    AevumSheet(
        onDismiss = onDismiss,
        title = "定时踩踩时间",
        subtitle = "到点后自动附加 30～240 秒随机抖动，并避开每日分享与名片赞时间窗。",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.sm), modifier = Modifier.fillMaxWidth()) {
            presets.forEach { p ->
                val active = hour * 60 + minute == p
                AevumButton(
                    text = formatManualMinutes(p),
                    tone = if (active) ButtonTone.PRIMARY else ButtonTone.SECONDARY,
                    modifier = Modifier.weight(1f),
                    onClick = { hour = p / 60; minute = p % 60 },
                )
            }
        }
        Spacer(Modifier.height(Space.lg))
        Text("小时", style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(Space.xs))
        NumberStepper(hour, 0..23, "时", onChange = { hour = it }, presets = listOf(0, 7, 8, 21), step = 1)
        Spacer(Modifier.height(Space.md))
        Text("分钟", style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(Space.xs))
        NumberStepper(minute, 0..59, "分", onChange = { minute = it }, presets = listOf(0, 15, 30, 45), step = 5)
        Spacer(Modifier.height(Space.lg))
        AevumButton("保存（${formatManualMinutes(hour * 60 + minute)}）", onClick = { onSave(hour * 60 + minute) })
    }
}

@Composable
private fun QuickSparkTargetsSheet(
    backend: Backend,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    @Suppress("UNUSED_VARIABLE") val prefsVer = backend.observe()
    val accounts = remember(prefsVer) { backend.knownAccountUins() }
    var selectedAccount by remember { mutableStateOf(accounts.firstOrNull().orEmpty()) }
    LaunchedEffect(accounts) {
        if (selectedAccount.isBlank() && accounts.isNotEmpty()) {
            selectedAccount = accounts.first()
        }
    }
    var customAccountInput by remember { mutableStateOf("") }
    var addFriendInput by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var friendSnap by remember(selectedAccount) { mutableStateOf(backend.cachedProfileFriends(selectedAccount)) }

    val quickJson = backend.quickSparkTargetsJson()
    val likeJson = backend.profileLikeTargetsJson()
    val selectedTargets = remember(quickJson, selectedAccount) {
        ProfileLikeTargets.targetsFor(quickJson, selectedAccount).toSet()
    }
    val likeTargetsForAccount = remember(likeJson, selectedAccount) {
        ProfileLikeTargets.targetsFor(likeJson, selectedAccount)
    }
    val displayFriends = remember(friendSnap, selectedTargets, query) {
        val map = LinkedHashMap<String, ProfileFriend>()
        friendSnap?.friends.orEmpty().forEach { map[it.uin] = it }
        selectedTargets.forEach { u -> if (u !in map) map[u] = ProfileFriend(u, u) }
        val filtered = if (query.isBlank()) map.values.toList() else {
            map.values.filter { it.name.contains(query, ignoreCase = true) || it.uin.contains(query) }
        }
        filtered.sortedWith(compareByDescending<ProfileFriend> { it.uin in selectedTargets }.thenBy { it.name.lowercase() })
    }

    fun saveFor(acct: String, next: Collection<String>, msg: String) {
        if (acct.isBlank() || !acct.all(Char::isDigit)) return
        backend.setQuickSparkTargetsFor(acct, next)
        onSaved(msg)
    }

    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = "快捷踩踩多号名单",
        subtitle = "按 QQ 号保存。已选好友的账号只踩所选好友，留空则沿用宠物好友列表。",
    ) {
        LazyColumn(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = Space.sm),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            item(key = "accounts") {
                Column {
                    Text("选择要配置的 QQ 号", style = AevumType.label, color = c.inkMuted)
                    Spacer(Modifier.height(Space.xs))
                    if (accounts.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            accounts.forEach { acct ->
                                val active = acct == selectedAccount
                                val cnt = ProfileLikeTargets.targetsFor(quickJson, acct).size
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (active) c.accent else c.sunken)
                                        .selectable(selected = active, role = Role.RadioButton) {
                                            haptics.tick()
                                            selectedAccount = acct
                                        }
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        if (cnt > 0) "$acct（${cnt}人）" else acct,
                                        style = AevumType.caption,
                                        color = if (active) c.surface else c.ink,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item(key = "switch_account") {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(Radius.md))
                            .background(c.sunken)
                            .padding(horizontal = Space.md, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (customAccountInput.isEmpty()) {
                            Text(
                                "输入副号 QQ 切换配置", style = AevumType.caption, color = c.inkMuted,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = customAccountInput,
                            onValueChange = { s -> customAccountInput = s.filter(Char::isDigit).take(15) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            textStyle = AevumType.body.copy(color = c.ink),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    AevumButton(
                        "切换",
                        fill = false,
                        enabled = customAccountInput.length >= 5,
                        tone = ButtonTone.SECONDARY,
                        onClick = {
                            haptics.tick()
                            selectedAccount = customAccountInput
                            customAccountInput = ""
                        },
                    )
                }
            }
            item(key = "friend_actions") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Box(Modifier.weight(1f)) {
                        AevumButton(
                            "读取当前号好友",
                            tone = ButtonTone.SECONDARY,
                            glyph = Glyphs.Refresh,
                            onClick = {
                                haptics.tick()
                                backend.fetchProfileLikeFriends { snap ->
                                    if (snap != null) {
                                        selectedAccount = snap.selfUin
                                        friendSnap = snap
                                        onSaved("已加载账号 ${snap.selfUin} 好友 ${snap.friends.size} 人")
                                    } else {
                                        onSaved("未读到当前登录 QQ 好友，请确认 QQ 已登录")
                                    }
                                }
                            },
                        )
                    }
                    if (selectedAccount.isNotEmpty() && likeTargetsForAccount.isNotEmpty()) {
                        Box(Modifier.weight(1f)) {
                            AevumButton(
                                "导入名片赞（${likeTargetsForAccount.size}人）",
                                tone = ButtonTone.SECONDARY,
                                onClick = {
                                    haptics.confirm()
                                    val merged = (selectedTargets + likeTargetsForAccount).distinct()
                                    saveFor(selectedAccount, merged, "已为 $selectedAccount 导入 ${merged.size} 位好友")
                                },
                            )
                        }
                    }
                }
            }
            if (selectedAccount.isNotEmpty()) {
                item(key = "add_friend") {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Space.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(Radius.md))
                                .background(c.sunken)
                                .padding(horizontal = Space.md, vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (addFriendInput.isEmpty()) {
                                Text(
                                    "手填要踩的 QQ 号（可逗号分隔）", style = AevumType.caption, color = c.inkMuted,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = addFriendInput,
                                onValueChange = { addFriendInput = it },
                                singleLine = true,
                                textStyle = AevumType.body.copy(color = c.ink),
                                cursorBrush = SolidColor(c.accent),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        AevumButton(
                            "添加",
                            fill = false,
                            enabled = addFriendInput.any(Char::isDigit),
                            onClick = {
                                val added = addFriendInput.split(Regex("[,，\\s]+"))
                                    .map { it.trim() }
                                    .filter { it.length >= 5 && it.all(Char::isDigit) && it != selectedAccount }
                                if (added.isNotEmpty()) {
                                    haptics.confirm()
                                    val next = (selectedTargets + added).distinct()
                                    saveFor(selectedAccount, next, "账号 $selectedAccount 已保存 ${next.size} 位踩踩好友")
                                    addFriendInput = ""
                                }
                            },
                        )
                    }
                }
                if (displayFriends.isNotEmpty() || query.isNotEmpty()) {
                    item(key = "search") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.md))
                                .background(c.sunken)
                                .padding(horizontal = Space.md, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Glyphs.Search, null, tint = c.inkMuted, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(Space.sm))
                            Box(Modifier.weight(1f)) {
                                if (query.isEmpty()) Text("搜昵称或 QQ 号（当前已选 ${selectedTargets.size} 人）", style = AevumType.caption, color = c.inkMuted)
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
                    }
                    if (displayFriends.isEmpty()) {
                        item(key = "empty_search") {
                            Text("没有匹配的好友", style = AevumType.caption, color = c.inkMuted)
                        }
                    }
                    items(displayFriends, key = { it.uin }) { f ->
                        val checked = f.uin in selectedTargets
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(Radius.sm))
                                .toggleable(value = checked, role = Role.Checkbox) {
                                    haptics.tick()
                                    val next = selectedTargets.toMutableSet()
                                    if (checked) next.remove(f.uin) else next.add(f.uin)
                                    saveFor(selectedAccount, next, "账号 $selectedAccount 已选 ${next.size} 人")
                                }
                                .padding(horizontal = Space.sm, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(f.name.ifBlank { f.uin }, style = AevumType.bodyStrong, color = c.ink)
                                Text(f.uin, style = AevumType.caption, color = c.inkMuted)
                            }
                            if (checked) {
                                Icon(Glyphs.Check, contentDescription = "已选", tint = c.accent, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                if (selectedTargets.isNotEmpty()) {
                    item(key = "clear_targets") {
                        AevumButton(
                            "清空该号专属名单（改用宠物好友列表）",
                            tone = ButtonTone.GHOST,
                            onClick = {
                                haptics.tick()
                                saveFor(selectedAccount, emptyList(), "已清空账号 $selectedAccount 专属名单，改用宠物好友列表")
                            },
                        )
                    }
                }
            }
        }
    }
}

internal fun fmtFatigueMin(min: Int): String {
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
internal fun AlignFatigueSheet(
    planningMin: Int,
    doneMin: Int,
    tired: Boolean,
    hiredMin: Int = 0,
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

    val hiredSubtitle = if (hiredMin > 0) {
        "\n今日被雇时长：${fmtFatigueMin(hiredMin)} / 4小时（独立不疲劳上限，不计入自家疲劳）"
    } else {
        "\n被雇佣享有独立 4 小时不疲劳上限，已与自家学工疲劳分开计算。"
    }
    AevumSheet(
        onDismiss = onDismiss,
        title = "对齐当日疲劳值",
        subtitle = "自家规划疲劳：${fmtFatigueMin(planningMin)}${if (tired) "（已达 8h 疲劳线）" else ""} · 已完成学工：${fmtFatigueMin(doneMin)}$hiredSubtitle",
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
            "自动清理历史被拒/提前召回的虚算时长、剔除被雇佣时长、归零人工偏移，并立即刷新自家疲劳状态与排班进度。",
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
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("共 ${roster.size} 位好友", style = AevumType.label, color = c.inkMuted, modifier = Modifier.weight(1f))
                Text(
                    "刷新好友列表",
                    style = AevumType.label,
                    color = c.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(Radius.sm))
                        .clickable(role = Role.Button) { haptics.tick(); onRefresh() }
                        .padding(horizontal = Space.sm, vertical = Space.xs),
                )
            }
            if (shown.isEmpty()) {
                Text("没有匹配的好友", style = AevumType.caption, color = c.inkMuted, modifier = Modifier.padding(vertical = Space.md))
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = Space.sm),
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
            }
            Spacer(Modifier.height(Space.md))
            val pickedName = roster.firstOrNull { it.first == pickedUin }?.second.orEmpty()
            if (currentUin.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    AevumButton("清除已选", onClick = { haptics.tick(); onSelect("", "") }, tone = ButtonTone.SECONDARY, modifier = Modifier.weight(1f))
                    AevumButton(
                        "保存",
                        enabled = pickedUin.isNotEmpty(),
                        onClick = {
                            haptics.confirm()
                            onSelect(pickedUin, pickedName)
                        },
                        modifier = Modifier.weight(2f),
                    )
                }
            } else {
                AevumButton(
                    "保存",
                    enabled = pickedUin.isNotEmpty(),
                    onClick = {
                        haptics.confirm()
                        onSelect(pickedUin, pickedName)
                    },
                )
            }
        }
    }
}

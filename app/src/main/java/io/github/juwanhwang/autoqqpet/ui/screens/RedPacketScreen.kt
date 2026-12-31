package io.github.juwanhwang.autoqqpet.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.juwanhwang.autoqqpet.keepalive.RedPacketPushListenerService
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketTarget
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.ui.Route
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumDialogHost
import io.github.juwanhwang.autoqqpet.ui.components.AevumSheet
import io.github.juwanhwang.autoqqpet.ui.components.AevumSwitch
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.components.GlyphBadge
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.components.Hairline
import io.github.juwanhwang.autoqqpet.ui.components.NumberStepper
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.components.SectionLabel
import io.github.juwanhwang.autoqqpet.ui.components.SegmentOption
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedPicker
import io.github.juwanhwang.autoqqpet.ui.components.ToastHost
import io.github.juwanhwang.autoqqpet.ui.components.rememberToast
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

/**
 * 三级配置页：设置 → 特殊功能（非QQ宠物）→ 自动抢红包。
 */
@Composable
fun RedPacketScreen(
    live: LiveState,
    onBack: () -> Unit,
    onOpen: (Route) -> Unit = {},
) {
    val backend = live.backend
    val context = LocalContext.current
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val toast = rememberToast()
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val delayBringIntoView = remember { BringIntoViewRequester() }
    val thanksBringIntoView = remember { BringIntoViewRequester() }
    var delayFocused by remember { mutableStateOf(false) }
    var thanksFocused by remember { mutableStateOf(false) }

    LaunchedEffect(delayFocused, imeBottomPx) {
        if (delayFocused && imeBottomPx > 0) {
            withFrameNanos { }
            delayBringIntoView.bringIntoView()
        }
    }
    LaunchedEffect(thanksFocused, imeBottomPx) {
        if (thanksFocused && imeBottomPx > 0) {
            withFrameNanos { }
            thanksBringIntoView.bringIntoView()
        }
    }

    @Suppress("UNUSED_VARIABLE") val dataVersion = live.dataVersion
    var dialog by remember { mutableStateOf<DialogSpec?>(null) }
    var showTargetSheet by remember { mutableStateOf(false) }
    var showKeywordSheet by remember { mutableStateOf(false) }
    var showLogSheet by remember { mutableStateOf(false) }
    var contactSnap by remember { mutableStateOf(backend.cachedRedPacketContacts()) }

    val enabled = backend.bool(SettingKeys.RED_PACKET_ON.key, false)
    val listMode = RedPacketPolicy.ListMode.of(backend.string(SettingKeys.RED_PACKET_LIST_MODE.key, "wl"))
    val selectedGroups = remember(backend.string(SettingKeys.RED_PACKET_GROUPS.key, "")) {
        RedPacketPolicy.parseIdCsv(backend.string(SettingKeys.RED_PACKET_GROUPS.key, ""))
    }
    val selectedFriends = remember(backend.string(SettingKeys.RED_PACKET_FRIENDS.key, "")) {
        RedPacketPolicy.parseIdCsv(backend.string(SettingKeys.RED_PACKET_FRIENDS.key, ""))
    }
    val skipSelf = backend.bool(SettingKeys.RED_PACKET_SKIP_SELF.key, true)
    val normalOn = backend.bool(SettingKeys.RED_PACKET_NORMAL_ON.key, true)
    val passwordOn = backend.bool(SettingKeys.RED_PACKET_PASSWORD_ON.key, true)
    val voiceOn = backend.bool(SettingKeys.RED_PACKET_VOICE_ON.key, false)
    val keywordFilterOn = backend.bool(SettingKeys.RED_PACKET_KEYWORD_FILTER_ON.key, true)
    val rawFilterKeywords = backend.string(
        SettingKeys.RED_PACKET_FILTER_KEYWORDS.key,
        RedPacketPolicy.DEFAULT_FILTER_KEYWORDS,
    )
    val filterKeywords = remember(rawFilterKeywords) {
        RedPacketPolicy.parseKeywords(rawFilterKeywords)
    }
    val notifyOn = backend.bool(SettingKeys.RED_PACKET_NOTIFY_ON.key, true)
    val keepAliveOn = backend.bool(SettingKeys.RED_PACKET_KEEPALIVE_ON.key, false)
    val keepAliveIntervalMin = backend.int(
        SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN.key,
        RedPacketPolicy.KEEPALIVE_DEFAULT_INTERVAL_MIN,
    ).coerceIn(RedPacketPolicy.KEEPALIVE_MIN_INTERVAL_MIN, RedPacketPolicy.KEEPALIVE_MAX_INTERVAL_MIN)
    val pushWakeOn = backend.bool(SettingKeys.RED_PACKET_PUSH_WAKE_ON.key, false)
    var pushPermGranted by remember { mutableStateOf(RedPacketPushListenerService.isPermissionGranted(context)) }
    val lifecycleOwner = context as? LifecycleOwner
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                pushPermGranted = RedPacketPushListenerService.isPermissionGranted(context)
                if (pushPermGranted && pushWakeOn && enabled) {
                    RedPacketPushListenerService.ensureBound(context)
                }
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }
    val delayMode = RedPacketPolicy.DelayMode.of(backend.string(SettingKeys.RED_PACKET_DELAY_MODE.key, "range"))
    val fixedMs = backend.int(SettingKeys.RED_PACKET_DELAY_FIXED_MS.key, 1500)
    val minMs = backend.int(SettingKeys.RED_PACKET_DELAY_MIN_MS.key, 1000)
    val maxMs = backend.int(SettingKeys.RED_PACKET_DELAY_MAX_MS.key, 2500)
    val thanksOn = backend.bool(SettingKeys.RED_PACKET_THANKS_ON.key, false)
    val thanksDelaySec = backend.int(SettingKeys.RED_PACKET_THANKS_DELAY_SEC.key, 3)
    val storedThanksText = backend.string(SettingKeys.RED_PACKET_THANKS_TEXT.key, RedPacketPolicy.DEFAULT_THANKS_TEXT)
    val fetchStatus = backend.redPacketContactsStatus
    val sweepStatus = backend.redPacketSweepStatus

    var fixedDraft by remember(fixedMs) { mutableStateOf(fixedMs.toString()) }
    var minDraft by remember(minMs) { mutableStateOf(minMs.toString()) }
    var maxDraft by remember(maxMs) { mutableStateOf(maxMs.toString()) }
    var thanksDraft by remember(storedThanksText) { mutableStateOf(storedThanksText) }

    val records = remember(dataVersion) { backend.readRedPacketRecords() }
    val runtimeLogs = remember(dataVersion) { backend.readRedPacketLogs() }
    val stats = remember(records, live.now / 60_000L) {
        RedPacketHistory.summarize(records, nowMs = live.now)
    }

    LaunchedEffect(Unit) {
        backend.syncRedPacketRecords()
        backend.syncRedPacketLogs()
        backend.fetchRedPacketContacts { snap ->
            if (snap != null) contactSnap = snap
        }
    }

    fun requestMasterToggle(next: Boolean) {
        haptics.tick()
        if (next) {
            dialog = redPacketEnableConfirmDialog {
                backend.setToggle(SettingKeys.RED_PACKET_ON.key, true, Backend.SETOPT)
                toast.show("自动抢红包已开启")
            }
        } else {
            backend.setToggle(SettingKeys.RED_PACKET_ON.key, false, Backend.SETOPT)
            toast.show("自动抢红包已关闭")
        }
    }

    fun saveFixedMs(raw: String) {
        val v = raw.trim().toIntOrNull()?.coerceIn(0, RedPacketPolicy.MAX_DELAY_MS)
        if (v == null) {
            toast.show("请输入 0 ~ ${RedPacketPolicy.MAX_DELAY_MS} 的整数毫秒")
            return
        }
        fixedDraft = v.toString()
        backend.setInt(SettingKeys.RED_PACKET_DELAY_FIXED_MS.key, v, Backend.SETOPT, null)
        focusManager.clearFocus()
        toast.show("已保存固定延迟 ${v}ms")
    }

    fun saveRangeMs(rawMin: String, rawMax: String) {
        val a = rawMin.trim().toIntOrNull()?.coerceIn(0, RedPacketPolicy.MAX_DELAY_MS)
        val b = rawMax.trim().toIntOrNull()?.coerceIn(0, RedPacketPolicy.MAX_DELAY_MS)
        if (a == null || b == null) {
            toast.show("请输入 0 ~ ${RedPacketPolicy.MAX_DELAY_MS} 的整数毫秒")
            return
        }
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        minDraft = lo.toString()
        maxDraft = hi.toString()
        backend.setInt(SettingKeys.RED_PACKET_DELAY_MIN_MS.key, lo, Backend.SETOPT, null)
        backend.setInt(SettingKeys.RED_PACKET_DELAY_MAX_MS.key, hi, Backend.SETOPT, null)
        focusManager.clearFocus()
        toast.show("已保存随机延迟 ${lo} ~ ${hi}ms")
    }

    fun saveThanksText(raw: String) {
        val clean = raw.trim().ifBlank { RedPacketPolicy.DEFAULT_THANKS_TEXT }
        thanksDraft = clean
        backend.setRedPacketThanksText(clean)
        focusManager.clearFocus()
        toast.show("已保存感谢文案：「$clean」")
    }

    Box(Modifier.fillMaxSize()) {
        Page(
            title = "自动抢红包",
            onBack = onBack,
            subtitle = "支持自动领取普通/拼手气/口令红包，语音红包直达提醒，支持关键词过滤与通知定位，独立于宠物托管。",
        ) {
            // ── 0. 领取统计（置顶） ──
            item(key = "stats_label") { SectionLabel("领取统计") }
            item(key = "stats_card") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    StatSummaryRow(
                        label = "今日",
                        value = "${stats.todayYuanText} 元（${stats.todayCount} 笔）",
                        accent = stats.todayFen > 0L,
                    )
                    Hairline(inset = Space.lg)
                    StatSummaryRow(
                        label = "本周",
                        value = if (stats.weekCount > 0) "${stats.weekYuanText} 元（${stats.weekCount} 笔）" else "${stats.weekYuanText} 元",
                        accent = stats.weekFen > 0L,
                    )
                    Hairline(inset = Space.lg)
                    StatSummaryRow(
                        label = "累计",
                        value = "${stats.totalYuanText} 元（${stats.grabbedCount} 笔）",
                        accent = stats.totalFen > 0L,
                    )
                    Hairline(inset = Space.lg)
                    StatSummaryRow(
                        label = "未抢到",
                        value = "${stats.missedCount} 次",
                        accent = false,
                    )
                    Hairline(inset = Space.lg)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable(onClickLabel = "查看全部抢红包记录") { onOpen(Route.RED_PACKET_STATS) }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("明细", style = AevumType.bodyStrong, color = c.ink, modifier = Modifier.weight(1f))
                        Text("点击查看全部记录", style = AevumType.body, color = c.inkMuted)
                        Spacer(Modifier.width(Space.xs))
                        Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                    }
                    Hairline(inset = Space.lg)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable(onClickLabel = "查看抢红包运行日志") {
                                haptics.tick()
                                backend.syncRedPacketLogs()
                                showLogSheet = true
                            }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("运行日志", style = AevumType.bodyStrong, color = c.ink, modifier = Modifier.weight(1f))
                        Text(
                            if (runtimeLogs.isEmpty()) "跳过原因 / 唤醒 / 拆包过程" else "最近 ${runtimeLogs.size} 条 · 点击查看",
                            style = AevumType.body,
                            color = c.inkMuted,
                        )
                        Spacer(Modifier.width(Space.xs))
                        Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                    }
                }
            }

            // ── 0.5 历史未领红包一键补领 ──
            item(key = "sweep_card") {
                Spacer(Modifier.height(Space.md))
                AevumCard(contentPadding = PaddingValues(Space.lg)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GlyphBadge(Glyphs.Refresh, if (sweepStatus?.running == true) c.accent else c.ink, size = 36.dp)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text("补领历史未领红包", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                sweepStatus?.text?.ifBlank { null }
                                    ?: "手动扫描 24 小时内未过期、未领完的群聊与私聊红包（严格遵守黑白名单、慢速 2~3.5s、不发感谢、遇风控即停）。",
                                style = AevumType.caption,
                                color = if (sweepStatus?.running == true) c.accent else c.inkMuted,
                            )
                        }
                    }
                    Spacer(Modifier.height(Space.md))
                    if (sweepStatus?.running == true) {
                        AevumButton(
                            text = "停止补领",
                            onClick = {
                                haptics.tick()
                                backend.cancelRedPacketSweep()
                            },
                            tone = ButtonTone.DANGER,
                        )
                    } else {
                        AevumButton(
                            text = "一键补领未领红包",
                            onClick = {
                                haptics.tick()
                                val scopeHint = if (listMode == RedPacketPolicy.ListMode.WHITELIST) {
                                    "当前为白名单模式：仅扫描已勾选的 ${selectedGroups.size} 个群聊与 ${selectedFriends.size} 位好友。"
                                } else {
                                    "当前为黑名单模式：将排除已勾选的 ${selectedGroups.size} 个群聊与 ${selectedFriends.size} 位好友，优先扫描近 24 小时活跃会话（最多 30 群 + 20 私聊）。"
                                }
                                dialog = DialogSpec(
                                    title = "一键补领历史未领红包？",
                                    message = "$scopeHint\n\n" +
                                        "• 群聊使用 QQ 官方未领红包接口，只查当前尚未领完的包；\n" +
                                        "• 每补领一个包间隔 2～3.5 秒，绝不自动发送感谢文案；\n" +
                                        "• 若触发安全/实名限制会立刻中止，补领结果自动计入上方统计。",
                                    confirm = "开始补领",
                                    dismiss = "取消",
                                    onConfirm = {
                                        backend.startRedPacketSweep { doneText ->
                                            if (doneText.isNotBlank()) toast.show(doneText.take(42))
                                        }
                                    },
                                )
                            },
                            tone = ButtonTone.SECONDARY,
                        )
                    }
                }
            }

            // ── 1. 总开关与状态 ──
            item(key = "master") {
                Spacer(Modifier.height(Space.md))
                AevumCard(contentPadding = PaddingValues(Space.lg)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(value = enabled, role = Role.Switch) { requestMasterToggle(it) }
                            .semantics { stateDescription = if (enabled) "已开启" else "已关闭" },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlyphBadge(Glyphs.Coin, if (enabled) c.accent else c.inkMuted, size = 38.dp)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text("启用自动抢红包", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (enabled) "已在 QQ 后台零 Hook 监听新红包" else "当前已关闭（零监听、零开销）",
                                style = AevumType.caption,
                                color = if (enabled) c.accent else c.inkMuted,
                            )
                        }
                        AevumSwitch(checked = enabled)
                    }
                    Spacer(Modifier.height(Space.md))
                    Hairline()
                    Spacer(Modifier.height(Space.md))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            val uinLabel = contactSnap?.selfUin?.ifBlank { backend.lastRedPacketUin() }.orEmpty()
                            Text(
                                if (uinLabel.isNotEmpty()) "当前 QQ：$uinLabel" else "未读取当前 QQ 群聊与好友",
                                style = AevumType.body,
                                color = c.ink,
                            )
                            Text(
                                fetchStatus?.text ?: if (contactSnap != null) {
                                    "已缓存 ${contactSnap!!.groups.size} 个群聊 · ${contactSnap!!.friends.size} 位好友"
                                } else {
                                    "点击右侧按钮从 QQ 拉取全部群聊与好友"
                                },
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                        }
                        Spacer(Modifier.width(Space.sm))
                        AevumButton(
                            text = if (fetchStatus?.pending == true) "刷新中" else "刷新列表",
                            onClick = {
                                backend.fetchRedPacketContacts { snap ->
                                    if (snap != null) contactSnap = snap
                                }
                            },
                            tone = ButtonTone.SECONDARY,
                            enabled = fetchStatus?.pending != true,
                            fill = false,
                        )
                    }
                    Spacer(Modifier.height(Space.sm))
                    Text(
                        "息屏提示：拆包延迟期间会自动持短期唤醒锁防休眠挂起；若息屏仍不触发，请把 QQ 设为电池无限制、允许后台运行，并移出系统/第三方墓碑冻结。",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
            }

            // ── 2. 黑白名单与目标选择 ──
            item(key = "list_label") { SectionLabel("名单模式与范围") }
            item(key = "list_card") {
                AevumCard(contentPadding = PaddingValues(Space.lg)) {
                    SegmentedPicker(
                        options = listOf(
                            SegmentOption(RedPacketPolicy.ListMode.WHITELIST.key, "白名单模式"),
                            SegmentOption(RedPacketPolicy.ListMode.BLACKLIST.key, "黑名单模式"),
                        ),
                        selectedKey = listMode.key,
                        onSelect = { key ->
                            backend.setChoice(SettingKeys.RED_PACKET_LIST_MODE.key, key, Backend.SETOPT)
                            toast.show(if (key == "wl") "已切换为白名单模式" else "已切换为黑名单模式")
                        },
                        contentDescription = "抢红包名单模式",
                    )
                    Spacer(Modifier.height(Space.sm))
                    Text(
                        if (listMode == RedPacketPolicy.ListMode.WHITELIST) {
                            "白名单：只抢勾选的群聊和好友；一个都不勾选则全都不抢。"
                        } else {
                            "黑名单：不抢勾选的群聊和好友；一个都不勾选则全部都抢。"
                        },
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                    Spacer(Modifier.height(Space.md))
                    Hairline()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 54.dp)
                            .clickable(onClickLabel = "选择群聊和好友") {
                                if (contactSnap == null) {
                                    backend.fetchRedPacketContacts { snap -> if (snap != null) contactSnap = snap }
                                }
                                showTargetSheet = true
                            }
                            .padding(top = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Glyphs.Users, null, tint = c.ink, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (listMode == RedPacketPolicy.ListMode.WHITELIST) "勾选白名单群聊与好友" else "勾选黑名单群聊与好友",
                                style = AevumType.bodyStrong,
                                color = c.ink,
                            )
                            Text(
                                "已选 ${selectedGroups.size} 个群聊 · ${selectedFriends.size} 位好友",
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                        }
                        Pill("${selectedGroups.size + selectedFriends.size} 项", if (selectedGroups.isNotEmpty() || selectedFriends.isNotEmpty()) c.accent else c.inkMuted)
                        Spacer(Modifier.width(Space.xs))
                        Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                    }
                }
            }

            // ── 3. 红包类型（三开关：普通及拼手气、口令、语音） ──
            item(key = "type_label") { SectionLabel("红包类型") }
            item(key = "type_card") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ToggleItemRow(
                        title = "普通及拼手气",
                        subtitle = if (normalOn) {
                            "自动领取普通红包、拼手气红包及给自己的专属红包（他人专属自动跳过）。"
                        } else {
                            "已关闭，遇到普通、拼手气或专属红包直接跳过。"
                        },
                        checked = normalOn,
                        onToggle = {
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_NORMAL_ON.key, it, Backend.SETOPT)
                        },
                    )
                    Hairline(inset = Space.lg)
                    ToggleItemRow(
                        title = "口令",
                        subtitle = if (passwordOn) {
                            "收到文字口令红包时先发口令文本再拆包；若被禁言发口令失败则自动取消。"
                        } else {
                            "已关闭，遇到文字口令红包直接跳过。"
                        },
                        checked = passwordOn,
                        onToggle = {
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_PASSWORD_ON.key, it, Backend.SETOPT)
                        },
                    )
                    Hairline(inset = Space.lg)
                    ToggleItemRow(
                        title = "语音（仅直达提醒）",
                        subtitle = if (voiceOn) {
                            "语音红包需真人录音通过腾讯语音识别，无法免录音直拆；开启后收到时立刻弹出通知，点击直达原消息手动按住抢。"
                        } else {
                            "已关闭，遇到语音红包直接跳过。"
                        },
                        checked = voiceOn,
                        onToggle = {
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_VOICE_ON.key, it, Backend.SETOPT)
                        },
                    )
                    if (!normalOn && !passwordOn && !voiceOn) {
                        Hairline(inset = Space.lg)
                        Text(
                            "提示：当前三个红包类型开关均已关闭，将不会自动抢任何红包。",
                            style = AevumType.caption,
                            color = c.care,
                            modifier = Modifier.padding(Space.lg),
                        )
                    }
                }
            }

            // ── 3.5 过滤规则（跳过自己 + 关键词过滤） ──
            item(key = "filter_label") { SectionLabel("过滤与防误抢") }
            item(key = "filter_card") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ToggleItemRow(
                        title = "不抢自己发的红包",
                        subtitle = if (skipSelf) "默认跳过自己发出的红包，避免自抢。" else "允许抢自己发出的群红包（私聊自发不可领，仍不发感谢）。",
                        checked = skipSelf,
                        onToggle = {
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_SKIP_SELF.key, it, Backend.SETOPT)
                        },
                    )
                    Hairline(inset = Space.lg)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .clickable(onClickLabel = "设置关键词过滤") {
                                haptics.tick()
                                showKeywordSheet = true
                            }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Glyphs.Shield,
                            null,
                            tint = if (keywordFilterOn && filterKeywords.isNotEmpty()) c.accent else c.inkMuted,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text("关键词过滤", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (!keywordFilterOn) {
                                    "已关闭（不按关键词过滤）"
                                } else {
                                    RedPacketPolicy.formatKeywordsPreview(filterKeywords)
                                },
                                style = AevumType.caption,
                                color = c.inkMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(Space.sm))
                        Pill(
                            text = when {
                                !keywordFilterOn -> "已关"
                                filterKeywords.isEmpty() -> "未设"
                                else -> "${filterKeywords.size} 词"
                            },
                            color = if (keywordFilterOn && filterKeywords.isNotEmpty()) c.accent else c.inkMuted,
                        )
                        Spacer(Modifier.width(Space.xs))
                        Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                    }
                }
            }

            // ── 3.8 领取成功通知 ──
            item(key = "notify_label") { SectionLabel("领取成功通知") }
            item(key = "notify_card") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ToggleItemRow(
                        title = "系统通知",
                        subtitle = "通知栏显示领取结果，点击定位原消息",
                        checked = notifyOn,
                        onToggle = {
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_NOTIFY_ON.key, it, Backend.SETOPT)
                        },
                    )
                }
            }

            // ── 3.9 后台与息屏增强（长连接保活 + 通知栏厂商推送唤醒） ──
            item(key = "screen_off_label") { SectionLabel("后台与息屏增强（可选）") }
            item(key = "screen_off_card") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ToggleItemRow(
                        title = "后台与息屏长连接保活",
                        subtitle = if (keepAliveOn) {
                            "退后台及息屏期间每 ${keepAliveIntervalMin} 分钟静默唤醒 QQ 并维护消息监听与 MSF 绑定，缓解系统冻结/墓碑导致的收不到消息（略增耗电）。"
                        } else {
                            "默认关闭。部分系统在 QQ 退后台或息屏后会冻结长连接，开启后可定期静默维护连接活跃。"
                        },
                        checked = keepAliveOn,
                        onToggle = { on ->
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_KEEPALIVE_ON.key, on, Backend.SETOPT)
                            toast.show(if (on) "已开启后台与息屏保活（每 ${keepAliveIntervalMin} 分钟）" else "已关闭后台与息屏保活")
                        },
                    )
                    if (keepAliveOn) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = Space.lg, end = Space.lg, bottom = Space.md),
                        ) {
                            Text(
                                "保活探测间隔",
                                style = AevumType.caption,
                                color = c.inkMuted,
                            )
                            Spacer(Modifier.height(Space.xs))
                            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                                listOf(1, 2, 3, 5).forEach { mins ->
                                    PresetChip("${mins}分钟", selected = keepAliveIntervalMin == mins) {
                                        haptics.tick()
                                        backend.setInt(
                                            SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN.key,
                                            mins,
                                            Backend.SETOPT,
                                            null,
                                        )
                                        toast.show("保活间隔已设为 ${mins} 分钟")
                                    }
                                }
                            }
                        }
                    }
                    Hairline(inset = Space.lg)
                    ToggleItemRow(
                        title = "通知栏 [QQ红包] 推送唤醒同步",
                        subtitle = if (pushWakeOn) {
                            "后台或息屏收到系统/厂商推送的 [QQ红包] 通知时，立即静默唤醒 QQ 并精准同步对应会话未领红包（请保持 QQ 通知显示消息详情，绝不读取其他应用）。"
                        } else {
                            "默认关闭。开启需授予系统「通知使用权」，作为深度息屏断连时的兜底唤醒。"
                        },
                        checked = pushWakeOn,
                        onToggle = { on ->
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_PUSH_WAKE_ON.key, on, Backend.SETOPT)
                            val granted = RedPacketPushListenerService.isPermissionGranted(context)
                            pushPermGranted = granted
                            if (on && !granted) {
                                toast.show("已开启，请点下方「系统通知使用权」授权后生效")
                            }
                        },
                    )
                    if (pushWakeOn) {
                        Hairline(inset = Space.lg)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 60.dp)
                                .clickable(onClickLabel = "打开系统通知使用权设置") {
                                    haptics.tick()
                                    if (!RedPacketPushListenerService.openPermissionSettings(context)) {
                                        toast.show("请手动在系统设置中搜索「通知使用权」并开启 Autoqqpet")
                                    }
                                }
                                .padding(horizontal = Space.lg, vertical = Space.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Glyphs.Bell,
                                null,
                                tint = if (pushPermGranted) c.accent else c.care,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(Space.md))
                            Column(Modifier.weight(1f)) {
                                Text("系统通知使用权", style = AevumType.bodyStrong, color = c.ink)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    if (pushPermGranted) {
                                        "已授权：收到 QQ 红包推送时将即时静默唤醒同步"
                                    } else {
                                        "未授权：点击前往系统设置勾选「Autoqqpet 红包推送唤醒」"
                                    },
                                    style = AevumType.caption,
                                    color = if (pushPermGranted) c.inkMuted else c.care,
                                )
                            }
                            Spacer(Modifier.width(Space.sm))
                            Pill(
                                text = if (pushPermGranted) "已授权" else "去授权",
                                color = if (pushPermGranted) c.accent else c.care,
                            )
                            Spacer(Modifier.width(Space.xs))
                            Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            // ── 4. 抢红包延迟 ──
            item(key = "delay_label") { SectionLabel("拆包延迟（毫秒）") }
            item(key = "delay_card") {
                AevumCard(
                    modifier = Modifier
                        .bringIntoViewRequester(delayBringIntoView)
                        .onFocusChanged { delayFocused = it.hasFocus },
                    contentPadding = PaddingValues(Space.lg),
                ) {
                    SegmentedPicker(
                        options = listOf(
                            SegmentOption(RedPacketPolicy.DelayMode.FIXED.key, "固定延迟"),
                            SegmentOption(RedPacketPolicy.DelayMode.RANGE.key, "范围随机延迟"),
                        ),
                        selectedKey = delayMode.key,
                        onSelect = { key ->
                            backend.setChoice(SettingKeys.RED_PACKET_DELAY_MODE.key, key, Backend.SETOPT)
                        },
                        contentDescription = "抢红包延迟模式",
                    )
                    Spacer(Modifier.height(Space.md))
                    if (delayMode == RedPacketPolicy.DelayMode.FIXED) {
                        Text("收到红包后固定等待指定毫秒再拆包（建议 ≥ 800ms）", style = AevumType.caption, color = c.inkMuted)
                        Spacer(Modifier.height(Space.sm))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MsInputField(
                                label = "延迟 (ms)",
                                value = fixedDraft,
                                onValueChange = { fixedDraft = it.filter(Char::isDigit).take(5) },
                                onDone = { saveFixedMs(fixedDraft) },
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(Space.sm))
                            AevumButton(
                                text = "保存",
                                onClick = { saveFixedMs(fixedDraft) },
                                tone = ButtonTone.PRIMARY,
                                fill = false,
                            )
                        }
                        Spacer(Modifier.height(Space.sm))
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                            listOf(500, 1000, 1500, 3000).forEach { p ->
                                PresetChip("${p}ms", selected = fixedMs == p) {
                                    saveFixedMs(p.toString())
                                }
                            }
                        }
                    } else {
                        Text("指定两个毫秒值，每次收到红包在两者之间随机增加延迟", style = AevumType.caption, color = c.inkMuted)
                        Spacer(Modifier.height(Space.sm))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                            MsInputField(
                                label = "最小 (ms)",
                                value = minDraft,
                                onValueChange = { minDraft = it.filter(Char::isDigit).take(5) },
                                onDone = { saveRangeMs(minDraft, maxDraft) },
                                modifier = Modifier.weight(1f),
                            )
                            Text("~", style = AevumType.bodyStrong, color = c.inkMuted)
                            MsInputField(
                                label = "最大 (ms)",
                                value = maxDraft,
                                onValueChange = { maxDraft = it.filter(Char::isDigit).take(5) },
                                onDone = { saveRangeMs(minDraft, maxDraft) },
                                modifier = Modifier.weight(1f),
                            )
                            AevumButton(
                                text = "保存",
                                onClick = { saveRangeMs(minDraft, maxDraft) },
                                tone = ButtonTone.PRIMARY,
                                fill = false,
                            )
                        }
                        Spacer(Modifier.height(Space.sm))
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                            listOf(500 to 1500, 1000 to 2500, 1500 to 4000).forEach { (lo, hi) ->
                                PresetChip("$lo~$hi", selected = minOf(minMs, maxMs) == lo && maxOf(minMs, maxMs) == hi) {
                                    saveRangeMs(lo.toString(), hi.toString())
                                }
                            }
                        }
                    }
                }
            }

            // ── 5. 自动发送感谢文案 ──
            item(key = "thanks_label") { SectionLabel("自动发送感谢文案") }
            item(key = "thanks_card") {
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    ToggleItemRow(
                        title = "抢到后自动发感谢文案",
                        subtitle = if (thanksOn) "仅在确认拆包领到金额且非自己发出时，延迟 ${thanksDelaySec} 秒发送。" else "关闭后不会自动回复感谢消息。",
                        checked = thanksOn,
                        onToggle = {
                            haptics.tick()
                            backend.setToggle(SettingKeys.RED_PACKET_THANKS_ON.key, it, Backend.SETOPT)
                        },
                    )
                    if (thanksOn) {
                        Hairline(inset = Space.lg)
                        Column(Modifier.padding(Space.lg)) {
                            Text("抢到后延迟多少秒发送", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(Space.sm))
                            NumberStepper(
                                value = thanksDelaySec,
                                range = 0..RedPacketPolicy.MAX_THANKS_DELAY_SEC,
                                unit = "秒",
                                presets = listOf(1, 3, 5, 10),
                                onChange = { sec ->
                                    backend.setInt(SettingKeys.RED_PACKET_THANKS_DELAY_SEC.key, sec, Backend.SETOPT, null)
                                },
                            )
                            Spacer(Modifier.height(Space.md))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .bringIntoViewRequester(thanksBringIntoView)
                                    .onFocusChanged { thanksFocused = it.hasFocus },
                            ) {
                                Text("感谢文案内容（默认「谢谢老板」）", style = AevumType.bodyStrong, color = c.ink)
                                Spacer(Modifier.height(Space.xs))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(Radius.md))
                                            .background(c.sunken)
                                            .padding(horizontal = Space.md, vertical = Space.md),
                                    ) {
                                        if (thanksDraft.isEmpty()) {
                                            Text(RedPacketPolicy.DEFAULT_THANKS_TEXT, style = AevumType.body, color = c.inkMuted)
                                        }
                                        BasicTextField(
                                            value = thanksDraft,
                                            onValueChange = { thanksDraft = it.take(80) },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                            keyboardActions = KeyboardActions(onDone = { saveThanksText(thanksDraft) }),
                                            textStyle = AevumType.body.copy(color = c.ink),
                                            cursorBrush = SolidColor(c.accent),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                    Spacer(Modifier.width(Space.sm))
                                    AevumButton(
                                        text = "保存",
                                        onClick = { saveThanksText(thanksDraft) },
                                        tone = ButtonTone.PRIMARY,
                                        fill = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item(key = "bottom_pad") { Spacer(Modifier.height(Space.xl)) }
        }
        ToastHost(toast)
        AevumDialogHost(dialog) { dialog = null }
    }

    if (showTargetSheet) {
        RedPacketTargetPickerSheet(
            listMode = listMode,
            snapshot = contactSnap,
            initialGroups = selectedGroups,
            initialFriends = selectedFriends,
            refreshing = fetchStatus?.pending == true,
            onRefresh = {
                backend.fetchRedPacketContacts { snap -> if (snap != null) contactSnap = snap }
            },
            onDismiss = { showTargetSheet = false },
            onSave = { groups, friends ->
                backend.setRedPacketGroups(groups)
                backend.setRedPacketFriends(friends)
                showTargetSheet = false
                toast.show("已保存：${groups.size} 个群聊 · ${friends.size} 位好友")
            },
        )
    }

    if (showKeywordSheet) {
        RedPacketKeywordFilterSheet(
            initialEnabled = keywordFilterOn,
            initialKeywords = filterKeywords,
            onDismiss = { showKeywordSheet = false },
            onSave = { nextOn, nextList ->
                backend.setToggle(SettingKeys.RED_PACKET_KEYWORD_FILTER_ON.key, nextOn, Backend.SETOPT)
                backend.setRedPacketFilterKeywords(nextList)
                showKeywordSheet = false
                toast.show(
                    if (!nextOn) "已关闭关键词过滤"
                    else if (nextList.isEmpty()) "已保存关键词过滤（当前为空）"
                    else "已保存 ${nextList.size} 个过滤关键词",
                )
            },
        )
    }

    if (showLogSheet) {
        RedPacketRuntimeLogSheet(
            entries = runtimeLogs,
            onRefresh = {
                backend.syncRedPacketLogs {
                    toast.show("已刷新运行日志")
                }
            },
            onCopy = { list ->
                val text = RedPacketLogCodec.formatForCopy(list)
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("autoqqpet_red_packet_logs", text))
                }
                toast.show("已复制 ${list.size} 条抢红包运行日志")
            },
            onClear = {
                dialog = DialogSpec(
                    title = "清空抢红包运行日志？",
                    message = "仅清空独立运行日志，不影响「领取统计」与金额明细。",
                    confirm = "清空",
                    dismiss = "取消",
                    danger = true,
                    onConfirm = {
                        backend.clearRedPacketLogs()
                        toast.show("已清空运行日志")
                    },
                )
            },
            onDismiss = { showLogSheet = false },
        )
    }
}

@Composable
private fun StatSummaryRow(label: String, value: String, accent: Boolean) {
    val c = Aevum.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = AevumType.bodyStrong, color = c.ink, modifier = Modifier.weight(1f))
        Text(value, style = if (accent) AevumType.bodyStrong else AevumType.body, color = if (accent) c.accent else c.inkMuted)
    }
}

@Composable
private fun ToggleItemRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val c = Aevum.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onToggle)
            .semantics { stateDescription = if (checked) "已开启" else "已关闭" }
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = AevumType.bodyStrong, color = c.ink)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = AevumType.caption, color = c.inkMuted)
        }
        Spacer(Modifier.width(Space.md))
        AevumSwitch(checked = checked)
    }
}

@Composable
private fun MsInputField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Aevum.colors
    Column(modifier) {
        Text(label, style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.md))
                .background(c.sunken)
                .padding(horizontal = Space.md, vertical = Space.sm),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onDone() }),
                textStyle = AevumType.bodyStrong.copy(color = c.ink),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PresetChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = Aevum.colors
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) c.accent.copy(alpha = 0.16f) else c.sunken)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(label, style = AevumType.caption, color = if (selected) c.accent else c.inkMuted)
    }
}

@Composable
private fun RedPacketTargetPickerSheet(
    listMode: RedPacketPolicy.ListMode,
    snapshot: RedPacketContactSnapshot?,
    initialGroups: Set<String>,
    initialFriends: Set<String>,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (Set<String>, Set<String>) -> Unit,
) {
    val c = Aevum.colors
    val sheetFocus = LocalFocusManager.current
    var tab by remember { mutableStateOf("groups") }
    var query by remember { mutableStateOf("") }
    var manualInput by remember { mutableStateOf("") }
    var groups by remember(initialGroups) { mutableStateOf(initialGroups) }
    var friends by remember(initialFriends) { mutableStateOf(initialFriends) }
    var bump by remember { mutableIntStateOf(0) }

    fun addManualTarget() {
        val clean = RedPacketPolicy.normalizeId(manualInput)
        if (clean.isNotEmpty()) {
            if (tab == "groups") groups = groups + clean else friends = friends + clean
            manualInput = ""
            bump++
        }
        sheetFocus.clearFocus()
    }

    val currentSelected = if (tab == "groups") groups else friends
    val displayList = remember(tab, snapshot, groups, friends, query, bump) {
        val base = LinkedHashMap<String, RedPacketTarget>()
        val source = if (tab == "groups") snapshot?.groups.orEmpty() else snapshot?.friends.orEmpty()
        source.forEach { base[it.id] = it }
        currentSelected.forEach { id -> if (id !in base) base[id] = RedPacketTarget(id, id) }
        val filtered = if (query.isBlank()) base.values.toList() else {
            base.values.filter { it.name.contains(query, ignoreCase = true) || it.id.contains(query) }
        }
        filtered.sortedWith(compareByDescending<RedPacketTarget> { it.id in currentSelected }.thenBy { it.name.lowercase() })
    }

    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = if (listMode == RedPacketPolicy.ListMode.WHITELIST) "选择白名单群聊与好友" else "选择黑名单群聊与好友",
        subtitle = "已勾选 ${groups.size} 个群聊 · ${friends.size} 位好友",
    ) {
        SegmentedPicker(
            options = listOf(
                SegmentOption("groups", "群聊 (${groups.size})"),
                SegmentOption("friends", "好友 (${friends.size})"),
            ),
            selectedKey = tab,
            onSelect = { tab = it; query = "" },
            contentDescription = "切换群聊与好友",
        )
        Spacer(Modifier.height(Space.sm))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.md))
                .background(c.sunken)
                .padding(horizontal = Space.md, vertical = Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Glyphs.Search, null, tint = c.inkMuted, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(Space.sm))
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        if (tab == "groups") "搜索群名称或群号" else "搜索好友昵称或 QQ 号",
                        style = AevumType.body,
                        color = c.inkMuted,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { sheetFocus.clearFocus() }),
                    textStyle = AevumType.body.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    Glyphs.Close, null, tint = c.inkMuted,
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .clickable { query = "" }
                        .padding(2.dp),
                )
            }
        }
        Spacer(Modifier.height(Space.xs))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Radius.md))
                    .background(c.sunken)
                    .padding(horizontal = Space.md, vertical = Space.sm),
            ) {
                if (manualInput.isEmpty()) {
                    Text(
                        if (tab == "groups") "手动输入群号添加" else "手动输入好友 QQ 号添加",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
                BasicTextField(
                    value = manualInput,
                    onValueChange = { manualInput = it.filter(Char::isDigit).take(15) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { addManualTarget() }),
                    textStyle = AevumType.body.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            AevumButton(
                text = "添加",
                onClick = { addManualTarget() },
                tone = ButtonTone.SECONDARY,
                fill = false,
            )
            AevumButton(
                text = if (refreshing) "…" else "刷新",
                onClick = onRefresh,
                tone = ButtonTone.SECONDARY,
                enabled = !refreshing,
                fill = false,
            )
        }
        Spacer(Modifier.height(Space.sm))
        if (displayList.isEmpty()) {
            Text(
                if (snapshot == null) "暂未拉取到列表，请先点上方「刷新」或手动输入号码添加" else "没有匹配的项目",
                style = AevumType.caption,
                color = c.inkMuted,
                modifier = Modifier.padding(vertical = Space.lg),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = Space.md),
            ) {
                items(displayList, key = { "${tab}_${it.id}" }) { item ->
                    val checked = item.id in currentSelected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Radius.sm))
                            .clickable {
                                if (tab == "groups") {
                                    groups = if (checked) groups - item.id else groups + item.id
                                } else {
                                    friends = if (checked) friends - item.id else friends + item.id
                                }
                                bump++
                            }
                            .padding(horizontal = Space.sm, vertical = Space.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(item.name, style = AevumType.bodyStrong, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (item.name != item.id) {
                                Text(item.id, style = AevumType.caption, color = c.inkMuted)
                            }
                        }
                        Spacer(Modifier.width(Space.sm))
                        Pill(if (checked) "已选" else "未选", if (checked) c.accent else c.inkFaint)
                    }
                    Hairline()
                }
            }
        }
        Spacer(Modifier.height(Space.sm))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            AevumButton(
                text = "清空当前页",
                onClick = {
                    if (tab == "groups") groups = emptySet() else friends = emptySet()
                    bump++
                },
                tone = ButtonTone.SECONDARY,
                modifier = Modifier.weight(1f),
            )
            AevumButton(
                text = "保存（${groups.size}群/${friends.size}友）",
                onClick = { onSave(groups, friends) },
                tone = ButtonTone.PRIMARY,
                modifier = Modifier.weight(1.4f),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RedPacketKeywordFilterSheet(
    initialEnabled: Boolean,
    initialKeywords: List<String>,
    onDismiss: () -> Unit,
    onSave: (Boolean, List<String>) -> Unit,
) {
    val c = Aevum.colors
    val sheetFocus = LocalFocusManager.current
    var enabled by remember(initialEnabled) { mutableStateOf(initialEnabled) }
    var keywords by remember(initialKeywords) { mutableStateOf(initialKeywords) }
    var input by remember { mutableStateOf("") }

    fun addFromInput() {
        val parsed = RedPacketPolicy.parseKeywords(input)
        if (parsed.isNotEmpty()) {
            val seen = keywords.map { it.lowercase() }.toMutableSet()
            val merged = ArrayList(keywords)
            for (w in parsed) {
                if (seen.add(w.lowercase())) merged += w
            }
            keywords = merged
            input = ""
        }
        sheetFocus.clearFocus()
    }

    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = "关键词过滤",
        subtitle = "识别到红包祝福语或口令包含任意关键词时不抢（实时与补领均生效）",
    ) {
        AevumCard(contentPadding = PaddingValues(0.dp)) {
            ToggleItemRow(
                title = "启用关键词过滤",
                subtitle = if (enabled) "命中下方任意关键词或关键字将自动跳过该红包。" else "关闭后暂不按关键词跳过红包（保留词表）。",
                checked = enabled,
                onToggle = { enabled = it },
            )
        }
        Spacer(Modifier.height(Space.sm))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Radius.md))
                    .background(c.sunken)
                    .padding(horizontal = Space.md, vertical = Space.sm),
            ) {
                if (input.isEmpty()) {
                    Text(
                        "输入关键词（多个用顿号/逗号/空格分隔）",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
                BasicTextField(
                    value = input,
                    onValueChange = { input = it.take(120) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { addFromInput() }),
                    textStyle = AevumType.body.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            AevumButton(
                text = "添加",
                onClick = { addFromInput() },
                tone = ButtonTone.SECONDARY,
                fill = false,
            )
        }
        Spacer(Modifier.height(Space.sm))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 84.dp, max = 220.dp)
                .clip(RoundedCornerShape(Radius.md))
                .background(c.sunken)
                .verticalScroll(rememberScrollState())
                .padding(Space.md),
        ) {
            if (keywords.isEmpty()) {
                Text(
                    "当前未设置过滤关键词；可输入新增或点下方「恢复默认」。",
                    style = AevumType.caption,
                    color = c.inkMuted,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    keywords.forEach { kw ->
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(c.surface)
                                .clickable(onClickLabel = "删除关键词 $kw") {
                                    keywords = keywords.filterNot { it == kw }
                                }
                                .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(kw, style = AevumType.caption, color = c.ink)
                            Spacer(Modifier.width(4.dp))
                            Icon(Glyphs.Close, null, tint = c.inkMuted, modifier = Modifier.size(13.dp))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Space.sm))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            AevumButton(
                text = "恢复默认",
                onClick = { keywords = RedPacketPolicy.DEFAULT_FILTER_KEYWORDS_LIST },
                tone = ButtonTone.SECONDARY,
                modifier = Modifier.weight(1f),
            )
            AevumButton(
                text = "清空",
                onClick = { keywords = emptyList() },
                tone = ButtonTone.SECONDARY,
                modifier = Modifier.weight(0.75f),
            )
            AevumButton(
                text = "保存（${keywords.size}）",
                onClick = {
                    val pending = RedPacketPolicy.parseKeywords(input)
                    val finalList = if (pending.isEmpty()) keywords else {
                        val seen = keywords.map { it.lowercase() }.toMutableSet()
                        ArrayList(keywords).apply {
                            for (w in pending) if (seen.add(w.lowercase())) add(w)
                        }
                    }
                    onSave(enabled, finalList)
                },
                tone = ButtonTone.PRIMARY,
                modifier = Modifier.weight(1.2f),
            )
        }
    }
}

@Composable
private fun RedPacketRuntimeLogSheet(
    entries: List<RedPacketLogEntry>,
    onRefresh: () -> Unit,
    onCopy: (List<RedPacketLogEntry>) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    var filter by remember { mutableStateOf("all") }
    val filtered = remember(entries, filter) {
        when (filter) {
            RedPacketLogEntry.CAT_GRAB -> entries.filter { it.cat == RedPacketLogEntry.CAT_GRAB || it.cat == RedPacketLogEntry.CAT_SWEEP }
            RedPacketLogEntry.CAT_SKIP -> entries.filter { it.cat == RedPacketLogEntry.CAT_SKIP }
            RedPacketLogEntry.CAT_WAKE -> entries.filter { it.cat == RedPacketLogEntry.CAT_WAKE }
            else -> entries
        }
    }

    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = "抢红包运行日志",
        subtitle = "独立滚动记录跳过原因、通知栏推送唤醒、保活探测与拆包过程（上限 ${RedPacketLogCodec.MAX_ENTRIES} 条，最新在前）",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            listOf(
                "all" to "全部(${entries.size})",
                RedPacketLogEntry.CAT_GRAB to "拆包",
                RedPacketLogEntry.CAT_SKIP to "跳过",
                RedPacketLogEntry.CAT_WAKE to "唤醒/监听",
            ).forEach { (key, label) ->
                PresetChip(label, selected = filter == key) {
                    haptics.tick()
                    filter = key
                }
            }
        }
        Spacer(Modifier.height(Space.sm))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .heightIn(min = 180.dp)
                .clip(RoundedCornerShape(Radius.md))
                .background(c.sunken),
        ) {
            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Space.xxl, horizontal = Space.lg),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (entries.isEmpty()) "暂无抢红包运行日志。可点击下方「刷新」从 QQ 同步最新记录。" else "当前分类下暂无日志。",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(Space.md),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    items(filtered, key = { "${it.atMs}_${it.source}_${it.cat}_${it.text.hashCode()}" }) { item ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.sm))
                                .background(c.surface)
                                .padding(horizontal = Space.md, vertical = Space.sm),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                            ) {
                                Text(
                                    RedPacketLogCodec.formatShortTime(item.atMs),
                                    style = AevumType.micro,
                                    color = c.inkMuted,
                                )
                                Pill(
                                    text = item.catLabel,
                                    color = when (item.cat) {
                                        RedPacketLogEntry.CAT_GRAB, RedPacketLogEntry.CAT_SWEEP -> c.accent
                                        RedPacketLogEntry.CAT_SKIP -> c.care
                                        else -> c.inkMuted
                                    },
                                )
                                Text(
                                    item.sourceLabel,
                                    style = AevumType.micro,
                                    color = c.inkFaint,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                item.text,
                                style = AevumType.caption,
                                color = c.ink,
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Space.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            AevumButton(
                text = "刷新",
                onClick = { haptics.tick(); onRefresh() },
                tone = ButtonTone.SECONDARY,
                modifier = Modifier.weight(1f),
            )
            AevumButton(
                text = "复制",
                onClick = { haptics.tick(); onCopy(filtered) },
                tone = ButtonTone.PRIMARY,
                enabled = filtered.isNotEmpty(),
                modifier = Modifier.weight(1f),
            )
            AevumButton(
                text = "清空",
                onClick = { haptics.tick(); onClear() },
                tone = ButtonTone.SECONDARY,
                enabled = entries.isNotEmpty(),
                modifier = Modifier.weight(0.9f),
            )
        }
    }
}

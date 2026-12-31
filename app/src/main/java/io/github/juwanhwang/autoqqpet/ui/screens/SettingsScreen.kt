package io.github.juwanhwang.autoqqpet.ui.screens

import io.github.juwanhwang.autoqqpet.ui.theme.animateDpAtLeast
import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.ui.Route
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumDialogHost
import io.github.juwanhwang.autoqqpet.ui.components.AevumSheet
import io.github.juwanhwang.autoqqpet.ui.components.SegmentOption
import io.github.juwanhwang.autoqqpet.ui.components.SegmentedPicker
import io.github.juwanhwang.autoqqpet.ui.components.AevumSwitch
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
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
import io.github.juwanhwang.autoqqpet.ui.settings.AccentPicker
import io.github.juwanhwang.autoqqpet.ui.settings.Action
import io.github.juwanhwang.autoqqpet.ui.settings.Choice
import io.github.juwanhwang.autoqqpet.ui.components.Pill
import io.github.juwanhwang.autoqqpet.ui.settings.Group
import io.github.juwanhwang.autoqqpet.ui.settings.Link
import io.github.juwanhwang.autoqqpet.ui.settings.NumberSetting
import io.github.juwanhwang.autoqqpet.ui.settings.Option
import io.github.juwanhwang.autoqqpet.ui.settings.Select
import io.github.juwanhwang.autoqqpet.ui.settings.Setting
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsEnv
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.settings.Toggle
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics
import io.github.juwanhwang.autoqqpet.ui.theme.snappySpring
import kotlinx.coroutines.launch

private sealed class SheetReq {
    data class ChoiceSheet(val s: Choice) : SheetReq()
    data class SelectSheet(val s: Select) : SheetReq()
    data class NumberSheet(val s: NumberSetting) : SheetReq()
    data class Friends(val which: String) : SheetReq()
    data class SingleFriend(val which: String) : SheetReq()
    data object FatigueAlign : SheetReq()
    data object CloneSpaces : SheetReq()
    data object ConfigBackup : SheetReq()
}

/**
 * 设置页：完全由 [SettingsRegistry] 生成。这里只负责“每种设置长什么样、点了怎么交互”。
 */
@Composable
fun SettingsScreen(live: LiveState, onBack: () -> Unit, onOpen: (Route) -> Unit) {
    val context = LocalContext.current
    val version = live.dataVersion   // 跨进程数据一变就重组
    var dialog by remember { mutableStateOf<DialogSpec?>(null) }
    var sheet by remember { mutableStateOf<SheetReq?>(null) }
    var bump by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    val toast = rememberToast()

    val env = remember(context) {
        object : SettingsEnv {
            override val context: Context = context
            override val backend: Backend = live.backend
            override fun bool(key: String, def: Boolean) = backend.bool(key, def)
            override fun string(key: String, def: String) = backend.string(key, def)
            override fun int(key: String, def: Int) = backend.int(key, def)
            override fun navigate(route: Route) = onOpen(route)
            override fun dialog(spec: DialogSpec) { dialog = spec }
            override fun openFriendList(which: String) {
                backend.requestRoster()
                sheet = SheetReq.Friends(which)
            }
            override fun openSingleFriend(which: String) {
                backend.requestRoster()
                sheet = SheetReq.SingleFriend(which)
            }
            override fun openFatigueAlign() {
                sheet = SheetReq.FatigueAlign
            }
            override fun openCloneSpaces() {
                sheet = SheetReq.CloneSpaces
            }
            override fun openConfigBackup() {
                sheet = SheetReq.ConfigBackup
            }
            override val today get() = live.snapshot.today
            override fun note(text: String) = toast.show(text)
        }
    }
    // 行的“数据版本”：偏好版本（可观察，见 Backend.prefsVersion）+ 跨进程数据版本 + 本页 bump。
    // 作为 SettingRow 的入参传下去——入参变了行就不会被 strong skipping 跳过（v2.1.1 开关不立即切换的根因）。
    val rowVersion = live.backend.observe() + version + bump + (live.backend.alignFatigueStatus?.hashCode() ?: 0)

    // 主页提醒条“去设置 · 某组”：滚到那一组的标题（page_title 占第 0 项，之后每组 标签+卡片 两项）
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val anchor = io.github.juwanhwang.autoqqpet.ui.SettingsAnchor.pending
    androidx.compose.runtime.LaunchedEffect(anchor) {
        val g = anchor ?: return@LaunchedEffect
        val visible = Group.entries.filter { gr -> SettingsRegistry.all.any { it.group == gr && it.visible(env) } }
        val pos = visible.indexOf(g)
        if (pos >= 0) {
            val preceding = visible.take(pos)
            val index = 2 + preceding.size + preceding.count { it != Group.MANUAL }
            runCatching { listState.animateScrollToItem(index) }
        }
        io.github.juwanhwang.autoqqpet.ui.SettingsAnchor.pending = null
    }

    Box(Modifier.fillMaxSize()) {
        Page(title = "设置", onBack = onBack, state = listState) {
            item(key = "search") { SearchBar(query) { query = it } }
            val searching = query.isNotBlank()
            var anyMatch = false
            Group.entries.forEach { group ->
                val rows = SettingsRegistry.all.filter {
                    it.group == group && it.visible(env) && (!searching || SettingsRegistry.matches(it, env, query))
                }
                if (rows.isEmpty()) return@forEach
                anyMatch = true
                if (group != Group.MANUAL) item(key = "g_" + group.name) { SectionLabel(group.title) }
                // key 带上数据版本：LazyColumn 的 item 内容不会随外层入参自动重组（2026-10-16 实测：
                // bump/dataVersion 变了，行内的副标题仍是旧值——名单改完不刷新就是它）。版本一变整卡重建。
                item(key = "c_" + group.name + "#" + rowVersion) {
                    AevumCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                        rows.forEachIndexed { i, s ->
                            SettingRow(
                                s, env, rowVersion,
                                onChanged = { bump++ },
                                openSheet = { sheet = it },
                            )
                            if (i != rows.lastIndex) Hairline(inset = 62.dp)
                        }
                    }
                }
            }
            if (searching && !anyMatch) {
                item(key = "no_match") {
                    Text(
                        "没有找到相关设置",
                        style = AevumType.body, color = Aevum.colors.inkMuted,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = Space.xxl),
                    )
                }
            }
        }
        ToastHost(toast)
        AevumDialogHost(dialog) { dialog = null }
    }

    SettingsSheets(sheet, env, live, close = { sheet = null }, note = { toast.show(it) }, changed = { bump++ })
}

/** 设置搜索框：样式与名单面板里的搜索框一致（sunken 底 + 搜索图标 + 有内容时给清空）。 */
@Composable
private fun SearchBar(query: String, onQuery: (String) -> Unit) {
    val c = Aevum.colors
    Box(Modifier.fillMaxWidth().padding(bottom = Space.sm)) {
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
                if (query.isEmpty()) Text("搜索设置", style = AevumType.body, color = c.inkMuted)
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = AevumType.body.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "搜索设置" },
                )
            }
            if (query.isNotEmpty()) {
                Spacer(Modifier.width(Space.sm))
                Icon(
                    Glyphs.Close, null, tint = c.inkMuted,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .clickable { onQuery("") }
                        .padding(3.dp)
                        .semantics { contentDescription = "清空搜索" },
                )
            }
        }
    }
}

@Composable
private fun SettingsSheets(req: SheetReq?, env: SettingsEnv, live: LiveState? = null, close: () -> Unit, note: (String) -> Unit, changed: () -> Unit) {
    when (req) {
        is SheetReq.ChoiceSheet -> OptionSheet(
            title = req.s.title,
            note = null,
            options = req.s.options,
            current = req.s.resolveCurrent?.invoke(env) ?: env.string(req.s.key, req.s.default),
            onDismiss = { close() },
            onPick = { v ->
                close()
                if (req.s.local) env.backend.prefs.edit().putString(req.s.key, v).apply()
                else env.backend.setChoice(req.s.key, v, req.s.action)
                changed()
            },
        )
        is SheetReq.SelectSheet -> OptionSheet(
            title = req.s.title,
            note = req.s.sheetNote(env),
            options = req.s.options(env),
            current = req.s.current(env),
            onDismiss = { close() },
            onPick = { v ->
                close()
                req.s.onPick(env, v)
                changed()
            },
        )
        is SheetReq.NumberSheet -> NumberSheet(req.s, env.int(req.s.key, req.s.default), onDismiss = { close() }) { v ->
            close()
            env.backend.setInt(req.s.key, v, req.s.action, req.s.op)
            note("已保存")
            changed()
        }
        is SheetReq.Friends -> FriendListSheet(env, req.which, dataVersion = live?.dataVersion ?: 0, onDismiss = { close() }) { chosen, mode ->
            close()
            if (req.which == "link_partners") {
                env.backend.setLinkPartnerUins(chosen)
                note("信任的联动小号名单已保存")
            } else {
                env.backend.setList(req.which, chosen, mode)
                note(
                    when (req.which) {
                        "hire" -> "雇佣名单已保存"
                        "pk" -> "PK 名单已保存"
                        "care" -> "照顾名单已保存"
                        "coinbag" -> "好友福袋名单已保存"
                        else -> "名单已保存"
                    },
                )
            }
            changed()
        }
        is SheetReq.SingleFriend -> SingleFriendPickerSheet(env, req.which, dataVersion = live?.dataVersion ?: 0, onDismiss = { close() }) { uin, name ->
            close()
            when (req.which) {
                "coinbag_share" -> {
                    env.backend.setCoinBagShareTarget(uin, name)
                    note(if (uin.isEmpty()) "已清除福袋分享对象" else "已保存福袋分享对象：${name.ifBlank { uin }}")
                }
                "link_main" -> {
                    env.backend.setLinkMainTarget(uin, name)
                    val self = SettingsRegistry.currentSelfUin(env)
                    note(
                        when {
                            uin.isEmpty() -> "已清除目标大号"
                            self.isNotEmpty() && uin == self -> "⚠️ 该 QQ 与当前账号相同，运行时会自动熔断，请改为大号 QQ"
                            else -> "已保存目标大号：${name.ifBlank { uin }}"
                        },
                    )
                }
            }
            changed()
        }
        is SheetReq.FatigueAlign -> {
            val t = env.today
            val planning = t?.planningStudyWorkMinutes?.takeIf { it >= 0 } ?: (t?.studyWorkMinutes ?: 0)
            val done = t?.studyWorkMinutes ?: 0
            val hired = t?.hiredMinutes ?: 0
            AlignFatigueSheet(
                planningMin = planning,
                doneMin = done,
                tired = t?.tired == true,
                hiredMin = hired,
                onDismiss = { close() },
                onAutoAlign = {
                    close()
                    env.backend.alignFatigue(-1) { msg ->
                        live?.refresh()
                        note(msg)
                        changed()
                    }
                },
                onSetExact = { mins ->
                    close()
                    env.backend.alignFatigue(mins) { msg ->
                        live?.refresh()
                        note(msg)
                        changed()
                    }
                },
            )
        }
        is SheetReq.CloneSpaces -> CloneSpacesSheet(
            env = env,
            onDismiss = { close() },
            note = note,
        )
        is SheetReq.ConfigBackup -> ConfigBackupSheet(
            env = env,
            live = live,
            onDismiss = { close() },
            note = note,
            changed = changed,
        )
        null -> Unit
    }
}

/**
 * 一组设置做成一张卡片（设置页每组一张；火花页也用它，B4：火花的全部设置只在火花页、一处维护）。
 * 自带弹窗/底部面板状态；提示文字交给调用方的 Toast。
 */
@Composable
fun SettingsCard(live: LiveState, rows: List<Setting>, note: (String) -> Unit, onOpen: (Route) -> Unit = {}, onChanged: () -> Unit = {}) {
    val context = LocalContext.current
    val noteFn = note
    val version = live.dataVersion
    var dialog by remember { mutableStateOf<DialogSpec?>(null) }
    var sheet by remember { mutableStateOf<SheetReq?>(null) }
    var bump by remember { mutableIntStateOf(0) }
    val env = remember(context) {
        object : SettingsEnv {
            override val context: Context = context
            override val backend: Backend = live.backend
            override fun bool(key: String, def: Boolean) = backend.bool(key, def)
            override fun string(key: String, def: String) = backend.string(key, def)
            override fun int(key: String, def: Int) = backend.int(key, def)
            override fun navigate(route: Route) = onOpen(route)
            override fun dialog(spec: DialogSpec) { dialog = spec }
            override fun openFriendList(which: String) {
                backend.requestRoster()
                sheet = SheetReq.Friends(which)
            }
            override fun openSingleFriend(which: String) {
                backend.requestRoster()
                sheet = SheetReq.SingleFriend(which)
            }
            override fun openCloneSpaces() {
                sheet = SheetReq.CloneSpaces
            }
            override fun openConfigBackup() {
                sheet = SheetReq.ConfigBackup
            }
            override fun note(text: String) = noteFn(text)
        }
    }
    val rowVersion = live.backend.observe() + version + bump
    val visible = rows.filter { it.visible(env) }
    if (visible.isNotEmpty()) {
        AevumCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
            visible.forEachIndexed { i, s ->
                SettingRow(s, env, rowVersion, onChanged = { bump++; onChanged() }, openSheet = { sheet = it })
                if (i != visible.lastIndex) Hairline(inset = 62.dp)
            }
        }
    }
    AevumDialogHost(dialog) { dialog = null }
    SettingsSheets(sheet, env, live = live, close = { sheet = null }, note = note, changed = { bump++; onChanged() })
}

@Composable
private fun SettingRow(s: Setting, env: SettingsEnv, version: Int, onChanged: () -> Unit, openSheet: (SheetReq) -> Unit) {
    // version 只用来让入参随数据变化（防 strong skipping 跳过本行）；行内读偏好另经 env 订阅 Backend.prefsVersion
    val c = Aevum.colors
    val haptics = rememberHaptics()
    when (s) {
        is Toggle -> {
            val enabled = s.enabledWhen(env)
            val checked = if (!enabled) true else env.bool(s.key, s.default)
            fun apply(v: Boolean) {
                if (v) haptics.toggleOn() else haptics.toggleOff()
                if (s.local) env.backend.prefs.edit().putBoolean(s.key, v).apply()
                else env.backend.setToggle(s.key, v, s.action)
                onChanged()
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .toggleable(
                        value = checked, enabled = enabled, role = Role.Switch,
                        onValueChange = { v ->
                            val confirm = s.confirmOn
                            if (v && confirm != null) {
                                val spec = confirm(env)
                                env.dialog(spec.copy(onConfirm = { apply(true) }))
                            } else apply(v)
                        },
                    )
                    .semantics { stateDescription = if (checked) "已开启" else "已关闭" }
                    .padding(horizontal = Space.lg, vertical = Space.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlyphBadge(s.glyph, c.ink, size = 34.dp, background = c.sunken)
                Spacer(Modifier.width(Space.md))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(s.title, style = AevumType.bodyStrong, color = c.ink, modifier = Modifier.weight(1f, fill = false))
                        if (s.experimental) {
                            Spacer(Modifier.width(Space.xs))
                            Pill("实验", c.care)
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    FadingText(
                        if (!enabled) "系统已移除动画，这里跟随系统。" else if (checked) (s.onText?.invoke(env) ?: s.on) else s.off,
                        AevumType.caption, c.inkMuted,
                    )
                }
                Spacer(Modifier.width(Space.md))
                AevumSwitch(checked, enabled = enabled)
            }
        }
        is Choice -> if (s.inlineSegmented) {
            InlineSegmentedChoiceRow(s, env, onChanged)
        } else {
            val cur = s.resolveCurrent?.invoke(env) ?: env.string(s.key, s.default)
            val label = s.options.firstOrNull { it.value == cur }?.label ?: s.options.first().label
            val stackBelow = label.length > 6 || s.title.length > 8
            ListRow(
                s.title,
                summary = if (stackBelow) label else null,
                glyph = s.glyph,
                glyphTint = c.ink,
                onClick = { openSheet(SheetReq.ChoiceSheet(s)) },
                trailing = { ValueChevron(if (stackBelow) null else label) },
            )
        }
        is NumberSetting -> {
            val v = env.int(s.key, s.default)
            ListRow(
                s.title, summary = s.summaryOf(v), glyph = s.glyph, glyphTint = c.ink,
                onClick = { openSheet(SheetReq.NumberSheet(s)) },
                trailing = { ValueChevron(null) },
            )
        }
        is Select -> ListRow(
            s.title, summary = s.summary(env), glyph = s.glyph, glyphTint = c.ink,
            onClick = { openSheet(SheetReq.SelectSheet(s)) },
            trailing = { ValueChevron(null) },
        )
        is Action -> ListRow(
            s.title, summary = s.summary(env), glyph = s.glyph, glyphTint = c.ink,
            onClick = { s.run(env); onChanged() },
            trailing = { ValueChevron(null) },
        )
        is Link -> ListRow(
            s.title, summary = s.summary(env), glyph = s.glyph, glyphTint = c.ink,
            onClick = { env.navigate(s.route) },
            trailing = { ValueChevron(null) },
        )
        is AccentPicker -> AccentSwatchRow(env)
    }
}

/** 行内分段单选（如大小号联动的「大号配置 / 小号配置」）：直接点选切换，无需再弹一层面板。 */
@Composable
private fun InlineSegmentedChoiceRow(
    s: Choice,
    env: SettingsEnv,
    onChanged: () -> Unit,
) {
    val c = Aevum.colors
    val cur = s.resolveCurrent?.invoke(env) ?: env.string(s.key, s.default)
    val selectedOpt = s.options.firstOrNull { it.value == cur }
    val detail = selectedOpt?.detail ?: s.emptyDetail
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.lg, vertical = Space.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GlyphBadge(s.glyph, c.ink, size = 34.dp, background = c.sunken)
            Spacer(Modifier.width(Space.md))
            Column(Modifier.weight(1f)) {
                Text(s.title, style = AevumType.bodyStrong, color = c.ink)
                if (!detail.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    FadingText(detail, AevumType.caption, c.inkMuted)
                }
            }
        }
        Spacer(Modifier.height(Space.md))
        SegmentedPicker(
            options = s.options.map { SegmentOption(it.value, it.label) },
            selectedKey = selectedOpt?.value,
            onSelect = { v ->
                if (s.local) env.backend.prefs.edit().putString(s.key, v).apply()
                else env.backend.setChoice(s.key, v, s.action)
                onChanged()
            },
            contentDescription = s.title,
        )
    }
}

/** 主题色：一排圆形色板，选中的描边 + 打勾，点一下立即生效（过渡在 AevumTheme 里，遵守减少动效）。 */
@Composable
fun AccentSwatchRow(env: SettingsEnv) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val current = io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs.accent
    Column(Modifier.fillMaxWidth().padding(horizontal = Space.lg, vertical = Space.md)) {
        Text("主题色", style = AevumType.bodyStrong, color = c.ink)
        Text("${current.label} · 点一下立即切换", style = AevumType.caption, color = c.inkMuted)
        Spacer(Modifier.height(Space.md))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            io.github.juwanhwang.autoqqpet.ui.theme.AccentTheme.entries.forEach { t ->
                val selected = t == current
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .border(BorderStroke(if (selected) 2.5.dp else 0.dp, if (selected) c.ink else androidx.compose.ui.graphics.Color.Transparent), CircleShape)
                            .padding(if (selected) 4.dp else 0.dp)
                            .clip(CircleShape)
                            .background(androidx.compose.ui.graphics.Color(if (c.isDark) t.dark else t.swatch))
                            .selectable(selected = selected, role = Role.RadioButton, onClick = {
                                haptics.segment()
                                env.backend.prefs.edit().putString(io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs.KEY_ACCENT, t.key).apply()
                            })
                            .semantics { contentDescription = "主题色 ${t.label}" },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) Icon(Glyphs.Check, null, tint = if (c.isDark) androidx.compose.ui.graphics.Color(t.darkOn) else androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(t.label, style = AevumType.caption, color = if (selected) c.ink else c.inkMuted, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ValueChevron(value: String?) {
    val c = Aevum.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (value != null) {
            Text(
                value,
                style = AevumType.label,
                color = c.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 132.dp),
            )
            Spacer(Modifier.width(Space.xs))
        }
        Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
    }
}

/** 单选面板：每项一行，选中的有实心圆点；点一下即生效并收起。 */
@Composable
private fun OptionSheet(
    title: String,
    note: String?,
    options: List<Option>,
    current: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    AevumSheet(onDismiss = onDismiss, title = title, subtitle = note) {
        Column(Modifier.selectableGroup()) {
            options.forEach { o ->
                val selected = o.value == current
                val bg by animateColorAsState(if (selected) c.accentSoft else c.surfaceRaised, snappySpring(), label = "opt")
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clip(RoundedCornerShape(Radius.md))
                        .background(bg)
                        .selectable(selected = selected, role = Role.RadioButton, onClick = {
                            haptics.segment(); onPick(o.value)
                        })
                        .heightIn(min = 56.dp)
                        .padding(horizontal = Space.lg, vertical = Space.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(o.label, style = AevumType.bodyStrong, color = c.ink)
                        if (o.detail != null) Text(o.detail, style = AevumType.caption, color = c.inkMuted)
                    }
                    Radio(selected)
                }
            }
        }
    }
}

@Composable
fun Radio(selected: Boolean) {
    val c = Aevum.colors
    val ring by animateColorAsState(if (selected) c.accent else c.lineStrong, snappySpring(), label = "radio")
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .border(BorderStroke(2.dp, ring), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val dot by animateDpAtLeast(if (selected) 10.dp else 0.dp, label = "radio_dot")   // size 不接受负数
        Box(Modifier.size(dot).clip(CircleShape).background(c.accent))
    }
}

@Composable
private fun NumberSheet(s: NumberSetting, initial: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    val capped = s.unlimitedValue != null
    var unlimited by remember { mutableStateOf(capped && s.isUnlimited(initial)) }
    // 限制模式的起始数：当前值（≥1）或第一个预设；永远不从 0 开始
    var v by remember { mutableIntStateOf(if (capped && s.isUnlimited(initial)) (s.presets.firstOrNull() ?: 1) else initial.coerceIn(s.range)) }
    val reduced = io.github.juwanhwang.autoqqpet.ui.theme.reducedMotion
    AevumSheet(onDismiss = onDismiss, title = s.title, subtitle = if (unlimited) "不限" else s.summary(v)) {
        Spacer(Modifier.height(Space.md))
        if (capped) {
            SegmentedPicker(
                options = listOf(SegmentOption("unlimited", "不限"), SegmentOption("limit", "限制为 N ${s.unit}".trim())),
                selectedKey = if (unlimited) "unlimited" else "limit",
                onSelect = { unlimited = it == "unlimited" },
                contentDescription = "${s.title}：不限或限制",
            )
            Spacer(Modifier.height(Space.md))
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = !unlimited,
            enter = if (reduced) androidx.compose.animation.fadeIn(androidx.compose.animation.core.snap()) else androidx.compose.animation.expandVertically() + androidx.compose.animation.fadeIn(),
            exit = if (reduced) androidx.compose.animation.fadeOut(androidx.compose.animation.core.snap()) else androidx.compose.animation.shrinkVertically() + androidx.compose.animation.fadeOut(),
        ) {
            NumberStepper(v, s.range, s.unit, onChange = { v = it }, presets = s.presets, step = s.step, wrap = s.wrap, formatValue = s.formatValue)
        }
        if (s.sheetNote != null) {
            Spacer(Modifier.height(Space.md))
            Text(s.sheetNote, style = AevumType.caption, color = Aevum.colors.inkMuted)
        }
        Spacer(Modifier.height(Space.xxl))
        AevumButton("保存", onClick = { onSave(if (capped && unlimited) s.unlimitedValue!! else v.coerceAtLeast(if (capped) 1 else s.range.first)) })
    }
}

/** 名单编辑：可搜索的多选列表 + 黑/白模式切换。初始勾选与模式来自当前名单；保存是整份写回。 */
@Composable
private fun FriendListSheet(env: SettingsEnv, which: String, dataVersion: Int = 0, onDismiss: () -> Unit, onSave: (List<String>, String) -> Unit) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val roster = remember(dataVersion) { SettingsRegistry.rosterFriends(env) }
    val friendsJson = remember { SettingsRegistry.friends(env) }
    val isLinkPartners = which == "link_partners"
    val current = remember {
        if (isLinkPartners) {
            io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.parseUinCsv(
                env.string(io.github.juwanhwang.autoqqpet.store.SettingKeys.LINK_PARTNER_UINS.key, ""),
            )
        } else {
            val raw = when (which) {
                "hire" -> friendsJson.optString("hire_list")
                "pk" -> if (friendsJson.has("pk_list") || friendsJson.has("pk_list_mode")) friendsJson.optString("pk_list") else friendsJson.optString("friend_list")
                "care" -> if (friendsJson.has("care_list") || friendsJson.has("care_list_mode")) friendsJson.optString("care_list") else friendsJson.optString("friend_list")
                "coinbag" -> friendsJson.optString("coinbag_list")
                else -> friendsJson.optString("friend_list")
            }
            SettingsRegistry.csv(raw).toSet()
        }
    }
    var mode by remember {
        val rawMode = when (which) {
            "hire" -> friendsJson.optString("hire_list_mode")
            "pk" -> if (friendsJson.has("pk_list_mode")) friendsJson.optString("pk_list_mode") else friendsJson.optString("friend_list_mode")
            "care" -> if (friendsJson.has("care_list_mode")) friendsJson.optString("care_list_mode") else friendsJson.optString("friend_list_mode")
            "coinbag" -> friendsJson.optString("coinbag_list_mode")
            else -> friendsJson.optString("friend_list_mode")
        }
        mutableStateOf(rawMode.takeIf { it == "wl" || it == "bl" } ?: if (which == "hire") "wl" else "bl")
    }
    var chosen by remember { mutableStateOf(current) }
    var query by remember { mutableStateOf("") }
    val shown = remember(query, roster) {
        if (query.isBlank()) roster else roster.filter { it.matchesQuery(query) }
    }
    val manualPartnerUin = if (isLinkPartners) {
        io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(query).takeIf { it.length in 5..13 }
    } else null
    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = when (which) {
            "hire" -> "雇佣名单"
            "pk" -> "PK 名单"
            "care" -> "照顾名单"
            "coinbag" -> "好友福袋名单"
            "link_partners" -> "信任的联动小号"
            else -> "互动名单"
        },
        subtitle = when {
            isLinkPartners -> "勾选自家联动小号（或直接搜 QQ 号手动加入）：被名单里的小号雇去打工时，改用大号侧召回策略，且 PK 绝不误拉黑。"
            which == "hire" && mode == "wl" -> "白名单模式：开工雇人时只从勾选的好友里挑（与 PK/照顾独立）；一个都不勾 = 不限。"
            which == "hire" -> "黑名单模式：开工雇人时不雇勾选的好友（与 PK/照顾独立）；一个都不勾 = 不限。"
            which == "pk" && mode == "wl" -> "白名单模式：只向勾选的好友发起 PK（不受战力上限限制，不影响照顾与雇佣）；一个都不勾 = 不限。"
            which == "pk" -> "黑名单模式：不向勾选的好友发起 PK（输掉的对手也会自动加到这里，不影响照顾与雇佣）。"
            which == "care" && mode == "wl" -> "白名单模式：只帮勾选的好友喂食、洗澡或一键照顾（不影响 PK 与雇佣）；一个都不勾 = 不限。"
            which == "care" -> "黑名单模式：不帮勾选的好友喂食、洗澡或一键照顾（不影响 PK 与雇佣）。"
            which == "coinbag" && mode == "wl" -> "白名单模式：只抢勾选好友的福袋（不影响领自己名下的福袋）；一个都不勾 = 不限。"
            which == "coinbag" -> "黑名单模式：不抢勾选好友的福袋（不影响领自己名下的福袋）；一个都不勾 = 不限。"
            mode == "wl" -> "白名单模式：只和勾选的好友互动；一个都不勾 = 不限。"
            else -> "黑名单模式：勾选的好友不会被互动。"
        },
    ) {
        if (!isLinkPartners) {
            // 名单模式：白名单 = 只认名单内，黑名单 = 排除名单内；名单为空时两种都不限
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AevumButton("白名单", onClick = { haptics.tick(); mode = "wl" }, tone = if (mode == "wl") ButtonTone.PRIMARY else ButtonTone.SECONDARY, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(Space.sm))
                AevumButton("黑名单", onClick = { haptics.tick(); mode = "bl" }, tone = if (mode == "bl") ButtonTone.PRIMARY else ButtonTone.SECONDARY, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(Space.sm))
            Text(if (mode == "wl") "白名单：只对名单里的好友生效。" else "黑名单：名单里的好友会被排除。", style = AevumType.caption, color = c.inkMuted)
            Spacer(Modifier.height(Space.md))
        }
        if (roster.isEmpty() && !isLinkPartners) {
            Text("还没有好友列表。QQ 在运行时，几秒后再打开这里。", style = AevumType.body, color = c.inkMuted)
            Spacer(Modifier.height(Space.lg))
            AevumButton("刷新好友列表", onClick = { env.backend.requestRoster(); onDismiss() }, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh)
        } else {
        // 搜索框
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
                if (query.isEmpty()) Text(if (isLinkPartners) "搜好友或直接输入小号 QQ 号" else "搜昵称、宠物名或 QQ 号", style = AevumType.body, color = c.inkMuted)
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = AevumType.body.copy(color = c.ink),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "搜索好友" },
                )
            }
        }
        if (manualPartnerUin != null && manualPartnerUin !in chosen) {
            Spacer(Modifier.height(Space.xs))
            AevumButton(
                "添加 QQ 号 $manualPartnerUin",
                onClick = { haptics.tick(); chosen = chosen + manualPartnerUin; query = "" },
                tone = ButtonTone.SECONDARY,
            )
        }
        Spacer(Modifier.height(Space.sm))
        Text(
            if (isLinkPartners && roster.isEmpty()) "已选 ${chosen.size} 位伙伴（${chosen.joinToString("、").ifEmpty { "空" }}）"
            else "已选 ${chosen.size} / ${roster.size}",
            style = AevumType.label, color = c.inkMuted, modifier = Modifier.padding(Space.xs),
        )
        // 面板已关闭手势（sheetGesturesEnabled=false），列表按剩余空间自适应权重高度，保证底部按钮永不被裁切或挤扁。
        if (shown.isEmpty()) {
            Text(
                if (isLinkPartners && roster.isEmpty()) "好友列表尚未同步，可直接输入 QQ 号添加，或点保存。" else "没有匹配的好友",
                style = AevumType.caption, color = c.inkMuted, modifier = Modifier.padding(vertical = Space.md),
            )
        } else {
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = Space.sm),
            ) {
                items(shown, key = { it.uin }) { item ->
                    val uin = item.uin
                    val on = uin in chosen
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clip(RoundedCornerShape(Radius.sm))
                            .toggleable(value = on, role = Role.Checkbox, onValueChange = {
                                haptics.tick()
                                chosen = if (it) chosen + uin else chosen - uin
                            })
                            .padding(horizontal = Space.sm, vertical = Space.sm)
                            .animateItem(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(item.displayName.ifBlank { "（无昵称）" }, style = AevumType.bodyStrong, color = c.ink)
                            val sub = if (item.displayPetName.isNotEmpty()) "宠物：${item.displayPetName} · $uin" else uin
                            Text(sub, style = AevumType.caption, color = c.inkMuted)
                        }
                        CheckBoxDot(on)
                    }
                }
            }
        }
        Spacer(Modifier.height(Space.md))
        if (chosen.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                AevumButton("清空", onClick = { haptics.tick(); chosen = emptySet() }, tone = ButtonTone.SECONDARY, modifier = Modifier.weight(1f))
                AevumButton("保存", onClick = { haptics.confirm(); onSave(chosen.toList(), mode) }, modifier = Modifier.weight(2f))
            }
        } else {
            AevumButton("保存", onClick = { haptics.confirm(); onSave(chosen.toList(), mode) })
        }
        }
    }
}

/** 单选好友面板（例如福袋分享翻倍目标好友）：支持昵称/宠物名/QQ 号搜索，选中即保存。 */
@Composable
private fun SingleFriendPickerSheet(
    env: SettingsEnv,
    which: String,
    dataVersion: Int = 0,
    onDismiss: () -> Unit,
    onSelect: (uin: String, name: String) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val roster = remember(dataVersion) { SettingsRegistry.rosterFriends(env) }
    val isLinkMain = which == "link_main"
    val currentUin = remember {
        when (which) {
            "coinbag_share" -> env.string(io.github.juwanhwang.autoqqpet.store.SettingKeys.COINBAG_SHARE_TARGET_UIN.key, "").trim()
            "link_main" -> env.string(io.github.juwanhwang.autoqqpet.store.SettingKeys.LINK_MAIN_UIN.key, "").trim()
            else -> ""
        }
    }
    var query by remember { mutableStateOf("") }
    val shown = remember(query, roster) {
        if (query.isBlank()) roster else roster.filter { it.matchesQuery(query) }
    }
    val manualMainUin = if (isLinkMain) {
        io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(query).takeIf { it.length in 5..13 }
    } else null
    AevumSheet(
        onDismiss = onDismiss,
        sheetGesturesEnabled = false,
        title = when (which) {
            "coinbag_share" -> "选择福袋分享对象"
            "link_main" -> "选择目标大号"
            else -> "选择好友"
        },
        subtitle = when (which) {
            "link_main" -> "雇佣 PK 保镖、强约束雇佣打工与送败 PK 的目标大号（支持从好友列表选择，也可直接输入 QQ 号保存）。"
            else -> "领完支持翻倍的福袋后，后台静默向该好友发送分享卡片并领取翻倍金币。"
        },
    ) {
        if (roster.isEmpty() && !isLinkMain) {
            Text("还没有好友列表。QQ 在运行时，点下面刷新后再选。", style = AevumType.body, color = c.inkMuted)
            Spacer(Modifier.height(Space.lg))
            AevumButton("刷新好友列表", onClick = { env.backend.requestRoster(); onDismiss() }, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh)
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
                    if (query.isEmpty()) Text(if (isLinkMain) "搜昵称、宠物名或直接输入大号 QQ 号" else "搜昵称、宠物名或 QQ 号", style = AevumType.body, color = c.inkMuted)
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
            if (manualMainUin != null) {
                Spacer(Modifier.height(Space.xs))
                AevumButton(
                    "使用 QQ 号 $manualMainUin 作为目标大号",
                    onClick = { haptics.confirm(); onSelect(manualMainUin, manualMainUin) },
                    tone = ButtonTone.SECONDARY,
                )
            }
            Spacer(Modifier.height(Space.sm))
            if (shown.isEmpty()) {
                Text(
                    if (isLinkMain && roster.isEmpty()) "好友列表尚未同步，可直接输入大号 QQ 号并点击上方按钮保存。" else "没有匹配的好友",
                    style = AevumType.caption, color = c.inkMuted, modifier = Modifier.padding(vertical = Space.md),
                )
                if (isLinkMain && roster.isEmpty()) {
                    AevumButton("刷新好友列表", onClick = { env.backend.requestRoster(); onDismiss() }, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh)
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = Space.sm),
                ) {
                    items(shown, key = { it.uin }) { item ->
                        val selected = item.uin == currentUin
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clip(RoundedCornerShape(Radius.sm))
                                .background(if (selected) c.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
                                .selectable(selected = selected, role = Role.RadioButton, onClick = {
                                    haptics.confirm()
                                    onSelect(item.uin, item.displayName.ifBlank { item.uin })
                                })
                                .padding(horizontal = Space.sm, vertical = Space.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(item.displayName.ifBlank { "（无昵称）" }, style = AevumType.bodyStrong, color = c.ink)
                                val sub = if (item.displayPetName.isNotEmpty()) "宠物：${item.displayPetName} · ${item.uin}" else item.uin
                                Text(sub, style = AevumType.caption, color = c.inkMuted)
                            }
                            if (selected) Icon(Glyphs.Check, null, tint = c.accent, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
            if (currentUin.isNotEmpty()) {
                Spacer(Modifier.height(Space.md))
                AevumButton("清除已选好友", onClick = { haptics.tick(); onSelect("", "") }, tone = ButtonTone.GHOST)
            }
        }
    }
}

@Composable
private fun CloneSpacesSheet(
    env: SettingsEnv,
    onDismiss: () -> Unit,
    note: (String) -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    var loading by remember { mutableStateOf(true) }
    var busyUserId by remember { mutableStateOf<Int?>(null) }
    var spaces by remember { mutableStateOf<List<io.github.juwanhwang.autoqqpet.store.UserSpace.CloneSpace>?>(null) }

    fun refresh() {
        loading = true
        env.backend.inspectCloneSpaces { res ->
            spaces = res
            loading = false
        }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) { refresh() }

    AevumSheet(
        onDismiss = onDismiss,
        title = "QQ 分身双开支持",
        subtitle = "在系统 QQ 分身空间里安装独立的分身版 Autoqqpet，主 QQ 与分身 QQ 完全隔离、同时双挂互不影响。",
    ) {
        when {
            loading -> {
                Text("正在检测系统分身空间…", style = AevumType.body, color = c.inkMuted)
            }
            spaces == null -> {
                Text(
                    "未能获取 Root 权限，无法自动扫描或安装到分身空间。",
                    style = AevumType.body,
                    color = c.ink,
                )
                Spacer(Modifier.height(Space.sm))
                Text(
                    "如果你已开启系统 QQ 分身，可在电脑 ADB 或 Root 终端执行：\npm install-existing --user 999 ${env.context.packageName}",
                    style = AevumType.caption,
                    color = c.inkMuted,
                )
                Spacer(Modifier.height(Space.md))
                AevumButton("重新检测", onClick = { haptics.tick(); refresh() }, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh)
            }
            spaces.isNullOrEmpty() -> {
                Text(
                    "未检测到系统应用分身或工作资料空间。",
                    style = AevumType.body,
                    color = c.ink,
                )
                Spacer(Modifier.height(Space.sm))
                Text(
                    "请先在手机「系统设置 → 应用分身 / 双开」中开启 QQ 分身并登录一次，再回到这里一键安装分身版 Autoqqpet。",
                    style = AevumType.caption,
                    color = c.inkMuted,
                )
                Spacer(Modifier.height(Space.md))
                AevumButton("重新检测", onClick = { haptics.tick(); refresh() }, tone = ButtonTone.SECONDARY, glyph = Glyphs.Refresh)
            }
            else -> {
                val list = spaces.orEmpty()
                Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                    list.forEach { sp ->
                        val busy = busyUserId == sp.userId
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.md))
                                .background(c.sunken)
                                .padding(Space.md),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(sp.displayLabel, style = AevumType.bodyStrong, color = c.ink)
                                    Spacer(Modifier.height(2.dp))
                                    val statusText = when {
                                        sp.hasQQ && sp.hasAutoqqpet -> "已安装分身 QQ · 已安装分身版 Autoqqpet"
                                        sp.hasQQ -> "检测到分身 QQ · 尚未安装分身版 Autoqqpet"
                                        sp.hasAutoqqpet -> "未检测到 QQ · 已安装分身版 Autoqqpet"
                                        else -> "该空间尚未安装 QQ"
                                    }
                                    Text(statusText, style = AevumType.caption, color = c.inkMuted)
                                }
                            }
                            Spacer(Modifier.height(Space.sm))
                            if (!sp.hasAutoqqpet) {
                                AevumButton(
                                    if (busy) "正在安装…" else "一键安装到该分身空间",
                                    enabled = !busy && sp.hasQQ,
                                    onClick = {
                                        haptics.confirm()
                                        busyUserId = sp.userId
                                        env.backend.installIntoCloneSpace(sp.userId) { ok ->
                                            busyUserId = null
                                            if (ok) {
                                                note("已安装到${sp.displayLabel}，桌面已生成分身图标")
                                                refresh()
                                            } else {
                                                note("安装失败，请检查 Root 授权后重试")
                                            }
                                        }
                                    },
                                )
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                                    AevumButton(
                                        if (busy) "处理中…" else "打开分身版",
                                        enabled = !busy,
                                        onClick = {
                                            haptics.tick()
                                            busyUserId = sp.userId
                                            env.backend.launchCloneApp(sp.userId) { ok ->
                                                busyUserId = null
                                                if (ok) onDismiss() else note("拉起失败，请直接从桌面点击分身图标打开")
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                    AevumButton(
                                        "卸载分身",
                                        enabled = !busy,
                                        tone = ButtonTone.GHOST,
                                        onClick = {
                                            haptics.tick()
                                            busyUserId = sp.userId
                                            env.backend.uninstallFromCloneSpace(sp.userId) { ok ->
                                                busyUserId = null
                                                if (ok) {
                                                    note("已卸载该空间的分身版（不影响主空间）")
                                                    refresh()
                                                } else {
                                                    note("卸载失败")
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(Space.md))
                Text(
                    "使用说明：Zygisk 模式无需额外设置，安装后重启分身 QQ 即可自动连接；LSPosed 模式请在作用域里同时勾选分身 QQ。主空间与分身空间完全隔离，互不影响。",
                    style = AevumType.caption,
                    color = c.inkMuted,
                )
            }
        }
    }
}

@Composable
private fun ConfigBackupSheet(
    env: SettingsEnv,
    live: LiveState?,
    onDismiss: () -> Unit,
    note: (String) -> Unit,
    changed: () -> Unit,
) {
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var pendingExportJson by remember { mutableStateOf<String?>(null) }
    var parsedToImport by remember { mutableStateOf<io.github.juwanhwang.autoqqpet.store.ConfigBackup.ParsedBackup?>(null) }
    var includeFriends by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val saveLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val json = pendingExportJson
        pendingExportJson = null
        if (uri == null || json == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                io.github.juwanhwang.autoqqpet.store.ConfigBackup.writeToUri(env.context, uri, json)
            }
            if (ok) {
                haptics.confirm()
                note("配置 JSON 已导出")
            } else {
                errorText = "写入文件失败，请改用「复制 JSON」"
            }
        }
    }

    val openLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                io.github.juwanhwang.autoqqpet.store.ConfigBackup.readFromUri(env.context, uri)
            }
            if (text == null) {
                errorText = "读取文件失败"
                return@launch
            }
            val res = io.github.juwanhwang.autoqqpet.store.ConfigBackup.parse(text)
            res.onSuccess { b ->
                errorText = null
                includeFriends = b.friends.isNotEmpty()
                parsedToImport = b
            }.onFailure { e ->
                errorText = e.message ?: "无法解析配置文件"
            }
        }
    }

    AevumSheet(
        onDismiss = onDismiss,
        title = "配置备份与迁移",
        subtitle = "包含全部设置、排班方案、好友名单与外观偏好；不含账号会话与今日账本，换机或跨分身可直接导入。",
    ) {
        val parsed = parsedToImport
        if (parsed != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.md))
                    .background(c.sunken)
                    .padding(Space.md),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Text("已识别备份内容", style = AevumType.bodyStrong, color = c.ink)
                val meta = buildList {
                    add("${parsed.settings.size} 项设置")
                    if (parsed.scheduleCount > 0) add("${parsed.scheduleCount} 套排班")
                    if (parsed.friendListGroups > 0) add("${parsed.friendListGroups} 组好友名单")
                    if (parsed.uiPrefs.isNotEmpty()) add("外观偏好")
                }.joinToString(" · ")
                Text("内容：$meta", style = AevumType.caption, color = c.inkMuted)
                if (parsed.appVersion.isNotBlank()) {
                    Text("来源版本：v${parsed.appVersion}", style = AevumType.micro, color = c.inkFaint)
                }
            }
            if (parsed.friends.isNotEmpty()) {
                Spacer(Modifier.height(Space.sm))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.md))
                        .clickable { includeFriends = !includeFriends }
                        .padding(vertical = Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CheckBoxDot(includeFriends)
                    Spacer(Modifier.width(Space.sm))
                    Column(Modifier.weight(1f)) {
                        Text("同时导入好友名单", style = AevumType.body, color = c.ink)
                        Text("同号换机建议保留；迁到不同 QQ 小号可取消勾选", style = AevumType.caption, color = c.inkMuted)
                    }
                }
            }
            Spacer(Modifier.height(Space.md))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                AevumButton(
                    "返回",
                    tone = ButtonTone.GHOST,
                    onClick = { parsedToImport = null; errorText = null },
                    modifier = Modifier.weight(1f),
                )
                AevumButton(
                    "确认覆盖导入",
                    onClick = {
                        val r = io.github.juwanhwang.autoqqpet.store.ConfigBackup.apply(
                            context = env.context,
                            backup = parsed,
                            includeFriends = includeFriends,
                            currentSelfUin = SettingsRegistry.currentSelfUin(env),
                        )
                        haptics.confirm()
                        live?.refresh()
                        changed()
                        val selfWarn = if (r.clearedSelfLinkMain) "（检测到联动目标与当前账号相同，已自动清空防自指）" else ""
                        note("已导入 ${r.settingsCount} 项设置" + (if (r.friendsCount > 0) "与好友名单" else "") + selfWarn)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1.4f),
                )
            }
        } else {
            Text("导出配置", style = AevumType.label, color = c.inkMuted)
            Spacer(Modifier.height(Space.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                AevumButton(
                    "导出文件",
                    glyph = Glyphs.Download,
                    onClick = {
                        errorText = null
                        val json = io.github.juwanhwang.autoqqpet.store.ConfigBackup.exportJson(env.context)
                        pendingExportJson = json
                        val ok = runCatching {
                            saveLauncher.launch(io.github.juwanhwang.autoqqpet.store.ConfigBackup.exportFileName())
                            true
                        }.getOrDefault(false)
                        if (!ok) {
                            pendingExportJson = null
                            errorText = "无法打开系统文件选择器，请改用「复制 JSON」"
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                AevumButton(
                    "复制 JSON",
                    glyph = Glyphs.Copy,
                    tone = ButtonTone.SECONDARY,
                    onClick = {
                        errorText = null
                        val json = io.github.juwanhwang.autoqqpet.store.ConfigBackup.exportJson(env.context)
                        val cm = env.context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Autoqqpet 配置备份", json))
                        haptics.confirm()
                        note("配置 JSON 已复制到剪贴板，可在分身版直接粘贴导入")
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.lg))
            Text("导入配置", style = AevumType.label, color = c.inkMuted)
            Spacer(Modifier.height(Space.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                AevumButton(
                    "从文件导入",
                    tone = ButtonTone.SECONDARY,
                    onClick = {
                        errorText = null
                        val ok = runCatching {
                            openLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                            true
                        }.getOrDefault(false)
                        if (!ok) errorText = "无法打开系统文件选择器"
                    },
                    modifier = Modifier.weight(1f),
                )
                AevumButton(
                    "从剪贴板导入",
                    tone = ButtonTone.SECONDARY,
                    onClick = {
                        errorText = null
                        val cm = env.context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(env.context)?.toString().orEmpty()
                        val res = io.github.juwanhwang.autoqqpet.store.ConfigBackup.parse(clip)
                        res.onSuccess { b ->
                            includeFriends = b.friends.isNotEmpty()
                            parsedToImport = b
                        }.onFailure { e ->
                            errorText = e.message ?: "剪贴板不是有效的 Autoqqpet 配置 JSON"
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            errorText?.let { err ->
                Spacer(Modifier.height(Space.sm))
                Text(err, style = AevumType.caption, color = c.danger)
            }
        }
    }
}

@Composable
private fun CheckBoxDot(on: Boolean) {
    val c = Aevum.colors
    val bg by animateColorAsState(if (on) c.accent else androidx.compose.ui.graphics.Color.Transparent, snappySpring(), label = "cb")
    Box(
        Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .border(BorderStroke(1.5.dp, if (on) c.accent else c.lineStrong), RoundedCornerShape(7.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(Glyphs.Check, null, tint = c.onAccent, modifier = Modifier.size(16.dp))
    }
}

package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.ui.Route
import io.github.juwanhwang.autoqqpet.ui.components.AevumCard
import io.github.juwanhwang.autoqqpet.ui.components.AevumDialogHost
import io.github.juwanhwang.autoqqpet.ui.components.AevumSwitch
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.components.GlyphBadge
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.components.Page
import io.github.juwanhwang.autoqqpet.ui.components.ToastHost
import io.github.juwanhwang.autoqqpet.ui.components.rememberToast
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics

internal fun redPacketEnableConfirmDialog(onConfirm: () -> Unit): DialogSpec = DialogSpec(
    title = "开启自动抢红包？",
    message = "此功能独立于 QQ 宠物托管运行，直接调用 QQ 财付通拆包接口。\n\n" +
        "• 延迟过短或多群高频自动抢可能触发 QQ 钱包/财付通风控或验证，风险请自行判断并承担；\n" +
        "• 建议合理配置黑白名单与随机延迟（如 1000~2500ms），默认不抢自己发的红包；\n" +
        "• 若遇安全验证/实名限制将立即中止，绝不绕过。",
    confirm = "我已知晓，开启",
    dismiss = "暂不开启",
    onConfirm = onConfirm,
)

/**
 * 二级菜单：设置 →「特殊功能（非QQ宠物）」。
 * 承载与 QQ 宠物无关的扩展功能入口（如自动抢红包，带二级开关，点整行进入详细配置）。
 */
@Composable
fun SpecialFeaturesScreen(
    live: LiveState,
    onBack: () -> Unit,
    onOpen: (Route) -> Unit,
) {
    val backend = live.backend
    val c = Aevum.colors
    val haptics = rememberHaptics()
    val toast = rememberToast()
    var dialog by remember { mutableStateOf<DialogSpec?>(null) }

    val enabled = backend.bool(SettingKeys.RED_PACKET_ON.key, false)
    val listMode = RedPacketPolicy.ListMode.of(backend.string(SettingKeys.RED_PACKET_LIST_MODE.key, "wl"))
    val groupCount = RedPacketPolicy.parseIdCsv(backend.string(SettingKeys.RED_PACKET_GROUPS.key, "")).size
    val friendCount = RedPacketPolicy.parseIdCsv(backend.string(SettingKeys.RED_PACKET_FRIENDS.key, "")).size
    val delayMode = RedPacketPolicy.DelayMode.of(backend.string(SettingKeys.RED_PACKET_DELAY_MODE.key, "range"))
    val fixedMs = backend.int(SettingKeys.RED_PACKET_DELAY_FIXED_MS.key, 1500)
    val minMs = backend.int(SettingKeys.RED_PACKET_DELAY_MIN_MS.key, 1000)
    val maxMs = backend.int(SettingKeys.RED_PACKET_DELAY_MAX_MS.key, 2500)
    val normalOn = backend.bool(SettingKeys.RED_PACKET_NORMAL_ON.key, true)
    val passwordOn = backend.bool(SettingKeys.RED_PACKET_PASSWORD_ON.key, true)
    val voiceOn = backend.bool(SettingKeys.RED_PACKET_VOICE_ON.key, false)
    val notifyOn = backend.bool(SettingKeys.RED_PACKET_NOTIFY_ON.key, true)
    val thanksOn = backend.bool(SettingKeys.RED_PACKET_THANKS_ON.key, false)
    val keepAliveOn = backend.bool(SettingKeys.RED_PACKET_KEEPALIVE_ON.key, false)
    val pushWakeOn = backend.bool(SettingKeys.RED_PACKET_PUSH_WAKE_ON.key, false)

    val delayDesc = if (delayMode == RedPacketPolicy.DelayMode.FIXED) {
        "固定 ${fixedMs}ms"
    } else {
        "随机 ${minOf(minMs, maxMs)}~${maxOf(minMs, maxMs)}ms"
    }
    val typeDesc = buildList {
        if (normalOn) add("普通/拼手气")
        if (passwordOn) add("口令")
        if (voiceOn) add("语音提醒")
    }.ifEmpty { listOf("未选类型") }.joinToString("/")
    val screenOffDesc = when {
        keepAliveOn && pushWakeOn -> " · 后台/息屏保活+推送唤醒"
        keepAliveOn -> " · 后台/息屏保活"
        pushWakeOn -> " · 推送唤醒"
        else -> ""
    }
    val summaryText = if (enabled) {
        "${listMode.label}（${groupCount}群/${friendCount}友）· $typeDesc · $delayDesc · 通知${if (notifyOn) "开" else "关"} · 感谢${if (thanksOn) "开" else "关"}$screenOffDesc"
    } else {
        "支持普通及拼手气、口令自动拆包与语音红包直达提醒，支持后台/息屏保活与推送唤醒 · 点击进入配置"
    }

    fun requestToggle(next: Boolean) {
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

    Box(Modifier.fillMaxSize()) {
        Page(
            title = "特殊功能（非QQ宠物）",
            onBack = onBack,
            subtitle = "本页功能与 QQ 宠物托管无关，独立在 QQ 主进程运行。",
        ) {
            item(key = "red_packet_entry") {
                Spacer(Modifier.height(Space.md))
                AevumCard(contentPadding = PaddingValues(0.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 72.dp)
                            .clickable(onClickLabel = "进入自动抢红包配置") { onOpen(Route.RED_PACKET) }
                            .padding(horizontal = Space.lg, vertical = Space.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlyphBadge(Glyphs.Coin, if (enabled) c.accent else c.inkMuted, size = 40.dp)
                        Spacer(Modifier.width(Space.md))
                        Column(Modifier.weight(1f)) {
                            Text("自动抢红包", style = AevumType.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(3.dp))
                            Text(summaryText, style = AevumType.caption, color = c.inkMuted)
                        }
                        Spacer(Modifier.width(Space.sm))
                        Box(
                            modifier = Modifier
                                .toggleable(
                                    value = enabled,
                                    role = Role.Switch,
                                    onValueChange = { requestToggle(it) },
                                )
                                .semantics { stateDescription = if (enabled) "已开启" else "已关闭" }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                        ) {
                            AevumSwitch(checked = enabled)
                        }
                        Spacer(Modifier.width(2.dp))
                        Icon(Glyphs.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(18.dp))
                    }
                }
            }
            item(key = "note") {
                Spacer(Modifier.height(Space.md))
                AevumCard(color = c.sunken, border = null, contentPadding = PaddingValues(Space.md)) {
                    Text(
                        "提示：点「自动抢红包」行内文字可进入三级配置页，设置白名单/黑名单、勾选群聊和好友、延迟毫秒及感谢文案；右侧开关可直接启停。",
                        style = AevumType.caption,
                        color = c.inkMuted,
                    )
                }
            }
        }
        ToastHost(toast)
        AevumDialogHost(dialog) { dialog = null }
    }
}

package io.github.juwanhwang.autoqqpet.ui.settings

import android.content.Context
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.SettingKeys.Def
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.Route
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.theme.Motion
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.json.JSONObject

/**
 * 设置注册表 —— 设置页完全由这张表生成（数据驱动、声明式）。
 *
 * 加一个开关只需加一行，例如后端新增了 `setfoo op=on|off` 与 prefs 键 `foo_on`：
 *
 *   Toggle("foo_on", Group.PLAN, "某某功能", Glyphs.Sparkle, on = "开着时会发生什么。", off = "关着时会发生什么。", action = "setfoo"),
 *
 * 行为约定（与后端的契约见 docs/design/DESIGN.md）：
 *  - Toggle：写 prefs[key] 布尔 + 广播 `action op=on|off`；`local = true` 时只写本机外观偏好、不广播。
 *  - Choice：写 prefs[key] 字符串 + 广播 `action op=<值>`。
 *  - Number：写 prefs[key] 整数 + 广播 `action op=<op> n=<值>`。
 *  - Select / Action / Link：逻辑在 lambda 里（目录、名单这类动态内容）。
 * 要让 QQ 进程重装后也能恢复，新键还需加进 Store.SETTINGS_KEYS（后端负责）。
 *
 * 文案规则：title 说“是什么”，on/off/summary 说“会发生什么”，不解释实现。
 */
/**
 * 设置按主题分组（2026-10-16 v2.1 重排）：一个设置只出现在一个地方。
 * 照着“火花”页的做法——相关的开关、上限、提醒放在一起；火花的全部设置只在火花页里，这里只留入口。
 */
enum class Group(val title: String) {
    MANUAL("手动操作"),
    KEEPALIVE("后台运行"),
    PLAN("干活"),
    MONEY("金币与雇佣"),
    HIRED("被好友雇走"),
    ACCOUNT_LINK("大小号联动"),
    CARE("照顾与补给"),
    FREEBIES("每日白捡"),
    SPARK("火花"),
    PK("PK"),
    FRIEND_CARE("帮好友照顾"),
    FRIENDS("好友名单"),
    DATA("数据与报告"),
    LOOK("外观"),
    SUPPORT("诊断与反馈"),
    ABOUT("关于"),
}

data class Option(val value: String, val label: String, val detail: String? = null)

/** 设置项渲染时能用到的环境（由设置页实现）。 */
interface SettingsEnv {
    val context: Context
    val backend: Backend
    fun bool(key: String, def: Boolean): Boolean
    fun string(key: String, def: String): String
    fun int(key: String, def: Int): Int
    fun navigate(route: Route)
    fun dialog(spec: DialogSpec)
    fun openFriendList(which: String)
    fun openSingleFriend(which: String) {}
    fun openFatigueAlign() {}
    fun openCloneSpaces() {}
    fun openConfigBackup() {}
    val today: io.github.juwanhwang.autoqqpet.ui.data.TodayStats? get() = null
    fun note(text: String)
}

sealed class Setting(
    val id: String,
    val group: Group,
    val title: String,
    val glyph: ImageVector,
    val visible: (SettingsEnv) -> Boolean,
)

class Toggle(
    val key: String,
    group: Group,
    title: String,
    glyph: ImageVector,
    val on: String,
    val off: String,
    val action: String? = null,
    val default: Boolean = false,
    val local: Boolean = false,
    /** 打开前先确认（讲清后果）；为 null 直接打开。 */
    val confirmOn: ((SettingsEnv) -> DialogSpec)? = null,
    val enabledWhen: (SettingsEnv) -> Boolean = { true },
    /** 实验功能：命令含义已定，但字段号或数据来源仍是推断（SettingKeys.Def.experimental）。 */
    val experimental: Boolean = false,
    visible: (SettingsEnv) -> Boolean = { true },
    /** 开着时的文案随其它设置变化（为 null 用 [on]）。 */
    val onText: ((SettingsEnv) -> String)? = null,
) : Setting(key, group, title, glyph, visible)

class Choice(
    val key: String,
    group: Group,
    title: String,
    glyph: ImageVector,
    val options: List<Option>,
    val default: String,
    val action: String? = null,
    val local: Boolean = false,
    visible: (SettingsEnv) -> Boolean = { true },
    /** 以行内分段按钮直接展示（适合 2~3 项高频切换，如「大号配置 / 小号配置」），无需再弹一层面板。 */
    val inlineSegmented: Boolean = false,
    /** 自定义当前值解析（用于兼容旧配置自动推断）。 */
    val resolveCurrent: ((SettingsEnv) -> String)? = null,
    /** 行内分段模式尚未选中任何项时的引导说明。 */
    val emptyDetail: String? = null,
) : Setting(key, group, title, glyph, visible)

class NumberSetting(
    val key: String,
    group: Group,
    title: String,
    glyph: ImageVector,
    val unit: String,
    val range: IntRange,
    val default: Int,
    val presets: List<Int>,
    val summary: (Int) -> String,
    val action: String? = null,
    val op: String? = null,
    visible: (SettingsEnv) -> Boolean = { true },
    /**
     * “每日上限”类：存储里代表“不限”的值（-1；adv_max 沿用 0）。非 null 时编辑面板是显式的“不限 / 限制为 N”，
     * 选“限制”才出现数字（N ≥ 1、无上界），**任何时候都不显示“0 = 不限”**。
     */
    val unlimitedValue: Int? = null,
    /** 步进一次的步长（时刻类用 30 分钟），默认 1。 */
    val step: Int = 1,
    /** 到边界绕回（时刻类：23:30 再加 → 00:00），默认不绕、夹在 range 内。 */
    val wrap: Boolean = false,
    /** 值在步进器中间与预设钮上的显示格式（如分钟数 → "23:30"）；为 null 显示原数字 + unit。 */
    val formatValue: ((Int) -> String)? = null,
    /** 编辑面板里步进器下方的一句补充说明。 */
    val sheetNote: String? = null,
) : Setting(key, group, title, glyph, visible) {
    fun isUnlimited(v: Int): Boolean = unlimitedValue != null && (v == unlimitedValue || v < 1)
    /** 摘要：不限时统一说“不限”。 */
    fun summaryOf(v: Int): String = if (isUnlimited(v)) "不限" else summary(v)
}

class Select(
    id: String,
    group: Group,
    title: String,
    glyph: ImageVector,
    val options: (SettingsEnv) -> List<Option>,
    val current: (SettingsEnv) -> String,
    val onPick: (SettingsEnv, String) -> Unit,
    val summary: (SettingsEnv) -> String?,
    val sheetNote: (SettingsEnv) -> String? = { null },
    visible: (SettingsEnv) -> Boolean = { true },
) : Setting(id, group, title, glyph, visible)

class Action(
    id: String,
    group: Group,
    title: String,
    glyph: ImageVector,
    val summary: (SettingsEnv) -> String?,
    val run: (SettingsEnv) -> Unit,
    visible: (SettingsEnv) -> Boolean = { true },
) : Setting(id, group, title, glyph, visible)

/** 外观：一排圆形主题色色板，点一下立即生效。 */
class AccentPicker(
    id: String,
    group: Group,
    title: String,
    glyph: ImageVector,
    visible: (SettingsEnv) -> Boolean = { true },
) : Setting(id, group, title, glyph, visible)

class Link(
    id: String,
    group: Group,
    title: String,
    glyph: ImageVector,
    val route: Route,
    val summary: (SettingsEnv) -> String? = { null },
    visible: (SettingsEnv) -> Boolean = { true },
) : Setting(id, group, title, glyph, visible)

private typealias K = SettingKeys

/** 默认值只取 SettingKeys 一处，界面不再各写一份。 */
private fun bd(d: Def): Boolean = d.default as Boolean
private fun id(d: Def): Int = d.default as Int
private fun sd(d: Def): String = d.default as String

private fun linkUiRole(env: SettingsEnv): String =
    io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.resolveUiRole(
        role = env.string(K.LINK_ROLE.key, sd(K.LINK_ROLE)),
        mainUin = env.string(K.LINK_MAIN_UIN.key, ""),
        partnerUinsCsv = env.string(K.LINK_PARTNER_UINS.key, ""),
    )

private fun linkMainVisible(env: SettingsEnv): Boolean =
    env.bool(K.LINK_ON.key, bd(K.LINK_ON)) &&
        linkUiRole(env) == io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN

private fun linkAltVisible(env: SettingsEnv): Boolean =
    env.bool(K.LINK_ON.key, bd(K.LINK_ON)) &&
        linkUiRole(env) == io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_ALT

object SettingsRegistry {

    val all: List<Setting> = listOf(
        Link("manual", Group.MANUAL, "手动操作", Glyphs.Check, Route.MANUAL,
            summary = { "踩踩好友、签到领食物、领取学习道具、每日分享、一键名片赞" }),
        Link("profile_like", Group.MANUAL, "好友名片赞", Glyphs.Sparkle, Route.PROFILE_LIKE,
            summary = { env ->
                val on = env.backend.bool(K.PROFILE_LIKE_ON.key, false)
                val min = env.backend.int(K.PROFILE_LIKE_AT_MIN.key, 8 * 60 + 30).coerceIn(0, 1439)
                val time = "%02d:%02d".format(min / 60, min % 60)
                val total = io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets
                    .parse(env.backend.profileLikeTargetsJson()).values.sumOf { it.size }
                if (on) "自动 $time · 已勾 $total 人（独立于宠物托管）" else "手动模式 · 已勾 $total 人（可配多号名单与定时）"
            }),
        Toggle(
            K.QQ_QUICK_ENTRY_ON.key, Group.MANUAL, "QQ 首页快捷入口", Glyphs.Sparkle,
            on = "在 QQ 消息页顶部「+」左侧显示快捷入口图标，点开即可一键操作名片赞与宠物常用功能。",
            off = "不在 QQ 顶部栏显示快捷入口图标。",
            action = Backend.SETOPT, default = bd(K.QQ_QUICK_ENTRY_ON),
        ),
        Action(
            "align_fatigue", Group.MANUAL, "疲劳值校准", Glyphs.Clock,
            summary = { env ->
                env.backend.alignFatigueStatus?.text ?: run {
                    val t = env.today
                    val planning = t?.planningStudyWorkMinutes?.takeIf { it >= 0 }
                    val done = t?.studyWorkMinutes ?: 0
                    val hired = t?.hiredMinutes ?: 0
                    if (planning != null) {
                        val hiredPart = if (hired > 0) " · 被雇 ${io.github.juwanhwang.autoqqpet.ui.screens.fmtFatigueMin(hired)}/4h" else ""
                        "自家疲劳 ${io.github.juwanhwang.autoqqpet.ui.screens.fmtFatigueMin(planning)} · 已完成学工 ${io.github.juwanhwang.autoqqpet.ui.screens.fmtFatigueMin(done)}$hiredPart（点击对齐或校准）"
                    } else {
                        "对齐当日自家学工疲劳值（独立排除被雇佣 4h 上限）：一键清理残留或手动校准。"
                    }
                }
            },
            run = { env -> env.openFatigueAlign() },
        ),
        Link(
            "special_features", Group.MANUAL, "特殊功能（非QQ宠物）", Glyphs.Sparkle, Route.SPECIAL_FEATURES,
        ),
        // ── 干活 ──
        // “去哪打工”（work_career）已移到主页（打工优先时显示）；这里只显示目录状态，手动刷新在「运行诊断」里
        Link(
            "catalog_info", Group.PLAN, "打工目录", Glyphs.Briefcase, Route.DIAGNOSTICS,
            summary = { env -> catalogStamp(env) },
        ),
        Choice(
            K.ADV_MODE.key, Group.PLAN, "干活方式", Glyphs.Briefcase,
            options = listOf(
                Option("preset", "最优排班", "前 8h 自动跑最高效档，疲劳后切 45 分钟，临近 0 点自动降档不跨天"),
                Option("auto", "最优调度", "按自动目标算今天的最优安排"),
                Option("career", "开职业", "自动冲刺三隐藏与万象宗师，达成后按设定切换模式"),
                Option("rank", "冲榜", "周日新开启默认冲下周。请保持参榜地理位置设置开启，周日 22:00 定榜。"),
                Option("only", "只冒险", "不学习、不打工，只刷冒险"),
                Option("custom", "排班", "按排班页自己排好的顺序做"),
                Option("card", "纪念册", "专刷成长纪念册（支持打工职业纪念卡 / 学习学园纪念册 / 全部双轨切换），满 8 小时疲劳后继续收集"),
                Option("mix", "学习优先", "旧逻辑，疲惫后转冒险"),
                Option("work", "工作优先", "旧逻辑，疲惫后转冒险"),
            ),
            default = sd(K.ADV_MODE), action = Backend.SETOPT,
        ),
        Choice(
            K.STUDY_BRAKE.key, Group.PLAN, "学习停课线", Glyphs.Briefcase,
            options = listOf(
                Option("none", "不设线", "属性优先时打折也照上，属性总量最大"),
                Option("full", "只在全额时段上课", "学工累计过 8 小时就停课"),
                Option("no10", "一折时段停课", "学工累计过 12 小时就停课，默认这挡"),
            ),
            default = sd(K.STUDY_BRAKE), action = Backend.SETOPT,
        ),
        Link(
            "schedule", Group.PLAN, "排班", Glyphs.Calendar, Route.SCHEDULE,
            summary = { env ->
                val s = env.backend.loadSchedule()
                val on = env.backend.mode == "custom"
                when {
                    s.steps.isEmpty() -> "还没有排班"
                    on -> "正在使用 · ${s.steps.size} 步"
                    else -> "${s.steps.size} 步 · 未使用"
                }
            },
        ),
        NumberSetting(
            "adv_max", Group.PLAN, "每天最多冒险", Glyphs.Compass,
            unit = "次", range = 1..1_000_000, default = 0, presets = listOf(5, 10, 20, 50),
            summary = { n -> "$n 次，到了就改回学习或打工" },
            action = "adv", op = "limit", unlimitedValue = 0,
        ),
        NumberSetting(
            K.SHORT_ADV_GAP_S.key, Group.PLAN, "任务间隔", Glyphs.Compass,
            unit = "秒", range = 0..3600, default = id(K.SHORT_ADV_GAP_S), presets = listOf(0, 15, 45, 120),
            summary = { n -> if (n <= 0) "一件接一件不停" else "一件任务做完后，隔 $n 秒再开始下一件" },
            action = Backend.SETOPT,
        ),
        NumberSetting(
            K.SETTLE_BUFFER_S.key, Group.PLAN, "结算等待", Glyphs.Compass,
            unit = "秒", range = 0..300, default = id(K.SETTLE_BUFFER_S), presets = listOf(0, 5, 20, 60),
            summary = { n -> if (n <= 0) "任务时间到了，马上结算" else "任务时间到了之后，等 $n 秒再去结算" },
            action = Backend.SETOPT,
        ),
        Toggle(
            K.WORK_ITEM_ON.key, Group.PLAN, "打工自动用加成道具", Glyphs.Drop,
            on = "每趟打工开始后自动用一瓶打工加成道具（元气美式/波波奶茶等，每杯 +500 金币）；背包里没有就跳过。",
            off = "不自动喝。",
            action = Backend.SETOPT, default = bd(K.WORK_ITEM_ON),
        ),
        Toggle(
            K.STUDY_ITEM_ON.key, Group.PLAN, "学习自动用加成道具", Glyphs.Drop,
            on = "每趟学习开始后自动用一瓶学习加成道具（高钙奶/咕噜酸奶等，每杯 +1 属性）；每趟限 1 杯，背包里没有就跳过。",
            off = "不自动喝。",
            action = Backend.SETOPT, default = bd(K.STUDY_ITEM_ON),
        ),
        // ── v2701 打工委托刷新 ──
        Toggle(
            K.WORK_REFRESH_ON.key, Group.PLAN, "打工委托自动刷新", Glyphs.Refresh,
            on = "v2701 打工开工前按下方策略自动刷新委托，达标即停刷；绝不自动购买刷新券。",
            off = "不自动刷新（仍会在当前 4 张委托中择优）。",
            action = Backend.SETOPT, default = bd(K.WORK_REFRESH_ON),
        ),
        Choice(
            K.WORK_OFFER_STRATEGY.key, Group.PLAN, "委托选单策略", Glyphs.Target,
            options = listOf(
                Option("net_gold_hr", "净时薪金币", "扣掉体力饼干与清洁香皂成本，按每小时净赚金币排序"),
                Option("max_gold", "单次总金币最高", "按单趟总金币最高排序，同金币优先短单"),
                Option("points_hr", "时薪工分最高", "按每小时工分最高排序"),
                Option("balanced", "品质与净时薪均衡", "优先高品级委托，同品级按净时薪排序"),
            ),
            default = sd(K.WORK_OFFER_STRATEGY), action = Backend.SETOPT,
            visible = { env -> env.bool(K.WORK_REFRESH_ON.key, bd(K.WORK_REFRESH_ON)) },
        ),
        Choice(
            K.WORK_REFRESH_MIN_QUALITY.key, Group.PLAN, "达标停刷品质", Glyphs.Sparkle,
            options = listOf(
                Option("any", "不限品质", "有可做委托即停刷"),
                Option("blue", "蓝色及以上", "出现蓝/紫/金/红委托即停刷"),
                Option("purple", "紫色及以上", "出现紫/金/红委托即停刷"),
                Option("gold", "金色及以上", "出现金/红委托即停刷（默认）"),
                Option("red", "仅红色", "仅命中红色委托才停刷"),
            ),
            default = sd(K.WORK_REFRESH_MIN_QUALITY), action = Backend.SETOPT,
            visible = { env -> env.bool(K.WORK_REFRESH_ON.key, bd(K.WORK_REFRESH_ON)) },
        ),
        Toggle(
            K.WORK_REFRESH_FREE_ON.key, Group.PLAN, "优先用免费刷新", Glyphs.Refresh,
            on = "先消耗每日免费刷新次数。",
            off = "不使用每日免费刷新。",
            action = Backend.SETOPT, default = bd(K.WORK_REFRESH_FREE_ON),
            visible = { env -> env.bool(K.WORK_REFRESH_ON.key, bd(K.WORK_REFRESH_ON)) },
        ),
        Toggle(
            K.WORK_REFRESH_TICKET_ON.key, Group.PLAN, "允许用刷新券", Glyphs.Coin,
            on = "免费次数用完后消耗背包中的刷新券（遵守保留底线与单轮上限，疲劳期除工分策略外自动停用）。",
            off = "仅用免费刷新，绝不消耗刷新券。",
            action = Backend.SETOPT, default = bd(K.WORK_REFRESH_TICKET_ON),
            confirmOn = { env ->
                val maxT = env.int(K.WORK_REFRESH_MAX_TICKETS.key, id(K.WORK_REFRESH_MAX_TICKETS))
                val res = env.int(K.WORK_REFRESH_TICKET_RESERVE.key, id(K.WORK_REFRESH_TICKET_RESERVE))
                DialogSpec(
                    title = "开启刷新券自动消耗？",
                    message = "开启后，免费次数用完且当前 4 张委托未达品质阈值时，将自动使用背包中的委托刷新券。\n\n" +
                        "安全保护：单轮最多用 $maxT 张，库存保留底线 $res 张；疲劳期（除工分策略外）自动停用，且绝不会自动花金币购买刷新券。",
                    confirm = "确认开启",
                    dismiss = "先不用",
                )
            },
            visible = { env -> env.bool(K.WORK_REFRESH_ON.key, bd(K.WORK_REFRESH_ON)) },
        ),
        NumberSetting(
            K.WORK_REFRESH_MAX_TICKETS.key, Group.PLAN, "单轮最多用券", Glyphs.Coin,
            unit = "张", range = 0..20, default = id(K.WORK_REFRESH_MAX_TICKETS), presets = listOf(1, 3, 5, 10),
            summary = { n -> if (n <= 0) "本轮不使用刷新券" else "单次开工最多消耗 $n 张刷新券" },
            action = Backend.SETOPT,
            visible = { env ->
                env.bool(K.WORK_REFRESH_ON.key, bd(K.WORK_REFRESH_ON)) &&
                    env.bool(K.WORK_REFRESH_TICKET_ON.key, bd(K.WORK_REFRESH_TICKET_ON))
            },
        ),
        NumberSetting(
            K.WORK_REFRESH_TICKET_RESERVE.key, Group.PLAN, "刷新券保留底线", Glyphs.Lock,
            unit = "张", range = 0..999, default = id(K.WORK_REFRESH_TICKET_RESERVE), presets = listOf(0, 5, 10, 30),
            summary = { n -> if (n <= 0) "不留底，库存用完即止" else "持有量不高于 $n 张时停用刷新券" },
            action = Backend.SETOPT,
            visible = { env ->
                env.bool(K.WORK_REFRESH_ON.key, bd(K.WORK_REFRESH_ON)) &&
                    env.bool(K.WORK_REFRESH_TICKET_ON.key, bd(K.WORK_REFRESH_TICKET_ON))
            },
        ),
        Toggle(
            K.WORK_ALLOW_MOOD_COST.key, Group.PLAN, "允许耗心情长单", Glyphs.Heart,
            on = "允许选择扣减心情的 240 分钟长单参与择优。",
            off = "默认避开扣心情的 240 分钟长单（4 张全扣心情时优先刷新，无刷新再兜底）。",
            action = Backend.SETOPT, default = bd(K.WORK_ALLOW_MOOD_COST),
            visible = { env -> env.bool(K.WORK_REFRESH_ON.key, bd(K.WORK_REFRESH_ON)) },
        ),
        // ── v2701 加速沙漏 ──
        Toggle(
            K.HOURGLASS_ON.key, Group.PLAN, "自动使用加速沙漏", Glyphs.Bolt,
            on = "自家非被雇的打工/学习进行中自动使用背包沙漏缩短剩余时长，不增加额外疲劳。",
            off = "不自动使用加速沙漏。",
            action = Backend.SETOPT, default = bd(K.HOURGLASS_ON),
            confirmOn = { env ->
                val res = env.int(K.HOURGLASS_RESERVE.key, id(K.HOURGLASS_RESERVE))
                val cap = env.int(K.HOURGLASS_MAX_PER_TASK.key, id(K.HOURGLASS_MAX_PER_TASK))
                val strategy = env.string(K.HOURGLASS_STRATEGY.key, sd(K.HOURGLASS_STRATEGY))
                val capDesc = when {
                    strategy == "fill_task" || strategy == "full_45" -> "能直接堆满当前项目时一次性秒结"
                    cap <= 0 -> "单趟上限（不限）"
                    else -> "单趟上限（$cap 颗）"
                }
                DialogSpec(
                    title = "开启自动使用加速沙漏？",
                    message = "开启后，将按策略自动消耗背包中的加速沙漏缩短任务剩余时长，并拿满全额奖励、不增加额外工作疲劳。\n\n" +
                        "收益与安全保护：仅作用于本模块开启且未被好友雇佣的打工/学习；默认在未疲劳满档期全力加速，进入疲劳期后自动转为仅防满仓溢出（可下方调整，冲榜模式豁免）；遵守保留底线（$res 颗）与${capDesc}，自动避开尾部浪费。",
                    confirm = "确认开启",
                    dismiss = "先不用",
                )
            },
        ),
        Choice(
            K.HOURGLASS_SCOPE.key, Group.PLAN, "沙漏适用范围", Glyphs.Compass,
            options = listOf(
                Option("work", "仅打工", "只在打工任务中使用沙漏"),
                Option("study", "仅学习", "只在学习任务中使用沙漏"),
                Option("both", "打工与学习", "打工与学习都使用沙漏（冒险不支持加速）"),
            ),
            default = sd(K.HOURGLASS_SCOPE), action = Backend.SETOPT,
            visible = { env -> env.bool(K.HOURGLASS_ON.key, bd(K.HOURGLASS_ON)) },
        ),
        Choice(
            K.HOURGLASS_STRATEGY.key, Group.PLAN, "沙漏使用策略", Glyphs.Target,
            options = listOf(
                Option("anti_overflow", "防恢复溢出", "仅在自动恢复满仓暂停时用 1 颗重启倒计时"),
                Option("min_remain", "按剩余时长触发", "剩余时长达到下方门槛时批量加速，防尾部浪费"),
                Option("rank_only", "仅冲榜模式使用", "只在冲榜周冲刺期间自动加速"),
                Option("burn_all", "有库存就用", "按背包可用库存尽量加速，仍保留底线并防尾部浪费"),
                Option("fill_task", "能堆满才秒结", "判断当前可用沙漏能否直接把当前项目一口气堆满秒结：能堆满就一次用完所需沙漏秒结，堆不满则一颗不用"),
            ),
            default = sd(K.HOURGLASS_STRATEGY), action = Backend.SETOPT,
            visible = { env -> env.bool(K.HOURGLASS_ON.key, bd(K.HOURGLASS_ON)) },
        ),
        Choice(
            K.HOURGLASS_FATIGUE_MODE.key, Group.PLAN, "疲劳期沙漏策略", Glyphs.Shield,
            options = listOf(
                Option("anti_overflow", "仅防满仓溢出（推荐）", "未疲劳满档期全力加速；疲劳期停用批量消耗（常规策略满仓用 1 颗防溢出，能堆满才秒结策略不零散扣 1 颗，冲榜豁免）"),
                Option("pause", "疲劳期完全停用", "进入疲劳期后停止消耗沙漏，全部留给次日未疲劳满档期（冲榜豁免）"),
                Option("allow", "疲劳期照常使用", "不区分是否疲劳，始终按上方沙漏策略消耗"),
            ),
            default = sd(K.HOURGLASS_FATIGUE_MODE), action = Backend.SETOPT,
            visible = { env ->
                env.bool(K.HOURGLASS_ON.key, bd(K.HOURGLASS_ON)) &&
                    env.string(K.HOURGLASS_STRATEGY.key, sd(K.HOURGLASS_STRATEGY)).let {
                        it != "anti_overflow" && it != "rank_only"
                    }
            },
        ),
        NumberSetting(
            K.HOURGLASS_MIN_REMAIN_MIN.key, Group.PLAN, "触发最短剩余时长", Glyphs.Clock,
            unit = "分钟", range = 5..240, default = id(K.HOURGLASS_MIN_REMAIN_MIN), presets = listOf(15, 30, 60, 120),
            summary = { n -> "剩余不少于 $n 分钟时触发加速" },
            action = Backend.SETOPT,
            visible = { env ->
                env.bool(K.HOURGLASS_ON.key, bd(K.HOURGLASS_ON)) &&
                    env.string(K.HOURGLASS_STRATEGY.key, sd(K.HOURGLASS_STRATEGY)) == "min_remain"
            },
        ),
        NumberSetting(
            K.HOURGLASS_RESERVE.key, Group.PLAN, "沙漏保留底线", Glyphs.Lock,
            unit = "颗", range = 0..999, default = id(K.HOURGLASS_RESERVE), presets = listOf(0, 10, 30, 50),
            summary = { n -> if (n <= 0) "不留底，按所选策略使用" else "沙漏库存不高于 $n 颗时停止使用" },
            action = Backend.SETOPT,
            visible = { env -> env.bool(K.HOURGLASS_ON.key, bd(K.HOURGLASS_ON)) },
        ),
        NumberSetting(
            K.HOURGLASS_MAX_PER_TASK.key, Group.PLAN, "单趟最多用沙漏", Glyphs.Bolt,
            unit = "颗", range = 1..50, default = id(K.HOURGLASS_MAX_PER_TASK), presets = listOf(5, 10, 20, 45),
            summary = { n -> "单趟任务最多使用 $n 颗沙漏" },
            action = Backend.SETOPT, unlimitedValue = 0,
            sheetNote = "防止单趟异常清空背包；设不限时仍受服务端单趟上限约束。",
            visible = { env ->
                env.bool(K.HOURGLASS_ON.key, bd(K.HOURGLASS_ON)) &&
                    env.string(K.HOURGLASS_STRATEGY.key, sd(K.HOURGLASS_STRATEGY)).let {
                        it != "fill_task" && it != "full_45"
                    }
            },
        ),
        // ── 疲劳后动作（8h 疲劳线与 12h 重度疲劳线双档接管，优先级仅低于冲榜与手动纪念册模式） ──
        Choice(
            K.FATIGUE_ACTION.key, Group.PLAN, "到达 8h 疲劳线后动作", Glyphs.Moon,
            options = listOf(
                Option("none", "跟随原模式", "满 8 小时轻度疲劳后不做特殊切换，按当前干活方式继续运行"),
                Option(
                    "study_unfinished",
                    "补修未结课课程（拿结课奖励）",
                    "满 8 小时疲劳后自动扫描各学园未结课课程并补修，收割结课额外属性奖励（优先级仅低于冲榜与手动纪念册；全部结课或触及金币底线自动退回原模式）",
                ),
                Option(
                    "collect_cards",
                    "刷纪念册（职业/学习成长纪念册）",
                    "前 8 小时走原模式赚满收益，满 8 小时疲劳后自动接管收集成长纪念册（支持切换打工职业/学习学园/全部）；全部集齐后自动退回原模式",
                ),
                Option(
                    "adventure",
                    "去冒险（不受疲劳打折）",
                    "满 8 小时疲劳后自动改刷冒险（优先按冒险偏好选最优项，遵守每日上限与不跨 0 点保护）",
                ),
            ),
            default = sd(K.FATIGUE_ACTION), action = Backend.SETOPT,
        ),
        Choice(
            K.HEAVY_FATIGUE_ACTION.key, Group.PLAN, "到达 12h 重度疲劳线后动作", Glyphs.Moon,
            options = listOf(
                Option("none", "延续当前", "满 12 小时一折重度疲劳后不额外切换：若 8h 已设动作则沿用，否则跟随原模式"),
                Option(
                    "study_unfinished",
                    "补修未结课课程（拿结课奖励）",
                    "满 12 小时进入一折重度疲劳后自动扫描各学园未结课课程并补修（优先级高于 8h 动作，仅低于冲榜与手动纪念册）",
                ),
                Option(
                    "collect_cards",
                    "刷纪念册（职业/学习成长纪念册）",
                    "满 12 小时进入一折重度疲劳后自动接管收集所选成长纪念册（职业纪念卡 / 学习学园 / 全部）",
                ),
                Option(
                    "adventure",
                    "去冒险（不受疲劳打折）",
                    "满 12 小时进入一折重度疲劳后自动改刷冒险（不受一折影响，遵守每日上限与不跨 0 点保护）",
                ),
            ),
            default = sd(K.HEAVY_FATIGUE_ACTION), action = Backend.SETOPT,
        ),
        Choice(
            K.FATIGUE_STUDY_ATTR.key, Group.PLAN, "疲劳补修课程属性", Glyphs.Target,
            options = listOf(
                Option("auto", "自动（全部未结课）", "力量、智力、魅力只要未结课且有结课奖励的课程都自动学"),
                Option("力量", "仅力量", "只补修力量属性的未结课课程"),
                Option("智力", "仅智力", "只补修智力属性的未结课课程"),
                Option("魅力", "仅魅力", "只补修魅力属性的未结课课程"),
            ),
            default = sd(K.FATIGUE_STUDY_ATTR), action = Backend.SETOPT,
            visible = { env ->
                env.string(K.FATIGUE_ACTION.key, sd(K.FATIGUE_ACTION)) == "study_unfinished" ||
                    env.string(K.HEAVY_FATIGUE_ACTION.key, sd(K.HEAVY_FATIGUE_ACTION)) == "study_unfinished"
            },
        ),
        // ── 纪念册收集配置（独立模式与疲劳后刷纪念册共用） ──
        Choice(
            K.CARD_TRACK.key, Group.PLAN, "纪念册收集类型", Glyphs.Sparkle,
            options = listOf(
                Option("work", "打工职业（职业纪念卡）", "自动收集各职业打工委托掉落的职业纪念卡"),
                Option("study", "学习学园（学习纪念册）", "自动收集各学园/年级课程的三档纪念卡（纪念/珍藏/鎏金 0/3），并可选冲毕业证书"),
                Option("both", "全部（学习 + 职业双轨）", "先清学习纪念册，再自动转刷职业纪念卡"),
            ),
            default = sd(K.CARD_TRACK), action = Backend.SETOPT,
            visible = { env ->
                env.string(K.ADV_MODE.key, sd(K.ADV_MODE)) == "card" ||
                    env.string(K.FATIGUE_ACTION.key, sd(K.FATIGUE_ACTION)) == "collect_cards" ||
                    env.string(K.HEAVY_FATIGUE_ACTION.key, sd(K.HEAVY_FATIGUE_ACTION)) == "collect_cards"
            },
        ),
        Choice(
            K.CARD_STUDY_ATTR.key, Group.PLAN, "学习纪念册属性筛选", Glyphs.Target,
            options = listOf(
                Option("auto", "全部属性", "力量、智力、魅力所有课程的三档纪念卡都会自动收集"),
                Option("力量", "仅力量", "只收集力量属性课程的纪念/珍藏/鎏金纪念卡"),
                Option("智力", "仅智力", "只收集智力属性课程的纪念/珍藏/鎏金纪念卡"),
                Option("魅力", "仅魅力", "只收集魅力属性课程的纪念/珍藏/鎏金纪念卡"),
            ),
            default = sd(K.CARD_STUDY_ATTR), action = Backend.SETOPT,
            visible = { env ->
                val cardActive = env.string(K.ADV_MODE.key, sd(K.ADV_MODE)) == "card" ||
                    env.string(K.FATIGUE_ACTION.key, sd(K.FATIGUE_ACTION)) == "collect_cards" ||
                    env.string(K.HEAVY_FATIGUE_ACTION.key, sd(K.HEAVY_FATIGUE_ACTION)) == "collect_cards"
                val tr = env.string(K.CARD_TRACK.key, sd(K.CARD_TRACK))
                cardActive && (tr == "study" || tr == "both")
            },
        ),
        Toggle(
            K.CARD_STUDY_GRADUATE_ON.key, Group.PLAN, "学习纪念册冲毕业证", Glyphs.Book,
            on = "某学园课程三档纪念卡均已集齐但尚未毕业时，自动修学分冲毕业证书并解锁下一年级/学园。",
            off = "只收集课程三档纪念卡（纪念/珍藏/鎏金 0/3），不刷纯学分课。",
            action = Backend.SETOPT, default = bd(K.CARD_STUDY_GRADUATE_ON),
            visible = { env ->
                val cardActive = env.string(K.ADV_MODE.key, sd(K.ADV_MODE)) == "card" ||
                    env.string(K.FATIGUE_ACTION.key, sd(K.FATIGUE_ACTION)) == "collect_cards" ||
                    env.string(K.HEAVY_FATIGUE_ACTION.key, sd(K.HEAVY_FATIGUE_ACTION)) == "collect_cards"
                val tr = env.string(K.CARD_TRACK.key, sd(K.CARD_TRACK))
                cardActive && (tr == "study" || tr == "both")
            },
        ),
        Choice(
            K.CARD_STRATEGY.key, Group.PLAN, "职业纪念卡选单优先", Glyphs.Sparkle,
            options = listOf(
                Option("shortest", "最短耗时优先（默认）", "优先 10 分钟等耗时最短的未集齐委托，最快抽卡"),
                Option("most_missing", "缺卡最多优先", "优先 0/3、1/3 缺卡最多的未集齐委托"),
                Option("net_gold", "兼顾净时薪金币", "在未集齐的委托里优先挑净时薪更高的一趟"),
            ),
            default = sd(K.CARD_STRATEGY), action = Backend.SETOPT,
            visible = { env ->
                val cardActive = env.string(K.ADV_MODE.key, sd(K.ADV_MODE)) == "card" ||
                    env.string(K.FATIGUE_ACTION.key, sd(K.FATIGUE_ACTION)) == "collect_cards" ||
                    env.string(K.HEAVY_FATIGUE_ACTION.key, sd(K.HEAVY_FATIGUE_ACTION)) == "collect_cards"
                val tr = env.string(K.CARD_TRACK.key, sd(K.CARD_TRACK))
                cardActive && (tr == "work" || tr == "both")
            },
        ),
        Toggle(
            K.CARD_FREE_REFRESH.key, Group.PLAN, "纪念册 4 单全齐免费刷新", Glyphs.Refresh,
            on = "当前职业 4 张委托均已集齐且图鉴未满时，自动消耗每日免费刷新换池。",
            off = "不自动消耗免费刷新，直接做最短委托换池。",
            action = Backend.SETOPT, default = bd(K.CARD_FREE_REFRESH),
            visible = { env ->
                val cardActive = env.string(K.ADV_MODE.key, sd(K.ADV_MODE)) == "card" ||
                    env.string(K.FATIGUE_ACTION.key, sd(K.FATIGUE_ACTION)) == "collect_cards" ||
                    env.string(K.HEAVY_FATIGUE_ACTION.key, sd(K.HEAVY_FATIGUE_ACTION)) == "collect_cards"
                val tr = env.string(K.CARD_TRACK.key, sd(K.CARD_TRACK))
                cardActive && (tr == "work" || tr == "both")
            },
        ),
        Toggle(
            K.CARD_TICKET_REFRESH.key, Group.PLAN, "纪念册 4 单全齐用刷新券", Glyphs.Refresh,
            on = "免费刷新用完后继续消耗刷新券换池（遵守打工刷单里的保留底线与单轮上限）。",
            off = "不自动消耗刷新券（默认）。",
            action = Backend.SETOPT, default = bd(K.CARD_TICKET_REFRESH),
            visible = { env ->
                val cardActive = env.string(K.ADV_MODE.key, sd(K.ADV_MODE)) == "card" ||
                    env.string(K.FATIGUE_ACTION.key, sd(K.FATIGUE_ACTION)) == "collect_cards" ||
                    env.string(K.HEAVY_FATIGUE_ACTION.key, sd(K.HEAVY_FATIGUE_ACTION)) == "collect_cards"
                val tr = env.string(K.CARD_TRACK.key, sd(K.CARD_TRACK))
                cardActive && (tr == "work" || tr == "both")
            },
        ),
        Choice(
            K.CARD_AFTER_DONE.key, Group.PLAN, "纪念册集齐后动作", Glyphs.Briefcase,
            options = listOf(
                Option("prev", "切回原模式", "集齐后自动切回进入纪念册前的干活模式"),
                Option("preset", "最优排班", "集齐后切到最优排班"),
                Option("auto", "最优调度", "集齐后切到最优调度"),
                Option("only", "只冒险", "集齐后切到只冒险"),
                Option("custom", "排班", "集齐后切到自定义排班"),
                Option("notify", "仅提醒", "发通知提醒并待机，不自动切换模式"),
            ),
            default = sd(K.CARD_AFTER_DONE), action = Backend.SETOPT,
            visible = { env -> env.string(K.ADV_MODE.key, sd(K.ADV_MODE)) == "card" },
        ),
        NumberSetting(
            K.ENCOURAGE_TIMES.key, Group.PLAN, "学习/打工鼓励次数", Glyphs.Sparkle,
            unit = "次", range = 0..10, default = id(K.ENCOURAGE_TIMES), presets = listOf(0, 1, 3, 5, 10),
            summary = { n ->
                when {
                    n <= 0 -> "不自动鼓励"
                    n == 1 -> "每次学习/打工开始后鼓励 1 次"
                    else -> "每次学习/打工共鼓励 $n 次：第 1 次在开始后，其余在进行中陆续补上"
                }
            },
            action = Backend.SETOPT,
        ),
        Toggle(
            K.ADV_WEATHER_RECALL_ON.key, Group.PLAN, "天色不对自动召回", Glyphs.Compass,
            on = "自动或排班派出的冒险刚出发就发现天色不对时，立刻召回重新出发。手动开的冒险不查。",
            off = "天色不对的冒险也照常跑完。",
            action = Backend.SETOPT, default = bd(K.ADV_WEATHER_RECALL_ON),
        ),
        Toggle(
            K.JOB_AUTO_UNLOCK_ON.key, Group.PLAN, "职业树自动解锁", Glyphs.Sparkle,
            on = "满足职业树晋升条件且金币安全时自动消耗金币解锁职业（遵守金币底线与上限）。",
            off = "不自动花金币解锁，满足条件后由你在 QQ 里手动解锁。",
            action = Backend.SETOPT, default = bd(K.JOB_AUTO_UNLOCK_ON),
            confirmOn = { env ->
                val reserve = env.int(K.GOLD_RESERVE.key, id(K.GOLD_RESERVE))
                val maxSingle = env.int(K.JOB_UNLOCK_MAX_SINGLE.key, id(K.JOB_UNLOCK_MAX_SINGLE))
                val maxDaily = env.int(K.JOB_UNLOCK_MAX_DAILY.key, id(K.JOB_UNLOCK_MAX_DAILY))
                val capHint = buildString {
                    append("单次上限：").append(if (maxSingle > 0) "$maxSingle 金币" else "不限")
                    append(" · 每日上限：").append(if (maxDaily > 0) "$maxDaily 金币" else "不限")
                }
                DialogSpec(
                    title = "开启职业树自动解锁？",
                    message = "开启后，满足晋升条件的职业将自动消耗金币解锁，单次可能消耗 1,000～80,000+ 金币（高阶职业花费更高）。\n\n" +
                        "安全保护：严格遵守金币底线（当前预留 $reserve 金币），并受下方上限限制（$capHint）。\n\n" +
                        "默认仅在「开职业」模式下解锁冲刺目标，也可调整为全模式自动解锁 1~4 层。",
                    confirm = "确认开启",
                    dismiss = "先不用",
                )
            },
        ),
        Choice(
            K.JOB_AUTO_UNLOCK_SCOPE.key, Group.PLAN, "自动解锁范围", Glyphs.Target,
            options = listOf(
                Option("target", "仅冲刺目标", "仅在「开职业」模式中自动解锁三隐藏与万象宗师（默认，最小权限）"),
                Option("all", "全部职业树（1~4 层）", "全模式自动解锁满足条件的 1~4 层职业与万象宗师"),
            ),
            default = sd(K.JOB_AUTO_UNLOCK_SCOPE), action = Backend.SETOPT,
            visible = { env -> env.bool(K.JOB_AUTO_UNLOCK_ON.key, bd(K.JOB_AUTO_UNLOCK_ON)) },
        ),
        NumberSetting(
            K.JOB_UNLOCK_MAX_SINGLE.key, Group.PLAN, "单次解锁金币上限", Glyphs.Coin,
            unit = "金币", range = 1..1_000_000, default = id(K.JOB_UNLOCK_MAX_SINGLE),
            presets = listOf(5_000, 20_000, 50_000, 100_000),
            summary = { n -> "单次自动解锁最多花费 $n 金币（仍受金币底线保护）" },
            action = Backend.SETOPT, unlimitedValue = 0, step = 1_000,
            sheetNote = "单次费用超过此上限的职业将跳过自动解锁，保留给你手动决定。",
            visible = { env -> env.bool(K.JOB_AUTO_UNLOCK_ON.key, bd(K.JOB_AUTO_UNLOCK_ON)) },
        ),
        NumberSetting(
            K.JOB_UNLOCK_MAX_DAILY.key, Group.PLAN, "每日解锁金币上限", Glyphs.Coin,
            unit = "金币", range = 1..5_000_000, default = id(K.JOB_UNLOCK_MAX_DAILY),
            presets = listOf(10_000, 50_000, 100_000, 200_000),
            summary = { n -> "每天自动解锁累计最多花费 $n 金币（跨天清零）" },
            action = Backend.SETOPT, unlimitedValue = 0, step = 5_000,
            sheetNote = "达到每日上限后当日不再自动解锁，次日零点清零恢复。",
            visible = { env -> env.bool(K.JOB_AUTO_UNLOCK_ON.key, bd(K.JOB_AUTO_UNLOCK_ON)) },
        ),

        Toggle(
            K.PROGRESS_ON.key, Group.DATA, "实时任务叙事", Glyphs.Sparkle,
            on = "主页显示宠物此刻在做什么，比如“正在为客人占卜…”。",
            off = "只显示任务名与倒计时。",
            action = Backend.SETOPT, default = bd(K.PROGRESS_ON),
        ),
        Toggle(
            K.SETTLE_VIEW_ON.key, Group.DATA, "读结算明细", Glyphs.Target,
            on = "每次结算读服务器的奖励明细：算进今日收益，也用来判断哪一档干累了。",
            off = "不读明细，疲劳只按目录读数判断。",
            action = Backend.SETOPT, default = bd(K.SETTLE_VIEW_ON),
        ),
        Toggle(
            K.LEARN_REWARDS_ON.key, Group.DATA, "用实收校准收益", Glyphs.Pulse,
            on = "目录不报金币的岗位，用它过去真实拿到的金币参与比价，至少有两次样本才用。",
            off = "只按目录上的数字比价。",
            action = Backend.SETOPT, default = bd(K.LEARN_REWARDS_ON),
            visible = { env -> env.bool(K.SETTLE_VIEW_ON.key, bd(K.SETTLE_VIEW_ON)) },
        ),
        Toggle(
            K.SETTLE_CLAIM_ON.key, Group.DATA, "到期发领奖", Glyphs.Check,
            on = "到点像在 QQ 页面里一样点一下领奖。",
            off = "不点，等服务器到点自己结算。",
            action = Backend.SETOPT, default = bd(K.SETTLE_CLAIM_ON),
        ),
        Toggle(
            K.ATTR_READ_ON.key, Group.DATA, "读属性与战力", Glyphs.Target,
            on = "每小时读一次力量、智力、魅力，主页显示，PK 也按真实战力挑对手。",
            off = "不读，主页不显示属性，PK 只按名单挑。",
            action = Backend.SETOPT, default = bd(K.ATTR_READ_ON),
        ),
        Toggle(
            K.EXP_READ_ON.key, Group.DATA, "读每日经验", Glyphs.Sparkle,
            on = "每小时读一次今日经验和各项任务进度，主页显示。",
            off = "不读。",
            action = Backend.SETOPT, default = bd(K.EXP_READ_ON),
        ),

        // ── 后台运行（A：不拉前台也一直跑）──
        Action(
            "keepalive_help", Group.KEEPALIVE, "让它在后台一直跑", Glyphs.Info,
            summary = { "电池、闹钟、作用域怎么设" },
            run = { env -> env.dialog(DialogSpec(title = "后台一直跑需要的手机设置", message = KeepAliveSetup.HELP, confirm = "知道了", dismiss = null)) },
        ),
        Action(
            "exact_alarm_qq", Group.KEEPALIVE, "QQ 的精确闹钟", Glyphs.Clock,
            summary = { env -> exactAlarmText(env) },
            run = { env -> if (!KeepAliveSetup.openExactAlarm(env.context)) env.note("打不开系统设置，请手动在 设置 → 应用 → QQ → 闹钟和提醒 里开") },
        ),
        Toggle(
            K.ALARM_CLOCK_ON.key, Group.KEEPALIVE, "强力唤醒", Glyphs.Bell,
            on = "唤醒用系统闹钟级别，息屏省电模式下也准点。状态栏会出现闹钟图标。",
            off = "用普通精确唤醒。",
            action = Backend.SETOPT, default = bd(K.ALARM_CLOCK_ON),
            confirmOn = {
                DialogSpec(
                    title = "打开强力唤醒？",
                    message = "唤醒会以“闹钟”的身份排进系统，省电模式不会推迟它。\n\n" +
                        "状态栏会常驻一个闹钟图标，锁屏可能显示“下一个闹钟”的时间。",
                    confirm = "打开",
                    dismiss = "先不用",
                )
            },
        ),
        Toggle(
            K.SCREEN_PAUSE_ON.key, Group.KEEPALIVE, "息屏时暂停", Glyphs.Bell,
            on = "屏幕熄灭期间不发任何请求：不派新活、不照顾、不轮询，到期的任务也先不结算。",
            off = "息屏也照常跑。",
            action = Backend.SETOPT, default = bd(K.SCREEN_PAUSE_ON),
        ),
        Choice(
            K.NOTIFY_OPEN.key, Group.KEEPALIVE, "点通知打开", Glyphs.Bell,
            options = listOf(
                Option("qq", "QQ", "点常驻通知和提醒通知打开 QQ（默认，与一直以来的行为相同）"),
                Option("app", "模块", "点常驻通知和提醒通知打开模块主界面"),
            ),
            default = sd(K.NOTIFY_OPEN), action = Backend.SETOPT,
        ),
        Toggle(
            K.NIGHT_PAUSE_ON.key, Group.KEEPALIVE, "夜间暂停", Glyphs.Bell,
            on = "在设定的夜间时段（默认 1:30–6:30）不发任何请求：不派新活、不照顾、不轮询，到期的任务也先不结算。",
            off = "夜间也照常跑。",
            action = Backend.SETOPT, default = bd(K.NIGHT_PAUSE_ON),
        ),
        NumberSetting(
            K.NIGHT_PAUSE_START.key, Group.KEEPALIVE, "夜间暂停开始", Glyphs.Clock,
            unit = "", range = 0..1439, default = id(K.NIGHT_PAUSE_START), presets = listOf(1380, 0, 90),
            summary = { m -> "每天 " + io.github.juwanhwang.autoqqpet.pet.SparkTonight.hhmm(m) + " 开始，本机时间" },
            action = Backend.SETOPT, step = 30, wrap = true,
            formatValue = { m -> io.github.juwanhwang.autoqqpet.pet.SparkTonight.hhmm(m) },
            sheetNote = "开始晚于结束就是跨过零点，比如 23:00 到 02:00。",
            visible = { env -> env.bool(K.NIGHT_PAUSE_ON.key, bd(K.NIGHT_PAUSE_ON)) },
        ),
        NumberSetting(
            K.NIGHT_PAUSE_END.key, Group.KEEPALIVE, "夜间暂停结束", Glyphs.Clock,
            unit = "", range = 0..1439, default = id(K.NIGHT_PAUSE_END), presets = listOf(390, 120, 420),
            summary = { m -> "每天 " + io.github.juwanhwang.autoqqpet.pet.SparkTonight.hhmm(m) + " 结束，本机时间" },
            action = Backend.SETOPT, step = 30, wrap = true,
            formatValue = { m -> io.github.juwanhwang.autoqqpet.pet.SparkTonight.hhmm(m) },
            visible = { env -> env.bool(K.NIGHT_PAUSE_ON.key, bd(K.NIGHT_PAUSE_ON)) },
        ),
        NumberSetting(
            K.LOG_KEEP_DAYS.key, Group.KEEPALIVE, "日志保留", Glyphs.Calendar,
            unit = "天", range = 1..14, default = id(K.LOG_KEEP_DAYS), presets = listOf(1, 3, 7, 14),
            summary = { n -> if (n <= 1) "只留今天" else "保留最近 $n 天，含今天" },
            action = Backend.SETOPT,
        ),

        // ── 金币与雇佣 ──
        NumberSetting(
            K.GOLD_RESERVE.key, Group.MONEY, "金币底线", Glyphs.Coin,
            unit = "金币", range = 0..100_000, default = id(K.GOLD_RESERVE), presets = listOf(0, 300, 1000, 3000),
            summary = { n -> if (n <= 0) "不留底，能花就花" else "交学费后至少还剩 $n" },
            action = Backend.SETOPT,
        ),
        NumberSetting(
            K.ATTR_LOSS_BUDGET.key, Group.MONEY, "今日可亏金币", Glyphs.Coin,
            unit = "金币", range = 0..100_000, default = id(K.ATTR_LOSS_BUDGET), presets = listOf(0, 500, 1000, 3000),
            summary = { n -> if (n <= 0) "一分不亏：属性优先也要保住早上的金币，不够先赚钱" else "属性优先时，今天最多净花 $n 金币上课，不为了保住金币先去赚钱" },
            action = Backend.SETOPT,
        ),
        Toggle(
            K.HIRE_ON.key, Group.MONEY, "开工雇佣好友", Glyphs.Users,
            on = "开工时雇佣一个好友，优先挑加成最高的，不能雇就换下一个。",
            off = "只干自己的。",
            action = Backend.SETOPT, default = bd(K.HIRE_ON),
        ),
        NumberSetting(
            K.HIRE_MAX.key, Group.MONEY, "每天最多雇几次", Glyphs.Users,
            unit = "次", range = 1..1_000_000, default = id(K.HIRE_MAX), presets = listOf(1, 3, 5, 10),
            summary = { n -> "$n 次" },
            action = Backend.SETOPT, unlimitedValue = -1,
            visible = { env -> env.bool(K.HIRE_ON.key, bd(K.HIRE_ON)) },
        ),
        Action(
            "hire_list", Group.MONEY, "雇佣名单", Glyphs.Users,
            summary = { env ->
                val f = friends(env)
                val n = csv(f.optString("hire_list")).size
                val mode = f.optString("hire_list_mode").takeIf { it == "wl" || it == "bl" } ?: "wl"
                when {
                    n == 0 -> "不限 · 开工时自动挑最合适的"
                    mode == "wl" -> "白名单 · 只雇勾选的 $n 位好友"
                    else -> "黑名单 · 不雇勾选的 $n 位好友"
                }
            },
            run = { env -> env.openFriendList("hire") },
            visible = { env -> env.bool(K.HIRE_ON.key, bd(K.HIRE_ON)) },
        ),
        Choice(
            K.HIRE_FEED_MODE.key, Group.MONEY, "雇佣后自动喂食", Glyphs.Heart,
            options = listOf(
                Option("off", "关闭", "雇佣成功后不喂食"),
                Option("fixed", "固定数量", "每次雇到好友就喂指定数量的饼干，默认 1 块，喂饱即停"),
                Option("target", "按饱食度", "低于目标才喂，达到或超过目标就停，默认 80%"),
            ),
            default = sd(K.HIRE_FEED_MODE), action = Backend.SETOPT,
        ),
        NumberSetting(
            K.HIRE_FEED_COUNT.key, Group.MONEY, "每次喂几块饼干", Glyphs.Heart,
            unit = "块", range = 1..10, default = id(K.HIRE_FEED_COUNT), presets = listOf(1, 2, 3, 5),
            summary = { n -> "每次雇佣喂 $n 块，不占照顾好友次数" },
            sheetNote = "再次雇到同一位好友也会喂。只用背包里的饼干，喂饱或用完就停。",
            action = Backend.SETOPT,
            visible = { it.string(K.HIRE_FEED_MODE.key, sd(K.HIRE_FEED_MODE)) == "fixed" },
        ),
        NumberSetting(
            K.HIRE_FEED_TARGET.key, Group.MONEY, "目标饱食度", Glyphs.Heart,
            unit = "%", range = 1..100, default = id(K.HIRE_FEED_TARGET), presets = listOf(70, 80, 90, 100),
            summary = { n -> "雇佣后喂到 $n%，不占照顾好友次数" },
            sheetNote = "只用背包里的饼干。每喂一块就检查饱食度，最后一块可能让饱食度略高于目标。",
            action = Backend.SETOPT,
            visible = { it.string(K.HIRE_FEED_MODE.key, sd(K.HIRE_FEED_MODE)) == "target" },
        ),
        Toggle(
            K.RECALL_ON.key, Group.HIRED, "被雇走时自动召回", Glyphs.Bolt,
            on = "确认被好友雇走后，进度到 71% 自动叫回来：拿满基础工资和 75% 分成，干完不召回只拿 10% 分成。",
            off = "不召回，让它干完。",
            action = Backend.SETOPT, default = bd(K.RECALL_ON),
            confirmOn = {
                DialogSpec(
                    title = "打开自动召回？",
                    message = "只召回确认是被好友雇走的打工（服务器通知里有“雇佣了”、且不是 Autoqqpet 开的）；你在 QQ 里亲手开的打工默认不会被召回，除非再打开下面那项「增强识别」。",
                    confirm = "打开",
                    dismiss = "先不用",
                )
            },
        ),
        Choice(
            K.RECALL_MODE.key, Group.HIRED, "什么时候召回", Glyphs.Clock,
            options = listOf(
                Option("best_split", "拿到大头再召回", "进度过 71% 时召回，分成最多"),
                Option("immediate", "立刻召回", "一发现就叫回来"),
            ),
            default = sd(K.RECALL_MODE), action = Backend.SETOPT,
            visible = { env -> env.bool(K.RECALL_ON.key, bd(K.RECALL_ON)) },
        ),
        Toggle(
            K.RECALL_EXTERNAL_ON.key, Group.HIRED, "增强识别", Glyphs.Bolt,
            on = "认不出是不是被雇走时也直接按上面的时机召回，不再核对通知。包括你在 QQ 里亲手开的工，它会被中途叫回、按当时进度结算。",
            off = "只处理确认被好友雇走的打工，亲手开的不动。",
            action = Backend.SETOPT, default = bd(K.RECALL_EXTERNAL_ON),
            confirmOn = {
                DialogSpec(
                    title = "打开增强识别？",
                    message = "打开后，模块认不出是不是被雇走的打工也会直接召回；你在 QQ 里亲手开的工同样会被中途叫回、按当时进度结算，不会等它干完。确定要打开？",
                    confirm = "打开",
                    dismiss = "先不用",
                )
            },
            visible = { env -> env.bool(K.RECALL_ON.key, bd(K.RECALL_ON)) || env.bool(K.HIRE_ALERT_ON.key, bd(K.HIRE_ALERT_ON)) },
        ),

        // ── 大小号联动 ──
        Toggle(
            K.LINK_ON.key, Group.ACCOUNT_LINK, "启用大小号联动", Glyphs.Users,
            on = "已开启，请先在下方选择当前账号配置。",
            onText = { env ->
                when (linkUiRole(env)) {
                    io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN ->
                        "当前为大号配置：仅对信任小号生效被雇召回保护与防误拉黑。"
                    io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_ALT ->
                        "当前为小号配置：围绕目标大号执行雇佣 PK、打工与每日送败。"
                    else ->
                        "已开启，请先在下方点选「大号配置」或「小号配置」。"
                }
            },
            off = "未启用大小号联动，开启后可按大号与小号分别配置。",
            action = Backend.SETOPT, default = bd(K.LINK_ON),
        ),
        Choice(
            K.LINK_ROLE.key, Group.ACCOUNT_LINK, "当前账号配置", Glyphs.Users,
            options = listOf(
                Option(
                    io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN,
                    "大号配置",
                    "大号只需添加自家小号与设置召回保护，无需配置雇佣与送败。",
                ),
                Option(
                    io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_ALT,
                    "小号配置",
                    "选定目标大号，按下方开关自动雇大号 PK、打工与每日送败。",
                ),
            ),
            default = sd(K.LINK_ROLE),
            action = Backend.SETOPT,
            visible = { env -> env.bool(K.LINK_ON.key, bd(K.LINK_ON)) },
            inlineSegmented = true,
            resolveCurrent = ::linkUiRole,
            emptyDetail = "请先点选「大号配置」或「小号配置」，再显示对应选项。",
        ),
        // —— 大号配置专属选项 ——
        Action(
            "link_partner_uins", Group.ACCOUNT_LINK, "信任的联动小号", Glyphs.Users,
            summary = { env ->
                val partners = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.parseUinCsv(
                    env.string(K.LINK_PARTNER_UINS.key, ""),
                )
                if (partners.isNotEmpty()) {
                    "已信任 ${partners.size} 位联动小号（被雇佣按下方召回策略执行，PK 绝不误拉黑）"
                } else {
                    "未添加 · 点击勾选自家小号，也可手动输入 QQ 号"
                }
            },
            run = { env -> env.openFriendList("link_partners") },
            visible = ::linkMainVisible,
        ),
        Choice(
            K.LINK_PARTNER_RECALL_MODE.key, Group.ACCOUNT_LINK, "被联动小号雇佣时召回", Glyphs.Bolt,
            options = listOf(
                Option("best_split", "进度到 71% 再召回", "默认：兼顾分成，防止大号秒召回作废小号打工"),
                Option("none", "不召回（让小号干完）", "被联动小号雇走时不自动召回也不提醒"),
                Option("follow", "跟随全局召回设置", "与普通好友采用相同的召回策略"),
            ),
            default = sd(K.LINK_PARTNER_RECALL_MODE), action = Backend.SETOPT,
            visible = ::linkMainVisible,
        ),
        // —— 小号配置专属选项 ——
        Action(
            "link_main_target", Group.ACCOUNT_LINK, "目标大号", Glyphs.Users,
            summary = { env ->
                val uin = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(
                    env.string(K.LINK_MAIN_UIN.key, ""),
                )
                val savedName = env.string(K.LINK_MAIN_NAME.key, "").trim()
                val selfUin = currentSelfUin(env)
                when {
                    uin.isEmpty() -> "未选择 · 点击从好友列表选大号、也可手动输入 QQ 号"
                    selfUin.isNotEmpty() && uin == selfUin -> "⚠️ 已选 $uin 与当前账号相同（运行时自动熔断，请重选）"
                    else -> {
                        val matched = rosterFriends(env).firstOrNull { it.uin == uin }
                        val showName = matched?.displayName?.ifBlank { savedName }.orEmpty().ifBlank { savedName }
                        if (showName.isNotEmpty() && showName != uin) "$showName（$uin）" else uin
                    }
                }
            },
            run = { env -> env.openSingleFriend("link_main") },
            visible = ::linkAltVisible,
        ),
        Toggle(
            K.LINK_PK_HIRE_ON.key, Group.ACCOUNT_LINK, "每天雇大号 PK", Glyphs.Target,
            on = "每天优先雇佣指定大号当保镖打 PK（独立于普通顺带 PK 开关，同步计入每日 PK 次数）。",
            off = "不雇佣大号当 PK 保镖。",
            action = Backend.SETOPT, default = bd(K.LINK_PK_HIRE_ON),
            visible = ::linkAltVisible,
        ),
        NumberSetting(
            K.LINK_PK_HIRE_TARGET.key, Group.ACCOUNT_LINK, "每天雇大号 PK 次数", Glyphs.Target,
            unit = "次", range = 1..20, default = id(K.LINK_PK_HIRE_TARGET), presets = listOf(3, 5, 10),
            summary = { n -> "每天雇大号当保镖打 $n 场 PK" },
            sheetNote = "优先于普通随机 PK 与送败 PK；对手自动排除自己与大号，战力按我方与大号较高者估算。",
            action = Backend.SETOPT,
            visible = { env ->
                linkAltVisible(env) &&
                    env.bool(K.LINK_PK_HIRE_ON.key, bd(K.LINK_PK_HIRE_ON))
            },
        ),
        Toggle(
            K.LINK_PK_CYCLE_REHIRE_ON.key, Group.ACCOUNT_LINK, "每次打完自动解雇重雇（刷佣金）", Glyphs.Refresh,
            on = "前 N-1 次每打完 1 场立刻取消雇佣再重新付费雇佣，给大号刷满佣金；金币暂不足时先等打工攒够再续雇（晚间 22:30 仍不足则兜底放行送败）。",
            off = "保持原有逻辑：建立一次雇佣合约后免费复用打完，不主动取消雇佣。",
            action = Backend.SETOPT, default = bd(K.LINK_PK_CYCLE_REHIRE_ON),
            visible = { env ->
                linkAltVisible(env) &&
                    env.bool(K.LINK_PK_HIRE_ON.key, bd(K.LINK_PK_HIRE_ON))
            },
        ),
        Toggle(
            K.LINK_PK_FILL_TEN_ON.key, Group.ACCOUNT_LINK, "末次雇佣打满 10 场收益 PK", Glyphs.Target,
            on = "第 N 次付费雇佣后暂不解雇，免费复用连打到今日满 10 场收益 PK（如第 5 次连打 6 场），满 10 场后再取消雇佣并进入送败。",
            off = "第 N 次同样只打 1 场后就立刻取消雇佣。",
            action = Backend.SETOPT, default = bd(K.LINK_PK_FILL_TEN_ON),
            visible = { env ->
                linkAltVisible(env) &&
                    env.bool(K.LINK_PK_HIRE_ON.key, bd(K.LINK_PK_HIRE_ON)) &&
                    env.bool(K.LINK_PK_CYCLE_REHIRE_ON.key, bd(K.LINK_PK_CYCLE_REHIRE_ON))
            },
        ),
        Toggle(
            K.LINK_WORK_HIRE_ON.key, Group.ACCOUNT_LINK, "雇大号打工（强约束）", Glyphs.Briefcase,
            on = "打工必须雇到指定大号才开工；大号不可雇或被拒时绝不换人、绝不独自开工（冲榜期间自动挂起防卡死）。",
            off = "打工不强制绑定大号。",
            action = Backend.SETOPT, default = bd(K.LINK_WORK_HIRE_ON),
            visible = ::linkAltVisible,
        ),
        Choice(
            K.LINK_WORK_WAIT_POLICY.key, Group.ACCOUNT_LINK, "大号不可雇时策略", Glyphs.Clock,
            options = listOf(
                Option("wait", "严格等待大号空闲", "按 2→3→5 分钟阶梯等待重试，绝不独自打工"),
                Option("other_task", "先做学习或冒险", "等待大号期间可改做学习或冒险，仍绝不独自打工"),
            ),
            default = sd(K.LINK_WORK_WAIT_POLICY), action = Backend.SETOPT,
            visible = { env ->
                linkAltVisible(env) &&
                    env.bool(K.LINK_WORK_HIRE_ON.key, bd(K.LINK_WORK_HIRE_ON))
            },
        ),
        Toggle(
            K.LINK_WORK_CAP_FALLBACK.key, Group.ACCOUNT_LINK, "大号达上限后按原计划跑", Glyphs.Refresh,
            on = "仅当大号达到今日被雇时间或次数上限时，当天放行小号按原本计划正常打工，次日零点自动恢复强约束；大号仅暂忙时仍严格等待。",
            off = "即使大号达到今日被雇上限，当天也继续按上方策略等待或改做学习与冒险，绝不自己打工。",
            action = Backend.SETOPT, default = bd(K.LINK_WORK_CAP_FALLBACK),
            visible = { env ->
                linkAltVisible(env) &&
                    env.bool(K.LINK_WORK_HIRE_ON.key, bd(K.LINK_WORK_HIRE_ON))
            },
        ),
        Toggle(
            K.LINK_PK_LOSE_ON.key, Group.ACCOUNT_LINK, "每天输给大号 PK", Glyphs.Target,
            on = "每天主动向指定大号发起 PK 送败，绕过战力与名单限制，双层保护绝不拉黑大号（连赢 3 场自动熔断）。",
            off = "不向大号送败。",
            action = Backend.SETOPT, default = bd(K.LINK_PK_LOSE_ON),
            visible = ::linkAltVisible,
        ),
        NumberSetting(
            K.LINK_PK_LOSE_TARGET.key, Group.ACCOUNT_LINK, "每天输给大号次数", Glyphs.Target,
            unit = "次", range = 1..10, default = id(K.LINK_PK_LOSE_TARGET), presets = listOf(1, 3, 5),
            summary = { n -> "每天确认输给大号 $n 场" },
            sheetNote = "只统计结算称号确认输掉的场次；若连续意外打赢大号 3 场或尝试达上限会自动熔断。",
            action = Backend.SETOPT,
            visible = { env ->
                linkAltVisible(env) &&
                    env.bool(K.LINK_PK_LOSE_ON.key, bd(K.LINK_PK_LOSE_ON))
            },
        ),
        Choice(
            K.LINK_PK_LOSE_TIMING.key, Group.ACCOUNT_LINK, "送败时机", Glyphs.Clock,
            options = listOf(
                Option("after_reward", "打完今日收益 PK 后", "默认等满今日收益 PK 后再送败（未开普通 PK 时自动下调门槛防死锁）"),
                Option("anytime", "随时（雇大号 PK 后）", "雇大号 PK 完成后即可向大号送败"),
            ),
            default = sd(K.LINK_PK_LOSE_TIMING), action = Backend.SETOPT,
            visible = { env ->
                linkAltVisible(env) &&
                    env.bool(K.LINK_PK_LOSE_ON.key, bd(K.LINK_PK_LOSE_ON))
            },
        ),

        // ── 照顾与补给 ──
        NumberSetting(
            K.STAMINA_FLOOR.key, Group.CARE, "体力低于多少就喂", Glyphs.Bolt,
            unit = "", range = 0..100, default = id(K.STAMINA_FLOOR), presets = listOf(20, 30, 50, 70),
            summary = { n -> "体力低于 $n 先喂饱再干活" },
            action = Backend.SETOPT,
        ),
        NumberSetting(
            K.CLEAN_FLOOR.key, Group.CARE, "清洁低于多少就洗", Glyphs.Drop,
            unit = "", range = 0..100, default = id(K.CLEAN_FLOOR), presets = listOf(20, 30, 50, 70),
            summary = { n -> "清洁低于 $n 先洗干净再干活" },
            action = Backend.SETOPT,
        ),
        NumberSetting(
            K.MOOD_ADV_FLOOR.key, Group.CARE, "低心情自动冒险恢复", Glyphs.Compass,
            unit = "", range = 0..90, default = id(K.MOOD_ADV_FLOOR), presets = listOf(0, 20, 30, 50),
            summary = { n -> if (n <= 0) "已关闭（不因心情低穿插冒险）" else "心情低于 $n 时自动穿插一趟短冒险恢复（30分钟内最多一次）" },
            action = Backend.SETOPT,
        ),
        Toggle(
            K.FEED_FULL_ON.key, Group.CARE, "饱食不足马上喂", Glyphs.Bolt,
            on = "照顾检查时只要饱食没满就喂到满，不等低于体力地板。",
            off = "体力低于地板了才喂（默认）。",
            action = Backend.SETOPT, default = bd(K.FEED_FULL_ON),
        ),
        Toggle(
            K.AUTO_BUY.key, Group.CARE, "用完自动补货", Glyphs.Coin,
            on = "饼干或香皂用完，用金币买 10 个。",
            off = "用完就停下照顾，等你补货。",
            action = Backend.SETOPT, default = bd(K.AUTO_BUY),
        ),
        NumberSetting(
            K.BISCUIT_PRICE.key, Group.CARE, "饼干单价", Glyphs.Coin,
            unit = "金币", range = 0..10_000, default = id(K.BISCUIT_PRICE), presets = listOf(5, 10, 20),
            summary = { n -> "最优调度按 $n 金币一块饼干算补给账" },
            action = Backend.SETOPT,
        ),
        NumberSetting(
            K.SOAP_PRICE.key, Group.CARE, "香皂片单价", Glyphs.Coin,
            unit = "金币", range = 0..10_000, default = id(K.SOAP_PRICE), presets = listOf(2, 5, 10),
            summary = { n -> "最优调度按 $n 金币一片香皂算补给账" },
            action = Backend.SETOPT,
        ),

        // ── 提醒 ──
        Toggle(
            "hire_alert_on", Group.HIRED, "被雇佣时提醒", Glyphs.Bell,
            on = "确认被好友雇走、进度到 71% 时发通知提醒你去召回，自动召回开着时不提醒。",
            off = "不提醒。",
            action = "hirealert",
        ),
        Toggle(
            K.HIRED_POLL_ON.key, Group.HIRED, "检查是否被雇佣", Glyphs.Users,
            on = "每 10 分钟看一眼 QQ 宠物的消息，找“雇佣了你”的通知。",
            off = "不看。认不出被雇佣，自动召回和提醒都不会生效。",
            action = Backend.SETOPT, default = bd(K.HIRED_POLL_ON),
        ),

        Toggle(
            K.DAILY_REPORT_ON.key, Group.DATA, "每日报告", Glyphs.Calendar,
            on = "每天零点把昨天做了什么、赚了多少归档，保留近 30 天历史趋势。",
            off = "不生成报告。",
            action = Backend.SETOPT, default = bd(K.DAILY_REPORT_ON),
        ),
        Link(
            "report_history", Group.DATA, "历史战报与趋势", Glyphs.Pulse, Route.REPORTS,
            summary = { "查看近 7 天 / 30 天金币、属性、工分与学工时长趋势" },
        ),

        // ── 每日白捡（只领自己的东西，不花金币）──
        Toggle(
            K.CHECKIN_FOOD_ON.key, Group.FREEBIES, "每日签到领食物", Glyphs.Check,
            on = "每天领一次签到送的饼干。",
            off = "不自动领。",
            action = Backend.SETOPT, default = bd(K.CHECKIN_FOOD_ON),
        ),
        Toggle(
            K.MAIL_CLAIM_ON.key, Group.FREEBIES, "信箱一键领取", Glyphs.Bell,
            on = "每 6 小时一键领一次信箱奖励；没有可领的就跳过。",
            off = "不自动领。",
            action = Backend.SETOPT, default = bd(K.MAIL_CLAIM_ON), experimental = true,
        ),
        // “信箱可领提醒”（mail_check_on）已从界面移除：信箱列表没有“已领”标志，只读判断不了可不可领（R7），键保留兼容
        Toggle(
            K.COINBAG_ON.key, Group.FREEBIES, "自动领福袋", Glyphs.Coin,
            on = "自己名下、好友头像上，有福袋就自动领。",
            off = "不领福袋。",
            action = Backend.SETOPT, default = bd(K.COINBAG_ON),
        ),
        NumberSetting(
            K.COINBAG_MAX.key, Group.FREEBIES, "每天最多领福袋", Glyphs.Coin,
            unit = "个", range = 1..1_000_000, default = id(K.COINBAG_MAX), presets = listOf(5, 10, 20, 50),
            summary = { n -> "$n 个" },
            action = Backend.SETOPT, unlimitedValue = -1,
            visible = { env -> env.bool(K.COINBAG_ON.key, bd(K.COINBAG_ON)) },
        ),
        NumberSetting(
            K.COINBAG_EVERY_MIN.key, Group.FREEBIES, "福袋扫描间隔", Glyphs.Coin,
            unit = "分钟", range = 1..60, default = id(K.COINBAG_EVERY_MIN), presets = listOf(5, 10, 20, 30),
            summary = { n -> "$n 分钟" },
            action = Backend.SETOPT,
            visible = { env -> env.bool(K.COINBAG_ON.key, bd(K.COINBAG_ON)) },
        ),
        Action(
            "coinbag_list", Group.FREEBIES, "好友福袋名单", Glyphs.Users,
            summary = { env ->
                val f = friends(env)
                val n = csv(f.optString("coinbag_list")).size
                val mode = f.optString("coinbag_list_mode").takeIf { it == "wl" || it == "bl" } ?: "bl"
                when {
                    n == 0 -> "不限 · 自动抢所有有福袋的好友（不影响领自己福袋）"
                    mode == "wl" -> "白名单 · 只抢勾选的 $n 位好友福袋"
                    else -> "黑名单 · 不抢勾选的 $n 位好友福袋"
                }
            },
            run = { env -> env.openFriendList("coinbag") },
            visible = { env -> env.bool(K.COINBAG_ON.key, bd(K.COINBAG_ON)) },
        ),
        Toggle(
            K.COINBAG_SHARE_DOUBLE_ON.key, Group.FREEBIES, "福袋分享金币翻倍", Glyphs.External,
            on = "领完支持翻倍的福袋时，自动静默发分享卡片给指定好友并领额外翻倍金币（同一福袋当日只分享一次）。",
            off = "只正常领福袋，不发送分享卡片。",
            action = Backend.SETOPT, default = bd(K.COINBAG_SHARE_DOUBLE_ON),
            visible = { env -> env.bool(K.COINBAG_ON.key, bd(K.COINBAG_ON)) },
        ),
        Action(
            "coinbag_share_target", Group.FREEBIES, "福袋分享对象", Glyphs.Users,
            summary = { env ->
                val uin = env.string(K.COINBAG_SHARE_TARGET_UIN.key, "").trim()
                val savedName = env.string(K.COINBAG_SHARE_TARGET_NAME.key, "").trim()
                if (uin.isEmpty()) {
                    "未选择好友 · 点击指定 1 位好友接收分享卡片"
                } else {
                    val matched = rosterFriends(env).firstOrNull { it.uin == uin }
                    val showName = matched?.displayName?.ifBlank { savedName }.orEmpty().ifBlank { savedName }
                    if (showName.isNotEmpty() && showName != uin) "$showName（$uin）" else uin
                }
            },
            run = { env -> env.openSingleFriend("coinbag_share") },
            visible = { env ->
                env.bool(K.COINBAG_ON.key, bd(K.COINBAG_ON)) &&
                    env.bool(K.COINBAG_SHARE_DOUBLE_ON.key, bd(K.COINBAG_SHARE_DOUBLE_ON))
            },
        ),
        Toggle(
            K.SVIP_GIFT_ON.key, Group.FREEBIES, "每日领 SVIP 礼包", Glyphs.Sparkle,
            on = "每天自动领取 SVIP 每日礼包（点券、饼干等）；不是 SVIP 或今天已领过会跳过。",
            off = "不自动领取。",
            action = Backend.SETOPT, default = bd(K.SVIP_GIFT_ON),
        ),
        Toggle(
            K.DIARY_LIKE_ON.key, Group.FREEBIES, "日记点赞", Glyphs.Heart,
            on = "每天给最近几篇日记点赞；已经点过的服务器不会理会，不会重复计。",
            off = "不自动点赞。",
            action = Backend.SETOPT, default = bd(K.DIARY_LIKE_ON),
        ),
        Toggle(
            K.DAILY_ITEM_ON.key, Group.FREEBIES, "每日领学习道具", Glyphs.Sparkle,
            on = "每天领一次免费学习道具（高钙奶 ×1，出门学习可用）；已经领过会跳过。",
            off = "不自动领。",
            action = Backend.SETOPT, default = bd(K.DAILY_ITEM_ON),
        ),
        Toggle(
            K.AD_GIFT_ON.key, Group.FREEBIES, "每日广告福利", Glyphs.Sparkle,
            on = "每天领取一次每日广告福利。",
            off = "不领取。",
            action = Backend.SETOPT, default = bd(K.AD_GIFT_ON),
        ),
        Toggle(
            K.AD_COIN_ON.key, Group.FREEBIES, "结算广告金币", Glyphs.Coin,
            on = "打工结算后自动领取结算页的广告金币。",
            off = "不领取。",
            action = Backend.SETOPT, default = bd(K.AD_COIN_ON),
        ),
        Toggle(
            K.AD_STUDY_ON.key, Group.FREEBIES, "学习结算广告奖励", Glyphs.Sparkle,
            on = "v2701 新版学习结算后自动领取激励广告奖励（如高钙奶等，极致冲榜期自动跳过）。",
            off = "不领取学习结算广告奖励。",
            action = Backend.SETOPT, default = bd(K.AD_STUDY_ON),
        ),
        Toggle(
            K.AD_BACKGROUND_CLAIM_ON.key, Group.FREEBIES, "后台领取广告奖励", Glyphs.Sparkle,
            on = "跳过广告播放直接上报完成领取（默认关）。这属于伪造广告曝光，可能触发账号风控或封禁，请自行评估风险。",
            off = "正常播放广告后再领取。",
            action = Backend.SETOPT, default = bd(K.AD_BACKGROUND_CLAIM_ON),
        ),
        Link(
            "ad_sweep", Group.FREEBIES, "历史广告补领", Glyphs.Coin, Route.AD_SWEEP,
            summary = { "查看进度" },
        ),
        // ── 好友 ──
        Link(
            "spark", Group.SPARK, "火花", Glyphs.Flame, Route.SPARK,
            summary = { env -> sparkSummary(env) },
        ),
        // 火花的开关/上限/提醒只在火花页（SPARK_PAGE），这里不重复放（B4：回踩访客、每天自动踩、熄灭提醒曾两处都有）
        Toggle(
            K.PK_ON.key, Group.PK, "任务中顺带 PK", Glyphs.Target,
            on = "主任务进行时顺手挑比自己弱的好友 PK。",
            off = "不 PK。",
            action = Backend.SETOPT, default = bd(K.PK_ON),
        ),
        Toggle(
            K.PK_BLACKLIST_ON_LOSS.key, Group.PK, "PK 输了拉黑对方", Glyphs.Target,
            on = "PK 输了仅将对方排除出 PK 名单（黑名单加进、白名单移出），不影响照顾与雇佣。",
            off = "PK 输了也不处理，还能再和他打。",
            action = Backend.SETOPT, default = bd(K.PK_BLACKLIST_ON_LOSS),
            visible = { env -> env.bool(K.PK_ON.key, bd(K.PK_ON)) },
        ),
        NumberSetting(
            K.PK_MAX.key, Group.PK, "每天最多 PK", Glyphs.Target,
            unit = "次", range = 1..1_000_000, default = id(K.PK_MAX), presets = listOf(5, 10, 20, 50),
            summary = { n -> "$n 次" },
            action = Backend.SETOPT, unlimitedValue = -1,
            visible = { env -> env.bool(K.PK_ON.key, bd(K.PK_ON)) },
        ),
        NumberSetting(
            K.PK_MARGIN.key, Group.PK, "PK 战力上限", Glyphs.Target,
            unit = "%", range = 50..10_000, default = id(K.PK_MARGIN), presets = listOf(83, 100, 200, 1000),
            summary = { n -> "对手战力不超过我的 $n%（白名单指定好友不受限）" },
            sheetNote = "默认 83%；点中间数字可直接输入（最高 10000%）。PK 名单设为白名单时，勾选的好友不受此限制。",
            action = Backend.SETOPT,
            visible = { env -> env.bool(K.PK_ON.key, bd(K.PK_ON)) },
        ),
        Action(
            "pk_list", Group.PK, "PK 名单", Glyphs.Users,
            summary = { env ->
                val f = friends(env)
                val rawList = if (f.has("pk_list") || f.has("pk_list_mode")) f.optString("pk_list") else f.optString("friend_list")
                val rawMode = if (f.has("pk_list_mode")) f.optString("pk_list_mode") else f.optString("friend_list_mode")
                val n = csv(rawList).size
                val mode = rawMode.takeIf { it == "wl" || it == "bl" } ?: "bl"
                when {
                    n == 0 -> "不限 · 所有好友都可作为 PK 对手"
                    mode == "wl" -> "白名单 · 只和勾选的 $n 位好友 PK（不受战力上限限制）"
                    else -> "黑名单 · 不和勾选的 $n 位好友 PK。输掉的对手会自动加进来。"
                }
            },
            run = { env -> env.openFriendList("pk") },
        ),
        Toggle(
            K.FRIEND_CARE_ON.key, Group.FRIEND_CARE, "替好友喂食洗澡", Glyphs.Heart,
            on = "好友饿了脏了，用你自己的饼干和香皂帮一把。",
            off = "不主动帮好友喂食洗澡，雇佣后喂食单独设置。",
            action = Backend.SETOPT, default = bd(K.FRIEND_CARE_ON),
        ),
        NumberSetting(
            K.FRIEND_CARE_FLOOR.key, Group.FRIEND_CARE, "好友低于多少才帮", Glyphs.Heart,
            unit = "", range = 0..100, default = id(K.FRIEND_CARE_FLOOR), presets = listOf(30, 50, 60, 80),
            summary = { n -> "体力或清洁低于 $n 才出手" },
            action = Backend.SETOPT,
            visible = { env -> env.bool(K.FRIEND_CARE_ON.key, bd(K.FRIEND_CARE_ON)) },
        ),
        NumberSetting(
            K.FRIEND_CARE_MAX.key, Group.FRIEND_CARE, "每天最多帮几次", Glyphs.Heart,
            unit = "次", range = 1..1_000_000, default = id(K.FRIEND_CARE_MAX), presets = listOf(5, 10, 20, 50),
            summary = { n -> "喂食和洗澡合计 $n 次" },
            action = Backend.SETOPT, unlimitedValue = -1,
            visible = { env -> env.bool(K.FRIEND_CARE_ON.key, bd(K.FRIEND_CARE_ON)) },
        ),
        Toggle(
            K.FEED_PUSH_ON.key, Group.FRIEND_CARE, "喂完告诉对方", Glyphs.Chat,
            on = "替好友喂完，给对方发一条“我喂了你的宠物”，和在 QQ 里亲手喂一样。",
            off = "悄悄喂，对方收不到通知。",
            action = Backend.SETOPT, default = bd(K.FEED_PUSH_ON),
            visible = { env -> env.bool(K.FRIEND_CARE_ON.key, bd(K.FRIEND_CARE_ON)) },
        ),
        Toggle(
            K.FRIEND_ONECLICK_ON.key, Group.FRIEND_CARE, "好友一键照顾", Glyphs.Sparkle,
            on = "对需要照顾的好友用 QQ 的一键照顾，道具不够时服务器会直接扣金币。",
            off = "不用一键照顾。",
            action = Backend.SETOPT, default = bd(K.FRIEND_ONECLICK_ON),
            confirmOn = { env ->
                DialogSpec(
                    title = "一键照顾会花金币",
                    message = "道具不够时，服务器会自动用你的金币补上，花多少由服务器决定。\n\n" +
                        "每天最多 ${env.int(K.FRIEND_ONECLICK_MAX.key, id(K.FRIEND_ONECLICK_MAX))} 次。" +
                        "同时开着「替好友喂食洗澡」时，以那个为准。",
                    confirm = "打开",
                    dismiss = "先不用",
                )
            },
        ),
        NumberSetting(
            K.FRIEND_ONECLICK_MAX.key, Group.FRIEND_CARE, "每天最多一键照顾", Glyphs.Sparkle,
            unit = "次", range = 1..1_000_000, default = id(K.FRIEND_ONECLICK_MAX), presets = listOf(1, 3, 5, 10),
            summary = { n -> "$n 次 · 每次可能花金币" },
            action = Backend.SETOPT, unlimitedValue = -1,
            visible = { env -> env.bool(K.FRIEND_ONECLICK_ON.key, bd(K.FRIEND_ONECLICK_ON)) },
        ),
        Action(
            "care_list", Group.FRIEND_CARE, "照顾名单", Glyphs.Users,
            summary = { env ->
                val f = friends(env)
                val rawList = if (f.has("care_list") || f.has("care_list_mode")) f.optString("care_list") else f.optString("friend_list")
                val rawMode = if (f.has("care_list_mode")) f.optString("care_list_mode") else f.optString("friend_list_mode")
                val n = csv(rawList).size
                val mode = rawMode.takeIf { it == "wl" || it == "bl" } ?: "bl"
                when {
                    n == 0 -> "不限 · 会帮所有需要的好友喂食洗澡"
                    mode == "wl" -> "白名单 · 只帮勾选的 $n 位好友照顾"
                    else -> "黑名单 · 不帮勾选的 $n 位好友照顾"
                }
            },
            run = { env -> env.openFriendList("care") },
        ),
        Action(
            "refresh_roster", Group.FRIENDS, "刷新好友列表", Glyphs.Refresh,
            summary = { env ->
                val n = roster(env).size
                if (n == 0) "还没有好友列表" else "共 $n 位好友"
            },
            run = { env ->
                env.backend.requestRoster()
                env.note("已向 QQ 要最新好友列表")
            },
        ),

        // ── 外观 ──
        Choice(
            UiPrefs.KEY_THEME, Group.LOOK, "主题", Glyphs.Contrast,
            options = listOf(
                Option("system", "跟随系统"),
                Option("light", "浅色"),
                Option("dark", "深色"),
            ),
            default = "system", local = true,
        ),
        AccentPicker(UiPrefs.KEY_ACCENT, Group.LOOK, "主题色", Glyphs.Palette),
        Toggle(
            UiPrefs.KEY_REDUCE_MOTION, Group.LOOK, "减少动效", Glyphs.Motion,
            on = "过渡瞬时完成，团子不再呼吸。",
            off = "保留过渡与微动效。",
            local = true,
            enabledWhen = { env -> !Motion.systemReduced(env.context) },
        ),

        // ── 诊断与反馈 ──
        Action(
            "clone_spaces", Group.SUPPORT, "QQ 分身双开支持", Glyphs.Users,
            summary = { "为系统 QQ 分身安装独立的分身版 Autoqqpet，主/分身双挂互不干扰" },
            run = { env -> env.openCloneSpaces() },
            visible = { !io.github.juwanhwang.autoqqpet.store.UserSpace.isCloneUser() },
        ),
        Action(
            "config_backup", Group.SUPPORT, "配置备份与迁移", Glyphs.Download,
            summary = { "一键导出/导入设置、排班与好友名单（JSON），换机或跨分身直接套用" },
            run = { env -> env.openConfigBackup() },
        ),
        Link(
            "diagnostics", Group.SUPPORT, "运行诊断", Glyphs.Pulse, Route.DIAGNOSTICS,
            summary = { "体检、运行快照、提交反馈" },
        ),

        // ── 关于 ──
        Link("about", Group.ABOUT, "关于 Autoqqpet", Glyphs.Info, Route.ABOUT, summary = { "v${io.github.juwanhwang.autoqqpet.BuildConfig.VERSION_NAME} · 许可协议与隐私" }),
        Link("license", Group.ABOUT, "许可协议", Glyphs.Lock, Route.LICENSE),
    )

    // ── 火花（设置页与火花页共用同一份定义，文案一致）──

    fun sparkDailyToggle(g: Group) = Toggle(
        K.SPARK_ON.key, g, "每天自动踩好友", Glyphs.Flame,
        on = "每天踩所有 QQ 宠物好友各一次，火花名单里排除的人除外（白名单模式只踩名单里的人）。",
        off = "不自动踩好友。",
        action = Backend.SETOPT, default = bd(K.SPARK_ON),
    )

    fun sparkReturnToggle(g: Group) = Toggle(
        K.SPARK_RETURN_ON.key, g, "回踩访客", Glyphs.Flame,
        on = "非好友访客踩了你，就自动回踩一次，每人每天一次，火花名单排除的人不算。好友已在每日自动踩里。",
        off = "不回踩非好友访客。",
        action = Backend.SETOPT, default = bd(K.SPARK_RETURN_ON),
        onText = { env ->
            if (env.bool(K.SPARK_ON.key, bd(K.SPARK_ON))) "非好友访客踩了你，就自动回踩一次，每人每天一次，火花名单排除的人不算。好友已在每日自动踩里。"
            else "谁踩了你就回踩一次，好友和非好友访客都算，每人每天一次，火花名单排除的人不算。"
        },
        confirmOn = { env ->
            DialogSpec(
                title = "打开回踩访客？",
                message = (if (env.bool(K.SPARK_ON.key, bd(K.SPARK_ON))) "非好友访客踩了你，就自动回踩一次，每人每天一次，火花名单排除的人不算。好友已在每日自动踩里。"
                else "谁踩了你就回踩一次，好友和非好友访客都算，每人每天一次，火花名单排除的人不算。") +
                    "\n\n访客不一定认识，不想踩的人在火花页把他排除即可（黑名单模式加进名单，白名单模式移出名单）。",
                confirm = "打开",
                dismiss = "先不用",
            )
        },
    )

    fun sparkTonightToggle(g: Group) = Toggle(
        K.SPARK_TONIGHT_ON.key, g, "今晚熄灭提醒", Glyphs.Bell,
        on = "到提醒时间还有在燃的好友今天没互踩完，就提醒一次：过了 24 点火花会熄灭、进入待重燃。互踩完自动撤。",
        off = "不提醒。",
        action = Backend.SETOPT, default = bd(K.SPARK_TONIGHT_ON), experimental = true,
    )

    fun patToggle(g: Group) = Toggle(
        K.PAT_ON.key, g, "自动摸好友", Glyphs.Smile,
        on = "每天把好友的宠物各摸一次，好友心情 +2；火花名单排除的人不摸（白名单模式只摸名单里的人）。",
        off = "不自动摸。",
        action = Backend.SETOPT, default = bd(K.PAT_ON),
    )

    fun patSparkOnlyToggle(g: Group) = Toggle(
        K.PAT_SPARK_ONLY.key, g, "只摸有火花的好友", Glyphs.Flame,
        on = "只摸火花列表里的好友，普通好友不摸。",
        off = "所有好友都摸。",
        action = Backend.SETOPT, default = bd(K.PAT_SPARK_ONLY),
        visible = { env -> env.bool(K.PAT_ON.key, bd(K.PAT_ON)) },
    )

    fun sparkTonightTime(g: Group) = Select(
        "spark_tonight_at", g, "提醒时间", Glyphs.Clock,
        options = { (34..47).map { half -> val m = half * 30; Option(m.toString(), io.github.juwanhwang.autoqqpet.pet.SparkTonight.hhmm(m)) } },
        current = { env -> env.int(K.SPARK_TONIGHT_AT.key, id(K.SPARK_TONIGHT_AT)).toString() },
        onPick = { env, v -> env.backend.setInt(K.SPARK_TONIGHT_AT.key, v.toIntOrNull() ?: id(K.SPARK_TONIGHT_AT), Backend.SETOPT, null); env.note("提醒时间已更新") },
        summary = { env -> "每天 " + io.github.juwanhwang.autoqqpet.pet.SparkTonight.hhmm(env.int(K.SPARK_TONIGHT_AT.key, id(K.SPARK_TONIGHT_AT))) + "，本机时间" },
        sheetNote = { "按手机本地时间。" },
        visible = { env -> env.bool(K.SPARK_TONIGHT_ON.key, bd(K.SPARK_TONIGHT_ON)) },
    )

    /** 火花页里的全部设置（设置页只放入口，避免两处各有一份）。 */
    val sparkPage: List<Setting> by lazy {
        listOf(
            sparkDailyToggle(Group.SPARK),
            sparkReturnToggle(Group.SPARK),
            patToggle(Group.SPARK),
            patSparkOnlyToggle(Group.SPARK),
            NumberSetting(
                K.SPARK_PER_ROUND.key, Group.SPARK, "每轮最多踩几人", Glyphs.Flame,
                unit = "人", range = 1..30, default = id(K.SPARK_PER_ROUND), presets = listOf(3, 6, 10, 20),
                summary = { n -> "每 5 分钟一轮、每轮最多 $n 人；领福袋也按这个节奏" },
                action = Backend.SETOPT,
            ),
            NumberSetting(
                K.SPARK_MAX.key, Group.SPARK, "每天最多踩", Glyphs.Flame,
                unit = "次", range = 1..1_000_000, default = id(K.SPARK_MAX), presets = listOf(50, 100, 300, 1000),
                summary = { n -> "踩好友和回踩访客合计 $n 次" },
                action = Backend.SETOPT, unlimitedValue = -1,
                visible = { env -> env.bool(K.SPARK_ON.key, bd(K.SPARK_ON)) || env.bool(K.SPARK_RETURN_ON.key, bd(K.SPARK_RETURN_ON)) },
            ),
            sparkTonightToggle(Group.SPARK),
            sparkTonightTime(Group.SPARK),
            Toggle(
                K.SPARK_REMIND_ON.key, Group.SPARK, "火花快清零提醒", Glyphs.Bell,
                on = "火花在“待重燃”里断了 5 天时提醒，连续 7 天不互踩就清零。与“今晚熄灭”分开提醒。",
                off = "不提醒。",
                action = Backend.SETOPT, default = bd(K.SPARK_REMIND_ON), experimental = true,
            ),
        )
    }

    /** 历史广告二级页里的设置（设置页只放入口）。 */
    val adSweepPage: List<Setting> by lazy {
        listOf(
            NumberSetting(
                K.AD_SWEEP_MAX.key, Group.FREEBIES, "每次扫描记录条数", Glyphs.Coin,
                unit = "条", range = 10..2000, default = id(K.AD_SWEEP_MAX), presets = listOf(500, 1000, 2000),
                summary = { n -> "每次最多扫描 $n 条出门记录，按所选范围补领已完成打工或新版学习广告" },
                action = Backend.SETOPT, unlimitedValue = 0,
            ),
        )
    }

    private fun exactAlarmText(env: SettingsEnv): String {
        val snap = io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot.parse(
            env.backend.prefs.getString(io.github.juwanhwang.autoqqpet.ModulePrefs.KEY_STATUS_SNAPSHOT, null))
        val h = snap?.health
        val kind = when (h?.alarmKind) { "alarmClock" -> "闹钟级"; "exactIdle" -> "精确"; "idle" -> "不精确 · 可能被省电推迟"; else -> null }
        return when (h?.exactAlarmOk) {
            true -> "已允许" + (kind?.let { " · 当前唤醒：$it" } ?: "")
            false -> "未允许 · 唤醒会被省电推迟，点此去开"
            null -> "等 QQ 报告状态，托管跑起来后显示"
        }
    }

    // ── 打工目录 ──


    fun careerOptions(env: SettingsEnv): List<Option> = careerOptions(env.backend.prefs)
    fun careerSummary(env: SettingsEnv): String = careerSummary(env.backend.prefs)
    fun careerNote(env: SettingsEnv): String? = careerNote(env.backend.prefs)

    private fun tiers(p: android.content.SharedPreferences) = JobCatalog.decode(p.getString(JobCatalog.KEY_CATALOG, "").orEmpty())

    /** “去哪打工”的选项（主页内联选择器与旧设置页共用）。 */
    fun careerOptions(p: android.content.SharedPreferences): List<Option> {
        val pinned = p.getLong(JobCatalog.KEY_CAREER, 0L)
        val listed = JobCatalog.careers(tiers(p))
        val out = mutableListOf(Option("0", "自动", "哪里划算去哪里"))
        listed.forEach { (type, name) -> out += Option(type.toString(), name) }
        if (pinned > 0L && listed.none { it.first == pinned }) {
            out += Option(pinned.toString(), "当前选择 · 目录里暂未读到")
        }
        return out
    }

    fun careerSummary(p: android.content.SharedPreferences): String {
        val pinned = p.getLong(JobCatalog.KEY_CAREER, 0L)
        if (pinned <= 0L) return "自动 · 哪里划算去哪里"
        return JobCatalog.careers(tiers(p)).firstOrNull { it.first == pinned }?.second ?: "type=$pinned"
    }

    fun careerNote(p: android.content.SharedPreferences): String? {
        val t = tiers(p)
        if (t.isEmpty()) return "还没有目录：托管跑起来后会自动读到。"
        val pinned = p.getLong(JobCatalog.KEY_CAREER, 0L)
        if (t.any { it.isV2701 }) {
            val scoped = t.filter { it.canDo && (pinned <= 0L || it.careerType == pinned) && it.minutes > 0 }
            val topGold = scoped.maxByOrNull { it.goldBase * 60.0 / it.minutes }
            val topPts = scoped.maxByOrNull { it.pointsPerHour }
            val parts = buildList {
                topGold?.takeIf { it.goldBase > 0 }?.let {
                    add("金币最高 ${it.careerName}（约 ${"%.0f".format(it.goldBase * 60.0 / it.minutes)} 金/时）")
                }
                topPts?.takeIf { it.points > 0 }?.let {
                    add("工分最高 ${it.pphText} 点/时")
                }
            }
            return if (parts.isEmpty()) {
                "新版动态委托：开工前自动按当前策略在 4 张委托中择优。"
            } else {
                "新版动态委托（开工前自动择优）：${parts.joinToString(" · ")}。"
            }
        }
        val best = JobCatalog.best(t, if (pinned > 0) pinned else 0L) ?: return null
        val tie = if (best.unique) "" else "，多个档位并列"
        return "时长档位每轮自动取最划算的一档。当前最高约 ${best.perHour} 点/小时$tie。"
    }

    /** 只显示信息：后台自动维护（每天 5:00 后与职业/阶段变化时重读），不再显示“已过期”。 */
    private fun catalogStamp(env: SettingsEnv): String {
        val at = env.backend.prefs.getLong(JobCatalog.KEY_CATALOG_AT, 0L)
        if (at <= 0L) return "自动维护 · 托管跑起来后自动读到"
        val n = JobCatalog.careers(tiers(env.backend.prefs)).size
        return "自动维护 · $n 个职业 · 上次更新 ${Copy.clock(at)}"
    }

    // ── 好友名单（主存副本） ──

    fun friends(env: SettingsEnv): JSONObject = runCatching {
        JSONObject(Store.prefs(env.context).getString(Store.EXTRACT_FRIENDS, "{}") ?: "{}")
    }.getOrDefault(JSONObject())

    /** 当前登录账号 UIN（界面侧用于联动目标自指提示）。 */
    fun currentSelfUin(env: SettingsEnv): String {
        val f = friends(env)
        val fromFriends = f.optString(io.github.juwanhwang.autoqqpet.pet.FriendPolicy.KEY_SPARK_SELF_UIN).trim()
            .ifEmpty { f.optString("self_uin").trim() }
        return io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(fromFriends)
            .ifEmpty {
                io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(
                    env.string("profile_like_last_uin", ""),
                )
            }
    }

    fun csv(s: String, sep: String = ","): List<String> = s.split(sep).map { it.trim() }.filter { it.isNotEmpty() }

    /** 搜索语料：标题、分组名、登记表里那条的标题与说明、二层菜单的内容（选项、预设、确认弹窗文案）。 */
    fun searchCorpus(s: Setting, env: SettingsEnv): List<String> {
        val out = mutableListOf(s.title, s.group.title)
        val key = when (s) {
            is Toggle -> s.key
            is Choice -> s.key
            is NumberSetting -> s.key
            else -> s.id
        }
        SettingKeys.def(key)?.let { out += it.title; out += it.desc }
        fun safe(f: () -> String?) {
            runCatching { f() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { out += it }
        }
        when (s) {
            is Toggle -> {
                out += s.on; out += s.off
                s.onText?.let { t -> safe { t(env) } }
                s.confirmOn?.let { cf -> safe { cf(env).title }; safe { cf(env).message } }
            }
            is Choice -> {
                s.options.forEach { o -> out += o.label; o.detail?.let { out += it } }
                s.emptyDetail?.let { out += it }
            }
            is NumberSetting -> {
                out += s.unit
                s.presets.forEach { p -> out += p.toString(); out += s.summary(p) }
                out += s.summary(s.default)
            }
            is Select -> {
                safe { s.summary(env) }; safe { s.sheetNote(env) }
                runCatching { s.options(env) }.getOrDefault(emptyList()).forEach { o -> out += o.label; o.detail?.let { out += it } }
            }
            is Action -> safe { s.summary(env) }
            is Link -> {
                safe { s.summary(env) }
                if (s.id == "special_features") out += "自动抢红包"
            }
            is AccentPicker -> out += "主题色"
        }
        return out
    }

    /** 设置搜索：语料里任意一处包含关键词（不分大小写）即算命中；纯字母关键词还按拼音首字母搜（hh → 火花）。 */
    fun matches(s: Setting, env: SettingsEnv, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        val corpus = searchCorpus(s, env)
        if (corpus.any { it.lowercase().contains(q) }) return true
        if (q.all { it in 'a'..'z' || it in '0'..'9' }) {
            return corpus.any { PinyinInitials.initialsOf(it).contains(q) }
        }
        return false
    }

    /** 好友列表项（用于互动名单 / 雇佣名单展示与搜索）：保留 QQ 昵称与宠物名。 */
    data class RosterFriend(val uin: String, val nick: String, val petName: String = "") {
        val displayName: String get() = nick.trim().takeIf { it.isNotEmpty() && it != uin }
            ?: petName.trim().takeIf { it.isNotEmpty() && it != uin }
            ?: uin
        val displayPetName: String get() = petName.trim().takeIf { it.isNotEmpty() && it != uin }.orEmpty()
        fun matchesQuery(q: String): Boolean =
            q.isBlank() || nick.contains(q, true) || petName.contains(q, true) || uin.contains(q)
    }

    /** 名册：`uin⋄昵称[⋄宠物名]` 以 ~ 分隔；同时并入当前账号火花列表里的宠物名与好友。 */
    fun rosterFriends(env: SettingsEnv): List<RosterFriend> =
        rosterFriends(env.context, fallbackSelfUin = env.string("profile_like_last_uin", ""))

    fun rosterFriends(context: Context, fallbackSelfUin: String = ""): List<RosterFriend> {
        val raw = Store.prefs(context).getString(Store.EXTRACT_FRIENDS, "{}") ?: "{}"
        return parseRosterFriends(raw, fallbackSelfUin)
    }

    internal fun parseRosterFriends(friendsJsonRaw: String?, fallbackSelfUin: String = ""): List<RosterFriend> {
        val json = runCatching { JSONObject(friendsJsonRaw ?: "{}") }.getOrDefault(JSONObject())
        val selfUin = json.optString(io.github.juwanhwang.autoqqpet.pet.FriendPolicy.KEY_SPARK_SELF_UIN).trim()
            .ifEmpty { json.optString("self_uin").trim() }
            .ifEmpty { fallbackSelfUin.trim() }
        val rosterRaw = when {
            selfUin.isNotEmpty() && json.has("roster_$selfUin") -> json.optString("roster_$selfUin")
            else -> json.optString("roster")
        }
        val sparksPrefix = "${io.github.juwanhwang.autoqqpet.pet.FriendPolicy.KEY_SPARKS}_"
        val sparksRaw = when {
            selfUin.isNotEmpty() && json.has("$sparksPrefix$selfUin") -> json.optString("$sparksPrefix$selfUin")
            else -> json.optString(io.github.juwanhwang.autoqqpet.pet.FriendPolicy.KEY_SPARKS)
        }
        val sparksByUin = io.github.juwanhwang.autoqqpet.pet.FriendPolicy.decodeSparks(sparksRaw).associateBy { it.uin }
        val map = LinkedHashMap<String, RosterFriend>()
        csv(rosterRaw, "~").forEach { entry ->
            val kv = entry.split("⋄")
            val uin = kv.getOrNull(0)?.trim().orEmpty()
            if (kv.size >= 2 && uin.isNotEmpty() && uin !in map) {
                val nick = kv[1].trim()
                val rosterPet = kv.getOrNull(2)?.trim().orEmpty()
                val sparkPet = sparksByUin[uin]?.nick?.trim().orEmpty()
                map[uin] = RosterFriend(
                    uin = uin,
                    nick = nick,
                    petName = rosterPet.ifEmpty { sparkPet },
                )
            }
        }
        sparksByUin.values.forEach { s ->
            if (s.uin.isNotEmpty() && s.uin !in map) {
                val pet = s.nick.trim()
                map[s.uin] = RosterFriend(uin = s.uin, nick = pet.ifEmpty { s.uin }, petName = pet)
            }
        }
        return map.values.toList()
    }

    /** 名册：`uin⋄昵称` 以 ~ 分隔。 */
    fun roster(env: SettingsEnv): List<Pair<String, String>> = rosterFriends(env).map { it.uin to it.displayName }

    fun roster(context: Context): List<Pair<String, String>> = rosterFriends(context).map { it.uin to it.displayName }

    /** 火花页入口的摘要：火花名单人数 + 最近一次读到的火花人数。 */
    fun sparkSummary(env: SettingsEnv): String {
        val fallbackUin = env.string("profile_like_last_uin", "")
        val m = io.github.juwanhwang.autoqqpet.ui.data.SparkModel.parse(
            Store.prefs(env.context).getString(Store.EXTRACT_FRIENDS, "{}"),
            fallbackSelfUin = fallbackUin,
        )
        val on = listOfNotNull(
            if (env.bool(K.SPARK_ON.key, bd(K.SPARK_ON))) "每天自动踩" else null,
            if (env.bool(K.SPARK_RETURN_ON.key, bd(K.SPARK_RETURN_ON))) "回踩" else null,
            if (env.bool(K.SPARK_TONIGHT_ON.key, bd(K.SPARK_TONIGHT_ON))) "熄灭提醒" else null,
        ).joinToString("、").ifEmpty { "全部关闭" }
        if (m.rows.isEmpty()) return "$on · 还没有好友与火花数据"
        return "$on · 在燃 ${m.lit} · 待重燃 ${m.rekindle} · 今日已踩 ${m.pokedToday}/${m.target}" + if (m.blacklist.isNotEmpty()) " · 火花名单 ${m.blacklist.size}（${if (m.listMode == "wl") "白" else "黑"}）" else ""
    }

    private fun listSummary(env: SettingsEnv, key: String, empty: String): String {
        val n = csv(friends(env).optString(key)).size
        return if (n == 0) empty else "$n 人"
    }
}

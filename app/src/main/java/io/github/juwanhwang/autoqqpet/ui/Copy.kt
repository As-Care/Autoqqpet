package io.github.juwanhwang.autoqqpet.ui

import io.github.juwanhwang.autoqqpet.ui.data.TaskKind

/**
 * 统一术语与可复用文案（术语表见 docs/design/DESIGN.md「文案」）。
 * 一个概念只有一个叫法：托管 / 暂停托管、学习、打工、冒险、照顾、排班、心跳。
 */
object Copy {

    data class Mode(val key: String, val label: String, val detail: String)

    const val rankWeekHint = "周日新开启冲榜（包括上午），默认准备下周。已开启的本周冲榜会持续到周日 22:00 定榜。"
    const val rankLocationHint = "周一 12:00 至周日 22:00，请保持 QQ 宠物的地理位置设置开启。期间关闭将无法参与本期排名。"

    /** 干活方式：key 是写进 adv_mode 的值（不能改），label/detail 只是呈现。 */
    val modes = listOf(
        Mode("preset", "最优排班", "内置 5 套低风控排班：前 8 小时吃满收益，疲劳后转 45 分钟打工（不跨 0 点）。"),
        Mode("auto", "最优调度", "按下面选的目标算出今天的最优安排，每做完一趟重新算。"),
        Mode("career", "开职业", "自动冲刺三隐藏与万象宗师，达成后按设定切回日常模式。"),
        Mode("rank", "冲榜", rankWeekHint),
        Mode("mix", "学习优先", "旧逻辑，疲惫后转冒险。"),
        Mode("work", "打工优先", "旧逻辑，疲惫后转冒险。"),
        Mode("only", "只冒险", "不学习、不打工，只刷冒险；刷哪个在下面选。"),
        Mode("custom", "排班", "按你排好的顺序做，做完一步进下一步。"),
        Mode("card", "纪念册", "专刷成长纪念册：支持在「打工职业」「学习学园」「全部」之间切换，满 8 小时疲劳后继续专心收集。"),
    )

    /** 最优调度的目标：key 写进 auto_goal。 */
    val autoGoals = listOf(
        Mode("gold", "金币优先", "今天以攒金币为主，冒险金币也算在内。"),
        Mode("points", "工分优先", "今天以攒工分为主，但最终金币不能比早上少；按当时折扣算净亏钱的工不排。"),
        Mode("attr", "属性优先", "今天以练属性为主，但最终金币不能比早上少。"),
    )

    fun autoGoalLabel(key: String): String = autoGoals.firstOrNull { it.key == key }?.label ?: "属性优先"

    /** 开职业冲刺目标：key 写进 career_target。 */
    val careerTargets = listOf(
        Mode("hidden", "三隐藏", "依次冲刺武术家（力量）、梦境旅人（智力）、大明星（魅力）一层。"),
        Mode("master", "万象宗师", "三属性各练到 2500，再按小乞丐的升星进度补工分。二星目标隐藏时按 4400 估算。"),
        Mode("all_in_one", "一条龙", "先开齐三隐藏职业，再自动无缝续冲万象宗师。"),
    )

    fun careerTargetLabel(key: String): String = careerTargets.firstOrNull { it.key == key }?.label ?: "一条龙"

    /** 开职业完成后动作：key 写进 career_after_done。 */
    val careerAfterDoneOptions = listOf(
        Mode("prev", "切回原模式", "回到切入「开职业」前正在使用的干活模式。"),
        Mode("preset", "最优排班", "目标达成后切到最优排班继续日常托管。"),
        Mode("auto", "最优调度", "目标达成后切到最优调度继续日常托管。"),
        Mode("only", "只冒险", "目标达成后切到只冒险。"),
        Mode("custom", "排班", "目标达成后切到自定义排班。"),
        Mode("notify", "仅提醒", "发通知提醒并保持待机，不自动切换模式。"),
    )

    fun careerAfterDoneLabel(key: String, prevMode: String? = null): String = when (key) {
        "prev" -> {
            val prev = prevMode?.takeIf { it.isNotBlank() && it != "career" }
            if (prev != null) "切回原模式（${modeLabel(prev)}）" else "切回原模式"
        }
        else -> careerAfterDoneOptions.firstOrNull { it.key == key }?.label ?: "切回原模式"
    }

    /** 职业树自动解锁范围：key 写进 job_auto_unlock_scope。 */
    val careerUnlockScopes = listOf(
        Mode("target", "仅冲刺目标", "仅在「开职业」模式中自动解锁三隐藏与万象宗师（默认）。"),
        Mode("all", "全部1~4层", "所有模式下均自动解锁满足条件的 1~4 层职业与万象宗师。"),
    )

    fun careerUnlockScopeLabel(key: String): String = careerUnlockScopes.firstOrNull { it.key == key }?.label ?: "仅冲刺目标"

    /** 一键冲榜赛道：key 写进 rank_track。 */
    val rankTracks = listOf(
        Mode("work", "工分榜", "开榜前安排跨零点长工，周一 00:00 起优先做 45 分钟的工作。周日尾盘按剩余时间补短工，预留 2 分钟结算。"),
        Mode("study", "学分榜", "开榜前安排跨零点长课，周一 00:00 起优先上 45 分钟的课。周日尾盘有合适的短课就补上，预留 2 分钟结算。"),
    )

    fun rankTrackLabel(key: String): String = rankTracks.firstOrNull { it.key == key }?.label ?: "工分榜"

    /** 一键冲榜定榜后动作：key 写进 rank_after_done。 */
    val rankAfterDoneOptions = listOf(
        Mode("prev", "切回原模式", "周日 22:00 定榜，22:01 自动切回冲榜前的日常模式。"),
        Mode("preset", "最优排班", "定榜后切到最优排班继续日常托管。"),
        Mode("auto", "最优调度", "定榜后切到最优调度继续日常托管。"),
        Mode("only", "只冒险", "定榜后切到只冒险。"),
        Mode("custom", "排班", "定榜后切到自定义排班。"),
        Mode("notify", "仅提醒", "发通知提醒并待机，不自动切换模式。"),
    )

    fun rankAfterDoneLabel(key: String, prevMode: String? = null): String = when (key) {
        "prev" -> {
            val prev = prevMode?.takeIf { it.isNotBlank() && it != "rank" && it != "career" }
            if (prev != null) "切回原模式（${modeLabel(prev)}）" else "切回原模式"
        }
        else -> rankAfterDoneOptions.firstOrNull { it.key == key }?.label ?: "切回原模式"
    }

    /** 纪念册收集类型：key 写进 card_track。 */
    val cardTracks = listOf(
        Mode("work", "打工职业", "收集各职业打工委托掉落的职业纪念卡，支持指定职业或自动巡检。"),
        Mode("study", "学习学园", "收集各学园课程的纪念、珍藏、鎏金三档纪念卡（每课 0/3），支持指定学园与年级，并可选冲毕业证书。"),
        Mode("both", "全部", "先清学习成长纪念册（每课三档 0/3 与毕业证），集齐或金币触底时自动转刷职业纪念卡，双轨全齐才算集齐。"),
    )

    fun cardTrackLabel(key: String): String = cardTracks.firstOrNull { it.key == key }?.label ?: "打工职业"

    /** 职业纪念卡多张未集齐委托选单策略：key 写进 card_strategy。 */
    val cardStrategies = listOf(
        Mode("shortest", "最短耗时", "优先挑 10 分钟等最短耗时的未集齐委托，最快速度抽纪念卡（同耗时优先缺卡更多）。"),
        Mode("most_missing", "缺卡最多", "优先挑 0/3、1/3 缺卡最多的未集齐委托（同缺卡数优先耗时更短）。"),
        Mode("net_gold", "兼顾收益", "在未集齐的委托里优先挑净时薪金币更高的一趟，兼顾赚钱与集卡。"),
    )

    fun cardStrategyLabel(key: String): String = cardStrategies.firstOrNull { it.key == key }?.label ?: "最短耗时"

    /** 纪念册集齐后动作：key 写进 card_after_done。 */
    val cardAfterDoneOptions = listOf(
        Mode("prev", "切回原模式", "所选纪念册全部集齐后，自动切回进入「纪念册」前的干活模式。"),
        Mode("preset", "最优排班", "集齐后切到最优排班继续日常托管。"),
        Mode("auto", "最优调度", "集齐后切到最优调度继续日常托管。"),
        Mode("only", "只冒险", "集齐后切到只冒险。"),
        Mode("custom", "排班", "集齐后切到自定义排班。"),
        Mode("notify", "仅提醒", "发通知提醒并保持待机，不自动切换模式。"),
    )

    fun cardAfterDoneLabel(key: String, prevMode: String? = null): String = when (key) {
        "prev" -> {
            val prev = prevMode?.takeIf { it.isNotBlank() && it != "card" }
            if (prev != null) "切回原模式（${modeLabel(prev)}）" else "切回原模式"
        }
        else -> cardAfterDoneOptions.firstOrNull { it.key == key }?.label ?: "切回原模式"
    }

    /** 主页「怎么干活」摆七挡（上排 3 个 + 下排 4 个）：最优排班、最优调度、开职业 / 冲榜、只冒险、排班、纪念册；学习优先/打工优先收在设置里。 */
    val homeModes = listOf("preset", "auto", "career", "rank", "only", "custom", "card").mapNotNull { k -> modes.firstOrNull { it.key == k } }

    fun modeLabel(key: String): String = modes.firstOrNull { it.key == key }?.label ?: modes.first().label

    val attrs = listOf("力量", "智力", "魅力", "均衡")

    fun kindLabel(k: TaskKind): String = when (k) {
        TaskKind.STUDY -> "学习"
        TaskKind.WORK -> "打工"
        TaskKind.ADVENTURE -> "冒险"
        TaskKind.CARE -> "照顾"
        TaskKind.REST -> "休息"
    }

    fun kindDoing(k: TaskKind): String = when (k) {
        TaskKind.STUDY -> "正在上课"
        TaskKind.WORK -> "正在打工"
        TaskKind.ADVENTURE -> "正在冒险"
        TaskKind.CARE -> "正在照顾"
        TaskKind.REST -> "在休息"
    }

    /** 2 小时 5 分 / 12 分 / 不到 1 分 */
    /** 分钟数 → 文案。**0 就是“0 分”**，绝不说“不到 1 分”（那只用于 0 < 秒 < 60，见 [durationSec]）。 */
    fun duration(minutes: Int): String = when {
        minutes <= 0 -> "0 分"
        minutes < 60 -> "$minutes 分"
        minutes % 60 == 0 -> "${minutes / 60} 小时"
        else -> "${minutes / 60} 小时 ${minutes % 60} 分"
    }

    /** 秒数 → 文案：0 → “0 分”；0 < 秒 < 60 → “不到 1 分钟”；其余按分钟。 */
    fun durationSec(sec: Int): String = when {
        sec <= 0 -> "0 分"
        sec < 60 -> "不到 1 分钟"
        else -> duration(sec / 60)
    }

    /** 单条任务时长：不足 1 分钟就写秒（短冒险 45 秒），整分写分钟。 */
    fun durationSecExact(sec: Int): String = when {
        sec <= 0 -> "0 分"
        sec < 60 -> "$sec 秒"
        sec % 60 != 0 && sec < 600 -> "${sec / 60} 分 ${sec % 60} 秒"
        else -> duration((sec + 30) / 60)
    }

    /** 倒计时 mm:ss 或 h:mm:ss。 */
    fun countdown(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /** 给读屏用的倒计时。 */
    fun countdownSpoken(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        return when {
            h > 0 -> "还剩 $h 小时 $m 分钟"
            m > 0 -> "还剩 $m 分钟"
            else -> "不到 1 分钟"
        }
    }

    /** “刚刚 / 3 分钟前 / 2 小时前”。 */
    fun ago(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 10 -> "刚刚"
            s < 60 -> "$s 秒前"
            s < 3600 -> "${s / 60} 分钟前"
            s < 86_400 -> "${s / 3600} 小时前"
            else -> "${s / 86_400} 天前"
        }
    }

    fun clock(at: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(at))

    const val NOT_TENCENT = "与腾讯无关"
}

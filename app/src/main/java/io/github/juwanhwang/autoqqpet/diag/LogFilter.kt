package io.github.juwanhwang.autoqqpet.diag

/**
 * 诊断快照 / 日志按类别与关键词过滤（纯函数，便于单测）。
 * 不改动导出的原始 TXT，只在界面查看与复制筛选结果时按需过滤。
 */
object LogFilter {

    enum class Category(val key: String, val label: String) {
        ALL("all", "全部"),
        WARN_ERR("warn_err", "警告与错误"),
        SCHEDULE("schedule", "调度与任务"),
        HIRE("hire", "雇佣与召回"),
        SOCIAL("social", "社交与白捡"),
    }

    data class Result(
        val text: String,
        val matchedLines: Int,
        val totalLines: Int,
        val filtered: Boolean,
    )

    private val WARN_ERR_KEYS = listOf(
        "⚠️", "❌", "🛑", "📵", "失败", "异常", "报错", "阻断", "超时", "拒绝", "未生效", "未确认", "ERROR", "WARN", "Exception",
    )
    private val SCHEDULE_KEYS = listOf(
        "学习", "打工", "冒险", "排班", "开职业", "冲榜", "▶", "状态 ", "决策", "疲劳", "结算", "解锁", "定时切回", "⏰", "🏆", "🎓", "📚", "💼",
    )
    private val HIRE_KEYS = listOf(
        "被雇", "雇佣", "召回", "外部打工", "📬", "🔄", "recall", "hired",
    )
    private val SOCIAL_KEYS = listOf(
        "福袋", "分享", "踩踩", "火花", "名片赞", "PK", "⚔️", "🧧", "🔥", "签到", "邮件", "信箱", "广告", "照顾", "喂食", "洗澡", "摸好友",
    )

    fun matchesCategory(line: String, category: Category): Boolean = when (category) {
        Category.ALL -> true
        Category.WARN_ERR -> WARN_ERR_KEYS.any { line.contains(it, ignoreCase = true) }
        Category.SCHEDULE -> SCHEDULE_KEYS.any { line.contains(it, ignoreCase = true) }
        Category.HIRE -> HIRE_KEYS.any { line.contains(it, ignoreCase = true) }
        Category.SOCIAL -> SOCIAL_KEYS.any { line.contains(it, ignoreCase = true) }
    }

    fun filter(raw: String, category: Category, query: String): Result {
        if (raw.isEmpty()) return Result("", 0, 0, false)
        val lines = raw.lines()
        val cleanQuery = query.trim()
        val isFiltered = category != Category.ALL || cleanQuery.isNotEmpty()
        if (!isFiltered) {
            return Result(raw, lines.size, lines.size, filtered = false)
        }
        val matched = lines.filter { line ->
            matchesCategory(line, category) &&
                (cleanQuery.isEmpty() || line.contains(cleanQuery, ignoreCase = true))
        }
        return Result(
            text = matched.joinToString("\n"),
            matchedLines = matched.size,
            totalLines = lines.size,
            filtered = true,
        )
    }
}

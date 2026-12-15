package io.github.juwanhwang.autoqqpet.pet

/** 每次确认雇佣成功才执行一次。只用已有饼干，与普通代照顾的开关、次数、洗澡和通知无关。 */
data class HireFeedPlan(
    val mode: String = "off",
    val count: Int = 1,
    val target: Int = 80,
) {
    // 一块通常补 10 点。即使读数异常地小幅上涨，单次雇佣也不会无限消耗。
    private val limit = when {
        mode == "fixed" && count in 1..10 -> count
        mode == "target" && target in 1..100 -> 10
        else -> 0
    }
    val enabled get() = limit > 0
    private val goal = if (mode == "target") target else 100

    fun summary() = when {
        !enabled -> "关"
        mode == "fixed" -> "每次${count}块"
        else -> "喂到$target%"
    }

    data class Result(val confirmed: Int, val reason: String)

    /** 好友喂食的回包可能为空。每块都以回读饱食度上涨为准，无法确认就停，避免重复消耗。 */
    internal fun run(
        hunger: () -> Double?,
        stock: () -> Long?,
        feedOne: () -> PetResult<*>,
    ): Result {
        if (!enabled) return Result(0, "已关闭")
        fun read() = hunger()?.takeIf { it in 0.0..100.0 }
        var current = read() ?: return Result(0, "读不到好友饱食度")
        if (current >= goal) return Result(0, "饱食度已达 $goal%")
        val available = stock() ?: return Result(0, "读不到饼干库存")
        val start = current
        var confirmed = 0
        fun finish(why: String) = Result(confirmed, "饱食度 ${start.toInt()}% → ${current.toInt()}%，$why")
        while (confirmed < limit && current < goal) {
            if (confirmed >= available) return finish("饼干已用完")
            val sent = feedOne()
            if (sent !is PetResult.Ok && sent !is PetResult.Unverified) return finish(sent.describe())
            val after = read() ?: return finish("喂后读数缺失，停止喂食")
            if (after <= current) return finish("未确认饱食度上涨，停止喂食")
            current = after
            confirmed++
        }
        return finish(when {
            current >= goal -> "已达 $goal%"
            mode == "fixed" -> "已喂完指定数量"
            else -> "单次已喂 10 块，停止喂食"
        })
    }
}

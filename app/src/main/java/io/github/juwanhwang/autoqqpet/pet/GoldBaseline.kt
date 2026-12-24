package io.github.juwanhwang.autoqqpet.pet

/**
 * 今日金币三本独立账与非模块支出校正（纯逻辑，可测）：
 * 1) 真实起步 `rawStart`（`gold.raw_start`）：当天首次观测余额，全天只写一次、永不篡改；
 * 2) 场外/活动支出 `externalOut`（`gold.ext_out`）：所有无法用模块自家支出解释的跌幅无上限累加，绝不做 0 截断；
 * 3) 求解器底线 `solverBaseline`（`gold.start`）：`max(0, rawStart - externalOut)`，供求解器判断今日是否亏损，
 *    避免把用户在官方界面手动花钱或抽大额活动（如 16,666 圣诞活动）误判为亏损而去狂刷冒险回血。
 *
 * 口径：每次观测余额时，先用「自上次观测以来模块自己的支出累计」解释跌幅，
 * 解释不了的差额视为非模块场外支出 [Result.unexplained]；余额上涨不处理：
 * 不抬基线，也不扣减累计场外支出。
 */
internal object GoldBaseline {

    /** 校正结果：[newStart] 校正后的求解器底线；[unexplained] 本次判定的非模块场外支出额（0 = 没有）。 */
    data class Result(val newStart: Int, val unexplained: Int)

    /**
     * 由求解器底线 [start]、上次观测余额 [last]、模块自家支出累计 [selfSpend] 与
     * 本次观测余额 [observed] 算校正结果。
     */
    fun adjusted(start: Int, last: Int, selfSpend: Int, observed: Int): Result {
        val drop = last - observed
        if (drop <= 0) return Result(start, 0)
        val unexplained = drop - minOf(selfSpend.coerceAtLeast(0), drop)
        if (unexplained <= 0) return Result(start, 0)
        return Result((start - unexplained).coerceAtLeast(0), unexplained)
    }

    /** 求解器底线 = max(0, 真实起步 - 累计场外支出)。 */
    fun solverBaseline(rawStart: Int, externalOut: Int): Int =
        (rawStart - externalOut.coerceAtLeast(0)).coerceAtLeast(0)

    /** 真实净赚/净变化 = (当前余额 - 真实起步) + 累计场外支出；缺少有效起止余额时返回 0。 */
    fun netDelta(rawStart: Int, observed: Int, externalOut: Int): Int =
        if (rawStart >= 0 && observed >= 0) (observed - rawStart) + externalOut.coerceAtLeast(0) else 0
}

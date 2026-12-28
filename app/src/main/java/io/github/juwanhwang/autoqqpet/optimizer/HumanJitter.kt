package io.github.juwanhwang.autoqqpet.optimizer

import kotlin.random.Random

/**
 * 轻量拟人化正向随机时间抖动（畅快均衡档）：
 * 保留轻微的随机尾数避免机械整秒撞点，同时大幅缩短等待延迟，保证结算、抢福袋、复查与定时任务响应干脆利落。
 *
 * 所有返回值均严格 `>= 0`（正向延后），保证：
 *  - 结算绝不提前于任务到期时刻；
 *  - 任务间隔绝不短于用户设定下限；
 *  - 天色不对召回等短窗口动作只加极小抖动，不耽误及时召回。
 */
object HumanJitter {

    /** 按唤醒原因（tag）和基础延迟给出轻量正向随机抖动（毫秒）。 */
    fun forWake(tag: String, delayMs: Long, rng: Random = Random.Default): Long = when (tag) {
        "weather-check" -> rng.nextLong(0L, 1_500L)
        "settle" -> rng.nextLong(1_000L, 5_000L)
        "task-gap" -> rng.nextLong(1_000L, 6_000L)
        "recheck" -> rng.nextLong(5_000L, 20_000L)
        "coinbag" -> rng.nextLong(0L, 1_500L)
        "paused" -> if (delayMs > 5 * 60_000L) {
            rng.nextLong(15_000L, 90_000L)
        } else {
            rng.nextLong(2_000L, 10_000L)
        }
        "idle" -> rng.nextLong(5_000L, 25_000L)
        "encourage" -> rng.nextLong(1_000L, 5_000L)
        "after-hourglass" -> rng.nextLong(500L, 1_500L)
        "after-feed", "after-bath", "after-recall", "after-weather-recall" -> rng.nextLong(1_000L, 4_000L)
        "bypass", "care", "probe", "pending-guard", "adv-pace", "care-ban", "recallcheck" -> rng.nextLong(2_000L, 8_000L)
        "login-recheck" -> rng.nextLong(3_000L, 10_000L)
        "net-retry", "err", "notready", "fallback", "retry", "startretry", "unconfirmed", "backoff" -> rng.nextLong(5_000L, 20_000L)
        else -> rng.nextLong(1_000L, 5_000L)
    }

    /** 杂事周期的正向轻量随机漂移：+2%~8%，封顶 2 分钟。 */
    fun forInterval(everyMs: Long, rng: Random = Random.Default): Long {
        if (everyMs <= 0L) return 0L
        val lo = (everyMs / 50L).coerceIn(1_500L, 30_000L)
        val hi = (everyMs / 12L).coerceIn(lo + 1_000L, 2 * 60_000L)
        return rng.nextLong(lo, hi)
    }

    /** 福袋扫描周期的轻量随机漂移：短间隔（≤5 分钟）仅加 0.5~2.5 秒尾数，避免 1 分钟档被拉长。 */
    fun forCoinBagInterval(everyMs: Long, rng: Random = Random.Default): Long {
        if (everyMs <= 0L) return 0L
        if (everyMs <= 5 * 60_000L) return rng.nextLong(500L, 2_500L)
        return forInterval(everyMs, rng)
    }

    /** 每日分享 / 定时名片赞 / 定时踩踩的轻量随机延后（+5s ~ +30s），准点触发又不踩死整秒。 */
    fun forDailyShare(rng: Random = Random.Default): Long = rng.nextLong(5_000L, 30_000L)

    /** 固定短等待（Thread.sleep）的轻微随机化。 */
    fun forSleep(baseMs: Long, minRatio: Double = 0.85, maxRatio: Double = 1.25, rng: Random = Random.Default): Long {
        if (baseMs <= 0L) return 0L
        val lo = (baseMs * minRatio).toLong().coerceAtLeast(100L)
        val hi = (baseMs * maxRatio).toLong().coerceAtLeast(lo + 100L)
        return rng.nextLong(lo, hi)
    }
}

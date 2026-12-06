package io.github.juwanhwang.autoqqpet.optimizer

import kotlin.random.Random

/**
 * 拟人化正向随机时间抖动：把原本机械精准的固定定时（整秒结算、整点唤醒、固定分钟周期、
 * 固定毫秒等待）打散成自然的人类操作节奏，降低服务端按节拍器特征识别风控的概率。
 *
 * 所有返回值均严格 `>= 0`（正向延后），保证：
 *  - 结算绝不提前于任务到期时刻；
 *  - 任务间隔绝不短于用户设定下限；
 *  - 天色不对召回等短窗口动作只加极小抖动，不耽误及时召回。
 */
object HumanJitter {

    /** 按唤醒原因（tag）和基础延迟给出拟人化正向随机抖动（毫秒）。 */
    fun forWake(tag: String, delayMs: Long, rng: Random = Random.Default): Long = when (tag) {
        "weather-check" -> rng.nextLong(0L, 3_000L)
        "settle" -> rng.nextLong(3_000L, 25_000L)
        "task-gap" -> rng.nextLong(5_000L, 35_000L)
        "recheck" -> rng.nextLong(30_000L, 180_000L)
        "coinbag" -> rng.nextLong(20_000L, 120_000L)
        "paused" -> if (delayMs > 5 * 60_000L) {
            // 夜间暂停结束（如 06:30）：打散到 06:31~06:38，避免每天整点秒级准时开工
            rng.nextLong(60_000L, 480_000L)
        } else {
            rng.nextLong(5_000L, 25_000L)
        }
        "idle" -> rng.nextLong(30_000L, 150_000L)
        "encourage" -> rng.nextLong(3_000L, 15_000L)
        "after-feed", "after-bath", "after-recall", "after-weather-recall" -> rng.nextLong(2_000L, 10_000L)
        "bypass", "care", "probe", "pending-guard", "adv-pace", "care-ban", "recallcheck" -> rng.nextLong(5_000L, 25_000L)
        "login-recheck" -> rng.nextLong(5_000L, 15_000L)
        "net-retry", "err", "notready", "fallback", "retry", "startretry", "unconfirmed", "backoff" -> rng.nextLong(10_000L, 45_000L)
        else -> rng.nextLong(2_000L, 12_000L)
    }

    /** 杂事周期（5m / 10m / 20m / 30m / 1h / 6h 等）的正向随机漂移：+5%~20%，封顶 10 分钟。 */
    fun forInterval(everyMs: Long, rng: Random = Random.Default): Long {
        if (everyMs <= 0L) return 0L
        val lo = (everyMs / 20L).coerceIn(3_000L, 2 * 60_000L)
        val hi = (everyMs / 5L).coerceIn(lo + 1_000L, 10 * 60_000L)
        return rng.nextLong(lo, hi)
    }

    /** 每日分享整点第 10 分钟检查的随机延后（+30s ~ +240s），避免固定 :10:00 触发。 */
    fun forDailyShare(rng: Random = Random.Default): Long = rng.nextLong(30_000L, 240_000L)

    /** 固定短等待（Thread.sleep）的随机化，避免每次都是完全相同的毫秒数。 */
    fun forSleep(baseMs: Long, minRatio: Double = 0.85, maxRatio: Double = 1.65, rng: Random = Random.Default): Long {
        if (baseMs <= 0L) return 0L
        val lo = (baseMs * minRatio).toLong().coerceAtLeast(100L)
        val hi = (baseMs * maxRatio).toLong().coerceAtLeast(lo + 100L)
        return rng.nextLong(lo, hi)
    }
}

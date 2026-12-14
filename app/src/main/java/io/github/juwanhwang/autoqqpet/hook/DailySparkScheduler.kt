package io.github.juwanhwang.autoqqpet.hook

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import io.github.juwanhwang.autoqqpet.hook.cmd.ManualCommands
import io.github.juwanhwang.autoqqpet.hook.cmd.Workers
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.HumanJitter
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeSchedule
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 每日定时自动踩一踩调度器（与宠物托管开关 `auto_on` 解耦）：
 *  - 每天在用户设定的 `daily_spark_at_min`（默认 08:20）+ 拟人随机抖动（+30~240s）自动触发；
 *  - 与每日分享（1002）、好友名片赞（1003）自动错峰，避免同分钟并发脉冲；
 *  - 执行逻辑与「手动踩踩」完全同源：已配置「快捷踩踩多号名单」的账号按专属名单踩，未配置账号沿用宠物好友列表，自动跳过当天已踩好友；
 *  - 独立使用 `REQUEST_CODE = 1004`，不与其它闹钟冲突。
 */
internal object DailySparkScheduler {

    private const val TAG = "DailySparkSch"
    const val ACTION_DAILY_SPARK_TICK = "daily_spark_tick"
    private const val REQUEST_CODE = 1004
    private const val FAST_MAX_MS = 5 * 60_000L
    private const val FAST_GRACE_MS = 30_000L
    private const val WAKE_TIMEOUT_MS = 10 * 60_000L
    private const val MAX_RETRY_PER_DAY = 12
    private val FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var generation = 0
    @Volatile private var lastRunGen = 0
    @Volatile private var lastAttemptAt: Long = 0L
    @Volatile private var retryDay: Int = 0
    @Volatile private var retryCountToday: Int = 0
    @Volatile var nextCheckAt: Long = 0L
        private set
    private var fastTask: Runnable? = null

    fun doneKey(uin: String): String = "daily_spark_done_${uin.trim()}"

    private fun tickIntent(ctx: Context, gen: Int): Intent =
        Intent(HostEntry.ACTION_TICK).setPackage(ctx.packageName)
            .putExtra("action", ACTION_DAILY_SPARK_TICK)
            .putExtra(AlarmScheduler.EXTRA_GEN, gen)

    private fun pendingIntent(ctx: Context, gen: Int): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(ctx, REQUEST_CODE, tickIntent(ctx, gen), flags)
    }

    private fun currentSelfUin(): String =
        runCatching { HostRuntime.service?.selfUin()?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: HostRuntime.selfUin.orEmpty()

    @Synchronized
    fun sync(ctx: Context? = HostRuntime.appContext(), forceTomorrow: Boolean = false) {
        val appCtx = ctx ?: return
        val sp = HostRuntime.settings() ?: return
        val on = SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        if (!on) {
            val wasScheduled = nextCheckAt > 0L
            cancelLocked(appCtx, am)
            if (wasScheduled) HostRuntime.logLine("⏹ 定时自动踩一踩已关闭，已取消后台定时")
            return
        }
        val atMin = SettingKeys.int(sp, SettingKeys.DAILY_SPARK_AT_MIN)
        val selfUin = currentSelfUin()
        val doneToday = forceTomorrow || (selfUin.isNotEmpty() && (HostRuntime.daily?.count(doneKey(selfUin)) ?: 0) > 0)
        val now = System.currentTimeMillis()
        val baseAt = ProfileLikeSchedule.nextTriggerAtMillis(now, atMin, doneToday)
        val rawAt = baseAt + HumanJitter.forDailyShare()
        // 依次避开每日分享与好友名片赞的触发窗口（1 分钟错峰），既防并发又准时触发
        val afterShare = ProfileLikeSchedule.staggerAwayFrom(
            targetMillis = rawAt,
            avoidMillis = DailyShareScheduler.nextCheckAt,
            extraMs = kotlin.random.Random.nextLong(0L, 30_000L),
        )
        val at = ProfileLikeSchedule.staggerAwayFrom(
            targetMillis = afterShare,
            avoidMillis = ProfileLikeScheduler.nextCheckAt,
            extraMs = kotlin.random.Random.nextLong(0L, 30_000L),
        )
        val alarmClock = SettingKeys.bool(sp, SettingKeys.ALARM_CLOCK_ON)
        scheduleLocked(appCtx, am, at, alarmClock, doneToday)
    }

    @Synchronized
    private fun cancelLocked(ctx: Context, am: AlarmManager) {
        val my = ++generation
        fastTask?.let { handler.removeCallbacks(it) }
        fastTask = null
        nextCheckAt = 0L
        runCatching { am.cancel(pendingIntent(ctx, my)) }
    }

    @Synchronized
    private fun scheduleLocked(ctx: Context, am: AlarmManager, at: Long, alarmClock: Boolean, doneToday: Boolean) {
        val my = ++generation
        fastTask?.let { handler.removeCallbacks(it) }
        fastTask = null
        nextCheckAt = at
        val delay = (at - System.currentTimeMillis()).coerceAtLeast(1_000L)
        if (delay <= FAST_MAX_MS) {
            val task = Runnable { if (my == generation) fireFast(ctx, my) }
            fastTask = task
            handler.postDelayed(task, delay)
        }
        val alarmAt = if (delay <= FAST_MAX_MS) at + FAST_GRACE_MS else at
        val kind = setAlarm(am, alarmAt, pendingIntent(ctx, my), alarmClock)
        val label = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(FMT)
        val reason = if (doneToday) "今日已踩完，明日继续" else "按设定时间自动踩踩"
        PLog.i(TAG, "⏰ 定时自动踩一踩已排程：$label（$reason，gen=$my，$kind）")
    }

    private fun fireFast(ctx: Context, gen: Int) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            am?.cancel(pendingIntent(ctx, gen))
        }
        runCatching { ctx.sendBroadcast(tickIntent(ctx, gen)) }
            .onFailure { PLog.w(TAG, "快路径定时踩踩广播失败：${it.message}") }
    }

    private fun setAlarm(am: AlarmManager, at: Long, op: PendingIntent, alarmClock: Boolean): String {
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        if (alarmClock && canExact) {
            return runCatching {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, op), op)
                "alarmClock"
            }.getOrElse { setIdleFallback(am, at, op, canExact) }
        }
        return setIdleFallback(am, at, op, canExact)
    }

    private fun setIdleFallback(am: AlarmManager, at: Long, op: PendingIntent, canExact: Boolean): String {
        if (canExact) {
            runCatching { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op); return "exactIdle" }
        }
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op); return "inexactIdle" }
        runCatching { am.set(AlarmManager.RTC_WAKEUP, at, op); return "inexact" }
        return "failed"
    }

    /**
     * 兜底补触发（由 AutoRunner 心跳/复查调用，零网络开销）：
     * 若系统 Doze 吞掉闹钟或跨零点后尚未排上今日踩踩，立即补排在 15s 后触发。
     */
    fun maybeCatchUpIfOverdue(ctx: Context? = HostRuntime.appContext()) {
        val appCtx = ctx ?: return
        val sp = HostRuntime.settings() ?: return
        if (!SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)) return
        val selfUin = currentSelfUin()
        if (selfUin.isEmpty()) return
        if ((HostRuntime.daily?.count(doneKey(selfUin)) ?: 0) > 0) return
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < 15 * 60_000L) return
        val atMin = SettingKeys.int(sp, SettingKeys.DAILY_SPARK_AT_MIN)
        val zone = ZoneId.systemDefault()
        val todaySlot = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atTime(atMin / 60, atMin % 60).atZone(zone).toInstant().toEpochMilli()
        if (now < todaySlot + 60_000L) return
        val scheduled = nextCheckAt
        if (scheduled in (now - 60_000L)..(now + 10 * 60_000L)) return
        PLog.i(TAG, "⏰ 检测到今日定时自动踩踩已过设定时刻且未执行，立即补排触发")
        sync(appCtx, forceTomorrow = false)
    }

    fun onTickBroadcast(ctx: Context, intent: Intent) {
        val gen = intent.getIntExtra(AlarmScheduler.EXTRA_GEN, 0)
        synchronized(this) {
            if (gen != 0 && (gen < generation || gen <= lastRunGen)) {
                PLog.i(TAG, "跳过过期定时踩踩闹钟（gen=$gen, cur=$generation, last=$lastRunGen）")
                return
            }
            if (gen != 0) lastRunGen = gen
            fastTask?.let { handler.removeCallbacks(it) }
            fastTask = null
        }
        lastAttemptAt = System.currentTimeMillis()
        Workers.tick.execute {
            val wl = acquireWake(ctx)
            try {
                val sp = HostRuntime.settings()
                if (sp == null || !SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)) {
                    sync(ctx)
                    releaseWake(wl)
                    return@execute
                }
                if (HostRuntime.service?.isLoggedIn() == false) {
                    HostRuntime.logLine("⏳ 定时自动踩踩延后：QQ 当前未登录（零发包），10 分钟后重试")
                    scheduleRetryToday(ctx, 10 * 60_000L, "QQ 离线等待重连")
                    releaseWake(wl)
                    return@execute
                }
                ManualCommands.runScheduledSpark(
                    onBatchHeartbeat = { renewWake(wl) },
                ) { summary, completedAll, _ ->
                    HostRuntime.logLine("🔥 定时自动踩踩 · $summary")
                    if (completedAll) {
                        sync(ctx, forceTomorrow = true)
                    } else {
                        // 中途遇退避/离线/异常未踩完：绝不直接跳过今天排到明天，按冷却时间自动补排当天续踩
                        val backoffWait = HostRuntime.friends?.sparkBackoffWaitMs() ?: 0L
                        val delayMs = maxOf(backoffWait + 15_000L, 5 * 60_000L)
                        scheduleRetryToday(ctx, delayMs, "未踩完自动续踩")
                    }
                    releaseWake(wl)
                }
            } catch (t: Throwable) {
                PLog.w(TAG, "定时自动踩踩执行异常：${t.message}")
                runCatching { scheduleRetryToday(ctx, 5 * 60_000L, "异常补跑") }
                releaseWake(wl)
            }
        }
    }

    @Synchronized
    private fun scheduleRetryToday(ctx: Context, delayMs: Long, reason: String) {
        val sp = HostRuntime.settings() ?: return
        if (!SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)) {
            sync(ctx)
            return
        }
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val today = io.github.juwanhwang.autoqqpet.pet.Day.today()
        if (retryDay != today) {
            retryDay = today
            retryCountToday = 0
        }
        if (retryCountToday >= MAX_RETRY_PER_DAY) {
            PLog.w(TAG, "今日定时踩踩已补跑 $retryCountToday 次仍未全部完成，暂停至明日")
            sync(ctx, forceTomorrow = true)
            return
        }
        val at = System.currentTimeMillis() + delayMs.coerceAtLeast(30_000L)
        if (io.github.juwanhwang.autoqqpet.pet.Day.of(at) != today) {
            sync(ctx, forceTomorrow = true)
            return
        }
        retryCountToday++
        val alarmClock = SettingKeys.bool(sp, SettingKeys.ALARM_CLOCK_ON)
        scheduleLocked(ctx, am, at, alarmClock, doneToday = false)
        PLog.i(TAG, "🔁 定时自动踩踩排入当天续跑（第 $retryCountToday/$MAX_RETRY_PER_DAY 次，$reason）")
    }

    private fun renewWake(wl: PowerManager.WakeLock?) {
        runCatching { wl?.acquire(WAKE_TIMEOUT_MS) }
    }

    private fun acquireWake(ctx: Context): PowerManager.WakeLock? = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoqqpet:daily_spark")
            .apply { setReferenceCounted(false); acquire(WAKE_TIMEOUT_MS) }
    }.onFailure { PLog.w(TAG, "定时踩踩唤醒锁获取失败：${it.message}") }.getOrNull()

    private fun releaseWake(wl: PowerManager.WakeLock?) {
        runCatching { if (wl?.isHeld == true) wl.release() }
    }
}

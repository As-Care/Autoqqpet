package io.github.juwanhwang.autoqqpet.hook

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import io.github.juwanhwang.autoqqpet.hook.cmd.Workers
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.HumanJitter
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeRunner
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeSchedule
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 好友名片赞独立定时调度器（与宠物托管开关 `auto_on` 解耦）：
 *  - 每天在用户设定的 `profile_like_at_min`（默认 08:30）+ 拟人随机抖动（+30~240s）自动触发；
 *  - 独立使用 `REQUEST_CODE = 1003`，不与主托管(1001)或每日分享(1002)的闹钟冲突。
 */
internal object ProfileLikeScheduler {

    private const val TAG = "ProfileLikeSch"
    const val ACTION_PROFILE_LIKE_TICK = "profile_like_tick"
    private const val REQUEST_CODE = 1003
    private const val FAST_MAX_MS = 5 * 60_000L
    private const val FAST_GRACE_MS = 30_000L
    private const val WAKE_TIMEOUT_MS = 90_000L
    private val FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var generation = 0
    @Volatile private var lastRunGen = 0
    @Volatile private var lastAttemptAt: Long = 0L
    @Volatile var nextCheckAt: Long = 0L
        private set
    private var fastTask: Runnable? = null

    private fun tickIntent(ctx: Context, gen: Int): Intent =
        Intent(HostEntry.ACTION_TICK).setPackage(ctx.packageName)
            .putExtra("action", ACTION_PROFILE_LIKE_TICK)
            .putExtra(AlarmScheduler.EXTRA_GEN, gen)

    private fun pendingIntent(ctx: Context, gen: Int): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(ctx, REQUEST_CODE, tickIntent(ctx, gen), flags)
    }

    @Synchronized
    fun sync(ctx: Context? = HostRuntime.appContext(), forceTomorrow: Boolean = false) {
        val appCtx = ctx ?: return
        val sp = HostRuntime.settings() ?: return
        val on = SettingKeys.bool(sp, SettingKeys.PROFILE_LIKE_ON)
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        if (!on) {
            val wasScheduled = nextCheckAt > 0L
            cancelLocked(appCtx, am)
            if (wasScheduled) HostRuntime.logLine("⏹ 自动名片赞已关闭，已取消后台定时")
            return
        }
        val atMin = SettingKeys.int(sp, SettingKeys.PROFILE_LIKE_AT_MIN)
        val selfUin = HostRuntime.profileLikeApi?.currentAccountUin().orEmpty()
        val doneToday = forceTomorrow || (selfUin.isNotEmpty() && (HostRuntime.daily?.count(ProfileLikeRunner.doneKey(selfUin)) ?: 0) > 0)
        val now = System.currentTimeMillis()
        val baseAt = ProfileLikeSchedule.nextTriggerAtMillis(now, atMin, doneToday)
        val rawAt = baseAt + HumanJitter.forDailyShare()
        val at = ProfileLikeSchedule.staggerAwayFrom(
            targetMillis = rawAt,
            avoidMillis = DailyShareScheduler.nextCheckAt,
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
        val reason = if (doneToday) "今日已赞完，明日继续" else "按设定时间自动点赞"
        PLog.i(TAG, "⏰ 自动名片赞已排程：$label（$reason，gen=$my，$kind）")
    }

    private fun fireFast(ctx: Context, gen: Int) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            am?.cancel(pendingIntent(ctx, gen))
        }
        runCatching { ctx.sendBroadcast(tickIntent(ctx, gen)) }
            .onFailure { PLog.w(TAG, "快路径名片赞广播失败：${it.message}") }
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
     * 若系统 Doze 吞掉或大幅延迟了 00:10 闹钟、导致当前已过排程时刻 60s 以上且今日尚未完成，立即重新触发本轮。
     */
    fun maybeCatchUpIfOverdue(ctx: Context? = HostRuntime.appContext()) {
        val appCtx = ctx ?: return
        val sp = HostRuntime.settings() ?: return
        if (!SettingKeys.bool(sp, SettingKeys.PROFILE_LIKE_ON)) return
        val selfUin = HostRuntime.profileLikeApi?.currentAccountUin().orEmpty()
        if (selfUin.isEmpty()) return
        if ((HostRuntime.daily?.count(ProfileLikeRunner.doneKey(selfUin)) ?: 0) > 0) return
        val targetsJson = SettingKeys.string(sp, SettingKeys.PROFILE_LIKE_TARGETS)
        if (io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets.targetsFor(targetsJson, selfUin).isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < 15 * 60_000L) return
        val atMin = SettingKeys.int(sp, SettingKeys.PROFILE_LIKE_AT_MIN)
        val zone = ZoneId.systemDefault()
        val todaySlot = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atTime(atMin / 60, atMin % 60).atZone(zone).toInstant().toEpochMilli()
        if (now < todaySlot + 60_000L) return
        val scheduled = nextCheckAt
        if (scheduled in (now - 60_000L)..(now + 10 * 60_000L)) return
        PLog.i(TAG, "⏰ 检测到今日自动名片赞已过设定时刻且未执行，立即补排触发")
        sync(appCtx, forceTomorrow = false)
    }

    fun onTickBroadcast(ctx: Context, intent: Intent) {
        val gen = intent.getIntExtra(AlarmScheduler.EXTRA_GEN, 0)
        synchronized(this) {
            if (gen != 0 && (gen < generation || gen <= lastRunGen)) {
                PLog.i(TAG, "跳过过期名片赞闹钟（gen=$gen, cur=$generation, last=$lastRunGen）")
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
                val sp = HostRuntime.settings() ?: return@execute
                if (!SettingKeys.bool(sp, SettingKeys.PROFILE_LIKE_ON)) {
                    sync(ctx)
                    return@execute
                }
                val res = HostRuntime.runProfileLike(manual = false)
                if (!res.skipped) {
                    HostRuntime.logLine("👍 自动名片赞 · ${res.summary}")
                }
                sync(ctx, forceTomorrow = true)
            } catch (t: Throwable) {
                PLog.w(TAG, "自动名片赞执行异常：${t.message}")
                runCatching { sync(ctx, forceTomorrow = true) }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
            }
        }
    }

    private fun acquireWake(ctx: Context): PowerManager.WakeLock? = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoqqpet:profile_like")
            .apply { setReferenceCounted(false); acquire(WAKE_TIMEOUT_MS) }
    }.onFailure { PLog.w(TAG, "名片赞唤醒锁获取失败：${it.message}") }.getOrNull()
}

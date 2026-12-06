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
import io.github.juwanhwang.autoqqpet.optimizer.DailyShareRunner
import io.github.juwanhwang.autoqqpet.optimizer.DailyShareSchedule
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 每日分享独立后台定时调度（QQ 进程内）：
 *  - 独立于主托管开关 `auto_on`，只要 `daily_share_on` 开启且 QQ 进程存活（宠物页关闭也可），
 *    每天本地时间 00:10 起每小时第 10 分钟唤醒执行检查；
 *  - 当天确认领完后立即把下一次闹钟挪到次日 00:10，当天不再唤醒；
 *  - 关闭开关后立刻取消系统闹钟与 Handler 回调，不再查询、发送或领奖。
 */
object DailyShareScheduler {
    private const val TAG = "DailyShareSched"
    const val ACTION_DAILY_SHARE_TICK = "daily_share_tick"
    private const val REQUEST_CODE = 1002
    private const val FAST_MAX_MS = 5 * 60_000L
    private const val FAST_GRACE_MS = 3_000L
    private const val WAKE_TIMEOUT_MS = 90_000L
    private val FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var generation = 0
    @Volatile private var lastRunGen = 0
    @Volatile var nextCheckAt: Long = 0L
        private set
    private var fastTask: Runnable? = null

    private fun tickIntent(ctx: Context, gen: Int): Intent =
        Intent(ApplicationHook.ACTION_TICK).setPackage(ctx.packageName)
            .putExtra("action", ACTION_DAILY_SHARE_TICK)
            .putExtra(AlarmScheduler.EXTRA_GEN, gen)

    private fun pendingIntent(ctx: Context, gen: Int): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(ctx, REQUEST_CODE, tickIntent(ctx, gen), flags)
    }

    /** 根据当前设置与今日完成状态，同步排程或取消闹钟。 */
    @Synchronized
    fun sync(ctx: Context? = HostRuntime.appContext(), firedSlotMillis: Long = 0L) {
        val appCtx = ctx ?: return
        val sp = HostRuntime.settings() ?: return
        val on = SettingKeys.bool(sp, SettingKeys.DAILY_SHARE_ON)
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        if (!on) {
            val wasScheduled = nextCheckAt > 0L
            cancelLocked(appCtx, am)
            if (wasScheduled) HostRuntime.logLine("⏹ 自动每日分享已关闭，已取消后台定时检查")
            return
        }
        val claimedToday = (HostRuntime.daily?.count(DailyShareRunner.KEY_DONE) ?: 0) > 0
        val now = System.currentTimeMillis()
        val at = DailyShareSchedule.nextAfterRun(now, firedSlotMillis, claimedToday) +
            io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forDailyShare()
        val alarmClock = SettingKeys.bool(sp, SettingKeys.ALARM_CLOCK_ON)
        scheduleLocked(appCtx, am, at, alarmClock, claimedToday)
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
    private fun scheduleLocked(ctx: Context, am: AlarmManager, at: Long, alarmClock: Boolean, claimedToday: Boolean) {
        val my = ++generation
        fastTask?.let { handler.removeCallbacks(it) }
        fastTask = null
        nextCheckAt = at
        val delay = (at - System.currentTimeMillis()).coerceAtLeast(1_000L)
        if (delay <= FAST_MAX_MS) {
            val task = Runnable {
                if (my == generation) fireFast(ctx, my)
            }
            fastTask = task
            handler.postDelayed(task, delay)
        }
        val alarmAt = if (delay <= FAST_MAX_MS) at + FAST_GRACE_MS else at
        val kind = setAlarm(am, alarmAt, pendingIntent(ctx, my), alarmClock)
        val label = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(FMT)
        val reason = if (claimedToday) "今日已领完，次日恢复" else "每小时第 10 分钟检查"
        PLog.i(TAG, "⏰ 自动每日分享已排程：$label（$reason，gen=$my，$kind）")
    }

    private fun fireFast(ctx: Context, gen: Int) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            am?.cancel(pendingIntent(ctx, gen))
        }
        runCatching { ctx.sendBroadcast(tickIntent(ctx, gen)) }
            .onFailure { PLog.w(TAG, "快路径每日分享广播失败：${it.message}") }
    }

    private fun setAlarm(am: AlarmManager, at: Long, op: PendingIntent, alarmClock: Boolean): String {
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        try {
            if (alarmClock && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && canExact) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, null), op)
                return "alarmClock"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
                return "exactIdle"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
                return "idle"
            }
            am.set(AlarmManager.RTC_WAKEUP, at, op)
            return "set"
        } catch (t: Throwable) {
            PLog.w(TAG, "每日分享精确闹钟失败（${t.javaClass.simpleName}），退回 idle")
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
                else am.set(AlarmManager.RTC_WAKEUP, at, op)
                "idle"
            }.getOrElse { PLog.e(TAG, "每日分享排程失败", it); "none" }
        }
    }

    /** 收到定时闹钟广播后，在 tick 单线程串行执行每日分享检查并续排下一次闹钟。 */
    fun onTick(gen: Int) {
        val firedSlot: Long
        synchronized(this) {
            if (generation != 0 && gen != generation) {
                PLog.d(TAG, "丢弃旧代每日分享闹钟 gen=$gen（当前 $generation）")
                return
            }
            if (gen > 0 && gen == lastRunGen) {
                PLog.d(TAG, "同代每日分享 gen=$gen 已触发过，丢弃")
                return
            }
            if (gen > 0) lastRunGen = gen
            firedSlot = nextCheckAt
        }
        Workers.tick.execute {
            val ctx = HostRuntime.appContext() ?: return@execute
            val sp = HostRuntime.settings() ?: return@execute
            if (!SettingKeys.bool(sp, SettingKeys.DAILY_SHARE_ON)) {
                sync(ctx)
                return@execute
            }
            val wl = acquireWake(ctx)
            try {
                val service = HostRuntime.service
                val daily = HostRuntime.daily
                if (service == null || daily == null) {
                    HostRuntime.logLine("📤 自动每日分享：QQ 宠物服务尚未就绪，顺延至下一小时第 10 分钟")
                    return@execute
                }
                if (!service.isLoggedIn()) {
                    HostRuntime.logLine("📤 自动每日分享：QQ 当前未处于已登录态，跳过发包，顺延至下一小时第 10 分钟")
                    return@execute
                }
                val uin = SettingKeys.string(sp, SettingKeys.DAILY_SHARE_TARGET_UIN)
                val name = SettingKeys.string(sp, SettingKeys.DAILY_SHARE_TARGET_NAME)
                val runner = DailyShareRunner(daily, DailyShareRunner.clientOf(service.dailyShare), HostRuntime.dailyShareLock)
                val res = runner.run(targetUin = uin, targetName = name, manual = false)
                HostRuntime.logLine("📤 自动每日分享 · ${res.summary}")
            } catch (t: Throwable) {
                PLog.e(TAG, "自动每日分享执行异常", t)
                HostRuntime.logLine("📤 自动每日分享异常：${t.message ?: t.javaClass.simpleName}")
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
                sync(ctx, firedSlotMillis = firedSlot)
            }
        }
    }

    private fun acquireWake(ctx: Context): PowerManager.WakeLock? = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoqqpet:daily_share")
            .apply { setReferenceCounted(false); acquire(WAKE_TIMEOUT_MS) }
    }.onFailure { PLog.w(TAG, "每日分享唤醒锁获取失败：${it.message}") }.getOrNull()
}

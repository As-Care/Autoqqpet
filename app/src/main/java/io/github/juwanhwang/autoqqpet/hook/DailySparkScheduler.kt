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
    @Volatile internal var clockMillis: () -> Long = { System.currentTimeMillis() }
    @Volatile private var generation = 0
    @Volatile private var lastRunGen = 0
    @Volatile private var lastAttemptAt: Long = 0L
    @Volatile private var lastAttemptUin: String = ""
    @Volatile private var retryDay: Int = 0
    @Volatile private var retryUin: String = ""
    @Volatile private var retryCountToday: Int = 0
    @Volatile private var emptySkipDay: Int = 0
    @Volatile private var emptySkipUin: String = ""
    @Volatile private var scheduledUin: String = ""
    @Volatile var nextCheckAt: Long = 0L
        private set
    private var fastTask: Runnable? = null

    fun doneKey(uin: String): String = "daily_spark_done_${uin.trim()}"

    @Synchronized
    internal fun resetForTest() {
        generation = 0
        lastRunGen = 0
        lastAttemptAt = 0L
        lastAttemptUin = ""
        retryDay = 0
        retryUin = ""
        retryCountToday = 0
        emptySkipDay = 0
        emptySkipUin = ""
        scheduledUin = ""
        nextCheckAt = 0L
        fastTask?.let { runCatching { handler.removeCallbacks(it) } }
        fastTask = null
        clockMillis = { System.currentTimeMillis() }
    }

    /**
     * 判断某项定时踩踩设置变更后是否需要清理今天的完成标记（纯函数，可单测）：
     *  - 打开 `DAILY_SPARK_ON`：清理，允许今天按新状态排程/补跑；
     *  - 修改 `DAILY_SPARK_AT_MIN`：仅当新设定的时间今天还未过时清理（已过且今日已跑完的不重复触发）；
     *  - 修改 `QUICK_SPARK_TARGETS`：清理，让新名单立即在今天生效（已踩好友由 `pokedToday` 自动去重）。
     */
    internal fun shouldClearDoneOnSettingChange(
        key: String,
        newEnabled: Boolean,
        newAtMin: Int,
        valueChanged: Boolean = true,
        nowMillis: Long = clockMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = when (key) {
        SettingKeys.DAILY_SPARK_ON.key -> newEnabled && valueChanged
        SettingKeys.DAILY_SPARK_AT_MIN.key -> {
            val m = newAtMin.coerceIn(0, 1439)
            val todaySlot = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
                .atTime(m / 60, m % 60).atZone(zone).toInstant().toEpochMilli()
            todaySlot > nowMillis
        }
        SettingKeys.QUICK_SPARK_TARGETS.key -> valueChanged
        else -> false
    }

    private fun clearTodayStateLocked(selfUin: String) {
        if (selfUin.isNotEmpty()) {
            HostRuntime.daily?.setCount(doneKey(selfUin), 0)
        }
        emptySkipDay = 0
        emptySkipUin = ""
        retryDay = 0
        retryUin = ""
        retryCountToday = 0
        lastAttemptAt = 0L
        lastAttemptUin = ""
    }

    /** 设置变更入口（由 `setopt` 调用）：按需清理今日完成标记并重新排程。 */
    @Synchronized
    fun onSettingChanged(
        key: String,
        valueChanged: Boolean = true,
        ctx: Context? = HostRuntime.appContext(),
    ) {
        val sp = HostRuntime.settings()
        if (sp != null) {
            val on = SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)
            val atMin = SettingKeys.int(sp, SettingKeys.DAILY_SPARK_AT_MIN)
            if (shouldClearDoneOnSettingChange(key, on, atMin, valueChanged, clockMillis())) {
                clearTodayStateLocked(currentSelfUin())
                PLog.i(TAG, "🔄 检测到 $key 变更，已重置今日定时踩踩完成标记并重新排程")
            }
        }
        sync(ctx, forceTomorrow = false)
    }

    /** 火花黑/白名单或名单模式变更入口：清理今日完成标记并重新排程（已踩好友自动去重）。 */
    @Synchronized
    fun onSparkListChanged(ctx: Context? = HostRuntime.appContext()) {
        clearTodayStateLocked(currentSelfUin())
        PLog.i(TAG, "🔄 检测到火花名单变更，已重置今日定时踩踩完成标记并重新排程")
        sync(ctx, forceTomorrow = false)
    }

    /** 主存回灌迟到恢复入口：若恢复的键包含定时踩踩核心设置，同样按需清理今日完成标记。 */
    @Synchronized
    fun onSettingsRestored(changedKeys: Set<String>, ctx: Context? = HostRuntime.appContext()) {
        val sp = HostRuntime.settings()
        if (sp != null && changedKeys.isNotEmpty()) {
            val on = SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)
            val atMin = SettingKeys.int(sp, SettingKeys.DAILY_SPARK_AT_MIN)
            val now = clockMillis()
            val needClear = changedKeys.any { k ->
                shouldClearDoneOnSettingChange(k, on, atMin, valueChanged = true, nowMillis = now)
            }
            if (needClear) {
                clearTodayStateLocked(currentSelfUin())
                PLog.i(TAG, "🔄 主存恢复变更定时踩踩设置，已重置今日完成标记并重新排程")
            }
        }
        sync(ctx, forceTomorrow = false)
    }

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
        val now = clockMillis()
        val today = io.github.juwanhwang.autoqqpet.pet.Day.of(now)
        val skippedEmptyToday = selfUin.isNotEmpty() && emptySkipDay == today && emptySkipUin == selfUin
        val doneToday = forceTomorrow || skippedEmptyToday ||
            (selfUin.isNotEmpty() && (HostRuntime.daily?.count(doneKey(selfUin)) ?: 0) > 0)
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
        scheduleLocked(appCtx, am, at, alarmClock, doneToday, selfUin)
    }

    @Synchronized
    private fun cancelLocked(ctx: Context, am: AlarmManager) {
        val my = ++generation
        fastTask?.let { handler.removeCallbacks(it) }
        fastTask = null
        nextCheckAt = 0L
        scheduledUin = ""
        runCatching { am.cancel(pendingIntent(ctx, my)) }
    }

    @Synchronized
    private fun scheduleLocked(
        ctx: Context,
        am: AlarmManager,
        at: Long,
        alarmClock: Boolean,
        doneToday: Boolean,
        selfUin: String = currentSelfUin(),
    ) {
        val my = ++generation
        fastTask?.let { handler.removeCallbacks(it) }
        fastTask = null
        nextCheckAt = at
        scheduledUin = selfUin
        val delay = (at - clockMillis()).coerceAtLeast(1_000L)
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
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, null), op)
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
     * 兜底补触发（由 AutoRunner 主循环与 HostEntry 60s 心跳线程共用，零网络开销、非阻塞、幂等）：
     * 若未开托管或长任务期间系统 Doze 吞掉闹钟、或跨零点后尚未排上今日踩踩，立即补排触发。
     */
    @Synchronized
    fun maybeCatchUpIfOverdue(ctx: Context? = HostRuntime.appContext()): Boolean {
        val appCtx = ctx ?: return false
        val sp = HostRuntime.settings() ?: return false
        if (!SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)) return false
        if (ManualCommands.isSparkRunning()) return false
        if (HostRuntime.friends == null || HostRuntime.policy == null) return false
        if (HostRuntime.service?.isLoggedIn() == false) return false
        val selfUin = currentSelfUin()
        if (selfUin.isEmpty()) return false
        if ((HostRuntime.daily?.count(doneKey(selfUin)) ?: 0) > 0) return false
        val now = clockMillis()
        val today = io.github.juwanhwang.autoqqpet.pet.Day.of(now)
        if (emptySkipDay == today && emptySkipUin == selfUin) return false
        if (retryDay == today && retryUin == selfUin && retryCountToday >= MAX_RETRY_PER_DAY) return false
        if (lastAttemptAt > 0L && lastAttemptUin == selfUin && now - lastAttemptAt < 15 * 60_000L) return false
        val atMin = SettingKeys.int(sp, SettingKeys.DAILY_SPARK_AT_MIN)
        val zone = ZoneId.systemDefault()
        val todaySlot = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atTime(atMin / 60, atMin % 60).atZone(zone).toInstant().toEpochMilli()
        if (now < todaySlot + 60_000L) return false
        val scheduled = nextCheckAt
        // 豁免同账号今天所有未过期排程（含 20/40/60 分钟退避续跑）及近 15 分钟跨零点排程，避免心跳提前覆盖退避闹钟
        if (scheduled >= now - 60_000L &&
            (scheduledUin.isEmpty() || scheduledUin == selfUin) &&
            (scheduled <= now + 15 * 60_000L || io.github.juwanhwang.autoqqpet.pet.Day.of(scheduled) == today)
        ) return false
        PLog.i(TAG, "⏰ 检测到今日定时自动踩踩已过设定时刻且未执行，立即补排触发")
        sync(appCtx, forceTomorrow = false)
        return true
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
            lastAttemptAt = clockMillis()
            lastAttemptUin = currentSelfUin()
        }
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
                ) { summary, outcome, acctUin ->
                    HostRuntime.logLine("🔥 定时自动踩踩 · $summary")
                    when (outcome) {
                        ManualCommands.ScheduledSparkOutcome.COMPLETED -> {
                            synchronized(this) {
                                emptySkipDay = 0
                                emptySkipUin = ""
                            }
                            sync(ctx, forceTomorrow = true)
                        }
                        ManualCommands.ScheduledSparkOutcome.EMPTY_TARGETS -> {
                            synchronized(this) {
                                emptySkipDay = io.github.juwanhwang.autoqqpet.pet.Day.of(clockMillis())
                                emptySkipUin = acctUin.ifBlank { currentSelfUin() }
                            }
                            sync(ctx, forceTomorrow = true)
                        }
                        ManualCommands.ScheduledSparkOutcome.INCOMPLETE -> {
                            // 中途遇退避/离线/异常未踩完：绝不直接跳过今天排到明天，按冷却时间自动补排当天续踩
                            val backoffWait = HostRuntime.friends?.sparkBackoffWaitMs() ?: 0L
                            val delayMs = maxOf(backoffWait + 15_000L, 5 * 60_000L)
                            scheduleRetryToday(ctx, delayMs, "未踩完自动续踩")
                        }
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
    internal fun scheduleRetryToday(ctx: Context, delayMs: Long, reason: String) {
        val sp = HostRuntime.settings() ?: return
        if (!SettingKeys.bool(sp, SettingKeys.DAILY_SPARK_ON)) {
            sync(ctx)
            return
        }
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val selfUin = currentSelfUin()
        val now = clockMillis()
        val today = io.github.juwanhwang.autoqqpet.pet.Day.of(now)
        if (retryDay != today || retryUin != selfUin) {
            retryDay = today
            retryUin = selfUin
            retryCountToday = 0
        }
        if (retryCountToday >= MAX_RETRY_PER_DAY) {
            PLog.w(TAG, "今日定时踩踩已补跑 $retryCountToday 次仍未全部完成，暂停至明日")
            sync(ctx, forceTomorrow = true)
            return
        }
        val at = now + delayMs.coerceAtLeast(30_000L)
        if (io.github.juwanhwang.autoqqpet.pet.Day.of(at) != today) {
            sync(ctx, forceTomorrow = true)
            return
        }
        retryCountToday++
        val alarmClock = SettingKeys.bool(sp, SettingKeys.ALARM_CLOCK_ON)
        scheduleLocked(ctx, am, at, alarmClock, doneToday = false, selfUin = selfUin)
        PLog.i(TAG, "🔁 定时自动踩踩排入当天续跑（第 $retryCountToday/$MAX_RETRY_PER_DAY 次，$reason）")
    }

    @Synchronized
    internal fun markEmptySkipForTest(uin: String, day: Int = io.github.juwanhwang.autoqqpet.pet.Day.of(clockMillis())) {
        emptySkipDay = day
        emptySkipUin = uin
    }

    @Synchronized
    internal fun markLastAttemptForTest(uin: String, atMillis: Long) {
        lastAttemptUin = uin
        lastAttemptAt = atMillis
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

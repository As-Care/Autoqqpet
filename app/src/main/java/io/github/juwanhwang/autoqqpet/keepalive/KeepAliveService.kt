package io.github.juwanhwang.autoqqpet.keepalive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.R
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.pet.parse.RichText
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.TickStatus
import io.github.juwanhwang.autoqqpet.store.SettingKeys

/**
 * 强保活前台服务：
 *  - 持 PARTIAL_WAKE_LOCK，防 CPU 深度睡眠 → QQ 侧闹钟准点触发；
 *  - 常驻通知实时显示：目标属性 / 当前在做什么 / 是否正常 / 距上次心跳；
 *  - 看门狗：QQ 心跳断了（进程被杀/冻结）或状态机没排下次唤醒（停摆）→ 救活循环。
 *
 * 真机实测（One UI / Android 14）：后台 `startActivity` 会被系统**静丢弃**（不报错）。
 * 2026-10-13 起本服务**彻底不做前台拉起**（用户定的：任何时候都不能抢用户屏幕），
 * 救活只用静默唤进程（查 provider）+ 补发广播 + 必要时发通知。
 */
class KeepAliveService : Service() {

    companion object {
        const val CHANNEL_ID = "autoqqpet_status"
        const val NOTIF_ID = 1001
        const val ALERT_CHANNEL_ID = "autoqqpet_alert"
        const val ALERT_NOTIF_ID = 1002
        /** “该召回了”这类需用户动手的提醒（由 QQ 进程随心跳带上来，任务不在了自动掉） */
        const val REMINDER_NOTIF_ID = 1003
        /** 火花“今晚熄灭”（在燃但今天没双向互踩）——独立渠道与通知 id。 */
        const val SPARK_TONIGHT_CHANNEL_ID = "autoqqpet_spark_tonight"
        const val SPARK_TONIGHT_NOTIF_ID = 1005
        /** 火花“快清零”（待重燃 ≥5 天）——独立渠道与通知 id，与上一条分开开关。 */
        const val SPARK_CLEAR_CHANNEL_ID = "autoqqpet_spark_clear"
        const val SPARK_CLEAR_NOTIF_ID = 1006
        /** 开职业完成 / 自动切挡 / 等待手动解锁提醒——独立渠道与通知 id。 */
        const val CAREER_CHANNEL_ID = "autoqqpet_career"
        const val CAREER_NOTIF_ID = 1007
        private const val CAREER_NOTIF_PREFS = "autoqqpet_career_notifications"
        private const val CAREER_POSTED = "posted"
        const val ACTION_REFRESH = "io.github.juwanhwang.autoqqpet.REFRESH"
        private const val TAG = "KeepAlive"
        private const val QQ = "com.tencent.mobileqq"
        private const val ACTION_CMD = "io.github.juwanhwang.autoqqpet.CMD"
        private const val STALE_SEC = 180   // QQ 侧每 60s 一帧心跳，超 3 分钟无心跳视为进程没了
        /** 排定的唤醒过期多久仍没跑就算“被 Doze 吞了”（旧版 180s；10-15 停摆 12–16 分钟，缩到 90s 尽早补）。 */
        private const val OVERDUE_SEC = 90
        const val ACTION_CHECK = "io.github.juwanhwang.autoqqpet.WATCHDOG_CHECK"
        const val ACTION_RP_KEEPALIVE = "io.github.juwanhwang.autoqqpet.RP_KEEPALIVE"
        private const val RP_KEEPALIVE_REQ_CODE = 32
        private const val REVIVE_COOLDOWN_MS = 90_000L   // 补发指令的节流，别每 15s 一次
        private const val SILENT_RETRY_MS = 45_000L      // 静默唤醒的起始间隔，也是“给它多久回应”的等待窗口
        private const val MAX_SILENT_RETRY_MS = 30 * 60_000L   // 退避封顶
        /** 放在进程级：服务被系统重建时不会把同一次事故再提醒一遍。 */
        @Volatile private var incidentAlerted = false
        /** 当前活跃的服务实例：收到状态更新时立即刷新常驻通知，不等 15 秒轮询。 */
        @Volatile private var active: KeepAliveService? = null

        data class NotificationCopy(
            val title: String,
            val text: String,
            val statusLine: String,
            val bigText: String,
        )

        /** 是否启用了自动抢红包的「息屏长连接保活」。 */
        fun shouldKeepAliveForRedPacket(ctx: Context): Boolean {
            val sp = ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
            return sp.getBoolean(SettingKeys.RED_PACKET_ON.key, false) &&
                sp.getBoolean(SettingKeys.RED_PACKET_KEEPALIVE_ON.key, false)
        }

        /** 读取自动抢红包息屏保活间隔（分钟，1..15）。 */
        fun redPacketKeepAliveIntervalMin(ctx: Context): Int {
            val sp = ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
            return sp.getInt(
                SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN.key,
                io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy.KEEPALIVE_DEFAULT_INTERVAL_MIN,
            ).coerceIn(
                io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy.KEEPALIVE_MIN_INTERVAL_MIN,
                io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy.KEEPALIVE_MAX_INTERVAL_MIN,
            )
        }

        /** 常驻通知文案拼装（纯函数，单测直接验证）：掉线停机时标题与正文同步切换，屏蔽内部 storyId/UUID 原始串。 */
        internal fun formatNotification(
            autoOn: Boolean,
            offlineStopped: Boolean,
            state: String,
            healthy: Boolean,
            hbSec: Long,
            wakeSec: Long,
            snapshotJson: String = "",
            nowMs: Long = System.currentTimeMillis(),
            isCloneSpace: Boolean = false,
            redPacketKeepAliveMin: Int = 0,
        ): NotificationCopy {
            val brand = if (isCloneSpace) "QQ 宠物托管(分身)" else "QQ 宠物托管"
            if (offlineStopped) {
                return NotificationCopy(
                    title = "$brand · 已停止",
                    text = TickStatus.OFFLINE_STOP_TEXT,
                    statusLine = "已停止 · 请检查 QQ 在线状态",
                    bigText = TickStatus.OFFLINE_STOP_TEXT,
                )
            }
            if (!autoOn && redPacketKeepAliveMin > 0) {
                val line = "后台/息屏每 ${redPacketKeepAliveMin} 分钟静默维护 QQ 长连接（宠物托管已暂停）"
                return NotificationCopy(
                    title = "Autoqqpet · 红包保活中",
                    text = line,
                    statusLine = "自动抢红包后台与息屏保活运行中",
                    bigText = line,
                )
            }
            val parsedSnap = snapshotJson.takeIf { it.isNotBlank() }?.let {
                runCatching { org.json.JSONObject(it) }.getOrNull()
            }
            val modeSuffix = if (autoOn) {
                modeLabelFromSnapshot(parsedSnap)?.let { " · $it" }.orEmpty()
            } else ""
            val readableState = humanizeNotificationState(state, parsedSnap, nowMs)
            val wakeText = if (wakeSec < 0) "无排程" else "下次唤醒 ${formatDurationShort(wakeSec)}后"
            val hbText = if (hbSec < 0) "无心跳" else "心跳 ${formatDurationShort(hbSec)}前 · $wakeText"
            val statusLine = if (healthy) "正常 · $hbText" else "可能已停 · $hbText · 点按恢复"
            return NotificationCopy(
                title = "$brand · ${if (autoOn) "运行中" else "已暂停"}$modeSuffix",
                text = readableState,
                statusLine = statusLine,
                bigText = "$readableState\n$statusLine",
            )
        }

        internal fun formatDurationShort(seconds: Long): String {
            val s = seconds.coerceAtLeast(0L)
            if (s < 60L) return "${s}秒"
            val min = s / 60L
            val remS = s % 60L
            if (min < 60L) return if (remS == 0L) "${min}分" else "${min}分${remS}秒"
            val hr = min / 60L
            val remM = min % 60L
            return if (remM == 0L) "${hr}小时" else "${hr}小时${remM}分"
        }

        private fun modeLabelFromSnapshot(snap: org.json.JSONObject?): String? {
            val mode = snap?.optJSONObject("config")?.optString("mode").orEmpty()
            return when (mode) {
                "preset" -> "最优排班"
                "auto" -> "最优调度"
                "career" -> "开职业"
                "rank" -> "冲榜"
                "card" -> "纪念册"
                "only" -> "只冒险"
                "custom" -> "排班"
                "mix" -> "学习优先"
                "work" -> "打工优先"
                else -> null
            }
        }

        private fun doingLabelForKind(kind: String, storyId: String = ""): String = when {
            kind == "study" || storyId.startsWith("6100_") -> "正在上课"
            kind == "work" || storyId.startsWith("6400_") || storyId.startsWith("6500_") -> "正在打工"
            kind == "adventure" || storyId.startsWith("6700_") -> "正在冒险"
            kind == "pk" || storyId.startsWith("6900_") -> "正在 PK"
            kind == "care" -> "正在照顾"
            else -> "任务进行中"
        }

        private val BUSY_RE = Regex("""^busy:([^\s]+)(?:\s+剩\s*(\d+)s)?(?:\s*（([^）]+)）)?""")
        private val STARTED_RE = Regex("""^started:([a-z]+):(.+)$""")

        internal fun humanizeNotificationState(
            rawState: String,
            snap: org.json.JSONObject? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): String {
            val trimmed = rawState.trim()
            val task = snap?.optJSONObject("task")
            if (task != null) {
                val storyId = task.optString("story_id")
                val kind = task.optString("kind")
                val name = task.optString("name").trim()
                val endsAt = task.optLong("ends_at", 0L)
                val remSec = if (endsAt > nowMs) ((endsAt - nowMs) / 1000L).coerceAtLeast(0L)
                else task.optLong("remaining_sec", -1L)
                if (remSec > 0L || (storyId.isNotEmpty() && trimmed.startsWith("busy:"))) {
                    val parts = ArrayList<String>(3)
                    parts += doingLabelForKind(kind, storyId)
                    if (name.isNotEmpty()) parts += name
                    if (remSec > 0L) parts += "剩 ${formatDurationShort(remSec)}"
                    val hint = BUSY_RE.find(trimmed)?.groupValues?.getOrNull(3)?.trim().orEmpty()
                    val cleanHint = hint.takeIf { it.isNotEmpty() && !it.contains("复查") }
                    return parts.joinToString(" · ") + if (cleanHint != null) "（$cleanHint）" else ""
                }
            }

            BUSY_RE.find(trimmed)?.let { m ->
                val sid = m.groupValues[1]
                val remSec = m.groupValues[2].toLongOrNull() ?: -1L
                val hint = m.groupValues[3].trim().takeIf { it.isNotEmpty() && !it.contains("复查") }
                val parts = ArrayList<String>(2)
                parts += doingLabelForKind("", sid)
                if (remSec > 0L) parts += "剩 ${formatDurationShort(remSec)}"
                return parts.joinToString(" · ") + if (hint != null) "（$hint）" else ""
            }

            STARTED_RE.find(trimmed)?.let { m ->
                val kind = m.groupValues[1]
                val detail = m.groupValues[2].trim()
                val verb = doingLabelForKind(kind)
                return if (detail.isNotEmpty()) "$verb · $detail" else verb
            }

            val activityText = snap?.optJSONObject("activity")?.optString("text").orEmpty().trim()
            val looksInternal = trimmed.isEmpty() ||
                trimmed.startsWith("idle") ||
                trimmed.startsWith("care:") ||
                trimmed.startsWith("recalled:") ||
                trimmed.startsWith("recall-wait:") ||
                trimmed.startsWith("settled:") ||
                trimmed.startsWith("career-") ||
                trimmed.startsWith("rank-") ||
                trimmed.contains("_")
            if (looksInternal && activityText.isNotEmpty() && !activityText.startsWith("busy:")) {
                return activityText
            }
            return when {
                trimmed.isEmpty() -> "空闲待命"
                trimmed.startsWith("idle") -> "空闲待命"
                trimmed.startsWith("care:") -> "正在照顾宠物"
                trimmed.startsWith("recalled:") || trimmed.startsWith("recall-wait:") -> "正在召回任务"
                trimmed.startsWith("settled:") -> "任务已结算，准备下一轮"
                trimmed.startsWith("career-waiting-manual:") -> "开职业 · 等待手动解锁"
                trimmed.startsWith("career-unlock") -> "开职业 · 正在处理解锁"
                trimmed.startsWith("career-") -> "开职业运行中"
                trimmed.startsWith("rank-") -> "冲榜模式运行中"
                trimmed.startsWith("card-") -> "纪念册收集中"
                else -> trimmed
            }
        }

        /** 从快照 JSON 中提取开职业或冲榜提醒（`career_done` / `rank_done`）的 `(at, text)`；没有返回 null。纯函数，单测覆盖。 */
        internal fun extractCareerAlert(snapshotJson: String): Pair<Long, String>? {
            if (snapshotJson.isBlank()) return null
            val alerts = runCatching { org.json.JSONObject(snapshotJson).optJSONArray("alerts") }.getOrNull() ?: return null
            for (i in 0 until alerts.length()) {
                val o = alerts.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id == Alerts.CAREER_DONE || id == Alerts.RANK_DONE || id == Alerts.CARD_DONE) {
                    val raw = o.optString("text")
                    val text = if (id == Alerts.CAREER_DONE) RichText.careerMessage(raw) else raw.trim()
                    if (text.isNotBlank()) return o.optLong("at", 0L) to text
                }
            }
            return null
        }

        /** 根据开职业或冲榜提醒文案选择合适的系统通知标题。 */
        internal fun careerNotificationTitle(text: String): String = when {
            text.contains("定榜") && text.contains("自动切换") -> "冲榜已定榜 · 已自动切换模式"
            text.contains("定榜") -> "本周冲榜已定榜"
            (text.contains("纪念册") || text.contains("纪念卡")) && text.contains("自动切换") -> "纪念册已集齐 · 已自动切换模式"
            text.contains("纪念册") || text.contains("纪念卡") -> "成长纪念册已集齐"
            text.contains("冲榜") && text.contains("金币不足") -> "冲榜金币不足，请补充"
            text.contains("自动切换") -> "开职业完成 · 已自动切换模式"
            text.contains("被拒") || text.contains("拒绝") -> "职业自动解锁受阻"
            text.contains("仅提醒") || text.contains("已全部解锁") || text.contains("万象宗师已解锁") -> "开职业目标已达成"
            text.contains("手动解锁") || text.contains("等待解锁") -> "开职业等待手动解锁"
            text.contains("上限") -> "职业自动解锁受上限暂停"
            else -> "开职业进度提醒"
        }

        fun start(ctx: Context) {
            val i = Intent(ctx, KeepAliveService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (e: IllegalStateException) {
                // Android 12+ 在后台广播(StatusReceiver 心跳)里调 startForegroundService 会抛
                // ForegroundServiceStartNotAllowedException(ISAE 子类)。服务的正当拉起入口是
                // MainActivity(前台)与 BootReceiver(开机/更新, 系统豁免)，此处仅尽力而为，忽略以免崩掉进程。
            }
        }

        fun refresh(ctx: Context) {
            val service = active
            if (service != null) {
                service.handler.post { service.updateNotification() }
            } else {
                // 暂停托管时可能没有前台服务，配置变更后的首帧仍需撤下旧的职业提醒。
                val snapshot = StatusStore.snapshotJson
                if (snapshot.isNotBlank() && extractCareerAlert(snapshot) == null) {
                    clearCareerNotification(ctx, ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                }
            }
            ctx.sendBroadcast(Intent(ACTION_REFRESH).setPackage(ctx.packageName))
        }

        private fun clearCareerNotification(ctx: Context, nm: NotificationManager) {
            nm.cancel(CAREER_NOTIF_ID)
            val prefs = ctx.getSharedPreferences(CAREER_NOTIF_PREFS, Context.MODE_PRIVATE)
            if (prefs.contains(CAREER_POSTED)) prefs.edit().remove(CAREER_POSTED).apply()
        }
    }

    private lateinit var wakeLock: PowerManager.WakeLock
    private val handler = Handler(Looper.getMainLooper())
    private var lastReviveAt = 0L
    private var lastSilentWakeAt = 0L
    private var lastRpKeepAliveAt = 0L
    private var lastRpKeepAliveArmedIntervalMin = 0
    private var lastRpKeepAliveNextAtMs = 0L
    private var reviveAttempts = 0
    /**
     * 本次“出事”是否已经发过红色提醒。**一次事故只发一次**：用户划掉就是看到了，不再重发；
     * 只有循环真正恢复健康（[loopHealthy]）才清零，下次再出事才会再提醒。
     * 修 2026-10-14 用户反馈：QQ 退出登录/不在线时，“连不上”通知隔一会就弹一次。
     */
    private var alertRaisedThisIncident: Boolean
        get() = incidentAlerted
        set(v) { incidentAlerted = v }

    /**
     * 静默唤醒的退避间隔：45s → 90s → 3min → 6min → … 封顶 30min。
     * QQ 退出登录时唤多少次都没用，每 45s 唤一次只会白耗电、刷日志。
     */
    private fun silentRetryMs(): Long {
        val shift = (reviveAttempts - 1).coerceIn(0, 6)
        return (SILENT_RETRY_MS shl shift).coerceAtMost(MAX_SILENT_RETRY_MS)
    }
    private var lastReminder = ""
    private val ticker = object : Runnable {
        override fun run() {
            updateNotification()
            watchdog()
            handler.postDelayed(this, 15_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        active = this
        val sp = getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        if (!StatusStore.offlineStopped && sp.getBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, false)) {
            StatusStore.offlineStopped = true
        }
        createChannel()
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoqqpet:keepalive")
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(10 * 60 * 1000L /*10min cap, 循环续期*/)
        startForeground(NOTIF_ID, build("启动中…", false))
        handler.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wakeLock.let { if (!it.isHeld) it.acquire(10 * 60 * 1000L) }
        val fromRpAlarm = intent?.action == ACTION_RP_KEEPALIVE
        updateNotification(skipRpKeepAlive = fromRpAlarm)
        // 模块侧兜底闹钟到点：Doze 下 Handler 可能没走，这里补跑一次看门狗（只会补发 tick，不碰界面）
        if (intent?.action == ACTION_CHECK) runCatching { watchdog() }
        if (fromRpAlarm) runCatching { runRedPacketKeepAliveTick(fromAlarm = true) }
        return START_STICKY
    }

    private fun isScreenInteractive(): Boolean = runCatching {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) pm.isInteractive
        else @Suppress("DEPRECATION") pm.isScreenOn
    }.getOrDefault(true)

    private var lastRpKeepAliveLogAt = 0L
    private var lastRpKeepAliveLogScreenOn: Boolean? = null
    private val rpWakeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "Autoqqpet-RpKeepAlive").apply { isDaemon = true }
    }

    private fun rpKeepAlivePendingIntent(): PendingIntent =
        PendingIntent.getService(
            this,
            RP_KEEPALIVE_REQ_CODE,
            Intent(this, KeepAliveService::class.java).setAction(ACTION_RP_KEEPALIVE),
            PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable(),
        )

    private fun syncRedPacketKeepAliveAlarm(forceRearm: Boolean = false) {
        val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager ?: return
        if (!shouldKeepAliveForRedPacket(this)) {
            if (lastRpKeepAliveArmedIntervalMin != 0) {
                runCatching { am.cancel(rpKeepAlivePendingIntent()) }
                lastRpKeepAliveArmedIntervalMin = 0
                lastRpKeepAliveNextAtMs = 0L
            }
            return
        }
        val intervalMin = redPacketKeepAliveIntervalMin(this)
        val now = System.currentTimeMillis()
        val overdue = lastRpKeepAliveNextAtMs <= 0L || now > lastRpKeepAliveNextAtMs + 30_000L
        if (!forceRearm && !overdue && lastRpKeepAliveArmedIntervalMin == intervalMin) return
        lastRpKeepAliveArmedIntervalMin = intervalMin
        val triggerAt = now + intervalMin * 60_000L
        lastRpKeepAliveNextAtMs = triggerAt
        val pi = rpKeepAlivePendingIntent()
        runCatching {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        }.onFailure { PLog.w(TAG, "后台/息屏长连接保活闹钟排程失败：${it.message}") }
    }

    private fun runRedPacketKeepAliveTick(fromAlarm: Boolean) {
        val sp = getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        if (sp.getBoolean(SettingKeys.RED_PACKET_ON.key, false) &&
            sp.getBoolean(SettingKeys.RED_PACKET_PUSH_WAKE_ON.key, false)
        ) {
            RedPacketPushListenerService.ensureBound(this)
        }
        if (!shouldKeepAliveForRedPacket(this)) {
            syncRedPacketKeepAliveAlarm()
            return
        }
        val intervalMin = redPacketKeepAliveIntervalMin(this)
        val intervalMs = intervalMin * 60_000L
        val now = System.currentTimeMillis()
        if (fromAlarm) syncRedPacketKeepAliveAlarm(forceRearm = true)
        else syncRedPacketKeepAliveAlarm(forceRearm = false)
        // 亮屏退后台（切到其他 App 时系统/墓碑同样会冻结 QQ）与息屏均按设定间隔静默维护连接活跃
        if (now - lastRpKeepAliveAt < (intervalMs - 10_000L).coerceAtLeast(30_000L)) return
        lastRpKeepAliveAt = now
        if (!wakeLock.isHeld) wakeLock.acquire(10 * 60 * 1000L)
        val screenOn = isScreenInteractive()
        val screenTag = if (screenOn) "亮屏" else "熄屏"
        val shouldLog = lastRpKeepAliveLogScreenOn != screenOn || now - lastRpKeepAliveLogAt >= 5L * 60_000L
        if (shouldLog) {
            lastRpKeepAliveLogAt = now
            lastRpKeepAliveLogScreenOn = screenOn
        }
        val appCtx = applicationContext
        val stepLock = runCatching {
            (appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoqqpet:rp_keepalive_send")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(15_000L)
                }
        }.getOrNull()
        // 串行先查 OpenApiProvider 解除 QQ 墓碑/冻结，再下发探测广播，避免冻结态下广播先到先丢
        rpWakeExecutor.execute {
            try {
                val woke = runCatching {
                    appCtx.contentResolver.query(Uri.parse("content://$QQ.openapi.provider"), null, null, null)?.close()
                    true
                }.getOrDefault(false)
                if (woke) {
                    runCatching { Thread.sleep(150L) }
                }
                appCtx.sendBroadcast(
                    Intent(ACTION_CMD)
                        .setPackage(QQ)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra("action", "red_packet_keepalive")
                        .putExtra("src", if (fromAlarm) "app_alarm" else "app_tick"),
                )
                if (shouldLog) {
                    runCatching {
                        io.github.juwanhwang.autoqqpet.store.Store.appendRedPacketLog(
                            appCtx,
                            io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.CAT_WAKE,
                            "🔋 后台/息屏保活已发送静默探测（${screenTag}·每 ${intervalMin} 分钟·provider=${if (woke) "ok" else "fail"}）",
                            io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.SRC_APP,
                        )
                    }
                }
                PLog.d(TAG, "🔋 后台/息屏长连接保活：已串行解冻 QQ(provider=$woke) 并发送探测（${screenTag}·间隔 ${intervalMin} 分钟）")
            } catch (t: Throwable) {
                PLog.w(TAG, "后台/息屏保活探测发送失败：${t.message}")
            } finally {
                runCatching { if (stepLock != null && stepLock.isHeld) stepLock.release() }
            }
        }
    }

    /**
     * 模块侧兜底闹钟（A）：在 QQ 排的下次唤醒之后 [OVERDUE_SEC] 秒醒一次做看门狗检查。
     * 用不需要权限的 setAndAllowWhileIdle（Doze 下也会放行，只是不精确）；同一个 PendingIntent 每次替换，不堆积。
     * QQ 自己的闹钟准点时这次检查什么都不做（循环健康）。
     */
    private fun armOverdueCheck() {
        val next = StatusStore.nextWakeAt
        val now = System.currentTimeMillis()
        if (!StatusStore.autoOn || next <= 0L) return
        val at = maxOf(next + OVERDUE_SEC * 1000L, now + 60_000L)
        if (at == lastCheckArmedAt) return
        lastCheckArmedAt = at
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val pi = PendingIntent.getService(this, 31, Intent(this, KeepAliveService::class.java).setAction(ACTION_CHECK),
                PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable())
            am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi)
        }.onFailure { PLog.w(TAG, "兜底检查闹钟排程失败：${it.message}") }
    }
    private var lastCheckArmedAt = 0L

    override fun onDestroy() {
        if (active === this) active = null
        handler.removeCallbacks(ticker)
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            am?.cancel(rpKeepAlivePendingIntent())
        }
        lastRpKeepAliveArmedIntervalMin = 0
        lastRpKeepAliveNextAtMs = 0L
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification(skipRpKeepAlive: Boolean = false) {
        if (!wakeLock.isHeld) wakeLock.acquire(10 * 60 * 1000L)
        armOverdueCheck()
        if (!skipRpKeepAlive) runRedPacketKeepAliveTick(fromAlarm = false)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ok = loopHealthy()
        nm.notify(NOTIF_ID, build(StatusStore.status, ok))
        if (ok || StatusStore.offlineStopped) nm.cancel(ALERT_NOTIF_ID)   // 已接回循环或已明确掉线停机时，不叠加重复红色提醒
        syncReminder(nm)
        syncSparkAlerts(nm)
        syncCareerAlert(nm)
    }

    /** 每条火花提醒上次发出的文本与日号（一天只响一次；同文本不重发；划掉后当天不再推）。 */
    private val sparkPosted = HashMap<Int, Pair<String, Long>>()

    /**
     * 火花两种提醒走各自渠道：`spark_tonight`（今晚熄灭）与 `spark`（快清零）。来源是 QQ 侧快照的 `alerts`；
     * 槽里没有了就撤通知（互踩完 / 过午夜）。一天之内：第一次发出会响；之后文本变化只在通知仍挂着时静默更新。
     */
    private fun syncSparkAlerts(nm: NotificationManager) {
        val alerts = runCatching { org.json.JSONObject(StatusStore.snapshotJson).optJSONArray("alerts") }.getOrNull()
        val texts = HashMap<String, String>()
        if (alerts != null) for (i in 0 until alerts.length()) {
            val o = alerts.optJSONObject(i) ?: continue
            texts[o.optString("id")] = o.optString("text")
        }
        postSpark(nm, SPARK_TONIGHT_NOTIF_ID, SPARK_TONIGHT_CHANNEL_ID, "火花今晚会熄灭", texts["spark_tonight"])
        postSpark(nm, SPARK_CLEAR_NOTIF_ID, SPARK_CLEAR_CHANNEL_ID, "火花快要清零了", texts["spark"])
    }

    /** 同步开职业提醒（`career_done`）：按 `(at, text)` 去重，不随心跳反复打扰；提醒撤掉后同步撤通知。 */
    private fun syncCareerAlert(nm: NotificationManager) {
        val snapshot = StatusStore.snapshotJson
        if (snapshot.isBlank()) return // 进程重建后首帧未到，保留去重记录
        val alert = extractCareerAlert(snapshot)
        if (alert == null) {
            clearCareerNotification(this, nm)
            return
        }
        val (at, text) = alert
        val key = "$at|$text"
        val prefs = getSharedPreferences(CAREER_NOTIF_PREFS, Context.MODE_PRIVATE)
        if (key == prefs.getString(CAREER_POSTED, null)) return
        val title = careerNotificationTitle(text)
        val launch = tapLaunchIntent()
        val pi = launch?.let {
            PendingIntent.getActivity(this, CAREER_NOTIF_ID, it, PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable())
        }
        nm.notify(
            CAREER_NOTIF_ID,
            NotificationCompat.Builder(this, CAREER_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .apply { if (pi != null) setContentIntent(pi) }
                .build(),
        )
        prefs.edit().putString(CAREER_POSTED, key).apply()
    }

    private fun postSpark(nm: NotificationManager, id: Int, channel: String, title: String, text: String?) {
        if (text.isNullOrBlank()) { nm.cancel(id); return }
        val day = System.currentTimeMillis() / 86_400_000L
        val last = sparkPosted[id]
        if (last != null && last.first == text) return
        val showing = runCatching { nm.activeNotifications.any { it.id == id } }.getOrDefault(false)
        if (last != null && last.second == day && !showing) return   // 今天已经响过且被划掉了：不再推
        sparkPosted[id] = text to day
        val launch = tapLaunchIntent()
        val pi = launch?.let { PendingIntent.getActivity(this, id, it, PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable()) }
        nm.notify(
            id,
            NotificationCompat.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .apply { if (pi != null) setContentIntent(pi) }
                .build(),
        )
    }

    /** 同步“需用户动手”的提醒（如被好友雇佣该召回了）：有文本就挂通知，没文本就收掉。 */
    private fun syncReminder(nm: NotificationManager) {
        val text = StatusStore.alertText
        if (text.isEmpty()) {
            if (lastReminder.isNotEmpty() || runCatching { nm.activeNotifications.any { it.id == REMINDER_NOTIF_ID } }.getOrDefault(false)) {
                nm.cancel(REMINDER_NOTIF_ID)
            }
            lastReminder = ""
            return
        }
        // 文本没变就不重发：高优先级通道每 15 秒重发会被部分 ROM 反复响铃/置顶
        if (text == lastReminder) return
        lastReminder = text
        val launch = tapLaunchIntent()
        val pi = launch?.let {
            PendingIntent.getActivity(this, 22, it, PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable())
        }
        // 标题跟着内容走：这个通道既报“疑似被雇佣”，也报“今日疲劳”，不能一律写成被雇佣
        val title = when {
            text.contains("雇佣") -> "疑似被好友雇佣，该去召回了"
            text.contains("疲劳") -> "宠物今天疲劳了"
            else -> "Autoqqpet 提醒"
        }
        nm.notify(
            REMINDER_NOTIF_ID,
            NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$text\n点本通知打开${tapTargetName()}。"))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setOngoing(false)
                .apply { if (pi != null) setContentIntent(pi) }
                .build(),
        )
    }

    /**
     * 循环健康判据（两个都得成立）：
     *  1) 心跳新鲜 → QQ 进程还活着（auto 开着时每 60s 一帧，与任务长短无关）；
     *  2) 状态机手上有未到期的唤醒计划（给 3 分钟 Doze 余量）→ 它还会自己醒回来。
     * 只看心跳新旧不够：30 分钟的课期间本来就有心跳空白；而 2026-10-09 05:18 那次是 QQ 好好活着
     * 但 tick 走完没排下次唤醒，循环已经死了，得靠第 2 条才能看出来。
     */
    private fun loopHealthy(): Boolean =
        StatusStore.sinceHeartbeatSec() in 0 until STALE_SEC && StatusStore.untilWakeSec() > -OVERDUE_SEC &&
            StatusStore.netBadSec() == 0L

    /**
     * 静默唤醒 QQ：查一下 QQ 导出的 OpenApiProvider 只会把主进程拽起来，不弹任何界面。
     * 真机取证（2026-10-09 23:14）：这样起来的进程里模块照常加载、只读探针能收发协议、续跑 tick 能开任务，
     * 而窗口焦点全程不是 QQ。先试它，别一上来就抢用户前台。
     * provider 初始化可能要同步等 QQ 冷启动数秒，所以丢到子线程做，不堵服务主线程。
     * 补发的 auto 广播可能比进程就绪更早到（动态接收器还未注册）而丢失；不影响：
     * QQ 启动时发现自动模式开着会自己“♻️ 续跑 tick”接回循环（已真机验）。
     */
    private fun wakeQqSilently() {
        Thread {
            val ok = runCatching {
                contentResolver.query(Uri.parse("content://$QQ.openapi.provider"), null, null, null)?.close()
                true
            }.getOrElse {
                PLog.w(TAG, "🌙 静默唤醒 QQ 失败: ${it.message?.take(70)}")
                false
            }
            PLog.i(TAG, "🌙 静默唤醒 QQ（查 provider 只唤进程）→ $ok")
        }.apply { name = "Autoqqpet-WakeQq"; isDaemon = true; start() }
    }

    /**
     * 看门狗：auto 开着但循环不健康 → **只做不打扰用户的动作**。
     *
     * 用户 2026-10-13 定死：**任何时候都不允许把 QQ 拉到前台抢用户屏幕**，所以原先
     * “静默唤不回 → 退化为抢前台”那一整段已删除（连 `startActivity` 路径一并抽掉）。
     * 剩下的救活手段只有两种：静默唤进程（查 provider）、补发 auto 广播；实在需要人动手时只发通知。
     */
    private fun watchdog() {
        val sp = getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        if (StatusStore.offlineStopped || sp.getBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, false)) {
            StatusStore.offlineStopped = true
            StatusStore.autoOn = false
            return
        }
        // auto_on 的真值在 QQ 进程自己的数据目录里（autoqqpet_settings），本进程读不到；
        // 只看 StatusReceiver 每帧镜像回来的这份 + UI 本地记忆。曾在这里读到默认 false，导致看门狗从未触发过。
        val auto = sp.getBoolean(ModulePrefs.KEY_AUTO_ON, false) || StatusStore.autoOn
        StatusStore.autoOn = auto
        if (!auto) return
        if (loopHealthy()) {
            reviveAttempts = 0
            alertRaisedThisIncident = false
            // 循环一恢复就撤销那条红色提醒：它只该在真需要人动手时挂着
            cancelAlertIfShowing()
            return
        }
        val now = System.currentTimeMillis()
        val attr = sp.getString(ModulePrefs.KEY_ATTR, "力量") ?: "力量"
        val since = StatusStore.sinceHeartbeatSec()
        val untilWake = StatusStore.untilWakeSec()
        val netBadSec = StatusStore.netBadSec()
        val hbStale = since !in 0 until STALE_SEC
        val why = "心跳=${if (since < 0) "无" else "${since}s"} 下次唤醒=${if (untilWake < 0) "无/已过期" else "${untilWake}s后"}" +
            (if (netBadSec > 0) " 连续超时=${netBadSec}s前起" else "")
        if (hbStale) {
            // 心跳断了才需要唤进程；每 SILENT_RETRY_MS 一次，节流内不重复动作
            if (now - lastSilentWakeAt < silentRetryMs()) return
            lastSilentWakeAt = now
            reviveAttempts++
            wakeQqSilently()
            sendBroadcast(Intent(ACTION_CMD).setPackage(QQ).putExtra("action", "auto").putExtra("attr", attr).putExtra("src", "watchdog"))
            StatusStore.note("看门狗：已静默唤醒 QQ 并补发auto")
            PLog.w(TAG, "🚨 看门狗触发（$why）→ 静默唤进程 + 补发auto（第 $reviveAttempts 次，下次间隔 ${silentRetryMs() / 1000}s）")
            // 静默唤了好几轮仍无心跳：只发通知让用户自己点，绝不抢前台
            if (reviveAttempts >= 3) raiseAlert(why, since < 0, false)
            return
        }
        if (netBadSec > 0) {
            // 状态机自己已经排了退避重试且还没过期：不再叠加静默唤醒和补发 tick，避免在 QQ 掉线/风控边缘放大请求。
            if (untilWake > -OVERDUE_SEC) return
            if (now - lastSilentWakeAt < silentRetryMs()) return
            lastSilentWakeAt = now
            reviveAttempts++
            wakeQqSilently()
            nudgeTick()
            StatusStore.note("看门狗：请求连续超时，已静默唤进程 + 补一轮")
            PLog.w(TAG, "📵 看门狗触发（$why）→ 静默唤进程 + 补一轮 tick（第 $reviveAttempts 次，下次间隔 ${silentRetryMs() / 1000}s）")
            // 连不上持续 10 分钟以上才算“需要人动手”（这种多半要用户自己在 QQ 里重连/重登）
            if (netBadSec > 600) raiseAlert(why, false, true)
            return
        }
        // 心跳新鲜但手上没排下次唤醒 = 状态机停摆；QQ 好好活着，补发一条广播即可，不动界面
        if (now - lastReviveAt < REVIVE_COOLDOWN_MS) return
        lastReviveAt = now
        nudgeTick()
        StatusStore.note("看门狗：唤醒过期未跑，已补一轮")
        PLog.w(TAG, "🚨 看门狗触发（$why）→ 补一轮 tick（src=watchdog）")
    }

    /**
     * 进程活着时只补一轮 tick（src=watchdog），**不发 auto**：auto 会重建 runner、与状态机自己的闹钟同秒各跑一轮（D2）。
     * QQ 侧 TickDriver 对 watchdog 来源再判一次：状态机还排着未到期的唤醒就不跑。
     */
    private fun nudgeTick() {
        sendBroadcast(Intent(ACTION_CMD).setPackage(QQ).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("action", "tick").putExtra("src", "watchdog"))
    }

    /**
     * 需要人动手时的红色提醒（**只发通知，绝不自己拉前台**）。【说实话】：本进程无权限确认 QQ 进程存在与否，
     * 所以只能根据“心跳从未回过”还是“心跳中途断了”分情况给结论：
     *  - 从未回过：本质上是模块没注入到 QQ（框架未启用/作用域未勾，或 QQ 升级后不适配）；
     *  - 连不上（心跳正常但请求全超时）：多半要用户自己在 QQ 里重连/重新登录；
     *  - 其他：按“QQ 被系统冻住、静默唤不回来”写。
     */
    private fun raiseAlert(why: String, neverHeartbeat: Boolean, netBad: Boolean) {
        // 一次事故只提醒一次（用户划掉也不再补发），恢复健康后才重新武装
        if (alertRaisedThisIncident) return
        alertRaisedThisIncident = true
        alertShown = true
        val launch = tapLaunchIntent()
        val tapQi = launch?.let {
            PendingIntent.getActivity(this, 20, it, PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable())
        }
        val tapName = tapTargetName()
        val (title, text, big) = if (neverHeartbeat) {
            Triple(
                "QQ 里没有本模块的心跳",
                "一次心跳都没收到。QQ 可能好好在跑，只是模块没加载进去。",
                "一次心跳都没收到。\n\n这不等于 QQ 没在跑——只是模块没进到它进程里。\n" +
                    "依次检查：\n" +
                    "① 框架里确认 Autoqqpet 已启用，且作用域勾了 QQ（装新版 APK 后作用域容易被清）；\n" +
                    "② 彻底关掉 QQ 再打开一次；\n" +
                    "③ 刚升级过手机 QQ 的话，可能等模块适配（项目主页 Issues 有进展）。\n\n" +
                    "点本通知打开$tapName；心跳一恢复提醒自动消失。",
            )
        } else if (netBad) {
            Triple(
                "QQ 连不上宠物服务器",
                "可能是 QQ 退出登录了或网络断了。打开 QQ 登录后会自动接着干，这条提醒不会再重复弹。",
                "进程没死，但所有宠物协议请求都超时（已持续 10 分钟以上）。\n" +
                    "这类情况多半需要你在 QQ 里手动重连或重新登录。\n" +
                    "本模块不会自动把 QQ 拉到前台（不会抢你屏幕），只会越来越慢地在后台重试（最长 30 分钟一次）。\n" +
                    "这次故障只提醒这一次；恢复后再出问题才会再提醒。\n\n诊断：$why",
            )
        } else {
            Triple(
                "唤不回 QQ，需要你动一下",
                "多次静默尝试仍无心跳 → 点本通知打开$tapName，程序会自动接回。",
                "多次静默尝试仍未拿到心跳（本模块不会自己把 QQ 拉到前台）。\n" +
                    "点本通知打开$tapName 即自动接回；心跳一恢复这条提醒会自动消失。\n\n诊断：$why",
            )
        }
        val b = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(big))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setOngoing(false)
        if (tapQi != null) b.setContentIntent(tapQi)
        // 不再挂“去开启悬浮窗”这个动作：本模块已取消前台拉起路径，要用户动手的提醒只能由他自己点通知。
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ALERT_NOTIF_ID, b.build())
    }

    private fun build(state: String, healthy: Boolean): Notification {
        val copy = formatNotification(
            autoOn = StatusStore.autoOn,
            offlineStopped = StatusStore.offlineStopped,
            state = state,
            healthy = healthy,
            hbSec = StatusStore.sinceHeartbeatSec(),
            wakeSec = StatusStore.untilWakeSec(),
            snapshotJson = StatusStore.snapshotJson,
            isCloneSpace = io.github.juwanhwang.autoqqpet.store.UserSpace.isCloneUser(),
            redPacketKeepAliveMin = if (shouldKeepAliveForRedPacket(this)) redPacketKeepAliveIntervalMin(this) else 0,
        )
        val launch = tapLaunchIntent()
        val pi = if (launch != null)
            PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable())
        else
            PendingIntent.getActivity(this, 0, Intent(), PendingIntent.FLAG_UPDATE_CURRENT or pendingFlagImmutable())
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(copy.title)
            .setContentText(copy.text)
            .setContentInfo(copy.statusLine)
            .setStyle(NotificationCompat.BigTextStyle().bigText(copy.bigText))
            .setOngoing(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
    }

    /** 「点通知打开」设置（notify_open）：true = 点通知打开模块主界面，false = 打开 QQ（默认，与旧行为相同）。 */
    private fun openModuleOnTap(): Boolean =
        SettingKeys.string(getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE), SettingKeys.NOTIFY_OPEN) == "app"

    /** 点通知时给正文文案用的目标名。 */
    private fun tapTargetName(): String = if (openModuleOnTap()) "模块" else "QQ"

    /** 点击通知要打开的应用的启动 Intent（按设置选；目标应用取不到时退回另一个）。 */
    private fun tapLaunchIntent(): Intent? =
        if (openModuleOnTap()) {
            packageManager.getLaunchIntentForPackage(packageName) ?: packageManager.getLaunchIntentForPackage(QQ)
        } else {
            packageManager.getLaunchIntentForPackage(QQ) ?: packageManager.getLaunchIntentForPackage(packageName)
        }

    private fun pendingFlagImmutable(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    /** 红色提醒是否正挂着（内存标志；重启进程后会丢，所以真撤销前还要查系统）。 */
    private var alertShown = false

    /**
     * 循环健康时把红色提醒撤销掉。用 activeNotifications 而不是只看内存标志：
     * 重装/重启后旧通知可能还挂在系统里（真机 2026-10-10 就是这么出现“一条说跑不了、一条说运行中”相互矛盾的）。
     */
    private fun cancelAlertIfShowing() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val showing = alertShown ||
            runCatching { nm.activeNotifications.any { it.id == ALERT_NOTIF_ID } }.getOrDefault(false)
        if (!showing) return
        alertShown = false
        runCatching { nm.cancel(ALERT_NOTIF_ID) }
        PLog.i(TAG, "✅ 心跳已恢复，自动撤销「需要动手」提醒")
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
                )
            }
            if (nm.getNotificationChannel(SPARK_TONIGHT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(SPARK_TONIGHT_CHANNEL_ID, "火花今晚熄灭提醒", NotificationManager.IMPORTANCE_DEFAULT))
            }
            if (nm.getNotificationChannel(SPARK_CLEAR_CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(SPARK_CLEAR_CHANNEL_ID, "火花快清零提醒", NotificationManager.IMPORTANCE_DEFAULT))
            }
            if (nm.getNotificationChannel(CAREER_CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CAREER_CHANNEL_ID, "开职业进度提醒", NotificationManager.IMPORTANCE_DEFAULT))
            }
            // 红色提醒通道：只在“拉不起 QQ”这类需要用户动手的情况下用
            if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(ALERT_CHANNEL_ID, "托管中断提醒", NotificationManager.IMPORTANCE_HIGH)
                )
            }
        }
    }
}

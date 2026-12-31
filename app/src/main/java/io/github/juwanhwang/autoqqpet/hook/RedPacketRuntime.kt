package io.github.juwanhwang.autoqqpet.hook

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketRecord
import io.github.juwanhwang.autoqqpet.pet.service.RedPacketApi
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * 特殊功能（非 QQ 宠物）：QQ 主进程自动抢红包运行时调度器。
 *
 * 完全独立于宠物托管开关（`auto_on`）：
 *  - 关闭 `red_packet_on` 时零监听、零开销；
 *  - 开启 `red_packet_on` 且 QQ 已登录时，通过零 Hook `IKernelMsgListener` 实时监听红包；
 *  - 按用户配置的黑白名单、跳过自己、口令开关、固定/随机延迟、抢到后延迟发感谢文案执行；
 *  - 同 `billNo` 严格去重，遇财付通风控/验证立即中止绝不绕过；
 *  - 每次拆包结果（抢到金额或未抢到/中止）落本地滚动缓冲并即时广播给模块主存持久化统计。
 */
object RedPacketRuntime {

    private const val TAG = "RedPacket"
    private const val SEEN_CAP = 256
    private const val LOCAL_PREFS = "autoqqpet_red_packet_records"
    private const val LOCAL_KEY = "records"
    private const val LOCAL_LOG_KEY = "runtime_logs"
    private const val LOCAL_LOG_CAP = RedPacketLogCodec.MAX_ENTRIES
    /** 红包雨并发保护：连续拆包发包最小间距，单包零额外等待。 */
    private const val GRAB_PACE_MIN_MS = 280L
    private const val GRAB_PACE_MAX_MS = 450L
    /** 实时监听连续风控熔断阈值与冷却时长（30 分钟）。 */
    private const val RISK_BREAKER_THRESHOLD = 2
    private const val RISK_COOLDOWN_MS = 30L * 60_000L
    /**
     * 熄屏拆包唤醒锁参数：收到红包瞬间在 `onRecvMsg` 同步持锁，覆盖「固定/随机延迟 + 发口令 + 双步拆包 + 可选感谢文案」，
     * 防止 QQ 释放推送短锁后 Android 立刻挂起 CPU 导致 `Thread.sleep(delayMs)` 冻结至亮屏。
     */
    private const val WAKE_LOCK_TAG = "autoqqpet:redpacket"
    private const val WAKE_BUFFER_MS = 35_000L
    private const val WAKE_MIN_MS = 30_000L
    private const val WAKE_MAX_MS = 120_000L
    private const val KEEPALIVE_WAKE_MS = 12_000L
    private const val KEEPALIVE_LOG_GAP_MS = 5L * 60_000L
    private const val KEEPALIVE_ALARM_REQ_CODE = 1045
    private const val PUSH_WAKE_LOCK_MS = 40_000L
    private const val PUSH_WAKE_WAIT_ONRECV_MS = 600L
    private const val PUSH_WAKE_RETRY1_WAIT_MS = 1_200L
    private const val PUSH_WAKE_RETRY2_WAIT_MS = 2_000L
    /** 推送唤醒查最近会话的窗口扩大至 24 小时，避免刚解冻时本地 recent 尚未刷新导致漏掉私聊或较久未发言的群。 */
    private const val PUSH_WAKE_RECENT_SEC = RedPacketPolicy.HISTORICAL_WINDOW_SEC
    private const val SKIP_LOG_CAP = 128

    private val lock = Any()
    private val recordLock = Any()
    private val runtimeLogLock = Any()
    private val grabPaceLock = Any()
    private val keepAliveAlarmLock = Any()
    private var lastGrabDispatchMs: Long = 0L
    @Volatile private var lastKeepAlivePingMs: Long = 0L
    @Volatile private var lastKeepAliveLogMs: Long = 0L
    @Volatile private var lastKeepAliveLogScreenOn: Boolean? = null
    @Volatile private var armedKeepAliveIntervalMin: Int = 0
    @Volatile private var armedKeepAliveAlarmClock: Boolean = false
    @Volatile private var armedKeepAliveNextAtMs: Long = 0L
    @Volatile private var lastKeepAliveAlarmKind: String = ""
    /** 当前账号监听首次绑定时刻（秒）；同号服务重建时保留原时刻，供延迟送达红包兜底放行而不误杀。 */
    @Volatile private var listenerBoundAtSec: Long = 0L
    private val pushWakeInFlight = AtomicBoolean(false)
    private val consecutiveRiskCount = AtomicInteger(0)
    @Volatile private var riskCooldownUntilMs: Long = 0L
    private val worker = Executors.newCachedThreadPool { r ->
        Thread(r, "Autoqqpet-RedPacket").apply { isDaemon = true }
    }
    private val seenBillNos: MutableSet<String> = Collections.synchronizedSet(
        Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>(SEEN_CAP, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > SEEN_CAP
        }),
    )
    private val seenSkipLogBillNos: MutableSet<String> = Collections.synchronizedSet(
        Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>(SKIP_LOG_CAP, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > SKIP_LOG_CAP
        }),
    )
    private val groupNameCache = ConcurrentHashMap<String, String>()
    private val friendNameCache = ConcurrentHashMap<String, String>()
    private val sweepRunning = AtomicBoolean(false)
    private val sweepCancel = AtomicBoolean(false)

    data class SweepProgress(
        val running: Boolean,
        val text: String,
        val scannedChats: Int = 0,
        val totalChats: Int = 0,
        val foundCount: Int = 0,
        val grabbedCount: Int = 0,
        val grabbedFen: Long = 0L,
        val missedCount: Int = 0,
    )

    @Volatile private var api: RedPacketApi? = null
    @Volatile private var handle: RedPacketApi.ListenerHandle? = null
    @Volatile private var boundUin: String = ""

    private fun readConfig(sp: SharedPreferences?): RedPacketPolicy.Config {
        if (sp == null) return RedPacketPolicy.Config()
        return RedPacketPolicy.Config(
            enabled = SettingKeys.bool(sp, SettingKeys.RED_PACKET_ON),
            listMode = RedPacketPolicy.ListMode.of(SettingKeys.string(sp, SettingKeys.RED_PACKET_LIST_MODE)),
            selectedGroups = RedPacketPolicy.parseIdCsv(SettingKeys.string(sp, SettingKeys.RED_PACKET_GROUPS)),
            selectedFriends = RedPacketPolicy.parseIdCsv(SettingKeys.string(sp, SettingKeys.RED_PACKET_FRIENDS)),
            skipSelf = SettingKeys.bool(sp, SettingKeys.RED_PACKET_SKIP_SELF),
            normalOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_NORMAL_ON),
            passwordOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_PASSWORD_ON),
            voiceOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_VOICE_ON),
            keywordFilterOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_KEYWORD_FILTER_ON),
            filterKeywords = RedPacketPolicy.parseKeywords(SettingKeys.string(sp, SettingKeys.RED_PACKET_FILTER_KEYWORDS)),
            notifyOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_NOTIFY_ON),
            delayMode = RedPacketPolicy.DelayMode.of(SettingKeys.string(sp, SettingKeys.RED_PACKET_DELAY_MODE)),
            delayFixedMs = SettingKeys.int(sp, SettingKeys.RED_PACKET_DELAY_FIXED_MS),
            delayMinMs = SettingKeys.int(sp, SettingKeys.RED_PACKET_DELAY_MIN_MS),
            delayMaxMs = SettingKeys.int(sp, SettingKeys.RED_PACKET_DELAY_MAX_MS),
            thanksOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_THANKS_ON),
            thanksDelaySec = SettingKeys.int(sp, SettingKeys.RED_PACKET_THANKS_DELAY_SEC),
            thanksText = SettingKeys.string(sp, SettingKeys.RED_PACKET_THANKS_TEXT),
            keepAliveOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_KEEPALIVE_ON),
            keepAliveIntervalMin = SettingKeys.int(sp, SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN),
            pushWakeOn = SettingKeys.bool(sp, SettingKeys.RED_PACKET_PUSH_WAKE_ON),
        )
    }

    private fun ensureApi(ctx: Context?): RedPacketApi? {
        val c = ctx ?: HostRuntime.appContext() ?: return null
        val loader = LoaderProbes.classLoaderRef ?: c.classLoader ?: return null
        return synchronized(lock) {
            api ?: RedPacketApi(c, loader).also { api = it }
        }
    }

    /** 按当前设置同步监听器的注册/注销状态及 QQ 进程内保活闹钟（支持启动、主存恢复、切号与设置热更新）。 */
    fun sync(ctx: Context? = null) {
        val sp = HostRuntime.settings()
        val cfg = readConfig(sp)
        val alarmClockOn = sp != null && SettingKeys.bool(sp, SettingKeys.ALARM_CLOCK_ON)
        syncKeepAliveAlarm(ctx = ctx, cfg = cfg, alarmClockOn = alarmClockOn, forceRearm = false)
        synchronized(lock) {
            if (!cfg.enabled) {
                consecutiveRiskCount.set(0)
                riskCooldownUntilMs = 0L
                listenerBoundAtSec = 0L
                if (handle != null) {
                    api?.unregisterMsgListener(handle)
                    handle = null
                    boundUin = ""
                    appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "⏹ 自动抢红包已关闭，消息监听已注销")
                }
                return
            }
            val curApi = ensureApi(ctx) ?: return
            if (!curApi.isLoggedIn()) return
            val curUin = curApi.currentAccountUin().orEmpty()
            val curSvc = curApi.currentKernelMsgService()
            val prevHandle = handle
            val sameService = curSvc == null || prevHandle?.msgService === curSvc
            if (prevHandle != null && curUin.isNotEmpty() && curUin == boundUin && sameService) return
            val rebuilt = prevHandle != null && curUin == boundUin && !sameService
            if (rebuilt) {
                PLog.i(TAG, "🧧 检测到 QQNT IKernelMsgService 重建，重新绑定红包消息监听")
            }
            consecutiveRiskCount.set(0)
            riskCooldownUntilMs = 0L
            if (prevHandle != null) {
                curApi.unregisterMsgListener(prevHandle)
                handle = null
            }
            val newHandle = curApi.registerMsgListenerWithSource { pkt, channelTag ->
                onIncomingPacket(pkt = pkt, channelTag = channelTag)
            }
            handle = newHandle
            if (newHandle != null) {
                if (!rebuilt || listenerBoundAtSec <= 0L || curUin != boundUin) {
                    listenerBoundAtSec = System.currentTimeMillis() / 1000L
                }
                boundUin = curUin
                val actionText = if (rebuilt) "🔄 检测到 QQNT 服务重建，已重新绑定监听" else "🔗 已绑定 QQNT 消息监听"
                appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "$actionText（QQ=$curUin，id=${newHandle.listenerId}）")
            } else {
                appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "⚠️ 注册 QQNT 消息监听失败（QQ=$curUin）")
            }
        }
    }

    /**
     * QQ 进程内独立保活闹钟（利用 QQ 自身已具备的精确闹钟权限，零新增模块系统权限）：
     *  - 打破模块 App 无 `SCHEDULE_EXACT_ALARM` 时 Android Doze 将 `setAndAllowWhileIdle` 限频至 9 分钟的硬约束；
     *  - 开启 `alarm_clock_on`（强力唤醒）时升格为 `setAlarmClock`（Doze 零节流）；
     *  - 否则优先 `setExactAndAllowWhileIdle`，无权限回退 `setAndAllowWhileIdle`；
     *  - 关闭 `red_packet_on` 或 `red_packet_keepalive_on` 时立即取消闹钟，零残留。
     */
    private fun keepAliveAlarmPendingIntent(ctx: Context): android.app.PendingIntent {
        val intent = android.content.Intent(HostEntry.ACTION_TICK)
            .setPackage(ctx.packageName)
            .putExtra("action", "red_packet_keepalive")
            .putExtra("src", "qq_alarm")
        val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
        return android.app.PendingIntent.getBroadcast(ctx, KEEPALIVE_ALARM_REQ_CODE, intent, flags)
    }

    private fun syncKeepAliveAlarm(
        ctx: Context?,
        cfg: RedPacketPolicy.Config,
        alarmClockOn: Boolean,
        forceRearm: Boolean,
    ) {
        val c = ctx ?: HostRuntime.appContext() ?: return
        val am = c.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager ?: return
        synchronized(keepAliveAlarmLock) {
            if (!cfg.enabled || !cfg.keepAliveOn) {
                if (armedKeepAliveIntervalMin != 0) {
                    runCatching { am.cancel(keepAliveAlarmPendingIntent(c)) }
                    armedKeepAliveIntervalMin = 0
                    armedKeepAliveAlarmClock = false
                    armedKeepAliveNextAtMs = 0L
                    lastKeepAliveAlarmKind = ""
                }
                return
            }
            val intervalMin = cfg.keepAliveIntervalMin.coerceIn(
                RedPacketPolicy.KEEPALIVE_MIN_INTERVAL_MIN,
                RedPacketPolicy.KEEPALIVE_MAX_INTERVAL_MIN,
            )
            val nowMs = System.currentTimeMillis()
            // 闹钟若被系统/Doze 吞掉或延迟超 30 秒未回调，由后续心跳/探测自动补排，绝不永久停摆
            val overdue = armedKeepAliveNextAtMs <= 0L || nowMs > armedKeepAliveNextAtMs + 30_000L
            if (!forceRearm && !overdue && armedKeepAliveIntervalMin == intervalMin && armedKeepAliveAlarmClock == alarmClockOn) {
                return
            }
            armedKeepAliveIntervalMin = intervalMin
            armedKeepAliveAlarmClock = alarmClockOn
            val triggerAt = nowMs + intervalMin * 60_000L
            armedKeepAliveNextAtMs = triggerAt
            val pi = keepAliveAlarmPendingIntent(c)
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
            lastKeepAliveAlarmKind = runCatching {
                when {
                    alarmClockOn && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && canExact -> {
                        am.setAlarmClock(android.app.AlarmManager.AlarmClockInfo(triggerAt, null), pi)
                        "alarmClock"
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && canExact -> {
                        am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        "exactIdle"
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                        am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        "idle"
                    }
                    else -> {
                        am.set(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        "set"
                    }
                }
            }.getOrElse {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    } else {
                        am.set(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                    "idle"
                }.getOrDefault("none")
            }
        }
    }

    /** 拉取当前号全部群聊与好友快照，供设置页勾选，同时顺手填充名称缓存供抢包记录展示。 */
    fun fetchContacts(ctx: Context? = null): RedPacketContactSnapshot? =
        ensureApi(ctx)?.fetchContactSnapshot()?.also { snap ->
            snap.groups.forEach { if (it.name.isNotBlank() && it.name != it.id) groupNameCache[it.id] = it.name }
            snap.friends.forEach { if (it.name.isNotBlank() && it.name != it.id) friendNameCache[it.id] = it.name }
        }

    /** 读取 QQ 本地滚动缓冲里的最近抢红包记录（供 UI 打开时补同步漏收记录）。 */
    fun readLocalRecordsJson(ctx: Context? = null): String {
        val c = ctx ?: HostRuntime.appContext() ?: return "[]"
        return synchronized(recordLock) {
            io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(c, LOCAL_PREFS).getString(LOCAL_KEY, "[]") ?: "[]"
        }
    }

    /** 清空 QQ 本地滚动缓冲（用户点击清空全部记录时同步调用）。 */
    fun clearLocalRecords(ctx: Context? = null) {
        val c = ctx ?: HostRuntime.appContext() ?: return
        synchronized(recordLock) {
            io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(c, LOCAL_PREFS).edit().putString(LOCAL_KEY, "[]").commit()
        }
    }

    /** 读取 QQ 本地滚动缓冲里的独立抢红包运行日志（JSON 数组，最新在前）。 */
    fun readLocalLogsJson(ctx: Context? = null): String {
        val c = ctx ?: HostRuntime.appContext() ?: return "[]"
        return synchronized(runtimeLogLock) {
            io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(c, LOCAL_PREFS).getString(LOCAL_LOG_KEY, "[]") ?: "[]"
        }
    }

    /** 清空 QQ 本地独立抢红包运行日志缓冲。 */
    fun clearLocalLogs(ctx: Context? = null) {
        val c = ctx ?: HostRuntime.appContext() ?: return
        synchronized(runtimeLogLock) {
            io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(c, LOCAL_PREFS).edit().putString(LOCAL_LOG_KEY, "[]").commit()
        }
    }

    /** 向 QQ 本地独立红包滚动日志落盘一条记录（供红包页「运行日志」查看跳过原因、推送唤醒与拆包全过程）。 */
    private fun appendRuntimeLog(cat: String, text: String, atMs: Long = System.currentTimeMillis()) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val ctx = HostRuntime.appContext() ?: return
        runCatching {
            val entry = RedPacketLogEntry(atMs = atMs, cat = cat, source = RedPacketLogEntry.SRC_QQ, text = clean)
            synchronized(runtimeLogLock) {
                val sp = io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(ctx, LOCAL_PREFS)
                val existing = RedPacketLogCodec.parseList(sp.getString(LOCAL_LOG_KEY, null))
                val merged = RedPacketLogCodec.merge(existing, listOf(entry), cap = LOCAL_LOG_CAP)
                sp.edit().putString(LOCAL_LOG_KEY, RedPacketLogCodec.encodeList(merged)).commit()
            }
        }
    }

    /** 后台与息屏长连接保活探测：复查并热修 `IKernelMsgListener` 绑定 + 真实 MSF 心跳与 QQNT 消息同步（零 QWallet 红包查询包）。 */
    fun onKeepAlivePing(source: String = "app") {
        val sp = HostRuntime.settings()
        val cfg = readConfig(sp)
        val alarmClockOn = sp != null && SettingKeys.bool(sp, SettingKeys.ALARM_CLOCK_ON)
        val fromQqAlarm = source == "qq_alarm"
        val fromHiddenPush = source == "push_hidden"
        if (!cfg.enabled || (!cfg.keepAliveOn && !(fromHiddenPush && cfg.pushWakeOn))) {
            syncKeepAliveAlarm(ctx = null, cfg = cfg, alarmClockOn = alarmClockOn, forceRearm = false)
            return
        }
        // QQ 侧自驱动闹钟到点后立即续排下一次，确保息屏 Doze 下持续按精确间隔醒来
        if (cfg.keepAliveOn) {
            syncKeepAliveAlarm(ctx = null, cfg = cfg, alarmClockOn = alarmClockOn, forceRearm = fromQqAlarm)
        }
        val intervalMs = cfg.keepAliveIntervalMin.coerceIn(
            RedPacketPolicy.KEEPALIVE_MIN_INTERVAL_MIN,
            RedPacketPolicy.KEEPALIVE_MAX_INTERVAL_MIN,
        ) * 60_000L
        val throttleMs = if (fromHiddenPush) {
            8_000L
        } else {
            (intervalMs / 2L).coerceIn(25_000L, 45_000L)
        }
        val now = System.currentTimeMillis()
        if (now - lastKeepAlivePingMs < throttleMs) return
        lastKeepAlivePingMs = now
        val wl = acquireGrabWakeLock(KEEPALIVE_WAKE_MS)
        try {
            worker.execute {
                try {
                    val beforeHandle = handle
                    sync()
                    val rebound = handle !== beforeHandle && handle != null
                    val curApi = ensureApi(null) ?: return@execute
                    val res = curApi.keepAliveKernelAndMsf()
                    val screenOn = isScreenInteractive()
                    val screenTag = if (screenOn) "亮屏" else "熄屏"
                    val srcLabel = when (source) {
                        "qq_alarm" -> "QQ精确闹钟/${lastKeepAliveAlarmKind.ifBlank { "alarm" }}"
                        "app_alarm" -> "本机闹钟"
                        "push_hidden" -> "通知折叠轻唤醒"
                        else -> "本机探测"
                    }
                    val screenFlipped = lastKeepAliveLogScreenOn != screenOn
                    if (rebound || fromHiddenPush || screenFlipped || now - lastKeepAliveLogMs >= KEEPALIVE_LOG_GAP_MS) {
                        lastKeepAliveLogMs = now
                        lastKeepAliveLogScreenOn = screenOn
                        appendRuntimeLog(
                            RedPacketLogEntry.CAT_WAKE,
                            "🔋 保活探测完成（${screenTag}·$srcLabel·$res${if (rebound) "·已重绑监听" else ""}）",
                        )
                    }
                    PLog.d(TAG, "🔋 后台/息屏保活探测完成（${screenTag}·$srcLabel·$res）")
                } catch (t: Throwable) {
                    appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "⚠️ 保活探测异常：${t.message}")
                    PLog.d(TAG, "保活探测异常：${t.message}")
                } finally {
                    releaseWakeLock(wl)
                }
            }
        } catch (t: Throwable) {
            releaseWakeLock(wl)
            PLog.w(TAG, "提交保活探测任务失败：${t.message}")
        }
    }

    /**
     * 通知栏收到 QQ/厂商推送 `[QQ红包]` 后的兜底同步：
     *  1. 立即同步持短期唤醒锁、复查监听并唤醒 QQNT/MSF；
     *  2. 留 600ms 给实时 `onRecvMsg` 优先处理（已抢到的自动经 `seenBillNos` 去重）；
     *  3. 按推送标题里的群名/好友名精准挑选最多 3 个允许会话（24h 活跃会话 + 群名册），直调官方 `GetUpForGrabs`（群聊）或 `getMsgs`（私聊）；
     *  4. 若首轮未发现新增未领包（例如刚从系统冻结解冻、MSF 重连耗时 ~1s），间隔 1.2s 做一次轻量复查后再结束。
     */
    fun onPushWakeSync(peerHint: String, bodyHint: String) {
        val cfg = readConfig(HostRuntime.settings())
        if (!cfg.enabled || !cfg.pushWakeOn) {
            appendRuntimeLog(RedPacketLogEntry.CAT_SKIP, "⏭ 收到推送唤醒但开关未开（enabled=${cfg.enabled} pushWake=${cfg.pushWakeOn}）")
            return
        }
        val nowMs = System.currentTimeMillis()
        if (nowMs < riskCooldownUntilMs) {
            appendRuntimeLog(RedPacketLogEntry.CAT_SKIP, "🛡️ 推送唤醒跳过：当前处于风控冷却中（剩 ${(riskCooldownUntilMs - nowMs) / 1000L}s）")
            return
        }
        if (!pushWakeInFlight.compareAndSet(false, true)) {
            PLog.d(TAG, "🔔 推送唤醒同步正在进行中，跳过并发重复触发（hint=$peerHint）")
            return
        }
        val wl = acquireGrabWakeLock(PUSH_WAKE_LOCK_MS)
        try {
            worker.execute {
                try {
                    sync()
                    val curApi = ensureApi(null) ?: return@execute
                    if (!curApi.isLoggedIn()) {
                        appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "⚠️ 推送唤醒失败：QQ 当前未登录")
                        return@execute
                    }
                    val msfRes = curApi.keepAliveKernelAndMsf()
                    Thread.sleep(PUSH_WAKE_WAIT_ONRECV_MS)

                    val recentRaw = curApi.fetchRecentChats(PUSH_WAKE_RECENT_SEC)
                    val groups = curApi.fetchAllGroups().also { list ->
                        list.forEach { if (it.name.isNotBlank() && it.name != it.id) groupNameCache[it.id] = it.name }
                    }
                    val recentPeers = recentRaw.map { r ->
                        RedPacketPolicy.PushWakePeer(
                            chatType = r.chatType,
                            peerUin = r.peerUin,
                            peerUid = r.peerUid,
                            peerName = r.peerName,
                            msgTimeSec = r.msgTimeSec,
                        )
                    }
                    val targets = RedPacketPolicy.selectPushWakePeers(
                        peerHint = peerHint,
                        cfg = cfg,
                        groups = groups,
                        recentChats = recentPeers,
                        maxTargets = 3,
                    )
                    if (targets.isEmpty()) {
                        val msg = "🔔 推送唤醒未匹配到允许会话（提示=${peerHint.ifBlank { "无" }}，${msfRes}）"
                        appendRuntimeLog(RedPacketLogEntry.CAT_SKIP, msg)
                        PLog.d(TAG, msg)
                        return@execute
                    }
                    val targetNames = targets.joinToString("、") { it.peerName.ifBlank { it.peerUin } }
                    val startMsg = "🔔 QQ 收到推送唤醒（提示=${peerHint.ifBlank { "无" }}，${msfRes}，目标=$targetNames）"
                    PLog.i(TAG, startMsg)
                    appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, startMsg)

                    fun pollTargetsOnce(): Int {
                        var hit = 0
                        for (t in targets) {
                            val pkts = if (t.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
                                curApi.fetchGroupUnclaimedPackets(t.peerUin, t.peerName)
                            } else {
                                curApi.fetchRecentChatMessagesAsPackets(
                                    chatType = RedPacketPolicy.CHAT_TYPE_C2C,
                                    peerUin = t.peerUin,
                                    peerUid = t.peerUid,
                                    peerName = t.peerName,
                                    limit = 8,
                                )
                            }
                            for (pkt in pkts) {
                                if (pkt.billNo.isBlank() || pkt.billNo in seenBillNos) continue
                                hit++
                                onIncomingPacket(
                                    pkt = pkt,
                                    freshWindowSec = RedPacketPolicy.PUSH_WAKE_FRESH_WINDOW_SEC,
                                    sourceTag = "推送唤醒·",
                                    channelTag = "推送唤醒",
                                )
                            }
                        }
                        return hit
                    }

                    var dispatched = pollTargetsOnce()
                    if (dispatched == 0) {
                        // 刚从系统墓碑解冻时 MSF 重连/TLS 握手常需 1~3 秒：分两轮阶梯复查（+1.2s、+2.0s），任一轮命中即止
                        Thread.sleep(PUSH_WAKE_RETRY1_WAIT_MS)
                        curApi.keepAliveKernelAndMsf()
                        dispatched = pollTargetsOnce()
                    }
                    if (dispatched == 0) {
                        Thread.sleep(PUSH_WAKE_RETRY2_WAIT_MS)
                        curApi.keepAliveKernelAndMsf()
                        dispatched = pollTargetsOnce()
                    }
                    if (dispatched == 0) {
                        appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "🔔 推送唤醒同步结束：目标会话暂无新增未处理红包（可能已由实时通道处理或已领完）")
                        PLog.d(TAG, "🔔 推送唤醒同步结束：目标会话暂无新增未处理红包（可能已由实时通道抢完）")
                    } else {
                        appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "🔔 推送唤醒命中 $dispatched 个未处理红包并已送入拆包管线")
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (t: Throwable) {
                    appendRuntimeLog(RedPacketLogEntry.CAT_WAKE, "⚠️ 推送唤醒同步异常：${t.message}")
                    PLog.w(TAG, "推送唤醒同步异常：${t.message}")
                } finally {
                    pushWakeInFlight.set(false)
                    releaseWakeLock(wl)
                }
            }
        } catch (t: Throwable) {
            pushWakeInFlight.set(false)
            releaseWakeLock(wl)
            PLog.w(TAG, "提交推送唤醒同步任务失败：${t.message}")
        }
    }

    /** 请求中止正在运行的历史未领红包补领。 */
    fun cancelHistoricalSweep(): Boolean {
        if (!sweepRunning.get()) return false
        sweepCancel.set(true)
        return true
    }

    /**
     * 手动一键补领 24 小时内历史未领红包（零 Hook）：
     * - 群聊走 QQ 9.3.95 官方服务端 `GetUpForGrabs` 接口，只查当前未领完且未过期的红包；
     * - 好友私聊扫近 24 小时活跃会话的最近消息（`grabState == 0`）；
     * - 严格遵守黑白名单、跳过自己发的红包与口令开关；
     * - 每包间隔 2~3.5 秒慢速节流，补领绝不自动发感谢文案，遇风控/验证立刻中止；
     * - 结果实时记入「领取统计」与明细页。
     */
    fun startHistoricalSweep(onUpdate: (SweepProgress) -> Unit) {
        if (!sweepRunning.compareAndSet(false, true)) {
            onUpdate(SweepProgress(running = true, text = "历史红包补领正在进行中，请稍候…"))
            return
        }
        sweepCancel.set(false)
        worker.execute {
            try {
                runHistoricalSweepInternal(onUpdate)
            } catch (t: Throwable) {
                PLog.w(TAG, "历史未领红包补领异常：${t.message}")
                onUpdate(SweepProgress(running = false, text = "补领异常：${t.message ?: t.javaClass.simpleName}"))
            } finally {
                sweepRunning.set(false)
                sweepCancel.set(false)
            }
        }
    }

    private fun runHistoricalSweepInternal(onUpdate: (SweepProgress) -> Unit) {
        val curApi = ensureApi(null)
        if (curApi == null || !curApi.isLoggedIn()) {
            onUpdate(SweepProgress(running = false, text = "QQ 当前未登录或桥接未就绪"))
            return
        }
        val cfg = readConfig(HostRuntime.settings())
        onUpdate(SweepProgress(running = true, text = "正在整理 24 小时内待扫描群聊与私聊…"))

        val recent = curApi.fetchRecentChats(RedPacketPolicy.HISTORICAL_WINDOW_SEC)
        val joinedGroups = curApi.fetchAllGroups().also { list ->
            list.forEach { if (it.name.isNotBlank() && it.name != it.id) groupNameCache[it.id] = it.name }
        }
        val groupMap = joinedGroups.associateBy { it.id }

        // 组装扫描目标：群聊上限 30 个，好友私聊上限 20 个；严格遵守黑白名单
        val targetGroups = LinkedHashMap<String, String>()
        val targetC2c = LinkedHashMap<String, Pair<String, String>>() // uin -> (uid, name)

        if (cfg.listMode == RedPacketPolicy.ListMode.WHITELIST) {
            cfg.selectedGroups.take(30).forEach { gid ->
                targetGroups[gid] = groupMap[gid]?.name ?: groupNameCache[gid].orEmpty().ifBlank { gid }
            }
            recent.filter { it.chatType == RedPacketPolicy.CHAT_TYPE_C2C && it.peerUin in cfg.selectedFriends }
                .take(20)
                .forEach { r -> targetC2c[r.peerUin] = r.peerUid to r.peerName }
            cfg.selectedFriends.forEach { fid ->
                if (targetC2c.size < 20 && fid !in targetC2c) {
                    targetC2c[fid] = "" to friendNameCache[fid].orEmpty().ifBlank { fid }
                }
            }
        } else {
            // 黑名单模式：优先扫最近 24h 活跃群聊，再补齐其余未拉黑群聊（总上限 30）
            recent.filter { it.chatType == RedPacketPolicy.CHAT_TYPE_GROUP && it.peerUin !in cfg.selectedGroups }
                .forEach { r ->
                    if (targetGroups.size < 30) {
                        targetGroups[r.peerUin] = r.peerName.ifBlank { groupMap[r.peerUin]?.name.orEmpty() }.ifBlank { r.peerUin }
                    }
                }
            joinedGroups.forEach { g ->
                if (targetGroups.size < 30 && g.id !in cfg.selectedGroups && g.id !in targetGroups) {
                    targetGroups[g.id] = g.name
                }
            }
            recent.filter { it.chatType == RedPacketPolicy.CHAT_TYPE_C2C && it.peerUin !in cfg.selectedFriends }
                .take(20)
                .forEach { r -> targetC2c[r.peerUin] = r.peerUid to r.peerName }
        }

        val totalChats = targetGroups.size + targetC2c.size
        if (totalChats == 0) {
            val emptyMsg = if (cfg.listMode == RedPacketPolicy.ListMode.WHITELIST) {
                "白名单未勾选任何群聊或好友，无可补领范围"
            } else {
                "当前没有可扫描的群聊或近 24 小时私聊"
            }
            onUpdate(SweepProgress(running = false, text = emptyMsg))
            return
        }

        val alreadyRecordedIds = RedPacketHistory.parseList(readLocalRecordsJson())
            .filter { it.isGrabbed || it.status == RedPacketRecord.STATUS_MISSED }
            .mapTo(HashSet()) { it.id }

        val candidates = LinkedHashMap<String, Pair<RedPacketPolicy.IncomingPacket, RedPacketPolicy.Decision.Grab>>()
        var scanned = 0
        val nowSec = System.currentTimeMillis() / 1000L

        fun emit(running: Boolean, text: String, grabbed: Int = 0, fen: Long = 0L, missed: Int = 0) {
            onUpdate(
                SweepProgress(
                    running = running,
                    text = text,
                    scannedChats = scanned,
                    totalChats = totalChats,
                    foundCount = candidates.size,
                    grabbedCount = grabbed,
                    grabbedFen = fen,
                    missedCount = missed,
                ),
            )
        }

        // 1) 扫描群未领红包（官方服务端 GetUpForGrabs）
        for ((gid, gname) in targetGroups) {
            if (sweepCancel.get()) {
                emit(false, "已手动停止补领（已扫 $scanned/$totalChats 个会话）")
                return
            }
            scanned++
            emit(true, "正在扫描群「${gname.take(10)}」（$scanned/$totalChats）· 已发现 ${candidates.size} 个")
            val pkts = curApi.fetchGroupUnclaimedPackets(gid, gname)
            for (pkt in pkts) {
                if (pkt.billNo in candidates || pkt.billNo in alreadyRecordedIds) continue
                if (curApi.isLocallyHandledInQQ(pkt.billNo, pkt.selfUin)) continue
                val dec = RedPacketPolicy.decideSweep(cfg, pkt, nowSec)
                if (dec is RedPacketPolicy.Decision.Grab) {
                    candidates[pkt.billNo] = pkt to dec
                }
            }
            if (scanned < totalChats) Thread.sleep(220L)
        }

        // 2) 扫描近 24h 私聊未拆红包
        for ((fid, uidAndName) in targetC2c) {
            if (sweepCancel.get()) {
                emit(false, "已手动停止补领（已扫 $scanned/$totalChats 个会话）")
                return
            }
            scanned++
            val (fuid, fname) = uidAndName
            emit(true, "正在扫描好友「${fname.take(10)}」（$scanned/$totalChats）· 已发现 ${candidates.size} 个")
            val pkts = curApi.fetchRecentChatMessagesAsPackets(
                chatType = RedPacketPolicy.CHAT_TYPE_C2C,
                peerUin = fid,
                peerUid = fuid,
                peerName = fname,
                limit = 20,
            )
            for (pkt in pkts) {
                if (pkt.billNo in candidates || pkt.billNo in alreadyRecordedIds) continue
                if (curApi.isLocallyHandledInQQ(pkt.billNo, pkt.selfUin)) continue
                val dec = RedPacketPolicy.decideSweep(cfg, pkt, nowSec)
                if (dec is RedPacketPolicy.Decision.Grab) {
                    candidates[pkt.billNo] = pkt to dec
                }
            }
            if (scanned < totalChats) Thread.sleep(150L)
        }

        if (candidates.isEmpty()) {
            val doneMsg = "已扫描 $totalChats 个会话（${targetGroups.size}群/${targetC2c.size}私聊），暂未发现 24 小时内未领红包"
            noteLog("🧧 历史红包补领：$doneMsg")
            emit(false, doneMsg)
            return
        }

        // 3) 慢速节流补领（2~3.5 秒/包，不发感谢文案，遇风控立即停止）
        var grabbedCount = 0
        var grabbedFen = 0L
        var missedCount = 0
        var idx = 0
        val totalFound = candidates.size
        var stoppedByRisk = ""

        for ((billNo, pair) in candidates) {
            if (sweepCancel.get()) {
                val msg = "已手动停止：补领到 $grabbedCount 笔（¥${RedPacketHistory.formatYuan(grabbedFen)}），未抢到 $missedCount 次"
                noteLog("🧧 历史红包补领：$msg")
                emit(false, msg, grabbedCount, grabbedFen, missedCount)
                return
            }
            idx++
            seenBillNos.add(billNo)
            val (pkt, dec) = pair
            val label = if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
                "群「${pkt.peerName.ifBlank { pkt.peerUin }}」"
            } else {
                "好友「${pkt.peerName.ifBlank { pkt.senderName }.ifBlank { pkt.peerUin }}」"
            }
            emit(true, "正在补领 $idx/$totalFound：$label（已领 $grabbedCount 笔 ¥${RedPacketHistory.formatYuan(grabbedFen)}）", grabbedCount, grabbedFen, missedCount)

            var cmdReceipt: RedPacketApi.SentTextReceipt? = null
            if (dec.needSendPassword) {
                val receipt = curApi.sendTextWithReceipt(pkt.chatType, pkt.peerUid, pkt.peerUin, dec.passwordText)
                if (!receipt.ok) {
                    missedCount++
                    recordOutcome(pkt, dec, RedPacketRecord.STATUS_FAIL, 0L, "补领发口令失败")
                    continue
                }
                cmdReceipt = receipt
                Thread.sleep(250L)
            }

            val outcome = curApi.grabRedPacket(
                pkt = pkt,
                channel = dec.channel,
                passwordAnswer = dec.answerText.ifBlank { null },
                commandMsgReceipt = cmdReceipt,
            )
            when (outcome) {
                is RedPacketPolicy.GrabOutcome.Grabbed -> {
                    grabbedCount++
                    grabbedFen += outcome.amountFen
                    HostRuntime.daily?.addCount(RedPacketPolicy.KEY_GRAB_OK, 1)
                    if (outcome.amountFen > 0L) {
                        HostRuntime.daily?.addCount(
                            RedPacketPolicy.KEY_GRAB_FEN,
                            outcome.amountFen.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        )
                    }
                    recordOutcome(pkt, dec, RedPacketRecord.STATUS_OK, outcome.amountFen, "历史补领")
                    noteLog("🧧 补领到${dec.kind.label}：$label +${outcome.amountYuanText}元")
                }
                is RedPacketPolicy.GrabOutcome.AlreadyGrabbedByMe -> {
                    PLog.d(TAG, "补领跳过本人早已领过的红包：$label billNo=${pkt.billNo.take(12)}")
                }
                is RedPacketPolicy.GrabOutcome.EmptyOrAlready -> {
                    missedCount++
                    recordOutcome(pkt, dec, RedPacketRecord.STATUS_MISSED, 0L, outcome.retMsg)
                }
                is RedPacketPolicy.GrabOutcome.RiskBlocked -> {
                    missedCount++
                    recordOutcome(pkt, dec, RedPacketRecord.STATUS_RISK, 0L, outcome.retMsg)
                    stoppedByRisk = "触发安全/实名限制已中止：${outcome.retMsg}"
                    noteLog("🛡️ 历史红包补领触发风控已中止：$label（${outcome.retMsg}）")
                    break
                }
                is RedPacketPolicy.GrabOutcome.Failed -> {
                    missedCount++
                    recordOutcome(pkt, dec, RedPacketRecord.STATUS_FAIL, 0L, outcome.retMsg.ifBlank { "code=${outcome.retCode}" })
                    noteLog("⚠️ 补领拆包失败：$label（code=${outcome.retCode} ${outcome.retMsg}）")
                }
            }
            if (idx < totalFound && !sweepCancel.get()) {
                Thread.sleep(Random.nextLong(2_000L, 3_501L))
            }
        }

        val summary = buildString {
            append("补领完成：扫描 $totalChats 会话发现 $totalFound 个，成功 $grabbedCount 笔（¥${RedPacketHistory.formatYuan(grabbedFen)}）")
            if (missedCount > 0) append("，未抢到/跳过 $missedCount 次")
            if (stoppedByRisk.isNotEmpty()) append("；$stoppedByRisk")
        }
        noteLog("🧧 $summary")
        emit(false, summary, grabbedCount, grabbedFen, missedCount)
    }

    private fun recordOutcome(
        pkt: RedPacketPolicy.IncomingPacket,
        decision: RedPacketPolicy.Decision.Grab,
        status: String,
        amountFen: Long,
        note: String,
    ) {
        val ctx = HostRuntime.appContext() ?: return
        val resolvedPeerName = pkt.peerName.ifBlank {
            if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
                groupNameCache[pkt.peerUin].orEmpty()
            } else {
                friendNameCache[pkt.peerUin].orEmpty().ifBlank { pkt.senderName }
            }
        }
        val resolvedSenderName = pkt.senderName.ifBlank { friendNameCache[pkt.senderUin].orEmpty() }
        val rec = RedPacketRecord(
            id = pkt.billNo.ifBlank { "${System.currentTimeMillis()}_${pkt.peerUin}_${pkt.senderUin}" },
            atMs = System.currentTimeMillis(),
            chatType = pkt.chatType,
            peerUin = pkt.peerUin,
            peerName = resolvedPeerName,
            senderUin = pkt.senderUin,
            senderName = resolvedSenderName,
            kind = RedPacketRecord.kindCodeOf(decision.kind),
            title = pkt.title,
            status = status,
            amountFen = amountFen.coerceAtLeast(0L),
            delayMs = decision.delayMs,
            note = note,
            selfUin = pkt.selfUin,
        )
        runCatching {
            synchronized(recordLock) {
                val sp = io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(ctx, LOCAL_PREFS)
                val existing = RedPacketHistory.parseList(sp.getString(LOCAL_KEY, null))
                val merged = RedPacketHistory.mergeRecords(
                    existing = existing,
                    incoming = listOf(rec),
                    cap = RedPacketHistory.LOCAL_BUFFER_CAP,
                )
                sp.edit().putString(LOCAL_KEY, RedPacketHistory.encodeList(merged)).commit()
            }
        }
        runCatching {
            ctx.sendBroadcast(Store.hostIntent(redPacketEvent = rec.encode()))
        }.onFailure {
            PLog.d(TAG, "广播抢红包记录失败（已落本地缓冲）：${it.message}")
        }
    }

    private fun isScreenInteractive(): Boolean = runCatching {
        val ctx = HostRuntime.appContext() ?: return true
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) pm.isInteractive
        else @Suppress("DEPRECATION") pm.isScreenOn
    }.getOrDefault(true)

    private fun acquireGrabWakeLock(timeoutMs: Long): PowerManager.WakeLock? = runCatching {
        val ctx = HostRuntime.appContext() ?: return null
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(timeoutMs.coerceIn(WAKE_MIN_MS, WAKE_MAX_MS))
        }
    }.onFailure {
        PLog.w(TAG, "获取抢红包短期唤醒锁失败：${it.message}")
    }.getOrNull()

    private fun releaseWakeLock(wl: PowerManager.WakeLock?) {
        if (wl == null) return
        runCatching { if (wl.isHeld) wl.release() }
    }

    private fun onIncomingPacket(
        pkt: RedPacketPolicy.IncomingPacket,
        freshWindowSec: Long = RedPacketPolicy.FRESH_WINDOW_SEC,
        sourceTag: String = "",
        channelTag: String = "实时推送",
    ) {
        val cfg = readConfig(HostRuntime.settings())
        if (!cfg.enabled) return
        // 已进入拆包/提醒管线的 billNo 提前静默去重，避免重连补刷旧记录时误记「跳过（历史红包消息）」干扰排查
        if (pkt.billNo.isNotBlank() && pkt.billNo in seenBillNos) return
        val srcLabel = if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
            "群「${pkt.peerName.ifBlank { groupNameCache[pkt.peerUin].orEmpty() }.ifBlank { pkt.peerUin }}」"
        } else {
            "好友「${pkt.senderName.ifBlank { friendNameCache[pkt.peerUin].orEmpty() }.ifBlank { pkt.peerUin }}」"
        }
        val titleTag = pkt.title.take(24).takeIf { it.isNotEmpty() }?.let { "「$it」" }.orEmpty()
        val nowMs = System.currentTimeMillis()
        if (nowMs < riskCooldownUntilMs) {
            val remSec = (riskCooldownUntilMs - nowMs) / 1000L
            val dedupKey = "cool|${pkt.billNo}"
            if (pkt.billNo.isBlank() || seenSkipLogBillNos.add(dedupKey)) {
                appendRuntimeLog(RedPacketLogEntry.CAT_SKIP, "🛡️ 风控冷却中（剩 ${remSec}s），跳过 $srcLabel$titleTag [$channelTag]")
            }
            PLog.d(TAG, "自动抢红包处于风控冷却中（剩 ${remSec}s），跳过 billNo=${pkt.billNo.take(12)}")
            return
        }
        val screenOn = isScreenInteractive()
        val screenWord = if (screenOn) "亮屏" else "熄屏"
        val decision = RedPacketPolicy.decide(
            cfg = cfg,
            pkt = pkt,
            freshWindowSec = freshWindowSec,
            listenerBoundAtSec = listenerBoundAtSec,
            delayedWindowSec = RedPacketPolicy.delayedDeliveryWindowSec(cfg.keepAliveIntervalMin),
        )
        when (decision) {
            is RedPacketPolicy.Decision.Skip -> {
                val dedupKey = "${pkt.billNo}|${decision.reason}"
                if (pkt.billNo.isBlank() || seenSkipLogBillNos.add(dedupKey)) {
                    appendRuntimeLog(
                        RedPacketLogEntry.CAT_SKIP,
                        "⏭ 跳过（${decision.reason}）：$srcLabel$titleTag [$channelTag·$screenWord]",
                    )
                    if (decision.reason.startsWith("命中过滤关键词")) {
                        noteLog("🛡️ 关键词过滤跳过红包（${decision.reason}）：$srcLabel$titleTag", mirrorRuntimeCat = null)
                    }
                }
                PLog.d(TAG, "跳过红包 billNo=${pkt.billNo.take(12)}（${decision.reason}）")
                return
            }
            is RedPacketPolicy.Decision.NotifyOnly -> {
                if (!seenBillNos.add(pkt.billNo)) return
                val curApi = ensureApi(null) ?: return
                val resolvedPeerName = pkt.peerName.ifBlank {
                    if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
                        groupNameCache[pkt.peerUin].orEmpty()
                    } else {
                        friendNameCache[pkt.peerUin].orEmpty().ifBlank { pkt.senderName }
                    }
                }
                val resolvedSenderName = pkt.senderName.ifBlank { friendNameCache[pkt.senderUin].orEmpty() }
                val voiceSrcLabel = if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
                    "群「${resolvedPeerName.ifBlank { pkt.peerUin }}」"
                } else {
                    "好友「${resolvedSenderName.ifBlank { resolvedPeerName }.ifBlank { pkt.peerUin }}」"
                }
                curApi.showVoicePacketAlertNotification(pkt, resolvedPeerName, resolvedSenderName)
                noteLog("🎤 收到语音红包（已发通知点击直达手动抢）：$voiceSrcLabel$titleTag [$channelTag·$screenWord]")
                return
            }
            is RedPacketPolicy.Decision.Grab -> {
                if (!seenBillNos.add(pkt.billNo)) return
                // 必须在 onRecvMsg 返回前同步拿到短期 PARTIAL_WAKE_LOCK，彻底消除熄屏延迟（如 5000ms）期间 CPU 休眠挂起窗口
                val thanksBudgetMs = if (cfg.thanksOn && decision.delayedDeliverySec <= 0L) {
                    cfg.thanksDelaySec.coerceIn(0, RedPacketPolicy.MAX_THANKS_DELAY_SEC) * 1000L + 15_000L
                } else {
                    0L
                }
                val wakeTimeoutMs = (decision.delayMs + thanksBudgetMs + WAKE_BUFFER_MS).coerceIn(WAKE_MIN_MS, WAKE_MAX_MS)
                val wl = acquireGrabWakeLock(wakeTimeoutMs)
                val delayedTag = if (decision.delayedDeliverySec > 0L) "·晚到 ${decision.delayedDeliverySec}s 兜底补抢" else ""
                val captureText = "📥 捕获${decision.kind.label}：$srcLabel$titleTag（$channelTag·$screenWord$delayedTag·延迟 ${decision.delayMs}ms，wakeLock=${wl != null}）"
                PLog.i(TAG, "$captureText billNo=${pkt.billNo.take(12)}")
                appendRuntimeLog(RedPacketLogEntry.CAT_GRAB, captureText)
                try {
                    worker.execute { executeGrab(pkt, decision, wl, screenOn, sourceTag) }
                } catch (t: Throwable) {
                    releaseWakeLock(wl)
                    appendRuntimeLog(RedPacketLogEntry.CAT_GRAB, "⚠️ 提交拆包任务失败：$srcLabel（${t.message}）")
                    PLog.w(TAG, "提交自动抢红包任务失败：${t.message}")
                }
            }
        }
    }

    /** 红包雨并发轻量错峰：单包零额外延迟，连续并发拆包之间至少错开 280~450ms。 */
    private fun acquireGrabPaceSlot() {
        val waitMs = synchronized(grabPaceLock) {
            val now = System.currentTimeMillis()
            val gap = Random.nextLong(GRAB_PACE_MIN_MS, GRAB_PACE_MAX_MS + 1L)
            val earliest = lastGrabDispatchMs + gap
            if (now >= earliest) {
                lastGrabDispatchMs = now
                0L
            } else {
                lastGrabDispatchMs = earliest
                earliest - now
            }
        }
        if (waitMs > 0L) Thread.sleep(waitMs)
    }

    private fun executeGrab(
        pkt: RedPacketPolicy.IncomingPacket,
        decision: RedPacketPolicy.Decision.Grab,
        wakeLock: PowerManager.WakeLock? = null,
        startedScreenOn: Boolean = true,
        sourceTag: String = "",
    ) {
        try {
            val curApi = ensureApi(null) ?: return
            val sourceLabel = if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
                "群「${pkt.peerName.ifBlank { groupNameCache[pkt.peerUin].orEmpty() }.ifBlank { pkt.peerUin }}」"
            } else {
                "好友「${pkt.senderName.ifBlank { friendNameCache[pkt.peerUin].orEmpty() }.ifBlank { pkt.peerUin }}」"
            }
            val screenTag = sourceTag + if (startedScreenOn) "" else "熄屏·"
            if (decision.delayMs > 0L) {
                Thread.sleep(decision.delayMs)
            }
            // 延迟结束后复查开关与风控冷却，防止用户刚刚关掉开关或刚触发熔断仍发出拆包请求
            val liveCfg = readConfig(HostRuntime.settings())
            if (!liveCfg.enabled || System.currentTimeMillis() < riskCooldownUntilMs) {
                appendRuntimeLog(RedPacketLogEntry.CAT_SKIP, "⏭ 延迟结束跳过拆包（开关已关或触发风控冷却）：$sourceLabel")
                return
            }
            if (curApi.isLocallyHandledInQQ(pkt.billNo, pkt.selfUin)) {
                appendRuntimeLog(RedPacketLogEntry.CAT_SKIP, "⏭ 延迟期间已在 QQ 内处理，跳过重复拆包：$sourceLabel")
                PLog.i(TAG, "🧧 延迟期间该红包已在 QQ 内处理，跳过重复拆包：$sourceLabel billNo=${pkt.billNo.take(12)}")
                return
            }

            acquireGrabPaceSlot()

            var cmdReceipt: RedPacketApi.SentTextReceipt? = null
            if (decision.needSendPassword) {
                val receipt = curApi.sendTextWithReceipt(pkt.chatType, pkt.peerUid, pkt.peerUin, decision.passwordText)
                if (!receipt.ok) {
                    recordOutcome(pkt, decision, RedPacketRecord.STATUS_FAIL, 0L, "口令发送失败（可能被禁言）")
                    noteLog("🧧 口令红包发送口令失败（可能被禁言），取消拆包：$sourceLabel")
                    return
                }
                cmdReceipt = receipt
                appendRuntimeLog(RedPacketLogEntry.CAT_GRAB, "💬 口令已发送（receipt=${receipt.hasCommandFields}）：$sourceLabel")
                Thread.sleep(250L)
            }

            val outcome = curApi.grabRedPacket(
                pkt = pkt,
                channel = decision.channel,
                passwordAnswer = decision.answerText.ifBlank { null },
                commandMsgReceipt = cmdReceipt,
            )
            when (outcome) {
                is RedPacketPolicy.GrabOutcome.Grabbed -> {
                    consecutiveRiskCount.set(0)
                    riskCooldownUntilMs = 0L
                    HostRuntime.daily?.addCount(RedPacketPolicy.KEY_GRAB_OK, 1)
                    if (outcome.amountFen > 0L) {
                        HostRuntime.daily?.addCount(
                            RedPacketPolicy.KEY_GRAB_FEN,
                            outcome.amountFen.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        )
                    }
                    recordOutcome(pkt, decision, RedPacketRecord.STATUS_OK, outcome.amountFen, outcome.retMsg)
                    noteLog("🧧 抢到${decision.kind.label}：$sourceLabel +${outcome.amountYuanText}元（${screenTag}延迟 ${decision.delayMs}ms）")
                    if (liveCfg.notifyOn) {
                        val resolvedPeerName = pkt.peerName.ifBlank {
                            if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
                                groupNameCache[pkt.peerUin].orEmpty()
                            } else {
                                friendNameCache[pkt.peerUin].orEmpty().ifBlank { pkt.senderName }
                            }
                        }
                        val resolvedSenderName = pkt.senderName.ifBlank { friendNameCache[pkt.senderUin].orEmpty() }
                        curApi.showGrabResultNotification(
                            pkt = pkt,
                            kind = decision.kind,
                            amountFen = outcome.amountFen,
                            resolvedPeerName = resolvedPeerName,
                            resolvedSenderName = resolvedSenderName,
                        )
                    }
                    if (RedPacketPolicy.shouldSendThanks(liveCfg, outcome, pkt.isFromSelf, decision.delayedDeliverySec)) {
                        val waitSec = liveCfg.thanksDelaySec.coerceIn(0, RedPacketPolicy.MAX_THANKS_DELAY_SEC)
                        if (waitSec > 0) Thread.sleep(waitSec * 1000L)
                        val cfgAfter = readConfig(HostRuntime.settings())
                        val replyText = cfgAfter.thanksText.trim()
                        if (cfgAfter.enabled && cfgAfter.thanksOn && replyText.isNotEmpty()) {
                            val ok = curApi.sendText(pkt.chatType, pkt.peerUid, pkt.peerUin, replyText)
                            noteLog("🧧 感谢文案${if (ok) "已发送" else "发送失败"}（${waitSec}s 后 → $sourceLabel：「$replyText」）")
                        }
                    }
                }
                is RedPacketPolicy.GrabOutcome.AlreadyGrabbedByMe -> {
                    appendRuntimeLog(RedPacketLogEntry.CAT_SKIP, "⏭ 拆包返回本人已领过：$sourceLabel（${outcome.retMsg}）")
                    PLog.i(TAG, "🧧 红包已领过，跳过重复计入未抢到：$sourceLabel（${outcome.retMsg}）")
                }
                is RedPacketPolicy.GrabOutcome.EmptyOrAlready -> {
                    recordOutcome(pkt, decision, RedPacketRecord.STATUS_MISSED, 0L, outcome.retMsg)
                    noteLog("🧧 没抢到${decision.kind.label}：$sourceLabel（${screenTag}${outcome.retMsg}）")
                }
                is RedPacketPolicy.GrabOutcome.RiskBlocked -> {
                    recordOutcome(pkt, decision, RedPacketRecord.STATUS_RISK, 0L, outcome.retMsg)
                    val cnt = consecutiveRiskCount.incrementAndGet()
                    if (cnt >= RISK_BREAKER_THRESHOLD) {
                        riskCooldownUntilMs = System.currentTimeMillis() + RISK_COOLDOWN_MS
                        noteLog("🛡️ 连续触发 $cnt 次安全/实名限制（$sourceLabel：${outcome.retMsg}），自动抢红包已自动冷却 30 分钟（可在设置里重开解除）")
                    } else {
                        noteLog("🛡️ 抢红包触发安全/实名限制已中止：$sourceLabel（${outcome.retMsg}）")
                    }
                }
                is RedPacketPolicy.GrabOutcome.Failed -> {
                    recordOutcome(pkt, decision, RedPacketRecord.STATUS_FAIL, 0L, outcome.retMsg.ifBlank { "code=${outcome.retCode}" })
                    noteLog("⚠️ 拆红包失败：$sourceLabel（${screenTag}code=${outcome.retCode} ${outcome.retMsg}）")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            PLog.w(TAG, "执行自动抢红包异常：${t.message}")
        } finally {
            releaseWakeLock(wakeLock)
        }
    }

    private fun noteLog(msg: String, mirrorRuntimeCat: String? = RedPacketLogEntry.CAT_GRAB) {
        PLog.i(TAG, msg)
        if (mirrorRuntimeCat != null) {
            val cat = if (msg.contains("历史红包补领") || msg.contains("补领")) RedPacketLogEntry.CAT_SWEEP else mirrorRuntimeCat
            appendRuntimeLog(cat, msg)
        }
        runCatching { HostRuntime.daily?.pushEvent(msg) }
    }
}

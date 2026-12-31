package io.github.juwanhwang.autoqqpet.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.hook.cmd.CommandRouter
import io.github.juwanhwang.autoqqpet.hook.cmd.CoreCommands
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.HumanJitter
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.SideStore
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QQ 主进程内公共运行时入口（完全不依赖 libxposed / Xposed API）。
 *
 * 由两种模式共用：
 *  1. **Zygisk 模式**（[ZygiskEntry.start]，推荐，零 Hook + 卸载 `.so` + 纯内存 DEX）；
 *  2. **LSPosed / Xposed 模式**（[ApplicationHook.onPackageReady]，兼容老用户与 debug 抓包）。
 */
object HostEntry {
    const val TAG = "Autoqqpet"
    const val ACTION_CMD = "io.github.juwanhwang.autoqqpet.CMD"

    /** 进程内闹钟 tick 专用 action：发送方只有 QQ 进程自己（AlarmScheduler），与跨应用的
     *  ACTION_CMD 分开注册——那条挂签名级权限，QQ 自己没有那个权限（腾讯签名）。 */
    const val ACTION_TICK = "io.github.juwanhwang.autoqqpet.TICK"

    private const val PROBE_DELAY_MS = 8_000L
    private const val HEARTBEAT_MS = 60_000L
    private const val APP_WAIT_STEP_MS = 250L
    private const val APP_WAIT_MAX_STEPS = 60 // 最长等 15s 让 Zygisk 早期阶段完成 Application.onCreate
    private val STARTUP_LOGIN_GRACE_MS = longArrayOf(8_000L, 20_000L, 40_000L)

    private val probed = AtomicBoolean(false)
    @Volatile private var receiverRegistered = false
    @Volatile private var heartBeating = false
    private val startupLoginGraceRunning = AtomicBoolean(false)

    /**
     * 启动 QQ 主进程托管环境。
     * @param loaderMode `zygisk` 或 `xposed`
     * @param fallbackLoader 可选兜底 ClassLoader（Zygisk 模式传 null，等 Application 就绪后直接取宿主 classLoader）
     * @param onLoaderReady debug/shareTrace 钩子回调（release 与 Zygisk 为空实现）
     * @param onBridgeReady debug/shareTrace 发包桥钩子回调（release 与 Zygisk 为空实现）
     */
    fun bootstrap(
        loaderMode: String,
        fallbackLoader: ClassLoader? = null,
        onLoaderReady: (ClassLoader) -> Unit = {},
        onBridgeReady: (QQPetBridge) -> Unit = {},
    ) {
        val process = LoaderProbes.currentProcessName()
        if (loaderMode != HostRuntime.LOADER_ZYGISK && LoaderProbes.isMainProcess(process) == false) {
            PLog.i(TAG, "跳过子进程 $process")
            return
        }
        if (process == null && loaderMode != HostRuntime.LOADER_ZYGISK) {
            PLog.w(TAG, "进程名暂时未知：延后到初始化时再判，并以单实例锁兜底（R10）")
        }
        if (!probed.compareAndSet(false, true)) return

        HostRuntime.loaderMode = loaderMode
        // 尽早通过原生 Application.registerActivityLifecycleCallbacks 记录前台 Activity（零 Xposed 方法 Hook）。
        runCatching { ActivityTracker.installEarly() }.onFailure { PLog.w(TAG, "早期 Activity 跟踪安装失败：${it.message}") }
        if (fallbackLoader != null) LoaderProbes.classLoaderRef = fallbackLoader

        Thread {
            try {
                // Zygisk postAppSpecialize 早于 Application.onCreate，先静默等宿主 Application 就绪
                if (HostRuntime.appContext() == null) {
                    repeat(APP_WAIT_MAX_STEPS) {
                        if (HostRuntime.appContext() != null) return@repeat
                        Thread.sleep(APP_WAIT_STEP_MS)
                    }
                }
                Thread.sleep(PROBE_DELAY_MS + HumanJitter.forSleep(4_000L, 0.5, 2.0))
                init(fallbackLoader, onLoaderReady, onBridgeReady)
            } catch (t: Throwable) {
                PLog.e(TAG, "初始化失败", t)
            }
        }.apply { name = "AsyncWorker-Init"; isDaemon = true; start() }
    }

    private fun init(
        fallback: ClassLoader?,
        onLoaderReady: (ClassLoader) -> Unit,
        onBridgeReady: (QQPetBridge) -> Unit,
    ) {
        // R10：只有主进程、且只有一个进程能跑循环。名字到这时一般已能取到；取不到就全靠单实例锁。
        val process = LoaderProbes.currentProcessName()
        if (LoaderProbes.isMainProcess(process) == false) {
            PLog.i(TAG, "初始化时确认是子进程 $process，不跑循环")
            return
        }
        val ctx0 = HostRuntime.appContext() ?: run { PLog.w(TAG, "拿不到 Application context"); return }
        if (!RunnerLock.acquire(ctx0.filesDir)) {
            PLog.w(TAG, "🔒 另一个实例已持有循环锁（${RunnerLock.holderInfo(ctx0.filesDir)}），本实例 ${process ?: "?"}/${android.os.Process.myPid()} 不跑循环")
            return
        }
        HostRuntime.processName = process ?: "?"
        PLog.i(TAG, "🔒 已持有单实例锁：模式=${HostRuntime.loaderMode} 进程=${HostRuntime.processName} pid=${android.os.Process.myPid()}")

        val loader = LoaderProbes.pick(fallback) ?: ctx0.classLoader ?: fallback
        if (loader == null) {
            PLog.w(TAG, "拿不到可用的 QQ ClassLoader")
            return
        }
        LoaderProbes.classLoaderRef = loader
        buildBridge(loader, onBridgeReady)
        runCatching { ActivityTracker.install(ctx0) }.onFailure { PLog.w(TAG, "Activity 跟踪安装失败：${it.message}") }
        runCatching { onLoaderReady(loader) }.onFailure { PLog.w(TAG, "抓包 hook 安装失败：${it.message}") }

        val ctx = HostRuntime.appContext() ?: run { PLog.w(TAG, "拿不到 Application context"); return }
        val settings = io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(ctx, HostRuntime.SETTINGS)
        // 先恢复再建对象：配置与当日进度的主存在模块自有目录（QQ 重装/清数据不会连带丢）；拿不到就用本地值。
        SideStore.install(ctx)
        SideStore.onRestored = {
            PLog.i(TAG, "🗂 主存回信晚到了：按恢复后的设置重建循环")
            SettingKeys.migrate(settings)
            HostRuntime.rebuildRunner(); HostRuntime.rearmSoon("主存恢复")
            if (HostRuntime.runner != null) {
                SideStore.lastChangedKeys.firstOrNull { it in HostRuntime.careerPreviewKeys }?.let { key ->
                    HostRuntime.alerts.clear(Alerts.CAREER_DONE)
                    val rebuilt = CoreCommands.refreshCareerPreviewAfterSetOpt(key)
                    HostRuntime.sendStatus(HostRuntime.lastState)
                    CoreCommands.maybeFetchCareerPreviewAfterSetOpt(key, rebuilt)
                }
                if (SideStore.lastChangedKeys.any { it in HostRuntime.rankPreviewKeys }) {
                    HostRuntime.alerts.clear(Alerts.RANK_DONE)
                    HostRuntime.rebuildRankPreview()
                    HostRuntime.sendStatus(HostRuntime.lastState)
                }
                if (SideStore.lastChangedKeys.any { it in HostRuntime.cardPreviewKeys }) {
                    HostRuntime.alerts.clear(Alerts.CARD_DONE)
                    if (HostRuntime.runner?.config?.let { it.cardMode || it.fatigueCollectCardsOn } == true) {
                        HostRuntime.refreshCardPreview(forceFetch = false, pushStatus = true)
                    } else {
                        HostRuntime.sendStatus(HostRuntime.lastState)
                    }
                }
            }
            DailyShareScheduler.sync(ctx)
            ProfileLikeScheduler.sync(ctx)
            DailySparkScheduler.onSettingsRestored(SideStore.lastChangedKeys, ctx)
            QQQuickEntry.refreshAll()
            RedPacketRuntime.sync(ctx)
        }
        SideStore.onFriendsRestored = {
            val n = HostRuntime.policy?.adoptFromStore() ?: 0
            if (n > 0) PLog.i(TAG, "👥 已从主存同步恢复 $n 项好友名单配置")
        }
        if (SideStore.requestRestore(ctx, HostRuntime.selfUin)) PLog.i(TAG, "🗂 已从主存恢复设置")
        SettingKeys.migrate(settings).takeIf { it > 0 }?.let {
            PLog.i(TAG, "🔧 设置迁移：改动 $it 项")
            HostRuntime.persist { }
        }
        HostRuntime.policy = FriendPolicy(ctx).also {
            it.adoptFromStore()
            it.migrateSpark().takeIf { n -> n > 0 }?.let { n -> PLog.i(TAG, "🔥 火花名单迁移：改动 $n 项（白名单作废，默认踩所有好友）") }
            it.migrateFriendLists().takeIf { n -> n > 0 }?.let { n -> PLog.i(TAG, "👥 互动名单迁移：改动 $n 项（黑白双名单合并为一份名单 + 模式）") }
        }
        HostRuntime.daily = DailyStore(
            context = ctx,
            unlockOwner = { HostRuntime.service?.session?.boundCareerOwner().orEmpty() },
            accountUin = {
                HostRuntime.service?.selfUin()?.takeIf { it.isNotBlank() && it != "0" }
                    ?: HostRuntime.selfUin.orEmpty()
            },
        ).also { it.adoptFromStore() }
        HostRuntime.onAccountSwitchedFriends = {
            rebuildFriends()
            runCatching { RedPacketRuntime.sync() }
        }
        HostRuntime.installAlerts(ctx)
        rebuildFriends()

        val loggedIn = HostRuntime.service?.isLoggedIn() ?: true
        if (loggedIn) {
            runCatching { HostRuntime.friends?.refreshRosterIfStale() ?: 0 }.onSuccess { if (it > 0) PLog.i(TAG, "👥 好友名册已刷新（$it 人）") }
        } else {
            PLog.w(TAG, "⏳ 启动检测到 QQ 暂未进入已登录态（冷启动常见，跳过名册刷新与探针，稍后宽限复检）")
        }
        HostRuntime.scheduler = AlarmScheduler(ctx, ACTION_TICK)
        HostRuntime.autoEnabled = SettingKeys.bool(settings, SettingKeys.AUTO_ON)
        HostRuntime.rebuildRunner()
        registerCmdReceiver(ctx)
        DailyShareScheduler.sync(ctx)
        ProfileLikeScheduler.sync(ctx)
        DailySparkScheduler.sync(ctx)
        runCatching { RedPacketRuntime.sync(ctx) }.onFailure { PLog.w(TAG, "自动抢红包初始化失败：${it.message}") }
        runCatching { QQQuickEntry.install(ctx) }.onFailure { PLog.w(TAG, "QQ 快捷入口安装失败：${it.message}") }
        startHeartbeat(onBridgeReady)

        if (!loggedIn) {
            val redPacketWanted = SettingKeys.bool(settings, SettingKeys.RED_PACKET_ON)
            if (HostRuntime.autoEnabled) {
                HostRuntime.sendStatus("等待 QQ 登录态恢复…")
                scheduleStartupLoginGrace()
            } else {
                HostRuntime.sendStatus("待命")
                if (HostRuntime.runner?.config?.careerMode == true || redPacketWanted) scheduleStartupLoginGrace()
            }
            return
        }
        selfTest()
        if (HostRuntime.autoEnabled) {
            PLog.i(TAG, "♻️ 检测到自动模式开启，QQ 启动续跑 tick")
            TickDriver.request("resume") { r -> PLog.i(TAG, "续跑 tick → $r") }
        } else {
            HostRuntime.sendStatus("待命")
            HostRuntime.refreshCareerPreview()
        }
    }

    /**
     * QQ 冷启动时 `Application.onCreate` 阶段 `AppRuntime.isLogin()` 常需数秒才异步恢复；
     * 不能同步直接 `stopForOffline()` 误杀托管，先在后台做 8s → 20s → 40s 三次宽限复检（期间零发包）：
     * 一旦恢复登录即补做只读探针与续跑 tick；连续 ~68s 仍未登录才判定真掉线并自动停止托管。
     */
    private fun scheduleStartupLoginGrace() {
        if (!startupLoginGraceRunning.compareAndSet(false, true)) return
        Thread {
            try {
                for ((idx, waitMs) in STARTUP_LOGIN_GRACE_MS.withIndex()) {
                    try { Thread.sleep(waitMs) } catch (_: InterruptedException) { return@Thread }
                    val redPacketWanted = HostRuntime.settings()?.let { SettingKeys.bool(it, SettingKeys.RED_PACKET_ON) } ?: false
                    if (!HostRuntime.autoEnabled && HostRuntime.runner?.config?.careerMode != true && !redPacketWanted) return@Thread
                    val svc = HostRuntime.service
                    if (svc != null && svc.isLoggedIn()) {
                        runCatching { RedPacketRuntime.sync() }
                        if (!HostRuntime.autoEnabled) {
                            HostRuntime.refreshCareerPreview()
                            return@Thread
                        }
                        PLog.i(TAG, "✅ 冷启动登录态已恢复（第 ${idx + 1} 次复检），恢复探针并续跑托管")
                        val uin = runCatching { svc.selfUin() }.getOrDefault("")
                        if (uin.isNotBlank()) {
                            HostRuntime.selfUin = uin
                            HostRuntime.daily?.switchAccount(uin)
                        }
                        runCatching { HostRuntime.friends?.refreshRosterIfStale() ?: 0 }
                            .onSuccess { if (it > 0) PLog.i(TAG, "👥 好友名册已刷新（$it 人）") }
                        selfTest()
                        if (HostRuntime.autoEnabled) {
                            TickDriver.request("resume") { r -> PLog.i(TAG, "续跑 tick → $r") }
                        }
                        return@Thread
                    }
                    PLog.w(TAG, "⏳ 冷启动登录复检第 ${idx + 1}/${STARTUP_LOGIN_GRACE_MS.size} 次仍未登录（零发包）")
                }
                if (HostRuntime.autoEnabled && HostRuntime.service?.isLoggedIn() == false) {
                    PLog.w(TAG, "🛑 冷启动宽限 ${STARTUP_LOGIN_GRACE_MS.sum() / 1000} 秒后 QQ 仍未登录，自动停止托管")
                    HostRuntime.stopForOffline()
                }
            } finally {
                startupLoginGraceRunning.set(false)
            }
        }.apply { name = "AsyncWorker-Sync"; isDaemon = true; start() }
    }

    private fun buildBridge(loader: ClassLoader, onBridgeReady: (QQPetBridge) -> Unit) {
        HostRuntime.profileLikeApi = io.github.juwanhwang.autoqqpet.pet.service.ProfileLikeApi(loader)
        val bridge = QQPetBridge(loader)
        runCatching { onBridgeReady(bridge) }.onFailure { PLog.w(TAG, "原生侧抓包安装失败：${it.message}") }
        HostRuntime.service = QQPetService(bridge)
        HostRuntime.selfUin = bridge.getSelfUin()
    }

    private fun rebuildFriends() {
        val s = HostRuntime.service ?: return
        val p = HostRuntime.policy ?: return
        HostRuntime.friends = FriendManager(
            s, p, HostRuntime.selfUin, HostRuntime.daily, HostRuntime::logLine,
            hireFeedCurrent = { plan -> HostRuntime.settings()?.let { RunnerConfig.hireFeedFromPrefs(it) } == plan },
            pkBlacklistOnLoss = { HostRuntime.settings()?.let { SettingKeys.bool(it, SettingKeys.PK_BLACKLIST_ON_LOSS) } ?: true },
        ).also {
            runCatching { HostRuntime.view.sparkProgress = it.sparkProgress() }
        }
    }

    private fun selfTest() {
        val s = HostRuntime.service ?: return
        val r = PetResult.read { s.readOwnProfile().let { p -> p to s.readValues() } }
        r.getOrNull()?.let { (p, v) ->
            HostRuntime.view.noteValues(v)
            PLog.i(TAG, "✅ 只读探针：宠物=${p.petName} | 心情=${v.feel} 体力=${v.hunger} 清洁=${v.clean} 金币=${v.gold}")
        } ?: PLog.w(TAG, "❌ 只读探针失败：${r.describe()}")
    }

    private fun registerCmdReceiver(ctx: Context) {
        if (receiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ACTION_CMD) CommandRouter.dispatch(intent)
            }
        }
        val tickReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ACTION_TICK) CommandRouter.dispatch(intent)
            }
        }
        try {
            if (BuildConfig.DEBUG) {
                androidx.core.content.ContextCompat.registerReceiver(ctx, receiver, IntentFilter(ACTION_CMD), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
            } else {
                androidx.core.content.ContextCompat.registerReceiver(
                    ctx, receiver, IntentFilter(ACTION_CMD),
                    Store.PERMISSION_BROADCAST, null, androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
                )
            }
            androidx.core.content.ContextCompat.registerReceiver(ctx, tickReceiver, IntentFilter(ACTION_TICK), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            registerAccountKickLogger(ctx)
            receiverRegistered = true
            PLog.i(TAG, "已注册命令广播接收器: $ACTION_CMD（${CommandRouter.names().size} 条命令）")
        } catch (t: Throwable) {
            PLog.e(TAG, "注册广播失败", t)
        }
    }

    /**
     * 只读记录 QQ 进程内下发的账号被踢/强制下线/过期广播（纯标准 BroadcastReceiver，零 Xposed Hook），
     * 过滤掉敏感凭据字段，仅把 title/msg/reason/sameDevice 等原因写入日志，便于定位真实下线原因。
     */
    private fun registerAccountKickLogger(ctx: Context) {
        val filter = IntentFilter().apply {
            addAction("mqq.intent.action.ACCOUNT_KICKED")
            addAction("mqq.intent.action.FORCE_LOGOUT")
            addAction("mqq.intent.action.ACCOUNT_EXPIRED")
            addAction("mqq.intent.action.ACCOUNT_CHANGED")
            addAction("mqq.intent.action.ACCOUNT_UPDATE")
        }
        val kickReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == "mqq.intent.action.ACCOUNT_CHANGED" || action == "mqq.intent.action.ACCOUNT_UPDATE") {
                    io.github.juwanhwang.autoqqpet.hook.cmd.Workers.cmd.execute {
                        // 等 QQ 内部 AppRuntime 切完 UIN（约 1~1.5s）再核验，避免读到切换前的旧 UIN
                        runCatching { Thread.sleep(1_500L) }
                        val liveUin = runCatching { HostRuntime.service?.selfUin() }.getOrNull().orEmpty()
                        HostRuntime.handleAccountChanged(liveUin, "广播:$action")
                    }
                    return
                }
                val detail = formatKickIntent(context ?: ctx, intent)
                HostRuntime.logLine("🚨 收到 QQ 账号下线广播（$action）：$detail")
            }
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                ctx, kickReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { PLog.w(TAG, "账号下线日志监听器注册失败：${it.message}") }
    }

    private fun formatKickIntent(ctx: Context, intent: Intent): String = runCatching {
        val hostLoader = LoaderProbes.classLoaderRef ?: ctx.classLoader
        runCatching { intent.setExtrasClassLoader(hostLoader) }
        val extras = intent.extras ?: return@runCatching "无附加信息"
        runCatching { extras.classLoader = hostLoader }
        val secretKeys = listOf("token", "key", "sig", "stweb", "skey", "a2", "d2", "pwd", "pass")
        val parts = ArrayList<String>()
        val keys = runCatching { extras.keySet().sorted() }.getOrElse {
            listOf("title", "msg", "reason", "uin", "isSameDevice", "isTokenExpired", "type", "errCode", "errorMsg", "kickInfo")
        }
        for (k in keys) {
            val lower = k.lowercase()
            if (secretKeys.any { lower.contains(it) }) continue
            val text = runCatching {
                @Suppress("DEPRECATION")
                val v = extras.get(k) ?: return@runCatching ""
                when (v) {
                    is ByteArray -> "<${v.size}B>"
                    else -> v.toString().replace('\n', ' ').trim().take(160)
                }
            }.getOrDefault("")
            if (text.isNotEmpty()) parts += "$k=$text"
        }
        if (parts.isEmpty()) "无可读字段" else parts.joinToString(" | ")
    }.getOrElse { "读取附加信息失败(${it.javaClass.simpleName}: ${it.message?.take(60)})" }

    private fun startHeartbeat(onBridgeReady: (QQPetBridge) -> Unit) {
        if (heartBeating) return
        heartBeating = true
        Thread {
            while (true) {
                try { Thread.sleep(HEARTBEAT_MS) } catch (_: InterruptedException) { break }
                val liveUin = runCatching { HostRuntime.service?.selfUin() }.getOrNull().orEmpty()
                if (liveUin.isNotBlank() && liveUin != "0" && liveUin != HostRuntime.selfUin) {
                    io.github.juwanhwang.autoqqpet.hook.cmd.Workers.cmd.execute {
                        HostRuntime.handleAccountChanged(liveUin, "心跳巡检")
                    }
                }
                if (HostRuntime.autoEnabled) HostRuntime.sendStatus(HostRuntime.lastState, heartbeat = true)
                healClassLoader(onBridgeReady)
                runCatching { HostRuntime.maybeCfgCheck() }
                runCatching { DailySparkScheduler.maybeCatchUpIfOverdue() }
                runCatching { RedPacketRuntime.sync() }
            }
        }.apply { name = "AsyncWorker-Hb"; isDaemon = true; start() }
    }

    private fun healClassLoader(onBridgeReady: (QQPetBridge) -> Unit) {
        val s = HostRuntime.service ?: return
        if (s.petId.isNotEmpty()) return
        val better = runCatching { LoaderProbes.pick(LoaderProbes.classLoaderRef) }.getOrNull() ?: return
        if (better === LoaderProbes.classLoaderRef) return
        PLog.i(TAG, "🩹 换 ClassLoader 重建发包桥：${System.identityHashCode(LoaderProbes.classLoaderRef)} → ${System.identityHashCode(better)}")
        LoaderProbes.classLoaderRef = better
        runCatching {
            buildBridge(better, onBridgeReady)
            rebuildFriends()
            HostRuntime.rebuildRunner()
            if (HostRuntime.autoEnabled) TickDriver.request("heal") { r -> PLog.i(TAG, "🩹 重建后复查 → $r") }
            else HostRuntime.refreshCareerPreview()
        }.onFailure { PLog.w(TAG, "🩹 重建失败：${it.message?.take(90)}") }
    }
}

package io.github.juwanhwang.autoqqpet.hook

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.hook.cmd.Workers
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.optimizer.CatalogReader
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.TickStatus
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.SideStore
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.SettingsStamp

/**
 * QQ 进程内的全部运行时状态（v1 散落在 ApplicationHook 的 companion 里）。
 *
 * 线程模型（写清楚，避免再出并发双计）：
 *  - `Autoqqpet-Probe`：启动时初始化一次；
 *  - `Autoqqpet-Tick`（[Workers.tick] 单线程）：tick 只经 [TickDriver.request] 进来（闸门：在跑/排着就丢弃，不排队）；
 *  - `Autoqqpet-Cmd`（[Workers.cmd] 小线程池）：其余调试/查询命令，可能与 tick 并行，所以 AutoRunner 内部还有 TICK_LOCK 兜底（失败即丢弃）；
 *  - `Autoqqpet-Heartbeat`：每 60s 发一帧心跳快照，**只读** [view]/DailyStore，不发网络请求；
 *  - 主线程：AlarmScheduler 的 Handler 只投递 tick 广播。
 * 本对象的可变字段都是 @Volatile，写入只发生在初始化/重建（Probe 或 Tick 线程）。
 */
object HostRuntime {
    private const val TAG = "Autoqqpet"
    const val SETTINGS = "autoqqpet_settings"
    const val ACTION_STATUS = "io.github.juwanhwang.autoqqpet.STATUS"
    const val LOADER_ZYGISK = "zygisk"
    const val LOADER_XPOSED = "xposed"

    /** 当前注入模式（zygisk / xposed），随心跳快照上报给界面与诊断页。 */
    @Volatile var loaderMode: String = LOADER_XPOSED

    /** 模块 App 预置的打开主界面 PendingIntent（QQ 快捷入口用它绕过 HMA 与 Android 14+ BAL）。 */
    @Volatile var openAppPendingIntent: android.app.PendingIntent? = null

    @Volatile var service: QQPetService? = null
    @Volatile var profileLikeApi: io.github.juwanhwang.autoqqpet.pet.service.ProfileLikeApi? = null
    @Volatile var selfUin: String? = null
    @Volatile var policy: FriendPolicy? = null
    @Volatile var friends: FriendManager? = null
    @Volatile var daily: DailyStore? = null
    @Volatile var runner: AutoRunner? = null
    @Volatile var scheduler: Scheduler? = null
    @Volatile var autoEnabled = false
    /** 因 QQ 多次请求失败自动停止托管（用户手动重新开启或手动暂停时清零）。 */
    @Volatile var offlineStopped = false

    /** 跨 runner 重建保留的提醒与视图（重建只换配置，不该把提醒与最近读数清掉）。 */
    val alerts = Alerts()
    val view = RunnerView {
        alerts.clear(Alerts.CAREER_DONE)
        alerts.clear(Alerts.RANK_DONE)
    }
    /** 每日分享全局防并发锁（手动操作与定时检查共用，避免并发双发）。 */
    val dailyShareLock = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 好友名片赞全局防并发锁（手动与定时共用）。 */
    val profileLikeLock = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 模式切换代号（每次手动/外部变更 adv_mode 递增，用于防开职业完成自动切挡误覆盖用户新模式）。 */
    val modeEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val modeSwitchLock = Any()
    /** QQ 侧设置读写与广播串行锁（[persist] 与 [SideStore.applySettings] 共用；严格作为 [modeSwitchLock] 内层锁防死锁）。 */
    val settingsLock = Any()
    @Volatile private var lastObservedMode: String? = null
    /** 职业树预览只读拉取节流（防连续点击狂发 0x9b62_1；按账号隔离防切号被旧号节流拦住）。 */
    private const val CAREER_PREVIEW_THROTTLE_MS = 15_000L
    private const val CAREER_PREVIEW_STALE_MS = 60_000L
    internal val careerPreviewKeys = setOf(
        SettingKeys.ADV_MODE.key, SettingKeys.CAREER_TARGET.key,
        SettingKeys.CAREER_AFTER_DONE.key, SettingKeys.CAREER_HIDDEN_PUSH_TIRED.key,
        SettingKeys.JOB_AUTO_UNLOCK_ON.key, SettingKeys.JOB_AUTO_UNLOCK_SCOPE.key,
        SettingKeys.JOB_UNLOCK_MAX_SINGLE.key, SettingKeys.JOB_UNLOCK_MAX_DAILY.key,
        SettingKeys.GOLD_RESERVE.key,
    )
    internal val rankPreviewKeys = setOf(
        SettingKeys.ADV_MODE.key, SettingKeys.RANK_TRACK.key,
        SettingKeys.RANK_AFTER_DONE.key, SettingKeys.RANK_PK_ON.key,
        SettingKeys.RANK_TURBO_ON.key, SettingKeys.RANK_TARGET_WEEK.key,
    )
    internal val cardPreviewKeys = setOf(
        SettingKeys.ADV_MODE.key,
        SettingKeys.CARD_TRACK.key,
        SettingKeys.CARD_CAREER.key,
        SettingKeys.CARD_SCHOOL_STAGE.key,
        SettingKeys.CARD_SCHOOL_GRADE.key,
        SettingKeys.CARD_STUDY_ATTR.key,
        SettingKeys.CARD_STUDY_GRADUATE_ON.key,
        SettingKeys.CARD_STRATEGY.key,
        SettingKeys.CARD_FREE_REFRESH.key,
        SettingKeys.CARD_TICKET_REFRESH.key,
        SettingKeys.CARD_AFTER_DONE.key,
        SettingKeys.FATIGUE_ACTION.key,
        SettingKeys.HEAVY_FATIGUE_ACTION.key,
    )
    private val careerPreviewLock = Any()
    private val cardPreviewLock = Any()
    private val accountSwitchLock = Any()
    @Volatile private var lastCareerPreviewFetchAt = 0L
    @Volatile private var lastCareerPreviewFetchOwner = ""
    @Volatile private var lastCardPreviewFetchAt = 0L
    @Volatile private var lastCardPreviewFetchOwner = ""
    @Volatile private var lastCardPreviewFetchScope = ""
    /** 切号后重建 FriendManager 的回调（由 HostEntry 注入）。 */
    @Volatile internal var onAccountSwitchedFriends: (() -> Unit)? = null
    /** 仅单测注入 Context 使用；生产环境恒为 null。 */
    @Volatile internal var testContextOverride: Context? = null

    internal fun resetCareerPreviewThrottleForTest() {
        synchronized(careerPreviewLock) {
            lastCareerPreviewFetchAt = 0L
            lastCareerPreviewFetchOwner = ""
        }
        synchronized(cardPreviewLock) {
            lastCardPreviewFetchAt = 0L
            lastCardPreviewFetchOwner = ""
            lastCardPreviewFetchScope = ""
        }
    }

    /**
     * 实时切号感知入口（由 `mqq.intent.action.ACCOUNT_CHANGED` 广播或 60s 心跳巡检触发）：
     *  - 同号不重复动作；
     *  - 换号时先上交旧号日账本，再清空旧号 petId/内存视图/目录缓存，切入新号独立 `DailyStore` 并重建 runner；
     *  - 托管开启时立即取消旧闹钟并触发新号 `tick`（不等旧号任务到期）；暂停时同步做只读资料与职业树刷新。
     */
    fun handleAccountChanged(detectedUin: String?, source: String): Boolean {
        val newUin = DailyStore.normalizeUin(detectedUin)
        if (newUin.isEmpty()) return false
        val oldUin: String
        synchronized(accountSwitchLock) {
            val prev = DailyStore.normalizeUin(selfUin)
            if (prev == newUin) return false
            oldUin = prev
            selfUin = newUin
            service?.session?.clearBinding()
            daily?.switchAccount(newUin)
            view.resetForAccountSwitch(newUin)
            CatalogReader.invalidate("account_switch")
            resetCareerPreviewThrottleForTest()
            runCatching { onAccountSwitchedFriends?.invoke() }
            rebuildRunner(preserveNetHealth = false)
        }
        logLine("🔄 检测到 QQ 切换账号（$source）：${oldUin.ifEmpty { "未知" }} → $newUin，已切换独立日账本并重置运行态")
        runCatching { daily?.syncUpNow() }
        runCatching { policy?.syncUp() }
        val svc = service
        val loggedIn = svc?.isLoggedIn() ?: true
        if (!loggedIn) {
            sendStatus("等待新账号登录态恢复…")
            return true
        }
        runCatching { friends?.refreshRosterIfStale() }
        if (autoEnabled) {
            runCatching { scheduler?.cancel() }
            sendStatus("已切号，正在评估新账号…")
            TickDriver.request("account-switch") { r -> PLog.i(TAG, "🔄 切号后立即评估 → $r") }
        } else {
            runCatching {
                svc?.readOwnProfile()?.let { p ->
                    val v = svc.readValues()
                    view.noteValues(v)
                    PLog.i(TAG, "🔄 切号只读探针：宠物=${p.petName} | 体力=${v.hunger} 清洁=${v.clean} 金币=${v.gold}")
                }
            }
            refreshCareerPreview(forceFetch = true)
            sendStatus("待命")
        }
        return true
    }

    /** 当前活跃宠物/账号标识（零网络读内存，用于隔离多号职业树缓存）。 */
    internal fun currentCareerOwner(): String =
        service?.session?.careerOwner() ?: selfUin.orEmpty()

    internal fun careerPreviewStale(now: Long = System.currentTimeMillis()): Boolean =
        view.jobTree == null || currentCareerOwner() != view.jobTreeOwner ||
            now - view.jobTreeAt !in 0L until CAREER_PREVIEW_STALE_MS

    private fun currentCareerTargetIfActive(): CareerPlanner.CareerTarget? {
        val cfg = runner?.config
        if (cfg != null) return if (cfg.careerMode) cfg.careerTarget else null
        val sp = settings() ?: return null
        if (SettingKeys.string(sp, SettingKeys.ADV_MODE) != "career") return null
        return CareerPlanner.CareerTarget.of(SettingKeys.string(sp, SettingKeys.CAREER_TARGET))
    }

    /** 使用已缓存的 `view.jobTree` 零发包即时重算 `view.careerSnapshot`（切目标/切入开职业立即可见；切号自动失效旧缓存）。 */
    fun rebuildCareerPreviewFromCache(reasonOverride: String? = null): Boolean {
        val owner = currentCareerOwner()
        view.ensureJobTreeOwner(owner)
        val target = currentCareerTargetIfActive() ?: return false
        if (owner != view.jobTreeOwner) return false
        val rawTree = view.jobTree ?: return false
        val studyDetails = view.studyAlbumDetails.mapValues { it.value.detail }
        val tree = if (studyDetails.isNotEmpty()) {
            rawTree.withHiddenGildedFallbacksFromAlbums(view.studyAlbumList, studyDetails)
        } else {
            rawTree
        }
        val unlock = StatusSnapshot.buildUnlockSummary(runner?.config, daily, view.unlockSummary)
        view.unlockSummary = unlock
        val at = view.jobTreeAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        val cfg = runner?.config
        view.careerSnapshot = CareerPlanner.buildProgressSnapshot(
            tree = tree,
            target = target,
            unlock = unlock,
            reasonOverride = reasonOverride,
            nowMs = at,
            courses = view.cachedCourses,
            studyBrake = cfg?.studyBrake ?: "no10",
            hiddenPushTired = cfg?.careerHiddenPushTired == true,
        )
        return true
    }

    /**
     * 轻量只读刷新开职业进度预览（仅走只读 `0x9b62_1`，绝不触发任何写包）：
     * - 切号自动清理旧号缓存；已有同号缓存先立刻按当前 `careerTarget` 重算快照；
     * - 无缓存、`forceFetch=true` 或缓存超过 60s 时拉取一次职业树（非强刷受同号 15s 节流保护）；
     * - 异步拉树返回时若用户已切出开职业模式，仅缓存职业树，不覆写快照也不误推状态。
     */
    fun refreshCareerPreview(
        forceFetch: Boolean = false,
        sync: Boolean = false,
        pushStatus: Boolean = !sync,
        gatewayOverride: JobTreeGateway? = null,
    ): Boolean {
        val owner = currentCareerOwner()
        view.ensureJobTreeOwner(owner)
        val target = currentCareerTargetIfActive() ?: return false
        // 不用通用预览覆盖刚刚由调度写入的具体原因（如课前补给受阻）。
        val hasSnapshot = owner == view.jobTreeOwner && view.careerSnapshot?.target == target.key && view.jobTree != null
        val cachedRebuilt = hasSnapshot || rebuildCareerPreviewFromCache()
        val now = System.currentTimeMillis()
        if (!forceFetch && !careerPreviewStale(now)) return cachedRebuilt
        val throttledSameOwner = (owner.isEmpty() || owner == lastCareerPreviewFetchOwner) &&
            (now - lastCareerPreviewFetchAt in 0L until CAREER_PREVIEW_THROTTLE_MS)
        if (!forceFetch && throttledSameOwner) return cachedRebuilt

        fun doFetch(): Boolean {
            val host = service
            val gw = gatewayOverride ?: host?.jobTree ?: return cachedRebuilt
            val fetchOwner = currentCareerOwner()
            if (currentCareerTargetIfActive() == null) return false
            val ready = gatewayOverride != null || (fetchOwner.isNotBlank() && host?.isLoggedIn() == true)
            val fetchStart = System.currentTimeMillis()
            synchronized(careerPreviewLock) {
                val sameOwner = fetchOwner.isEmpty() || fetchOwner == lastCareerPreviewFetchOwner
                if (!forceFetch && sameOwner && fetchStart - lastCareerPreviewFetchAt in 0L until CAREER_PREVIEW_THROTTLE_MS) {
                    return cachedRebuilt
                }
                lastCareerPreviewFetchAt = fetchStart
                lastCareerPreviewFetchOwner = fetchOwner
            }
            val priorTree = view.jobTree
            val res = if (ready) runCatching { gw.fetchTree() }.getOrNull() else null
            synchronized(careerPreviewLock) {
                // 切号/重建桥/较新的读树已完成时，旧请求不能把 A 的结果挂到 B 或覆盖新决策。
                val latestOwner = currentCareerOwner()
                val firstBinding = fetchOwner.isNotEmpty() && ':' !in fetchOwner && latestOwner.startsWith("$fetchOwner:")
                if (host !== service || (fetchOwner != latestOwner && !firstBinding)) return false
                if (lastCareerPreviewFetchAt != fetchStart || view.jobTree !== priorTree) return false
                lastCareerPreviewFetchOwner = latestOwner
                if (res is PetResult.Ok) {
                    view.noteJobTree(res.value, owner = latestOwner)
                    RunnerView.clearResolvedCareerAlert(alerts, res.value)
                    if (!rebuildCareerPreviewFromCache()) return false
                } else {
                    // 冷启动读取失败时给出可操作的提示，保留同号旧进度和真实时间戳。
                    val activeTarget = currentCareerTargetIfActive() ?: return false
                    view.ensureJobTreeOwner(latestOwner)
                    if (view.jobTree != null) return cachedRebuilt
                    view.careerSnapshot = CareerPlanner.CareerProgressSnapshot(
                        at = 0L, target = activeTarget.key, phase = "error", activeAttr = "", activeName = "",
                        reason = "职业树读取失败，请确认 QQ 已登录后点「同步」重试", hidden = emptyList(), master = null,
                    )
                }
            }
            if (pushStatus) sendStatus(lastState)
            return res is PetResult.Ok
        }

        if (sync) return doFetch()
        Workers.cmd.execute { runCatching { doFetch() } }
        return cachedRebuilt
    }

    /** 读取当前登录 QQ 号、SVIP 状态与好友列表快照（给 UI 勾选好友用）。 */
    fun fetchProfileLikeFriendSnapshot(): io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot? {
        val api = profileLikeApi ?: return null
        if (!api.isLoggedIn()) return null
        val uin = api.currentAccountUin() ?: return null
        val svip = api.isSvip()
        val merged = LinkedHashMap<String, io.github.juwanhwang.autoqqpet.pet.service.ProfileFriend>()
        api.fetchAllFriends().forEach { merged[it.uin] = it }
        // 若 QQNT 接口返回偏少或异常，顺手补齐当前账号宠物名册中已知好友（不覆盖已有备注名）
        runCatching {
            policy?.roster(uin).orEmpty().forEach { (fuin, name) ->
                if (fuin != uin && fuin.all(Char::isDigit) && fuin !in merged) {
                    merged[fuin] = io.github.juwanhwang.autoqqpet.pet.service.ProfileFriend(fuin, name.ifBlank { fuin })
                }
            }
        }
        return io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot(
            selfUin = uin,
            svip = svip,
            fetchedAt = System.currentTimeMillis(),
            friends = merged.values.sortedBy { it.name.lowercase() },
        )
    }

    /** 执行一轮好友名片赞（按当前登录 QQ 号取其专属名单；普通 10 赞 / SVIP 20 赞）。 */
    fun runProfileLike(
        manual: Boolean,
        overrideTargetsJson: String? = null,
        onProgress: (String) -> Unit = {},
    ): io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeRunner.Result {
        val api = profileLikeApi
            ?: return io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeRunner.Result(
                "", false, 0, 0, 0, 0, skipped = true, summary = "QQ 名片赞通道尚未就绪",
            )
        val targetsJson = overrideTargetsJson?.takeIf { it.isNotBlank() }
            ?: settings()?.let { SettingKeys.string(it, SettingKeys.PROFILE_LIKE_TARGETS) }.orEmpty()
        val nameLookup = runCatching {
            api.fetchAllFriends().associate { it.uin to it.name }
        }.getOrDefault(emptyMap())
        val runner = io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeRunner(
            daily = daily,
            client = io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeRunner.clientOf(api),
            inFlight = profileLikeLock,
        )
        return runner.run(targetsJson = targetsJson, manual = manual, nameLookup = nameLookup, onProgress = onProgress)
    }

    const val ALERT_PREFS = "autoqqpet_alerts"
    private const val KEY_DISMISSED = "dismissed"
    /** R7：新版本第一轮清掉旧版按附件数挂的信箱提醒（一次性标记）。 */
    private const val KEY_MAIL_RESET = "mail_reset_v2"

    /**
     * 启动时（第一轮 tick 之前）：接上“划掉”持久化，并做 R7 一次性清理——
     * 旧版把 0x9c11 的“带附件邮件数”当可领数挂提醒（真机 6 封全是领完的历史邮件），新版只认 0x9c19 的结果。
     */
    fun installAlerts(ctx: Context) {
        val sp = io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(ctx, ALERT_PREFS)
        alerts.loadDismissed(Alerts.decode(sp.getString(KEY_DISMISSED, "")))
        alerts.persist = { m -> sp.edit().putString(KEY_DISMISSED, Alerts.encode(m)).apply() }
        if (!sp.getBoolean(KEY_MAIL_RESET, false)) {
            alerts.clear(Alerts.MAIL); alerts.forgetDismissed(Alerts.MAIL); view.mailClaimable = -1
            sp.edit().putBoolean(KEY_MAIL_RESET, true).apply()
            logLine("📮 新版本第一轮：清掉旧版按附件数挂的信箱提醒（以后只认一键领取的结果）")
        }
    }

    /** 本进程名（持锁后记下，快照/诊断用；R10）。 */
    @Volatile var processName: String = "?"

    /** 最近一次配置一致性自检（R10）。 */
    @Volatile var cfgCheck: io.github.juwanhwang.autoqqpet.optimizer.CfgCheck.Result? = null
    @Volatile private var lastPersistAt = 0L
    @Volatile private var lastCfgCheckAt = 0L
    private const val CFG_CHECK_EVERY_MS = 5 * 60_000L

    /** 心跳线程每帧调：顺手按 2 分钟节流补拉一次主存设置（暂停/长任务期间也能同步未送达 UI 编辑），并每 5 分钟做一次配置自检。 */
    fun maybeCfgCheck() {
        runCatching { SideStore.refreshSettingsIfDue() }
        if (System.currentTimeMillis() - lastCfgCheckAt < CFG_CHECK_EVERY_MS) return
        runCfgCheck(heal = true)
    }

    /**
     * 磁盘 prefs vs 内存缓存 vs runner 配置（R10）。刚写过设置的 3 秒内 apply 可能还没落盘，那时先不判。
     * [heal]：内存与磁盘一致、只有 runner 落后 → 重建 runner（rebuild 时机漏了的自愈）。
     */
    fun runCfgCheck(heal: Boolean): io.github.juwanhwang.autoqqpet.optimizer.CfgCheck.Result? {
        val ctx = appContext() ?: return null
        val sp = settings() ?: return null
        val now = System.currentTimeMillis()
        if (now - lastPersistAt < 3_000L) return cfgCheck
        lastCfgCheckAt = now
        val file = java.io.File(ctx.applicationInfo.dataDir, "shared_prefs/$SETTINGS.xml")
        val disk = runCatching { io.github.juwanhwang.autoqqpet.store.PrefsXml.parse(file.readText()) }.getOrNull()
        var r = io.github.juwanhwang.autoqqpet.optimizer.CfgCheck.compare(disk, sp.all, runner?.config, now)
        if (heal && r.diskRead && r.diskVsMemory.isEmpty() && r.runnerVsDisk.isNotEmpty()) {
            PLog.w(TAG, "🩺 配置自检：runner 落后于设置（${r.runnerVsDisk.joinToString("；")}），重建")
            rebuildRunner()
            r = io.github.juwanhwang.autoqqpet.optimizer.CfgCheck.compare(disk, sp.all, runner?.config, now)
        }
        if (!r.ok && r.line() != cfgCheck?.line()) PLog.w(TAG, "🩺 配置自检：${r.line()}")
        cfgCheck = r
        return r
    }

    /** 最后一次对外播报的业务状态，心跳帧复用它。 */
    @Volatile var lastState: String = "待命"

    fun appContext(): Context? = testContextOverride ?: try {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context
    } catch (_: Throwable) { null }

    fun settings(): SharedPreferences? = appContext()?.let {
        io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(it, SETTINGS)
    }

    /** 屏幕是否亮着（息屏暂停读它，在 QQ 进程侧查 PowerManager）；查不到按亮着算，宁可不停也不能误停。 */
    fun screenOn(): Boolean = runCatching {
        val ctx = appContext() ?: return true
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        pm?.isInteractive ?: true
    }.getOrDefault(true)

    /** 日志一个出口：logcat + 按天日志文件。 */
    fun logLine(msg: String) {
        PLog.i(TAG, msg)
        runCatching { daily?.pushEvent(msg) }
    }

    /** 按持久化设置(重)建 runner。配置自检/主存恢复重建时保留网络故障计数与起始时刻，避免把 `net_bad_at` 误清零。 */
    fun rebuildRunner(preserveNetHealth: Boolean = true) {
        val s = service ?: return
        val d = daily ?: return
        val sched = scheduler ?: return
        val sp = settings() ?: return
        val prevNetHealth = if (preserveNetHealth) runner?.networkHealthSnapshot() else null
        (sched as? AlarmScheduler)?.alarmClock = SettingKeys.bool(sp, SettingKeys.ALARM_CLOCK_ON)
        var cfg = RunnerConfig.fromPrefs(sp)
        // 兜底锁定目标冲榜周：即使通过外部恢复/手动改配置进入 rank 且 rank_target_week=0，也立刻锁定本周/下周，防决战周日误判为蓄力周日
        if (cfg.rankMode && cfg.rankTargetWeekMonday <= 0) {
            val lockedWeek = io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.defaultTargetWeekMonday(System.currentTimeMillis())
            persist(setOf(SettingKeys.RANK_TARGET_WEEK.key)) { ed ->
                SettingKeys.put(ed, SettingKeys.RANK_TARGET_WEEK, lockedWeek)
            }
            cfg = cfg.copy(rankTargetWeekMonday = lockedWeek)
        }
        val epoch = synchronized(modeSwitchLock) {
            val prev = lastObservedMode
            val targetChanged = cfg.careerMode && runner?.config?.let { it.careerMode && it.careerTarget != cfg.careerTarget } == true
            val rankTrackChanged = cfg.rankMode && runner?.config?.let { it.rankMode && it.rankTrack != cfg.rankTrack } == true
            val cardCareerChanged = cfg.cardMode && runner?.config?.let {
                it.cardMode && (
                    it.cardTrack != cfg.cardTrack ||
                        it.cardCareer != cfg.cardCareer ||
                        it.cardSchoolStage != cfg.cardSchoolStage ||
                        it.cardSchoolGrade != cfg.cardSchoolGrade ||
                        it.cardStudyAttr != cfg.cardStudyAttr ||
                        it.cardStudyGraduateOn != cfg.cardStudyGraduateOn
                    )
            } == true
            if ((prev != null && prev != cfg.mode) || targetChanged || rankTrackChanged || cardCareerChanged) {
                modeEpoch.incrementAndGet()
            }
            lastObservedMode = cfg.mode
            modeEpoch.get()
        }
        runner = AutoRunner(
            s, d, friends, policy, sched, cfg, ::logLine, alerts, view,
            pushCatalog = ::sendCatalog,
            liveScheduleJson = { settings()?.getString(Schedule.PREF_KEY, "") ?: "" },
            pullSettings = { SideStore.refreshSettings() },
            jobCache = jobCache,
            screenInteractive = { screenOn() },
            checkDailySchedulers = {
                runCatching { ProfileLikeScheduler.maybeCatchUpIfOverdue() }
                runCatching { DailySparkScheduler.maybeCatchUpIfOverdue() }
            },
            modeEpoch = epoch,
            onCareerDone = { targetMode, expectedEpoch, reason ->
                autoSwitchFromCareer(targetMode, expectedEpoch, reason)
            },
            onRankDone = { targetMode, expectedEpoch, reason ->
                autoSwitchFromRank(targetMode, expectedEpoch, reason)
            },
            onCardDone = { targetMode, expectedEpoch, reason ->
                autoSwitchFromCard(targetMode, expectedEpoch, reason)
            },
            onTimedModeReturn = { targetMode, expectedEpoch, reason ->
                autoSwitchTimedMode(targetMode, expectedEpoch, reason)
            },
            onStatusChanged = { st -> sendStatus(st) },
        ).also { created ->
            if (prevNetHealth != null) created.restoreNetworkHealth(prevNetHealth.first, prevNetHealth.second)
        }
        if (cfg.rankMode) rebuildRankPreview()
        PLog.i(TAG, "🎯 当前配置：${cfg.summary()}")
    }

    /**
     * 岗位目录持久缓存（QQ 侧，R3）：每轮读到的职业按职业合并进来；某职业读失败时回落到这里。
     * 冷启动时模块 App 那份 `work_catalog`（joblist 全量）会随主存回信灌进来（只补缺的职业，不覆盖新读数）。
     */
    val jobCache = object : CatalogReader.JobCache {
        private fun sp() = appContext()?.let {
            io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(it, CATALOG_PREFS)
        }
        override fun load(): String = sp()?.getString("jobs", "") ?: ""
        override fun save(json: String) { sp()?.edit()?.putString("jobs", json)?.apply() }
    }
    const val CATALOG_PREFS = "autoqqpet_catalog"

    /** 模块 App 送来的 `work_catalog`（Tier 串）→ 只补 QQ 侧缓存里没有的职业。@return 补了几个职业。 */
    fun seedJobCache(tierText: String, owner: String): Int = synchronized(jobCache) {
        if (owner.isBlank() || owner != currentCareerOwner()) return 0
        val add = CatalogReader.JobCache.fromTiers(JobCatalog.decode(tierText))
        if (add.isEmpty()) return 0
        val raw = jobCache.loadFor(owner)
        val have = CatalogReader.JobCache.decode(raw)
        val missing = add.filter { (k, v) ->
            val prev = have[k]
            prev == null || (prev.second.none { it.v2701EventId.isNotEmpty() } && v.second.any { it.v2701EventId.isNotEmpty() })
        }
        if (missing.isEmpty()) return 0
        val root = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: org.json.JSONObject()
        val enc = org.json.JSONObject(CatalogReader.JobCache.encode(LinkedHashMap(have).apply { putAll(missing) }, System.currentTimeMillis()))
        jobCache.save(root.put("owner", owner).put("careers", enc.get("careers")).put("at", enc.get("at")).toString())
        missing.size
    }

    /** 写设置（QQ 侧生效的那份）并上交主存；[changedKeys] 用于标明本次实际变更键，避免顺带拿陈旧键覆盖主存。 */
    fun persist(changedKeys: Set<String> = emptySet(), block: (SharedPreferences.Editor) -> Unit) {
        val sp = settings() ?: return
        synchronized(settingsLock) {
            val now = System.currentTimeMillis()
            lastPersistAt = now
            val ed = sp.edit()
            block(ed)
            ed.putLong(io.github.juwanhwang.autoqqpet.store.SettingsStamp.KEY, now)
            ed.apply()
            runCatching { SideStore.backupSettings(sp, changedKeys) }
        }
    }

    /**
     * 手动切换干活模式（`adv` 命令 / `setopt adv_mode` 共用）：
     * - 从非开职业模式切入 `career` 时，自动持久化 `career_prev_mode` 供完成后切回；
     * - 递增 [modeEpoch] 防止旧的开职业完成回调误覆盖用户刚切的新模式；
     * - 切到 `preset` 时重置排班游标。
     */
    fun setManualAdvMode(newMode: String, stamp: Long = 0L, previousMode: String = ""): Boolean = synchronized(modeSwitchLock) {
        val def = SettingKeys.ADV_MODE
        val coerced = SettingKeys.coerce(def, newMode) as? String ?: return false
        val sp = settings() ?: return false
        val oldMode = synchronized(settingsLock) {
            val last = sp.getLong(SettingsStamp.MODE, 0L)
            if (stamp > 0L && stamp <= last) return false
            val old = SettingKeys.string(sp, def)
            val prevKey = SettingKeys.CAREER_PREV_MODE
            val prev = previousMode.takeIf { stamp > 0L && it in prevKey.choices } ?: old
            val savePrev = coerced == "career" && prev in prevKey.choices
            val rankPrevKey = SettingKeys.RANK_PREV_MODE
            val rankPrev = previousMode.takeIf { stamp > 0L && it in rankPrevKey.choices } ?: old
            val saveRankPrev = coerced == "rank" && rankPrev in rankPrevKey.choices
            val cardPrevKey = SettingKeys.CARD_PREV_MODE
            val cardPrev = previousMode.takeIf { stamp > 0L && it in cardPrevKey.choices } ?: old
            val saveCardPrev = coerced == "card" && cardPrev in cardPrevKey.choices
            val nowMs = System.currentTimeMillis()
            val storedWeek = SettingKeys.int(sp, SettingKeys.RANK_TARGET_WEEK)
            val todayDay = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay().toInt()
            val needRankWeek = coerced == "rank" && (old != "rank" || storedWeek <= 0 || todayDay - storedWeek > 6)
            val newRankWeek = if (needRankWeek) io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.defaultTargetWeekMonday(nowMs) else storedWeek
            val storedReturnAt = SettingKeys.long(sp, SettingKeys.MODE_RETURN_AT)
            val storedReturnFrom = SettingKeys.string(sp, SettingKeys.MODE_RETURN_FROM)
            val clearReturn = storedReturnAt > 0L && (storedReturnFrom.isBlank() || storedReturnFrom != coerced)
            val changed = buildSet {
                // 连点后可能刚好又选回 QQ 当前模式，仍要确认最新点击，防旧命令稍后生效。
                if (stamp > 0L || !sp.contains(def.key) || old != coerced) add(def.key)
                if (savePrev && (!sp.contains(prevKey.key) || SettingKeys.string(sp, prevKey) != prev)) add(prevKey.key)
                if (saveRankPrev && (!sp.contains(rankPrevKey.key) || SettingKeys.string(sp, rankPrevKey) != rankPrev)) add(rankPrevKey.key)
                if (saveCardPrev && (!sp.contains(cardPrevKey.key) || SettingKeys.string(sp, cardPrevKey) != cardPrev)) add(cardPrevKey.key)
                if (needRankWeek && (!sp.contains(SettingKeys.RANK_TARGET_WEEK.key) || storedWeek != newRankWeek)) add(SettingKeys.RANK_TARGET_WEEK.key)
                if (clearReturn) {
                    add(SettingKeys.MODE_RETURN_AT.key)
                    add(SettingKeys.MODE_RETURN_TO.key)
                    add(SettingKeys.MODE_RETURN_FROM.key)
                }
            }
            if (changed.isNotEmpty()) {
                persist(changed) { ed ->
                    SettingKeys.put(ed, def, coerced)
                    if (savePrev) SettingKeys.put(ed, prevKey, prev)
                    if (saveRankPrev) SettingKeys.put(ed, rankPrevKey, rankPrev)
                    if (saveCardPrev) SettingKeys.put(ed, cardPrevKey, cardPrev)
                    if (needRankWeek) SettingKeys.put(ed, SettingKeys.RANK_TARGET_WEEK, newRankWeek)
                    if (clearReturn) {
                        SettingKeys.put(ed, SettingKeys.MODE_RETURN_AT, 0L)
                        SettingKeys.put(ed, SettingKeys.MODE_RETURN_TO, "")
                        SettingKeys.put(ed, SettingKeys.MODE_RETURN_FROM, "")
                    }
                    if (stamp > 0L) ed.putLong(SettingsStamp.MODE, stamp)
                    else if (last > 0L) ed.putLong(SettingsStamp.MODE, maxOf(last + 1, System.currentTimeMillis()))
                }
            }
            old
        }
        modeEpoch.incrementAndGet()
        lastObservedMode = coerced
        if (coerced == "preset") daily?.setSchedule(0, 0)
        if (coerced == "career" || oldMode != coerced) {
            alerts.clear(Alerts.CAREER_DONE)
            view.careerSnapshot = null
        }
        if (coerced == "rank" || oldMode != coerced) {
            alerts.clear(Alerts.RANK_DONE)
            view.rankSnapshot = null
        }
        if (coerced == "card" || oldMode != coerced) {
            alerts.clear(Alerts.CARD_DONE)
        }
        true
    }

    /** 依据当前设置与缓存数值立即重建冲榜预览快照（零网络请求，切模式/切赛道即时可见）。 */
    fun rebuildRankPreview(): Boolean {
        val sp = settings() ?: return false
        val cfg = runner?.config ?: RunnerConfig.fromPrefs(sp)
        if (!cfg.rankMode) {
            view.rankSnapshot = null
            return false
        }
        val d = daily
        val rounds = if (cfg.rankTrack == io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.Track.WORK) {
            d?.count("work") ?: 0
        } else {
            d?.count("study") ?: 0
        }
        val busyLabel = view.story?.takeIf { it.remainingSeconds > 0 }?.let {
            d?.pendingName()?.ifBlank { view.externalName.ifBlank { it.kindPrefix } } ?: it.kindPrefix
        }.orEmpty()
        view.rankSnapshot = io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.buildPreviewSnapshot(
            track = cfg.rankTrack,
            nowMs = System.currentTimeMillis(),
            targetWeekMonday = cfg.rankTargetWeekMonday,
            gold = view.values?.gold?.toInt() ?: 0,
            todayRounds = rounds,
            busyLabel = busyLabel,
        )
        return true
    }

    /**
     * 一键冲榜定榜完成后的自动切挡（严格防误覆盖）：
     * 在锁内验证 `modeEpoch == expectedEpoch` 且当前持久化 `adv_mode == "rank"`；
     * 清零 `rank_target_week` 避免下次手动开冲榜沿用旧周，并自动切回设定模式。
     */
    fun autoSwitchFromRank(targetMode: String, expectedEpoch: Long, reason: String): Boolean {
        val sanitized = AutoRunner.resolveAfterDoneMode(targetMode, "auto")
        val switched = synchronized(modeSwitchLock) {
            val sp = settings() ?: return false
            val curMode = SettingKeys.string(sp, SettingKeys.ADV_MODE)
            if (modeEpoch.get() != expectedEpoch || curMode != "rank") {
                logLine("🛡 用户已手动切换模式，跳过冲榜定榜自动切挡（当前=${advModeCn(curMode)}，期望代号=$expectedEpoch/当前=${modeEpoch.get()}）")
                return false
            }
            persist(
                setOf(
                    SettingKeys.ADV_MODE.key,
                    SettingKeys.RANK_TARGET_WEEK.key,
                    SettingKeys.MODE_RETURN_AT.key,
                    SettingKeys.MODE_RETURN_TO.key,
                    SettingKeys.MODE_RETURN_FROM.key,
                ),
            ) { ed ->
                SettingKeys.put(ed, SettingKeys.ADV_MODE, sanitized)
                SettingKeys.put(ed, SettingKeys.RANK_TARGET_WEEK, 0)
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_AT, 0L)
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_TO, "")
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_FROM, "")
            }
            modeEpoch.incrementAndGet()
            lastObservedMode = sanitized
            if (sanitized == "preset") daily?.setSchedule(0, 0)
            true
        }
        if (!switched) return false
        val alertMsg = "$reason，已自动切换为【${advModeCn(sanitized)}】"
        alerts.set(Alerts.RANK_DONE, alertMsg, Alerts.Level.INFO, incident = "switched_${sanitized}_${expectedEpoch}")
        view.rankSnapshot = null
        logLine("🏆 $alertMsg")
        rebuildRunner()
        sendStatus("冲榜已定榜，已切换为${advModeCn(sanitized)}")
        rearmSoon("冲榜定榜自动切挡")
        return true
    }

    /**
     * 到点定时自动切回模式（如冲榜 / 自定义排班定时切回最优排班）：
     * - 锁内验证 `modeEpoch == expectedEpoch`，防止覆盖用户刚手动切好的模式；
     * - 静默切回并写日志，**不发任何额外通知或 Alert**。
     */
    fun autoSwitchTimedMode(targetMode: String, expectedEpoch: Long, reason: String): Boolean {
        val sanitized = SettingKeys.coerce(SettingKeys.ADV_MODE, targetMode) as? String ?: "preset"
        val switched = synchronized(modeSwitchLock) {
            val sp = settings() ?: return false
            if (modeEpoch.get() != expectedEpoch) return false
            val curMode = SettingKeys.string(sp, SettingKeys.ADV_MODE)
            val changed = mutableSetOf(
                SettingKeys.ADV_MODE.key,
                SettingKeys.MODE_RETURN_AT.key,
                SettingKeys.MODE_RETURN_TO.key,
                SettingKeys.MODE_RETURN_FROM.key,
            )
            if (curMode == "rank") changed += SettingKeys.RANK_TARGET_WEEK.key
            persist(changed) { ed ->
                SettingKeys.put(ed, SettingKeys.ADV_MODE, sanitized)
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_AT, 0L)
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_TO, "")
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_FROM, "")
                if (curMode == "rank") SettingKeys.put(ed, SettingKeys.RANK_TARGET_WEEK, 0)
            }
            modeEpoch.incrementAndGet()
            lastObservedMode = sanitized
            if (sanitized == "preset") daily?.setSchedule(0, 0)
            if (curMode == "rank") view.rankSnapshot = null
            if (curMode == "career") view.careerSnapshot = null
            if (curMode == "card") view.cardSnapshot = null
            true
        }
        if (!switched) return false
        logLine("⏰ $reason，已自动切换为【${advModeCn(sanitized)}】")
        rebuildRunner()
        sendStatus("已到点自动切换为${advModeCn(sanitized)}")
        rearmSoon("定时自动切回")
        return true
    }

    /**
     * 纪念册目标集齐后的自动切挡（严格防误覆盖）：
     * 在锁内验证 `modeEpoch == expectedEpoch` 且当前持久化 `adv_mode == "card"`。
     */
    fun autoSwitchFromCard(targetMode: String, expectedEpoch: Long, reason: String): Boolean {
        val sanitized = AutoRunner.resolveAfterDoneMode(targetMode, "auto")
        val switched = synchronized(modeSwitchLock) {
            val sp = settings() ?: return false
            val curMode = SettingKeys.string(sp, SettingKeys.ADV_MODE)
            if (modeEpoch.get() != expectedEpoch || curMode != "card") {
                logLine("🛡 用户已手动切换模式，跳过纪念册集齐自动切挡（当前=${advModeCn(curMode)}，期望代号=$expectedEpoch/当前=${modeEpoch.get()}）")
                return false
            }
            persist(
                setOf(
                    SettingKeys.ADV_MODE.key,
                    SettingKeys.MODE_RETURN_AT.key,
                    SettingKeys.MODE_RETURN_TO.key,
                    SettingKeys.MODE_RETURN_FROM.key,
                ),
            ) { ed ->
                SettingKeys.put(ed, SettingKeys.ADV_MODE, sanitized)
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_AT, 0L)
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_TO, "")
                SettingKeys.put(ed, SettingKeys.MODE_RETURN_FROM, "")
            }
            modeEpoch.incrementAndGet()
            lastObservedMode = sanitized
            if (sanitized == "preset") daily?.setSchedule(0, 0)
            true
        }
        if (!switched) return false
        val alertMsg = "$reason，已自动切换为【${advModeCn(sanitized)}】"
        alerts.set(Alerts.CARD_DONE, alertMsg, Alerts.Level.INFO, incident = "switched_${sanitized}_${expectedEpoch}")
        logLine("🎴 $alertMsg")
        rebuildRunner()
        sendStatus("纪念册已集齐，已切换为${advModeCn(sanitized)}")
        rearmSoon("纪念册集齐自动切挡")
        return true
    }

    /**
     * 轻量只读刷新纪念册图鉴进度预览（仅走 `0x9fbf_0` + 必要时 1 包目录读，绝不发写包）：
     * - 供切换到【纪念册】模式、切换收集类型（打工职业/学习学园/全部）、疲劳后选择【刷纪念册】、或手动点击「刷新图鉴」时即时渲染进度卡片。
     */
    fun refreshCardPreview(
        forceFetch: Boolean = false,
        sync: Boolean = false,
        pushStatus: Boolean = !sync,
    ): Boolean {
        val sp = settings() ?: return false
        val cfg = runner?.config ?: RunnerConfig.fromPrefs(sp)
        if (!forceFetch && !cfg.cardMode && !cfg.fatigueCollectCardsOn) return false
        val owner = currentCareerOwner()
        view.ensureJobTreeOwner(owner)
        val now = System.currentTimeMillis()
        val track = io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.Track.of(cfg.cardTrack)
        val workMissing = track.includesWork && (view.cardAlbumList == null || (now - view.cardAlbumListAt) > CAREER_PREVIEW_STALE_MS)
        val studyMissing = track.includesStudy && (view.studyAlbumList == null || (now - view.studyAlbumListAt) > CAREER_PREVIEW_STALE_MS)
        val effectiveTargetGrade = if (cfg.cardSchoolStage > 0) cfg.cardSchoolGrade.coerceAtLeast(0) else 0
        val fetchScope = "${cfg.cardTrack}|${cfg.cardCareer}|${cfg.cardSchoolStage}|$effectiveTargetGrade|${cfg.cardStudyAttr}|${cfg.cardStudyGraduateOn}"
        val stale = workMissing || studyMissing ||
            view.cardSnapshot == null ||
            view.cardSnapshot?.track != cfg.cardTrack ||
            view.cardSnapshot?.targetCareerType != cfg.cardCareer ||
            view.cardSnapshot?.targetSchoolStage != cfg.cardSchoolStage ||
            view.cardSnapshot?.targetSchoolGrade != effectiveTargetGrade ||
            (lastCardPreviewFetchScope.isNotEmpty() && lastCardPreviewFetchScope != fetchScope)
        if (!forceFetch && !stale) return true
        val throttledSameScope = (owner.isEmpty() || owner == lastCardPreviewFetchOwner) &&
            fetchScope == lastCardPreviewFetchScope &&
            (now - lastCardPreviewFetchAt in 0L until CAREER_PREVIEW_THROTTLE_MS)
        if (!forceFetch && throttledSameScope) return false

        fun doFetch(): Boolean {
            val host = service ?: return false
            val fetchOwner = currentCareerOwner()
            if (fetchOwner.isBlank() || !host.isLoggedIn()) return false
            val fetchStart = System.currentTimeMillis()
            synchronized(cardPreviewLock) {
                val sameOwner = fetchOwner.isEmpty() || fetchOwner == lastCardPreviewFetchOwner
                if (!forceFetch && sameOwner && fetchScope == lastCardPreviewFetchScope &&
                    fetchStart - lastCardPreviewFetchAt in 0L until CAREER_PREVIEW_THROTTLE_MS
                ) {
                    return false
                }
                lastCardPreviewFetchAt = fetchStart
                lastCardPreviewFetchOwner = fetchOwner
                lastCardPreviewFetchScope = fetchScope
            }
            val r = runner ?: return false
            val ok = runCatching { r.refreshCardPreviewNow(forceFetch = forceFetch) }.getOrDefault(false)
            if (ok && pushStatus) sendStatus(lastState)
            return ok
        }

        if (sync) return doFetch()
        Workers.cmd.execute { runCatching { doFetch() } }
        return true
    }

    /**
     * 开职业目标达成后的自动切挡（严格防误覆盖）：
     * 必须在锁内验证 `modeEpoch == expectedEpoch` 且当前持久化 `adv_mode == "career"`；
     * 若用户在 tick 期间手动切换了模式，直接跳过并返回 false。
     */
    fun autoSwitchFromCareer(targetMode: String, expectedEpoch: Long, reason: String): Boolean {
        val sanitized = AutoRunner.resolveAfterDoneMode(targetMode, "auto")
        val switched = synchronized(modeSwitchLock) {
            val sp = settings() ?: return false
            val curMode = SettingKeys.string(sp, SettingKeys.ADV_MODE)
            if (modeEpoch.get() != expectedEpoch || curMode != "career") {
                logLine("🛡 用户已手动切换模式，跳过开职业完成自动切挡（当前=${advModeCn(curMode)}，期望代号=$expectedEpoch/当前=${modeEpoch.get()}）")
                return false
            }
            persist(setOf(SettingKeys.ADV_MODE.key)) { ed -> SettingKeys.put(ed, SettingKeys.ADV_MODE, sanitized) }
            modeEpoch.incrementAndGet()
            lastObservedMode = sanitized
            if (sanitized == "preset") daily?.setSchedule(0, 0)
            true
        }
        if (!switched) return false
        val alertMsg = "$reason，已自动切换为【${advModeCn(sanitized)}】"
        alerts.set(Alerts.CAREER_DONE, alertMsg, Alerts.Level.INFO, incident = "switched_${sanitized}_${expectedEpoch}")
        logLine("🎉 $alertMsg")
        rebuildRunner()
        sendStatus("开职业完成，已切换为${advModeCn(sanitized)}")
        rearmSoon("开职业完成自动切挡")
        return true
    }

    /** 按登记表写一个键；不认识的键或值不合法返回 false 且不写；值未变化时不触发 persist/不盖新戳。 */
    fun setOption(key: String, raw: String): Boolean {
        if (key == SettingKeys.ADV_MODE.key) return setManualAdvMode(raw)
        val def = SettingKeys.def(key) ?: return false
        val coerced = SettingKeys.coerce(def, raw) ?: return false
        val sp = settings() ?: return false
        synchronized(settingsLock) {
            val cur = sp.all[key]
            if (cur != null && io.github.juwanhwang.autoqqpet.store.Store.sameValue(cur, coerced)) {
                return true
            }
            var ok = false
            persist(setOf(key)) { ok = SettingKeys.put(it, def, coerced) }
            if (ok && key in careerPreviewKeys) alerts.clear(Alerts.CAREER_DONE)
            if (ok && key in rankPreviewKeys) alerts.clear(Alerts.RANK_DONE)
            if (ok && key in cardPreviewKeys) alerts.clear(Alerts.CARD_DONE)
            return ok
        }
    }

    /**
     * 改完会影响决策的设置后复查一轮（否则下一次唤醒可能在几小时后）。R2：**防抖合并**——连续改多项只复查一次，
     * 且不再顶掉状态机自己排的唤醒（旧版每次 setopt 都 3 秒后硬跑一轮）。见 [TickDriver.settingChanged]。
     */
    fun rearmSoon(reason: String) = TickDriver.settingChanged(reason)

    /** 连续多次 QQ 请求失败：彻底停止托管、取消闹钟并通知模块端更新常驻通知文案。 */
    fun stopForOffline() {
        offlineStopped = true
        autoEnabled = false
        runCatching { scheduler?.cancel() }
        persist(setOf(SettingKeys.AUTO_ON.key)) { it.putBoolean(SettingKeys.AUTO_ON.key, false) }
        logLine("🛑 ${io.github.juwanhwang.autoqqpet.optimizer.TickStatus.OFFLINE_STOP_TEXT}")
        sendStatus(io.github.juwanhwang.autoqqpet.optimizer.TickStatus.OFFLINE_STOPPED)
    }

    /**
     * 心跳/状态广播：旧 extras 全保留（兼容现有界面与看门狗），新增 `snapshot` JSON（docs/CONTRACT.md §2）。
     * R5：状态串只有一种格式（[TickStatus]），来源前缀（启动·/续跑·）不再进状态；被闸门丢弃的请求不改写状态。
     */
    fun sendStatus(state0: String, heartbeat: Boolean = false) {
        val ctx = appContext() ?: return
        val state = TickStatus.normalize(state0).let { if (TickStatus.isSkip(it)) lastState else it }
        if (!heartbeat) {
            lastState = state
            runCatching { daily?.pushEvent("状态 $state") }
        }
        val nextWake = (scheduler as? AlarmScheduler)?.nextWakeAt ?: 0L
        val netBad = runCatching { runner?.networkStaleAt ?: 0L }.getOrDefault(0L)
        val snap = runCatching { StatusSnapshot.build(this, nextWake, netBad) }
            .onFailure { PLog.w(TAG, "快照拼装失败：${it.message}") }.getOrNull()
        try {
            ctx.sendBroadcast(
                Intent(ACTION_STATUS)
                    .setPackage(BuildConfig.APPLICATION_ID)
                    .putExtra("state", state)
                    .putExtra("auto_on", autoEnabled)
                    .putExtra("offline_stopped", offlineStopped || TickStatus.isOfflineStopped(state))
                    .putExtra("next_wake_at", nextWake)
                    .putExtra("net_bad_at", netBad)
                    .putExtra("heartbeat", heartbeat)
                    .putExtra("alert", alerts.legacyText())
                    .putExtra("snapshot", snap)
                    .putExtra("contract_v", StatusSnapshot.VERSION),
            )
        } catch (t: Throwable) {
            PLog.e(TAG, "sendStatus 失败", t)
        }
    }

    /** 学工目录 → UI 进程（打工下拉框与排班编辑器的数据源）。 */
    fun sendCatalog(
        tiers: List<JobCatalog.Tier>,
        courses: List<JobCatalog.CourseTier> = emptyList(),
        adventures: List<JobCatalog.AdventureTier> = emptyList(),
        owner: String,
    ) {
        if (owner.isBlank() || owner != currentCareerOwner()) return
        val ctx = appContext() ?: return
        try {
            ctx.sendBroadcast(
                Intent(JobCatalog.ACTION).setPackage(BuildConfig.APPLICATION_ID)
                    .putExtra("catalog", JobCatalog.encode(tiers))
                    .putExtra(JobCatalog.KEY_CATALOG_OWNER, owner)
                    .putExtra("courses", JobCatalog.encodeCourses(courses))
                    .putExtra("adventures", JobCatalog.encodeAdventures(adventures))
                    .putExtra("at", System.currentTimeMillis()),
            )
            PLog.i(TAG, "📤 目录已回传界面（岗位 ${tiers.size} / 课程 ${courses.size} / 冒险 ${adventures.size}）")
        } catch (t: Throwable) {
            PLog.e(TAG, "目录回传失败", t)
        }
    }

    fun advModeCn(m: String): String = when (m) {
        "preset" -> "最优排班"
        "auto" -> "最优调度"
        "career" -> "开职业"
        "rank" -> "冲榜"
        "card" -> "纪念册"
        "only" -> "只重复冒险"
        "work" -> "工作优先"
        "custom" -> "自定义排班"
        else -> "学习优先（学工疲惫才冒险）"
    }
}

package io.github.juwanhwang.autoqqpet.pet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.SettingsStamp
import io.github.juwanhwang.autoqqpet.store.Store
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * QQ 进程侧访问【模块自有主存】的客户端 —— 只走广播。
 *
 * 为什么不是 ContentProvider：Android 11+ 跨包读 provider 需要**调用方**（QQ）在清单里声明
 * `<queries>`，而我们改不了 QQ 的清单。真机实测：shell 直接 `content call` 同一个 URI 通，
 * QQ 进程里却是 `Failed to find provider info … / Unknown authority`。广播不受包可见性限制，
 * 而且这条通道本来就在用（QQ 的 `STATUS`/`JOBS` 心跳就是它）。
 *
 * 兼容性口径（三种情况都要照顾到，否则就是“修好新的、弄坏旧的”）：
 *  1) **旧版本升上来**：主存是空的 → ask 收不到东西（或收到空）→ 继续用本地值，随后正常上交；
 *  2) **QQ 被重装/清数据**：本地空、主存有 → ask 拿回备份灌回本地，用户的设置与当日进度不再连带丢；
 *  3) **模块 App 够不着**（被卸载、冷启动太慢超时）：完全退回本改动之前的行为，绝不因此停摆。
 */
object SideStore {

    private const val TAG = "SideStore"
    /** 等回信的时间上限：模块 App 冷启动一般 1s 内，超时就先用本地值跑，迟到再补。 */
    private const val ASK_WAIT_MS = 2_500L
    /** 当日进度上交的最小间隔：决策周期本就 ≥45s，这里只是防抖。 */
    private const val PUSH_MIN_MS = 50_000L
    /** 主动补拉设置的默认节流间隔：心跳/看门狗每 60s 调用一次，节流为 2 分钟，暂停/长任务期间也能同步未送达 UI 编辑。 */
    const val REFRESH_MIN_MS = 2 * 60_000L

    @Volatile
    private var appCtx: Context? = null
    @Volatile
    private var installed = false
    @Volatile
    private var lastPush = 0L
    @Volatile
    private var lastRefreshAt = 0L

    /** 收到过的备份内容（等 DailyStore/FriendPolicy 建好后再应用当日进度与名单）。 */
    @Volatile
    private var pendingDailyJson: String? = null

    @Volatile
    private var pendingFriendsJson: String? = null

    /** 本次是否接上了广播主存通道（设置页用它如实说明配置存在哪儿）。 */
    val channelInstalled: Boolean get() = installed

    /** 本次启动是否真的从主存恢复过（日志/设置要如实说明配置存在哪儿）。 */
    @Volatile
    var restored: Boolean = false
        private set

    /** 迟到恢复时用来通知外层“设置变了，重建一下”的回调。 */
    @Volatile
    var onRestored: (() -> Unit)? = null

    /** 主存推送好友名单变更时（如配置导入恢复）通知外层立即采纳。 */
    @Volatile
    var onFriendsRestored: (() -> Unit)? = null

    /** 最近一次 [applySettings] 实际变更的设置键集合（供 [onRestored] 按键触发定向同步）。 */
    @Volatile
    var lastChangedKeys: Set<String> = emptySet()
        private set

    private var latch = CountDownLatch(1)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getStringExtra(Store.EXTRA_FROM) != Store.MODULE_PKG) return
            var touched = false
            var friendsTouched = false
            i.getStringExtra(Store.EXTRACT_SETTINGS)?.let { json ->
                val n = applySettings(c, json)
                if (n > 0) {
                    touched = true
                    PLog.i(TAG, "🗂 主存里有 ${n} 项设置比本地新，已灌回")
                }
            }
            i.getStringExtra(Store.EXTRACT_DAILY)?.let { pendingDailyJson = it }
            i.getStringExtra(Store.EXTRACT_FRIENDS)?.let {
                pendingFriendsJson = it
                friendsTouched = true
            }
            i.getStringExtra(Store.EXTRACT_CATALOG)?.let { cat ->
                val owner = i.getStringExtra(JobCatalog.KEY_CATALOG_OWNER).orEmpty()
                runCatching { io.github.juwanhwang.autoqqpet.hook.HostRuntime.seedJobCache(cat, owner) }
                    .onSuccess { n -> if (n > 0) PLog.i(TAG, "💼 用模块 App 的打工目录补了 $n 个职业的岗位缓存") }
            }
            restored = true
            latch.countDown()
            if (friendsTouched) runCatching { onFriendsRestored?.invoke() }
            if (touched) runCatching { onRestored?.invoke() }
        }
    }

    /** 注册接收端（QQ 进程内），必须在发 ask 之前调用。 */
    fun install(ctx: Context) {
        if (installed) return
        appCtx = ctx
        runCatching {
            // 挂签名级权限（2026-10-19 审计 F2）：本端的合法发送方只有模块 App（Store.sendToHost），
            // 它与本模块同签名、持有该权限；同机其它应用发来的 STORE 广播到不了这里。
            // 反方向（QQ → 模块 App 的 StoreReceiver）发送方是 QQ 自己，挂不了，见清单注释。
            androidx.core.content.ContextCompat.registerReceiver(
                ctx, receiver, IntentFilter(Store.ACTION),
                Store.PERMISSION_BROADCAST, null, androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
            )
            installed = true
        }.onFailure { PLog.d(TAG, "主存接收端注册失败 ：${it.message?.take(60)}") }
    }

    /**
     * 向模块 App 要一次备份并等一小会儿。返回是否拿到了内容。
     * 拿不到不报错也不重试：本改动之前的行为就是这样，绝不让循环卡在这儿。
     */
    fun requestRestore(ctx: Context, accountUin: String? = null): Boolean {
        install(ctx)
        if (!installed) return false
        latch = CountDownLatch(1)
        lastRefreshAt = System.currentTimeMillis()
        runCatching { ctx.sendBroadcast(Store.hostIntent(ask = "both", askUin = accountUin)) }
        val got = runCatching { latch.await(ASK_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (got && restored) PLog.i(TAG, "🗂 已向模块 App 取回主存备份（设置与当日进度）")
        else PLog.d(TAG, "本次未取到主存备份")
        return got && restored
    }

    /** 当日进度：等 DailyStore 建好后由它来取。 */
    fun takePendingDaily(): String? = pendingDailyJson.also { pendingDailyJson = null }

    /** 好友名单与最近 PK 对手：等 FriendPolicy 建好后由它来取。 */
    fun takePendingFriends(): String? = pendingFriendsJson.also { pendingFriendsJson = null }

    /** 名单变更后上交主存（很小，一个 uin 集合 + 最近对手，不防抖）。带 `__at` 生成戳：主存据此拒收旧回信（见 Store.receiveFriends）。 */
    fun backupFriends(sp: SharedPreferences) {
        val ctx = appCtx ?: return
        val obj = JSONObject()
        sp.all.forEach { (k, v) ->
            // 只上交界面与恢复需要的部分：名单、自动拉黑记录、最近一次 PK 对手、好友名册、福袋当日上限与冷却
            if (v != null && (k.startsWith("whitelist") || k.startsWith("blacklist") || k.startsWith("friend_list") ||
                    k.startsWith("pk_list") || k.startsWith("care_list") || k.startsWith("hire_list") ||
                    k.startsWith("auto:") || k.startsWith("last.pk") || k.startsWith("roster") || k.startsWith("spark") ||
                    k.startsWith("coinbag_"))
            ) obj.put(k, v)
        }
        val liveSelfUin = runCatching {
            io.github.juwanhwang.autoqqpet.hook.HostRuntime.service?.selfUin()?.takeIf { it.isNotBlank() && it != "0" }
                ?: io.github.juwanhwang.autoqqpet.hook.HostRuntime.selfUin?.takeIf { it.isNotBlank() && it != "0" }
        }.getOrNull()
        if (!liveSelfUin.isNullOrBlank()) {
            obj.put(FriendPolicy.KEY_SPARK_SELF_UIN, liveSelfUin)
        }
        obj.put("__at", System.currentTimeMillis())
        runCatching { ctx.sendBroadcast(Store.hostIntent(friendsJson = obj.toString())) }
    }

    /** 拼装设置上交 JSON（纯函数，便于单测）；可选附带 `__changed_keys` 标明本次实际变更键。 */
    internal fun buildSettingsBackupJson(sp: SharedPreferences, changedKeys: Set<String> = emptySet()): String {
        val safe = io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.wrap(sp)
        val obj = JSONObject()
        safe.all.forEach { (k, v) -> if (v != null && k in Store.SETTINGS_KEYS) obj.put(k, v) }
        obj.put(SettingsStamp.KEY, safe.getLong(SettingsStamp.KEY, 0L))
        if (safe.contains(SettingsStamp.MODE)) obj.put(SettingsStamp.MODE, safe.getLong(SettingsStamp.MODE, 0L))
        if (changedKeys.isNotEmpty()) {
            val arr = org.json.JSONArray()
            changedKeys.filter { it in Store.SETTINGS_KEYS }.forEach { arr.put(it) }
            if (arr.length() > 0) obj.put(Store.KEY_CHANGED_KEYS, arr)
        }
        return obj.toString()
    }

    /** 设置整份上交（键少、只在改动时发，不防抖）。带 `__at` 戳（R10）与可选 `__changed_keys`，主存与界面据此判新旧与归属。 */
    fun backupSettings(sp: SharedPreferences, changedKeys: Set<String> = emptySet()) {
        val ctx = appCtx ?: return
        val payload = buildSettingsBackupJson(sp, changedKeys)
        runCatching { ctx.sendBroadcast(Store.hostIntent(settingsJson = payload)) }
    }

    /** 拒收旧回信的次数（诊断用）。 */
    @Volatile var staleRejected: Int = 0
        private set

    /**
     * 把诊断快照交给模块 App（一次性、体积可到上百 KB，不进防抖）。
     * 日志文件在 QQ 的私有目录里，界面进程无 Root 是读不到的，只能这样送过去。
     */
    fun sendDiag(text: String) {
        val ctx = appCtx ?: return
        runCatching { ctx.sendBroadcast(Store.hostIntent(diag = text)) }
            .onFailure { PLog.d(TAG, "诊断快照送不出去：${it.message?.take(60)}") }
    }

    /** 当日进度上交；[force] 用于开工/结算/跨天这类不能丢的节点，其余按 50s 防抖。带 `__uin` 标明所属账号。 */
    fun backupDaily(sp: SharedPreferences, force: Boolean = false, accountUin: String = "") {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastPush < PUSH_MIN_MS) return
        lastPush = now
        val obj = JSONObject()
        sp.all.forEach { (k, v) ->
            // 事件环形录体积最大且只供现场排障，不进主存；台账（ledger）留着，它才是事后对账的依据
            if (v != null && k != "events") obj.put(k, v)
        }
        val cleanUin = accountUin.trim().takeIf { it.isNotEmpty() && it != "0" }
            ?: runCatching {
                io.github.juwanhwang.autoqqpet.hook.HostRuntime.selfUin?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
            }.getOrNull().orEmpty()
        if (cleanUin.isNotEmpty()) obj.put(DailyStore.KEY_BACKUP_UIN, cleanUin)
        runCatching { ctx.sendBroadcast(Store.hostIntent(dailyJson = obj.toString())) }
    }

    /**
     * 主动问模块 App 要一份最新设置（**非阻塞**：回信到达时由上面的 receiver 落盘）。
     * 为什么需要：界面改完只会发一次广播，QQ 当时不在/被冻结就丢了，然后“改了不生效”会一直挂到下次重启。
     * 循环/心跳/看门狗定时补拉，确保暂停或长任务期间也能自愈同步。
     */
    fun refreshSettings() {
        val ctx = appCtx ?: return
        if (!installed) return
        lastRefreshAt = System.currentTimeMillis()
        runCatching { ctx.sendBroadcast(Store.hostIntent(ask = "settings")) }
    }

    /** 节流补拉设置（非阻塞）：供心跳线程、看门狗等周期入口调用，默认每 2 分钟最多触发一次。 */
    fun refreshSettingsIfDue(minIntervalMs: Long = REFRESH_MIN_MS, now: Long = System.currentTimeMillis()): Boolean {
        val ctx = appCtx ?: return false
        if (!installed) return false
        if (lastRefreshAt > 0L && now - lastRefreshAt in 0L until minIntervalMs) return false
        lastRefreshAt = now
        return runCatching {
            ctx.sendBroadcast(Store.hostIntent(ask = "settings"))
            true
        }.getOrDefault(false)
    }

    /** 把主存里那份设置灌回本地 prefs（键名与类型与本地完全一致，所以决策代码不用改）。与 [HostRuntime.persist] 共用 `settingsLock` 防并发乱序。 */
    internal fun applySettings(ctx: Context, json: String): Int = synchronized(io.github.juwanhwang.autoqqpet.hook.HostRuntime.settingsLock) {
        val sp = io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(ctx, "autoqqpet_settings")
        val obj = runCatching { JSONObject(json) }.getOrDefault(JSONObject())
        // R10：时间戳守卫——主存那份比本地旧就整份拒收，并把本地这份上交让主存自愈
        val inAt = obj.optLong(SettingsStamp.KEY, 0L)
        val localAt = sp.getLong(SettingsStamp.KEY, 0L)
        if (!SettingsStamp.accept(inAt, localAt)) {
            staleRejected++
            PLog.i(TAG, "🗂 主存回信比本地旧（${inAt} < ${localAt}），不回灌；改为上交本地这份")
            backupSettings(sp)
            return@synchronized 0
        }
        val ed = sp.edit()
        val before = sp.all
        val changedKeys = LinkedHashSet<String>()
        val mode = SettingKeys.ADV_MODE.key
        val incomingModeAt = obj.optLong(SettingsStamp.MODE)
        val localModeAt = sp.getLong(SettingsStamp.MODE, 0L)
        val staleMode = obj.has(mode) && SettingsStamp.staleMode(
            incomingModeAt, localModeAt, SettingKeys.string(sp, SettingKeys.ADV_MODE), obj.optString(mode),
            obj.optInt(SettingKeys.RANK_TARGET_WEEK.key, -1),
        )
        val advanceMode = incomingModeAt > localModeAt && obj.optString(mode) in SettingKeys.ADV_MODE.choices
        if (advanceMode) ed.putLong(SettingsStamp.MODE, incomingModeAt)
        obj.keys().forEach { k ->
            if (k == SettingsStamp.KEY || k == SettingsStamp.MODE || k == Store.KEY_CHANGED_KEYS) return@forEach
            if (staleMode && SettingsStamp.isModeKey(k)) return@forEach
            val v = obj.get(k)
            // 只统计真变化的键：主存回包里每次都是全量，拿“键数”当变化量会让循环每 5 分钟重建一次
            val differs = when (v) {
                is Boolean -> before[k] as? Boolean != v
                is String -> before[k] as? String != v
                is Number -> (before[k] as? Number)?.toLong() != v.toLong()
                else -> true
            }
            if (!differs) return@forEach
            val def = SettingKeys.def(k)
            val wrote = when {
                // 登记过的键按登记类型写（JSON 不区分 Int/Long：work_career 本地按 Long 读，不强制就“备份里有、读出来是默认”）
                def != null -> SettingKeys.put(ed, def, v)
                k in Store.LONG_KEYS && v is Number -> { ed.putLong(k, v.toLong()); true }
                v is Int -> { ed.putInt(k, v); true }
                v is Long -> { ed.putLong(k, v); true }
                v is Boolean -> { ed.putBoolean(k, v); true }
                v is String -> { ed.putString(k, v); true }
                else -> false
            }
            if (!wrote) return@forEach
            changedKeys += k
        }
        if (inAt > localAt) ed.putLong(SettingsStamp.KEY, inAt)
        if (changedKeys.isNotEmpty() || inAt > localAt || advanceMode) ed.apply()
        lastChangedKeys = changedKeys
        changedKeys.size
    }
}

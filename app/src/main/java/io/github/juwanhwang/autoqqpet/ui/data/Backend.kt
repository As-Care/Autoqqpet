package io.github.juwanhwang.autoqqpet.ui.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.juwanhwang.autoqqpet.pet.ManualAction
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.pet.AdSweepState
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.SettingsStamp
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.EulaTerms

/**
 * 界面与后端之间唯一的出口。
 *
 * 界面只做三件事：写模块自己的偏好（[ModulePrefs.NAME]，由 Application 的监听器镜像进主存）、
 * 向 QQ 进程发 CMD 广播、拉起保活服务。动作名、extra 键与 prefs 键与旧版逐字一致，
 * 换界面不换协议（docs/design/DESIGN.md「与后端的约定」）。
 *
 * 未同意当前版本协议时一律不写不发（[guard]）——首启流程本来就进不来，这里是第二道闸。
 */
class Backend(context: Context) {

    private val ctx = context.applicationContext
    val prefs: SharedPreferences = ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)

    /**
     * 界面偏好的“版本号”（Compose 可观察）：`autoqqpet_ui` 里任何键一变就 +1（v2.1.1 修设置开关不立即切换）。
     *
     * 为什么需要：SharedPreferences 本身不可观察。旧做法是设置页父级读一个 bump 计数器、行里直接 `prefs.getBoolean`，
     * 但 Kotlin 2.x 的 Compose 默认 strong skipping：行的入参（设置项、env、回调）一个都没变，父级重组时**整行被跳过**，
     * 开关就停在旧值，退出重进（重新组合）才对。现在所有读偏好的地方都先读这个 State，谁读谁订阅，值一变就精确重组。
     * 监听器常驻（不像 LiveState 那样只在可见时注册、还有 150ms 防抖），本页写入和 QQ 回写都当帧生效。
     */
    val prefsVersion: MutableIntState = mutableIntStateOf(0)

    /** 强引用持有：SharedPreferences 内部用弱引用存监听器。 */
    private val prefsWatcher = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> prefsVersion.intValue++ }

    init { runCatching { prefs.registerOnSharedPreferenceChangeListener(prefsWatcher) } }

    /** 读偏好前先读版本号：在 Composable 里调用即订阅，值变了自动重组。 */
    fun observe(): Int = prefsVersion.intValue

    fun bool(key: String, def: Boolean): Boolean { observe(); return prefs.getBoolean(key, def) }
    fun string(key: String, def: String): String { observe(); return prefs.getString(key, def) ?: def }
    fun int(key: String, def: Int): Int { observe(); return prefs.getInt(key, def) }

    /** 本页刚写完：不等监听器回调，立刻 +1（监听器只在值真变时回调，这里保证点了就重组）。 */
    private fun touched() { prefsVersion.intValue++ }

    /** 协议正文在运行期不会变：指纹算一次就够（每秒刷新的快照会反复问）。 */
    private val digest: String by lazy { EulaTerms.digest(ctx) }

    // 源码公开版停用协议确认页：设置写入/命令下发不再要求先同意协议；原判定保留在注释里。
    // fun agreed(): Boolean = prefs.getString(EulaTerms.KEY_DIGEST, null) == digest
    fun agreed(): Boolean = true

    private inline fun guard(block: () -> Unit): Boolean {
        if (!agreed()) return false
        block()
        return true
    }

    /** 发一条 CMD 广播给 QQ 进程（QQ 不在时会丢——设置另有主存兜底，循环每 5 分钟补拉）。 */
    fun send(action: String, extras: Intent.() -> Unit = {}) {
        runCatching {
            val i = Intent(ACTION_CMD).setPackage(QQ).putExtra("action", action)
            runCatching {
                i.putExtra(
                    io.github.juwanhwang.autoqqpet.keepalive.StatusReceiver.EXTRA_OPEN_APP_PI,
                    io.github.juwanhwang.autoqqpet.keepalive.StatusReceiver.createOpenAppPendingIntent(ctx),
                )
            }
            ctx.sendBroadcast(i.apply(extras))
        }
    }

    data class ManualStatus(val text: String, val pending: Boolean)
    private val manualResults = mutableStateMapOf<ManualAction, ManualStatus>()
    private val manualRequests = mutableMapOf<ManualAction, Any>()

    fun manualStatus(action: ManualAction): ManualStatus? = manualResults[action]

    fun runManual(action: ManualAction) {
        if (manualResults[action]?.pending == true) return
        val token = Any()
        manualRequests[action] = token
        manualResults[action] = ManualStatus("正在等待 QQ 回应…", true)
        val main = Handler(Looper.getMainLooper())
        val timeout = Runnable {
            if (manualRequests[action] === token) {
                manualResults[action] = ManualStatus("暂未收到结果，请查看 QQ 是否在运行及当日日志", false)
            }
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (manualRequests[action] === token) {
                main.removeCallbacks(timeout)
                val pending = msg.arg1 == 0
                manualResults[action] = ManualStatus(msg.data.getString("text").orEmpty(), pending)
                if (pending) main.postDelayed(timeout, 180_000L) else manualRequests.remove(action)
            }
            true
        })
        main.postDelayed(timeout, 30_000L)
        send(ManualAction.COMMAND) {
            putExtra("op", action.name)
            putExtra("reply", reply)
            if (action == ManualAction.DAILY_SHARE) {
                putExtra("uin", prefs.getString(SettingKeys.DAILY_SHARE_TARGET_UIN.key, "") ?: "")
                putExtra("name", prefs.getString(SettingKeys.DAILY_SHARE_TARGET_NAME.key, "") ?: "")
            } else if (action == ManualAction.PROFILE_LIKE) {
                putExtra("targets", prefs.getString(SettingKeys.PROFILE_LIKE_TARGETS.key, "") ?: "")
            } else if (action == ManualAction.SPARK) {
                putExtra("quick_spark_targets", prefs.getString(SettingKeys.QUICK_SPARK_TARGETS.key, "") ?: "")
            }
        }
    }

    var profileLikeFriendsStatus by androidx.compose.runtime.mutableStateOf<ManualStatus?>(null)
        private set

    data class RedPacketSweepStatus(
        val text: String,
        val running: Boolean,
        val scannedChats: Int = 0,
        val totalChats: Int = 0,
        val foundCount: Int = 0,
        val grabbedCount: Int = 0,
        val grabbedFen: Long = 0L,
        val missedCount: Int = 0,
    )

    var redPacketContactsStatus by androidx.compose.runtime.mutableStateOf<ManualStatus?>(null)
        private set

    var redPacketSweepStatus by androidx.compose.runtime.mutableStateOf<RedPacketSweepStatus?>(null)
        private set
    private var redPacketSweepToken: Any? = null

    var alignFatigueStatus by androidx.compose.runtime.mutableStateOf<ManualStatus?>(null)
        private set
    private var alignFatigueToken: Any? = null

    /**
     * 对齐当日学工疲劳值：[targetMin] < 0 为按今日实际台账自动对齐（清理历史被拒虚算行并归零偏移），
     * >= 0 为手动校准到指定分钟数。结果经 Messenger 回传并立刻请求一帧新快照。
     */
    fun alignFatigue(targetMin: Int = -1, onDone: (String) -> Unit = {}) {
        if (alignFatigueStatus?.pending == true) return
        val token = Any()
        alignFatigueToken = token
        alignFatigueStatus = ManualStatus("正在向 QQ 同步对齐当日疲劳值…", true)
        val main = Handler(Looper.getMainLooper())
        val timeout = Runnable {
            if (alignFatigueToken === token) {
                val msg = "暂未收到 QQ 回应，请确认 QQ 在运行后重试"
                alignFatigueStatus = ManualStatus(msg, false)
                alignFatigueToken = null
                onDone(msg)
            }
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (alignFatigueToken === token) {
                main.removeCallbacks(timeout)
                val text = msg.data.getString("text").orEmpty().ifBlank { "已对齐当日疲劳值" }
                alignFatigueStatus = ManualStatus(text, false)
                alignFatigueToken = null
                askSnapshot()
                onDone(text)
            }
            true
        })
        main.postDelayed(timeout, 20_000L)
        send("align_fatigue") {
            putExtra("minutes", targetMin)
            putExtra("reply", reply)
        }
    }

    fun lastProfileLikeUin(): String = prefs.getString("profile_like_last_uin", "") ?: ""

    fun cachedProfileFriends(uin: String): io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot? {
        if (uin.isBlank()) return null
        return io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot.parse(
            prefs.getString("profile_like_cache_$uin", ""),
        )
    }

    fun profileLikeTargetsJson(): String =
        prefs.getString(SettingKeys.PROFILE_LIKE_TARGETS.key, "") ?: ""

    fun quickSparkTargetsJson(): String =
        prefs.getString(SettingKeys.QUICK_SPARK_TARGETS.key, "") ?: ""

    fun setQuickSparkTargetsFor(selfUin: String, targets: Collection<String>) = guard {
        val updated = io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets.updateFor(
            quickSparkTargetsJson(), selfUin, targets,
        )
        prefs.edit().putString(SettingKeys.QUICK_SPARK_TARGETS.key, updated).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.QUICK_SPARK_TARGETS.key to updated))
        setOpt(SettingKeys.QUICK_SPARK_TARGETS.key, updated)
    }

    /** 已知的本机 QQ 号列表（汇总最近登录号、名片赞名单、快捷踩踩名单及已缓存的好友快照）。 */
    fun knownAccountUins(): List<String> {
        val out = LinkedHashSet<String>()
        lastProfileLikeUin().takeIf { it.isNotBlank() && it.all(Char::isDigit) }?.let { out += it }
        io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets.parse(quickSparkTargetsJson()).keys.forEach { out += it }
        io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets.parse(profileLikeTargetsJson()).keys.forEach { out += it }
        prefs.all.keys.filter { it.startsWith("profile_like_cache_") }.forEach { k ->
            val u = k.removePrefix("profile_like_cache_")
            if (u.isNotBlank() && u.all(Char::isDigit)) out += u
        }
        return out.toList()
    }

    fun setProfileLikeTargetsFor(selfUin: String, targets: Collection<String>) = guard {
        val updated = io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets.updateFor(
            profileLikeTargetsJson(), selfUin, targets,
        )
        prefs.edit().putString(SettingKeys.PROFILE_LIKE_TARGETS.key, updated).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.PROFILE_LIKE_TARGETS.key to updated))
        setOpt(SettingKeys.PROFILE_LIKE_TARGETS.key, updated)
    }

    fun setProfileLikeTime(minutesOfDay: Int) = guard {
        val clamped = minutesOfDay.coerceIn(0, 1439)
        prefs.edit().putInt(SettingKeys.PROFILE_LIKE_AT_MIN.key, clamped).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.PROFILE_LIKE_AT_MIN.key to clamped))
        setOpt(SettingKeys.PROFILE_LIKE_AT_MIN.key, clamped.toString())
    }

    fun setDailySparkTime(minutesOfDay: Int) = guard {
        val clamped = minutesOfDay.coerceIn(0, 1439)
        prefs.edit().putInt(SettingKeys.DAILY_SPARK_AT_MIN.key, clamped).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.DAILY_SPARK_AT_MIN.key to clamped))
        setOpt(SettingKeys.DAILY_SPARK_AT_MIN.key, clamped.toString())
    }

    fun fetchProfileLikeFriends(onDone: (io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot?) -> Unit = {}) {
        if (profileLikeFriendsStatus?.pending == true) return
        profileLikeFriendsStatus = ManualStatus("正在向 QQ 读取当前账号好友列表…", true)
        val main = Handler(Looper.getMainLooper())
        var finished = false
        val timeout = Runnable {
            if (!finished) {
                finished = true
                profileLikeFriendsStatus = ManualStatus("读取超时，请确认 QQ 已打开并登录", false)
                onDone(null)
            }
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (!finished) {
                finished = true
                main.removeCallbacks(timeout)
                val ok = msg.arg1 == 1
                val text = msg.data.getString("text").orEmpty()
                val payload = msg.data.getString("payload").orEmpty()
                val snap = if (ok && payload.isNotEmpty()) {
                    io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot.parse(payload)
                } else null
                if (snap != null) {
                    prefs.edit()
                        .putString("profile_like_last_uin", snap.selfUin)
                        .putString("profile_like_cache_${snap.selfUin}", snap.encode())
                        .apply()
                }
                profileLikeFriendsStatus = ManualStatus(text.ifBlank { if (snap != null) "已刷新好友列表" else "读取失败" }, false)
                onDone(snap)
            }
            true
        })
        main.postDelayed(timeout, 15_000L)
        send("profile_like_friends") {
            putExtra("reply", reply)
        }
    }

    fun lastRedPacketUin(): String =
        (prefs.getString("red_packet_last_uin", "") ?: "").ifBlank { lastProfileLikeUin() }

    fun cachedRedPacketContacts(uin: String = lastRedPacketUin()): io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot? {
        if (uin.isBlank()) return null
        return io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot.parse(
            prefs.getString("red_packet_contacts_cache_$uin", ""),
        )
    }

    fun fetchRedPacketContacts(onDone: (io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot?) -> Unit = {}) {
        if (redPacketContactsStatus?.pending == true) return
        redPacketContactsStatus = ManualStatus("正在向 QQ 读取群聊与好友列表…", true)
        val main = Handler(Looper.getMainLooper())
        var finished = false
        val timeout = Runnable {
            if (!finished) {
                finished = true
                redPacketContactsStatus = ManualStatus("读取超时，请确认 QQ 已打开并登录", false)
                onDone(null)
            }
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (!finished) {
                finished = true
                main.removeCallbacks(timeout)
                val ok = msg.arg1 == 1
                val text = msg.data.getString("text").orEmpty()
                val payload = msg.data.getString("payload").orEmpty()
                val snap = if (ok && payload.isNotEmpty()) {
                    io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot.parse(payload)
                } else null
                if (snap != null) {
                    prefs.edit()
                        .putString("red_packet_last_uin", snap.selfUin)
                        .putString("red_packet_contacts_cache_${snap.selfUin}", snap.encode())
                        .apply()
                    touched()
                }
                redPacketContactsStatus = ManualStatus(text.ifBlank { if (snap != null) "已刷新群聊与好友列表" else "读取失败" }, false)
                onDone(snap)
            }
            true
        })
        main.postDelayed(timeout, 15_000L)
        send("red_packet_contacts") {
            putExtra("reply", reply)
        }
    }

    fun setRedPacketGroups(groups: Collection<String>) = guard {
        val csv = io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy.encodeIdCsv(groups)
        prefs.edit().putString(SettingKeys.RED_PACKET_GROUPS.key, csv).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RED_PACKET_GROUPS.key to csv))
        setOpt(SettingKeys.RED_PACKET_GROUPS.key, csv)
    }

    fun setRedPacketFriends(friends: Collection<String>) = guard {
        val csv = io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy.encodeIdCsv(friends)
        prefs.edit().putString(SettingKeys.RED_PACKET_FRIENDS.key, csv).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RED_PACKET_FRIENDS.key to csv))
        setOpt(SettingKeys.RED_PACKET_FRIENDS.key, csv)
    }

    fun setRedPacketThanksText(text: String) = guard {
        val clean = text.trim()
        prefs.edit().putString(SettingKeys.RED_PACKET_THANKS_TEXT.key, clean).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RED_PACKET_THANKS_TEXT.key to clean))
        setOpt(SettingKeys.RED_PACKET_THANKS_TEXT.key, clean)
    }

    fun setRedPacketFilterKeywords(keywords: Collection<String>) = guard {
        val encoded = io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy.encodeKeywords(keywords)
        prefs.edit().putString(SettingKeys.RED_PACKET_FILTER_KEYWORDS.key, encoded).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RED_PACKET_FILTER_KEYWORDS.key to encoded))
        setOpt(SettingKeys.RED_PACKET_FILTER_KEYWORDS.key, encoded)
    }

    /** 读取主存持久化的全部抢红包历史记录（最新在前）。 */
    fun readRedPacketRecords(): List<io.github.juwanhwang.autoqqpet.optimizer.RedPacketRecord> =
        Store.readRedPacketRecords(ctx)

    /** 静默向 QQ 拉取本地滚动缓冲里的抢红包记录并合并到主存（补偿模块曾被后台冻结时漏收的记录）。 */
    fun syncRedPacketRecords(onDone: () -> Unit = {}) {
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            val payload = msg.data.getString("payload").orEmpty()
            if (payload.isNotBlank() && payload != "[]") {
                Store.mergeRedPacketRecords(ctx, payload)
                touched()
            }
            onDone()
            true
        })
        send("red_packet_records_sync") {
            putExtra("reply", reply)
        }
    }

    /** 清空全部抢红包记录（同步清理主存 + 下发清理 QQ 本地缓冲）。 */
    fun clearRedPacketRecords() = guard {
        Store.clearRedPacketRecords(ctx)
        touched()
        send("red_packet_records_clear")
    }

    /** 读取独立抢红包滚动运行日志（包含模块侧推送唤醒/保活与 QQ 侧跳过/拆包日志，最新在前）。 */
    fun readRedPacketLogs(): List<io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry> =
        Store.readRedPacketLogs(ctx)

    /** 静默向 QQ 拉取独立抢红包滚动运行日志并合并到主存。 */
    fun syncRedPacketLogs(onDone: () -> Unit = {}) {
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            val payload = msg.data.getString("payload").orEmpty()
            if (payload.isNotBlank() && payload != "[]") {
                Store.mergeRedPacketLogs(ctx, payload)
                touched()
            }
            onDone()
            true
        })
        send("red_packet_logs_sync") {
            putExtra("reply", reply)
        }
    }

    /** 清空独立抢红包滚动运行日志（同时清理主存与 QQ 本地缓冲）。 */
    fun clearRedPacketLogs() = guard {
        Store.clearRedPacketLogs(ctx)
        touched()
        send("red_packet_logs_clear")
    }

    /** 手动一键补领 24 小时内历史未领红包（严格遵守黑白名单、慢速 2~3.5s、不发感谢、遇风控即停）。 */
    fun startRedPacketSweep(onDone: (String) -> Unit = {}) {
        if (redPacketSweepStatus?.running == true) return
        val token = Any()
        redPacketSweepToken = token
        redPacketSweepStatus = RedPacketSweepStatus("正在连接 QQ 准备扫描未领红包…", running = true)
        val main = Handler(Looper.getMainLooper())
        val timeout = Runnable {
            if (redPacketSweepToken === token) {
                val msg = "补领响应超时，请确认 QQ 已在前台/后台运行并查看当日日志"
                redPacketSweepStatus = RedPacketSweepStatus(msg, running = false)
                redPacketSweepToken = null
                syncRedPacketRecords()
                onDone(msg)
            }
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (redPacketSweepToken === token) {
                main.removeCallbacks(timeout)
                val running = msg.arg1 == 1
                val d = msg.data
                val text = d.getString("text").orEmpty()
                redPacketSweepStatus = RedPacketSweepStatus(
                    text = text,
                    running = running,
                    scannedChats = d.getInt("scanned", 0),
                    totalChats = d.getInt("total", 0),
                    foundCount = d.getInt("found", 0),
                    grabbedCount = d.getInt("grabbed", 0),
                    grabbedFen = d.getLong("fen", 0L),
                    missedCount = d.getInt("missed", 0),
                )
                if (running) {
                    main.postDelayed(timeout, 35_000L)
                } else {
                    redPacketSweepToken = null
                    syncRedPacketRecords()
                    touched()
                    onDone(text)
                }
            }
            true
        })
        main.postDelayed(timeout, 25_000L)
        send("red_packet_sweep") {
            putExtra("op", "start")
            putExtra("reply", reply)
        }
    }

    /** 手动停止正在进行的历史未领红包补领。 */
    fun cancelRedPacketSweep() {
        val cur = redPacketSweepStatus ?: return
        if (!cur.running) return
        redPacketSweepStatus = cur.copy(text = "正在停止补领…")
        send("red_packet_sweep") {
            putExtra("op", "cancel")
        }
    }

    /** 保存每日分享目标好友（写界面 prefs + 合并主存 + 下发给在线的 QQ）。 */
    fun setDailyShareTarget(uin: String, name: String) = guard {
        val cleanUin = uin.trim()
        val cleanName = name.trim()
        prefs.edit()
            .putString(SettingKeys.DAILY_SHARE_TARGET_UIN.key, cleanUin)
            .putString(SettingKeys.DAILY_SHARE_TARGET_NAME.key, cleanName)
            .apply()
        touched()
        Store.mergeSettingsLocal(
            ctx,
            mapOf(
                SettingKeys.DAILY_SHARE_TARGET_UIN.key to cleanUin,
                SettingKeys.DAILY_SHARE_TARGET_NAME.key to cleanName,
            ),
        )
        setOpt(SettingKeys.DAILY_SHARE_TARGET_UIN.key, cleanUin)
        setOpt(SettingKeys.DAILY_SHARE_TARGET_NAME.key, cleanName)
    }

    /** 保存福袋分享翻倍目标好友（写界面 prefs + 合并主存 + 下发给在线的 QQ）。 */
    fun setCoinBagShareTarget(uin: String, name: String) = guard {
        val cleanUin = uin.trim()
        val cleanName = name.trim()
        prefs.edit()
            .putString(SettingKeys.COINBAG_SHARE_TARGET_UIN.key, cleanUin)
            .putString(SettingKeys.COINBAG_SHARE_TARGET_NAME.key, cleanName)
            .apply()
        touched()
        Store.mergeSettingsLocal(
            ctx,
            mapOf(
                SettingKeys.COINBAG_SHARE_TARGET_UIN.key to cleanUin,
                SettingKeys.COINBAG_SHARE_TARGET_NAME.key to cleanName,
            ),
        )
        setOpt(SettingKeys.COINBAG_SHARE_TARGET_UIN.key, cleanUin)
        setOpt(SettingKeys.COINBAG_SHARE_TARGET_NAME.key, cleanName)
    }

    /** 保存大小号联动目标大号（写界面 prefs + 合并主存 + 下发给在线的 QQ）。 */
    fun setLinkMainTarget(uin: String, name: String) = guard {
        val cleanUin = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(uin)
        val cleanName = if (cleanUin.isEmpty()) "" else name.trim()
        val curRole = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeRole(
            prefs.getString(SettingKeys.LINK_ROLE.key, ""),
        )
        val ed = prefs.edit()
            .putString(SettingKeys.LINK_MAIN_UIN.key, cleanUin)
            .putString(SettingKeys.LINK_MAIN_NAME.key, cleanName)
        val merged = linkedMapOf<String, Any>(
            SettingKeys.LINK_MAIN_UIN.key to cleanUin,
            SettingKeys.LINK_MAIN_NAME.key to cleanName,
        )
        if (curRole.isEmpty()) {
            ed.putString(SettingKeys.LINK_ROLE.key, io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_ALT)
            merged[SettingKeys.LINK_ROLE.key] = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_ALT
        }
        ed.apply()
        touched()
        Store.mergeSettingsLocal(ctx, merged)
        if (curRole.isEmpty()) {
            setOpt(SettingKeys.LINK_ROLE.key, io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_ALT)
        }
        setOpt(SettingKeys.LINK_MAIN_UIN.key, cleanUin)
        setOpt(SettingKeys.LINK_MAIN_NAME.key, cleanName)
    }

    /** 保存大小号联动信任伙伴名单（大号侧召回保护用，逗号分隔 QQ 号）。 */
    fun setLinkPartnerUins(uins: Collection<String>) = guard {
        val cleanCsv = uins.mapNotNull {
            io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(it).takeIf { u -> u.isNotEmpty() }
        }.distinct().joinToString(",")
        val curRole = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeRole(
            prefs.getString(SettingKeys.LINK_ROLE.key, ""),
        )
        val ed = prefs.edit()
            .putString(SettingKeys.LINK_PARTNER_UINS.key, cleanCsv)
        val merged = linkedMapOf<String, Any>(
            SettingKeys.LINK_PARTNER_UINS.key to cleanCsv,
        )
        if (curRole.isEmpty()) {
            ed.putString(SettingKeys.LINK_ROLE.key, io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN)
            merged[SettingKeys.LINK_ROLE.key] = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN
        }
        ed.apply()
        touched()
        Store.mergeSettingsLocal(ctx, merged)
        if (curRole.isEmpty()) {
            setOpt(SettingKeys.LINK_ROLE.key, io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN)
        }
        setOpt(SettingKeys.LINK_PARTNER_UINS.key, cleanCsv)
    }

    // ── 主页 ─────────────────────────────────────────

    val autoOn: Boolean get() = prefs.getBoolean(ModulePrefs.KEY_AUTO_ON, false)
    val attr: String get() = prefs.getString(ModulePrefs.KEY_ATTR, "力量") ?: "力量"

    /** 旧版曾有一挡 off（只学工不冒险），已取消；读到按 mix 处理。未设置过的新装默认 auto（最优调度）。 */
    val mode: String get() = (prefs.getString(KEY_MODE, "auto") ?: "auto").let { if (it == "off") "mix" else it }

    /** 最优调度的目标（gold/points/attr）：写 UI 存 + 走通用 setopt 通道让 QQ 侧立即生效。 */
    val autoGoal: String get() = prefs.getString(KEY_AUTO_GOAL, "attr") ?: "attr"

    /** 最优排班所选的低风控预设方案（gold_safe/points_safe/attr_fast/attr_self/work_4h）。 */
    val presetSchedule: String
        get() = prefs.getString(KEY_PRESET_SCHEDULE, Schedule.PRESET_GOLD_SAFE) ?: Schedule.PRESET_GOLD_SAFE

    /** 8h 疲劳线后动作（none / study_unfinished / collect_cards / adventure）。 */
    val fatigueAction: String
        get() = prefs.getString(SettingKeys.FATIGUE_ACTION.key, "none") ?: "none"

    /** 12h 重度疲劳线后动作（none / study_unfinished / collect_cards / adventure）。 */
    val heavyFatigueAction: String
        get() = prefs.getString(SettingKeys.HEAVY_FATIGUE_ACTION.key, "none") ?: "none"

    /** 疲劳后补修未结课课程的属性范围（auto / 力量 / 智力 / 魅力）。 */
    val fatigueStudyAttr: String
        get() = prefs.getString(SettingKeys.FATIGUE_STUDY_ATTR.key, "auto") ?: "auto"

    fun setFatigueAction(value: String) = guard {
        if (value !in SettingKeys.FATIGUE_ACTION.choices) return@guard
        prefs.edit().putString(SettingKeys.FATIGUE_ACTION.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.FATIGUE_ACTION.key to value))
        setOpt(SettingKeys.FATIGUE_ACTION.key, value)
    }

    fun setHeavyFatigueAction(value: String) = guard {
        if (value !in SettingKeys.HEAVY_FATIGUE_ACTION.choices) return@guard
        prefs.edit().putString(SettingKeys.HEAVY_FATIGUE_ACTION.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.HEAVY_FATIGUE_ACTION.key to value))
        setOpt(SettingKeys.HEAVY_FATIGUE_ACTION.key, value)
    }

    fun setFatigueStudyAttr(value: String) = guard {
        if (value !in SettingKeys.FATIGUE_STUDY_ATTR.choices) return@guard
        prefs.edit().putString(SettingKeys.FATIGUE_STUDY_ATTR.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.FATIGUE_STUDY_ATTR.key to value))
        setOpt(SettingKeys.FATIGUE_STUDY_ATTR.key, value)
    }

    fun setAutoGoal(value: String) = guard {
        prefs.edit().putString(KEY_AUTO_GOAL, value).apply()
        touched()
        setOpt(KEY_AUTO_GOAL, value)
    }

    fun setPresetSchedule(value: String) = guard {
        prefs.edit().putString(KEY_PRESET_SCHEDULE, value).apply()
        touched()
        setOpt(KEY_PRESET_SCHEDULE, value)
    }

    fun setAttr(value: String) = guard {
        prefs.edit().putString(ModulePrefs.KEY_ATTR, value).apply()
        touched()
        send("setattr") { putExtra("attr", value) }
    }

    fun setMode(key: String) = guard {
        if (key !in SettingKeys.ADV_MODE.choices) return@guard
        recordPrevModeIfEnteringCareer(key)
        recordPrevModeIfEnteringRank(key)
        recordPrevModeIfEnteringCard(key)
        // 手动切离定时切回绑定的模式时，自动清掉旧定时，防止到点误切
        val clearReturn = modeReturnAt > 0L && (modeReturnFrom.isBlank() || modeReturnFrom != key)
        val delta = linkedMapOf<String, Any>(KEY_MODE to key)
        if (clearReturn) {
            delta[SettingKeys.MODE_RETURN_AT.key] = 0L
            delta[SettingKeys.MODE_RETURN_TO.key] = ""
            delta[SettingKeys.MODE_RETURN_FROM.key] = ""
        }
        // 先记录点击次序再发命令。偏好监听器随后看到相同的值，不会重复盖戳。
        Store.mergeSettingsLocal(ctx, delta, forceTouch = true)
        val stamp = Store.settingsJson(ctx).getLong(SettingsStamp.MODE)
        prefs.edit().apply {
            putString(KEY_MODE, key)
            if (clearReturn) {
                putLong(SettingKeys.MODE_RETURN_AT.key, 0L)
                putString(SettingKeys.MODE_RETURN_TO.key, "")
                putString(SettingKeys.MODE_RETURN_FROM.key, "")
            }
        }.apply()
        touched()
        send("adv") {
            putExtra("op", key)
            putExtra("stamp", stamp)
            if (key == "career") putExtra("previous_mode", careerPrevMode)
            if (key == "rank") putExtra("previous_mode", rankPrevMode)
            if (key == "card") putExtra("previous_mode", cardPrevMode)
        }
    }

    /** 切入「纪念卡」前记录原干活模式，供集齐后「切回原模式」使用。 */
    private fun recordPrevModeIfEnteringCard(nextMode: String) {
        if (nextMode != "card") return
        val prev = mode
        if (prev != "card" && prev in SettingKeys.CARD_PREV_MODE.choices) {
            prefs.edit().putString(SettingKeys.CARD_PREV_MODE.key, prev).apply()
            Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_PREV_MODE.key to prev))
            setOpt(SettingKeys.CARD_PREV_MODE.key, prev)
        }
    }

    /** 切入「冲榜」前记录原干活模式并刷新目标冲榜周，供定榜后「切回原模式」及界面即时预览使用。 */
    private fun recordPrevModeIfEnteringRank(nextMode: String) {
        if (nextMode != "rank") return
        val prev = mode
        val nowMs = System.currentTimeMillis()
        val week = io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.defaultTargetWeekMonday(nowMs)
        val ed = prefs.edit()
        val merged = LinkedHashMap<String, Any>()
        if (prev != "rank" && prev in SettingKeys.RANK_PREV_MODE.choices) {
            ed.putString(SettingKeys.RANK_PREV_MODE.key, prev)
            merged[SettingKeys.RANK_PREV_MODE.key] = prev
        }
        val curWeek = SettingKeys.int(prefs, SettingKeys.RANK_TARGET_WEEK)
        val todayDay = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay().toInt()
        if (prev != "rank" || curWeek <= 0 || todayDay - curWeek > 6) {
            ed.putInt(SettingKeys.RANK_TARGET_WEEK.key, week)
            merged[SettingKeys.RANK_TARGET_WEEK.key] = week
        }
        ed.apply()
        if (merged.isNotEmpty()) {
            Store.mergeSettingsLocal(ctx, merged)
            merged[SettingKeys.RANK_PREV_MODE.key]?.let { setOpt(SettingKeys.RANK_PREV_MODE.key, it) }
        }
    }

    /** 切入「开职业」前记录原干活模式，供开完职业后「切回原模式」使用。 */
    private fun recordPrevModeIfEnteringCareer(nextMode: String) {
        if (nextMode != "career") return
        val prev = mode
        if (prev == "career" || prev !in SettingKeys.CAREER_PREV_MODE.choices) return
        prefs.edit().putString(SettingKeys.CAREER_PREV_MODE.key, prev).apply()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CAREER_PREV_MODE.key to prev))
        setOpt(SettingKeys.CAREER_PREV_MODE.key, prev)
    }

    /** 「开职业」与职业树自动解锁设置读写（同步本地 prefs + 主存 + QQ setopt）。 */
    val careerTarget: String
        get() = SettingKeys.string(prefs, SettingKeys.CAREER_TARGET)

    val careerAfterDone: String
        get() = SettingKeys.string(prefs, SettingKeys.CAREER_AFTER_DONE)

    val careerPrevMode: String
        get() = SettingKeys.string(prefs, SettingKeys.CAREER_PREV_MODE)

    val careerHiddenPushTired: Boolean
        get() = SettingKeys.bool(prefs, SettingKeys.CAREER_HIDDEN_PUSH_TIRED)

    val jobAutoUnlockOn: Boolean
        get() = SettingKeys.bool(prefs, SettingKeys.JOB_AUTO_UNLOCK_ON)

    val jobAutoUnlockScope: String
        get() = SettingKeys.string(prefs, SettingKeys.JOB_AUTO_UNLOCK_SCOPE)

    val jobUnlockMaxSingle: Int
        get() = SettingKeys.int(prefs, SettingKeys.JOB_UNLOCK_MAX_SINGLE)

    val jobUnlockMaxDaily: Int
        get() = SettingKeys.int(prefs, SettingKeys.JOB_UNLOCK_MAX_DAILY)

    fun setCareerTarget(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.CAREER_TARGET, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.CAREER_TARGET.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CAREER_TARGET.key to v))
        setOpt(SettingKeys.CAREER_TARGET.key, v)
    }

    fun setCareerAfterDone(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.CAREER_AFTER_DONE, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.CAREER_AFTER_DONE.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CAREER_AFTER_DONE.key to v))
        setOpt(SettingKeys.CAREER_AFTER_DONE.key, v)
    }

    fun setCareerHiddenPushTired(value: Boolean) = guard {
        prefs.edit().putBoolean(SettingKeys.CAREER_HIDDEN_PUSH_TIRED.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CAREER_HIDDEN_PUSH_TIRED.key to value))
        setOpt(SettingKeys.CAREER_HIDDEN_PUSH_TIRED.key, value)
    }

    fun setJobAutoUnlockOn(value: Boolean) = guard {
        prefs.edit().putBoolean(SettingKeys.JOB_AUTO_UNLOCK_ON.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.JOB_AUTO_UNLOCK_ON.key to value))
        setOpt(SettingKeys.JOB_AUTO_UNLOCK_ON.key, value)
    }

    fun setJobAutoUnlockScope(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.JOB_AUTO_UNLOCK_SCOPE, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.JOB_AUTO_UNLOCK_SCOPE.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.JOB_AUTO_UNLOCK_SCOPE.key to v))
        setOpt(SettingKeys.JOB_AUTO_UNLOCK_SCOPE.key, v)
    }

    fun setJobUnlockMaxSingle(value: Int) = guard {
        val v = SettingKeys.coerce(SettingKeys.JOB_UNLOCK_MAX_SINGLE, value) as? Int ?: return@guard
        prefs.edit().putInt(SettingKeys.JOB_UNLOCK_MAX_SINGLE.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.JOB_UNLOCK_MAX_SINGLE.key to v))
        setOpt(SettingKeys.JOB_UNLOCK_MAX_SINGLE.key, v)
    }

    fun setJobUnlockMaxDaily(value: Int) = guard {
        val v = SettingKeys.coerce(SettingKeys.JOB_UNLOCK_MAX_DAILY, value) as? Int ?: return@guard
        prefs.edit().putInt(SettingKeys.JOB_UNLOCK_MAX_DAILY.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.JOB_UNLOCK_MAX_DAILY.key to v))
        setOpt(SettingKeys.JOB_UNLOCK_MAX_DAILY.key, v)
    }

    /** 「一键冲榜」设置读写（同步本地 prefs + 主存 + QQ setopt）。 */
    val rankTrack: String
        get() = SettingKeys.string(prefs, SettingKeys.RANK_TRACK)

    val rankAfterDone: String
        get() = SettingKeys.string(prefs, SettingKeys.RANK_AFTER_DONE)

    val rankPrevMode: String
        get() = SettingKeys.string(prefs, SettingKeys.RANK_PREV_MODE)

    val rankPkOn: Boolean
        get() = SettingKeys.bool(prefs, SettingKeys.RANK_PK_ON)

    val rankTurboOn: Boolean
        get() = SettingKeys.bool(prefs, SettingKeys.RANK_TURBO_ON)

    val rankTargetWeek: Int
        get() = SettingKeys.int(prefs, SettingKeys.RANK_TARGET_WEEK)

    fun setRankTrack(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.RANK_TRACK, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.RANK_TRACK.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RANK_TRACK.key to v))
        setOpt(SettingKeys.RANK_TRACK.key, v)
    }

    fun setRankAfterDone(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.RANK_AFTER_DONE, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.RANK_AFTER_DONE.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RANK_AFTER_DONE.key to v))
        setOpt(SettingKeys.RANK_AFTER_DONE.key, v)
    }

    fun setRankPkOn(value: Boolean) = guard {
        prefs.edit().putBoolean(SettingKeys.RANK_PK_ON.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RANK_PK_ON.key to value))
        setOpt(SettingKeys.RANK_PK_ON.key, value)
    }

    fun setRankTurboOn(value: Boolean) = guard {
        prefs.edit().putBoolean(SettingKeys.RANK_TURBO_ON.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.RANK_TURBO_ON.key to value))
        setOpt(SettingKeys.RANK_TURBO_ON.key, value)
    }

    /** 「纪念册」收集模式设置读写（同步本地 prefs + 主存 + QQ setopt）。 */
    val cardTrack: String
        get() = SettingKeys.string(prefs, SettingKeys.CARD_TRACK)

    val cardCareer: Long
        get() = SettingKeys.long(prefs, SettingKeys.CARD_CAREER)

    val cardSchoolStage: Int
        get() = SettingKeys.int(prefs, SettingKeys.CARD_SCHOOL_STAGE)

    val cardSchoolGrade: Int
        get() = SettingKeys.int(prefs, SettingKeys.CARD_SCHOOL_GRADE)

    val cardStudyAttr: String
        get() = SettingKeys.string(prefs, SettingKeys.CARD_STUDY_ATTR)

    val cardStudyGraduateOn: Boolean
        get() = SettingKeys.bool(prefs, SettingKeys.CARD_STUDY_GRADUATE_ON)

    val cardStrategy: String
        get() = SettingKeys.string(prefs, SettingKeys.CARD_STRATEGY)

    val cardFreeRefresh: Boolean
        get() = SettingKeys.bool(prefs, SettingKeys.CARD_FREE_REFRESH)

    val cardTicketRefresh: Boolean
        get() = SettingKeys.bool(prefs, SettingKeys.CARD_TICKET_REFRESH)

    val cardAfterDone: String
        get() = SettingKeys.string(prefs, SettingKeys.CARD_AFTER_DONE)

    val cardPrevMode: String
        get() = SettingKeys.string(prefs, SettingKeys.CARD_PREV_MODE)

    fun setCardTrack(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.CARD_TRACK, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.CARD_TRACK.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_TRACK.key to v))
        setOpt(SettingKeys.CARD_TRACK.key, v)
    }

    fun setCardCareer(value: Long) = guard {
        val v = value.coerceAtLeast(0L)
        prefs.edit().putLong(SettingKeys.CARD_CAREER.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_CAREER.key to v))
        setOpt(SettingKeys.CARD_CAREER.key, v.toString())
    }

    fun setCardSchoolStage(value: Int) = guard {
        val v = (SettingKeys.coerce(SettingKeys.CARD_SCHOOL_STAGE, value) as? Int) ?: return@guard
        val prevStage = cardSchoolStage
        val resetGrade = v != prevStage || v <= 0
        prefs.edit().apply {
            putInt(SettingKeys.CARD_SCHOOL_STAGE.key, v)
            if (resetGrade) putInt(SettingKeys.CARD_SCHOOL_GRADE.key, 0)
        }.apply()
        touched()
        val patch = LinkedHashMap<String, Any>().apply {
            put(SettingKeys.CARD_SCHOOL_STAGE.key, v)
            if (resetGrade) put(SettingKeys.CARD_SCHOOL_GRADE.key, 0)
        }
        Store.mergeSettingsLocal(ctx, patch)
        setOpt(SettingKeys.CARD_SCHOOL_STAGE.key, v.toString())
        if (resetGrade) setOpt(SettingKeys.CARD_SCHOOL_GRADE.key, "0")
    }

    fun setCardSchoolGrade(value: Int) = guard {
        val v = (SettingKeys.coerce(SettingKeys.CARD_SCHOOL_GRADE, value) as? Int) ?: return@guard
        val eff = if (cardSchoolStage > 0) v else 0
        prefs.edit().putInt(SettingKeys.CARD_SCHOOL_GRADE.key, eff).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_SCHOOL_GRADE.key to eff))
        setOpt(SettingKeys.CARD_SCHOOL_GRADE.key, eff.toString())
    }

    fun setCardStudyAttr(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.CARD_STUDY_ATTR, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.CARD_STUDY_ATTR.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_STUDY_ATTR.key to v))
        setOpt(SettingKeys.CARD_STUDY_ATTR.key, v)
    }

    fun setCardStudyGraduateOn(value: Boolean) = guard {
        prefs.edit().putBoolean(SettingKeys.CARD_STUDY_GRADUATE_ON.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_STUDY_GRADUATE_ON.key to value))
        setOpt(SettingKeys.CARD_STUDY_GRADUATE_ON.key, value)
    }

    fun setCardStrategy(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.CARD_STRATEGY, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.CARD_STRATEGY.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_STRATEGY.key to v))
        setOpt(SettingKeys.CARD_STRATEGY.key, v)
    }

    fun setCardFreeRefresh(value: Boolean) = guard {
        prefs.edit().putBoolean(SettingKeys.CARD_FREE_REFRESH.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_FREE_REFRESH.key to value))
        setOpt(SettingKeys.CARD_FREE_REFRESH.key, value)
    }

    fun setCardTicketRefresh(value: Boolean) = guard {
        prefs.edit().putBoolean(SettingKeys.CARD_TICKET_REFRESH.key, value).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_TICKET_REFRESH.key to value))
        setOpt(SettingKeys.CARD_TICKET_REFRESH.key, value)
    }

    fun setCardAfterDone(value: String) = guard {
        val v = SettingKeys.coerce(SettingKeys.CARD_AFTER_DONE, value) as? String ?: return@guard
        prefs.edit().putString(SettingKeys.CARD_AFTER_DONE.key, v).apply()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(SettingKeys.CARD_AFTER_DONE.key to v))
        setOpt(SettingKeys.CARD_AFTER_DONE.key, v)
    }

    /** 主动请求 QQ 侧只读刷新纪念卡图鉴进度预览。 */
    fun requestCardPreview(force: Boolean = true) = guard {
        send("snapshot") {
            putExtra("op", "card_preview")
            putExtra("force", force)
        }
    }

    /** 到点定时自动切回设置（冲榜 / 自定义排班共用）。 */
    val modeReturnAt: Long
        get() = SettingKeys.long(prefs, SettingKeys.MODE_RETURN_AT)

    val modeReturnTo: String
        get() = SettingKeys.string(prefs, SettingKeys.MODE_RETURN_TO)

    val modeReturnFrom: String
        get() = SettingKeys.string(prefs, SettingKeys.MODE_RETURN_FROM)

    fun setModeReturn(atMs: Long, targetMode: String, fromMode: String) = guard {
        val cleanTarget = SettingKeys.coerce(SettingKeys.MODE_RETURN_TO, targetMode) as? String ?: ""
        val cleanFrom = SettingKeys.coerce(SettingKeys.MODE_RETURN_FROM, fromMode) as? String ?: ""
        val cleanAt = if (atMs > 0L && cleanTarget.isNotBlank()) atMs else 0L
        val finalTarget = if (cleanAt > 0L) cleanTarget else ""
        val finalFrom = if (cleanAt > 0L) cleanFrom else ""
        prefs.edit()
            .putLong(SettingKeys.MODE_RETURN_AT.key, cleanAt)
            .putString(SettingKeys.MODE_RETURN_TO.key, finalTarget)
            .putString(SettingKeys.MODE_RETURN_FROM.key, finalFrom)
            .apply()
        touched()
        Store.mergeSettingsLocal(
            ctx,
            mapOf(
                SettingKeys.MODE_RETURN_AT.key to cleanAt,
                SettingKeys.MODE_RETURN_TO.key to finalTarget,
                SettingKeys.MODE_RETURN_FROM.key to finalFrom,
            ),
            forceTouch = true,
        )
        setOpt(SettingKeys.MODE_RETURN_AT.key, cleanAt)
        setOpt(SettingKeys.MODE_RETURN_TO.key, finalTarget)
        setOpt(SettingKeys.MODE_RETURN_FROM.key, finalFrom)
    }

    fun clearModeReturn() = setModeReturn(0L, "", "")

    /** 只冒险模式固定刷的冒险名（空=自动）：写 UI 存 + 走通用 setopt 通道让 QQ 侧立即生效。 */
    val advOnlyName: String get() = prefs.getString(KEY_ADV_ONLY_NAME, "") ?: ""

    fun setAdvOnlyName(value: String) = guard {
        prefs.edit().putString(KEY_ADV_ONLY_NAME, value).apply()
        touched()
        setOpt(KEY_ADV_ONLY_NAME, value)
    }

    /** 最优调度需要冒险时固定派的冒险名（空=自动）：写 UI 存 + 走通用 setopt 通道让 QQ 侧立即生效。 */
    val autoAdvName: String get() = prefs.getString(KEY_AUTO_ADV_NAME, "") ?: ""

    fun setAutoAdvName(value: String) = guard {
        prefs.edit().putString(KEY_AUTO_ADV_NAME, value).apply()
        touched()
        setOpt(KEY_AUTO_ADV_NAME, value)
    }

    /** 冒险目录（与排班选冒险同一份，QQ 侧读到后回传主存）：给主页「刷哪个」拼选项。 */
    fun adventureCatalog(): List<io.github.juwanhwang.autoqqpet.pet.JobCatalog.AdventureTier> =
        io.github.juwanhwang.autoqqpet.pet.JobCatalog.decodeAdventures(
            prefs.getString(io.github.juwanhwang.autoqqpet.pet.JobCatalog.KEY_ADVENTURES, "") ?: "",
        )

    /** 开启托管：先拉起 QQ（接收器是动态注册的，进程不在收不到），再下发，再起保活。 */
    fun startAuto() = guard {
        prefs.edit().putBoolean(ModulePrefs.KEY_AUTO_ON, true).putBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, false).apply()
        io.github.juwanhwang.autoqqpet.keepalive.StatusStore.offlineStopped = false
        io.github.juwanhwang.autoqqpet.keepalive.StatusStore.autoOn = true
        touched()
        runCatching {
            ctx.packageManager.getLaunchIntentForPackage(QQ)
                ?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        send("auto") { putExtra("attr", attr) }
        KeepAliveService.start(ctx)
        KeepAliveService.refresh(ctx)
    }

    fun stopAuto() {
        // 停止永远放行：哪怕协议改版尚未重新确认，也必须能把正在跑的托管关掉
        prefs.edit().putBoolean(ModulePrefs.KEY_AUTO_ON, false).putBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, false).apply()
        io.github.juwanhwang.autoqqpet.keepalive.StatusStore.offlineStopped = false
        io.github.juwanhwang.autoqqpet.keepalive.StatusStore.autoOn = false
        touched()
        send("autooff")
        KeepAliveService.refresh(ctx)
    }

    // ── 设置 ─────────────────────────────────────────

    fun setCareer(type: Long) = guard {
        prefs.edit().putLong(JobCatalog.KEY_CAREER, type).apply()
        touched()
        send("setwork") { putExtra("career", type) }
    }

    fun requestCatalog() = send("joblist")

    private var studyGradeCatalogToken: Any? = null

    /** 读取本地已缓存的指定 v2701 学园/年级课程快照（命中同阶段同年级的主课程目录时也可直接回落）。 */
    fun cachedStudyGradeCatalog(stage: Int, grade: Int): JobCatalog.SchoolGradeCatalog? {
        if (stage <= 0) return null
        val exactKey = "study_grade_cat_${stage}_${grade.coerceAtLeast(0)}"
        JobCatalog.SchoolGradeCatalog.parseJson(prefs.getString(exactKey, null))?.let { return it }
        if (grade > 0) {
            JobCatalog.SchoolGradeCatalog.parseJson(prefs.getString("study_grade_cat_${stage}_0", null))
                ?.takeIf { it.grade == grade }
                ?.let { return it }
        }
        val mainCourses = JobCatalog.decodeCourses(prefs.getString(JobCatalog.KEY_COURSES, "").orEmpty())
            .filter { it.isV2701 && it.stage.toInt() == stage && (grade <= 0 || it.grade == grade) }
        if (mainCourses.isNotEmpty()) {
            val first = mainCourses.first()
            return JobCatalog.SchoolGradeCatalog(
                stage = stage,
                schoolName = JobCatalog.V2701Schools.nameOf(stage),
                grade = if (grade > 0) grade else first.grade,
                gradeName = first.gradeName.removePrefix(JobCatalog.V2701Schools.nameOf(stage)).trim()
                    .ifBlank { JobCatalog.V2701Schools.defaultGradeName(stage, if (grade > 0) grade else first.grade) },
                grades = cachedStudyStageGrades(stage),
                courses = mainCourses,
                fetchedAtMs = prefs.getLong(JobCatalog.KEY_COURSES_AT, 0L),
            )
        }
        return null
    }

    /** 读取指定学园已缓存的年级解锁/结业摘要（没有时返回空，界面回退静态年级表）。 */
    fun cachedStudyStageGrades(stage: Int): List<JobCatalog.GradeSummary> {
        if (stage <= 0) return emptyList()
        return JobCatalog.SchoolGradeCatalog.parseJson(prefs.getString("study_stage_meta_$stage", null))?.grades.orEmpty()
    }

    /**
     * 按学园/年级实时向 QQ 宿主现读 v2701 课程目录（`0x9fc1_0`），返回未结课进度与年级列表并写入本地缓存。
     */
    fun fetchStudyGradeCatalog(
        stage: Int,
        grade: Int,
        onDone: (JobCatalog.SchoolGradeCatalog?, String) -> Unit,
    ) {
        val token = Any()
        studyGradeCatalogToken = token
        val main = Handler(Looper.getMainLooper())
        val timeout = Runnable {
            if (studyGradeCatalogToken === token) {
                studyGradeCatalogToken = null
                onDone(cachedStudyGradeCatalog(stage, grade), "暂未收到 QQ 回应，请确认 QQ 在运行后重试")
            }
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (studyGradeCatalogToken === token) {
                main.removeCallbacks(timeout)
                studyGradeCatalogToken = null
                val ok = msg.arg1 == 1
                val text = msg.data.getString("text").orEmpty()
                val rawJson = msg.data.getString("json").orEmpty()
                val parsed = if (ok && rawJson.isNotBlank()) JobCatalog.SchoolGradeCatalog.parseJson(rawJson) else null
                if (parsed != null) {
                    val ed = prefs.edit()
                    ed.putString("study_grade_cat_${parsed.stage}_${parsed.grade}", rawJson)
                    if (stage > 0 && grade >= 0) {
                        ed.putString("study_grade_cat_${stage}_$grade", rawJson)
                    }
                    if (parsed.grades.isNotEmpty()) {
                        ed.putString("study_stage_meta_${parsed.stage}", rawJson)
                    }
                    ed.apply()
                    touched()
                }
                onDone(parsed ?: cachedStudyGradeCatalog(stage, grade), text.ifBlank { if (ok) "已刷新课程" else "读取失败" })
            }
            true
        })
        main.postDelayed(timeout, 15_000L)
        send("study_grade_catalog") {
            putExtra("stage", stage)
            putExtra("grade", grade)
            putExtra("reply", reply)
        }
    }

    fun requestRoster() = send("roster")

    fun requestDiag() = send("diag")

    /**
     * 通用设置通道（CONTRACT §1.1）：`setopt --es key <键> --es value <字符串>`。
     * prefs 由调用方先写好（QQ 不在线时靠主存兜底），这里只负责让在线的 QQ 立即生效并推一帧快照。
     */
    fun setOpt(key: String, value: Any) {
        send(SETOPT) { putExtra("key", key).putExtra("value", value.toString()) }
    }

    /** 通用开关：写 prefs + 发 `action op=on|off`；action 为 [SETOPT] 时走通用通道。 */
    fun setToggle(key: String, value: Boolean, action: String?) = guard {
        prefs.edit().putBoolean(key, value).apply()
        touched()
        when (action) {
            null -> Unit
            SETOPT -> setOpt(key, value)
            else -> send(action) { putExtra("op", if (value) "on" else "off") }
        }
        if (key == SettingKeys.RED_PACKET_ON.key || key == SettingKeys.RED_PACKET_KEEPALIVE_ON.key) {
            if (KeepAliveService.shouldKeepAliveForRedPacket(ctx)) KeepAliveService.start(ctx)
            KeepAliveService.refresh(ctx)
        }
    }

    /** 通用单选：写 prefs + 发 `action op=<值>`；action 为 [SETOPT] 时走通用通道。 */
    fun setChoice(key: String, value: String, action: String?) = guard {
        if (key == KEY_MODE) {
            setMode(value)
            return@guard
        }
        prefs.edit().putString(key, value).apply()
        touched()
        when (action) {
            null -> Unit
            SETOPT -> setOpt(key, value)
            else -> send(action) { putExtra("op", value) }
        }
    }

    /** 通用整数：写 prefs + 发 `action op=<op> n=<值>`；action 为 [SETOPT] 时走通用通道。 */
    fun setInt(key: String, value: Int, action: String?, op: String?) = guard {
        prefs.edit().putInt(key, value).apply()
        touched()
        when (action) {
            null -> Unit
            SETOPT -> setOpt(key, value)
            else -> send(action) {
                if (op != null) putExtra("op", op)
                putExtra("n", value)
            }
        }
        if (key == SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN.key) {
            if (KeepAliveService.shouldKeepAliveForRedPacket(ctx)) KeepAliveService.start(ctx)
            KeepAliveService.refresh(ctx)
        }
    }

    // ── 提醒（主页提醒条）────────────────────────────

    /** 本地已划掉的提醒（`id|incident`；旧文本提醒为 `legacy|hash`）：QQ 那边确认前先藏起来。 */
    fun dismissedAlerts(): Set<String> = prefs.getStringSet(KEY_ALERT_DISMISSED, emptySet()).orEmpty()

    /** 划掉：本地先藏，再写回 QQ（`alert op=dismiss`），同一事件 QQ 不再挂。 */
    fun dismissAlert(id: String, incident: String) {
        val key = if (id == "legacy") incident else "$id|$incident"
        val cur = dismissedAlerts().toMutableSet().apply { add(key) }
        // 只留最近 60 条，防无限增长
        val keep = if (cur.size > 60) cur.toList().takeLast(60).toSet() else cur
        prefs.edit().putStringSet(KEY_ALERT_DISMISSED, keep).apply()
        touched()
        // 旧文本提醒（老后端）只在本地藏；新后端写回 QQ
        if (id != "legacy") send("alert") { putExtra("op", "dismiss").putExtra("id", id).putExtra("incident", incident) }
    }

    /** 立即召回（提醒条“立即召回”）：不等 71%。 */
    fun recallNow() = guard { send("recall") { putExtra("mode", "immediate") } }

    /** 拉起 QQ（去领信箱）。@return 是否拉起成功 */
    fun openQQ(): Boolean = runCatching {
        val i = ctx.packageManager.getLaunchIntentForPackage(QQ) ?: return false
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /** 打开 QQ 的系统应用详情页（无 Root 时引导用户点「强行停止」）。 */
    fun openQQAppInfo(): Boolean = runCatching {
        ctx.startActivity(
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$QQ"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)

    enum class RestartQQOutcome {
        /** Root 强停并已重新拉起 QQ。 */
        RESTARTED,
        /** Root 强停成功，但自动拉起失败（需手动点开 QQ）。 */
        STOPPED_ONLY,
        /** 未获得 Root 权限，已自动打开 QQ 应用详情页供手动点「强行停止」。 */
        OPENED_APP_INFO,
        /** Root 与应用详情页均失败。 */
        FAILED,
    }

    private val qqRestartRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 强制重启 QQ（后台线程执行，防重入）：
     * 1. 优先尝试 Root `su -c "am force-stop com.tencent.mobileqq"` 彻底杀掉主进程及所有子进程，
     *    等待 500ms 释放单实例锁后再拉起 QQ（优先原生 Launcher Intent，失败则走 `su -c monkey` 兜底）；
     * 2. 若无 Root 权限或拒绝授权，自动跳到系统「QQ 应用详情页」让用户一键点「强行停止」。
     */
    fun forceRestartQQ(onResult: (RestartQQOutcome) -> Unit) {
        if (!qqRestartRunning.compareAndSet(false, true)) return
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val userId = io.github.juwanhwang.autoqqpet.store.UserSpace.currentUserId()
        Thread({
            val outcome = try {
                restartQQBlocking(
                    runRootCommand = ::runRootShell,
                    sleepMs = { ms -> runCatching { Thread.sleep(ms) } },
                    launchQQ = ::openQQ,
                    openAppInfo = ::openQQAppInfo,
                    userId = userId,
                )
            } catch (_: Throwable) {
                if (openQQAppInfo()) RestartQQOutcome.OPENED_APP_INFO else RestartQQOutcome.FAILED
            } finally {
                qqRestartRunning.set(false)
            }
            main.post { onResult(outcome) }
        }, "Autoqqpet-RestartQQ").start()
    }

    private fun runRootShell(cmd: String, timeoutMs: Long): Boolean = runCatching {
        val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val drain = Thread({ runCatching { proc.inputStream.use { it.readBytes() } } }, "Autoqqpet-SuDrain")
        drain.isDaemon = true
        drain.start()
        val finished = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            false
        } else {
            proc.exitValue() == 0
        }
    }.getOrDefault(false)

    private fun runRootShellOutput(cmd: String, timeoutMs: Long): String? = runCatching {
        val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val outRef = java.util.concurrent.atomic.AtomicReference<String>("")
        val reader = Thread({
            outRef.set(runCatching { proc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault(""))
        }, "Autoqqpet-SuRead")
        reader.isDaemon = true
        reader.start()
        val finished = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return@runCatching null
        }
        runCatching { reader.join(500L) }
        if (proc.exitValue() == 0) outRef.get() else null
    }.getOrNull()

    /** 后台探测系统分身空间（仅主空间使用）：返回 `null` 表示无 Root，空列表表示未开系统分身。 */
    fun inspectCloneSpaces(onResult: (List<io.github.juwanhwang.autoqqpet.store.UserSpace.CloneSpace>?) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val pkg = ctx.packageName
        Thread({
            val res = runCatching {
                io.github.juwanhwang.autoqqpet.store.UserSpace.detectCloneSpaces(pkg, ::runRootShellOutput)
            }.getOrNull()
            main.post { onResult(res) }
        }, "Autoqqpet-CloneProbe").start()
    }

    /** 后台将当前 Autoqqpet 安装到指定系统分身空间（复用本机 APK，不影响主空间）。 */
    fun installIntoCloneSpace(userId: Int, onResult: (Boolean) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val cmd = io.github.juwanhwang.autoqqpet.store.UserSpace.installCloneCommand(userId, ctx.packageName)
        Thread({
            val ok = runRootShell(cmd, 12_000L)
            main.post { onResult(ok) }
        }, "Autoqqpet-CloneInstall").start()
    }

    /** 后台从指定系统分身空间卸载 Autoqqpet（不影响主空间安装与数据）。 */
    fun uninstallFromCloneSpace(userId: Int, onResult: (Boolean) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val cmd = io.github.juwanhwang.autoqqpet.store.UserSpace.uninstallCloneCommand(userId, ctx.packageName)
        Thread({
            val ok = runRootShell(cmd, 12_000L)
            main.post { onResult(ok) }
        }, "Autoqqpet-CloneUninstall").start()
    }

    /** 后台拉起指定分身空间内的 Autoqqpet 主界面。 */
    fun launchCloneApp(userId: Int, onResult: (Boolean) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val cmd = io.github.juwanhwang.autoqqpet.store.UserSpace.launchCloneAppCommand(userId, ctx.packageName)
        Thread({
            val ok = runRootShell(cmd, 6_000L)
            main.post { onResult(ok) }
        }, "Autoqqpet-CloneLaunch").start()
    }

    /** 配置自检（R10）：QQ 现跑一次 cfgcheck，runner 落后就重建；结果随下一帧快照回来。 */
    fun cfgCheck() = send("cfgcheck") { putExtra("op", "heal") }

    /** 立即刷新：托管开着就马上跑一轮，关着只读数值并推一帧快照。 */
    /** 历史广告补领：查询当前进度。 */
    fun queryAdSweep() = send(AdSweepState.CMD_STATUS)

    /** 历史广告补领：开始一轮（QQ 侧在后台跑，进度走广播）。扫描条数与范围（打工/学习/全部）可在页面里调。 */
    fun startAdSweep() = send("adall") {
        putExtra("max", prefs.getInt(SettingKeys.AD_SWEEP_MAX.key, 500))
        putExtra("kind", prefs.getString(SettingKeys.AD_SWEEP_KIND.key, "all") ?: "all")
        putExtra("background", if (prefs.getBoolean(SettingKeys.AD_BACKGROUND_CLAIM_ON.key, false)) "1" else "0")
    }
    fun cancelAdSweep(startedAt: Long) = send("adsweepstop") { putExtra("startedAt", startedAt) }
    fun refreshNow() = send("refresh")

    /** 只要一帧最新快照（不发网络请求）。 */
    fun askSnapshot() = send("snapshot")

    /** 名单整份写回（op=set）：先把主存副本写对，界面当场就是新值。[mode] 非空时连模式一起存（wl=白名单/bl=黑名单）。 */
    fun setList(which: String, uins: Collection<String>, mode: String? = null) = guard {
        val csv = uins.joinToString(",")
        val (key, modeKey, cmd) = when (which) {
            "hire" -> Triple("hire_list", "hire_list_mode", "hire")
            "pk" -> Triple("pk_list", "pk_list_mode", "pklist")
            "care" -> Triple("care_list", "care_list_mode", "carelist")
            "coinbag" -> Triple("coinbag_list", "coinbag_list_mode", "coinbaglist")
            else -> Triple("friend_list", "friend_list_mode", which)
        }
        val entries = if (mode != null) mapOf(key to csv, modeKey to mode) else mapOf(key to csv)
        Store.mergeFriendsLocal(ctx, entries)
        send(cmd) {
            putExtra("op", "set").putExtra("uins", csv)
            if (mode != null) putExtra("mode", mode)
        }
    }

    /**
     * 火花名单整份写回。先写主存副本（界面当场是新值），再发 `spark` 给 QQ。
     * 顺手把旧的 `spark_wl` 从副本里删掉（迁移在 QQ 侧做，这里只是别再显示）。
     */
    fun setSparkBlacklist(bl: Collection<String>) = guard {
        val b = bl.map { it.trim() }.filter { it.isNotEmpty() && it.all(Char::isDigit) }.distinct()
        Store.mergeFriendsLocal(ctx, mapOf("spark_bl" to b.joinToString(","), "spark_wl" to ""))
        send("spark") { putExtra("bl", b.joinToString(",")) }
    }

    /** 火花名单模式（wl=只踩名单内 / bl=名单内不踩，默认）。 */
    fun setSparkListMode(mode: String) = guard {
        Store.mergeFriendsLocal(ctx, mapOf("spark_list_mode" to mode))
        send("spark") { putExtra("op", "mode").putExtra("mode", mode) }
    }

    /** 让 QQ 现读一次火花列表（结果经主存 friends_json 回来）。 */
    fun requestSparks() = send("sparks")

    private val lastScheduleStamp = java.util.concurrent.atomic.AtomicLong(0L)

    private fun nextScheduleStamp(): Long = lastScheduleStamp.updateAndGet { prev ->
        maxOf(System.currentTimeMillis(), prev + 1L)
    }

    /** 排班：本地 + 主存 + QQ 三处一起写（同步 commit 防进程快杀分裂，广播附带单调戳防乱序，丢了也能靠主存自愈）。 */
    fun saveSchedule(model: Schedule) = guard {
        val text = Schedule.encode(model)
        val stamp = nextScheduleStamp()
        prefs.edit().putString(Schedule.PREF_KEY, text).commit()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(Schedule.PREF_KEY to text), forceTouch = true, now = stamp)
        send("schedule") {
            putExtra("json", text)
            putExtra("stamp", stamp)
        }
    }

    /** 多套排班方案库：整库同步写入 `schedule_json`（与单排班同通道同防乱序戳）。 */
    fun saveScheduleLibrary(library: io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary) = guard {
        val clean = library.sanitized().let { lib ->
            lib.copy(plans = lib.plans.map { p -> p.copy(schedule = withUniqueIds(p.schedule)) })
        }
        val text = io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary.encode(clean)
        val stamp = nextScheduleStamp()
        prefs.edit().putString(Schedule.PREF_KEY, text).commit()
        touched()
        Store.mergeSettingsLocal(ctx, mapOf(Schedule.PREF_KEY to text), forceTouch = true, now = stamp)
        send("schedule") {
            putExtra("json", text)
            putExtra("stamp", stamp)
        }
    }

    /** 排班 JSON：本地副本优先，没存过再从主存的设置快照里找（QQ 重装后也能接回来）。 */
    fun loadSchedule(): Schedule = loadScheduleLibrary().startPlan.schedule

    /** 加载多套排班方案库（老单排班自动无缝迁为 1 套「默认排班」）。 */
    fun loadScheduleLibrary(): io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary {
        val local = prefs.getString(Schedule.PREF_KEY, null)
        val raw = if (!local.isNullOrBlank()) local
        else runCatching { Store.settingsJson(ctx).optString(Schedule.PREF_KEY) }.getOrNull()
        val lib = io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary.parse(raw)
        return lib.copy(plans = lib.plans.map { p -> p.copy(schedule = withUniqueIds(p.schedule)) })
    }

    /**
     * 步骤 id 去重：列表与拖拽都按 id 认人，重复会让列表直接崩。
     * 旧版用“毫秒 % 100000”生成 id，理论上会撞；撞了就给后一个换新 id（进度只按 id 记，影响仅限撞号的那一步）。
     */
    fun withUniqueIds(s: Schedule): Schedule {
        val seen = HashSet<String>()
        var changed = false
        val steps = s.steps.map { st ->
            if (seen.add(st.id)) st else {
                changed = true
                st.copy(id = newStepId(seen).also { seen.add(it) })
            }
        }
        return if (changed) s.copy(steps = steps) else s
    }

    fun newStepId(taken: Set<String>): String {
        var n = System.currentTimeMillis() % 100000
        while ("s$n" in taken) n = (n + 1) % 100000
        return "s$n"
    }

    companion object {
        const val ACTION_CMD = "io.github.juwanhwang.autoqqpet.CMD"
        const val QQ = "com.tencent.mobileqq"
        internal const val CMD_FORCE_STOP_QQ = "am force-stop --user 0 $QQ"
        internal const val CMD_LAUNCH_QQ_FALLBACK = "monkey -p $QQ -c android.intent.category.LAUNCHER 1"
        private const val FORCE_STOP_TIMEOUT_MS = 8_000L
        private const val LAUNCH_TIMEOUT_MS = 6_000L
        private const val RESTART_SETTLE_MS = 500L

        /** 纯逻辑强制重启 QQ 编排（可单测）：按 [userId] 精准强停当前空间 QQ → 等待释放 → 拉起；无 Root 则开系统应用详情页。 */
        internal fun restartQQBlocking(
            runRootCommand: (cmd: String, timeoutMs: Long) -> Boolean,
            sleepMs: (Long) -> Unit,
            launchQQ: () -> Boolean,
            openAppInfo: () -> Boolean,
            userId: Int = 0,
        ): RestartQQOutcome {
            val stopCmd = io.github.juwanhwang.autoqqpet.store.UserSpace.forceStopQQCommand(userId)
            val fallbackLaunchCmd = io.github.juwanhwang.autoqqpet.store.UserSpace.launchQQFallbackCommand(userId)
            val stopped = runRootCommand(stopCmd, FORCE_STOP_TIMEOUT_MS)
            if (!stopped) {
                return if (openAppInfo()) RestartQQOutcome.OPENED_APP_INFO else RestartQQOutcome.FAILED
            }
            sleepMs(RESTART_SETTLE_MS)
            val relaunched = launchQQ() || runRootCommand(fallbackLaunchCmd, LAUNCH_TIMEOUT_MS)
            return if (relaunched) RestartQQOutcome.RESTARTED else RestartQQOutcome.STOPPED_ONLY
        }
        const val KEY_MODE = "adv_mode"
        const val KEY_ADV_ONLY_NAME = "adv_only_name"
        const val KEY_AUTO_ADV_NAME = "auto_adv_name"
        const val KEY_AUTO_GOAL = "auto_goal"
        const val KEY_PRESET_SCHEDULE = "preset_schedule"
        const val SETOPT = "setopt"
        const val KEY_ALERT_DISMISSED = "alert_dismissed"
        const val PROJECT_URL = "https://github.com/As-Care/Autoqqpet"
        const val ISSUE_URL = "https://github.com/As-Care/Autoqqpet/issues/new"
        const val GROUP_URL = "https://t.me/Juwan_H"
    }
}

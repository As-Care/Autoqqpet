package io.github.juwanhwang.autoqqpet.store

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.pet.JobCatalog
import io.github.juwanhwang.autoqqpet.pet.JobUnlockBackup
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * 「设置 / 当日进度」的**主存**，放在模块自己的数据目录里。
 *
 * 为什么要挪：这两份数据以前一直写在**被 Hook 应用（QQ）的数据目录**里 —— 那是别人家的目录。
 * 真机 2026-10-11 撞上：QQ 从 9.3.65 升到 9.3.75（重装）后，用户精心调好的任务模式、打工方向、
 * 当日累计与台账全部消失（`counts` 变空、设置回默认）。模块自有目录只有卸载本模块才会清，
 * QQ 怎么重装/清数据都不受影响，所以配置的真值应该放这儿。
 *
 * 通道为什么是广播而不是 ContentProvider：Android 11+ 的包可见性限制下，
 * 跨包访问 provider 需要**调用方**（QQ）在它的清单里声明 `<queries>`，而我们改不了 QQ 的清单；
 * 真机实测 QQ 进程里报 `Failed to find provider info …` / `Unknown authority`（shell 同一 URI 却能通）。
 * 广播不受包可见性限制，且这条通道本来就在用 —— QQ 进程的 `STATUS`/`JOBS` 心跳就是这么进来的。
 */
object Store {

    private const val TAG = "Store"
    const val FILE = "autoqqpet_store"
    const val ACTION = "io.github.juwanhwang.autoqqpet.STORE"

    /**
     * 跨进程广播的签名级权限（清单里同名 `<permission>`，protectionLevel=signature）：发送方
     * 必须是与本模块同签名的应用，也就是只有模块 App 自己。挂在「接收方跑在 QQ 进程里、
     * 合法发送方是模块 App」的注册点上（命令广播、SideStore 的 STORE 接收端）。
     * 反方向（发送方是 QQ 进程）挂不了：QQ 用腾讯的签名，永远拿不到这个权限——那几条通道
     * 的决定与理由见清单注释与 docs/CONTRACT.md §3.4。
     */
    val PERMISSION_BROADCAST: String = "${BuildConfig.APPLICATION_ID}.permission.BROADCAST"
    const val EXTRACT_SETTINGS = "settings_json"
    const val EXTRACT_DAILY = "daily_json"
    /** 好友名单与最近一次 PK 对手也进主存：它们存在 QQ 目录，界面直接读不到（“拉黑刚才那个”需要知道是谁）。 */
    const val EXTRACT_FRIENDS = "friends_json"
    /**
     * 诊断快照（QQ 进程生成的纯文本：版本、读数、目录候选与淘汰原因、当日决策计数、当日日志尾部）。
     * 为什么必须走这个通道：日志写在 QQ 进程的文件里，模块 App 是另一个应用，无 Root 就读不到。
     */
    const val EXTRACT_DIAG = "diag_json"
    const val EXTRACT_DIAG_AT = "diag_at"
    /** 自动抢红包单条实时记录事件（QQ 侧抢包后发往模块主存，避免整表广播超 Binder 限制）。 */
    const val EXTRACT_RED_PACKET_EVENT = "red_packet_event_json"
    /** 模块主存持久化的自动抢红包历史记录 JSON 数组（最新在前，上限 2000 条）。 */
    const val EXTRACT_RED_PACKET_RECORDS = "red_packet_records_json"
    /** 用户清空抢红包历史的时间戳墓碑，防止 QQ 本地缓冲把旧记录回灌复活。 */
    const val EXTRACT_RED_PACKET_CLEARED_AT = "red_packet_cleared_at"
    /** 模块主存持久化的独立抢红包滚动运行日志 JSON 数组（最新在前，上限 240 条）。 */
    const val EXTRACT_RED_PACKET_LOGS = "red_packet_logs_json"
    /** 用户清空抢红包运行日志的时间戳墓碑，防止旧缓冲回灌。 */
    const val EXTRACT_RED_PACKET_LOGS_CLEARED_AT = "red_packet_logs_cleared_at"
    /** 打工目录（模块 App 存的 `work_catalog` Tier 串）随 ask 回信送回 QQ，灌 QQ 侧岗位缓存（R3）。 */
    const val EXTRACT_CATALOG = "work_catalog"
    /** QQ 进程刚起来、本地配置是空的时候用：向模块 App 要一次备份。 */
    const val EXTRA_ASK = "ask"

    /** 模块 App 自己的包名（= applicationId，与 namespace 不同）。 */
    val MODULE_PKG: String = BuildConfig.APPLICATION_ID

    /**
     * 需要同步进主存的设置键（与 QQ 进程读的 `autoqqpet_settings` 键同名同型）。
     * 由 [SettingKeys] 登记表派生：新增设置只登记一处。主题、协议指纹、目录缓存这些 UI 自用键不在其中。
     */
    val SETTINGS_KEYS: Set<String> = SettingKeys.ALL.map { it.key }.toSet()

    /**
     * 存的是 Long 的键。JSON 不分 Int/Long（5 会被解成 Int），而本地用 getLong 读 ——
     * 恢复时必须按这份名单强制写回 Long，否则“备份里有值、读出来却是默认”
     * （真机 2026-10-11 模拟重装验证：`work_career` 没恢复成 type=5）。设置部分由登记表派生，`pend.end` 是当日进度里的。
     */
    val LONG_KEYS: Set<String> = SettingKeys.ALL.filter { it.type == SettingKeys.Type.LONG }.map { it.key }.toSet() +
        setOf(
            "pend.at", "pend.end", "pend.sec", "pend.sub", "pend.career", "pend.deducted_sec",
            "pend.enc_at", "pend.weather.next", "claim.at", "gold.start.at", "last_card_drop_at", "last_task_end",
        )

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 收到 QQ 进程送来的备份，落盘（模块自有目录）。日账本同时按 `__uin` 独立留档，防多号切换互相覆盖。 */
    fun saveBackup(context: Context, slot: String, json: String?) {
        if (json.isNullOrEmpty()) return
        val sp = prefs(context)
        val ed = sp.edit()
        val data = if (slot == EXTRACT_DAILY) {
            val merged = mergeDailyBackup(json, sp.getString(slot, null))
            val uin = runCatching { JSONObject(merged).optString("__uin", "").trim() }.getOrDefault("")
            if (uin.isNotEmpty() && uin != "0") {
                val scopedKey = "${EXTRACT_DAILY}_$uin"
                ed.putString(scopedKey, mergeDailyBackup(json, sp.getString(scopedKey, null)))
            }
            merged
        } else json
        if (slot == EXTRACT_DAILY) ed.putString(slot, data).commit()
        else ed.putString(slot, data).apply()
        PLog.d(TAG, "已收下主存备份 $slot（${data.length} 字节）")
    }

    /** 空台账不能清空已有统计，但其中的职业解锁请求仍须保存。广播乱序时也不能回滚限额；切号（`__uin` 变化）直接切换为新号账本。 */
    internal fun mergeDailyBackup(incomingJson: String, localJson: String?): String {
        if (localJson.isNullOrBlank()) return incomingJson
        val local = runCatching { JSONObject(localJson) }.getOrNull() ?: return incomingJson
        val inc = runCatching { JSONObject(incomingJson) }.getOrNull() ?: return localJson
        val incUin = inc.optString("__uin", "").trim()
        val oldUin = local.optString("__uin", "").trim()
        if (incUin.isNotEmpty() && oldUin.isNotEmpty() && incUin != oldUin) {
            return incomingJson
        }
        val day = inc.optInt("day", -1)
        val oldDay = local.optInt("day", -1)
        val keepLocal = day < oldDay || dailyEmptyOverwriteBlocked(
            day, inc.optString("counts"), inc.optString("ledger"),
            oldDay, local.optString("counts"), local.optString("ledger"),
        )
        val target = if (keepLocal) local else inc
        val other = if (keepLocal) inc else local
        // 同号同日备份做单调合并：防止 QQ 因异常重启加载了较旧本地 prefs 后，把主存里当天已经记下的多趟台账/计数/实收盖丢
        if (day >= 0 && day == oldDay) {
            for (k in listOf("counts", "rewards", "dec_stats")) {
                val a = target.optString(k, "")
                val b = other.optString(k, "")
                if (a.isNotEmpty() || b.isNotEmpty()) {
                    target.put(k, io.github.juwanhwang.autoqqpet.pet.DailyStore.mergePairsMax(a, b))
                }
            }
            if (target.has("adv_minutes") || other.has("adv_minutes")) {
                target.put("adv_minutes", maxOf(target.optInt("adv_minutes", 0), other.optInt("adv_minutes", 0)))
            }
            for (k in listOf("ledger_ids", "done_ids", "settled", "counted_ids", "started_ids", "confirmed_hired_ids")) {
                val a = target.optString(k, "")
                val b = other.optString(k, "")
                if (a.isNotEmpty() || b.isNotEmpty()) {
                    target.put(k, io.github.juwanhwang.autoqqpet.pet.DailyStore.unionCsv(a, b))
                }
            }
            val ledA = target.optString("ledger", "")
            val ledB = other.optString("ledger", "")
            if (ledA.isNotEmpty() || ledB.isNotEmpty()) {
                target.put("ledger", io.github.juwanhwang.autoqqpet.pet.DailyStore.mergeLedger(ledA, ledB))
            }
            val curveA = target.optString("gold_curve", "")
            val curveB = other.optString("gold_curve", "")
            if (curveA.isNotEmpty() || curveB.isNotEmpty()) {
                target.put("gold_curve", io.github.juwanhwang.autoqqpet.pet.DailyStore.mergeCurve(curveA, curveB))
            }
        }
        JobUnlockBackup.mergeInto(target, other, includeToday = day == oldDay)
        val histA = other.optString("report_history", "")
        val histB = target.optString("report_history", "")
        if (histA.isNotBlank() || histB.isNotBlank()) {
            target.put("report_history", io.github.juwanhwang.autoqqpet.pet.DailyReport.mergeHistories(histA, histB))
        }
        return target.toString()
    }

    /** 日账本载荷算不算「空」：没有一行计数（`counts` 缺失/空白）且没有台账（`ledger` 缺失/空白）。保守口径，两样都缺才算空。 */
    internal fun dailyLedgerIsEmpty(counts: String?, ledger: String?): Boolean =
        counts.isNullOrBlank() && ledger.isNullOrBlank()

    /**
     * 防清空保护的判定（纯函数，可测）：**同一天的账本，有内容的一侧永远不能被空的一侧盖掉。**
     * 拦下的充要条件：来件带有效日号（≥0）且与本地同日、来件是空账本、本地已有内容。
     * 跨天不拦（新一天的账本为空是正常的，清零走 DailyStore 的跨天归档）；来件没带日号不拦
     * （证不出同日）；两边都空不拦（首次安装、都还没记数，收下无害）。
     */
    internal fun dailyEmptyOverwriteBlocked(
        incomingDay: Int, incomingCounts: String?, incomingLedger: String?,
        localDay: Int, localCounts: String?, localLedger: String?,
    ): Boolean =
        incomingDay >= 0 && incomingDay == localDay &&
            dailyLedgerIsEmpty(incomingCounts, incomingLedger) &&
            !dailyLedgerIsEmpty(localCounts, localLedger)

    /** [dailyEmptyOverwriteBlocked] 的 JSON 入口：任一侧解析不出就按「不拦」走原有行为。 */
    internal fun dailyOverwriteBlocked(incomingJson: String, localJson: String?): Boolean {
        val inc = runCatching { JSONObject(incomingJson) }.getOrNull() ?: return false
        val local = runCatching { JSONObject(localJson ?: "") }.getOrNull() ?: return false
        val incUin = inc.optString("__uin", "").trim()
        val localUin = local.optString("__uin", "").trim()
        if (incUin.isNotEmpty() && localUin.isNotEmpty() && incUin != localUin) return false
        return dailyEmptyOverwriteBlocked(
            inc.optInt("day", -1), inc.optString("counts", ""), inc.optString("ledger", ""),
            local.optInt("day", -1), local.optString("counts", ""), local.optString("ledger", ""),
        )
    }

    /** 诊断快照单独收：它不是配置，不参与恢复，只给界面打包用。 */
    fun saveDiag(context: Context, text: String, at: Long) {
        prefs(context).edit().putString(EXTRACT_DIAG, text).putLong(EXTRACT_DIAG_AT, at).apply()
        PLog.i(TAG, "🧾 已收下诊断快照（${text.length} 字符）")
    }

    private val redPacketLock = Any()

    /** 读取模块主存中的自动抢红包历史记录。 */
    fun readRedPacketRecords(context: Context): List<io.github.juwanhwang.autoqqpet.optimizer.RedPacketRecord> =
        io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.parseList(
            prefs(context).getString(EXTRACT_RED_PACKET_RECORDS, null),
        )

    /** 收到 QQ 侧广播来的单条抢红包记录，按 billNo 去重合并落盘。 */
    fun appendRedPacketRecord(context: Context, eventJson: String) {
        val rec = io.github.juwanhwang.autoqqpet.optimizer.RedPacketRecord.parse(eventJson) ?: return
        synchronized(redPacketLock) {
            val sp = prefs(context)
            val clearedAt = sp.getLong(EXTRACT_RED_PACKET_CLEARED_AT, 0L)
            val existing = io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.parseList(
                sp.getString(EXTRACT_RED_PACKET_RECORDS, null),
            )
            val merged = io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.mergeRecords(
                existing = existing,
                incoming = listOf(rec),
                clearedAtMs = clearedAt,
            )
            sp.edit().putString(
                EXTRACT_RED_PACKET_RECORDS,
                io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.encodeList(merged),
            ).commit()
        }
    }

    /** 合并来自 QQ 本地缓冲的多条抢红包记录（补偿模块曾被后台冻结时漏收的记录）。 */
    fun mergeRedPacketRecords(context: Context, listJson: String) {
        val incoming = io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.parseList(listJson)
        if (incoming.isEmpty()) return
        synchronized(redPacketLock) {
            val sp = prefs(context)
            val clearedAt = sp.getLong(EXTRACT_RED_PACKET_CLEARED_AT, 0L)
            val existing = io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.parseList(
                sp.getString(EXTRACT_RED_PACKET_RECORDS, null),
            )
            val merged = io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.mergeRecords(
                existing = existing,
                incoming = incoming,
                clearedAtMs = clearedAt,
            )
            val encoded = io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory.encodeList(merged)
            if (encoded != sp.getString(EXTRACT_RED_PACKET_RECORDS, null)) {
                sp.edit().putString(EXTRACT_RED_PACKET_RECORDS, encoded).commit()
            }
        }
    }

    /** 清空全部抢红包记录，并记下清空时间戳防止旧缓冲回灌。 */
    fun clearRedPacketRecords(context: Context, nowMs: Long = System.currentTimeMillis()) {
        synchronized(redPacketLock) {
            prefs(context).edit()
                .putString(EXTRACT_RED_PACKET_RECORDS, "[]")
                .putLong(EXTRACT_RED_PACKET_CLEARED_AT, nowMs)
                .commit()
        }
    }

    /** 读取主存中的独立抢红包运行日志（最新在前）。 */
    fun readRedPacketLogs(context: Context): List<io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry> =
        io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.parseList(
            prefs(context).getString(EXTRACT_RED_PACKET_LOGS, null),
        )

    /** 追加一条模块侧或本机产生的独立抢红包运行日志（如通知栏推送唤醒、后台保活探针）。 */
    fun appendRedPacketLog(
        context: Context,
        cat: String,
        text: String,
        source: String = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.SRC_APP,
        atMs: Long = System.currentTimeMillis(),
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val entry = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry(
            atMs = atMs,
            cat = cat,
            source = source,
            text = clean,
        )
        synchronized(redPacketLock) {
            val sp = prefs(context)
            val clearedAt = sp.getLong(EXTRACT_RED_PACKET_LOGS_CLEARED_AT, 0L)
            val existing = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.parseList(
                sp.getString(EXTRACT_RED_PACKET_LOGS, null),
            )
            val merged = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.merge(
                existing = existing,
                incoming = listOf(entry),
                clearedAtMs = clearedAt,
            )
            sp.edit().putString(
                EXTRACT_RED_PACKET_LOGS,
                io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.encodeList(merged),
            ).commit()
        }
    }

    /** 合并来自 QQ 侧滚动缓冲的抢红包运行日志（保留模块侧推送唤醒/保活日志与 QQ 侧跳过/拆包日志）。 */
    fun mergeRedPacketLogs(context: Context, listJson: String) {
        val incoming = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.parseList(listJson)
        if (incoming.isEmpty()) return
        synchronized(redPacketLock) {
            val sp = prefs(context)
            val clearedAt = sp.getLong(EXTRACT_RED_PACKET_LOGS_CLEARED_AT, 0L)
            val existing = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.parseList(
                sp.getString(EXTRACT_RED_PACKET_LOGS, null),
            )
            val merged = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.merge(
                existing = existing,
                incoming = incoming,
                clearedAtMs = clearedAt,
            )
            val encoded = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.encodeList(merged)
            if (encoded != sp.getString(EXTRACT_RED_PACKET_LOGS, null)) {
                sp.edit().putString(EXTRACT_RED_PACKET_LOGS, encoded).commit()
            }
        }
    }

    /** 清空独立抢红包运行日志，并记下清空时间戳防止旧缓冲回灌。 */
    fun clearRedPacketLogs(context: Context, nowMs: Long = System.currentTimeMillis()) {
        synchronized(redPacketLock) {
            prefs(context).edit()
                .putString(EXTRACT_RED_PACKET_LOGS, "[]")
                .putLong(EXTRACT_RED_PACKET_LOGS_CLEARED_AT, nowMs)
                .commit()
        }
    }

    fun read(context: Context, slot: String): String? = prefs(context).getString(slot, null)

    /**
     * 界面改设置时直接合并进主存（同进程，不用 binder）。
     * 这样即使 QQ 当时没在跑、广播送不到，改动也已经落到持久主存。
     *
     * @param forceTouch 为 true 时即使主存已有相同值也强制刷新 `__at`、`settings_local_keys` 与
     *                   `settings_pending_keys`（例如用户重新保存一份尚未送达 QQ 的排班）。
     */
    fun mergeSettingsLocal(
        context: Context,
        delta: Map<String, Any?>,
        forceTouch: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ) {
        synchronized(storeLock) {
            val sp = prefs(context)
            val obj = runCatching { JSONObject(sp.getString(EXTRACT_SETTINGS, "{}") ?: "{}") }.getOrDefault(JSONObject())
            // 默认只合并真变化的键（R10：值没变就不盖新戳，免得“没改动的旧值”因为戳更新而压过 QQ 侧的新值）；
            // forceTouch=true 时保留同值键，用于用户显式重存时续期待确认保护。
            val usable = delta.filterKeys { it in SETTINGS_KEYS }.filterValues { it != null }
                .let { map -> if (forceTouch) map else map.filter { (k, v) -> !sameValue(obj.opt(k), v) } }
            if (usable.isEmpty()) return
            usable.forEach { (k, v) -> obj.put(k, v) }
            if (SettingKeys.ADV_MODE.key in usable) {
                obj.put(SettingsStamp.MODE, maxOf(now, obj.optLong(SettingsStamp.MODE) + 1L))
            }
            val stampedAt = maxOf(now, obj.optLong(SettingsStamp.KEY, 0L))
            obj.put(SettingsStamp.KEY, stampedAt)
            // 分键新鲜度：记下每个键的本地修改时刻（receiveHostSettings 用），过期记录顺手清掉
            val ats = runCatching { JSONObject(sp.getString(SETTINGS_LOCAL_KEYS, "{}") ?: "{}") }.getOrDefault(JSONObject())
            usable.keys.forEach { ats.put(it, now) }
            ats.keys().asSequence().toList().forEach { if (now - ats.optLong(it, 0L) > 600_000L) ats.remove(it) }
            // 未确认本地编辑（无 90s 过期）：直到收到 QQ 回传同键同值 ACK 才清除
            val pending = runCatching { JSONObject(sp.getString(SETTINGS_PENDING_KEYS, "{}") ?: "{}") }.getOrDefault(JSONObject())
            usable.keys.forEach { pending.put(it, now) }
            sp.edit()
                .putString(EXTRACT_SETTINGS, obj.toString())
                .putString(SETTINGS_LOCAL_KEYS, ats.toString())
                .putString(SETTINGS_PENDING_KEYS, pending.toString())
                .commit()
        }
    }

    /**
     * 启动补齐的增量（纯函数，可测）：登记表里、主存完全没有、界面 prefs 里有值的键 → 界面值。
     * 只认「主存缺失」：主存已有的键哪怕与界面值不同也绝不进增量（安全边界见 [backfillMissingSettings]）。
     * 主存里是 JSON null 的按缺失算——那不算有值。
     */
    internal fun missingSettingsDelta(storeJson: JSONObject, uiValues: Map<String, Any?>): Map<String, Any?> =
        SETTINGS_KEYS
            .filter { k -> (!storeJson.has(k) || storeJson.opt(k) == JSONObject.NULL) && uiValues[k] != null }
            .associateWith { k -> uiValues[k] }

    /**
     * 启动自愈：把「界面里有、主存里完全没有」的设置键用界面值补进主存
     * （走 [mergeSettingsLocal] 的逐键合并与分键戳记账），返回实际补进的键数。
     *
     * 为什么需要：整份替换时期（2026-10-19 修复前）被 QQ 上交删掉的键只剩界面 prefs 里有
     * （真机：息屏时暂停、夜间暂停起止、结算等待、天色不对自动召回 5 个）。通道修好之后
     * 今后的改动不会再丢，但存量缺口不会自己长回来：启动时主存→界面是单向的（防 R10），
     * 界面→主存只有改动监听的逐键 delta，用户不重新拨一次就永远缺着，QQ 侧也永远拿不到。
     *
     * 为什么只补缺失是安全的（与 R10 的分界）：R10 防的是「给旧值盖新戳、压过更新的值」。
     * 补齐只往主存的**空位**写：凡是已经过戳比较进了主存的值（界面改动、QQ 上交合并）一律不碰，
     * 不存在把谁的新值压下去。而「主存缺、界面有」只可能来自「这份值从没成功同步过」——
     * QQ 拿到设置只有两条路：从主存灌回（主存没有，它手里就不会有更新的值）、或界面改设置
     * 的广播（送达时界面监听已先把同一值合进主存，主存就不会缺）。所以不存在「QQ 攥着一份
     * 更新的值、等着被补齐值压过」的情形，补进去的界面值就是用户最后设定的那份；它按
     * [mergeSettingsLocal] 的规矩记分键戳，之后与 QQ 上交的合并裁决与「用户刚重新拨过一次」无异。
     *
     * 补齐只写主存、不写界面 prefs，不会触发界面的镜像监听（它只盯界面 prefs），无回环；
     * 也不直接碰 QQ——主存补齐后，走既有的 QQ 拉取 / 上交逐键合并链，键自然会到 QQ 侧。
     */
    fun backfillMissingSettings(context: Context): Int {
        val ui = context.getSharedPreferences(io.github.juwanhwang.autoqqpet.ModulePrefs.NAME, Context.MODE_PRIVATE)
        val delta = missingSettingsDelta(settingsJson(context), ui.all)
        if (delta.isEmpty()) return 0
        mergeSettingsLocal(context, delta)
        val after = settingsJson(context)
        val filled = delta.keys.filter { after.has(it) }
        if (filled.isNotEmpty()) PLog.i(TAG, "🧩 主存缺 ${filled.size} 项设置，已用界面现值补齐：${filled.joinToString("、")}")
        return filled.size
    }

    /** JSON 里的值与 prefs 里的值是否相同（JSON 不分 Int/Long，数字按 long 比）。 */
    fun sameValue(a: Any?, b: Any?): Boolean = when {
        a == null || a == JSONObject.NULL -> b == null
        a is Number && b is Number -> a.toLong() == b.toLong()
        else -> a == b
    }

    private val storeLock = Any()
    private val applyingDepth = AtomicInteger(0)

    /** 正在把 QQ 侧的设置写进界面 prefs（R8）：Application 的镜像监听见此标志就不往回合并（防回环）。 */
    @Volatile var applyingFromHost: Boolean = false
        private set

    @PublishedApi
    internal fun enterApplyingFromHost() {
        applyingDepth.incrementAndGet()
        applyingFromHost = true
    }

    @PublishedApi
    internal fun exitApplyingFromHost() {
        if (applyingDepth.decrementAndGet() <= 0) {
            applyingDepth.set(0)
            applyingFromHost = false
        }
    }

    /** 在宿主回写保护区内执行对 `autoqqpet_ui` 的写入，防止误触发镜像监听写回主存。 */
    inline fun <T> runApplyingFromHost(block: () -> T): T {
        enterApplyingFromHost()
        return try { block() } finally { exitApplyingFromHost() }
    }

    /** 界面本地改设置的分键时刻（主存 prefs 里的 JSON）：合并 QQ 上交时，刚改过的键不许被旧值盖。 */
    const val SETTINGS_LOCAL_KEYS = "settings_local_keys"

    /** 尚未被 QQ 回传 ACK 确认的本地编辑键（JSON：`key -> localEditAtMs`），不随 90s 过期。 */
    const val SETTINGS_PENDING_KEYS = "settings_pending_keys"

    /** QQ 侧 `persist(changedKeys)` 随备份附带的本次真实变更键名数组（可选，兼容旧版宿主）。 */
    const val KEY_CHANGED_KEYS = "__changed_keys"

    /** 分键新鲜度窗口：兼容旧版不带 `__changed_keys` 宿主时的辅助保护窗。 */
    const val SETTINGS_GUARD_WINDOW_MS = 90_000L

    /** 保护命中/拒收后回推主存的最小间隔，防止双端竞态触发广播风暴。 */
    const val REPUSH_MIN_INTERVAL_MS = 10_000L

    /** QQ 侧会自主变更的键（掉线自动停、开职业/冲榜完成自动切挡等）。 */
    val HOST_AUTONOMOUS_KEYS: Set<String> = setOf(
        SettingKeys.AUTO_ON.key,
        SettingKeys.ADV_MODE.key,
        SettingKeys.CAREER_PREV_MODE.key,
        SettingKeys.RANK_PREV_MODE.key,
        SettingKeys.RANK_TARGET_WEEK.key,
        SettingKeys.CARD_PREV_MODE.key,
        SettingKeys.MODE_RETURN_AT.key,
        SettingKeys.MODE_RETURN_TO.key,
        SettingKeys.MODE_RETURN_FROM.key,
    )

    /** 仅由 UI 侧编辑、QQ 从不自主改动的权威键（旧版全量上交绝不覆盖本地非空值）。 */
    val UI_AUTHORITATIVE_KEYS: Set<String> = setOf(
        SettingKeys.SCHEDULE_JSON.key,
    )

    @Volatile private var lastRepushAt: Long = 0L

    internal fun resetRepushThrottleForTest() {
        lastRepushAt = 0L
    }

    fun localKeyAts(context: Context): Map<String, Long> = runCatching {
        val o = JSONObject(prefs(context).getString(SETTINGS_LOCAL_KEYS, "{}") ?: "{}")
        o.keys().asSequence().associateWith { o.optLong(it, 0L) }.filterValues { it > 0 }
    }.getOrDefault(emptyMap())

    fun pendingKeyAts(context: Context): Map<String, Long> = runCatching {
        val o = JSONObject(prefs(context).getString(SETTINGS_PENDING_KEYS, "{}") ?: "{}")
        o.keys().asSequence().associateWith { o.optLong(it, 0L) }.filterValues { it > 0 }
    }.getOrDefault(emptyMap())

    private fun encodeLongMap(map: Map<String, Long>): String =
        JSONObject().apply { map.forEach { (k, v) -> put(k, v) } }.toString()

    /** 在 [windowMs] 内被界面改过的键（纯函数，可测）。 */
    fun freshLocalKeys(ats: Map<String, Long>, now: Long, windowMs: Long = SETTINGS_GUARD_WINDOW_MS): Set<String> =
        ats.filterValues { now - it in 0..windowMs }.keys

    /**
     * 设置合并（纯函数，可测）：incoming 逐键并入 local，但 [protectedKeys] 里本地有的值保留——
     * 这些键刚在界面改过，QQ 那份还没跟上。传输元字段 `__changed_keys` 不写入持久设置。
     */
    fun mergeSettingsJson(localJson: String, incomingJson: String, protectedKeys: Set<String>): String {
        val local = runCatching { JSONObject(localJson) }.getOrDefault(JSONObject())
        val inc = runCatching { JSONObject(incomingJson) }.getOrDefault(JSONObject())
        inc.keys().forEach { k ->
            if (k == KEY_CHANGED_KEYS) return@forEach
            if (k == SettingsStamp.MODE) {
                val mode = SettingKeys.ADV_MODE.key
                if (mode in protectedKeys || !inc.has(mode) || inc.optLong(k) < local.optLong(k)) return@forEach
            }
            if (k in protectedKeys && local.has(k)) return@forEach
            local.put(k, inc.opt(k))
        }
        return local.toString()
    }

    /**
     * 收下 QQ 上交后应落盘的主存内容（纯函数，可测）：逐键合并，**绝不整份替换**。
     * 上交里有的键以它为准（[protectedKeys] 除外，保留本地）；主存独有的键原样保留；
     * 最后盖 [now]——QQ 那份戳是它自己落盘时盖的、比主存新，不盖新戳它会按“比我旧”
     * 拒收回灌，只能等重启才对齐（2026-10-17 真机连带症状）。
     */
    internal fun mergedHostSettings(localJson: String, incomingJson: String, protectedKeys: Set<String>, now: Long): String {
        val mergedObj = JSONObject(mergeSettingsJson(localJson, incomingJson, protectedKeys))
        mergedObj.put(SettingsStamp.KEY, now)
        return mergedObj.toString()
    }

    /**
     * 收到 QQ 上交的设置（R8/R10）：
     *  - 先对 `settings_pending_keys` 做同键同值 ACK 核销；
     *  - 戳比主存旧 → 拒收，并按节流回送主存这份给 QQ；
     *  - 仍在 `settings_pending_keys` 中的本地编辑无条件保护（无 90s 过期）；
     *  - 若来件附带 `__changed_keys`：
     *    - `HOST_AUTONOMOUS_KEYS`（`auto_on`/`adv_mode`/`career_prev_mode`）在 `__changed_keys` 内且
     *      来件戳严格新于本地编辑时刻（或未在 pending 中）时采纳并清 pending（保留掉线自动停与开职业自动切挡）；
     *    - 任何不在 `__changed_keys` 内的键均不得覆盖本地已有值；
     *  - 兼容旧版未带 `__changed_keys` 的宿主：仍保护所有 pending 键，且绝不让旧宿主覆盖本地非空 `schedule_json`；
     *  - 本地主存完全缺失的键（如重装恢复）照常采纳 QQ 备份。
     * @return 写进界面 prefs 的键数（-1=拒收）
     */
    fun receiveHostSettings(context: Context, json: String, now: Long = System.currentTimeMillis()): Int {
        val inc = runCatching { JSONObject(json) }.getOrNull() ?: return 0
        var repushPayload: String? = null
        var uiToApply: JSONObject? = null
        val rejected: Boolean

        synchronized(storeLock) {
            val sp = prefs(context)
            val cur = runCatching { JSONObject(sp.getString(EXTRACT_SETTINGS, "{}") ?: "{}") }.getOrDefault(JSONObject())
            val pendingMap = pendingKeyAts(context).toMutableMap()
            val localAts = localKeyAts(context)
            var pendingDirty = false
            val mode = SettingKeys.ADV_MODE.key
            val modeStamp = inc.optLong(SettingsStamp.MODE)
            val currentStamp = cur.optLong(SettingsStamp.MODE)
            // 旧版 QQ 没有点击戳，仍允许其报告开职业完成。其它模式不应被迟到的手动切换回执覆盖。
            val legacyCompletion = modeStamp == 0L && cur.optString(mode) == "career"
            val staleMode = inc.has(mode) && !legacyCompletion && SettingsStamp.staleMode(
                modeStamp, currentStamp, cur.optString(mode), inc.optString(mode),
                inc.optInt(SettingKeys.RANK_TARGET_WEEK.key, -1),
            )

            // 1) 同键同值即视为 QQ 已 ACK，清除 pending
            for (k in pendingMap.keys.toList()) {
                if (staleMode && SettingsStamp.isModeKey(k)) continue
                if (inc.has(k) && cur.has(k) && sameValue(inc.opt(k), cur.opt(k))) {
                    pendingMap.remove(k)
                    pendingDirty = true
                }
            }

            val incAt = inc.optLong(SettingsStamp.KEY, 0L)
            val curAt = cur.optLong(SettingsStamp.KEY, 0L)
            if (!SettingsStamp.accept(incAt, curAt)) {
                if (pendingDirty) {
                    sp.edit().putString(SETTINGS_PENDING_KEYS, encodeLongMap(pendingMap)).commit()
                }
                PLog.i(TAG, "🗂 QQ 上交的设置比主存旧（${incAt} < ${curAt}），不收；回送主存这份")
                repushPayload = cur.toString()
                rejected = true
            } else {
                rejected = false
                val changedKeys: Set<String>? = inc.optJSONArray(KEY_CHANGED_KEYS)?.let { arr ->
                    LinkedHashSet<String>().apply {
                        for (i in 0 until arr.length()) {
                            val s = arr.optString(i, "")
                            if (s.isNotEmpty()) add(s)
                        }
                    }
                }
                val fresh = freshLocalKeys(localAts, now)
                val protected = LinkedHashSet<String>()

                for (k in inc.keys().asSequence().toList()) {
                    if (SettingKeys.def(k) == null) continue
                    val curHasValue = cur.has(k) && cur.opt(k) != JSONObject.NULL
                    if (!curHasValue) {
                        if (pendingMap.remove(k) != null) pendingDirty = true
                        continue
                    }
                    if (sameValue(inc.opt(k), cur.opt(k))) continue
                    if (staleMode && SettingsStamp.isModeKey(k)) {
                        protected += k
                        continue
                    }

                    val isPending = k in pendingMap
                    val localEditAt = maxOf(pendingMap[k] ?: 0L, localAts[k] ?: 0L)

                    if (k in HOST_AUTONOMOUS_KEYS && changedKeys != null && k in changedKeys) {
                        val sameSelection = k == mode && modeStamp > 0L && modeStamp == currentStamp
                        if (!isPending || incAt > localEditAt || sameSelection) {
                            if (pendingMap.remove(k) != null) pendingDirty = true
                            continue
                        }
                        protected += k
                        continue
                    }

                    if (isPending) {
                        protected += k
                        continue
                    }

                    if (changedKeys != null && k !in changedKeys) {
                        protected += k
                        continue
                    }

                    if (k in UI_AUTHORITATIVE_KEYS) {
                        val localNonEmpty = (cur.opt(k) as? String)?.isNotEmpty() == true
                        if ((changedKeys == null && localNonEmpty) || k in fresh) {
                            protected += k
                        }
                        continue
                    }

                    if (k in fresh) {
                        protected += k
                    }
                }

                if (protected.isNotEmpty()) {
                    PLog.i(TAG, "🛡 ${protected.joinToString("、")} 本地编辑受保护，QQ 上交的旧值不采纳；合并后回送 QQ")
                }

                val mergedStamp = if (protected.isNotEmpty()) maxOf(now, incAt + 1L) else maxOf(now, incAt)
                val merged = mergedHostSettings(cur.toString(), json, protected, mergedStamp)
                sp.edit()
                    .putString(EXTRACT_SETTINGS, merged)
                    .putString(SETTINGS_PENDING_KEYS, encodeLongMap(pendingMap))
                    .commit()
                val mergedObj = JSONObject(merged)
                uiToApply = mergedObj

                val hostMissingLocalKeys = cur.keys().asSequence().any { k ->
                    SettingKeys.def(k) != null && cur.opt(k) != JSONObject.NULL && !inc.has(k)
                }
                if (protected.isNotEmpty() || pendingMap.isNotEmpty() || hostMissingLocalKeys) {
                    repushPayload = merged
                }
            }
        }

        if (rejected) {
            repushPayload?.let { maybeRepushToHost(context, it, now) }
            return -1
        }
        val n = uiToApply?.let { applyToUi(context, it) } ?: 0
        repushPayload?.let { maybeRepushToHost(context, it, now) }
        return n
    }

    private fun maybeRepushToHost(context: Context, settingsJson: String, now: Long): Boolean {
        val shouldPush = synchronized(storeLock) {
            if (lastRepushAt > 0L && now - lastRepushAt in 0L until REPUSH_MIN_INTERVAL_MS) {
                false
            } else {
                lastRepushAt = now
                true
            }
        }
        if (!shouldPush) {
            PLog.d(TAG, "🗂 回送主存节流中（< ${REPUSH_MIN_INTERVAL_MS}ms），跳过本次广播")
            return false
        }
        sendToHost(context, settingsJson, null)
        return true
    }

    /** 界面进程启动时：主存 → 界面 prefs（只补差异）。不反向：界面 prefs 可能是旧的（R8 之前 QQ 侧改动从不回写界面）。 */
    fun applyStoreToUi(context: Context): Int = applyToUi(context, settingsJson(context))

    private fun applyToUi(context: Context, src: JSONObject): Int {
        val ui = context.getSharedPreferences(io.github.juwanhwang.autoqqpet.ModulePrefs.NAME, Context.MODE_PRIVATE)
        val all = ui.all
        val offlineStopped = all[io.github.juwanhwang.autoqqpet.ModulePrefs.KEY_OFFLINE_STOPPED] == true
        val autoCurrentlyOff = all[io.github.juwanhwang.autoqqpet.ModulePrefs.KEY_AUTO_ON] != true
        val ed = ui.edit()
        var n = 0
        src.keys().forEach { k ->
            val def = SettingKeys.def(k) ?: return@forEach
            val v = SettingKeys.coerce(def, src.opt(k)) ?: return@forEach
            // 已掉线停机且 UI 已记录停机时，不让陈旧主存把 auto_on 写回 true 造成 offlineStopped=true && autoOn=true 错位
            if (offlineStopped && autoCurrentlyOff && k == SettingKeys.AUTO_ON.key && v == true) return@forEach
            if (sameValue(v, all[k])) return@forEach
            if (SettingKeys.put(ed, def, v)) n++
        }
        if (n > 0) {
            runApplyingFromHost { ed.commit() }
            PLog.i(TAG, "🗂 QQ 侧设置有 $n 项与界面不同，已同步到界面")
        }
        return n
    }
    /** 主存里那份设置（界面用它显示"手机上实际生效的设置"，不必等 QQ 应答）。 */
    fun settingsJson(context: Context): JSONObject = runCatching {
        JSONObject(prefs(context).getString(EXTRACT_SETTINGS, "{}") ?: "{}")
    }.getOrDefault(JSONObject())

    /**
     * 界面改名单时直接合并进主存的那份副本。
     *
     * 为什么需要：名单的真身在 QQ 进程里，界面读的是主存副本；改完等 QQ 广播回来再刷，
     * 用户看到的就是“保存了但状态没变，退出重进才对”（真机反馈）。
     * 界面自己先把副本写对（同进程，不用 binder），QQ 随后上传的是同一份值，不会分叉。
     */
    /** 界面最后一次本地改名单的时刻：比它旧的 QQ 回信不许盖名单键（见 [receiveFriends]）。 */
    const val FRIENDS_LOCAL_AT = "friends_local_at"

    /** 用户在界面里亲手定的名单键：新鲜度只认本地编辑，不许被旧回信盖掉。 */
    private val FRIENDS_USER_KEYS = listOf(
        "friend_list", "friend_list_mode",
        "pk_list", "pk_list_mode",
        "care_list", "care_list_mode",
        "coinbag_list", "coinbag_list_mode",
        "hire_list", "hire_list_mode",
        "spark_bl", "spark_list_mode",
        "blacklist", "whitelist",
    )

    fun mergeFriendsLocal(context: Context, delta: Map<String, Any?>) {
        val usable = delta.filterValues { it != null }
        if (usable.isEmpty()) return
        val sp = prefs(context)
        val obj = runCatching { JSONObject(sp.getString(EXTRACT_FRIENDS, "{}") ?: "{}") }.getOrDefault(JSONObject())
        usable.forEach { (k, v) -> obj.put(k, v) }
        sp.edit().putString(EXTRACT_FRIENDS, obj.toString())
            .putLong(FRIENDS_LOCAL_AT, System.currentTimeMillis()).apply()
    }

    /**
     * 收下 QQ 送来的好友副本。真机 2026-10-16：打开名单面板时界面顺手要了一次名册刷新，
     * 那份回信在服务器读完后才生成（内容是改之前的名单），落盘时把刚保存的新名单整表盖回旧值，
     * 副标题就一直停在旧人数。带 `__at` 的回信若比界面最后一次本地编辑旧，名单键以本地为准、其余照收；
     * 没有 `__at` 的旧版回信维持整表收下（同版升级后不会出现）。
     */
    fun receiveFriends(context: Context, json: String) {
        val sp = prefs(context)
        val merged = mergeFriendsJson(sp.getString(EXTRACT_FRIENDS, null), json, sp.getLong(FRIENDS_LOCAL_AT, 0L))
        sp.edit().putString(EXTRACT_FRIENDS, merged).apply()
    }

    /** [receiveFriends] 的纯逻辑：返回应落盘的 JSON。 */
    internal fun mergeFriendsJson(localJson: String?, incomingJson: String, localAt: Long): String {
        val incoming = runCatching { JSONObject(incomingJson) }.getOrNull() ?: return localJson ?: incomingJson
        val incomingAt = incoming.optLong("__at", 0L)
        if (localAt <= 0L || incomingAt <= 0L || incomingAt >= localAt) return incomingJson
        val local = runCatching { JSONObject(localJson ?: "{}") }.getOrDefault(JSONObject())
        for (k in FRIENDS_USER_KEYS) if (local.has(k)) incoming.put(k, local.get(k))
        return incoming.toString()
    }

    /** 把主存内容回送给 QQ 进程（恢复用）。显式指名目标包，不需要对方“看得见”我们。 */
    fun sendToHost(
        context: Context, settingsJson: String?, dailyJson: String?, friendsJson: String? = null,
        catalog: String? = null, catalogOwner: String? = null,
    ) {
        val i = Intent(ACTION).setPackage(QQ_PKG).apply {
            putExtra(EXTRA_FROM, MODULE_PKG)
            catalog?.takeIf { it.isNotBlank() }?.let {
                putExtra(EXTRACT_CATALOG, it)
                putExtra(JobCatalog.KEY_CATALOG_OWNER, catalogOwner)
            }
            settingsJson?.let { putExtra(EXTRACT_SETTINGS, it) }
            dailyJson?.let { putExtra(EXTRACT_DAILY, it) }
            friendsJson?.let { putExtra(EXTRACT_FRIENDS, it) }
        }
        runCatching { context.sendBroadcast(i) }.onFailure { PLog.d(TAG, "回送主存失败：${it.message?.take(70)}") }
    }

    /** QQ 进程侧发送用的构造器（同一个 action，不指名包就没人收）。 */
    fun hostIntent(
        settingsJson: String? = null, dailyJson: String? = null, friendsJson: String? = null, ask: String? = null,
        diag: String? = null, askUin: String? = null, redPacketEvent: String? = null,
    ): Intent = Intent(ACTION).setPackage(MODULE_PKG).apply {
        putExtra(EXTRA_FROM, QQ_PKG)
        ask?.let { putExtra(EXTRA_ASK, it) }
        askUin?.trim()?.takeIf { it.isNotEmpty() && it != "0" }?.let { putExtra(EXTRA_ASK_UIN, it) }
        settingsJson?.let { putExtra(EXTRACT_SETTINGS, it) }
        dailyJson?.let { putExtra(EXTRACT_DAILY, it) }
        friendsJson?.let { putExtra(EXTRACT_FRIENDS, it) }
        diag?.let {
            putExtra(EXTRACT_DIAG, it)
            putExtra(EXTRACT_DIAG_AT, System.currentTimeMillis())
        }
        redPacketEvent?.let { putExtra(EXTRACT_RED_PACKET_EVENT, it) }
    }

    private const val QQ_PKG = "com.tencent.mobileqq"
    const val EXTRA_FROM = "from"
    const val EXTRA_ASK_UIN = "ask_uin"
}

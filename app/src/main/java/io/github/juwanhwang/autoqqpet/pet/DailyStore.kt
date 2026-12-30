package io.github.juwanhwang.autoqqpet.pet

import android.content.Context
import android.content.SharedPreferences
import io.github.juwanhwang.autoqqpet.log.PLog
import org.json.JSONObject

/**
 * 每日持久化（幂等基础）：按天记录各动作次数、已结算的 storyId、上次执行时间。
 * 跨天自动清零计数；storyId 结算去重避免重复领奖。存于 QQ 进程内 SharedPreferences。
 */
class DailyStore(
    context: Context,
    private val accountUin: () -> String = { "" },
    private val unlockOwner: () -> String = { "local" },
) : JobUnlockStore {

    /**
     * 计数（"counts" 整串）的读-改-写锁：主循环、PK 旁路、杂事等通道会并发运行，
     * increment 是对整串 CSV 先读后写，不上锁时同一窗口的两次增数后写覆盖先写、计数静默丢失
     * （真机 2026-10-18：日志 10 条 PK 胜利，昨日报告只剩 8 次）。所有走 parseCounts 的
     * 读改写入口（increment / setCount / noteDone / noteHire）统一锁在这把锁上。
     */
    private val countsLock = Any()
    private val prefsLock = Any()

    private val appCtx = context.applicationContext
    @Volatile private var activeAccountUin: String = normalizeUin(runCatching { accountUin() }.getOrDefault(""))
    @Volatile private var activePrefs: SharedPreferences = openPrefsFor(activeAccountUin)
    private val registeredPrefs = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SharedPreferences, Boolean>())
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
        if (sp === activePrefs) {
            runCatching { SideStore.backupDaily(sp, accountUin = activeAccountUin) }
        }
    }

    private val prefs: SharedPreferences
        get() {
            val liveUin = normalizeUin(runCatching { accountUin() }.getOrDefault(""))
            if (liveUin.isNotEmpty() && liveUin != activeAccountUin) {
                switchAccount(liveUin)
            }
            return activePrefs
        }

    init {
        registerListener(activePrefs)
    }

    /** 当前生效的日账本所属 QQ 号（空串表示未绑定特定账号，沿用默认账本）。 */
    fun currentAccountUin(): String = activeAccountUin

    /**
     * 切换当日账本到新 QQ 账号（`autoqqpet_daily_<uin>`）：
     *  - 同号不重复切换；
     *  - 首次切换到任意有效账号且旧全局账本尚未迁移时，自动把旧 `autoqqpet_daily` 迁入该账号，避免老用户升级丢失当日进度；
     *  - 切到第二个及以上账号时天然获得独立干净账本，8 小时疲劳、台账、排班进度、计数互不串号。
     */
    fun switchAccount(newUin: String): Boolean {
        val clean = normalizeUin(newUin)
        if (clean.isEmpty()) return false
        val oldPrefs: SharedPreferences
        val oldUin: String
        synchronized(prefsLock) {
            if (clean == activeAccountUin) return false
            oldPrefs = activePrefs
            oldUin = activeAccountUin
            // 先把旧号最新进度强制上交（直接传 oldPrefs，避免触发 prefs getter 自动切号）
            if (oldPrefs.all.isNotEmpty()) {
                runCatching { SideStore.backupDaily(oldPrefs, force = true, accountUin = oldUin) }
            }
            val target = openPrefsFor(clean)
            activeAccountUin = clean
            activePrefs = target
            registerListener(target)
            PLog.i("DailyStore", "🗂 日账本已切换至账号 $clean（autoqqpet_daily_$clean）")
            return true
        }
    }

    private fun registerListener(sp: SharedPreferences) {
        synchronized(prefsLock) {
            if (registeredPrefs.add(sp)) {
                runCatching { sp.registerOnSharedPreferenceChangeListener(prefListener) }
            }
        }
    }

    private fun openPrefsFor(uin: String): SharedPreferences {
        if (uin.isEmpty()) {
            return appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        }
        val scoped = appCtx.getSharedPreferences("${LEGACY_PREFS_NAME}_$uin", Context.MODE_PRIVATE)
        migrateLegacyIfNeeded(scoped, uin)
        return scoped
    }

    private fun migrateLegacyIfNeeded(scoped: SharedPreferences, uin: String) {
        if (scoped.contains("day") || scoped.all.isNotEmpty()) return
        val legacy = appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        if (legacy.getBoolean(KEY_LEGACY_MIGRATED, false)) return
        val all = legacy.all
        if (all.isEmpty()) return
        val ed = scoped.edit()
        all.forEach { (k, v) ->
            if (k == KEY_LEGACY_MIGRATED || k == KEY_LEGACY_MIGRATED_UIN) return@forEach
            when (v) {
                is String -> ed.putString(k, v)
                is Int -> ed.putInt(k, v)
                is Long -> ed.putLong(k, v)
                is Boolean -> ed.putBoolean(k, v)
                is Float -> ed.putFloat(k, v)
            }
        }
        ed.apply()
        legacy.edit()
            .putBoolean(KEY_LEGACY_MIGRATED, true)
            .putString(KEY_LEGACY_MIGRATED_UIN, uin)
            .apply()
        PLog.i("DailyStore", "🗂 已将旧全局日账本平滑迁移至账号 $uin")
    }

    /** 上交当日进度到主存（模块自有目录）；关键节点用这个强制一发，不等防抖。上交前先把界面要读的每步进度现算回填（见 [refreshSchSteps]）。 */
    fun syncUpNow() {
        val sp = prefs
        runCatching { refreshSchSteps() }
        runCatching { SideStore.backupDaily(sp, force = true, accountUin = activeAccountUin) }
    }

    /**
     * 启动时从主存恢复当日进度。真机 2026-10-11：QQ 被重装后 QQ 目录里的累计与台账全没了，
     * 靠这一步找回（主存那份若是旧的一天，[rollDayIfNeeded] 会照旧清零，不会把昨天的量带进今天）。
     */
    fun adoptFromStore(): Int {
        val json = SideStore.takePendingDaily() ?: return 0
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return 0
        return adoptDaily(obj)
    }

    internal fun adoptDaily(obj: JSONObject): Int = synchronized(jobUnlockLock) {
        val incomingUin = normalizeUin(obj.optString(KEY_BACKUP_UIN, ""))
        val currentUin = activeAccountUin
        if (incomingUin.isNotEmpty() && currentUin.isNotEmpty() && incomingUin != currentUin) {
            PLog.i("DailyStore", "🛡 跳过异号日账本恢复（备份属于 $incomingUin，当前账号 $currentUin）")
            return 0
        }
        val incomingDay = obj.optInt("day", -1)
        val localDay = prefs.getInt("day", -1)
        if (localDay >= 0 && incomingDay == today() && localDay < incomingDay) rollDayIfNeeded()
        // 防清空保护：主存回送的是今天的空账本、本地已有今天的记录 → 不许整表盖回。
        // 空账本的典型成因是主存那份曾被一份空上交占住（见 Store.saveBackup 的同口径拦截），
        // 或模块 App 刚重装完主存还没攒下东西。拦下后把本地这份强制上交，主存随即自愈。
        if (incomingDay < localDay || io.github.juwanhwang.autoqqpet.store.Store.dailyEmptyOverwriteBlocked(
                incomingDay, obj.optString("counts", ""), obj.optString("ledger", ""),
                prefs.getInt("day", -1), prefs.getString("counts", ""), prefs.getString("ledger", ""),
            )
        ) {
            // 空台账也可能携带新登记的解锁。旧日备份只补跨天保留的待确认及最近结果，并保留历史战报并集。
            val ed = prefs.edit()
            mergeUnlockBackup(obj, ed, includeToday = incomingDay == localDay)
            if (obj.has("report_history")) {
                ed.putString("report_history", DailyReport.mergeHistories(obj.optString("report_history", ""), prefs.getString("report_history", "") ?: ""))
            }
            ed.commit()
            PLog.i("DailyStore", "🛡 跳过过期或空白日账本，合并职业解锁记录后重新上交主存")
            syncUpNow()
            return 0
        }
        // 同一天的恢复不能整表覆盖：本地可能刚记上主存备份里还没有的数（真机 2026-10-16：
        // 04:10 刚领的福袋计数被 04:11 的恢复盖掉，coinbag 4 次领成变 3 次）。同日时对
        // 单调类数据做合并：计数/奖励/决策统计逐项取大、疲劳与冒险分钟取大、id 集取并集、
        // 台账按 storyId 并集、金币曲线按时刻并集；其余键（pend.* 等状态）仍以备份为准。
        val sameDay = obj.optInt("day", -1) == prefs.getInt("day", -2)
        // 若本地已用解锁支出解释过一次余额下跌，旧余额也不能恢复，否则下次观测会误判为手动消费。
        val keepBalance = sameDay && prefs.all.any { (k, v) ->
            k.startsWith("job_unlock_observed:") && v is Number && v.toLong() > obj.optLong(k)
        }
        val ed = prefs.edit()
        var n = 0
        obj.keys().forEach { k ->
            if (k.startsWith(UNLOCK_PREFIX) || k == KEY_BACKUP_UIN) return@forEach
            if (keepBalance && k.startsWith("gold.")) return@forEach
            val v = obj.get(k)
            when {
                // 同 SideStore：pend.end 是按 Long 读的，JSON 会把它降级成 Int，必须强制写回
                k in io.github.juwanhwang.autoqqpet.store.Store.LONG_KEYS && v is Number -> ed.putLong(k, v.toLong())
                v is Int -> ed.putInt(k, v)
                v is Long -> ed.putLong(k, v)
                v is Boolean -> ed.putBoolean(k, v)
                v is String -> ed.putString(k, v)
            }
            n++
        }
        mergeUnlockBackup(obj, ed, includeToday = true)
        if (sameDay) {
            for (k in listOf("counts", "rewards", "dec_stats")) {
                if (obj.has(k)) ed.putString(k, mergePairsMax(prefs.getString(k, "") ?: "", obj.optString(k, "")))
            }
            if (obj.has("fatigue")) {
                val localF = prefs.getInt("fatigue", 0)
                val backupF = obj.optInt("fatigue", 0)
                // 允许负值人工校准偏移保留：本地已有非零校准优先保留本地，否则取备份
                val mergedF = when {
                    localF < 0 || backupF < 0 -> if (localF != 0) localF else backupF
                    else -> maxOf(localF, backupF)
                }
                ed.putInt("fatigue", mergedF)
            }
            if (obj.has("adv_minutes")) {
                ed.putInt("adv_minutes", maxOf(prefs.getInt("adv_minutes", 0), obj.optInt("adv_minutes", 0)))
            }
            for (k in listOf("ledger_ids", "done_ids", "settled", "counted_ids", "started_ids", "confirmed_hired_ids")) {
                if (obj.has(k)) ed.putString(k, unionCsv(prefs.getString(k, "") ?: "", obj.optString(k, "")))
            }
            if (obj.has("ledger")) ed.putString("ledger", mergeLedger(prefs.getString("ledger", "") ?: "", obj.optString("ledger", "")))
            if (obj.has("gold_curve")) ed.putString("gold_curve", mergeCurve(prefs.getString("gold_curve", "") ?: "", obj.optString("gold_curve", "")))
            if (!keepBalance) {
                val localHasRaw = prefs.contains("gold.raw_start")
                val backupHasRaw = obj.has("gold.raw_start")
                val localRaw = if (localHasRaw) prefs.getInt("gold.raw_start", -1) else prefs.getInt("gold.start", -1)
                val backupRaw = if (backupHasRaw) obj.optInt("gold.raw_start", -1) else obj.optInt("gold.start", -1)
                val localAt = prefs.getLong("gold.start.at", 0L).takeIf { it > 0L } ?: Long.MAX_VALUE
                val backupAt = obj.optLong("gold.start.at", 0L).takeIf { it > 0L } ?: Long.MAX_VALUE
                val mergedRaw = when {
                    localRaw >= 0 && backupRaw >= 0 -> when {
                        localHasRaw && !backupHasRaw -> localRaw
                        !localHasRaw && backupHasRaw -> backupRaw
                        backupAt < localAt -> backupRaw
                        else -> localRaw
                    }
                    localRaw >= 0 -> localRaw
                    backupRaw >= 0 -> backupRaw
                    else -> -1
                }
                val mergedAt = minOf(localAt, backupAt).takeIf { it < Long.MAX_VALUE }
                val localExtOut = prefs.getInt("gold.ext_out", 0).coerceAtLeast(0)
                val backupExtOut = obj.optInt("gold.ext_out", 0).coerceAtLeast(0)
                val mergedExtOut = maxOf(localExtOut, backupExtOut)
                if (mergedRaw >= 0) {
                    ed.putInt("gold.raw_start", mergedRaw)
                    ed.putInt("gold.start", GoldBaseline.solverBaseline(mergedRaw, mergedExtOut))
                }
                if (mergedAt != null) {
                    ed.putLong("gold.start.at", mergedAt)
                }
                if (mergedExtOut > 0 || prefs.contains("gold.ext_out") || obj.has("gold.ext_out")) {
                    ed.putInt("gold.ext_out", mergedExtOut)
                }
                // 若本地已观测到更多场外支出，保留本地最新余额与自家支出，防止被较旧备份的 gold.last 覆写后二次扣减
                if (localExtOut > backupExtOut && prefs.contains("gold.last")) {
                    ed.putInt("gold.last", prefs.getInt("gold.last", 0))
                    ed.putInt("gold.self", prefs.getInt("gold.self", 0))
                }
            }
        }
        if (obj.has("report_history")) {
            ed.putString("report_history", DailyReport.mergeHistories(prefs.getString("report_history", "") ?: "", obj.optString("report_history", "")))
        }
        ed.commit()
        PLog.i("DailyStore", "🗂 已从主存恢复当日进度 $n 项：${snapshot()}")
        n
    }

    companion object {
        const val LEGACY_PREFS_NAME = "autoqqpet_daily"
        const val KEY_BACKUP_UIN = "__uin"
        const val COUNT_WORK_REFRESH_FREE = "work_refresh_free"
        const val COUNT_WORK_REFRESH_TICKET = "work_refresh_ticket"
        const val COUNT_HOURGLASS_USED = "hourglass_used"
        const val COUNT_HOURGLASS_SAVED_SEC = "hourglass_saved_sec"
        const val COUNT_CARD_DROP = "card_drop"
        /** 今日好友福袋已触发服务端每日开袋上限（如 code=135098），置 1 后当日停止扫好友福袋、跨天自动清零。 */
        const val COUNT_COINBAG_FRIEND_CAPPED = "coinbag_friend_capped"
        /** 今日自家福袋也触发服务端每日开袋上限，置 1 后当日停止一切拆袋请求、跨天自动清零。 */
        const val COUNT_COINBAG_OWN_CAPPED = "coinbag_own_capped"
        private const val KEY_LEGACY_MIGRATED = "__migrated_to_scoped"
        private const val KEY_LEGACY_MIGRATED_UIN = "__migrated_uin"
        private const val UNLOCK_PREFIX = JobUnlockBackup.PREFIX
        private val jobUnlockLock = Any()

        internal fun normalizeUin(raw: String?): String =
            raw?.trim()?.takeIf { it.isNotEmpty() && it != "0" && it.all(Char::isDigit) }.orEmpty()
        /** 任务台账比日志长寿：每条任务一行，专治“汇总数对不上但现场日志已被冲掉”这类问题。
         * 上限要盖住一整天的行数：「今天」计数是从台账现算的，行被挤掉计数就跟着丢——
         * 最密口径（45 秒冒险 + 10 秒间隔）一天约 1600 趟，旧上限 300 在真机 2026-10-16
         * 把早上的学工行挤没了（当天 376 趟结算，「今天」学习/打工显示 0 次）。 */
        private const val LEDGER_CAP = 3000
        /** 单日日志的体积上限：超了就只保留后半（真机上一天最多几千行，正常碰不到）。 */
        private const val LOG_MAX_BYTES = 8 * 1024 * 1024
        /** 读日志的默认行数上限：诊断包够用又不把内存拉满。 */
        private const val LOG_TAIL_MAX = 3000
        /** 金币曲线最多保留的点数（10 分钟一个点，一天 144 个）。 */
        private const val CURVE_CAP = 160

        /** "k:v;k:v" 两份逐项取大合并（计数/奖励/决策统计/金币曲线共用形状）。 */
        internal fun mergePairsMax(local: String, backup: String): String {
            fun parse(s: String): LinkedHashMap<String, Long> {
                val m = LinkedHashMap<String, Long>()
                s.split(";").forEach { part ->
                    val kv = part.split(":")
                    if (kv.size == 2) kv[1].toLongOrNull()?.let { m[kv[0]] = it }
                }
                return m
            }
            val m = parse(local)
            parse(backup).forEach { (k, v) -> m[k] = maxOf(m[k] ?: Long.MIN_VALUE, v) }
            return m.entries.joinToString(";") { "${it.key}:${it.value}" }
        }

        /**
         * 当天日志里「🧾 结算记录」行的 rewards 汇总（按归一后的名字）：这些行写的是解析后未过滤的
         * 完整 rewards，旧包被脏名整条丢掉的结算还能从这里找回。洗不干净的名字（疲劳文案等伪条目）
         * 跳过；行被长度截断留下的残对解析不出数值，也跳过。同一 storyId 只计第一条，
         * 防同一故事的重复结算记录行被重复汇总。
         */
        internal fun ledgerRewardSums(lines: List<String>): Map<String, Int> {
            val sums = LinkedHashMap<String, Int>()
            val seenIds = HashSet<String>()
            for (line in lines) {
                if (!line.contains("结算记录")) continue
                // 同一 storyId 只计第一条：同一故事被重复写出的结算记录行（旧版被拒重试等）不重复汇总
                val id = line.substringAfter("id=", "").substringBefore(' ').trim()
                if (id.isNotEmpty() && !seenIds.add(id)) continue
                val seg = line.substringAfter("rewards=", "").trim()
                if (seg.isEmpty()) continue
                for (pair in seg.split(",")) {
                    val name = pair.substringBeforeLast(':', "").trim()
                    val amount = pair.substringAfterLast(':', "").trim().toIntOrNull() ?: continue
                    if (name.isEmpty()) continue
                    val clean = io.github.juwanhwang.autoqqpet.pet.parse.Parsers.cleanRewardName(name) ?: continue
                    sums[clean] = (sums[clean] ?: 0) + amount
                }
            }
            return sums
        }

        /** 逗号 id 集取并集（本地顺序在前，备份独有的追加在后）。 */
        internal fun unionCsv(local: String, backup: String, cap: Int = 600): String =
            (local.split(',') + backup.split(',')).filter { it.isNotEmpty() }.distinct().takeLast(cap).joinToString(",")

        /**
         * 台账按 storyId（第 4 段）并集：本地顺序在前，备份独有的行按备份顺序追加。
         * 同 storyId 在两侧都存在（非「重复进账」行）时合并两者标记，绝不让未结算的旧行吞掉另一侧的
         * `结`/`赏=`/`步=`/`被拒`/`提前召回` 及实际结算时长（2026-12-28 实机复盘修复）。
         */
        internal fun mergeLedger(local: String, backup: String): String {
            fun idOf(line: String): String = line.split('|').getOrNull(3)?.trim().orEmpty()
            fun isDup(line: String): Boolean = line.split('|').drop(4).any { it.contains("重复") }
            val kept = local.split('\n').filter { it.isNotBlank() }.toMutableList()
            val indexById = HashMap<String, Int>()
            kept.forEachIndexed { idx, line ->
                val id = idOf(line)
                if (id.isNotEmpty() && !isDup(line) && !indexById.containsKey(id)) {
                    indexById[id] = idx
                }
            }
            backup.split('\n').filter { it.isNotBlank() }.forEach { line ->
                val id = idOf(line)
                if (id.isEmpty()) {
                    kept += line
                    return@forEach
                }
                val existingIdx = indexById[id]
                if (existingIdx == null) {
                    if (!isDup(line)) indexById[id] = kept.size
                    kept += line
                } else if (!isDup(line)) {
                    kept[existingIdx] = mergeLedgerEntry(kept[existingIdx], line)
                }
            }
            return kept.takeLast(LEDGER_CAP).joinToString("\n")
        }

        /** 合并同一 storyId 的两条非重复台账行：保留更完整的终态时长、步归属与实收奖励标记。 */
        private fun mergeLedgerEntry(primary: String, secondary: String): String {
            if (primary == secondary) return primary
            val pf = primary.split('|')
            val sf = secondary.split('|')
            if (pf.size < 4 || sf.size < 4) return primary
            val pMarks = pf.drop(4)
            val sMarks = sf.drop(4)
            val pFinal = pMarks.any { it == "结" || it == "被拒" || it == "提前召回" }
            val sFinal = sMarks.any { it == "结" || it == "被拒" || it == "提前召回" }
            val out = pf.take(4).toMutableList()
            // 仅一侧带终态（结/被拒/提前召回）时，采用终态侧的实际时长（如提前召回改写后的秒数）
            if (!pFinal && sFinal && sf[2].isNotBlank()) out[2] = sf[2]
            val mergedMarks = LinkedHashSet<String>()
            mergedMarks.addAll(pMarks)
            val hasStep = pMarks.any { it.startsWith("步=") }
            val hasReward = pMarks.any { it.startsWith("赏=") }
            for (m in sMarks) {
                when {
                    m.startsWith("步=") -> if (!hasStep) mergedMarks.add(m)
                    m.startsWith("赏=") -> if (!hasReward) mergedMarks.add(m)
                    else -> mergedMarks.add(m)
                }
            }
            out.addAll(mergedMarks)
            return out.joinToString("|")
        }

        /** 按台账行 + 人工偏移计算规划口径的当日自家学工疲劳分钟（自动排除被雇佣行，供 DailyStore 与 UI 降级解析共用）。 */
        internal fun fatigueMinutesFromLines(
            lines: List<String>,
            offset: Int,
            day: java.time.LocalDate = java.time.LocalDate.ofEpochDay(Day.today().toLong()),
            confirmedHiredIds: Set<String> = emptySet(),
        ): Int {
            var sum = 0
            for (e in TodayTally.dedupe(lines.mapNotNull { TodayTally.parse(it, day) })) {
                val hired = e.hiredOut || (e.storyId.isNotEmpty() && e.storyId in confirmedHiredIds)
                if ((e.tag == "study" || e.tag == "work") && !hired) {
                    sum += if (e.earlyRecalled) (e.seconds / 60).toInt() else ((e.seconds + 59) / 60).toInt()
                }
            }
            return (sum + offset).coerceAtLeast(0)
        }

        /** 按台账行计算今日被雇佣独立疲劳/时长分钟（与自家 8h/12h 学工疲劳完全分开，上限 4h = 240 分钟）。 */
        internal fun hiredOutMinutesFromLines(
            lines: List<String>,
            day: java.time.LocalDate = java.time.LocalDate.ofEpochDay(Day.today().toLong()),
            confirmedHiredIds: Set<String> = emptySet(),
        ): Int {
            var sum = 0
            for (e in TodayTally.dedupe(lines.mapNotNull { TodayTally.parse(it, day) })) {
                val hired = e.hiredOut || (e.storyId.isNotEmpty() && e.storyId in confirmedHiredIds)
                if (e.tag == "work" && hired && !e.rejected) {
                    sum += if (e.earlyRecalled) (e.seconds / 60).toInt() else ((e.seconds + 59) / 60).toInt()
                }
            }
            return sum.coerceAtLeast(0)
        }

        /**
         * 从去重后的台账条目计算单步在指定轮次的进度 `(次数, 分钟)`（供 [DailyStore.stepProgress] 与排班页 UI 共用）：
         *  - 只认 `stepId == stepId && stepRound == round` 且排除 `rejected` / `earlyRecalled`；
         *  - [expectedTag] 非空时校验 `e.tag == expectedTag`（纵深防御：杜绝规则改派或改步种类导致跨类串账）；
         *  - 分钟先累加精确秒再整除 60（`(totalSec / 60L).toInt()`），与 [TodayTally] 严格同口径；
         *  - 冒险分钟只认已确认完成（`e.finished`）的条目；学工分钟认已完成或已到期的条目（`e.finished || e.endMs <= nowMs`），
         *    防止进行中任务提前领先统计页「今天」；
         *  - [countInProgress] 为 `false` 时，次数也只认已完成或已到期的条目（用于排班页 UI 与「今天」卡片完全对齐）。
         */
        internal fun stepProgressFromEntries(
            entries: List<TodayTally.Entry>,
            stepId: String,
            round: Int,
            expectedTag: String? = null,
            nowMs: Long = System.currentTimeMillis(),
            countInProgress: Boolean = true,
        ): Pair<Int, Int> {
            var count = 0
            var totalSec = 0L
            for (e in entries) {
                if (e.stepId != stepId || e.stepRound != round || e.rejected || e.earlyRecalled) continue
                if (expectedTag != null && e.tag != expectedTag) continue
                val done = e.finished || e.endMs <= nowMs
                if (countInProgress || done) count++
                val doneForMin = if (e.tag == "adventure") e.finished else done
                if (doneForMin) totalSec += e.seconds
            }
            return count to (totalSec / 60L).toInt()
        }

        /** 金币曲线按时间戳并集（同戳本地优先），按时间升序。 */
        internal fun mergeCurve(local: String, backup: String): String =
            mergePairsMax(local, backup).split(";").filter { it.isNotBlank() }
                .sortedBy { it.substringBefore(':').toLongOrNull() ?: 0L }
                .takeLast(CURVE_CAP).joinToString(";")
    }

    /** 本地日期（与 FriendPolicy 共用 [Day] 口径，避免各自实现漂移）。 */
    private fun today(): Int = Day.today()

    /** 若跨天则重置计数；首次升版先丢弃旧版脏累数据。 */
    private fun rollDayIfNeeded() {
        if (prefs.getInt("schema", 1) < 2) {
            // 旧版 fatigue 从不清零（曾累到 7390min），且含冒险时长；一次性丢弃，否则今天会被误判“学工已满 8h”。
            prefs.edit().remove("fatigue").remove("adv_minutes").putInt("schema", 2).apply()
        }
        if (!prefs.getBoolean("journal_v2", false)) {
            // 统一账本（2.1.13）一次性衔接：旧版步进度只存在 sch_steps 里、不在台账行上，
            // 原样存进 legacy 覆盖层，今天余下时间 stepProgress = 覆盖层 + 台账现算，跨天自动失效；
            // fatigue/adv_minutes 旧存量作废（改由台账现算，旧行种类与时长都在、数得回来），
            // 这两个键从此只作“人工修正偏移量”用（见 fatigueMinutes）。
            val e = prefs.edit().putBoolean("journal_v2", true)
            (prefs.getString("sch_steps", "") ?: "").takeIf { it.isNotEmpty() }
                ?.let { e.putString("sch_steps_legacy", it) }
            e.remove("fatigue").remove("adv_minutes").apply()
        }
        val stored = prefs.getInt("day", -1)
        val t = today()
        if (stored != t) synchronized(jobUnlockLock) {
            // 同时跨天的另一线程可能已清账，不能在本轮登记解锁之后二次清空尝试数。
            if (prefs.getInt("day", -1) == t) return
            // 先把昨天收成一份报告（清零之前；报告本身跨天保留，供界面与 report 广播读）
            if (stored > 0) runCatching { archiveReport(stored) }
            // 冒险学习值按天重开（必须赶在 counts 清零前结算）：先把昨天「池子还活着时」的
            // 每趟实收存成种子（adv_ev_live），再清掉 a* 学习项。学习均值若跨天累计、又混进
            // 到顶后的 0 金币趟，只会收敛到活/死两段的混合值（2026-10-17 实测约为真实期望的一半），
            // 还与求解器的金币池封顶重复扣账；按天重开后均值只反映当天活池样本，种子负责开局。
            if (stored > 0) {
                val counts = parseCounts()
                val advGold = counts["adv_gold"] ?: 0
                // 冒险趟数改从台账现算：counts 里的 adventure 自统一账本起不再单独记（见 counts()）
                val advTrips = journalStarted("adventure")
                val liveTrips = if (prefs.getBoolean("adv_gold_capped", false))
                    (advTrips - (counts["adv_nogold_streak"] ?: 0)).coerceAtLeast(0) else advTrips
                if (advGold > 0 && liveTrips >= 10)
                    prefs.edit().putString("adv_ev_live", (advGold.toDouble() / liveTrips).toString()).apply()
                val lm = learnedMap()
                if (lm.keys.any { it.startsWith("a") })
                    prefs.edit().putString("reward_avg", learnedText(lm.filterKeys { !it.startsWith("a") })).apply()
            }
            // 必须连 fatigue/adv_minutes 一起清：之前只清 counts/settled，导致“今日学工时长”永久累积，
            // 累到 12h 后疲劳系数永远 0.1，且“满 8 小时只冒险”会从此把学工永久堵死。
            prefs.edit()
                .putInt("day", t)
                .remove("counts")
                .remove("settled")
                .remove("fatigue")
                .remove("adv_minutes")
                .remove("counted_ids")     // 任务进账去重集也按天重新开始
                .remove("done_ids")        // “已完成”去重集同上
                .remove("pay_peak")         // 当日收益峰值（疲惫判定依据）每天重新取基准
                .remove("pay_first")        // 当日各档首读（降幅展示）
                .remove("pay_peak_bak")     // 清除前的存档也只属于当天，隔日恢复会把昨天的峰值带进今天
                .remove("ledger")           // 台账与 id 集同样按天开新页
                .remove("ledger_ids")
                .remove("sch_steps")        // 排班的每步进度与游标也按天重新开始
                .remove("sch_peak")         // 步进度倒退哨兵的高水位同上
                .remove("sch_steps_legacy") // 统一账本衔接覆盖层同上（只在升版当天存在）
                .remove("rbuf")             // 台账实收缓冲（条目未落行先到的实收）按天清
                .remove("sch_state")
                .remove("dec_stats")        // 当日决策计数按天清（诊断靠它看“一整天为什么冒险”）
                .remove("events")           // 旧的 prefs 环形录彻底退役，不再写也不再占空间
                .remove("last_task_end")    // 任务间隔起算点按天重开（昨晚的结束时间不拦今天第一件）
                .remove("last_task_end_kind")
                .remove("hire_notice_binds")    // 雇佣通知的绑定按天重开（通知本身就是当天的）
                .remove("bonus_caps")       // 雇佣加成上限表按天重开（本金随宠物状态浮动，昨天的上限不带进今天）
                .remove("gold.start")       // 今日起始金币 / 求解器底线 / 真实起步 / 场外支出 / 金币曲线：报告已归档，按天重开
                .remove("gold.raw_start")
                .remove("gold.ext_out")
                .remove("gold.start.at")
                .remove("gold.last")        // 基线校正用的上次观测余额与自家支出累计，同样按天重开
                .remove("gold.self")
                .remove("gold_curve")
                .remove("rewards")
                .remove("settle_drop")
                .remove("adv_gold_capped")  // 冒险金币到顶标记按天重开（累计/连段在 counts 里，随 counts 一起清）
                .remove("feed-fail-ban-until")  // 照顾 Ban 冷却的到期时刻按天重开（命中次数在 counts 里同清）
                .remove("bath-fail-ban-until")
                .remove(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_MAIN_CAPPED_UIN)
                .also { ed ->
                    // 跨天只清各账号的日累计。待确认、已核销请求的时间戳和最近结果必须保留。
                    for (key in prefs.all.keys) {
                        if (key.startsWith(UNLOCK_PREFIX) &&
                            key.removePrefix(UNLOCK_PREFIX).substringBefore(':') in JobUnlockBackup.dailyFields
                        ) ed.remove(key)
                    }
                }
                .commit()
            dropOlderLogs()                 // 日志文件一天一个，保留 log_keep_days 天（默认 3）
        }
    }

    fun count(action: String): Int = counts()[action] ?: 0

    fun increment(action: String) = addCount(action, 1)

    /** 原子累加某个当日计数（与 [increment] 共用 `countsLock`，跨天自动清零，同日恢复逐项取大）。 */
    fun addCount(action: String, delta: Int) {
        if (delta <= 0) return
        rollDayIfNeeded()
        synchronized(countsLock) {
            val map = parseCounts()
            map[action] = (map[action] ?: 0) + delta
            prefs.edit().putString("counts", map.entries.joinToString(";") { "${it.key}:${it.value}" }).commit()
        }
    }

    /** 记录一次 v2701 打工委托刷新消耗（免费或刷新券）。 */
    fun noteWorkRefresh(useTicket: Boolean, count: Int = 1) {
        addCount(if (useTicket) COUNT_WORK_REFRESH_TICKET else COUNT_WORK_REFRESH_FREE, count)
    }

    /** 记录一次 v2701 加速沙漏消耗与预计省时秒数。 */
    fun noteHourglassUsed(usedCount: Int, savedSec: Long) {
        if (usedCount > 0) addCount(COUNT_HOURGLASS_USED, usedCount)
        if (savedSec > 0L) addCount(COUNT_HOURGLASS_SAVED_SEC, savedSec.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    /** 记录一次结算掉落纪念卡（今日掉落数 + 最近一次掉落文案，跨重启可恢复展示）。 */
    fun noteCardDrop(displayText: String, atMs: Long = System.currentTimeMillis()) {
        addCount(COUNT_CARD_DROP, 1)
        if (displayText.isNotBlank()) {
            prefs.edit()
                .putString("last_card_drop_text", displayText)
                .putLong("last_card_drop_at", atMs)
                .apply()
        }
    }

    fun lastCardDropText(): String = prefs.getString("last_card_drop_text", "").orEmpty()

    fun lastCardDropAt(): Long = prefs.getLong("last_card_drop_at", 0L)

    /** 今日好友开福袋是否已触发服务端每日上限（跨天自动清零，按账号隔离）。 */
    fun isFriendCoinBagCappedToday(): Boolean = count(COUNT_COINBAG_FRIEND_CAPPED) > 0

    /** 今日自家福袋是否也已触发服务端每日上限（跨天自动清零，按账号隔离）。 */
    fun isOwnCoinBagCappedToday(): Boolean = count(COUNT_COINBAG_OWN_CAPPED) > 0

    /** 标记今日好友开福袋已达服务端上限，立即同步主存，当日不再扫好友福袋。 */
    fun markFriendCoinBagCappedToday() {
        setCount(COUNT_COINBAG_FRIEND_CAPPED, 1)
        syncUpNow()
    }

    /** 标记今日自家与好友开福袋均已达服务端上限，立即同步主存，当日停止全部拆袋请求。 */
    fun markOwnCoinBagCappedToday() {
        setCount(COUNT_COINBAG_OWN_CAPPED, 1)
        setCount(COUNT_COINBAG_FRIEND_CAPPED, 1)
        syncUpNow()
    }

    /**
     * 直接设某个计数值（0 即删除）。只有 [increment] 不够：照顾失败次数在成功一次后必须归零，
     * 否则早上被拒三次、晚上就会误判成“服务端不让照顾”。计数仍然跨天自动清零（走 [rollDayIfNeeded]）。
     */
    fun setCount(action: String, value: Int) {
        rollDayIfNeeded()
        synchronized(countsLock) {
            val map = parseCounts()
            if (value > 0) map[action] = value else map.remove(action)
            prefs.edit().putString("counts", map.entries.joinToString(";") { "${it.key}:${it.value}" }).commit()
        }
    }

    /** 今日已被确认达到被雇打工上限的目标大号 UIN（跨天自动清空）。 */
    fun workMainCappedUin(): String {
        rollDayIfNeeded()
        return normalizeUin(prefs.getString(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_MAIN_CAPPED_UIN, ""))
    }

    /** 标记指定大号今日已达到被雇打工上限（同步落盘，跨天自动重置）。 */
    fun markWorkMainCapped(mainUin: String) {
        val uin = normalizeUin(mainUin)
        setCount(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_MAIN_CAPPED, 1)
        if (uin.isNotEmpty()) {
            prefs.edit().putString(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_MAIN_CAPPED_UIN, uin).commit()
        }
    }

    /** 清除今日大号被雇打工上限标记（当查询确认大号可雇时调用）。 */
    fun clearWorkMainCapped() {
        setCount(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_MAIN_CAPPED, 0)
        prefs.edit().remove(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_MAIN_CAPPED_UIN).commit()
    }

    /**
     * 记下“某个目录项本次读到的单位时间收益”（放大 100 倍存整数），返回今天此前见过的最高值（0=今日首读到）。
     * 峰值只升不降、跨天清零。
     *
     * 为什么用它判疲劳：以前用“学工累计满 8 小时”当阈值，那是拍定的时长，与游戏真实降效不对齐。
     * 而现在每轮本来就会把课程/岗位目录读一遍，里面就带着本次预计收益（打工工分、学习属性）：
     * 宠物疲劳时服务端会把这些数字整体压低，所以【同一条目录项今天比刚才读到的少了】才是真降效。
     */
    /** 今日该目录项的**首读**（展示降幅用）：没有就记下本次并返回 0。跨天随 counts 一起清。 */
    fun payFirst(key: String, valueX100: Int): Int {
        rollDayIfNeeded()
        val map = parsePairs("pay_first")
        val prev = map[key]
        if (prev != null) return prev
        map[key] = valueX100
        prefs.edit().putString("pay_first", writePairs(map)).apply()
        return 0
    }

    /** 只读查询今日该目录项的首读（每小时收益×100；未记录返回 0，不写入）。 */
    fun payFirstOf(key: String): Int {
        rollDayIfNeeded()
        return parsePairs("pay_first")[key] ?: 0
    }

    fun payPeak(key: String, valueX100: Int): Int {
        rollDayIfNeeded()
        val map = parsePairs("pay_peak")
        val prev = map[key] ?: 0
        if (valueX100 > prev) {
            map[key] = valueX100
            prefs.edit().putString("pay_peak", writePairs(map)).apply()
        }
        return prev
    }

    /** 调试用：把某个 key 的今日峰值抬高 n%（验证降效判定与影响）。 */
    fun bumpPayPeak(key: String, pct: Int) {
        if (key.isEmpty()) return
        rollDayIfNeeded()
        val map = parsePairs("pay_peak")
        val cur = map[key] ?: 0
        if (cur <= 0) return
        map[key] = cur * (100 + pct.coerceIn(1, 300)) / 100
        prefs.edit().putString("pay_peak", writePairs(map)).apply()
    }

    /**
     * 调试用：清掉指定 key（key 为空则全部）的基准，下次读到从头取。
     *
     * ⚙ 疲惫判定完全拿这份基准做比较（本轮实读 vs 今日最高），所以“清全部”等于**把当天的疲惫保护整局抹掉**：
     * 真机 2026-10-14 实测过——清基准后原本已判降效的 11 个档位全部“恢复”，宠物从“冒险兜底”变成继续打工。
     * 因此清之前先存档（只留最近一份），误清可用 [restorePayPeak] 拿回。
     */
    fun clearPayPeak(key: String) {
        rollDayIfNeeded()
        if (key.isEmpty()) {
            archivePayPeak()
            prefs.edit().remove("pay_peak").apply()
            return
        }
        archivePayPeak()
        val map = parsePairs("pay_peak")
        map.remove(key)
        prefs.edit().putString("pay_peak", writePairs(map)).apply()
    }

    /** 把当前整份基准存到备用键（覆盖式）；本来就是空的就不存，免得把“空”当成可恢复的备份。 */
    private fun archivePayPeak() {
        val cur = prefs.getString("pay_peak", "").orEmpty()
        if (cur.isBlank()) return
        prefs.edit().putString("pay_peak_bak", cur).apply()
    }

    /**
     * 恢复上一次 clear 前的基准。没有存档就返回 false（调用方得如实说，不能假装恢复了）。
     * 恢复后不删存档：万一又要清一次，clear 会用新值重新覆盖存档。
     */
    fun restorePayPeak(): Boolean {
        rollDayIfNeeded()
        val bak = prefs.getString("pay_peak_bak", "").orEmpty()
        if (bak.isBlank()) return false
        prefs.edit().putString("pay_peak", bak).apply()
        return true
    }

    /** 调试用：把当日峰值拼成人读串。 */
    fun payPeaks(): String {
        val map = parsePairs("pay_peak")
        if (map.isEmpty()) return "暂无（今天还没读到可比的目录项）"
        return map.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${"%.1f".format(it.value / 100.0)}" }
    }

    private fun parsePairs(key: String): MutableMap<String, Int> {
        val m = HashMap<String, Int>()
        (prefs.getString(key, "") ?: "").split(";").forEach {
            val kv = it.split(":")
            if (kv.size == 2) kv[1].toIntOrNull()?.let { v -> m[kv[0]] = v }
        }
        return m
    }

    private fun writePairs(map: Map<String, Int>): String =
        map.entries.joinToString(";") { "${it.key}:${it.value}" }

    private fun parseCounts(): MutableMap<String, Int> {
        val csv = prefs.getString("counts", "") ?: ""
        val m = HashMap<String, Int>()
        csv.split(";").forEach {
            val kv = it.split(":")
            if (kv.size == 2) kv[1].toIntOrNull()?.let { v -> m[kv[0]] = v }
        }
        return m
    }

    /** storyId 是否已结算过（幂等）。 */
    fun isSettled(storyId: String): Boolean {
        rollDayIfNeeded()
        return (prefs.getString("settled", "") ?: "").split(",").contains(storyId)
    }

    fun markSettled(storyId: String) {
        rollDayIfNeeded()
        val cur = (prefs.getString("settled", "") ?: "").split(",").filter { it.isNotEmpty() }.toMutableSet()
        cur += storyId
        prefs.edit().putString("settled", cur.joinToString(",")).commit()
        syncUpNow()   // 结算是不可丢的节点：已结算名单立刻同步落盘并上交，重启后不会重复领同一份奖
    }

    /** 今日冒险金币已判到上限（经验判定：当日出过金币后连续多趟无金币）；跨天在 [rollDayIfNeeded] 里清。 */
    fun advGoldCapped(): Boolean {
        rollDayIfNeeded()
        return prefs.getBoolean("adv_gold_capped", false)
    }

    fun noteAdvGoldCapped() {
        rollDayIfNeeded()
        prefs.edit().putBoolean("adv_gold_capped", true).apply()
    }

    /** 观测到的冒险金币日上限（最近一次判到顶时当日的冒险金币累计；跨天保留，供求解器估池深）。0=还没观测到。 */
    fun advCapObserved(): Int = prefs.getInt("adv_cap_observed", 0)

    fun noteAdvCapObserved(v: Int) {
        if (v > 0) prefs.edit().putInt("adv_cap_observed", v).apply()
    }

    /** 快照，供日志/统计。 */
    fun snapshot(): String {
        rollDayIfNeeded()
        return "day=${today()} counts=[${prefs.getString("counts", "")}] 学工${fatigueMinutes()}min 冒险${adventureMinutes()}min " +
            "settled=${(prefs.getString("settled", "") ?: "").count { it == ',' } + 1}"
    }

    // ---- 疲劳时长累计：只统计【学习+打工】（跨天清零）----
    // ---- 统一账本（2.1.13）：台账是唯一账本，计数/步进度/实收/疲劳都从它现算 ----
    /** 今日已确认被雇佣的 storyId 集合（与台账 `|被雇` 标记双保险）。 */
    internal fun confirmedHiredIdsSet(): Set<String> =
        (prefs.getString("confirmed_hired_ids", "") ?: "").split(',').filter { it.isNotEmpty() }.toSet()

    /**
     * 今天台账的条目（已去重）。纯读 prefs、不触发 rollDay——rollDay 自己也要在清账前用它数昨天的趟数。
     * [day] 缺省今天；rollDay 结算昨天种子时传存量日。
     */
    internal fun journalEntries(day: Int = today()): List<TodayTally.Entry> {
        val hiredIds = confirmedHiredIdsSet()
        return TodayTally.dedupe(
            ledger().mapNotNull {
                TodayTally.parse(it, java.time.LocalDate.ofEpochDay(day.toLong()))
            }.map { e ->
                if (!e.hiredOut && e.storyId.isNotEmpty() && e.storyId in hiredIds) e.copy(hiredOut = true) else e
            },
        )
    }

    /** 今日已开工某类任务的趟数（结算被拒、手动提前召回、以及被好友雇佣的打工不计入自家开工）。 */
    internal fun journalStarted(tag: String, day: Int = today()): Int =
        journalEntries(day).count { it.tag == tag && !it.rejected && !it.earlyRecalled && !(tag == "work" && it.hiredOut) }

    /** 台账里全部条目的实收汇总（名称在写入时已归一）。[lines] 缺省今天台账；归档昨日报告时传昨日行。 */
    internal fun journalRewards(lines: List<String> = ledger()): Map<String, Int> {
        val day = java.time.LocalDate.ofEpochDay(today().toLong())
        val m = LinkedHashMap<String, Int>()
        for (e in TodayTally.dedupe(lines.mapNotNull { TodayTally.parse(it, day) }))
            for ((name, amt) in e.rewards) m[name] = (m[name] ?: 0) + amt
        return m
    }

    /** 改写某条台账行（按 storyId 找第一条非重复行）；行不存在返回 false。 */
    private fun rewriteLedgerLine(storyId: String, transform: (MutableList<String>) -> Unit): Boolean {
        if (storyId.isEmpty()) return false
        val lines = ledger().toMutableList()
        val idx = lines.indexOfFirst {
            val f = it.split('|')
            f.getOrNull(3)?.trim() == storyId && f.drop(4).none { m -> m.contains("重复") }
        }
        if (idx < 0) return false
        val f = lines[idx].split('|').toMutableList()
        transform(f)
        lines[idx] = f.joinToString("|")
        prefs.edit().putString("ledger", lines.joinToString("\n")).commit()
        return true
    }

    /** 给台账行设置「步=stepId@round」归属（已有归属不覆盖：第一次认领为准，换轮搬运走 [retagStepRound]）。 */
    fun retagLedgerStep(storyId: String, stepId: String, round: Int = scheduleRound()): Boolean {
        rollDayIfNeeded()
        if (stepId.isEmpty()) return false
        return rewriteLedgerLine(storyId) { f ->
            if (f.drop(4).none { it.startsWith("步=") }) f += "步=$stepId@$round"
        }
    }

    /** 结算被服务器明确拒绝：给台账行打「被拒」标——完成数与步进度从此不认它，疲劳仍按墙钟算。 */
    fun markLedgerRejected(storyId: String) {
        rollDayIfNeeded()
        rewriteLedgerLine(storyId) { f -> if (f.none { it == "被拒" }) f += "被拒" }
    }

    /** 标记指定台账行为「被雇」（被好友雇佣出去打工：独立 4 小时疲劳上限，不计入自家学工次数/时长与 8h/12h 疲劳）。 */
    fun markLedgerHired(storyId: String): Boolean {
        rollDayIfNeeded()
        if (storyId.isEmpty()) return false
        markConfirmedHired(storyId)
        val ok = rewriteLedgerLine(storyId) { f -> if (f.none { it == "被雇" }) f += "被雇" }
        if (ok) syncUpNow()
        return ok
    }

    /**
     * 这趟已完成：把台账行的时长改成实际秒数并打「结」标（[noteDone] 的统一账本实现）。
     * 提前结束（召回）传实际进行秒数；到期结算传任务总时长，与名义时长相同、等于无操作。
     */
    fun attachOutcome(storyId: String, seconds: Long): Boolean {
        rollDayIfNeeded()
        if (seconds <= 0) return false
        return rewriteLedgerLine(storyId) { f ->
            val dur = if (seconds % 60 != 0L) "${seconds}s" else "${seconds / 60}m"
            if (f.size >= 3) f[2] = dur
            if (f.none { it == "结" }) f += "结"
        }
    }

    /**
     * 检测到任务远早于预期到期时间结束（例如用户在 QQ 中手动召回 4h 打工）：
     * 把台账行的时长由标称时长（如 240m）改写为实际耗时 [actualSeconds]，防止“启动 3 次 4h、召回 3 次 → 计成 12h”。
     * [markAborted]=true 时追加「提前召回」标：不计今日完成次数/时长、不耗排班步进度、疲劳按实际整分钟向下取整（<60s 计 0 分）。
     */
    fun markEarlyRecalled(storyId: String, actualSeconds: Long, markAborted: Boolean): Boolean {
        rollDayIfNeeded()
        val sec = actualSeconds.coerceAtLeast(1L)
        val ok = rewriteLedgerLine(storyId) { f ->
            val dur = if (sec % 60 != 0L) "${sec}s" else "${sec / 60}m"
            if (f.size >= 3) f[2] = dur
            if (markAborted) {
                if (f.none { it == "提前召回" }) f += "提前召回"
            } else {
                if (f.none { it == "结" }) f += "结"
            }
        }
        if (ok) syncUpNow()
        return ok
    }

    /**
     * 把一趟的结算实收记到它自己的台账行上（「赏=」字段，名称先归一、脏名丢弃——与 [addRewards] 同一过滤）。
     * 行还没落账（结算补记在同一流程后段才写行）时先存进缓冲，写行时由 [drainRewardBuffer] 并入。
     */
    fun attachRewards(storyId: String, rewards: List<Reward>) {
        rollDayIfNeeded()
        val clean = rewards.mapNotNull { r ->
            val key = io.github.juwanhwang.autoqqpet.pet.parse.Parsers.cleanRewardName(r.name)
                ?: r.name.takeIf { io.github.juwanhwang.autoqqpet.pet.parse.Parsers.rewardNameOk(it) }
                ?: return@mapNotNull null
            key.take(10) to r.amount.toInt()
        }
        if (clean.isEmpty() || storyId.isEmpty()) return
        val encoded = clean.groupBy({ it.first }, { it.second }).entries
            .joinToString(",") { "${it.key}:${it.value.sum()}" }
        val done = rewriteLedgerLine(storyId) { f ->
            val i = f.indexOfFirst { it.startsWith("赏=") }
            if (i >= 0) f[i] = "赏=$encoded" else f += "赏=$encoded"
        }
        if (!done) {
            val buf = (prefs.getString("rbuf", "") ?: "").split(';').filter { it.isNotEmpty() }.toMutableList()
            buf.removeAll { it.substringBefore('=') == storyId }
            buf += "$storyId=$encoded"
            prefs.edit().putString("rbuf", buf.takeLast(50).joinToString(";")).apply()
        }
    }

    /** 写台账行时取走该 storyId 缓冲中的实收编码（没有返回 null）。 */
    private fun drainRewardBuffer(storyId: String): String? {
        if (storyId.isEmpty()) return null
        val buf = (prefs.getString("rbuf", "") ?: "").split(';').filter { it.isNotEmpty() }
        val hit = buf.firstOrNull { it.substringBefore('=') == storyId } ?: return null
        prefs.edit().putString("rbuf", buf.filter { it != hit }.joinToString(";")).apply()
        return hit.substringAfter('=', "")
    }

    /**
     * 自家学工累计分钟（规划口径）：台账里非被雇的学习+打工各行时长之和（含进行中、含被拒——墙钟实打实占了）。
     * 冒险与被好友雇佣出去的打工（独立 4 小时不疲劳上限）均不计入自家 8h/12h 学工疲劳。
     * prefs 的 fatigue 键自统一账本起只存人工修正偏移（[setFatigue]/[addFatigue] 写它），正常恒为 0。
     */
    fun fatigueMinutes(): Int {
        rollDayIfNeeded()
        var sum = 0
        // 正常/进行中/满时被拒行按开工时的分钟口径向上取整（与旧版一致：90 秒的一趟记 2 分钟）；
        // 提前召回行已改写为实际耗时，按整分钟向下取整（<60s 秒撤计 0 分钟，绝不把 4h 标称时长虚算进疲劳）。
        for (e in journalEntries()) {
            if ((e.tag == "study" || e.tag == "work") && !e.hiredOut) {
                sum += if (e.earlyRecalled) (e.seconds / 60).toInt() else ((e.seconds + 59) / 60).toInt()
            }
        }
        return (sum + prefs.getInt("fatigue", 0)).coerceAtLeast(0)
    }

    /**
     * 自家学工累计分钟（排除指定正在进行的 [storyId]）：用于判断该趟任务开工前是否已达 8 小时疲劳线，
     * 避免将本趟标称时长算进自身起算疲劳而误拦截未疲劳满档加速；同样自动排除被雇佣行。
     */
    fun fatigueMinutesExcluding(storyId: String): Int {
        rollDayIfNeeded()
        var sum = 0
        for (e in journalEntries()) {
            if (storyId.isNotEmpty() && e.storyId == storyId) continue
            if ((e.tag == "study" || e.tag == "work") && !e.hiredOut) {
                sum += if (e.earlyRecalled) (e.seconds / 60).toInt() else ((e.seconds + 59) / 60).toInt()
            }
        }
        return (sum + prefs.getInt("fatigue", 0)).coerceAtLeast(0)
    }

    /** 今日被雇佣独立累计时长（分钟，与自家 8h/12h 学工疲劳分开计算，QQ 宠物被雇不疲劳上限为独立 4 小时 = 240 分钟）。 */
    fun hiredOutMinutes(): Int {
        rollDayIfNeeded()
        var sum = 0
        for (e in journalEntries()) {
            if (e.tag == "work" && e.hiredOut && !e.rejected) {
                sum += if (e.earlyRecalled) (e.seconds / 60).toInt() else ((e.seconds + 59) / 60).toInt()
            }
        }
        return sum.coerceAtLeast(0)
    }

    fun addFatigue(min: Int) {
        rollDayIfNeeded()
        prefs.edit().putInt("fatigue", prefs.getInt("fatigue", 0) + min).apply()
    }

    /** 直接设定当日学工分钟（修正口径）：把偏移量拨到目标值与台账现算之差。 */
    fun setFatigue(min: Int) {
        rollDayIfNeeded()
        val adj = prefs.getInt("fatigue", 0)
        val raw = (fatigueMinutes() - adj).coerceAtLeast(0)
        prefs.edit().putInt("fatigue", min.coerceAtLeast(0) - raw).apply()
    }

    /**
     * 对齐当日学工疲劳值（用户手动校准入口）：
     *  1. 先清理今日台账里未标记「提前召回」的历史「被拒」学工行（如旧版被手动召回留下的 `240m|被拒`），
     *     将其时长压为 `1s` 并打上「提前召回」标，避免虚算时长污染台账与疲劳；
     *  2. [targetMin] < 0（自动对齐）：清空人工偏移，直接按清理后的实际台账分钟计；
     *     [targetMin] >= 0（手动指定分钟）：将今日疲劳值精确对齐到 [targetMin]（0..1440）。
     * @return (对齐前分钟, 对齐后分钟)
     */
    fun alignFatigue(targetMin: Int = -1): Pair<Int, Int> {
        rollDayIfNeeded()
        val before = fatigueMinutes()
        val lines = ledger().toMutableList()
        val hiredIds = confirmedHiredIdsSet()
        var changed = false
        for (i in lines.indices) {
            val f = lines[i].split('|').toMutableList()
            if (f.size < 4) continue
            val tag = f[1].trim()
            if (tag != "study" && tag != "work") continue
            val sid = f[3].trim()
            val marks = f.drop(4).map { it.trim() }
            var lineDirty = false
            if ("被拒" in marks && "提前召回" !in marks) {
                f[2] = "1s"
                f += "提前召回"
                lineDirty = true
            }
            if (tag == "work" && sid in hiredIds && "被雇" !in marks) {
                f += "被雇"
                lineDirty = true
            }
            if (lineDirty) {
                lines[i] = f.joinToString("|")
                changed = true
            }
        }
        if (changed) prefs.edit().putString("ledger", lines.joinToString("\n")).apply()
        if (targetMin < 0) {
            prefs.edit().remove("fatigue").apply()
        } else {
            val clamped = targetMin.coerceIn(0, 24 * 60)
            // 先归零偏移再按清理后台账计算目标偏移
            prefs.edit().remove("fatigue").apply()
            val cleanBase = fatigueMinutes()
            val diff = clamped - cleanBase
            if (diff != 0) prefs.edit().putInt("fatigue", diff).apply()
        }
        val after = fatigueMinutes()
        syncUpNow()
        return before to after
    }

    /** 今日冒险累计分钟（台账现算：精确秒数累加后整除 60，排除被拒与提前召回，与 [TodayTally] 同口径）；adv_minutes 键只存人工偏移。 */
    fun adventureMinutes(): Int {
        rollDayIfNeeded()
        var totalSec = 0L
        for (e in journalEntries()) {
            if (e.tag == "adventure" && !e.rejected && !e.earlyRecalled) totalSec += e.seconds
        }
        return ((totalSec / 60L).toInt() + prefs.getInt("adv_minutes", 0)).coerceAtLeast(0)
    }

    fun addAdventureMinutes(min: Int) {
        rollDayIfNeeded()
        prefs.edit().putInt("adv_minutes", prefs.getInt("adv_minutes", 0) + min.coerceAtLeast(0)).apply()
    }

    /**
     * 按 storyId 进账：同一条任务只记一次。这是台账唯一的开工写入口——行里同时带上排班归属
     * （[stepId]），步进度从此只是这批行的一种现算，不再另开一本（见 [stepProgress]）。
     * 为什么需要去重：tick 可能并发（改完设置会 3 秒后复查，与闹钟 tick 撞上），
     * 真机 2026-10-11 实测同一条 45 分钟打工被记了两遍（实际 4 次却计成 8 次、学工多算到 480min），
     * 直接把用户设的 8 小时预算假用完，整天只能去冒险。
     */
    fun countTaskOnce(storyId: String, tag: String, minutes: Int, adventureMinutes: Boolean = false, seconds: Long = minutes * 60L, stepId: String = "", stepRound: Int = -1): Boolean {
        rollDayIfNeeded()
        val dup = storyId.isNotEmpty() && ledgerIds().contains(storyId)
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
        // 不足整分的按秒记（“附近走走”实际 45 秒，旧版记成 1m → 界面时长与倒计时都对不上）
        val dur = if (seconds > 0 && seconds % 60 != 0L) "${seconds}s" else "${minutes}m"
        var line = "$t|$tag|$dur|$storyId${if (dup) "|重复进账" else ""}"
        if (!dup) {
            if (stepId.isNotEmpty()) line += "|步=$stepId@${if (stepRound >= 0) stepRound else scheduleRound()}"
            drainRewardBuffer(storyId)?.takeIf { it.isNotEmpty() }?.let { line += "|赏=$it" }
        }
        val kept = (ledger() + line).takeLast(LEDGER_CAP)
        prefs.edit().putString(
            "ledger", kept.joinToString("\n"),
        ).putString("ledger_ids", (ledgerIds() + storyId).distinct().takeLast(LEDGER_CAP).joinToString(",")).commit()
        if (dup) return false        // 同一条任务不再次计入（之前就是这里双计把 4 次记成 8 次）
        syncUpNow()                 // 开工是不可丢的节点：立刻同步落盘并上交主存
        return true
    }

    /**
     * 出门记录对账补记（v2.1.1）：把不是本模块开的、今天已结束的任务写进**台账**（时间线与「今天」同源），带“补记”标记。
     * 已在台账里（同 storyId，或同种类开始时间相差 < 90 秒）就不补。@return 是否补进
     *
     * 2026-10-16 追加**跨种类时间重叠**去重：宠物同一时刻只能干一件事，一条候选记录的时间段
     * 若与台账里已有条目重叠，哪怕种类不同也必是同一趟出门（真机案例：详情串条把打工的
     * 07:44:59/45m 借给一条学习记录，旧去重只认同种类，于是“一学一工同时记上”）。
     */
    fun appendReconciled(storyId: String, tag: String, startMs: Long, seconds: Long, hiredOut: Boolean = false): Boolean {
        rollDayIfNeeded()
        if (storyId.isEmpty() || startMs <= 0 || Day.of(startMs) != today()) return false
        if (ledgerIds().contains(storyId)) return false
        val day = java.time.LocalDate.ofEpochDay(today().toLong())
        val existing = ledger().mapNotNull { TodayTally.parse(it, day) }
        if (existing.any { it.storyId == storyId || (it.tag == tag && kotlin.math.abs(it.startMs - startMs) < TodayTally.SAME_START_MS) }) return false
        val endMs = startMs + seconds.coerceAtLeast(0) * 1000
        if (seconds > 0 && existing.any { startMs < it.endMs && it.startMs < endMs }) return false
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(startMs))
        val dur = if (seconds > 0 && seconds % 60 != 0L) "${seconds}s" else "${seconds.coerceAtLeast(0) / 60}m"
        val isHired = tag == "work" && (hiredOut || isConfirmedHired(storyId))
        var line = "$t|$tag|$dur|$storyId|补记|结"
        if (isHired) line += "|被雇"
        prefs.edit().putString("ledger", (ledger() + line).takeLast(LEDGER_CAP).joinToString("\n"))
            .putString("ledger_ids", (ledgerIds() + storyId).distinct().takeLast(LEDGER_CAP).joinToString(",")).commit()
        syncUpNow()
        return true
    }

    fun inLedger(storyId: String): Boolean = storyId.isNotEmpty() && ledgerIds().contains(storyId)

    /** 最近一件任务的结算时刻（任务间隔起算点）；按天清（rollDay 名单里）。 */
    /** 照顾 Ban 冷却的到期时刻（epoch ms，0=没在冷却）；键名由照顾的失败键派生（feed-fail → feed-fail-ban-until）。 */
    fun banUntilMs(failKey: String): Long = prefs.getLong("$failKey-ban-until", 0L)

    fun setBanUntilMs(failKey: String, ms: Long) {
        if (ms > 0) prefs.edit().putLong("$failKey-ban-until", ms).apply()
        else prefs.edit().remove("$failKey-ban-until").apply()
    }

    fun noteTaskEnd(atMs: Long = System.currentTimeMillis(), kind: String = "") {
        prefs.edit()
            .putLong("last_task_end", atMs)
            .putString("last_task_end_kind", kind)
            .apply()
    }

    fun lastTaskEnd(): Long = prefs.getLong("last_task_end", 0L)

    fun lastTaskEndKind(): String = prefs.getString("last_task_end_kind", "") ?: ""

    /**
     * 结算时补记一趟**从没进过账**的已完成任务（开工未确认被漏登记、或外部开的）：
     * 用它真实的开始时间与时长写台账（带「结」标，[stepId] 非空时一并带上排班归属——
     * 计数/疲劳/步进度都从台账现算，补上这一行几本账同时对齐，不再逐本补）。
     * 为什么需要：真机 2026-10-16 那趟 03:11 的学习没登记 → 完成时只进了 done 计数，
     * 疲劳少算 45 分钟、台账缺行，之后还逼得对账去“借”别条记录的时间补记。
     * 在结算当口用状态里的真实 startedAt 补上，三处一起堵死。已在台账里就跳过（防与开工进账重复）。
     */
    fun noteSettledUncounted(storyId: String, tag: String, startMs: Long, seconds: Long, stepId: String = "", stepRound: Int = -1, hiredOut: Boolean = false): Boolean {
        if (storyId.isEmpty() || tag.isEmpty() || startMs <= 0 || seconds <= 0) return false
        rollDayIfNeeded()
        if (Day.of(startMs) != today() || ledgerIds().contains(storyId)) return false
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(startMs))
        val dur = if (seconds % 60 != 0L) "${seconds}s" else "${seconds / 60}m"
        val isHired = tag == "work" && (hiredOut || isConfirmedHired(storyId))
        var line = "$t|$tag|$dur|$storyId|结算补记|结"
        if (isHired) line += "|被雇"
        if (stepId.isNotEmpty() && !isHired) line += "|步=$stepId@${if (stepRound >= 0) stepRound else scheduleRound()}"
        drainRewardBuffer(storyId)?.takeIf { it.isNotEmpty() }?.let { line += "|赏=$it" }
        prefs.edit().putString("ledger", (ledger() + line).takeLast(LEDGER_CAP).joinToString("\n"))
            .putString("ledger_ids", (ledgerIds() + storyId).distinct().takeLast(LEDGER_CAP).joinToString(",")).commit()
        syncUpNow()
        return true
    }

    private fun ledgerIds(): List<String> =
        (prefs.getString("ledger_ids", "") ?: "").split(',').filter { it.isNotEmpty() }

    // ---- 排班：轮次 / 游标 / 每步进度（跨天归零）----
    /**
     * 轮次：`wrap=loop` 回到第一步时递增。
     * 为什么需要轮次：“学习 6 次”若按天累计，一轮跑完后第一步永远处于已完成状态，“回到第一步”就名存实亡。
     * 所以进度键 = 轮次:步骤id，换轮等于天然清零。
     */
    fun scheduleRound(): Int = schState()[1].toIntOrNull() ?: 0

    fun scheduleCursor(): Int = schState()[2].toIntOrNull() ?: 0

    /** 当日串联排班当前生效的方案 ID（空串 = 使用排班库设定的起始排班；跨天自动归空回到起始排班）。 */
    fun schedulePlanId(): String = schState()[3]

    /** 当日串联排班已自动切换次数（防死循环保护，跨天自动归零）。 */
    fun scheduleHops(): Int = schState()[4].toIntOrNull() ?: 0

    /** 推进到某一步（可选同时换轮，换轮时各步进度自然作废，并同步刷新 sch_steps 防轮次漂移）。 */
    fun setSchedule(
        cursor: Int,
        round: Int = scheduleRound(),
        planId: String = schedulePlanId(),
        hops: Int = scheduleHops(),
    ) {
        rollDayIfNeeded()
        val encoded = if (planId.isBlank() && hops == 0) "${today()};$round;$cursor"
        else "${today()};$round;$cursor;$planId;$hops"
        prefs.edit().putString("sch_state", encoded).apply()
        runCatching { refreshSchSteps() }
    }

    /** 排班串联自动切到下一套排班：游标归零、轮次 +1（避免同 id 步骤串进度）、当日跳数 +1。 */
    fun switchSchedulePlan(nextPlanId: String) {
        rollDayIfNeeded()
        val nextRound = scheduleRound() + 1
        val nextHops = scheduleHops() + 1
        prefs.edit().putString("sch_state", "${today()};$nextRound;0;$nextPlanId;$nextHops").apply()
        runCatching { refreshSchSteps() }
    }

    /**
     * 某步本轮已做的（次数, 分钟）——**从台账现算**（统一账本 2.1.13）：
     * 带「步=本步@本轮」归属、未被拒/未提前召回的行计入；传 [expectedTag] 时仅统计同种类条目（纵深防御）；
     * 分钟采用精确秒累加后整除 60（与 [TodayTally] 同口径），不再逐条向上取整；
     * 冒险分钟只认已确认完成（「结」）的行，学工分钟认已完成或已到期的行。升版当天的 legacy 覆盖层叠加在最下层。
     */
    fun stepProgress(
        stepId: String,
        expectedTag: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Int, Int> {
        rollDayIfNeeded()
        val round = scheduleRound()
        val (count, minutes) = stepProgressFromEntries(
            entries = journalEntries(),
            stepId = stepId,
            round = round,
            expectedTag = expectedTag,
            nowMs = nowMs,
            countInProgress = true,
        )
        val legacy = legacyStepProgress(stepId, round)
        return (count + legacy.first) to (minutes + legacy.second)
    }

    // ---- 步进度倒退哨兵的高水位（供 AutoRunner 在决策时比对；记录格式 `轮次:步位:步id:次数:分钟`，分号分隔，按天清）----
    fun stepPeak(round: Int, pos: Int): Triple<String, Int, Int>? {
        val rec = (prefs.getString("sch_peak", "") ?: "").split(';')
            .firstOrNull { val f = it.split(':'); f.size >= 5 && f[0].toIntOrNull() == round && f[1].toIntOrNull() == pos }
            ?: return null
        val f = rec.split(':')
        return Triple(f[2], f[3].toIntOrNull() ?: 0, f[4].toIntOrNull() ?: 0)
    }

    fun noteStepPeak(round: Int, pos: Int, stepId: String, count: Int, minutes: Int) {
        val kept = (prefs.getString("sch_peak", "") ?: "").split(';')
            .filter { val f = it.split(':'); f.isNotEmpty() && !(f.size >= 5 && f[0].toIntOrNull() == round && f[1].toIntOrNull() == pos) }
        prefs.edit().putString("sch_peak", (kept + "$round:$pos:$stepId:$count:$minutes").joinToString(";")).apply()
    }

    /** 台账里现有的步归属一览（哨兵报警时附带，定位旧账挂在哪个 id 名下）：`步id=次数/分钟`，跨轮合并，计数口径与 [stepProgress] 一致。 */
    fun stepTagSummary(nowMs: Long = System.currentTimeMillis()): String {
        val byId = LinkedHashMap<String, Pair<Int, Long>>()
        for (e in journalEntries()) {
            if (e.stepId.isEmpty() || e.rejected || e.earlyRecalled) continue
            val (c, sec) = byId[e.stepId] ?: (0 to 0L)
            val doneForMin = if (e.tag == "adventure") e.finished else (e.finished || e.endMs <= nowMs)
            val addSec = if (doneForMin) e.seconds else 0L
            byId[e.stepId] = (c + 1) to (sec + addSec)
        }
        if (byId.isEmpty()) return "（无）"
        return byId.entries.joinToString("，") { (id, cs) -> "$id=${cs.first}次/${(cs.second / 60L).toInt()}分钟" }
    }

    /**
     * 界面要读的每步进度（旧格式 `轮次:步id:次数:分钟;…`）——统一账本后没人再增量写这个键，
     * 排班页卡片却仍按它读，结果 2.1.13 起卡片上的进度永远是 0（2026-11-10 群友 Hey 与用户本人实测）。
     * 这里在每次上交主存前从台账现算回填：口径与 [stepProgress] 完全一致（同一个函数出数），
     * 界面读法不用改；跨天时台账清空，这个键随之清空（rollDay 也会删它）。
     */
    private fun refreshSchSteps() {
        val round = scheduleRound()
        val ids = LinkedHashSet<String>()
        for (e in journalEntries()) if (e.stepRound == round && e.stepId.isNotEmpty()) ids += e.stepId
        // 升版当天的覆盖层里可能有今天还没落台账行的步，一并带上，别让它的进度在界面上凭空消失
        (prefs.getString("sch_steps_legacy", "") ?: "").split(';').forEach {
            val f = it.split(':')
            if (f.size >= 4 && f[0].toIntOrNull() == round && f[1].isNotEmpty()) ids += f[1]
        }
        val text = ids.joinToString(";") { id ->
            val (c, m) = stepProgress(id)
            "$round:$id:$c:$m"
        }
        val ed = prefs.edit()
        if (text.isEmpty()) ed.remove("sch_steps") else ed.putString("sch_steps", text)
        ed.commit()
    }

    /** 升版当天的旧步进度覆盖层（sch_steps 原样快照）；没有覆盖层或轮次对不上时为 0。 */
    private fun legacyStepProgress(stepId: String, round: Int): Pair<Int, Int> {
        val rec = (prefs.getString("sch_steps_legacy", "") ?: "").split(';')
            .firstOrNull { it.startsWith("$round:$stepId:") } ?: return 0 to 0
        val f = rec.split(':')
        return (f.getOrNull(2)?.toIntOrNull() ?: 0) to (f.getOrNull(3)?.toIntOrNull() ?: 0)
    }

    /**
     * 换轮搬运：把某步在本轮的台账归属改写到新一轮（做完的步不搬、留在旧轮自然作废）。
     * 为什么需要：换轮的本意只是让做完的步重新可做；没做完的步进度清零的话，它前面做过的
     * 次数全不算数、整段排班反复重做（2026-10-29 群友实报：学习设 8 次实际学十几次）。
     * 统一账本后进度就是台账行的归属，搬运 = 改归属，不再另存一份进度。
     */
    fun retagStepRound(stepId: String, toRound: Int) {
        rollDayIfNeeded()
        val from = scheduleRound()
        if (stepId.isEmpty() || toRound == from) return
        val lines = ledger().map { line ->
            val f = line.split('|').toMutableList()
            val i = f.indexOfFirst { it.startsWith("步=") }
            if (i >= 0) {
                val v = f[i].removePrefix("步=")
                if (v.substringBeforeLast('@') == stepId && v.substringAfterLast('@', "").toIntOrNull() == from)
                    f[i] = "步=$stepId@$toRound"
            }
            f.joinToString("|")
        }
        var e = prefs.edit().putString("ledger", lines.joinToString("\n"))
        // 升版当天的覆盖层同理搬运（记录形如 round:stepId:count:minutes）
        val legacy = prefs.getString("sch_steps_legacy", "") ?: ""
        if (legacy.isNotEmpty()) {
            val moved = legacy.split(';').filter { it.isNotEmpty() }.map { rec ->
                val f = rec.split(':')
                if (f.size >= 4 && f[0].toIntOrNull() == from && f[1] == stepId) "$toRound:${f[1]}:${f[2]}:${f[3]}" else rec
            }
            e = e.putString("sch_steps_legacy", moved.joinToString(";"))
        }
        e.apply()
    }

    /** 这趟台账行上的排班归属（轮次对不上不认，免得把旧轮的趟认成这一轮的）。 */
    fun journalStepOf(storyId: String): String? {
        rollDayIfNeeded()
        val e = journalEntries().firstOrNull { it.storyId == storyId } ?: return null
        return e.stepId.takeIf { it.isNotEmpty() && e.stepRound == scheduleRound() }
    }

    /** 开工未确认时记下的意图：那一趟若后来在结算时被补记，对上号就把排班步的次数补回去。 */
    data class UnconfirmedIntent(val stepId: String, val tag: String, val minutes: Int, val sentAtMs: Long)

    fun noteUnconfirmedIntent(stepId: String, tag: String, minutes: Int, sentAtMs: Long) {
        if (stepId.isEmpty()) return
        prefs.edit().putString("unc_intent", "${today()}|$stepId|$tag|$minutes|$sentAtMs").apply()
    }

    fun unconfirmedIntent(): UnconfirmedIntent? {
        val f = (prefs.getString("unc_intent", "") ?: "").split('|')
        if (f.size < 5 || f[0].toIntOrNull() != today()) return null
        return UnconfirmedIntent(f[1], f[2], f[3].toIntOrNull() ?: 0, f[4].toLongOrNull() ?: 0L)
    }

    fun clearUnconfirmedIntent() {
        prefs.edit().remove("unc_intent").apply()
    }

    /** 排班状态一行（settings 与界面共用）。 */
    fun scheduleStatus(steps: List<Step>): String {
        rollDayIfNeeded()
        if (steps.isEmpty()) return "排班无步骤"
        val idx = scheduleCursor().coerceIn(0, steps.size - 1)
        val st = steps[idx]
        val (c, m) = stepProgress(st.id, expectedTag = st.kind.ledgerTag)
        val group = when (st.kind) {
            StepKind.WORK -> st.groupName.ifBlank { if (st.career > 0) "type=${st.career}" else "任意职业" }
            StepKind.STUDY -> st.attr.ifBlank { "任意属性" }
            StepKind.STUDY_UNFINISHED -> st.attr.ifBlank { "全部属性" }
            StepKind.ADVENTURE -> "冒险"
        }
        val what = when {
            st.kind == StepKind.STUDY_UNFINISHED -> "自动跨学园巡检"
            else -> st.itemName.ifBlank { if (st.sub > 0) "#${st.sub}" else "自动" }
        }
        return "排班 第${idx + 1}/${steps.size}步 ${st.kind.cn}「$group」· $what 已 ${st.progressText(c, m)}（第 ${scheduleRound() + 1} 轮）"
    }

    private fun schState(): List<String> {
        rollDayIfNeeded()
        return (prefs.getString("sch_state", "") ?: "").split(';') + List(5) { "" }
    }

    /** 任务台账：每条任务一行（时间|种类|时长|storyId，重复进账会被标出来）。 */
    fun ledger(): List<String> =
        (prefs.getString("ledger", "") ?: "").split('\n').filter { it.isNotBlank() }

    /** 台账里按前缀分类的条数（事后对账用，不用现场蹲日志）。 */
    fun ledgerSummary(): String {
        val g = ledger().map { it.split('|').getOrNull(1) ?: "?" }.groupingBy { it }.eachCount()
        return g.entries.joinToString(" ") { "${it.key}=${it.value}" } +
            "，重复进账 ${ledger().count { it.contains("重复进账") }} 次"
    }

    /**
     * 事件日志：【按天一个文件】，追加写；跨天开新文件并删掉昨天的（“一天清一次”）。
     *
     * 为什么不塞在 prefs 的一个字符串里：以前那是 150 条环形截断，整天跨度根盖不住；
     * 而“整天都记”要是放进一个 prefs 字符串，就等于每写一行都要重写整个文件（一天几千行、几百 KB）。
     * 文件只追尾部，才是这个量级的正确容器。logcat 一夜被冲掉的问题（三星缓冲上限 5MiB）也顺带解决。
     */
    @Synchronized
    fun pushEvent(msg: String, maxLen: Int = 400) {
        val line = LogLine.format(msg, maxLen = maxLen)
        runCatching {
            val f = dayLogFile()
            synchronized(LogLine.LOCK) {
                if (f.length() > LOG_MAX_BYTES) {
                    // 体积失控的兼底：只留后半（一天真记满 8MB 的概率极低，但不能因此把模块卡住）
                    val keep = runCatching { f.readLines() }.getOrDefault(emptyList())
                    f.writeText(keep.drop(keep.size / 2).joinToString("\n") + "\n")
                }
                LogLine.append(f, line)
            }
        }
    }

    /** 今天的日志文件（文件名带日期，跨天自然开新页）。 */
    private fun dayLogFile(): java.io.File {
        val dir = java.io.File(appCtx.filesDir, "autoqqpet-logs").apply { if (!exists()) mkdirs() }
        return java.io.File(dir, "${Day.todayDate()}.log")
    }

    /**
     * 删掉超过保留期的日志文件（2026-10-16 起保留 `log_keep_days` 天，默认 3，含今天）。
     * 以前跨天就删昨天的 → 早上排查前一晚的停摆时日志已经没了。
     */
    private fun dropOlderLogs() {
        runCatching {
            val keep = logKeepDays()
            val today = Day.todayDate()
            java.io.File(appCtx.filesDir, "autoqqpet-logs").listFiles()?.forEach {
                if (LogRetention.shouldDelete(it.name, today, keep)) it.delete()
            }
        }
    }

    private fun logKeepDays(): Int = runCatching {
        val sp = appCtx.getSharedPreferences("autoqqpet_settings", android.content.Context.MODE_PRIVATE)
        io.github.juwanhwang.autoqqpet.store.SettingKeys.int(sp, io.github.juwanhwang.autoqqpet.store.SettingKeys.LOG_KEEP_DAYS)
    }.getOrDefault(3).coerceIn(1, 14)

    /** 某天的日志（诊断用；不存在为空）。 */
    fun eventsOf(date: java.time.LocalDate): List<String> = runCatching {
        java.io.File(java.io.File(appCtx.filesDir, "autoqqpet-logs"), "$date.log").readLines().filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    /** 当日全部日志（方法名保持原样，调用方不用改）。 */
    fun events(): List<String> =
        runCatching { dayLogFile().readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())

    /** 最近 n 行现场。 */
    fun recent(n: Int = 200): List<String> = events().takeLast(n.coerceIn(1, LOG_TAIL_MAX))

    /** 诊断包用：当日日志尾部（按字符数截，保证广播不致于撑爆 binder）。 */
    fun logTailChars(maxChars: Int = 120_000): String {
        val out = StringBuilder()
        var used = 0
        for (line in events().asReversed()) {
            if (used + line.length + 1 > maxChars) break
            out.insert(0, "$line\n")
            used += line.length + 1
        }
        return out.toString()
    }

    /** 今天记了多少行（设置页与诊断包头部用它报体量）。 */
    fun logLines(): Int = events().size

    /**
     * 当日“为什么这么决”的计数（键 = 动作/原因）。
     *
     * 日志文件已经是一整天了，但要回答“一整天到底为什么都在冒险”还得靠计数：
     * 翻两千行不如一句“ADVENTURE/rate 最高 ×137、STUDY ×3”。计数一天就几百字节，跟着其他当日数据一起清。
     */
    fun noteDecision(kind: String, cause: String) {
        if (cause.isBlank()) return
        rollDayIfNeeded()
        val key = "$kind/${cause.take(14)}"
        val m = decisionStats().toMutableMap()
        m[key] = (m[key] ?: 0) + 1
        prefs.edit().putString("dec_stats", m.entries.joinToString(";") { "${it.key}:${it.value}" }).apply()
    }

    /** 当日决策计数（已按次数降序）；诊断包与 `settings` 广播都打这个。 */
    fun decisionStats(): Map<String, Int> =
        (prefs.getString("dec_stats", "") ?: "")
            .split(';').mapNotNull { e ->
                val i = e.lastIndexOf(':')
                if (i <= 0) return@mapNotNull null
                e.substring(0, i) to (e.substring(i + 1).toIntOrNull() ?: 0)
            }.toMap()

    fun decisionStatsText(): String =
        decisionStats().entries.sortedByDescending { it.value }
            .joinToString(" ⋅ ") { "${it.key}×${it.value}" }
            .ifBlank { "尚无决策记录" }

    // ---- 被雇佣“该召回了”提醒的去重（存进磁盘，runner 重建/重启也不会重复提醒）----
    /** 已就哪条雇佣任务提醒过（空=没有）。 */
    fun recallNotifiedFor(): String = prefs.getString("recall_notified", "") ?: ""

    fun markRecallNotified(storyId: String) {
        prefs.edit().putString("recall_notified", storyId).apply()
    }

    // ---- 雇佣通知与任务的绑定（按天持久化，重启不复活；口径见 HireDetect）----
    /**
     * 已绑定的雇佣通知：通知身份（[HireDetect.noticeKey]）→ 它认过的 storyId。
     * 一条“雇佣了”通知一生只认一份工：确认时绑上，那份工结束/被换掉时没被认领的也绑到它身上作废，
     * 免得上一份工的通知落进下一份工的时间窗、把用户自己开的工误判成被雇佣（2026-10-23 真机）。
     */
    fun hireNoticeBinds(): Map<String, String> {
        rollDayIfNeeded()
        val raw = prefs.getString("hire_notice_binds", "") ?: ""
        if (raw.isEmpty()) return emptyMap()
        return raw.split(';').mapNotNull { p ->
            val i = p.indexOf('=')
            if (i <= 0) null else unescBind(p.substring(0, i)) to p.substring(i + 1)
        }.toMap()
    }

    /** 把一条雇佣通知绑到一份工上（已绑给同一份则不变；不会改绑给别人）。 */
    fun bindHireNotice(key: String, storyId: String) {
        if (key.isEmpty() || storyId.isEmpty()) return
        val cur = hireNoticeBinds()
        if (cur.containsKey(key)) return
        val next = cur + (key to storyId)
        prefs.edit().putString("hire_notice_binds",
            next.entries.joinToString(";") { "${escBind(it.key)}=${it.value}" }).apply()
    }

    /** 通知身份里带雇主昵称，可能含分隔符，落盘前转义。 */
    private fun escBind(s: String): String = s.replace("%", "%25").replace(";", "%3B").replace("=", "%3D")
    private fun unescBind(s: String): String = s.replace("%3D", "=").replace("%3B", ";").replace("%25", "%")

    /**
     * 记下已通过 0x994a 通知确认为“被好友雇佣”的 storyId（不按天清零，保留最近 40 条）。
     * QQ 的 0x994a 通知列表在用户打开互动/消息页（触发 0x994c 已读上报）或进程重启后会变空；
     * 持久化已确认的 storyId 后，同一趟被雇打工不会在后续复查/刷新中被退回成“未确认外部打工”，
     * 保证跨重启、跨午夜、已读通知后仍稳稳展示“被好友雇去打工了”并按时机自动召回。
     */
    fun markConfirmedHired(storyId: String, employer: String = "", employerUin: String = "") {
        if (storyId.isEmpty()) return
        val cur = (prefs.getString("confirmed_hired_ids", "") ?: "").split(',').filter { it.isNotEmpty() }
        val ed = prefs.edit()
        var dirty = false
        if (!cur.contains(storyId)) {
            val kept = (cur + storyId).takeLast(40)
            ed.putString("confirmed_hired_ids", kept.joinToString(","))
            dirty = true
        }
        val cleanEmp = employer.trim()
        if (cleanEmp.isNotEmpty()) {
            val map = LinkedHashMap<String, String>()
            (prefs.getString("confirmed_hired_employers", "") ?: "").split(';').forEach { pair ->
                val i = pair.indexOf('=')
                if (i > 0) map[unescBind(pair.substring(0, i))] = unescBind(pair.substring(i + 1))
            }
            if (map[storyId] != cleanEmp) {
                map.remove(storyId)
                map[storyId] = cleanEmp
                val encoded = map.entries.toList().takeLast(40)
                    .joinToString(";") { "${escBind(it.key)}=${escBind(it.value)}" }
                ed.putString("confirmed_hired_employers", encoded)
                dirty = true
            }
        }
        val cleanUin = normalizeUin(employerUin)
        if (cleanUin.isNotEmpty()) {
            val map = LinkedHashMap<String, String>()
            (prefs.getString("confirmed_hired_employer_uins", "") ?: "").split(';').forEach { pair ->
                val i = pair.indexOf('=')
                if (i > 0) map[unescBind(pair.substring(0, i))] = unescBind(pair.substring(i + 1))
            }
            if (map[storyId] != cleanUin) {
                map.remove(storyId)
                map[storyId] = cleanUin
                val encoded = map.entries.toList().takeLast(40)
                    .joinToString(";") { "${escBind(it.key)}=${escBind(it.value)}" }
                ed.putString("confirmed_hired_employer_uins", encoded)
                dirty = true
            }
        }
        if (dirty) ed.apply()
    }

    /** 这条 storyId 是否已确认为被好友雇佣的打工。 */
    fun isConfirmedHired(storyId: String): Boolean =
        storyId.isNotEmpty() && (prefs.getString("confirmed_hired_ids", "") ?: "").split(',').contains(storyId)

    /** 查已确认被雇打工的雇主昵称（持久化，0x994a 已读清空后仍可读到）。 */
    fun confirmedHiredEmployer(storyId: String): String {
        if (storyId.isEmpty()) return ""
        (prefs.getString("confirmed_hired_employers", "") ?: "").split(';').forEach { pair ->
            val i = pair.indexOf('=')
            if (i > 0 && unescBind(pair.substring(0, i)) == storyId) return unescBind(pair.substring(i + 1))
        }
        return ""
    }

    /** 查已确认被雇打工的雇主 QQ 号（持久化，供大号侧识别联动小号执行伙伴召回策略）。 */
    fun confirmedHiredEmployerUin(storyId: String): String {
        if (storyId.isEmpty()) return ""
        (prefs.getString("confirmed_hired_employer_uins", "") ?: "").split(';').forEach { pair ->
            val i = pair.indexOf('=')
            if (i > 0 && unescBind(pair.substring(0, i)) == storyId) return unescBind(pair.substring(i + 1))
        }
        return ""
    }

    // ---- “这条任务是不是本模块开的” ----
    /**
     * 记下我们亲自开起来的 storyId。
     * 为什么要记：真机 2026-10-11 发现被雇佣与自己开工在 STORY_STATUS 里长得一模一样
     * （都是 `6400_` 前缀 + `state=51`），唯一可靠的区分就是“这条是不是我们开的”，
     * 才能判断“当前在跑的任务是别人安排的”并提醒用户去召回。
     * 故意不按天清零（跨天的长任务仍算我们开的），只保留最近 60 条。
     */
    fun noteStarted(storyId: String) {
        if (storyId.isEmpty()) return
        val cur = prefs.getString("started_ids", "") ?: ""
        if (cur.split(',').contains(storyId)) return
        val kept = (cur.split(',').filter { it.isNotEmpty() } + storyId).takeLast(60)
        prefs.edit().putString("started_ids", kept.joinToString(",")).commit()
    }

    /** 这条 storyId 是否由本模块亲自开启（没记过则 false，包括 QQ 界面手动开的与被好友雇佣的）。 */
    fun isMine(storyId: String): Boolean =
        storyId.isNotEmpty() && (prefs.getString("started_ids", "") ?: "").split(',').contains(storyId)

    // ---- 今日收益：起始金币、金币曲线、实收奖励、雇佣支出（跨天随报告归档后清零）----

    /**
     * 每轮读到金币就记一笔：拆成三本独立账维护：
     *  - `gold.raw_start`：当天首次观测的真实起步余额，只写一次永不篡改（中途升级自动从 `gold.start` 迁移）；
     *  - `gold.ext_out`：今日累计场外/活动支出（非模块自身消费），无上限累加、绝不截断；
     *  - `gold.start`：求解器底线 `GoldBaseline.solverBaseline(rawStart, extOut)`，防止求解器把抽奖当亏损去回血。
     * 金币曲线记录剔除场外支出后的等效余额 `gold + extOut`（≥10 分钟或变动 ≥50 或检测到场外支出记点，最多 [CURVE_CAP] 个），
     * 避免大额活动/抽奖造成收益折线垂直跳水。观测后自家支出累计清零。
     * @return 本次判定的非模块场外支出额；0 = 本轮没有检测到场外支出。
     */
    fun noteGold(gold: Int, now: Long = System.currentTimeMillis()): Int = synchronized(jobUnlockLock) {
        rollDayIfNeeded()
        val ed = prefs.edit()
        // 解锁花费按账号消费一次。未观测的 A 号支出既不能抵扣 B 号余额，也不能被旧备份重复抵扣。
        val unlockCredit = jobUnlockOwner().takeIf { it.isNotEmpty() }?.let { owner ->
            val spent = unlockLong("spent", owner)
            val observed = unlockLong("observed", owner)
            if (spent > observed) ed.putLong(unlockKey("observed", owner), spent)
            (spent - observed).coerceAtLeast(0L)
        } ?: 0L
        var unexplained = 0
        val newExtOut: Int
        if (!prefs.contains("gold.start") && !prefs.contains("gold.raw_start")) {
            newExtOut = 0
            ed.putInt("gold.raw_start", gold)
            ed.putInt("gold.start", gold).putLong("gold.start.at", now)
            ed.putInt("gold.ext_out", 0)
            ed.putInt("gold.last", gold).putInt("gold.self", 0)
        } else if (!prefs.contains("gold.last")) {
            // 旧版存量只有基线、没有上次观测：迁移真实起步并从这轮起开始跟踪，本轮不判（没有可比的上一笔）
            val start = prefs.getInt("gold.start", gold)
            if (!prefs.contains("gold.raw_start")) ed.putInt("gold.raw_start", start)
            newExtOut = prefs.getInt("gold.ext_out", 0).coerceAtLeast(0)
            ed.putInt("gold.last", gold).putInt("gold.self", 0)
        } else {
            val start = prefs.getInt("gold.start", gold)
            val rawStart = if (prefs.contains("gold.raw_start")) {
                prefs.getInt("gold.raw_start", start)
            } else {
                ed.putInt("gold.raw_start", start)
                start
            }
            val prevExtOut = prefs.getInt("gold.ext_out", 0).coerceAtLeast(0)
            val r = GoldBaseline.adjusted(
                start = start,
                last = prefs.getInt("gold.last", gold),
                selfSpend = (prefs.getInt("gold.self", 0) + unlockCredit).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                observed = gold,
            )
            unexplained = r.unexplained
            newExtOut = prevExtOut + unexplained
            if (unexplained > 0) ed.putInt("gold.ext_out", newExtOut)
            val newSolverBase = GoldBaseline.solverBaseline(rawStart, newExtOut)
            if (newSolverBase != start) ed.putInt("gold.start", newSolverBase)
            ed.putInt("gold.last", gold).putInt("gold.self", 0)
        }
        val effectiveGold = (gold.toLong() + newExtOut.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val curve = goldCurve()
        val last = curve.lastOrNull()
        if (last == null || now / 1000 - last.first >= 600 || kotlin.math.abs(effectiveGold - last.second) >= 50 || unexplained > 0) {
            val kept = (curve + ((now / 1000) to effectiveGold)).takeLast(CURVE_CAP)
            ed.putString("gold_curve", kept.joinToString(";") { "${it.first}:${it.second}" })
        }
        ed.commit()
        unexplained
    }

    /**
     * 记一笔模块自己的金币支出（买补给、学费等，动作已发出并被受理后调）：
     * 下次 [noteGold] 先拿它解释余额下跌，不把模块自家花销误判成用户手动消费。
     */
    override fun noteModuleGoldSpend(amount: Int) {
        if (amount <= 0) return
        rollDayIfNeeded()
        prefs.edit().putInt("gold.self", prefs.getInt("gold.self", 0) + amount).apply()
    }

    /** 今日求解器金币底线（已扣减累计场外支出并保底 0）；-1=今天还没读到过。 */
    fun goldStart(): Int {
        rollDayIfNeeded()
        return prefs.getInt("gold.start", -1)
    }

    /** 今日真实起步金币（当天首次观测值，永不被场外支出篡改；旧版升级缺省时回退 [goldStart]）；-1=今天还没读到过。 */
    fun goldRawStart(): Int {
        rollDayIfNeeded()
        return rawGoldStartNoRoll()
    }

    /** 今日累计场外/活动支出（非模块消费，无上限累加、不计入今日亏损）。 */
    fun goldExternalOut(): Int {
        rollDayIfNeeded()
        return goldExternalOutNoRoll()
    }

    /** 今日真实金币净变化 = (当前余额 - 真实起步) + 累计场外支出；缺少有效起止数时返回 0。 */
    fun goldNetDelta(currentGold: Int): Int {
        rollDayIfNeeded()
        return GoldBaseline.netDelta(rawGoldStartNoRoll(), currentGold, goldExternalOutNoRoll())
    }

    private fun rawGoldStartNoRoll(): Int =
        if (prefs.contains("gold.raw_start")) prefs.getInt("gold.raw_start", -1) else prefs.getInt("gold.start", -1)

    private fun goldExternalOutNoRoll(): Int =
        prefs.getInt("gold.ext_out", 0).coerceAtLeast(0)

    private fun lastRealGoldNoRoll(extOut: Int): Int {
        val last = prefs.getInt("gold.last", -1)
        if (last >= 0) return last
        val curveLast = goldCurve().lastOrNull()?.second ?: return -1
        return (curveLast - extOut).coerceAtLeast(0)
    }

    /** 金币曲线：(epoch 秒, 金币)。 */
    fun goldCurve(): List<Pair<Long, Int>> =
        (prefs.getString("gold_curve", "") ?: "").split(';').mapNotNull {
            val kv = it.split(':')
            val t = kv.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val g = kv.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            t to g
        }

    /**
     * 场外实收累加进今日（名称 → 合计）：只给**没有台账行**的来源用（照顾好友的实收等）。
     * 任务结算的实收走 [attachRewards] 记到这趟自己的台账行上，不再进这本存量——
     * 否则同一笔会在存量与台账两处各记一遍（统一账本 2.1.13）。杂键在此再兜一层（见 Parsers.rewardNameOk）。
     */
    fun addRewards(rewards: List<Reward>) {
        val clean = rewards.filter { io.github.juwanhwang.autoqqpet.pet.parse.Parsers.rewardNameOk(it.name) }
        if (clean.isEmpty()) return
        rollDayIfNeeded()
        val m = parsePairs("rewards")
        clean.forEach { r -> m[r.name.take(10)] = (m[r.name.take(10)] ?: 0) + r.amount.toInt() }
        prefs.edit().putString("rewards", writePairs(m)).commit()
    }

    /** 今日实收 = 场外存量（照顾等）+ 台账各行「赏=」现算。两边来源不重叠，永远不会双计。 */
    fun rewards(): Map<String, Int> {
        rollDayIfNeeded()
        healRewardsFromLog()
        val m = parsePairs("rewards")
        for ((name, amt) in journalRewards()) m[name] = (m[name] ?: 0) + amt
        return m
    }

    /**
     * 向前兼容自愈（2026-10-19）：旧包的 [addRewards] 用 rewardNameOk 把脏名结算整条丢过——
     * 故事结算给的「工分 +」过不了校验，今天 3 份工、162 工分没进 rewards 记录；
     * 但当天日志的「🧾 结算记录」行里每笔的完整 rewards 都还在。按天只做一次对账合并
     * （见 [mergeLedgerRewards]）；写回后结果稳定、重复调用幂等，当天没有结算记录行时行为与原来一致。
     */
    private fun healRewardsFromLog() {
        if (prefs.getInt("rewards_healed_day", -1) == today()) return
        prefs.edit().putInt("rewards_healed_day", today()).apply()
        mergeLedgerRewards(events())
    }

    /**
     * 把一段日志里的结算记录 rewards 并进已存 rewards（自愈的实际动作，不查日界、可重复调用）：
     * ① 先把存量键整体过一遍归一折回本体、同名相加——旧包能存下「基础魅力」这类变体键
     * （它过得了旧校验），不折的话新口径汇总时会把它与台账补回值算成两遍；
     * 洗不过的键保留原样，宁可留着也不丢数据。
     * ② 再与日志汇总逐名取 max：已存值只会因整条丢弃而偏低、不会偏高；
     * PK、福袋等不走这条日志的来源只会让已存值更高，不会被日志汇总盖小。
     */
    private fun mergeLedgerRewards(lines: List<String>) {
        val stored = parsePairs("rewards")
        val folded = LinkedHashMap<String, Int>()
        for ((k, v) in stored) {
            val key = io.github.juwanhwang.autoqqpet.pet.parse.Parsers.cleanRewardName(k) ?: k
            folded[key] = (folded[key] ?: 0) + v
        }
        // 统一账本后：台账行已带实收（rewards() 另行现算合并），日志汇总再取大会把同一笔算两遍——
        // 今天已有台账实收时只做存量归一折回，不再并日志。
        // 多号隔离（2026-12-28 真机复盘）：日志文件跨账号共用，若已绑定独立账号且当天日志出现过切号记录，
        // 仅汇总属于本账号台账/已结算集合的 storyId，绝不把别的 QQ 号的实收串进当前账号！
        if (journalRewards().isEmpty()) {
            val multiAccountLog = activeAccountUin.isNotEmpty() && lines.any { it.contains("检测到 QQ 切换账号") }
            val scopedLines = if (multiAccountLog) {
                val ownIds = (ledgerIds() + (prefs.getString("settled", "") ?: "").split(',')).filter { it.isNotEmpty() }.toSet()
                if (ownIds.isEmpty()) emptyList()
                else lines.filter { line ->
                    val id = line.substringAfter("id=", "").substringBefore(' ').trim()
                    id.isNotEmpty() && id in ownIds
                }
            } else lines
            val sums = ledgerRewardSums(scopedLines)
            // 存量里没有的名字直接采用汇总（汇总可以是负数，如体力值净消耗，别拿 0 当缺省比掉）；已有的才取大
            for ((name, sum) in sums) {
                val cur = folded[name]
                if (cur == null || sum > cur) folded[name] = sum
            }
        }
        if (folded != stored) {
            prefs.edit().putString("rewards", writePairs(folded)).commit()
            PLog.i("DailyStore", "🧾 实收已按归一口径对账：存量折回本体并与结算记录取大，$folded")
        }
    }

    /** 记一次新雇佣（只记 `hire` 次数）：雇人打工不收费，没有支出金额可记（旧 `hire_spent` 从此恒为 0）。 */
    fun noteHire() {
        increment("hire")
    }

    /**
     * 一次性迁移（2.1.5）：w2 账（满档还原口径）刚启用时是空的，所有岗位在金币优先下按 0 估、
     * 池子刷干也只会闲着。把旧 w 账里已有 ≥2 个样本的岗位均值折成 1 个样本种进 w2 当底价——
     * 旧均值被疲劳折过、偏低，但不为零、岗位之间的高低顺序大体还在；之后真实结算按新口径
     * 入账，几趟就把种子冲淡。已有 w2 记录的岗位不覆盖；雇佣账（h 键）旧账里没有，不种。
     */
    private fun seedJobLearnFromLegacyIfNeeded() {
        if (prefs.getBoolean("w2_seeded", false)) return
        val m = learnedMap()
        var changed = false
        for ((k, v) in m.entries.toList()) {
            if (!k.startsWith("w") || k.startsWith("w2") || v[0] < 2) continue
            val nk = "w2" + k.substring(1)
            if (m.containsKey(nk)) continue
            m[nk] = longArrayOf(1, v[1] / v[0], v[2] / v[0])
            changed = true
        }
        val e = prefs.edit().putBoolean("w2_seeded", true)
        if (changed) e.putString("reward_avg", learnedText(m))
        e.apply()
    }

    /**
     * 同一目录项的历史实收（最多 64 项）：次数、金币合计、工分合计。
     * `w<sub>` **跨天保留**——岗位定价以目录本金为准，这里是目录没给价时的兜底与对账来源；
     * `a<名字>` **按天重开**（见 [rollDayIfNeeded] 的结算），冒险收益分活池/到顶两段，跨天混平均只会得到假期望。
     */
    fun learnReward(key: String, gold: Long, points: Long) {
        seedJobLearnFromLegacyIfNeeded()
        val m = learnedMap()
        val cur = m[key] ?: longArrayOf(0, 0, 0)
        m[key] = longArrayOf(cur[0] + 1, cur[1] + gold, cur[2] + points)
        prefs.edit().putString("reward_avg", learnedText(m)).apply()
    }

    private fun learnedText(m: Map<String, LongArray>): String =
        m.entries.toList().takeLast(64).joinToString(";") { "${it.key}:${it.value[0]}:${it.value[1]}:${it.value[2]}" }

    /**
     * 冒险金币判到顶时，把触发判定的连段 0 金币样本从该冒险的学习均值里回滚掉。
     * 那批样本是在「已到顶但还没判出来」的窗口里喂进去的，留着会把每趟期望往下拉；
     * 它们金币都是 0，只需把样本数减掉 [zeros]，合计不动。
     */
    fun rollbackAdventureZeros(durMin: Int, zeros: Int) {
        if (zeros <= 0) return
        val m = learnedMap()
        val key = "a$durMin"
        val cur = m[key] ?: return
        val n = cur[0] - zeros
        when {
            n > 0 -> m[key] = longArrayOf(n, cur[1], cur[2])
            cur[1] == 0L && cur[2] == 0L -> m.remove(key)
            else -> m[key] = longArrayOf(1, cur[1], cur[2])  // 只剩出过金的样本：计数至少留 1
        }
        prefs.edit().putString("reward_avg", learnedText(m)).apply()
    }

    /** 最近一个完整日里「池子还活着时」的冒险每趟实收金币（跨天时由 [rollDayIfNeeded] 结算存下）；没有为 null。 */
    fun advLiveEv(): Double? = prefs.getString("adv_ev_live", null)?.toDoubleOrNull()?.takeIf { it > 0 }

    /**
     * 冒险在求解器里的定价期望（按时长定位，冒险名可能随版本/等级变化、时长是固定结构）：
     * 今日同档时长的学习均值为正才用它；均值 ≤ 0 按「还没判」处理，回退昨天活池实收种子。
     * 均值恰好为 0 多半是几趟坏天气的 0 金币趟拉出来的——
     * 「没油水了」只认连续 30 趟无金币的到顶判定（见 AutoRunner.noteAdventureGold），
     * 不许学习均值提前宣布，更不许据此把冒险踢出计划。
     */
    fun adventureEvGold(durMin: Int): Double? =
        learnedGold("a$durMin")?.takeIf { it > 0 } ?: advLiveEv()

    /**
     * 冒险真实耗时记一笔（派发→结案的墙钟）：[completed] = 跑完并结算；
     * 被天色不对召回、结算被拒收尾的趟只记耗时不记完成（口径见 [AdvPace]）。
     * 按天分桶存 `adv_pace`、跨天保留最近几天——与 `a<名字>` 实收按天重开不同，
     * 耗时要的是滚动多日的真实节奏，不能只看当天。
     */
    fun noteAdventureTrip(name: String, elapsedMs: Long, completed: Boolean) {
        if (name.isBlank() || elapsedMs <= 0) return
        val updated = AdvPace.recorded(prefs.getString("adv_pace", null), name, today(), elapsedMs, completed)
        if (updated.isNotEmpty()) prefs.edit().putString("adv_pace", updated).apply()
    }

    /** 某冒险「每完成一趟的真实耗时（分钟）」，最近几天实测；样本不足为 null（求解器回退名义时长）。 */
    fun adventureTripMinutes(name: String): Double? =
        AdvPace.minutesPerCompletion(prefs.getString("adv_pace", null), name, today())

    /** 全部冒险的实测耗时表（求解器构造时一次取全表）。 */
    fun adventureTripMinutesByName(): Map<String, Double> =
        AdvPace.minutesByName(prefs.getString("adv_pace", null), today())

    /** 平均实收金币；样本 < [minSamples] 时返回 null（不拿一次的偶然值当规律）。 */
    fun learnedGold(key: String, minSamples: Int = 2): Double? {
        seedJobLearnFromLegacyIfNeeded()
        val v = learnedMap()[key] ?: return null
        return if (v[0] >= minSamples) v[1].toDouble() / v[0] else null
    }

    /** 平均实收工分；样本 < [minSamples] 时返回 null（口径与 [learnedGold] 一致）。 */
    fun learnedPoints(key: String, minSamples: Int = 2): Double? {
        seedJobLearnFromLegacyIfNeeded()
        val v = learnedMap()[key] ?: return null
        return if (v[0] >= minSamples) v[2].toDouble() / v[0] else null
    }

    /**
     * 记下今日所选好友在某职业各时长上的雇佣加成上限（挑人时从那位好友的目录现读）。
     * 求解器给「带雇佣的班次」定价 = 目录本金 + 这里的上限——两个数都是服务器标的，不估系数。
     * 按天存（rollDayIfNeeded 清），后记的覆盖先记的（当天换人就按新人的表算）。
     */
    fun noteBonusCaps(careerType: Long, capsByDuration: Map<Int, Int>) {
        if (careerType <= 0 || capsByDuration.isEmpty()) return
        rollDayIfNeeded()
        val m = bonusCapMap()
        capsByDuration.forEach { (dur, cap) -> if (cap >= 0) m["c${careerType}t$dur"] = cap }
        prefs.edit().putString("bonus_caps", m.entries.joinToString(";") { "${it.key}:${it.value}" }).apply()
    }

    /** 今日所选好友在该岗位上的雇佣加成上限；没记过为 null。 */
    fun bonusCap(careerType: Long, durationMin: Int): Int? = bonusCapMap()["c${careerType}t$durationMin"]

    private fun bonusCapMap(): LinkedHashMap<String, Int> {
        val m = LinkedHashMap<String, Int>()
        (prefs.getString("bonus_caps", "") ?: "").split(';').forEach {
            val f = it.split(':')
            if (f.size == 2) f[1].toIntOrNull()?.let { v -> m[f[0]] = v }
        }
        return m
    }

    fun learnedSummary(): String = learnedMap().entries.joinToString(" ") { (k, v) ->
        "$k×${v[0]}=金${if (v[0] > 0) v[1] / v[0] else 0}/分${if (v[0] > 0) v[2] / v[0] else 0}"
    }.ifBlank { "暂无" }

    private fun learnedMap(): LinkedHashMap<String, LongArray> {
        val m = LinkedHashMap<String, LongArray>()
        (prefs.getString("reward_avg", "") ?: "").split(';').forEach {
            val f = it.split(':')
            if (f.size == 4) m[f[0]] = longArrayOf(f[1].toLongOrNull() ?: 0, f[2].toLongOrNull() ?: 0, f[3].toLongOrNull() ?: 0)
        }
        return m
    }

    /** 当日计数整表（快照/报告用）。 */
    /** 记一次**完成**（结算/召回/提前结束），按 storyId 去重；见 [DoneLedger]。 */
    /**
     * 记一趟完成（统一账本 2.1.13）：不再单独维护 done 计数——完成数由 [counts] 从台账现算，
     * 这里只把完成事实落到这趟自己的台账行上（实际时长 + 「结」标，见 [attachOutcome]）。
     * 同一 storyId 重复调用幂等（行已是实际时长、已有「结」标）。种类认不出的不记（与旧口径一致）。
     */
    fun noteDone(storyId: String, tag: String, seconds: Long): Boolean {
        if (tag != "study" && tag != "work" && tag != "adventure") return false
        return attachOutcome(storyId, seconds)
    }

    /** 「今天」次数与时长的唯一口径：台账去重、只算已完成，自动排除被雇佣打工（见 [TodayTally]）。 */
    fun doneTally(now: Long = System.currentTimeMillis()): TodayTally.Tally {
        rollDayIfNeeded()
        return TodayTally.tally(
            ledger(),
            now,
            java.time.LocalDate.ofEpochDay(today().toLong()),
            confirmedHiredIds = confirmedHiredIdsSet(),
        )
    }

    fun counts(): Map<String, Int> {
        rollDayIfNeeded()
        val m = parseCounts()
        // 统一账本（2.1.13）：会话类计数全部从台账现算，存量同名键不再单独维护——
        // study/work/adventure = 今日已开工（被拒不算）；done_* = 今日已完成（与「今天」页同一口径）。
        m["study"] = journalStarted("study")
        m["work"] = journalStarted("work")
        m["adventure"] = journalStarted("adventure")
        val t = doneTally()
        m[DoneLedger.K_STUDY] = t.study
        m[DoneLedger.K_WORK] = t.work
        m[DoneLedger.K_ADV] = t.adventure
        m[DoneLedger.K_SW_SEC] = t.studyWorkSec
        m[DoneLedger.K_ADV_SEC] = t.adventureSec
        return m
    }

    /** 今日报告（未归档的实时版本），JSON 串。 */
    fun todayReport(currentGold: Int = -1): String = doneTally().let { t ->
        val extOut = goldExternalOut()
        val goldEnd = if (currentGold >= 0) currentGold else lastRealGoldNoRoll(extOut)
        DailyReport.build(
            day = today(), counts = t.into(counts()), studyWorkMin = t.studyWorkMin, adventureMin = t.adventureMin,
            goldStart = goldRawStart(), goldEnd = goldEnd,
            rewards = rewards(), decisions = decisionStats(),
            goldExternalOut = extOut,
        )
    }

    /** 最近一次归档的“昨日报告”（JSON 串，空=还没有）。 */
    fun lastReport(): String = prefs.getString("report_last", "") ?: ""

    /** 近 30 天归档战报历史（JSON 数组串，按日期降序）；旧版本首次升级自动把 report_last 补进数组。 */
    fun reportHistory(): String {
        val raw = prefs.getString("report_history", "") ?: ""
        if (raw.isNotBlank() && raw != "[]") return raw
        val last = lastReport()
        return if (last.isNotBlank()) DailyReport.appendHistory("[]", last) else "[]"
    }

    private fun archiveReport(day: Int) {
        // 归档前先按被归档那天的日志做一次实收对账（与 rewards() 同一套自愈）：
        // 免得白天没读过快照、丢掉的脏名工分就这么进了昨日报告。这里不走 rewards()——它会回调 rollDayIfNeeded 造成递归。
        mergeLedgerRewards(eventsOf(java.time.LocalDate.ofEpochDay(day.toLong())))
        // 昨日报告与「今天」同一口径：台账去重、只算已完成（归档时一天已过完，now 取无穷大 = 全部已结束；自动排除被雇佣时长）
        val t = TodayTally.tally(
            ledger(),
            Long.MAX_VALUE,
            java.time.LocalDate.ofEpochDay(day.toLong()),
            confirmedHiredIds = confirmedHiredIdsSet(),
        )
        // done_* 自统一账本起不再单独存（counts() 是现算覆盖，但它会回调 rollDay、归档中不能用）——在这里就地覆盖
        val yCounts = parseCounts()
        yCounts[DoneLedger.K_STUDY] = t.study; yCounts[DoneLedger.K_WORK] = t.work; yCounts[DoneLedger.K_ADV] = t.adventure
        yCounts[DoneLedger.K_SW_SEC] = t.studyWorkSec; yCounts[DoneLedger.K_ADV_SEC] = t.adventureSec
        // 实收 = 场外存量 + 昨日台账各行实收（与 rewards() 同一口径；此刻 ledger 还是昨天的行）
        val yRewards = parsePairs("rewards")
        for ((name, amt) in journalRewards()) yRewards[name] = (yRewards[name] ?: 0) + amt
        val rawStart = rawGoldStartNoRoll()
        val extOut = goldExternalOutNoRoll()
        val goldEnd = lastRealGoldNoRoll(extOut)
        val json = DailyReport.build(
            day = day, counts = t.into(yCounts), studyWorkMin = t.studyWorkMin, adventureMin = t.adventureMin,
            goldStart = rawStart, goldEnd = goldEnd,
            rewards = yRewards, decisions = decisionStats(),
            goldExternalOut = extOut,
        )
        val history = DailyReport.appendHistory(prefs.getString("report_history", "") ?: "", json)
        prefs.edit().putString("report_last", json).putString("report_history", history).apply()
        PLog.i("DailyStore", "📊 昨日报告已归档：${DailyReport.oneLine(json)}")
    }

    // ---- 待验证任务（启动后记录，下次 tick 校验是否真的在跑/到期）----
    /**
     * 记录刚启动的主任务。[sub]/[expected]/[name] 是开工时目录给的“预期”（打工=工分、学习=属性），
     * 到期后与 0x9874 结算明细的实收比对判疲劳（见 PayMonitor.settlementDrop）。
     */
    fun setPending(storyId: String, kind: String, expectedEndMillis: Long, durationMin: Int, sub: Long = 0, expected: Int = 0, name: String = "", durationSec: Long = 0, encourageTarget: Int = 0, dispatchedAtMs: Long = 0, career: Long = 0, fatigued: Boolean = false) {
        prefs.edit().putLong("pend.sec", durationSec).putLong("pend.at", dispatchedAtMs)
            .putString("pend.id", storyId).putString("pend.kind", kind)
            .putLong("pend.end", expectedEndMillis).putInt("pend.dur", durationMin)
            .putLong("pend.sub", sub).putInt("pend.exp", expected).putString("pend.name", name)
            .putLong("pend.career", career)
            .putBoolean("pend.fatigued", fatigued)
            .putInt("pend.retry", 0)
            // 自动鼓励记账（v2.1.2）：目标次数只由开工时写入（>0 才补发），已发次数/上次时刻随补发更新
            .putInt("pend.enc_target", encourageTarget).putInt("pend.enc_done", 0).putLong("pend.enc_at", 0L)
            .remove("pend.deducted_sec").remove("pend.hg_used")
            .putString("pend.weather", "")   // 新登记作废上一趟的天色检查记号（记号只由派出方在登记后按需挂）
            .remove("pend.weather.tries").remove("pend.weather.rtries").remove("pend.weather.next").remove("pend.weather.done")
            .commit()
    }

    // ---- 开工认领：发开工指令之前先记下（种类/目录名/发出时刻），与 pend.* 同处管理 ----
    /**
     * 记一条开工认领（覆盖上一条）。认领只有一条、一次性的：登记成功或服务器明确拒绝就清，
     * 只有“开工未确认”会把它留下，等状态读到任务时按 [io.github.juwanhwang.autoqqpet.optimizer.StartClaim] 的窗口领回。
     * 不按天清（与 pend.* 同口径）；过期由读取方懒清，窗口只有 10 分钟，残留无害。
     */
    fun noteStartClaim(kind: String, name: String, atMs: Long) {
        prefs.edit().putString("claim.kind", kind).putString("claim.name", name).putLong("claim.at", atMs).apply()
    }

    /** 当前认领：（种类 tag、目录名、发出时刻 ms）；没认领时时刻为 0。 */
    fun startClaim(): Triple<String, String, Long> = Triple(
        prefs.getString("claim.kind", "") ?: "",
        prefs.getString("claim.name", "") ?: "",
        prefs.getLong("claim.at", 0),
    )

    fun clearStartClaim() {
        if (!prefs.contains("claim.at")) return
        prefs.edit().remove("claim.kind").remove("claim.name").remove("claim.at").apply()
    }

    fun pendingId(): String = prefs.getString("pend.id", "") ?: ""
    fun pendingKind(): String = prefs.getString("pend.kind", "") ?: ""

    /** 本模块发出这趟任务的墙钟时刻（开工登记时由发出方带入；接手/外部任务为 0）。冒险耗时记账用。 */
    fun pendingDispatchedAt(): Long = prefs.getLong("pend.at", 0)
    fun pendingEnd(): Long = prefs.getLong("pend.end", 0)
    fun pendingDuration(): Int = prefs.getInt("pend.dur", 0)
    /** 待结算任务的总时长（秒）：优先用开工时记下的精确秒数，没有就按分钟换算。 */
    fun pendingDurationSec(): Long = prefs.getLong("pend.sec", 0L).takeIf { it > 0 } ?: pendingDuration() * 60L
    fun pendingSub(): Long = prefs.getLong("pend.sub", 0)
    /** 这趟打工所属职业（开工登记时带入；接手/非打工为 0）。定价按职业+时长记账用，编号会漂移、职业不会。 */
    fun pendingCareer(): Long = prefs.getLong("pend.career", 0)
    fun pendingExpected(): Int = prefs.getInt("pend.exp", 0)
    fun pendingName(): String = prefs.getString("pend.name", "") ?: ""
    /** 当前挂起任务已通过加速沙漏扣减的累计秒数（用于防误判提前召回与进度展示）。 */
    fun pendingDeductedSec(): Long = prefs.getLong("pend.deducted_sec", 0L).coerceAtLeast(0L)
    /** 当前挂起任务本趟已使用的沙漏个数（受 `hourglass_max_per_task` 约束）。 */
    fun pendingHourglassUsed(): Int = prefs.getInt("pend.hg_used", 0).coerceAtLeast(0)
    /** 当前挂起任务在开工时是否已被服务端标记为疲劳单（如 v2701 委托 `isFatigue == true`）。 */
    fun pendingFatigued(): Boolean = prefs.getBoolean("pend.fatigued", false)

    /** 加速沙漏生效后更新挂起任务的真实到期时刻与累计扣减秒数（绝不改标称总时长，避免误判早退）。 */
    fun updatePendingAcceleration(newEndMs: Long, deductedSec: Long, addedHourglassCount: Int = 0) {
        val ed = prefs.edit()
        if (newEndMs > 0L) ed.putLong("pend.end", newEndMs)
        val merged = maxOf(pendingDeductedSec(), deductedSec.coerceAtLeast(0L))
        ed.putLong("pend.deducted_sec", merged)
        if (addedHourglassCount > 0) {
            ed.putInt("pend.hg_used", pendingHourglassUsed() + addedHourglassCount)
        }
        ed.commit()
    }

    // —— 自动鼓励记账（与 pending 同生命周期；target=0 表示这一趟不补发，如冒险/手动任务）——
    fun pendingEncourageTarget(): Int = prefs.getInt("pend.enc_target", 0)
    fun pendingEncourageDone(): Int = prefs.getInt("pend.enc_done", 0)
    fun pendingEncourageAt(): Long = prefs.getLong("pend.enc_at", 0L)
    fun setPendingEncourageDone(n: Int) { prefs.edit().putInt("pend.enc_done", n.coerceAtLeast(0)).apply() }
    fun setPendingEncourageAt(ms: Long) { prefs.edit().putLong("pend.enc_at", ms).apply() }

    // —— 天色不对检查记号（与 pending 同生命周期）：查到有结论为止，节奏见 WeatherCheckPlan ——
    /** 挂上检查记号：派出自动冒险并登记后调用，[nextAtMs] 是第一次检查时刻；计数清零。 */
    fun armWeatherCheck(storyId: String, nextAtMs: Long) {
        prefs.edit().putString("pend.weather", storyId)
            .putInt("pend.weather.tries", 0).putInt("pend.weather.rtries", 0)
            .putLong("pend.weather.next", nextAtMs).apply()
    }
    /** 待检查的 storyId（空 = 这一趟不查或已判完）。 */
    fun weatherCheckFor(): String = prefs.getString("pend.weather", "") ?: ""
    /** 已读进度几次（没拿到结论的也算）。 */
    fun weatherCheckTries(): Int = prefs.getInt("pend.weather.tries", 0)
    /** 已试召回几次。 */
    fun weatherCheckRecallTries(): Int = prefs.getInt("pend.weather.rtries", 0)
    /** 下一次检查时刻（ms）；0 = 没排（旧版记号），按出发时刻推算第一次。 */
    fun weatherCheckNextAt(): Long = prefs.getLong("pend.weather.next", 0L)
    /** 记一次读进度尝试，并把下一次检查排到 [nextAtMs]。 */
    fun noteWeatherReadTry(nextAtMs: Long) {
        prefs.edit().putInt("pend.weather.tries", weatherCheckTries() + 1)
            .putLong("pend.weather.next", nextAtMs).apply()
    }
    /** 记一次召回尝试，并把下一次重试排到 [nextAtMs]。 */
    fun noteWeatherRecallTry(nextAtMs: Long) {
        prefs.edit().putInt("pend.weather.rtries", weatherCheckRecallTries() + 1)
            .putLong("pend.weather.next", nextAtMs).apply()
    }
    /** 已判完的 storyId（有结论/试满放弃/召回成功都记）：判完的不再接手、不再查。 */
    fun weatherCheckDoneFor(): String = prefs.getString("pend.weather.done", "") ?: ""
    /** 结案：摘记号并记下已判完的是哪一趟（同一趟之后不再查）。 */
    fun finishWeatherCheck(storyId: String) {
        prefs.edit().remove("pend.weather").remove("pend.weather.tries")
            .remove("pend.weather.rtries").remove("pend.weather.next")
            .putString("pend.weather.done", storyId).apply()
    }
    // —— 均衡学习轮转指针（跨天保留，不随日账本清）：下一次轮到的属性序号，顺序见 StudyRotation ——
    /** 下一次轮到的属性序号（0 起）。 */
    fun studyRotationNext(): Int = prefs.getInt("study.rot", 0)
    /** 记下下一次轮到的属性序号。 */
    fun setStudyRotationNext(i: Int) { prefs.edit().putInt("study.rot", i).apply() }

    /** 摘掉记号（不留已判完记录）：开关关掉时用，别让旧记号在重开后诈尸。 */
    fun clearWeatherCheck() {
        if (prefs.contains("pend.weather")) prefs.edit().remove("pend.weather")
            .remove("pend.weather.tries").remove("pend.weather.rtries").remove("pend.weather.next").apply()
    }

    fun clearPending() {
        prefs.edit().remove("pend.id").remove("pend.kind").remove("pend.end").remove("pend.dur").remove("pend.retry").remove("pend.at")
            .remove("pend.sub").remove("pend.exp").remove("pend.name").remove("pend.deducted_sec").remove("pend.hg_used").remove("pend.fatigued")
            .remove("pend.enc_target").remove("pend.enc_done").remove("pend.enc_at").remove("pend.weather")
            .remove("pend.weather.tries").remove("pend.weather.rtries").remove("pend.weather.next").remove("pend.weather.done").commit()
    }

    /** 结算实收低于预期的档位（当日有效）：与目录峰值比较一起构成 penalizedSubs。 */
    fun markSettleDrop(sub: Long) {
        if (sub <= 0) return
        rollDayIfNeeded()
        val cur = settleDrops() + sub
        prefs.edit().putString("settle_drop", cur.joinToString(",")).apply()
    }

    fun settleDrops(): Set<Long> {
        rollDayIfNeeded()
        return (prefs.getString("settle_drop", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }.toSet()
    }

    /** 启动失败重试计数（有界）。 */
    fun bumpPendingRetry(): Int {
        val n = (prefs.getInt("pend.retry", 0)) + 1
        prefs.edit().putInt("pend.retry", n).apply()
        return n
    }

    // ---- 职业树自动解锁持久化（pending 与最近结果跨天保留；当日花费/次数/尝试跨天清零）----

    override fun jobUnlockOwner(): String =
        runCatching { unlockOwner().trim() }.getOrDefault("").takeUnless { it == "0" }.orEmpty()

    /** 空 owner 只在读旧版匿名数据时传入，绝不能作为新请求的归属。 */
    private fun unlockKey(field: String, owner: String): String =
        UNLOCK_PREFIX + field + if (owner.isBlank()) "" else ":$owner"

    private fun unlockLong(field: String, owner: String): Long =
        (prefs.all[unlockKey(field, owner)]?.toString()?.toLongOrNull() ?: 0L).coerceAtLeast(0L)

    private fun requests(owner: String): JSONObject = JobUnlockBackup.requests(prefs.getString(unlockKey("pending", owner), null))

    private fun pending(item: JSONObject?): PendingUnlock? {
        if (item == null || item.optBoolean("closed") || item.optLong("at") <= 0) return null
        return PendingUnlock(item.optLong("at"), item.optLong("cost").coerceAtLeast(0L), item.optString("name"))
    }

    private fun pendingFor(owner: String): Map<String, PendingUnlock> {
        val all = requests(owner)
        val out = LinkedHashMap<String, PendingUnlock>()
        all.keys().forEach { key -> pending(all.optJSONObject(key))?.let { out[key] = it } }
        return out
    }

    private fun mergeUnlockBackup(obj: JSONObject, ed: SharedPreferences.Editor, includeToday: Boolean) {
        val merged = JSONObject(prefs.all.filterKeys { it.startsWith(UNLOCK_PREFIX) })
        JobUnlockBackup.mergeInto(merged, obj, includeToday)
        merged.keys().forEach { k ->
            when (val value = merged.get(k)) {
                is String -> ed.putString(k, value)
                is Long -> ed.putLong(k, value)
                is Int -> ed.putInt(k, value)
            }
        }
    }

    override fun unassignedUnlocks(): UnassignedUnlocks = synchronized(jobUnlockLock) {
        rollDayIfNeeded()
        UnassignedUnlocks(unlockLong("spent", ""), parsePairs("job_unlock_attempts"), pendingFor(""))
    }

    override fun jobUnlockPending(): Map<String, PendingUnlock> = synchronized(jobUnlockLock) {
        val owner = jobUnlockOwner()
        if (owner.isEmpty()) emptyMap() else pendingFor(owner)
    }

    private fun PendingUnlock.asJson(): JSONObject = JSONObject().put("at", atMs)
        .put("cost", cost.coerceAtLeast(0L)).put("name", name)

    /** 涉及真实扣费，先同步落盘再强制上交，不等待普通计数的 50 秒防抖。 */
    private fun persistUnlock(ed: SharedPreferences.Editor): Boolean {
        val saved = ed.commit()
        syncUpNow()
        return saved
    }

    override fun beginJobUnlock(owner: String, nodeKey: String, request: PendingUnlock): Boolean =
        synchronized(jobUnlockLock) {
            if (owner.isEmpty() || owner != jobUnlockOwner() || nodeKey.isBlank()) return false
            rollDayIfNeeded()
            val all = requests(owner)
            val previous = all.optJSONObject(nodeKey)
            if (pending(previous) != null || request.atMs <= (previous?.optLong("at") ?: 0L)) return false
            val key = unlockKey("attempts", owner)
            val attempts = parsePairs(key)
            attempts[nodeKey] = (attempts[nodeKey] ?: 0) + 1
            persistUnlock(prefs.edit().putString(key, writePairs(attempts))
                .putString(unlockKey("pending", owner), all.put(nodeKey, request.asJson()).toString()))
        }

    override fun finishJobUnlock(
        owner: String, nodeKey: String, request: PendingUnlock, text: String?, atMs: Long,
    ): Boolean = synchronized(jobUnlockLock) {
        if (owner.isEmpty() || owner != jobUnlockOwner()) return false
        rollDayIfNeeded()
        val all = requests(owner)
        if (pending(all.optJSONObject(nodeKey)) != request) return false
        all.put(nodeKey, JSONObject().put("at", request.atMs).put("closed", true))
        val ed = prefs.edit().putString(unlockKey("pending", owner), all.toString())
        if (text != null) {
            addUnlockSpend(ed, owner, request.cost)
            ed.putString(unlockKey("last_text", owner), text).putLong(unlockKey("last_at", owner), atMs)
        }
        persistUnlock(ed)
    }

    override fun putJobUnlockPending(nodeKey: String, atMs: Long, cost: Long, name: String) {
        synchronized(jobUnlockLock) {
            val owner = jobUnlockOwner()
            if (nodeKey.isBlank() || owner.isEmpty()) return
            val all = requests(owner)
            if (atMs <= (all.optJSONObject(nodeKey)?.optLong("at") ?: 0L)) return
            all.put(nodeKey, PendingUnlock(atMs, cost, name).asJson())
            persistUnlock(prefs.edit().putString(unlockKey("pending", owner), all.toString()))
        }
    }

    fun putJobUnlockPending(nodeKey: String, pending: PendingUnlock) {
        putJobUnlockPending(nodeKey, pending.atMs, pending.cost, pending.name)
    }

    override fun removeJobUnlockPending(nodeKey: String) {
        synchronized(jobUnlockLock) {
            val owner = jobUnlockOwner()
            if (owner.isEmpty()) return
            val request = pendingFor(owner)[nodeKey] ?: return
            finishJobUnlock(owner, nodeKey, request, null, System.currentTimeMillis())
        }
    }

    private fun currentUnlockLong(field: String): Long = synchronized(jobUnlockLock) {
        rollDayIfNeeded()
        jobUnlockOwner().takeIf { it.isNotEmpty() }?.let { unlockLong(field, it) } ?: 0L
    }

    override fun jobUnlockSpentToday(): Long = currentUnlockLong("spent")

    override fun jobUnlockCountToday(): Int = currentUnlockLong("count").toInt()

    private fun addUnlockSpend(ed: SharedPreferences.Editor, owner: String, cost: Long) {
        ed.putLong(unlockKey("spent", owner), unlockLong("spent", owner) + cost.coerceAtLeast(0L))
            .putInt(unlockKey("count", owner), unlockLong("count", owner).toInt() + 1)
    }

    override fun addJobUnlockSpend(cost: Long) {
        synchronized(jobUnlockLock) {
            val owner = jobUnlockOwner()
            if (owner.isEmpty()) return
            rollDayIfNeeded()
            val ed = prefs.edit()
            addUnlockSpend(ed, owner, cost)
            persistUnlock(ed)
        }
    }

    override fun jobUnlockAttemptsToday(nodeKey: String): Int = synchronized(jobUnlockLock) {
        val owner = jobUnlockOwner()
        if (owner.isEmpty() || nodeKey.isBlank()) return 0
        rollDayIfNeeded()
        parsePairs(unlockKey("attempts", owner))[nodeKey] ?: 0
    }

    override fun incJobUnlockAttempt(nodeKey: String): Int = synchronized(jobUnlockLock) {
        val owner = jobUnlockOwner()
        if (owner.isEmpty() || nodeKey.isBlank()) return 0
        rollDayIfNeeded()
        val key = unlockKey("attempts", owner)
        val map = parsePairs(key)
        val next = (map[nodeKey] ?: 0) + 1
        map[nodeKey] = next
        persistUnlock(prefs.edit().putString(key, writePairs(map)))
        next
    }

    override fun lastJobUnlockText(): String {
        val owner = jobUnlockOwner()
        if (owner.isEmpty()) return ""
        return prefs.getString(unlockKey("last_text", owner), "").orEmpty()
    }

    override fun lastJobUnlockAt(): Long = currentUnlockLong("last_at")

    override fun noteLastJobUnlock(text: String, atMs: Long) {
        synchronized(jobUnlockLock) {
            val owner = jobUnlockOwner()
            if (owner.isEmpty()) return
            persistUnlock(prefs.edit().putString(unlockKey("last_text", owner), text)
                .putLong(unlockKey("last_at", owner), atMs))
        }
    }

    /**
     * 跨天记录曾经观察到自动恢复倒计时的加速沙漏 `(familyId, itemId)`：
     * QQ 9.3.95 满仓停止恢复时会把 `f6.f1(hasRecover)` 置为 `false`、`f6.f2` 置为 `0`，
     * 记忆该 SKU 属于可恢复型沙漏，确保「防满仓溢出」在满仓时稳定触发 1 颗重启恢复倒计时。
     */
    fun noteRecoverableHourglass(familyId: Long, itemId: Long) {
        if (itemId <= 0L) return
        val token = "${familyId.coerceAtLeast(0L)}:$itemId"
        val cur = prefs.getString("hg_recoverable_skus", "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        if (cur.add(token)) {
            prefs.edit().putString("hg_recoverable_skus", cur.joinToString(",")).apply()
        }
    }

    fun knownRecoverableHourglasses(): Set<Pair<Long, Long>> {
        val raw = prefs.getString("hg_recoverable_skus", "").orEmpty()
        if (raw.isBlank()) return emptySet()
        val out = LinkedHashSet<Pair<Long, Long>>()
        for (part in raw.split(',')) {
            val idx = part.indexOf(':')
            if (idx <= 0) continue
            val fam = part.substring(0, idx).trim().toLongOrNull() ?: continue
            val id = part.substring(idx + 1).trim().toLongOrNull() ?: continue
            if (id > 0L) out += fam to id
        }
        return out
    }

    /** `full_45` 策略当前尚未用完的整批沙漏余量（按账号隔离、跨重启保留；`0` 表示未在续批中）。 */
    fun hourglassFullBatchRemaining(): Int = prefs.getInt("hg_full_batch_rem", 0).coerceAtLeast(0)

    fun setHourglassFullBatchRemaining(remaining: Int) {
        val clamped = remaining.coerceAtLeast(0)
        val cur = prefs.getInt("hg_full_batch_rem", 0)
        if (cur == clamped) return
        val ed = prefs.edit()
        if (clamped <= 0) ed.remove("hg_full_batch_rem") else ed.putInt("hg_full_batch_rem", clamped)
        ed.commit()
    }

    fun clearHourglassFullBatchRemaining() {
        setHourglassFullBatchRemaining(0)
    }
}

package io.github.juwanhwang.autoqqpet.pet

import android.content.Context
import io.github.juwanhwang.autoqqpet.log.PLog

/**
 * 好友互动名单策略（仿 Sesame-M AutoBlackListMap 思路）：
 *  - 名单统一成「一份名单 + 黑/白模式」：黑名单模式＝名单里的人排除，白名单模式＝只认名单里的人，
 *    名单为空时两种模式都不限。三处各一份：互动名单、雇佣名单（默认白名单模式）、火花名单（默认黑名单模式）；
 *  - 自动拉黑：连续失败达阈值自动拉黑 N 天，超期自动解禁重试（仅记模块自动拉黑的）；不占模式、恒排除；
 *  - 福袋只看互动名单的黑名单口径（白名单模式不限制福袋，沿用旧行为）；
 *  - 每日上限：好友互动是风控敏感项（参考 copilot #19 封号教训），对每类动作设每日硬上限。
 *
 * 持久化在 QQ 进程内 SharedPreferences("autoqqpet_friends")，后续设置页通过广播读写。
 */
class FriendPolicy(context: Context) {

    private val prefs = io.github.juwanhwang.autoqqpet.store.SafeSharedPreferences.open(context, "autoqqpet_friends")

    companion object {
        private const val TAG = "FriendPolicy"
        private const val AUTO_BLACK_DAYS = 3          // 自动拉黑持续天数
        private const val FAIL_THRESHOLD = 3           // 连续失败多少次触发自动拉黑
        const val DAY_CAP_PK = 10                       // 每日 PK 上限（保守）
        const val DAY_CAP_VISIT = 20                    // 每日访问上限
        const val DAY_CAP_POKE = 20                     // 每日踩踩上限
        /** 旧版“每天踩”白名单：2026-10-15 起废弃（默认踩所有好友），迁移时删除。 */
        const val KEY_SPARK_WL = "spark_wl"
        const val KEY_SPARK_SCHEMA = "spark_schema"
        const val SPARK_SCHEMA = 2
        /** 今天踩失败（被拒、非重复）而跳过的人：`日号;uin;uin…`。 */
        const val KEY_SPARK_SKIP = "spark_skip"
        /** 今天已摸过（0x96a6）的好友：同样按日号存，跨天自动失效。 */
        const val KEY_PAT_DONE = "pat_done"
        /** 上次踩过的日号：`uin:日号,…`（排序“上次互动”用，最多留 3000 人）。 */
        const val KEY_SPARK_LAST = "spark_last"
        /** 失败退避：`下次允许的毫秒;连续失败次数`。 */
        const val KEY_SPARK_BACKOFF = "spark_backoff"
        /** 今日好友福袋已触发服务端开袋上限：`日号`（按账号隔离，跨天自动失效）。 */
        const val KEY_COINBAG_FRIEND_CAPPED = "coinbag_friend_capped"
        /** 今日自家福袋也已触发服务端开袋上限：`日号`（按账号隔离，跨天自动失效）。 */
        const val KEY_COINBAG_OWN_CAPPED = "coinbag_own_capped"
        /** 福袋风控/频控/瞬态连续失败退避：`日号;下次允许ms;连续次数`（按账号隔离，跨天自动失效）。 */
        const val KEY_COINBAG_BACKOFF = "coinbag_backoff"
        const val KEY_ROSTER_AT = "roster_at"
        /** 全量好友名册（maxPages=200，覆盖上千好友）最近一次拉取时间戳，防止 20 页短池把 200+ 好友截断。 */
        const val KEY_ROSTER_FULL_AT = "roster_full_at"
        const val KEY_SPARK_BL = "spark_bl"
        const val KEY_SPARK_POKED = "spark_poked"
        const val KEY_SPARK_SELF_UIN = "spark_self_uin"
        const val KEY_SPARKS = "sparks"
        const val KEY_SPARKS_AT = "sparks_at"
        const val KEY_HIRE_ACTIVE = "hire.active"
        /** 雇佣名单的 prefs 键（csv uin）。 */
        const val KEY_HIRE_LIST = "hire_list"
        /** 名单模式值：白名单（只认名单内）/ 黑名单（排除名单内）。 */
        const val MODE_WL = "wl"
        const val MODE_BL = "bl"
        const val KEY_FRIEND_LIST = "friend_list"
        const val KEY_FRIEND_LIST_MODE = "friend_list_mode"
        const val KEY_PK_LIST = "pk_list"
        const val KEY_PK_LIST_MODE = "pk_list_mode"
        const val KEY_CARE_LIST = "care_list"
        const val KEY_CARE_LIST_MODE = "care_list_mode"
        const val KEY_COINBAG_LIST = "coinbag_list"
        const val KEY_COINBAG_LIST_MODE = "coinbag_list_mode"
        const val KEY_HIRE_LIST_MODE = "hire_list_mode"
        const val KEY_SPARK_LIST_MODE = "spark_list_mode"

        /** 名单放行（纯函数，可单测）：名单为空恒放行；白名单模式只放行名单内，黑名单模式只放行名单外。 */
        fun listAllows(mode: String, list: Set<String>, uin: String): Boolean =
            list.isEmpty() || if (mode == MODE_BL) uin !in list else uin in list

        /**
         * 旧互动双名单（whitelist/blacklist）→ 合并名单 + 模式（纯函数，可单测，幂等：已迁过返回空）。
         * 白名单非空的老口径是“只认白名单、黑名单再排除”→ 白名单模式、名单取差集；
         * 白名单为空 → 黑名单模式、名单取原黑名单。返回值里 null = 删除该键。
         */
        fun friendListMigration(all: Map<String, *>): Map<String, String?> {
            if (all.containsKey(KEY_FRIEND_LIST_MODE)) return emptyMap()
            fun old(key: String): Set<String> =
                (all[key] as? String)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
            val wl = old("whitelist"); val bl = old("blacklist")
            return if (wl.isNotEmpty()) mapOf(
                KEY_FRIEND_LIST to (wl - bl).joinToString(","), KEY_FRIEND_LIST_MODE to MODE_WL,
                "whitelist" to null, "blacklist" to null,
            ) else mapOf(
                KEY_FRIEND_LIST to bl.joinToString(","), KEY_FRIEND_LIST_MODE to MODE_BL,
                "whitelist" to null, "blacklist" to null,
            )
        }

        /**
         * 旧统一互动名单（friend_list / friend_list_mode）→ 拆分独立 PK 名单与照顾名单（纯函数、幂等）。
         * 若两端都已初始化则跳过；未初始化的一端自动继承原互动名单，保证升级零丢失。
         */
        fun splitPkCareMigration(all: Map<String, *>): Map<String, String> {
            val hasPk = all.containsKey(KEY_PK_LIST_MODE)
            val hasCare = all.containsKey(KEY_CARE_LIST_MODE)
            if (hasPk && hasCare) return emptyMap()
            val legacyList = (all[KEY_FRIEND_LIST] as? String).orEmpty()
            val legacyMode = (all[KEY_FRIEND_LIST_MODE] as? String)
                ?.takeIf { it == MODE_WL || it == MODE_BL } ?: MODE_BL
            val out = LinkedHashMap<String, String>()
            if (!hasPk) {
                out[KEY_PK_LIST] = legacyList
                out[KEY_PK_LIST_MODE] = legacyMode
            }
            if (!hasCare) {
                out[KEY_CARE_LIST] = legacyList
                out[KEY_CARE_LIST_MODE] = legacyMode
            }
            return out
        }

        /** 与 [rememberSparks] 同一编码；界面进程也用它解主存副本。 */
        fun encodeSparks(items: List<SparkEntry>): String = items.joinToString("~") {
            listOf(
                it.uin,
                it.nick.replace("⋄", "").replace("~", "").ifBlank { it.uin },
                it.stage.code,
                it.days,
                it.gapDays,
                if (it.pokedToday) 1 else 0,
                it.petId.replace("⋄", "").replace("~", ""),
            ).joinToString("⋄")
        }

        fun decodeSparks(text: String): List<SparkEntry> = text.split("~").mapNotNull {
            val f = it.split("⋄")
            if (f.size < 6 || f[0].isEmpty()) null
            else SparkEntry(
                f[0], f[1], f.getOrNull(6).orEmpty(),
                SparkStage.of(f[2].toLongOrNull() ?: 0),
                f[3].toIntOrNull() ?: 0,
                f[4].toIntOrNull() ?: -1,
                f[5] == "1",
            )
        }
    }

    /** 与 DailyStore 同一口径的本地“今天”；旧数据存的是 UTC 日号，会自动被判为过期而归零。 */
    private fun today(): Int = Day.today()

    // ---- 名单读写（旧互动名单保留兼容；PK 名单 / 照顾名单 / 雇佣名单各自完全独立） ----
    fun friendList(): Set<String> = csv(prefs.getString(KEY_FRIEND_LIST, "") ?: "")
    fun friendListMode(): String =
        prefs.getString(KEY_FRIEND_LIST_MODE, "")?.takeIf { it == MODE_WL || it == MODE_BL } ?: MODE_BL
    fun setFriendList(uins: Collection<String>) { prefs.edit().putString(KEY_FRIEND_LIST, uins.joinToString(",")).apply(); syncUp() }
    fun setFriendListMode(mode: String) {
        if (mode != MODE_WL && mode != MODE_BL) return
        prefs.edit().putString(KEY_FRIEND_LIST_MODE, mode).apply(); syncUp()
    }

    /** PK 名单（默认黑名单模式；未迁移前无缝回退旧 friend_list）。 */
    fun pkList(): Set<String> =
        if (prefs.contains(KEY_PK_LIST_MODE) || prefs.contains(KEY_PK_LIST)) csv(prefs.getString(KEY_PK_LIST, "") ?: "")
        else friendList()
    fun pkListMode(): String =
        if (prefs.contains(KEY_PK_LIST_MODE)) {
            prefs.getString(KEY_PK_LIST_MODE, "")?.takeIf { it == MODE_WL || it == MODE_BL } ?: MODE_BL
        } else friendListMode()
    fun setPkList(uins: Collection<String>) {
        val ed = prefs.edit().putString(KEY_PK_LIST, uins.joinToString(","))
        if (!prefs.contains(KEY_PK_LIST_MODE)) ed.putString(KEY_PK_LIST_MODE, pkListMode())
        ed.apply(); syncUp()
    }
    fun setPkListMode(mode: String) {
        if (mode != MODE_WL && mode != MODE_BL) return
        val ed = prefs.edit().putString(KEY_PK_LIST_MODE, mode)
        if (!prefs.contains(KEY_PK_LIST)) ed.putString(KEY_PK_LIST, pkList().joinToString(","))
        ed.apply(); syncUp()
    }

    /** PK 名单是否处于“白名单模式且已指定至少 1 位好友”状态（空白名单语义为不限所有人，仍需受战力上限约束）。 */
    fun isPkDesignatedWhitelist(): Boolean = pkListMode() == MODE_WL && pkList().isNotEmpty()

    /** 照顾名单（默认黑名单模式；未迁移前无缝回退旧 friend_list）。 */
    fun careList(): Set<String> =
        if (prefs.contains(KEY_CARE_LIST_MODE) || prefs.contains(KEY_CARE_LIST)) csv(prefs.getString(KEY_CARE_LIST, "") ?: "")
        else friendList()
    fun careListMode(): String =
        if (prefs.contains(KEY_CARE_LIST_MODE)) {
            prefs.getString(KEY_CARE_LIST_MODE, "")?.takeIf { it == MODE_WL || it == MODE_BL } ?: MODE_BL
        } else friendListMode()
    fun setCareList(uins: Collection<String>) {
        val ed = prefs.edit().putString(KEY_CARE_LIST, uins.joinToString(","))
        if (!prefs.contains(KEY_CARE_LIST_MODE)) ed.putString(KEY_CARE_LIST_MODE, careListMode())
        ed.apply(); syncUp()
    }
    fun setCareListMode(mode: String) {
        if (mode != MODE_WL && mode != MODE_BL) return
        val ed = prefs.edit().putString(KEY_CARE_LIST_MODE, mode)
        if (!prefs.contains(KEY_CARE_LIST)) ed.putString(KEY_CARE_LIST, careList().joinToString(","))
        ed.apply(); syncUp()
    }

    /**
     * PK 输了把对方排除出 PK 名单（绝不连累照顾与雇佣）：黑名单模式加进 PK 名单，白名单模式从 PK 名单移除。
     * @return "bl" 加进 PK 名单 / "wl" 移出 PK 名单 / "" 本来就不在 PK 范围内、没动。
     */
    fun excludeForPkLoss(uin: String): String {
        if (uin.isEmpty()) return ""
        return if (pkListMode() == MODE_BL) {
            if (uin in pkList()) "" else { setPkList(pkList() + uin); "bl" }
        } else {
            if (uin in pkList()) { setPkList(pkList() - uin); "wl" } else ""
        }
    }

    /** 好友福袋名单（完全独立，默认黑名单空=不限；白名单非空=只抢名单内，黑名单非空=不抢名单内）。 */
    fun coinBagList(): Set<String> = csv(prefs.getString(KEY_COINBAG_LIST, "") ?: "")
    fun coinBagListMode(): String =
        prefs.getString(KEY_COINBAG_LIST_MODE, "")?.takeIf { it == MODE_WL || it == MODE_BL } ?: MODE_BL
    fun setCoinBagList(uins: Collection<String>) {
        val ed = prefs.edit().putString(KEY_COINBAG_LIST, uins.joinToString(","))
        if (!prefs.contains(KEY_COINBAG_LIST_MODE)) ed.putString(KEY_COINBAG_LIST_MODE, coinBagListMode())
        ed.apply(); syncUp()
    }
    fun setCoinBagListMode(mode: String) {
        if (mode != MODE_WL && mode != MODE_BL) return
        val ed = prefs.edit().putString(KEY_COINBAG_LIST_MODE, mode)
        if (!prefs.contains(KEY_COINBAG_LIST)) ed.putString(KEY_COINBAG_LIST, coinBagList().joinToString(","))
        ed.apply(); syncUp()
    }

    /** 福袋排除口径：按独立好友福袋白/黑名单与连续失败自动拉黑判定，不受 PK/照顾/雇佣名单牵连。 */
    fun bagBlocked(uin: String): Boolean =
        isAutoBlacklisted(uin) || !listAllows(coinBagListMode(), coinBagList(), uin)

    /** 互动名单迁移（幂等：先迁旧 wl/bl → friend_list，再拆分为独立 pk_list / care_list）。@return 改动键数。 */
    fun migrateFriendLists(): Int {
        var total = 0
        val legacy = friendListMigration(prefs.all)
        if (legacy.isNotEmpty()) {
            val ed = prefs.edit()
            legacy.forEach { (k, v) -> if (v == null) ed.remove(k) else ed.putString(k, v) }
            ed.apply()
            total += legacy.size
        }
        val split = splitPkCareMigration(prefs.all)
        if (split.isNotEmpty()) {
            val ed = prefs.edit()
            split.forEach { (k, v) -> ed.putString(k, v) }
            ed.apply()
            total += split.size
        }
        if (total > 0) syncUp()
        return total
    }

    /** 雇佣名单：白名单模式（默认）非空时只在名单内挑，黑名单模式排除名单内（名单内仍按现有口径排序）；为空 = 不限制。 */
    fun hireList(): Set<String> = csv(prefs.getString(KEY_HIRE_LIST, "") ?: "")
    fun hireListMode(): String =
        prefs.getString(KEY_HIRE_LIST_MODE, "")?.takeIf { it == MODE_WL || it == MODE_BL } ?: MODE_WL
    fun setHireList(uins: Collection<String>) { prefs.edit().putString(KEY_HIRE_LIST, uins.joinToString(",")).apply(); syncUp() }
    fun setHireListMode(mode: String) {
        if (mode != MODE_WL && mode != MODE_BL) return
        prefs.edit().putString(KEY_HIRE_LIST_MODE, mode).apply(); syncUp()
    }

    // ---- 与主存同步：名单存在 QQ 目录，界面直接读不到；上交后“拉黑刚才那个”才成为可能 ----

    /** 名单/最近对手变更后上交主存。 */
    fun syncUp() = runCatching { SideStore.backupFriends(prefs) }

    /** 启动时从主存拿回名单（QQ 被重装后不至于把用户的白/黑名单也丢干净）。 */
    fun adoptFromStore(): Int {
        val json = SideStore.takePendingFriends() ?: return 0
        val obj = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return 0
        return adoptFriends(obj)
    }

    internal fun adoptFriends(obj: org.json.JSONObject): Int {
        val ed = prefs.edit()
        var n = 0
        obj.keys().forEach { k ->
            when (val v = obj.get(k)) {
                is String -> ed.putString(k, v)
                is Int -> ed.putInt(k, v)
                is Long -> ed.putLong(k, v)
                is Boolean -> ed.putBoolean(k, v)
            }
            n++
        }
        // 名单（黑/白/火花黑名单）以备份整表为准、不做并集——并集会把用户刚移除的人又并回来（移除必须生效）。
        // 当日行为记录（已踩/已领袋/计数帽）才同日合并，名册与火花缓存按各自的时间戳取新。
        fun dayList(key: String, backup: String): String {
            val local = prefs.getString(key, "") ?: ""
            val lp = local.split(";"); val bp = backup.split(";")
            if (lp.firstOrNull() != bp.firstOrNull()) return backup   // 不同天：以备份为准（本地多半是昨天的残留）
            return (lp.drop(1) + bp.drop(1)).filter { it.isNotEmpty() }.distinct()
                .joinToString(";", prefix = (lp.firstOrNull() ?: "") + ";")
        }
        for (k in listOf(KEY_SPARK_POKED, "bags", "bags_shared")) {
            if (obj.has(k)) ed.putString(k, dayList(k, obj.optString(k, "")))
        }
        obj.keys().forEach { k ->
            if (k.startsWith("${KEY_SPARK_POKED}_") || k.startsWith("${KEY_SPARK_SKIP}_")) {
                ed.putString(k, dayList(k, obj.optString(k, "")))
            }
        }
        obj.keys().forEach { k ->
            if (k.startsWith("cap:") && obj.has(k)) {
                val lp = (prefs.getString(k, "") ?: "").split(";"); val bp = obj.optString(k, "").split(";")
                if (lp.size == 2 && bp.size == 2 && lp[0] == bp[0]) {
                    ed.putString(k, "${lp[0]};${maxOf(lp[1].toIntOrNull() ?: 0, bp[1].toIntOrNull() ?: 0)}")
                }
            }
            if ((k == KEY_COINBAG_FRIEND_CAPPED || k.startsWith("${KEY_COINBAG_FRIEND_CAPPED}_") ||
                    k == KEY_COINBAG_OWN_CAPPED || k.startsWith("${KEY_COINBAG_OWN_CAPPED}_")) && obj.has(k)
            ) {
                val localDay = prefs.getString(k, "")?.toIntOrNull() ?: 0
                val backupDay = obj.optString(k, "").toIntOrNull() ?: 0
                if (localDay > backupDay) ed.putString(k, localDay.toString())
            }
            if ((k == KEY_COINBAG_BACKOFF || k.startsWith("${KEY_COINBAG_BACKOFF}_")) && obj.has(k)) {
                val lp = (prefs.getString(k, "") ?: "").split(";")
                val bp = obj.optString(k, "").split(";")
                val ld = lp.getOrNull(0)?.toIntOrNull() ?: 0
                val bd = bp.getOrNull(0)?.toIntOrNull() ?: 0
                val lu = lp.getOrNull(1)?.toLongOrNull() ?: 0L
                val bu = bp.getOrNull(1)?.toLongOrNull() ?: 0L
                val lf = lp.getOrNull(2)?.toIntOrNull() ?: 0
                val bf = bp.getOrNull(2)?.toIntOrNull() ?: 0
                if (ld > bd) {
                    ed.putString(k, prefs.getString(k, "") ?: "")
                } else if (ld == bd && ld > 0) {
                    ed.putString(k, "$ld;${maxOf(lu, bu)};${maxOf(lf, bf)}")
                }
            }
        }
        if (obj.has(KEY_SPARK_LAST)) {
            fun parse(s: String): Map<String, Int> = s.split(",").mapNotNull {
                val kv = it.split(":"); if (kv.size == 2) kv[1].toIntOrNull()?.let { v -> kv[0] to v } else null
            }.toMap()
            val m = parse(prefs.getString(KEY_SPARK_LAST, "") ?: "").toMutableMap()
            parse(obj.optString(KEY_SPARK_LAST, "")).forEach { (u, d) -> m[u] = maxOf(m[u] ?: 0, d) }
            ed.putString(KEY_SPARK_LAST, m.entries.joinToString(",") { "${it.key}:${it.value}" })
        }
        if (obj.has(KEY_ROSTER_AT) && rosterAt() > (obj.optString(KEY_ROSTER_AT, "").toLongOrNull() ?: 0L)) {
            ed.putString("roster", prefs.getString("roster", "") ?: "").putString(KEY_ROSTER_AT, rosterAt().toString())
            if (fullRosterAt() > 0L) ed.putString(KEY_ROSTER_FULL_AT, fullRosterAt().toString())
        }
        val rosterAtPrefix = "${KEY_ROSTER_AT}_"
        obj.keys().forEach { k ->
            if (k.startsWith(rosterAtPrefix) && k.length > rosterAtPrefix.length) {
                val uin = k.removePrefix(rosterAtPrefix)
                val localAt = prefs.getString(k, "")?.toLongOrNull() ?: 0L
                val backupAt = obj.optString(k, "").toLongOrNull() ?: 0L
                if (localAt > backupAt) {
                    ed.putString("roster_$uin", prefs.getString("roster_$uin", "") ?: "")
                        .putString(k, localAt.toString())
                    val localFullAt = prefs.getString("${KEY_ROSTER_FULL_AT}_$uin", "")?.toLongOrNull() ?: 0L
                    if (localFullAt > 0L) ed.putString("${KEY_ROSTER_FULL_AT}_$uin", localFullAt.toString())
                }
            }
        }
        if (obj.has(KEY_SPARKS_AT) && (prefs.getString(KEY_SPARKS_AT, "")?.toLongOrNull() ?: 0L) >
            (obj.optString(KEY_SPARKS_AT, "").toLongOrNull() ?: 0L)) {
            ed.putString(KEY_SPARKS, prefs.getString(KEY_SPARKS, "") ?: "").putString(KEY_SPARKS_AT, prefs.getString(KEY_SPARKS_AT, "") ?: "")
        }
        val sparksAtPrefix = "${KEY_SPARKS_AT}_"
        obj.keys().forEach { k ->
            if (k.startsWith(sparksAtPrefix) && k.length > sparksAtPrefix.length) {
                val uin = k.removePrefix(sparksAtPrefix)
                val localAt = prefs.getString(k, "")?.toLongOrNull() ?: 0L
                val backupAt = obj.optString(k, "").toLongOrNull() ?: 0L
                if (localAt > backupAt) {
                    ed.putString("${KEY_SPARKS}_$uin", prefs.getString("${KEY_SPARKS}_$uin", "") ?: "")
                        .putString(k, localAt.toString())
                }
            }
        }
        ed.apply()
        if (n > 0) PLog.i(TAG, "🗂 名单已从主存恢复（PK=${pkList().size}/${pkListMode()} 照顾=${careList().size}/${careListMode()} 雇佣=${hireList().size}/${hireListMode()}）")
        return n
    }

    // ---- 最近一次 PK 对手（界面拿去做“拉黑刚才那个”）----

    /** 记一笔刚打过的对手与其结果（输赢由 FriendManager 用金币差判定）。 */
    fun rememberPk(uin: String, won: Boolean, power: Long) {
        prefs.edit().putString("last.pk.uin", uin).putInt("last.pk.won", if (won) 1 else 0)
            .putLong("last.pk.power", power).putInt("last.pk.day", today()).apply()
        syncUp()
    }

    fun lastPkUin(): String = prefs.getString("last.pk.uin", "") ?: ""
    fun lastPkWon(): Boolean = (prefs.getInt("last.pk.won", -1)) == 1
    fun lastPkPower(): Long = prefs.getLong("last.pk.power", 0)

    // ---- 好友名册（界面“随时拉黑任何人”靠它，不需要先打过一次）----

    /** 仅匹配按数字 QQ 号隔离的分号键（避免把 `roster_at` / `roster_full_at` / `sparks_at` 误判为分号键）。 */
    private fun hasScopedKey(prefix: String): Boolean =
        prefs.all.keys.any { k ->
            k.startsWith(prefix) && k.length > prefix.length && k.substring(prefix.length).all(Char::isDigit)
        }

    private fun scopedKey(base: String, accountUin: String): String =
        accountUin.trim().takeIf { it.isNotEmpty() }?.let { "${base}_$it" } ?: base

    /** 名册条目：兼容旧 2 段 `uin⋄昵称` 与新 3 段 `uin⋄昵称⋄宠物名`。 */
    data class RosterItem(val uin: String, val nick: String, val petName: String = "")

    private fun decodeRosterItems(raw: String): List<RosterItem> =
        raw.split("~").mapNotNull {
            val kv = it.split("⋄")
            if (kv.size < 2 || kv[0].isEmpty()) null
            else RosterItem(kv[0], kv[1], kv.getOrNull(2).orEmpty())
        }

    private fun decodeRoster(raw: String): List<Pair<String, String>> =
        decodeRosterItems(raw).map { it.uin to it.nick }

    /**
     * 存一份服务器好友池的 `uin⋄昵称[⋄宠物名]` 清单（条目之间用 ~，字段之间用 ⋄；同一个字符分隔两级会把解析搞乱）。
     * [full]=true 表示来自全量翻页（火花/主动刷新），允许直接覆盖并刷新 [KEY_ROSTER_FULL_AT]；
     * [full]=false 表示来自 PK/福袋/代照顾的 20 页短池（最多 200 人）：若本地已有更全的名册，只合并更新昵称/宠物名与新好友，
     * 绝不把 500+ 人的全量名册截回 200 人，也不刷新 [KEY_ROSTER_FULL_AT]（否则火花会一直以为全量缓存没过期、卡死在 200 人）。
     * [accountUin] 非空时按 QQ 号分键落盘，防止多号切换串名册，同时镜像写入当前活跃裸键兼容旧 UI 读取。
     */
    fun rememberRoster(items: List<Pair<String, String>>, full: Boolean = false, accountUin: String = "") {
        rememberRosterItems(items.map { RosterItem(it.first, it.second) }, full = full, accountUin = accountUin)
    }

    fun rememberRosterItems(items: List<RosterItem>, full: Boolean = false, accountUin: String = "") {
        if (items.isEmpty()) return       // 空回包不清掉已有的名册
        val acc = accountUin.trim()
        val existing = rosterItems(acc)
        val existingByUin = existing.associateBy { it.uin }
        val merged: List<RosterItem> = if (full) {
            items.map { inc ->
                val prev = existingByUin[inc.uin]
                RosterItem(
                    uin = inc.uin,
                    nick = inc.nick.ifBlank { prev?.nick.orEmpty() },
                    petName = inc.petName.ifBlank { prev?.petName.orEmpty() },
                )
            }
        } else {
            val map = LinkedHashMap<String, RosterItem>(existing.size + items.size)
            // 部分数据源拉取（source=1 或 source=6 短池）无条件先保留已有全量/他源好友，避免任一源覆盖导致缩表丢人
            existing.forEach { map[it.uin] = it }
            items.forEach { inc ->
                val prev = map[inc.uin] ?: existingByUin[inc.uin]
                map[inc.uin] = RosterItem(
                    uin = inc.uin,
                    nick = inc.nick.ifBlank { prev?.nick.orEmpty() },
                    petName = inc.petName.ifBlank { prev?.petName.orEmpty() },
                )
            }
            map.values.toList()
        }
        val text = merged.joinToString("~") { item ->
            val cleanNick = item.nick.replace("⋄", "").replace("~", "").ifBlank { item.uin }
            val cleanPet = item.petName.replace("⋄", "").replace("~", "").trim()
            if (cleanPet.isNotEmpty() && cleanPet != item.uin) "${item.uin}⋄$cleanNick⋄$cleanPet"
            else "${item.uin}⋄$cleanNick"
        }
        val nowStr = System.currentTimeMillis().toString()
        val ed = prefs.edit()
            .putString(scopedKey("roster", acc), text)
            .putString(scopedKey(KEY_ROSTER_AT, acc), nowStr)
        if (full) ed.putString(scopedKey(KEY_ROSTER_FULL_AT, acc), nowStr)
        if (acc.isNotEmpty()) {
            // 镜像到当前活跃裸键，兼容 SettingsRegistry.roster() 等旧读取方
            ed.putString("roster", text)
                .putString(KEY_ROSTER_AT, nowStr)
                .putString(KEY_SPARK_SELF_UIN, acc)
            if (full) ed.putString(KEY_ROSTER_FULL_AT, nowStr)
        }
        ed.apply()
        syncUp()
    }

    /** 名册完整条目：(uin, QQ 昵称, 宠物名)。[accountUin] 非空时按账号隔离读取（尚无任何分号键时兼容旧裸键）。 */
    fun rosterItems(accountUin: String = ""): List<RosterItem> {
        val acc = accountUin.trim()
        if (acc.isEmpty()) return decodeRosterItems(prefs.getString("roster", "") ?: "")
        val key = scopedKey("roster", acc)
        if (prefs.contains(key)) return decodeRosterItems(prefs.getString(key, "") ?: "")
        return if (!hasScopedKey("roster_")) decodeRosterItems(prefs.getString("roster", "") ?: "") else emptyList()
    }

    /** 名册：(uin, 显示名)。[accountUin] 非空时按账号隔离读取（尚无任何分号键时兼容旧裸键）。 */
    fun roster(accountUin: String = ""): List<Pair<String, String>> =
        rosterItems(accountUin).map { it.uin to it.nick }

    /** 是否允许对该好友 PK：自动拉黑恒排除，其余按 PK 名单判定。 */
    fun isPkEligible(uin: String, selfUin: String?): Boolean {
        if (uin.isEmpty() || uin == selfUin) return false
        if (isAutoBlacklisted(uin)) return false
        return listAllows(pkListMode(), pkList(), uin)
    }

    /** 是否允许对该好友照顾（代喂/代洗/一键照顾/访问/踩踩）：自动拉黑恒排除，其余按照顾名单判定。 */
    fun isCareEligible(uin: String, selfUin: String?): Boolean {
        if (uin.isEmpty() || uin == selfUin) return false
        if (isAutoBlacklisted(uin)) return false
        return listAllows(careListMode(), careList(), uin)
    }

    /** 是否允许雇佣该好友：与 PK / 照顾名单及 PK 失败自动拉黑完全解耦，仅看非自己 + 雇佣名单。 */
    fun isHireEligible(uin: String, selfUin: String?): Boolean {
        if (uin.isEmpty() || uin == selfUin) return false
        return HirePolicy.designatedAllows(uin, hireList(), hireListMode())
    }

    /** 兼容旧调用：等价于照顾名单判定。 */
    fun isEligible(uin: String, selfUin: String?): Boolean = isCareEligible(uin, selfUin)

    // ---- 自动拉黑（连续失败达阈值）----
    /** value 格式: hits;lastDay;blackDay(0=未拉黑) 。 */
    fun noteFailure(uin: String) {
        val day = today()
        val parts = (prefs.getString("auto:$uin", "") ?: "").split(";")
        val hits = ((parts.getOrNull(0)?.toIntOrNull() ?: 0) + 1)
        val lastDay = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val newHits = if (lastDay == day) hits else 1   // 每天重计连续
        val blackDay = if (newHits >= FAIL_THRESHOLD) day else 0
        prefs.edit().putString("auto:$uin", "$newHits;$day;$blackDay").apply()
        if (blackDay != 0) PLog.i(TAG, "🚫 好友 $uin 连续失败 $newHits 次，自动拉黑至 ${day + AUTO_BLACK_DAYS}")
        syncUp()
    }

    fun noteSuccess(uin: String) {
        prefs.edit().remove("auto:$uin").apply()
        syncUp()
    }

    private fun isAutoBlacklisted(uin: String): Boolean {
        val parts = (prefs.getString("auto:$uin", "") ?: "").split(";")
        val blackDay = parts.getOrNull(2)?.toIntOrNull() ?: 0
        if (blackDay == 0) return false
        if (today() >= blackDay + AUTO_BLACK_DAYS) {   // 超期解禁
            prefs.edit().remove("auto:$uin").apply()
            PLog.i(TAG, "✅ 好友 $uin 自动拉黑到期解禁")
            return false
        }
        return true
    }

    // ---- 每日上限 ----
    fun dayCount(key: String): Int {
        val parts = (prefs.getString("cap:$key", "") ?: "").split(";")
        val d = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val c = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return if (d == today()) c else 0
    }

    /** 记一次并判断是否还在每日上限内；cap < 0 = 不限（只计数，用于报告/诊断）。 */
    fun tryAcquire(key: String, cap: Int): Boolean {
        val cur = dayCount(key)
        if (!Caps.allows(cur, cap)) {
            PLog.i(TAG, "🈵 $key 今日已达上限 $cap，跳过")
            return false
        }
        prefs.edit().putString("cap:$key", "${today()};${cur + 1}").apply()
        return true
    }

    // ---- 福袋去重：一个袋 id 当天只碰一次（无论成败），跨天自动失效 ----
    fun bagSeen(bagId: String): Boolean {
        val parts = (prefs.getString("bags", "") ?: "").split(";")
        return parts.firstOrNull() == today().toString() && parts.drop(1).contains(bagId)
    }

    fun markBag(bagId: String) {
        val parts = (prefs.getString("bags", "") ?: "").split(";")
        val kept = if (parts.firstOrNull() == today().toString()) parts.drop(1).filter { it.isNotEmpty() } else emptyList()
        prefs.edit().putString("bags", (listOf(today().toString()) + (kept + bagId).takeLast(200)).joinToString(";")).apply()
    }

    // ---- 福袋分享翻倍去重：同一个袋 id 当天只发一次翻倍卡片，防重发骚扰 ----
    fun bagShared(bagId: String): Boolean {
        val parts = (prefs.getString("bags_shared", "") ?: "").split(";")
        return parts.firstOrNull() == today().toString() && parts.drop(1).contains(bagId)
    }

    fun markBagShared(bagId: String) {
        val parts = (prefs.getString("bags_shared", "") ?: "").split(";")
        val kept = if (parts.firstOrNull() == today().toString()) parts.drop(1).filter { it.isNotEmpty() } else emptyList()
        prefs.edit().putString("bags_shared", (listOf(today().toString()) + (kept + bagId).takeLast(200)).joinToString(";")).apply()
    }

    // ---- 福袋服务端每日上限与风控退避（按账号隔离、跨天自动失效、同步主存） ----

    private fun readScopedCoinBagKey(base: String, accountUin: String): String {
        val acc = accountUin.trim()
        return when {
            acc.isEmpty() -> prefs.getString(base, "")
            prefs.contains(scopedKey(base, acc)) -> prefs.getString(scopedKey(base, acc), "")
            !hasScopedKey("${base}_") -> prefs.getString(base, "")
            else -> ""
        } ?: ""
    }

    fun isFriendCoinBagCappedToday(accountUin: String = ""): Boolean =
        readScopedCoinBagKey(KEY_COINBAG_FRIEND_CAPPED, accountUin).toIntOrNull() == today()

    fun markFriendCoinBagCapped(accountUin: String = "") {
        val acc = accountUin.trim()
        val key = scopedKey(KEY_COINBAG_FRIEND_CAPPED, acc)
        prefs.edit().putString(key, today().toString()).apply()
        syncUp()
    }

    fun isOwnCoinBagCappedToday(accountUin: String = ""): Boolean =
        readScopedCoinBagKey(KEY_COINBAG_OWN_CAPPED, accountUin).toIntOrNull() == today()

    fun markOwnCoinBagCapped(accountUin: String = "") {
        val acc = accountUin.trim()
        val t = today().toString()
        prefs.edit()
            .putString(scopedKey(KEY_COINBAG_OWN_CAPPED, acc), t)
            .putString(scopedKey(KEY_COINBAG_FRIEND_CAPPED, acc), t)
            .apply()
        syncUp()
    }

    /** 福袋风控/频控冷却结束时间戳（0=未冷却或已跨天自动解封）。 */
    fun coinBagBackoffUntil(accountUin: String = "", now: Long = System.currentTimeMillis()): Long {
        val parts = readScopedCoinBagKey(KEY_COINBAG_BACKOFF, accountUin).split(";")
        val day = parts.getOrNull(0)?.toIntOrNull() ?: 0
        if (day != Day.of(now)) return 0L
        return parts.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    /**
     * 记录福袋风控/频控/连续瞬态失败并计算冷却时间：
     *  - [severe]=true（安全/封控/验证/冻结）：首次直接冷却 2 小时；当日第 2 次直接触发当日停扫（返回 `Long.MAX_VALUE`）；
     *  - [transientOnly]=true（连续瞬态抖动）：10 → 20 → 40 → 60 分钟退避；
     *  - 普通频控（`severe=false, transientOnly=false`）：30 → 60 → 120 分钟退避；当日第 4 次触发当日停扫（返回 `Long.MAX_VALUE`）。
     */
    fun noteCoinBagBackoff(
        now: Long = System.currentTimeMillis(),
        accountUin: String = "",
        severe: Boolean = false,
        transientOnly: Boolean = false,
    ): Long {
        val acc = accountUin.trim()
        val key = scopedKey(KEY_COINBAG_BACKOFF, acc)
        val curDay = Day.of(now)
        val parts = (prefs.getString(key, "") ?: "").split(";")
        val prevDay = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val prevFails = if (prevDay == curDay) parts.getOrNull(2)?.toIntOrNull() ?: 0 else 0
        val fails = prevFails + 1
        val capToday = (severe && fails >= 2) || (!severe && !transientOnly && fails >= 4)
        if (capToday) {
            markOwnCoinBagCapped(acc)
            prefs.edit().putString(key, "$curDay;${Long.MAX_VALUE};$fails").apply()
            syncUp()
            return Long.MAX_VALUE
        }
        val waitMs = when {
            severe -> 120 * 60_000L
            transientOnly -> (10 * 60_000L shl (fails - 1).coerceAtMost(3)).coerceAtMost(60 * 60_000L)
            else -> (30 * 60_000L shl (fails - 1).coerceAtMost(2)).coerceAtMost(120 * 60_000L)
        }
        prefs.edit().putString(key, "$curDay;${now + waitMs};$fails").apply()
        syncUp()
        return waitMs
    }

    fun clearCoinBagBackoff(accountUin: String = "") {
        val acc = accountUin.trim()
        val key = scopedKey(KEY_COINBAG_BACKOFF, acc)
        val ed = prefs.edit()
        var dirty = false
        if (prefs.contains(key)) { ed.remove(key); dirty = true }
        if (acc.isNotEmpty() && prefs.contains(KEY_COINBAG_BACKOFF)) { ed.remove(KEY_COINBAG_BACKOFF); dirty = true }
        if (dirty) ed.apply()
    }

    // ---- 火花名单（默认黑名单模式：名单里的人不踩；白名单模式：只踩名单里的人）----
    fun sparkBlacklist(): Set<String> = csv(prefs.getString(KEY_SPARK_BL, "") ?: "")
    fun setSparkBlacklist(bl: Collection<String>) {
        prefs.edit().putString(KEY_SPARK_BL, bl.map { it.trim() }.filter { it.isNotEmpty() && it.all(Char::isDigit) }.distinct().joinToString(","))
            .remove(KEY_SPARK_WL).apply()
        syncUp()
    }
    fun sparkListMode(): String =
        prefs.getString(KEY_SPARK_LIST_MODE, "")?.takeIf { it == MODE_WL || it == MODE_BL } ?: MODE_BL
    fun setSparkListMode(mode: String) {
        if (mode != MODE_WL && mode != MODE_BL) return
        prefs.edit().putString(KEY_SPARK_LIST_MODE, mode).apply(); syncUp()
    }
    /** 火花是否踩这个人（按火花名单模式判定）。 */
    fun sparkAllows(uin: String): Boolean = listAllows(sparkListMode(), sparkBlacklist(), uin)

    /** 旧三态名单迁移（幂等，见 [SparkPolicy.migrateLists]）。@return 改动键数。 */
    fun migrateSpark(): Int {
        val changes = SparkPolicy.migrateLists(prefs.all)
        if (changes.isEmpty()) return 0
        val ed = prefs.edit()
        changes.forEach { (k, v) -> if (v == null) ed.remove(k) else ed.putString(k, v) }
        ed.apply(); syncUp()
        return changes.size
    }

    private fun pokedKey(accountUin: String): String = scopedKey(KEY_SPARK_POKED, accountUin)

    private fun skipKey(accountUin: String): String = scopedKey(KEY_SPARK_SKIP, accountUin)

    private fun backoffKey(accountUin: String): String = scopedKey(KEY_SPARK_BACKOFF, accountUin)

    private fun sparkCapKey(accountUin: String): String = scopedKey("spark", accountUin)

    fun sparkDayCount(accountUin: String = ""): Int {
        val acc = accountUin.trim()
        if (acc.isEmpty()) return dayCount("spark")
        val k = sparkCapKey(acc)
        if (prefs.contains("cap:$k")) return dayCount(k)
        return if (!hasScopedKey("cap:spark_")) dayCount("spark") else 0
    }

    fun canAcquireSpark(cap: Int, accountUin: String = ""): Boolean =
        Caps.allows(sparkDayCount(accountUin), cap)

    fun recordSparkCap(cap: Int, accountUin: String = ""): Boolean {
        val acc = accountUin.trim()
        val k = sparkCapKey(acc)
        val cur = sparkDayCount(acc)
        if (!Caps.allows(cur, cap)) {
            PLog.i(TAG, "🈵 $k 今日已达上限 $cap，跳过")
            return false
        }
        prefs.edit().putString("cap:$k", "${today()};${cur + 1}").apply()
        return true
    }

    fun sparkSkipToday(accountUin: String = ""): Set<String> = daySet(skipKey(accountUin))

    fun markSparkSkip(uin: String, accountUin: String = "") {
        val cleanAcc = accountUin.trim()
        val ed = prefs.edit().putString(
            skipKey(cleanAcc),
            (listOf(today().toString()) + (sparkSkipToday(cleanAcc) + uin).toList()).joinToString(";"),
        )
        if (cleanAcc.isNotEmpty()) ed.putString(KEY_SPARK_SELF_UIN, cleanAcc)
        ed.apply()
        syncUp()
    }

    fun clearSparkSkip(uin: String, accountUin: String = "") {
        val cleanAcc = accountUin.trim()
        val cur = sparkSkipToday(cleanAcc)
        if (uin !in cur) return
        val next = cur - uin
        val ed = prefs.edit()
        if (next.isEmpty()) ed.remove(skipKey(cleanAcc))
        else ed.putString(skipKey(cleanAcc), (listOf(today().toString()) + next.toList()).joinToString(";"))
        ed.apply()
        syncUp()
    }

    /** 今天已摸过的好友（0x96a6，每人每天一次）。 */
    fun patToday(): Set<String> = daySet(KEY_PAT_DONE)
    fun markPat(uin: String) = putDaySet(KEY_PAT_DONE, patToday() + uin)

    fun sparkLastDays(): Map<String, Int> = (prefs.getString(KEY_SPARK_LAST, "") ?: "").split(",").mapNotNull {
        val kv = it.split(":"); if (kv.size == 2) kv[0] to (kv[1].toIntOrNull() ?: return@mapNotNull null) else null
    }.toMap()

    /** 退避：返回下次允许的毫秒（0=不退避），按 QQ 号隔离防止 A 号退避误挡 B 号。 */
    fun sparkBackoffUntil(accountUin: String = ""): Long {
        val acc = accountUin.trim()
        val raw = when {
            acc.isEmpty() -> prefs.getString(KEY_SPARK_BACKOFF, "")
            prefs.contains(backoffKey(acc)) -> prefs.getString(backoffKey(acc), "")
            !hasScopedKey("${KEY_SPARK_BACKOFF}_") -> prefs.getString(KEY_SPARK_BACKOFF, "")
            else -> ""
        } ?: ""
        return raw.split(";").firstOrNull()?.toLongOrNull() ?: 0L
    }

    fun noteSparkFailure(now: Long = System.currentTimeMillis(), accountUin: String = ""): Long {
        val acc = accountUin.trim()
        val key = backoffKey(acc)
        val raw = prefs.getString(key, "") ?: ""
        val fails = (raw.split(";").getOrNull(1)?.toIntOrNull() ?: 0) + 1
        val wait = (5 * 60_000L shl (fails - 1).coerceAtMost(4)).coerceAtMost(60 * 60_000L)   // 5→10→20→40→60 分钟
        prefs.edit().putString(key, "${now + wait};$fails").apply()
        return wait
    }

    fun clearSparkBackoff(accountUin: String = "") {
        val key = backoffKey(accountUin)
        val ed = prefs.edit()
        var dirty = false
        if (prefs.contains(key)) { ed.remove(key); dirty = true }
        if (accountUin.isNotBlank() && prefs.contains(KEY_SPARK_BACKOFF)) { ed.remove(KEY_SPARK_BACKOFF); dirty = true }
        if (dirty) ed.apply()
    }

    fun rosterAt(accountUin: String = ""): Long {
        val acc = accountUin.trim()
        if (acc.isEmpty()) return prefs.getString(KEY_ROSTER_AT, "")?.toLongOrNull() ?: 0L
        val key = scopedKey(KEY_ROSTER_AT, acc)
        if (prefs.contains(key)) return prefs.getString(key, "")?.toLongOrNull() ?: 0L
        return if (!hasScopedKey("${KEY_ROSTER_AT}_")) prefs.getString(KEY_ROSTER_AT, "")?.toLongOrNull() ?: 0L else 0L
    }

    fun fullRosterAt(accountUin: String = ""): Long {
        val acc = accountUin.trim()
        if (acc.isEmpty()) return prefs.getString(KEY_ROSTER_FULL_AT, "")?.toLongOrNull() ?: 0L
        val key = scopedKey(KEY_ROSTER_FULL_AT, acc)
        if (prefs.contains(key)) return prefs.getString(key, "")?.toLongOrNull() ?: 0L
        return if (!hasScopedKey("${KEY_ROSTER_FULL_AT}_")) prefs.getString(KEY_ROSTER_FULL_AT, "")?.toLongOrNull() ?: 0L else 0L
    }

    private fun daySet(key: String): Set<String> {
        val parts = (prefs.getString(key, "") ?: "").split(";")
        return if (parts.firstOrNull() == today().toString()) parts.drop(1).filter { it.isNotEmpty() }.toSet() else emptySet()
    }
    private fun putDaySet(key: String, set: Set<String>) {
        prefs.edit().putString(key, (listOf(today().toString()) + set.toList()).joinToString(";")).apply()
    }

    /** 今天已踩过的人（按当前 QQ 号隔离、跨天自动失效；accountUin 留空兼容旧单号键）。 */
    fun pokedToday(accountUin: String = ""): Set<String> {
        val parts = (prefs.getString(pokedKey(accountUin), "") ?: "").split(";")
        return if (parts.firstOrNull() == today().toString()) parts.drop(1).filter { it.isNotEmpty() }.toSet() else emptySet()
    }

    /** 记“今天踩过”（不再截 300：好友可能上千，重启也不能重踩；按 QQ 号隔离，避免 A/B 切号互挡）+ 上次互动日，并清除同日跳过标记。 */
    fun markPoked(uin: String, accountUin: String = "") {
        val cleanAcc = accountUin.trim()
        val key = pokedKey(cleanAcc)
        val cur = pokedToday(cleanAcc) + uin
        val last = LinkedHashMap(sparkLastDays()); last.remove(uin); last[uin] = today()
        val lastText = last.entries.toList().takeLast(3000).joinToString(",") { "${it.key}:${it.value}" }
        val ed = prefs.edit().putString(key, (listOf(today().toString()) + cur.toList()).joinToString(";"))
            .putString(KEY_SPARK_LAST, lastText)
        val skipped = sparkSkipToday(cleanAcc)
        if (uin in skipped) {
            val rem = skipped - uin
            if (rem.isEmpty()) ed.remove(skipKey(cleanAcc))
            else ed.putString(skipKey(cleanAcc), (listOf(today().toString()) + rem.toList()).joinToString(";"))
        }
        if (cleanAcc.isNotEmpty()) ed.putString(KEY_SPARK_SELF_UIN, cleanAcc)
        ed.apply()
        syncUp()
    }

    /** 火花列表快照交主存给界面看：`uin⋄昵名⋄阶段⋄天数⋄断天数⋄今日已踩`，条目以 ~ 分隔；按 QQ 号隔离并镜像当前活跃裸键。 */
    fun rememberSparks(items: List<SparkEntry>, at: Long = System.currentTimeMillis(), accountUin: String = "") {
        val acc = accountUin.trim()
        val text = encodeSparks(items)
        val ed = prefs.edit()
            .putString(scopedKey(KEY_SPARKS, acc), text)
            .putString(scopedKey(KEY_SPARKS_AT, acc), at.toString())   // 存串：主存回灌时 JSON 不分 Int/Long
        if (acc.isNotEmpty()) {
            ed.putString(KEY_SPARKS, text)
                .putString(KEY_SPARKS_AT, at.toString())
                .putString(KEY_SPARK_SELF_UIN, acc)
        }
        ed.apply()
        syncUp()
    }

    fun sparks(accountUin: String = ""): List<SparkEntry> {
        val acc = accountUin.trim()
        val (rawText, at) = when {
            acc.isEmpty() -> (prefs.getString(KEY_SPARKS, "") ?: "") to (prefs.getString(KEY_SPARKS_AT, "")?.toLongOrNull() ?: 0L)
            prefs.contains(scopedKey(KEY_SPARKS, acc)) ->
                (prefs.getString(scopedKey(KEY_SPARKS, acc), "") ?: "") to (prefs.getString(scopedKey(KEY_SPARKS_AT, acc), "")?.toLongOrNull() ?: 0L)
            !hasScopedKey("${KEY_SPARKS}_") ->
                (prefs.getString(KEY_SPARKS, "") ?: "") to (prefs.getString(KEY_SPARKS_AT, "")?.toLongOrNull() ?: 0L)
            else -> "" to 0L
        }
        val raw = decodeSparks(rawText)
        if (raw.isEmpty()) return raw
        // 跨天后昨天的快照里 pokedToday=true 已过期：保留火花阶段/天数用于优先级排序，但必须把 pokedToday 归零，
        // 否则在 3 小时刷新火花列表之前（或刷新失败时）会把昨天已互踩的好友误跳过！
        val isToday = at > 0L && Day.of(at) == today()
        return if (isToday) raw else raw.map { if (it.pokedToday) it.copy(pokedToday = false) else it }
    }

    // ---- 已建立的雇佣（当天内复用同一雇佣，不重复挑人）----
    fun activeHire(): Pair<String, String>? {
        val p = (prefs.getString(KEY_HIRE_ACTIVE, "") ?: "").split(";")
        if (p.size < 3 || p[0] != today().toString() || p[1].isEmpty() || p[2].isEmpty()) return null
        return p[1] to p[2]
    }

    fun setActiveHire(uin: String, petId: String) { prefs.edit().putString(KEY_HIRE_ACTIVE, "${today()};$uin;$petId").apply() }
    fun clearActiveHire() { prefs.edit().remove(KEY_HIRE_ACTIVE).apply() }

    /**
     * 已建立的雇佣还能不能复用：按当前雇佣名单复检（与 PK / 照顾名单彻底独立）。
     */
    fun hireReuseAllowed(uin: String, selfUin: String?): Boolean = isHireEligible(uin, selfUin)

    private fun csv(s: String): Set<String> = s.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

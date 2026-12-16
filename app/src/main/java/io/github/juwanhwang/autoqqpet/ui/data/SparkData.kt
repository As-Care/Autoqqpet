package io.github.juwanhwang.autoqqpet.ui.data

import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkEntry
import io.github.juwanhwang.autoqqpet.pet.SparkPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkStage
import org.json.JSONObject

/**
 * 火花页/设置页共用的数据视图（纯函数，可单测）：来源是主存 `friends_json`（QQ 进程上交的副本）。
 * 一行 = 一个好友：名册（0x985d）∪ 火花列表（0x9b87）合并；火花名单一份 `spark_bl` + 模式 `spark_list_mode`。
 * 行上的 [SparkRow.blocked] 恒表示“不会被踩”：黑名单模式 = 在名单内，白名单模式 = 不在名单内。
 */
data class SparkRow(
    val uin: String,
    val nick: String,
    val stage: SparkStage,
    val days: Int,
    val gapDays: Int,
    val mutualToday: Boolean,
    val pokedToday: Boolean,
    val blocked: Boolean,
    val skippedToday: Boolean = false,
    /** 0x9b87 火花列表里的宠物名（与 QQ 昵称 [nick] 不同时保留，用于展示与搜索双匹配）。 */
    val petNick: String = "",
) {
    /** 待重燃还剩几天清零（-1 不知道）。 */
    val daysLeft: Int get() = if (stage == SparkStage.REKINDLE && gapDays >= 0) (SparkPolicy.CLEAR_DAYS - gapDays).coerceAtLeast(0) else -1
    val initial: String get() = nick.trim().firstOrNull()?.toString() ?: "?"
    /** 列表展示名：QQ 昵称优先，若另读到不同宠物名则括注，避免只看宠物名认不出好友。 */
    val displayLabel: String get() = if (petNick.isNotBlank() && petNick != nick) "$nick（$petNick）" else nick
    /** 搜索匹配：同时命中 QQ 昵称、宠物名与 QQ 号。 */
    fun matchesQuery(q: String): Boolean =
        q.isEmpty() || nick.contains(q, true) || (petNick.isNotEmpty() && petNick.contains(q, true)) || uin.contains(q)
}

data class SparkModel(
    val rows: List<SparkRow>,
    val lit: Int,
    val rekindle: Int,
    val pokedToday: Int,
    val target: Int,
    val blacklist: Set<String>,
    val readAt: Long,
    /** 火花名单模式："wl" 白名单 / "bl" 黑名单（默认）。 */
    val listMode: String = "bl",
    /** 今日踩踩被拒跳过人数（未拉黑、未成功踩到，点手动踩踩可重试）。 */
    val skippedToday: Int = 0,
) {
    /** 需要关注：待重燃（按剩余天数升序），再是今天还没互踩的在燃好友。黑名单不进。 */
    val attention: List<SparkRow> get() =
        rows.filter { !it.blocked && it.stage == SparkStage.REKINDLE }.sortedWith(compareBy({ if (it.daysLeft < 0) 99 else it.daysLeft }, { -it.days })) +
            rows.filter { !it.blocked && it.stage == SparkStage.LIT && !it.mutualToday }.sortedByDescending { it.days }

    companion object {
        val EMPTY = SparkModel(emptyList(), 0, 0, 0, 0, emptySet(), 0L)

        fun parse(
            friendsJson: String?,
            today: Int = Day.today(),
            selfUin: String = "",
            fallbackSelfUin: String = "",
        ): SparkModel {
            val f = runCatching { JSONObject(friendsJson ?: "{}") }.getOrDefault(JSONObject())
            fun scopedNumericKeys(prefix: String): List<String> = buildList {
                val keys = f.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.startsWith(prefix) && k.length > prefix.length && k.substring(prefix.length).all(Char::isDigit)) {
                        add(k)
                    }
                }
            }
            fun decodeRoster(raw: String): List<FriendPolicy.RosterItem> = raw.split("~").mapNotNull {
                val kv = it.split("⋄")
                if (kv.size < 2 || kv[0].isEmpty()) null else FriendPolicy.RosterItem(kv[0], kv[1], kv.getOrNull(2).orEmpty())
            }.distinctBy { it.uin }
            val bl = f.optString("spark_bl").split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val listMode = f.optString("spark_list_mode").takeIf { it == "wl" || it == "bl" } ?: "bl"
            fun parseDaySet(raw: String): Set<String> {
                val parts = raw.split(";")
                return if (parts.firstOrNull() == today.toString()) parts.drop(1).filter { it.isNotEmpty() }.toSet() else emptySet()
            }
            val pokedPrefix = "${FriendPolicy.KEY_SPARK_POKED}_"
            val scopedPokedKeys = scopedNumericKeys(pokedPrefix)
            val hasAnyScopedPoked = scopedPokedKeys.isNotEmpty()
            val legacyPoked = parseDaySet(f.optString(FriendPolicy.KEY_SPARK_POKED))
            val strongSelfUin = selfUin.trim()
                .ifEmpty { f.optString(FriendPolicy.KEY_SPARK_SELF_UIN).trim() }
                .ifEmpty { f.optString("self_uin").trim() }
            val weakFallbackUin = fallbackSelfUin.trim()
            val legacyRoster = decodeRoster(f.optString("roster"))
            val (resolvedSelfUin, poked) = when {
                strongSelfUin.isNotEmpty() -> {
                    val scopedKey = "$pokedPrefix$strongSelfUin"
                    val set = when {
                        f.has(scopedKey) -> parseDaySet(f.optString(scopedKey))
                        // 仅当副本尚未进入按号隔离（不存在任何 spark_poked_* 键）时才回退旧裸键，避免切号后把旧号裸键算到新号
                        !hasAnyScopedPoked -> legacyPoked
                        else -> emptySet()
                    }
                    strongSelfUin to set
                }
                weakFallbackUin.isNotEmpty() && f.has("$pokedPrefix$weakFallbackUin") -> {
                    weakFallbackUin to parseDaySet(f.optString("$pokedPrefix$weakFallbackUin"))
                }
                else -> {
                    // 兼容尚未携带 spark_self_uin 的旧版副本：扫描按账号隔离的今日 spark_poked_<uin>，无分号键时回退旧裸键
                    val scopedToday = scopedPokedKeys.mapNotNull { k ->
                        val set = parseDaySet(f.optString(k))
                        if (set.isNotEmpty()) k.removePrefix(pokedPrefix) to set else null
                    }
                    when {
                        scopedToday.size == 1 -> scopedToday[0]
                        scopedToday.size > 1 -> {
                            val rosterSet = legacyRoster.mapTo(HashSet()) { it.uin }
                            scopedToday.maxByOrNull { (_, s) -> s.count { it in rosterSet } }
                                ?: ("" to if (!hasAnyScopedPoked) legacyPoked else emptySet())
                        }
                        else -> "" to if (!hasAnyScopedPoked) legacyPoked else emptySet()
                    }
                }
            }
            val scopedRosterKeys = scopedNumericKeys("roster_")
            val hasAnyScopedRoster = scopedRosterKeys.isNotEmpty()
            val roster = when {
                resolvedSelfUin.isNotEmpty() && f.has("roster_$resolvedSelfUin") ->
                    decodeRoster(f.optString("roster_$resolvedSelfUin"))
                !hasAnyScopedRoster || resolvedSelfUin.isEmpty() -> legacyRoster
                else -> emptyList()
            }
            val sparksPrefix = "${FriendPolicy.KEY_SPARKS}_"
            val scopedSparksKeys = scopedNumericKeys(sparksPrefix)
            val hasAnyScopedSparks = scopedSparksKeys.isNotEmpty()
            val (sparksRaw, sparksAt) = when {
                resolvedSelfUin.isNotEmpty() && f.has("$sparksPrefix$resolvedSelfUin") ->
                    f.optString("$sparksPrefix$resolvedSelfUin") to (f.optString("${FriendPolicy.KEY_SPARKS_AT}_$resolvedSelfUin").toLongOrNull() ?: 0L)
                !hasAnyScopedSparks || resolvedSelfUin.isEmpty() ->
                    f.optString(FriendPolicy.KEY_SPARKS) to (f.optString(FriendPolicy.KEY_SPARKS_AT).toLongOrNull() ?: 0L)
                else -> "" to 0L
            }
            val sparks: List<SparkEntry> = FriendPolicy.decodeSparks(sparksRaw).let { list ->
                val isToday = sparksAt > 0L && Day.of(sparksAt) == today
                if (isToday) list else list.map { if (it.pokedToday) it.copy(pokedToday = false) else it }
            }
            val skipPrefix = "${FriendPolicy.KEY_SPARK_SKIP}_"
            val hasAnyScopedSkip = scopedNumericKeys(skipPrefix).isNotEmpty()
            val skipped = when {
                resolvedSelfUin.isNotEmpty() && f.has("$skipPrefix$resolvedSelfUin") ->
                    parseDaySet(f.optString("$skipPrefix$resolvedSelfUin"))
                !hasAnyScopedSkip -> parseDaySet(f.optString(FriendPolicy.KEY_SPARK_SKIP))
                else -> emptySet()
            }
            val bySpark = sparks.associateBy { it.uin }
            val byRoster = roster.associateBy { it.uin }
            val uins = LinkedHashSet<String>().apply { roster.forEach { add(it.uin) }; sparks.forEach { add(it.uin) } }
            val rows = uins.map { u ->
                val s = bySpark[u]
                val r = byRoster[u]
                val qqNick = r?.nick?.trim().takeIf { !it.isNullOrBlank() && it != u }.orEmpty()
                val rosterPetNick = r?.petName?.trim().takeIf { !it.isNullOrBlank() && it != u }.orEmpty()
                val sparkPetNick = s?.nick?.trim().takeIf { !it.isNullOrBlank() && it != u }.orEmpty()
                val petNick = sparkPetNick.ifEmpty { rosterPetNick }
                val primaryNick = qqNick.ifEmpty { petNick }.ifEmpty { u }
                val secondaryPetNick = petNick.takeIf { it.isNotEmpty() && it != primaryNick }.orEmpty()
                SparkRow(
                    u,
                    primaryNick,
                    s?.stage ?: SparkStage.UNLIT,
                    s?.days ?: 0,
                    s?.gapDays ?: -1,
                    s?.pokedToday == true,
                    u in poked,
                    !FriendPolicy.listAllows(listMode, bl, u),
                    skippedToday = u in skipped && u !in poked,
                    petNick = secondaryPetNick,
                )
            }
            val excluded = uins.filter { !FriendPolicy.listAllows(listMode, bl, it) }.toSet()
            val (x, y) = SparkPolicy.progress(uins, excluded, poked, resolvedSelfUin)
            return SparkModel(
                rows,
                rows.count { it.stage == SparkStage.LIT && !it.blocked },
                rows.count { it.stage == SparkStage.REKINDLE && !it.blocked },
                x,
                y,
                bl,
                sparksAt,
                listMode,
                skippedToday = rows.count { it.skippedToday && !it.blocked },
            )
        }

        /** 列表筛选与排序（全部好友页）。 */
        fun filter(rows: List<SparkRow>, query: String, chip: String?, sort: String): List<SparkRow> {
            val q = query.trim()
            val base = rows.filter { r ->
                r.matchesQuery(q) && when (chip) {
                    "lit" -> r.stage == SparkStage.LIT && !r.blocked
                    "rekindle" -> r.stage == SparkStage.REKINDLE && !r.blocked
                    "unlit" -> (r.stage == SparkStage.UNLIT || r.stage == SparkStage.UNKNOWN) && !r.blocked
                    "blocked" -> r.blocked
                    else -> true
                }
            }
            return when (sort) {
                "stage" -> base.sortedWith(compareBy<SparkRow> { when (it.stage) { SparkStage.REKINDLE -> 0; SparkStage.LIT -> 1; else -> 2 } }.thenByDescending { it.days })
                else -> base.sortedWith(compareByDescending<SparkRow> { it.days }.thenBy { it.nick })
            }
        }
    }
}

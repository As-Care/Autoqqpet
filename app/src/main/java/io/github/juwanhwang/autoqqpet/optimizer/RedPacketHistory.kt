package io.github.juwanhwang.autoqqpet.optimizer

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * 单条自动抢红包记录（含成功领到金额与未抢到/中止记录）。
 */
data class RedPacketRecord(
    val id: String,
    val atMs: Long,
    val chatType: Int,
    val peerUin: String,
    val peerName: String = "",
    val senderUin: String = "",
    val senderName: String = "",
    val kind: String = KIND_NORMAL,
    val title: String = "",
    val status: String = STATUS_OK,
    val amountFen: Long = 0L,
    val delayMs: Long = 0L,
    val note: String = "",
    val selfUin: String = "",
) {
    val isGrabbed: Boolean get() = status == STATUS_OK && amountFen > 0L

    val isGroup: Boolean get() = chatType == RedPacketPolicy.CHAT_TYPE_GROUP

    val amountYuanText: String get() = RedPacketHistory.formatYuan(amountFen)

    val kindLabel: String
        get() = when (kind) {
            KIND_EXCLUSIVE -> "专属红包"
            KIND_PASSWORD -> "口令红包"
            KIND_VOICE -> "语音红包"
            else -> "普通/拼手气红包"
        }

    val statusLabel: String
        get() = when {
            isGrabbed -> "已抢到"
            status == STATUS_RISK -> "风控中止"
            status == STATUS_FAIL -> "拆包失败"
            else -> "未抢到"
        }

    fun sourceLabel(resolvedPeerName: String = peerName): String {
        val cleanName = resolvedPeerName.trim()
        return when {
            cleanName.isNotEmpty() && peerUin.isNotEmpty() && cleanName != peerUin -> "$cleanName（$peerUin）"
            cleanName.isNotEmpty() -> cleanName
            peerUin.isNotEmpty() -> if (isGroup) "群聊 $peerUin" else "好友 $peerUin"
            else -> if (isGroup) "未知群聊" else "未知好友"
        }
    }

    fun senderLabel(resolvedSenderName: String = senderName): String {
        val cleanName = resolvedSenderName.trim()
        return when {
            cleanName.isNotEmpty() -> cleanName
            senderUin.isNotEmpty() -> senderUin
            else -> "未知"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("at", atMs)
        put("ct", chatType)
        put("pu", peerUin)
        if (peerName.isNotEmpty()) put("pn", peerName)
        if (senderUin.isNotEmpty()) put("su", senderUin)
        if (senderName.isNotEmpty()) put("sn", senderName)
        put("k", kind)
        if (title.isNotEmpty()) put("t", title)
        put("st", status)
        put("fen", amountFen)
        if (delayMs > 0L) put("dl", delayMs)
        if (note.isNotEmpty()) put("nt", note)
        if (selfUin.isNotEmpty()) put("me", selfUin)
    }

    fun encode(): String = toJson().toString()

    companion object {
        const val KIND_NORMAL = "normal"
        const val KIND_EXCLUSIVE = "exclusive"
        const val KIND_PASSWORD = "password"
        const val KIND_VOICE = "voice"

        const val STATUS_OK = "ok"
        const val STATUS_MISSED = "missed"
        const val STATUS_RISK = "risk"
        const val STATUS_FAIL = "fail"

        fun kindCodeOf(kind: RedPacketPolicy.PacketKind): String = when (kind) {
            RedPacketPolicy.PacketKind.EXCLUSIVE -> KIND_EXCLUSIVE
            RedPacketPolicy.PacketKind.PASSWORD -> KIND_PASSWORD
            RedPacketPolicy.PacketKind.VOICE -> KIND_VOICE
            else -> KIND_NORMAL
        }

        fun fromJson(obj: JSONObject?): RedPacketRecord? {
            if (obj == null) return null
            val id = obj.optString("id", "").trim()
            val atMs = obj.optLong("at", 0L)
            if (id.isEmpty() || atMs <= 0L) return null
            return RedPacketRecord(
                id = id,
                atMs = atMs,
                chatType = obj.optInt("ct", RedPacketPolicy.CHAT_TYPE_GROUP),
                peerUin = obj.optString("pu", "").trim(),
                peerName = obj.optString("pn", "").trim(),
                senderUin = obj.optString("su", "").trim(),
                senderName = obj.optString("sn", "").trim(),
                kind = obj.optString("k", KIND_NORMAL).trim().ifBlank { KIND_NORMAL },
                title = obj.optString("t", "").trim(),
                status = obj.optString("st", STATUS_MISSED).trim().ifBlank { STATUS_MISSED },
                amountFen = obj.optLong("fen", 0L).coerceAtLeast(0L),
                delayMs = obj.optLong("dl", 0L).coerceAtLeast(0L),
                note = obj.optString("nt", "").trim(),
                selfUin = obj.optString("me", "").trim(),
            )
        }

        fun parse(raw: String?): RedPacketRecord? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

/** 抢红包统计聚合结果（供「领取统计」卡片与「抢红包金额统计」详情页共用）。 */
data class RedPacketStats(
    val yearFilter: Int?,
    val availableYears: List<Int>,
    val totalFen: Long,
    val grabbedCount: Int,
    val missedCount: Int,
    val todayFen: Long,
    val todayCount: Int,
    val weekFen: Long,
    val weekCount: Int,
    val records: List<RedPacketRecord>,
    val allRecordCount: Int,
) {
    val scopeLabel: String get() = if (yearFilter == null) "全部" else "${yearFilter} 年"
    val totalYuanText: String get() = RedPacketHistory.formatYuan(totalFen)
    val todayYuanText: String get() = RedPacketHistory.formatYuan(todayFen)
    val weekYuanText: String get() = RedPacketHistory.formatYuan(weekFen)
    val averageYuanText: String
        get() = if (grabbedCount <= 0) "0.00" else "%.2f".format(Locale.US, (totalFen / 100.0) / grabbedCount)
}

/**
 * 自动抢红包历史记录序列化、合并去重、按年/周/日统计与文本导出（纯逻辑，零 Android 依赖）。
 */
object RedPacketHistory {

    const val MAX_RECORDS = 2_000
    const val LOCAL_BUFFER_CAP = 100

    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun formatYuan(fen: Long): String = "%.2f".format(Locale.US, fen.coerceAtLeast(0L) / 100.0)

    fun formatTime(atMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(atMs).atZone(zone).format(TIME_FMT)

    fun parseList(raw: String?): List<RedPacketRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<RedPacketRecord>(arr.length())
            for (i in 0 until arr.length()) {
                RedPacketRecord.fromJson(arr.optJSONObject(i))?.let { out += it }
            }
            out.sortedByDescending { it.atMs }
        }.getOrDefault(emptyList())
    }

    fun encodeList(records: List<RedPacketRecord>): String = JSONArray().apply {
        records.forEach { put(it.toJson()) }
    }.toString()

    /**
     * 合并记录：按 `id`（即 `billNo`）去重，过滤早于等于 `clearedAtMs` 的已清空历史，按时间倒序并截断到 [cap]。
     * 若同一 `id` 出现多次，优先保留成功抢到的记录（金额更大或信息更完整者）。
     */
    fun mergeRecords(
        existing: List<RedPacketRecord>,
        incoming: List<RedPacketRecord>,
        clearedAtMs: Long = 0L,
        cap: Int = MAX_RECORDS,
    ): List<RedPacketRecord> {
        val byId = LinkedHashMap<String, RedPacketRecord>()
        fun putOne(r: RedPacketRecord) {
            if (clearedAtMs > 0L && r.atMs <= clearedAtMs) return
            val cur = byId[r.id]
            if (cur == null) {
                byId[r.id] = r
                return
            }
            val pickNew = when {
                r.isGrabbed && !cur.isGrabbed -> true
                !r.isGrabbed && cur.isGrabbed -> false
                r.amountFen != cur.amountFen -> r.amountFen > cur.amountFen
                else -> r.atMs >= cur.atMs
            }
            val winner = if (pickNew) r else cur
            val loser = if (pickNew) cur else r
            byId[r.id] = winner.copy(
                peerName = winner.peerName.ifBlank { loser.peerName },
                senderName = winner.senderName.ifBlank { loser.senderName },
                title = winner.title.ifBlank { loser.title },
            )
        }
        existing.forEach(::putOne)
        incoming.forEach(::putOne)
        return byId.values
            .sortedWith(compareByDescending<RedPacketRecord> { it.atMs }.thenByDescending { it.id })
            .take(cap.coerceAtLeast(1))
    }

    /** 汇总「今日 / 本周 / 指定年份或全部累计 / 单个平均 / 未抢到」统计。 */
    fun summarize(
        allRecords: List<RedPacketRecord>,
        yearFilter: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): RedPacketStats {
        val sorted = allRecords.sortedByDescending { it.atMs }
        val todayDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val todayStartMs = todayDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val weekStartDate = todayDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val weekStartMs = weekStartDate.atStartOfDay(zone).toInstant().toEpochMilli()

        val years = LinkedHashSet<Int>()
        years += todayDate.year
        var todayFen = 0L
        var todayCount = 0
        var weekFen = 0L
        var weekCount = 0

        val filtered = ArrayList<RedPacketRecord>(sorted.size)
        var totalFen = 0L
        var grabbedCount = 0
        var missedCount = 0

        for (r in sorted) {
            val date: LocalDate = Instant.ofEpochMilli(r.atMs).atZone(zone).toLocalDate()
            years += date.year
            if (r.isGrabbed) {
                if (r.atMs >= todayStartMs) {
                    todayFen += r.amountFen
                    todayCount++
                }
                if (r.atMs >= weekStartMs) {
                    weekFen += r.amountFen
                    weekCount++
                }
            }
            if (yearFilter == null || date.year == yearFilter) {
                filtered += r
                if (r.isGrabbed) {
                    totalFen += r.amountFen
                    grabbedCount++
                } else {
                    missedCount++
                }
            }
        }

        return RedPacketStats(
            yearFilter = yearFilter,
            availableYears = years.sortedDescending(),
            totalFen = totalFen,
            grabbedCount = grabbedCount,
            missedCount = missedCount,
            todayFen = todayFen,
            todayCount = todayCount,
            weekFen = weekFen,
            weekCount = weekCount,
            records = filtered,
            allRecordCount = sorted.size,
        )
    }

    /** 导出为可读纯文本记录（支持直接复制、分享或保存为 .txt）。 */
    fun exportText(
        stats: RedPacketStats,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        groupNames: Map<String, String> = emptyMap(),
        friendNames: Map<String, String> = emptyMap(),
    ): String = buildString {
        appendLine("【Autoqqpet 抢红包金额统计】")
        appendLine("范围：${stats.scopeLabel}")
        appendLine("累计总额：${stats.totalYuanText} 元")
        appendLine("累计数量：${stats.grabbedCount} 笔")
        appendLine("单个平均：${stats.averageYuanText} 元")
        appendLine("未抢到：${stats.missedCount} 次")
        appendLine("今日：${stats.todayYuanText} 元（${stats.todayCount} 笔）")
        appendLine("本周：${stats.weekYuanText} 元（${stats.weekCount} 笔）")
        appendLine("导出时间：${formatTime(nowMs, zone)}")
        appendLine()
        appendLine("【领取明细（共 ${stats.records.size} 条）】")
        if (stats.records.isEmpty()) {
            appendLine("（暂无记录）")
        } else {
            stats.records.forEachIndexed { idx, r ->
                val resolvedPeer = r.peerName.ifBlank {
                    if (r.isGroup) groupNames[r.peerUin].orEmpty() else friendNames[r.peerUin].orEmpty()
                }
                val resolvedSender = r.senderName.ifBlank { friendNames[r.senderUin].orEmpty() }
                val amountOrStatus = if (r.isGrabbed) "¥${r.amountYuanText}" else r.statusLabel
                val chatTag = if (r.isGroup) "群聊" else "私聊"
                val extra = buildList {
                    if (r.title.isNotEmpty()) add("「${r.title}」")
                    if (!r.isGrabbed && r.note.isNotEmpty()) add(r.note)
                    if (r.delayMs > 0L) add("延迟 ${r.delayMs}ms")
                }.joinToString(" · ")
                append("${idx + 1}. [${formatTime(r.atMs, zone)}] $amountOrStatus | $chatTag：${r.sourceLabel(resolvedPeer)} | 发送人：${r.senderLabel(resolvedSender)} | ${r.kindLabel}")
                if (extra.isNotEmpty()) append(" | $extra")
                appendLine()
            }
        }
    }
}

/**
 * 单条抢红包独立运行日志（覆盖跳过原因、通知栏推送唤醒、后台/息屏保活、监听绑定与拆包全过程）。
 */
data class RedPacketLogEntry(
    val atMs: Long,
    val cat: String,
    val source: String = SRC_QQ,
    val text: String,
) {
    val catLabel: String
        get() = when (cat) {
            CAT_GRAB -> "拆包"
            CAT_SKIP -> "跳过"
            CAT_WAKE -> "唤醒/监听"
            CAT_SWEEP -> "补领"
            else -> "运行"
        }

    val sourceLabel: String get() = if (source == SRC_APP) "本机" else "QQ"

    fun toJson(): JSONObject = JSONObject()
        .put("at", atMs)
        .put("c", cat)
        .put("s", source)
        .put("t", text)

    companion object {
        const val CAT_GRAB = "grab"
        const val CAT_SKIP = "skip"
        const val CAT_WAKE = "wake"
        const val CAT_SWEEP = "sweep"

        const val SRC_QQ = "qq"
        const val SRC_APP = "app"

        fun fromJson(obj: JSONObject?): RedPacketLogEntry? {
            if (obj == null) return null
            val at = obj.optLong("at", 0L)
            val text = obj.optString("t", "").trim()
            if (at <= 0L || text.isEmpty()) return null
            val cat = obj.optString("c", CAT_GRAB).trim().ifBlank { CAT_GRAB }
            val src = obj.optString("s", SRC_QQ).trim().ifBlank { SRC_QQ }
            return RedPacketLogEntry(atMs = at, cat = cat, source = src, text = text)
        }
    }
}

/** 抢红包独立滚动运行日志编解码、双端合并去重与复制格式化（纯函数，零 Android 依赖）。 */
object RedPacketLogCodec {

    const val MAX_ENTRIES = 240
    private val SHORT_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.US)

    fun formatShortTime(atMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(atMs).atZone(zone).format(SHORT_TIME_FMT)

    fun parseList(raw: String?): List<RedPacketLogEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<RedPacketLogEntry>(arr.length())
            for (i in 0 until arr.length()) {
                RedPacketLogEntry.fromJson(arr.optJSONObject(i))?.let { out += it }
            }
            out.sortedByDescending { it.atMs }
        }.getOrDefault(emptyList())
    }

    fun encodeList(entries: List<RedPacketLogEntry>): String = JSONArray().apply {
        entries.forEach { put(it.toJson()) }
    }.toString()

    fun merge(
        existing: List<RedPacketLogEntry>,
        incoming: List<RedPacketLogEntry>,
        clearedAtMs: Long = 0L,
        cap: Int = MAX_ENTRIES,
    ): List<RedPacketLogEntry> {
        val seen = LinkedHashMap<String, RedPacketLogEntry>()
        fun addOne(e: RedPacketLogEntry) {
            if (clearedAtMs > 0L && e.atMs <= clearedAtMs) return
            val key = "${e.atMs}|${e.source}|${e.cat}|${e.text}"
            seen.putIfAbsent(key, e)
        }
        existing.forEach(::addOne)
        incoming.forEach(::addOne)
        return seen.values
            .sortedWith(compareByDescending<RedPacketLogEntry> { it.atMs }.thenBy { it.source })
            .take(cap.coerceAtLeast(1))
    }

    fun formatForCopy(
        entries: List<RedPacketLogEntry>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = buildString {
        appendLine("【Autoqqpet 抢红包运行日志（共 ${entries.size} 条，最新在前）】")
        if (entries.isEmpty()) {
            appendLine("（暂无运行日志）")
        } else {
            entries.forEach { e ->
                appendLine("[${formatShortTime(e.atMs, zone)}] [${e.sourceLabel}/${e.catLabel}] ${e.text}")
            }
        }
    }
}

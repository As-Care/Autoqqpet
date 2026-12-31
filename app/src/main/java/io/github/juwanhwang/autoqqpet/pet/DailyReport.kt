package io.github.juwanhwang.autoqqpet.pet

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * 每日报告（纯函数）：次数、时长、金币净变化、实收奖励、雇佣支出、决策分布。
 * 字段名是对前端的契约（docs/CONTRACT.md §2.6），改名要同步改契约。
 */
object DailyReport {

    /**
     * 暂时状态值（2026-10-19 用户定性）：心情/体力/清洁是状态、不是收益。
     * 记录照旧进 rewards，但用户可见的实收展示（收益卡明细、报告摘要）一律滤掉。
     */
    val STATUS_REWARD_NAMES = setOf("心情值", "体力值", "清洁值")

    fun isStatusReward(name: String): Boolean = name in STATUS_REWARD_NAMES

    fun build(
        day: Int,
        counts: Map<String, Int>,
        studyWorkMin: Int,
        adventureMin: Int,
        goldStart: Int,
        goldEnd: Int,
        rewards: Map<String, Int>,
        decisions: Map<String, Int> = emptyMap(),
        goldExternalOut: Int = 0,
    ): String {
        val extOut = goldExternalOut.coerceAtLeast(0)
        val o = JSONObject()
        o.put("day", LocalDate.ofEpochDay(day.toLong()).toString())
        o.put("study", counts["study"] ?: 0)
        o.put("work", counts["work"] ?: 0)
        o.put("adventure", counts["adventure"] ?: 0)
        o.put("pk", counts["pk"] ?: 0)
        o.put("pk_win", counts["pk_win"] ?: 0)
        o.put("recall", counts["recall"] ?: 0)
        o.put("hire", counts["hire"] ?: 0)
        o.put("hire_spent", counts["hire_spent"] ?: 0)
        o.put("friend_care", counts["friend_care"] ?: 0)
        o.put("coinbag", counts["coinbag"] ?: 0)
        o.put("coinbag_gold", counts["coinbag_gold"] ?: 0)
        val cardStudy = (counts[DailyStore.COUNT_CARD_DROP_STUDY] ?: 0).coerceAtLeast(0)
        val cardWork = (counts[DailyStore.COUNT_CARD_DROP_WORK] ?: 0).coerceAtLeast(0)
        val cardTotal = maxOf((counts[DailyStore.COUNT_CARD_DROP] ?: 0).coerceAtLeast(0), cardStudy + cardWork)
        o.put("card_drop", cardTotal)
        o.put("card_drop_study", cardStudy)
        o.put("card_drop_work", cardWork)
        o.put("checkin", counts["checkin"] ?: 0)
        o.put("study_work_min", studyWorkMin)
        o.put("adventure_min", adventureMin)
        o.put("gold_start", goldStart)
        o.put("gold_end", goldEnd)
        o.put("gold_external_out", extOut)
        o.put("gold_delta", GoldBaseline.netDelta(goldStart, goldEnd, extOut))
        o.put("rewards", JSONObject().apply { rewards.forEach { (k, v) -> put(k, v) } })
        o.put("decisions", JSONObject().apply { decisions.entries.sortedByDescending { it.value }.take(8).forEach { put(it.key, it.value) } })
        return o.toString()
    }

    /** 一行人读摘要（日志与通知用）。 */
    fun oneLine(json: String): String = runCatching {
        val o = JSONObject(json)
        val rw = o.optJSONObject("rewards")
        val rewards = rw?.keys()?.asSequence()?.filter { !isStatusReward(it) }?.joinToString(" ") { "$it+${rw.optInt(it)}" }.orEmpty()
        val extOut = o.optInt("gold_external_out", 0)
        val cardStudy = o.optInt("card_drop_study", 0).coerceAtLeast(0)
        val cardWork = o.optInt("card_drop_work", 0).coerceAtLeast(0)
        val cardTotal = maxOf(o.optInt("card_drop", 0).coerceAtLeast(0), cardStudy + cardWork)
        val cardText = when {
            cardTotal <= 0 -> ""
            cardStudy > 0 || cardWork > 0 -> " 纪念卡$cardTotal(学$cardStudy/工$cardWork)"
            else -> " 纪念卡$cardTotal"
        }
        "${o.optString("day")} 学${o.optInt("study")} 工${o.optInt("work")} 冒险${o.optInt("adventure")} PK${o.optInt("pk")}" +
            " 学工${o.optInt("study_work_min")}min 金币${signed(o.optInt("gold_delta"))}" +
            cardText +
            (if (extOut > 0) " 场外-$extOut" else "") +
            (if (o.optInt("hire_spent") > 0) " 雇佣-${o.optInt("hire_spent")}" else "") +
            (if (rewards.isNotEmpty()) " 实收[$rewards]" else "")
    }.getOrDefault("")

    private fun signed(v: Int) = if (v >= 0) "+$v" else "$v"

    const val MAX_HISTORY_DAYS = 30

    /** 把一份日报压缩进历史列表（省略仅排障用的 decisions 字段，控制快照体积）。 */
    fun compactForHistory(json: String): JSONObject? = runCatching {
        val o = JSONObject(json)
        if (o.optString("day").isBlank()) return@runCatching null
        o.remove("decisions")
        o
    }.getOrNull()

    /** 追加一份日报到近 [maxDays] 天历史 JSON 数组：同日覆盖、按日期降序排列、超出裁剪。 */
    fun appendHistory(existingArrayJson: String, reportJson: String, maxDays: Int = MAX_HISTORY_DAYS): String {
        val incoming = compactForHistory(reportJson) ?: return existingArrayJson
        val byDay = LinkedHashMap<String, JSONObject>()
        runCatching {
            val arr = JSONArray(existingArrayJson)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val d = item.optString("day").trim()
                if (d.isNotEmpty()) byDay[d] = item
            }
        }
        val day = incoming.optString("day").trim()
        if (day.isNotEmpty()) byDay[day] = incoming
        val sorted = byDay.entries.sortedByDescending { it.key }.take(maxDays.coerceAtLeast(1))
        return JSONArray().apply { sorted.forEach { put(it.value) } }.toString()
    }

    /** 合并两份近 30 天战报历史 JSON 数组：按日期并集去重（后者同日优先）、按日期降序裁剪至 [maxDays] 天。 */
    fun mergeHistories(firstArrayJson: String, secondArrayJson: String, maxDays: Int = MAX_HISTORY_DAYS): String {
        val byDay = LinkedHashMap<String, JSONObject>()
        fun absorb(raw: String) {
            if (raw.isBlank()) return
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val d = item.optString("day").trim()
                    if (d.isNotEmpty()) {
                        item.remove("decisions")
                        byDay[d] = item
                    }
                }
            }
        }
        absorb(firstArrayJson)
        absorb(secondArrayJson)
        val sorted = byDay.entries.sortedByDescending { it.key }.take(maxDays.coerceAtLeast(1))
        return JSONArray().apply { sorted.forEach { put(it.value) } }.toString()
    }
}

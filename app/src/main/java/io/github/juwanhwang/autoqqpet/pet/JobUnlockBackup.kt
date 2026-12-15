package io.github.juwanhwang.autoqqpet.pet

import org.json.JSONObject

/** QQ 本地和模块主存共用的解锁账本合并规则。跨天只保留请求与最近一次结果。 */
internal object JobUnlockBackup {
    const val PREFIX = "job_unlock_"
    val dailyFields = setOf("spent", "count", "attempts", "observed")

    fun requests(raw: String?): JSONObject =
        if (raw.isNullOrBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrElse { JSONObject() }

    /** 每节点只保留最新请求。相同的登记时间优先保留核销标记，防止旧广播恢复已处理的请求。 */
    fun mergeInto(target: JSONObject, source: JSONObject, includeToday: Boolean) {
        source.keys().forEach { key ->
            if (!key.startsWith(PREFIX)) return@forEach
            val field = key.removePrefix(PREFIX).substringBefore(':')
            if (!includeToday && field in dailyFields) return@forEach
            when (field) {
                "spent", "observed" -> target.put(key, maxOf(target.optLong(key), source.optLong(key)))
                "count" -> target.put(key, maxOf(target.optInt(key), source.optInt(key)))
                "attempts" -> target.put(key, DailyStore.mergePairsMax(target.optString(key), source.optString(key)))
                "last_at" -> if (source.optLong(key) > target.optLong(key)) {
                    val text = key.replaceFirst("last_at", "last_text")
                    target.put(key, source.optLong(key)).put(text, source.optString(text))
                }
                "pending" -> {
                    val local = requests(target.optString(key))
                    val backup = requests(source.optString(key))
                    for (nodeKey in backup.keys()) {
                        val entry = backup.optJSONObject(nodeKey) ?: continue
                        val at = entry.optLong("at")
                        val oldAt = local.optJSONObject(nodeKey)?.optLong("at") ?: 0L
                        if (at > oldAt || at == oldAt && entry.optBoolean("closed")) local.put(nodeKey, entry)
                    }
                    target.put(key, local.toString())
                }
            }
        }
    }
}

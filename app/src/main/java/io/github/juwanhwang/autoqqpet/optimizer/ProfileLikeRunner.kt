package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.service.ProfileFriend
import io.github.juwanhwang.autoqqpet.pet.service.ProfileLikeApi
import io.github.juwanhwang.autoqqpet.pet.service.ProfileLikeSendResult
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/** 名片赞后端抽象（生产接 [ProfileLikeApi]，单测接假实现）。 */
interface ProfileLikeClient {
    fun isLoggedIn(): Boolean
    fun currentAccountUin(): String?
    fun isSvip(): Boolean
    fun sendFavoriteBatch(targetUin: String, count: Int): ProfileLikeSendResult
}

/**
 * 多 QQ 号独立点赞名单编解码：
 * 存在 `SettingKeys.PROFILE_LIKE_TARGETS` 中，格式 `{"<selfUin>":["friend1","friend2",...]}`。
 * 同一个 QQ 里切换主号/副号时，每个账号各自维护一份已勾选好友列表，互不覆盖。
 */
object ProfileLikeTargets {

    fun parse(json: String?): Map<String, List<String>> {
        if (json.isNullOrBlank()) return emptyMap()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, List<String>>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val acc = keys.next().trim()
            if (acc.isEmpty() || !acc.all(Char::isDigit)) continue
            val arr = root.optJSONArray(acc) ?: continue
            val list = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val u = arr.optString(i, "").trim()
                if (u.isNotEmpty() && u.all(Char::isDigit) && u != acc) list += u
            }
            if (list.isNotEmpty()) out[acc] = list.toList()
        }
        return out
    }

    fun encode(map: Map<String, List<String>>): String {
        val root = JSONObject()
        for ((acc, list) in map) {
            val cleanAcc = acc.trim()
            if (cleanAcc.isEmpty() || !cleanAcc.all(Char::isDigit)) continue
            val clean = list.map { it.trim() }.filter { it.isNotEmpty() && it.all(Char::isDigit) && it != cleanAcc }.distinct()
            if (clean.isNotEmpty()) root.put(cleanAcc, JSONArray(clean))
        }
        return root.toString()
    }

    fun targetsFor(json: String?, selfUin: String): List<String> =
        if (selfUin.isBlank()) emptyList() else parse(json)[selfUin.trim()].orEmpty()

    fun updateFor(json: String?, selfUin: String, targets: Collection<String>): String {
        val cleanAcc = selfUin.trim()
        if (cleanAcc.isEmpty() || !cleanAcc.all(Char::isDigit)) return json.orEmpty()
        val m = LinkedHashMap(parse(json))
        val clean = targets.map { it.trim() }.filter { it.isNotEmpty() && it.all(Char::isDigit) && it != cleanAcc }.distinct()
        if (clean.isEmpty()) m.remove(cleanAcc) else m[cleanAcc] = clean
        return encode(m)
    }
}

/** 好友名单缓存快照（供 UI 勾选好友使用，按账号存）。 */
data class ProfileFriendSnapshot(
    val selfUin: String,
    val svip: Boolean,
    val fetchedAt: Long,
    val friends: List<ProfileFriend>,
) {
    fun encode(): String = JSONObject().apply {
        put("uin", selfUin)
        put("svip", svip)
        put("at", fetchedAt)
        put("friends", JSONArray().apply {
            friends.forEach { put(JSONObject().put("u", it.uin).put("n", it.name)) }
        })
    }.toString()

    companion object {
        fun parse(json: String?): ProfileFriendSnapshot? {
            if (json.isNullOrBlank()) return null
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val uin = o.optString("uin", "").trim()
            if (uin.isEmpty()) return null
            val svip = o.optBoolean("svip", false)
            val at = o.optLong("at", 0L)
            val arr = o.optJSONArray("friends") ?: JSONArray()
            val list = ArrayList<ProfileFriend>(arr.length())
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val u = f.optString("u", "").trim()
                if (u.isEmpty()) continue
                val n = f.optString("n", "").trim().ifBlank { u }
                list += ProfileFriend(u, n)
            }
            return ProfileFriendSnapshot(uin, svip, at, list)
        }
    }
}

/** 每日定时任务的纯时间计算（今日未执行且已过设定点时立即 15s 后补跑，避免重启或微调设置漏跑一整天）。 */
object ProfileLikeSchedule {
    const val MIN_STAGGER_GAP_MS = 60_000L
    const val CATCHUP_DELAY_MS = 15_000L

    fun nextTriggerAtMillis(
        nowMillis: Long,
        atMinutesOfDay: Int,
        doneToday: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
        catchUpToday: Boolean = true,
    ): Long {
        val m = atMinutesOfDay.coerceIn(0, 1439)
        val hour = m / 60
        val minute = m % 60
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val todaySlot = now.toLocalDate().atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
        if (!doneToday) {
            if (todaySlot > nowMillis) return todaySlot
            if (catchUpToday) return nowMillis + CATCHUP_DELAY_MS
        }
        return now.toLocalDate().plusDays(1).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    }

    /**
     * 错峰保护：若目标触发时刻与另一独立后台任务相距不足 [minGapMs]（默认 1 分钟），
     * 则顺延到 `max(targetMillis, avoidMillis) + minGapMs + extraMs`，既防撞车又不过度延迟。
     */
    fun staggerAwayFrom(
        targetMillis: Long,
        avoidMillis: Long,
        minGapMs: Long = MIN_STAGGER_GAP_MS,
        extraMs: Long = 0L,
    ): Long {
        if (avoidMillis <= 0L || minGapMs <= 0L) return targetMillis
        return if (kotlin.math.abs(targetMillis - avoidMillis) < minGapMs) {
            maxOf(targetMillis, avoidMillis) + minGapMs + extraMs.coerceAtLeast(0L)
        } else {
            targetMillis
        }
    }
}

/**
 * 好友名片赞执行器（独立于宠物托管主开关，支持多 QQ 号独立名单与每日去重）：
 *  - 自动判断当前登录 QQ 是否为 SVIP：SVIP 点满 20 赞（分 10 + 10 两批），普通号点满 10 赞（1 批 10 赞）；
 *  - 好友之间自动加拟人随机间隔（1.2~2.8s），两批之间加 0.8~1.5s 间隔，避免连发脉冲；
 *  - 定时执行按 `profile_like_done_<selfUin>` 每日去重；手动点击始终强制给所有已勾选好友发赞。
 */
class ProfileLikeRunner(
    private val daily: DailyStore?,
    private val client: ProfileLikeClient,
    private val inFlight: AtomicBoolean = AtomicBoolean(false),
    private val sleeper: (Long) -> Unit = { ms ->
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    },
    private val rng: Random = Random.Default,
) {
    data class Result(
        val selfUin: String,
        val svip: Boolean,
        val likesPerFriend: Int,
        val totalTargets: Int,
        val sentTargets: Int,
        val failedTargets: Int,
        val skipped: Boolean,
        val summary: String,
    )

    companion object {
        fun doneKey(selfUin: String): String = "profile_like_done_${selfUin.trim()}"

        fun clientOf(api: ProfileLikeApi): ProfileLikeClient = object : ProfileLikeClient {
            override fun isLoggedIn(): Boolean = api.isLoggedIn()
            override fun currentAccountUin(): String? = api.currentAccountUin()
            override fun isSvip(): Boolean = api.isSvip()
            override fun sendFavoriteBatch(targetUin: String, count: Int): ProfileLikeSendResult =
                api.sendFavoriteBatch(targetUin, count)
        }
    }

    fun run(
        targetsJson: String?,
        manual: Boolean,
        nameLookup: Map<String, String> = emptyMap(),
        onProgress: (String) -> Unit = {},
    ): Result {
        if (!inFlight.compareAndSet(false, true)) {
            return Result("", false, 0, 0, 0, 0, skipped = true, summary = "已有一轮名片赞正在执行")
        }
        try {
            if (!client.isLoggedIn()) {
                return Result("", false, 0, 0, 0, 0, skipped = true, summary = "QQ 当前未登录，已跳过点赞")
            }
            val selfUin = client.currentAccountUin().orEmpty()
            if (selfUin.isEmpty()) {
                return Result("", false, 0, 0, 0, 0, skipped = true, summary = "未能获取当前登录 QQ 号")
            }
            val dKey = doneKey(selfUin)
            if (!manual && (daily?.count(dKey) ?: 0) > 0) {
                return Result(selfUin, false, 0, 0, 0, 0, skipped = true, summary = "QQ $selfUin 今日自动名片赞已完成")
            }
            val targets = ProfileLikeTargets.targetsFor(targetsJson, selfUin)
            if (targets.isEmpty()) {
                val hint = if (manual) "当前账号（$selfUin）还没有勾选点赞好友，请先在「好友名片赞」里勾选" else "当前账号（$selfUin）未配置点赞好友，已跳过"
                return Result(selfUin, false, 0, 0, 0, 0, skipped = true, summary = hint)
            }
            val svip = client.isSvip()
            val likesPerFriend = if (svip) ProfileLikeApi.LIKES_SVIP else ProfileLikeApi.LIKES_NORMAL
            val batches = if (svip) listOf(10, 10) else listOf(10)
            val vipTag = if (svip) "SVIP·20赞/人" else "普通·10赞/人"

            var sent = 0
            var failed = 0
            targets.forEachIndexed { idx, friendUin ->
                if (!client.isLoggedIn()) {
                    return Result(
                        selfUin, svip, likesPerFriend, targets.size, sent, failed + (targets.size - idx),
                        skipped = false,
                        summary = "QQ 中途掉线，已停止点赞（已完成 $sent/${targets.size} 人）",
                    )
                }
                val label = nameLookup[friendUin]?.takeIf { it.isNotBlank() } ?: friendUin
                onProgress("正在给 $label 点赞（${idx + 1}/${targets.size}，$vipTag）…")
                var ok = true
                for ((bIdx, cnt) in batches.withIndex()) {
                    if (bIdx > 0) sleeper(rng.nextLong(600L, 1_100L))
                    when (client.sendFavoriteBatch(friendUin, cnt)) {
                        is ProfileLikeSendResult.Sent -> Unit
                        is ProfileLikeSendResult.Failed -> { ok = false; break }
                    }
                }
                if (ok) sent++ else failed++
                if (idx < targets.lastIndex) {
                    sleeper(rng.nextLong(900L, 1_800L))
                }
            }
            if (sent > 0) daily?.increment(dKey)
            val summary = if (failed == 0) {
                "已完成名片赞：$sent/${targets.size} 人（$vipTag，账号 $selfUin）"
            } else {
                "名片赞结束：成功 $sent / 失败 $failed（共 ${targets.size} 人，$vipTag，账号 $selfUin）"
            }
            return Result(selfUin, svip, likesPerFriend, targets.size, sent, failed, skipped = false, summary = summary)
        } finally {
            inFlight.set(false)
        }
    }
}

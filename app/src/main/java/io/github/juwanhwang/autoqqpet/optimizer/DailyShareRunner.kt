package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.DailyShareArk
import io.github.juwanhwang.autoqqpet.pet.DailyShareClaim
import io.github.juwanhwang.autoqqpet.pet.DailySharePanel
import io.github.juwanhwang.autoqqpet.pet.DailyShareStatus
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.service.DailyShareApi
import io.github.juwanhwang.autoqqpet.pet.service.DailyShareSendResult
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** 每日分享后端操作抽象（生产接 [DailyShareApi]，单测接假实现）。 */
interface DailyShareClient {
    fun fetchPanel(): PetResult<DailySharePanel?>
    fun fetchArk(shareKey: String): PetResult<DailyShareArk?>
    fun sendArk(friendUin: String, arkJson: String): DailyShareSendResult
    fun reportShare(shareToken: String, friendUin: String): PetResult<DailySharePanel?>
    fun claimAward(): PetResult<DailyShareClaim>
}

/** 每日分享定时排程的纯时间计算：手机本地时间每天 00:10 起，每小时第 10 分钟检查一次；当日确认领完则直接跳到次日 00:10。 */
object DailyShareSchedule {
    const val CHECK_MINUTE = 10

    fun nextCheckAtMillis(
        nowMillis: Long,
        claimedToday: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        if (claimedToday) {
            return now.toLocalDate().plusDays(1).atTime(0, CHECK_MINUTE).atZone(zone).toInstant().toEpochMilli()
        }
        val thisHour = now.withMinute(CHECK_MINUTE).withSecond(0).withNano(0)
        val next = if (thisHour.toInstant().toEpochMilli() > nowMillis) thisHour else thisHour.plusHours(1)
        return next.toInstant().toEpochMilli()
    }

    /**
     * 一轮定时检查跑完后的下一次排程时刻：
     * 若系统闹钟提前了几秒唤醒（如 01:09:57 醒来跑 01:10 那一槽），以 [firedSlotMillis] 为下界推进到下一槽（02:10），
     * 避免几秒后重复触发同一小时的检查。
     */
    fun nextAfterRun(
        nowMillis: Long,
        firedSlotMillis: Long,
        claimedToday: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        if (claimedToday) return nextCheckAtMillis(nowMillis, claimedToday = true, zone = zone)
        val anchor = if (firedSlotMillis > 0L && nowMillis < firedSlotMillis) firedSlotMillis else nowMillis
        return nextCheckAtMillis(anchor, claimedToday = false, zone = zone)
    }
}

/**
 * 每日分享领奖状态机（纯业务逻辑 + 并发保护，手动与定时共用）：
 *  - 先查服务端面板状态（0x9f34_1）：
 *    1. `已领取`（status=2）→ 记今日已完成，停当天后续自动检查；
 *    2. `可领取`（status=1）→ 绝不重复给好友发消息，直接领奖（0x9ef6_1）；
 *    3. `待分享`（status=0）→ 拉 Ark（0x9ef4_1）→ QQNT 后台发给指定好友 → 上报分享（0x9ef5_1）→ 核对可领取 → 领奖（0x9ef6_1）；
 *  - 任一步超时或结果不明确 → 保持「待确认」，绝不盲目重发，下一次执行必先查面板状态再决定。
 */
class DailyShareRunner(
    private val daily: DailyStore,
    private val client: DailyShareClient,
    private val inFlight: AtomicBoolean = AtomicBoolean(false),
    private val todayProvider: () -> Int = { Day.today() },
) {
    enum class Outcome {
        CLAIMED,
        ALREADY_CLAIMED,
        NO_TARGET,
        UNCONFIRMED,
        FAILED,
        SHARE_OK_CLAIM_FAILED,
        BUSY,
    }

    data class Result(
        val outcome: Outcome,
        val completedToday: Boolean,
        val summary: String,
        val sentMessage: Boolean = false,
        val newlyClaimed: Boolean = false,
    )

    fun isDoneToday(): Boolean = daily.count(KEY_DONE) > 0

    fun isUnconfirmedToday(): Boolean = daily.count(KEY_UNCONFIRMED) > 0

    fun run(
        targetUin: String,
        targetName: String,
        manual: Boolean,
        onProgress: (String) -> Unit = {},
    ): Result {
        if (!inFlight.compareAndSet(false, true)) {
            return Result(
                outcome = Outcome.BUSY,
                completedToday = isDoneToday(),
                summary = "每日分享正在执行中，请稍候",
            )
        }
        try {
            return execute(targetUin.trim(), targetName.trim(), manual, onProgress)
        } finally {
            inFlight.set(false)
        }
    }

    private fun execute(
        targetUin: String,
        targetName: String,
        manual: Boolean,
        onProgress: (String) -> Unit,
    ): Result {
        val startDay = todayProvider()
        if (!manual && isDoneToday()) {
            return Result(
                outcome = Outcome.ALREADY_CLAIMED,
                completedToday = true,
                summary = "今日已完成每日分享领奖",
            )
        }

        val targetLabel = displayTarget(targetUin, targetName)
        onProgress("正在查询今日分享状态…")
        val panelRes = client.fetchPanel()
        val panel = panelRes.getOrNull()
        if (panelRes !is PetResult.Ok || panel == null) {
            markUnconfirmed(startDay)
            val detail = if (panelRes is PetResult.Ok) "服务端未返回有效状态" else panelRes.describe()
            return Result(
                outcome = Outcome.UNCONFIRMED,
                completedToday = false,
                summary = "状态待确认：查询今日分享状态失败（$detail），未发送分享，下次将先核对状态",
            )
        }

        return when (panel.status) {
            DailyShareStatus.CLAIMED -> {
                markCompleted(startDay, newlyClaimed = false)
                Result(
                    outcome = Outcome.ALREADY_CLAIMED,
                    completedToday = true,
                    summary = "今日已完成分享并领取奖励，今天不再重复执行",
                )
            }

            DailyShareStatus.UNKNOWN -> {
                markUnconfirmed(startDay)
                Result(
                    outcome = Outcome.UNCONFIRMED,
                    completedToday = false,
                    summary = "状态待确认：无法识别当前分享状态，未发送分享",
                )
            }

            DailyShareStatus.CLAIMABLE -> {
                claimAfterShare(
                    startDay = startDay,
                    sharePrefix = "今日已分享（跳过重复发送）",
                    panelHint = panel.rewardSummary,
                    sentMessage = false,
                    onProgress = onProgress,
                )
            }

            DailyShareStatus.UNSHARED -> {
                if (targetUin.isEmpty() || !targetUin.all(Char::isDigit)) {
                    return Result(
                        outcome = Outcome.NO_TARGET,
                        completedToday = false,
                        summary = "未选择分享好友，请先在「每日分享」中选择并保存好友",
                    )
                }
                if (panel.shareKey.isBlank()) {
                    markUnconfirmed(startDay)
                    return Result(
                        outcome = Outcome.UNCONFIRMED,
                        completedToday = false,
                        summary = "状态待确认：服务端未返回分享标识，未发送分享",
                    )
                }

                onProgress("正在获取分享卡片…")
                val arkRes = client.fetchArk(panel.shareKey)
                val ark = arkRes.getOrNull()
                if (arkRes !is PetResult.Ok || ark == null) {
                    val detail = if (arkRes is PetResult.Ok) "返回内容为空" else arkRes.describe()
                    return Result(
                        outcome = Outcome.FAILED,
                        completedToday = false,
                        summary = "分享失败：获取分享卡片失败（$detail）；未执行领奖",
                    )
                }

                onProgress("正在向 $targetLabel 发送分享…")
                when (val sendRes = client.sendArk(targetUin, ark.arkJson)) {
                    is DailyShareSendResult.Failed -> {
                        return Result(
                            outcome = Outcome.FAILED,
                            completedToday = false,
                            summary = "分享失败：${sendRes.reason}；未执行领奖",
                        )
                    }
                    is DailyShareSendResult.Uncertain -> {
                        markUnconfirmed(startDay)
                        return Result(
                            outcome = Outcome.UNCONFIRMED,
                            completedToday = false,
                            summary = "分享结果待确认：${sendRes.reason}；未盲目重发，下次将先查询状态",
                        )
                    }
                    DailyShareSendResult.Sent -> Unit
                }

                onProgress("分享已发给 $targetLabel，正在上报分享结果…")
                val reportRes = client.reportShare(ark.shareToken, targetUin)
                var afterReport = reportRes.getOrNull()
                if (afterReport == null || afterReport.status == DailyShareStatus.UNSHARED || afterReport.status == DailyShareStatus.UNKNOWN) {
                    // 上报超时或未返回明确状态：用只读面板查询二次核对，绝不重复发好友消息
                    afterReport = client.fetchPanel().getOrNull()
                }

                when (afterReport?.status) {
                    DailyShareStatus.CLAIMED -> {
                        markCompleted(startDay, newlyClaimed = false)
                        Result(
                            outcome = Outcome.ALREADY_CLAIMED,
                            completedToday = true,
                            summary = "分享成功（已发给 $targetLabel）；服务端显示今日奖励已领取",
                            sentMessage = true,
                        )
                    }
                    DailyShareStatus.CLAIMABLE -> {
                        claimAfterShare(
                            startDay = startDay,
                            sharePrefix = "分享成功（已发给 $targetLabel）",
                            panelHint = afterReport.rewardSummary.ifEmpty { panel.rewardSummary },
                            sentMessage = true,
                            onProgress = onProgress,
                        )
                    }
                    else -> {
                        markUnconfirmed(startDay)
                        val detail = if (reportRes is PetResult.Ok) "面板尚未变为可领取" else reportRes.describe()
                        Result(
                            outcome = Outcome.UNCONFIRMED,
                            completedToday = false,
                            summary = "分享已发给 $targetLabel，但领奖状态待确认（$detail）；下次将先核对状态",
                            sentMessage = true,
                        )
                    }
                }
            }
        }
    }

    private fun claimAfterShare(
        startDay: Int,
        sharePrefix: String,
        panelHint: String,
        sentMessage: Boolean,
        onProgress: (String) -> Unit,
    ): Result {
        onProgress("$sharePrefix，正在领取奖励…")
        val claimRes = client.claimAward()
        return when (claimRes) {
            is PetResult.Ok -> {
                val claim = claimRes.value
                val awardText = formatAwards(claim.awards, claim.panel?.rewardSummary.orEmpty().ifEmpty { panelHint })
                if (claim.panel?.status == DailyShareStatus.CLAIMED || claim.awards.isNotEmpty()) {
                    markCompleted(startDay, newlyClaimed = true)
                    return Result(
                        outcome = Outcome.CLAIMED,
                        completedToday = true,
                        summary = "$sharePrefix；领奖成功${if (awardText.isNotEmpty()) "（$awardText）" else ""}",
                        sentMessage = sentMessage,
                        newlyClaimed = true,
                    )
                }
                // 回包未明确携带奖励或已领取状态：只读复核面板一次
                val recheck = client.fetchPanel().getOrNull()
                if (recheck?.status == DailyShareStatus.CLAIMED) {
                    markCompleted(startDay, newlyClaimed = true)
                    return Result(
                        outcome = Outcome.CLAIMED,
                        completedToday = true,
                        summary = "$sharePrefix；领奖成功${if (awardText.isNotEmpty()) "（$awardText）" else ""}",
                        sentMessage = sentMessage,
                        newlyClaimed = true,
                    )
                }
                markUnconfirmed(startDay)
                Result(
                    outcome = Outcome.UNCONFIRMED,
                    completedToday = false,
                    summary = "$sharePrefix；领奖结果待确认，下次将先核对状态",
                    sentMessage = sentMessage,
                )
            }

            is PetResult.Unverified, is PetResult.Transport, is PetResult.Skipped -> {
                val recheck = client.fetchPanel().getOrNull()
                if (recheck?.status == DailyShareStatus.CLAIMED) {
                    markCompleted(startDay, newlyClaimed = true)
                    val awardText = formatAwards(emptyList(), recheck.rewardSummary.ifEmpty { panelHint })
                    return Result(
                        outcome = Outcome.CLAIMED,
                        completedToday = true,
                        summary = "$sharePrefix；领奖已确认到账${if (awardText.isNotEmpty()) "（$awardText）" else ""}",
                        sentMessage = sentMessage,
                        newlyClaimed = true,
                    )
                }
                markUnconfirmed(startDay)
                Result(
                    outcome = Outcome.UNCONFIRMED,
                    completedToday = false,
                    summary = "$sharePrefix；领奖结果待确认（${claimRes.describe()}），下次将先核对状态",
                    sentMessage = sentMessage,
                )
            }

            is PetResult.Rejected -> {
                val recheck = client.fetchPanel().getOrNull()
                if (recheck?.status == DailyShareStatus.CLAIMED) {
                    markCompleted(startDay, newlyClaimed = false)
                    return Result(
                        outcome = Outcome.ALREADY_CLAIMED,
                        completedToday = true,
                        summary = "$sharePrefix；今日奖励已领取",
                        sentMessage = sentMessage,
                    )
                }
                Result(
                    outcome = Outcome.SHARE_OK_CLAIM_FAILED,
                    completedToday = false,
                    summary = "$sharePrefix；领奖失败（${claimRes.describe()}），下次将直接重试领奖不再重发",
                    sentMessage = sentMessage,
                )
            }
        }
    }

    private fun markCompleted(startDay: Int, newlyClaimed: Boolean) {
        if (todayProvider() != startDay) return
        daily.setCount(KEY_DONE, 1)
        daily.setCount(KEY_UNCONFIRMED, 0)
        if (newlyClaimed) daily.increment(KEY_CLAIMED_COUNT)
        daily.syncUpNow()
    }

    private fun markUnconfirmed(startDay: Int) {
        if (todayProvider() != startDay) return
        daily.setCount(KEY_UNCONFIRMED, 1)
    }

    private fun formatAwards(awards: List<String>, fallback: String): String =
        awards.filter { it.isNotBlank() }.joinToString("、").ifEmpty { fallback.trim() }

    private fun displayTarget(uin: String, name: String): String = when {
        name.isNotEmpty() && uin.isNotEmpty() -> "$name（$uin）"
        name.isNotEmpty() -> name
        uin.isNotEmpty() -> uin
        else -> "目标好友"
    }

    companion object {
        const val KEY_DONE = "daily_share_done"
        const val KEY_UNCONFIRMED = "daily_share_unconfirmed"
        const val KEY_CLAIMED_COUNT = "daily_share"

        fun clientOf(api: DailyShareApi): DailyShareClient = object : DailyShareClient {
            override fun fetchPanel(): PetResult<DailySharePanel?> = PetResult.read { api.fetchPanel() }
            override fun fetchArk(shareKey: String): PetResult<DailyShareArk?> = PetResult.write { api.fetchArk(shareKey) }
            override fun sendArk(friendUin: String, arkJson: String): DailyShareSendResult = api.sendArkToFriend(friendUin, arkJson)
            override fun reportShare(shareToken: String, friendUin: String): PetResult<DailySharePanel?> =
                PetResult.write { api.reportShare(shareToken, friendUin) }
            override fun claimAward(): PetResult<DailyShareClaim> = PetResult.write { api.claimAward() }
        }
    }
}

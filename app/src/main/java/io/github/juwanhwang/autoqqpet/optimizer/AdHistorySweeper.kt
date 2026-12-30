package io.github.juwanhwang.autoqqpet.optimizer

import android.content.Context
import io.github.juwanhwang.autoqqpet.pet.AdSweepState
import io.github.juwanhwang.autoqqpet.pet.OutingKind
import io.github.juwanhwang.autoqqpet.pet.OutingPage
import io.github.juwanhwang.autoqqpet.pet.service.RewardAdApi
import io.github.juwanhwang.autoqqpet.pet.OutingRecord
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import kotlin.random.Random

/**
 * 历史结算广告奖励补领（打工 rewardType 60 / v2701 学习 `6100_10_*` rewardType 63）。
 *
 * 读《出门记录》0x9876_1（游标 = 上一页最后一条时间戳），挑已完成的打工（含 v2701 `6400_10_*`；
 * 非 `workOnly` 时同时兼容 `6100_10_*` 学习单，跳过无广告的旧版 `6100_<uuid>` / 冒险 / PK），
 * 跳过本地已处理集合，再逐条走 [QQPetService.rewardAd] 按 `storyId` 分流领取结算页广告奖励。
 *
 * 同一条 story 只发一次奖；已领过的 report 会回 remoteCode=1000360，计入“已领过”并落盘，
 * 下一轮不再碰。加载阶段失败的条目不落盘，留到下次再试；连续 [FAIL_STREAK_LIMIT] 条失败就停手。
 * 进度通过 [onProgress] 交给调用方广播给界面。
 */
class AdHistorySweeper internal constructor(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onProgress: (AdSweepState.Progress) -> Unit,
    private val getPetId: () -> String,
    private val history: (Int, Long) -> OutingPage,
    private val watch: (String, String, Boolean, () -> Boolean) -> RewardAdApi.AdResult,
) {
    constructor(
        service: QQPetService,
        context: Context,
        log: (String) -> Unit,
        onProgress: (AdSweepState.Progress) -> Unit = {},
    ) : this(context, log, onProgress, service::ensurePetId, service.story::history, service.rewardAd::watchStoryReward)

    /** 历史广告补领范围：仅打工 / 仅新版学习 / 打工+学习全部。 */
    enum class SweepScope(val key: String, val label: String) {
        WORK("work", "打工"),
        STUDY("study", "学习"),
        ALL("all", "打工+学习"),
        ;

        companion object {
            fun of(raw: String?): SweepScope = when (raw?.trim()?.lowercase()) {
                STUDY.key -> STUDY
                ALL.key -> ALL
                else -> WORK
            }
        }
    }

    companion object {
        private const val PREFS = "autoqqpet_ad_history"
        private const val KEY_DONE = "done_csv"
        private const val KEY_CURSOR = "scan_cursor_ms"
        private const val KEY_PENDING = "pending_csv"
        private const val KEY_SCAN_DONE = "scan_done"
        private const val KEY_SCOPE = "scan_scope"
        private const val MAX_DONE = 1500
        private const val PAGE = 20
        private const val FAIL_STREAK_LIMIT = 4
        const val DEFAULT_MAX_SCAN = 500

        /**
         * 判断某条出门记录是否具备结算激励广告资格（兼容 v2701 `_10_` 故事 ID）：
         * - [SweepScope.WORK]：仅打工（`6400_*` / `6400_10_*` / `6500_*`，走 `rewardType=60`）；
         * - [SweepScope.STUDY]：仅 v2701 新版学习（`6100_10_*`，走 `rewardType=63`）；
         * - [SweepScope.ALL]：打工 + v2701 新版学习；
         *   自动跳过无结算广告的旧版学习（`6100_<uuid>`）、冒险（`6700_*`）与 PK（`6900_*`）。
         */
        internal fun isEligibleStoryId(storyId: String, scope: SweepScope): Boolean {
            val id = storyId.trim()
            if (id.isEmpty()) return false
            val kind = OutingKind.ofStoryId(id)
            return when (scope) {
                SweepScope.WORK -> kind == OutingKind.WORK
                SweepScope.STUDY -> kind == OutingKind.STUDY && id.startsWith("6100_10_")
                SweepScope.ALL -> kind == OutingKind.WORK || (kind == OutingKind.STUDY && id.startsWith("6100_10_"))
            }
        }

        internal fun isEligibleStoryId(storyId: String, workOnly: Boolean): Boolean =
            isEligibleStoryId(storyId, if (workOnly) SweepScope.WORK else SweepScope.ALL)

        data class Outcome(
            val scanned: Int = 0,
            val work: Int = 0,
            val tried: Int = 0,
            val ok: Int = 0,
            val refused: Int = 0,
            val failed: Int = 0,
            val skippedDone: Int = 0,
            val stop: String = "",
            val scope: SweepScope = SweepScope.WORK,
        ) {
            fun describe(): String = buildString {
                val matchLabel = when (scope) {
                    SweepScope.WORK -> "打工"
                    SweepScope.STUDY -> "新版学习"
                    SweepScope.ALL -> "打工/学习"
                }
                append("扫描 $scanned 条，$matchLabel $work 条，跳过已领 $skippedDone，")
                append("尝试 $tried，成功 $ok，已领过/被拒 $refused，失败 $failed")
                if (stop.isNotEmpty()) append("（$stop）")
            }
        }
    }

    fun sweep(
        // 每次扫描多少条《出门记录》（不是尝试补领多少条）；扫到条数就停。
        maxScan: Int = DEFAULT_MAX_SCAN,
        workOnly: Boolean = true,
        // 默认走正常播放再上报；background=true（跳过播放直接报完成）属于伪造曝光，只允许显式开启。
        background: Boolean = false,
        // 出门记录不设页数上限（2026-11-12 用户要求）：一直翻到空页/游标不前进为止。
        maxPages: Int = Int.MAX_VALUE,
        cancelled: () -> Boolean = { false },
    ): Outcome = sweep(
        maxScan = maxScan,
        scope = if (workOnly) SweepScope.WORK else SweepScope.ALL,
        background = background,
        maxPages = maxPages,
        cancelled = cancelled,
    )

    fun sweep(
        maxScan: Int = DEFAULT_MAX_SCAN,
        scope: SweepScope,
        background: Boolean = false,
        maxPages: Int = Int.MAX_VALUE,
        cancelled: () -> Boolean = { false },
    ): Outcome {
        val startedAt = System.currentTimeMillis()
        // 0/负数表示不限：一直扫到最早一条记录为止。
        val scanLimit = if (maxScan <= 0) Int.MAX_VALUE else maxScan
        fun report(
            running: Boolean = true,
            scanned: Int = 0,
            total: Int = 0,
            done: Int = 0,
            ok: Int = 0,
            refused: Int = 0,
            failed: Int = 0,
            skippedDone: Int = 0,
            pending: Int = 0,
            scanAt: Long = 0,
            current: String = "",
            stop: String = "",
        ) {
            onProgress(
                AdSweepState.Progress(
                    running = running, scanned = scanned, total = total, done = done,
                    ok = ok, refused = refused, failed = failed, skippedDone = skippedDone,
                    pending = pending, scanAt = scanAt, current = current, stop = stop,
                    startedAt = startedAt, endedAt = if (running) 0L else System.currentTimeMillis(),
                ),
            )
        }

        report(current = "正在读取记录")
        val petId = if (cancelled()) "" else runCatching { getPetId() }.getOrDefault("")
        if (petId.isEmpty() || cancelled()) {
            val reason = if (cancelled()) "已取消" else "还没读到 petId"
            report(running = false, stop = reason)
            return Outcome(stop = reason)
        }

        val done = doneSet().toMutableSet()
        // 若补领范围发生变化（含旧版仅打工留下的未写 KEY_SCOPE 断点升级切到「仅学习/打工+学习」），
        // 重置扫描游标与待补队列从最新记录扫起，防止漏掉近期学习记录；已领过的 done_csv 依然保留去重不重领。
        val prevScope = savedScope() ?: if (savedCursor() > 0L || pendingIds().isNotEmpty()) SweepScope.WORK.key else null
        val scopeChanged = prevScope != null && prevScope != scope.key
        if (scopeChanged) {
            log("📺 补领范围切换为「${scope.label}」，从最新《出门记录》重新扫描（已领过的记录仍自动跳过）")
            saveCheckpoint(cursor = 0L, pending = emptySet(), scanComplete = false, scope = scope.key)
        }
        // 已扫出来但还没补的条目。只有这一段扫描真的扫完了，才会拿它们去补；
        // 扫到一半取消的，下一轮先把这段扫完再一起补。
        val pending = pendingIds().filterTo(LinkedHashSet()) { it !in done && isEligibleStoryId(it, scope) }
        val seen = HashSet(pending)
        // 上次扫描中断时找到的条目也要进入本轮候选，交叠的页按 storyId 去重。
        val candidates = pending.mapTo(ArrayList()) { OutingRecord(it, it, 1, "") }
        // 上次扫到哪：从更早的记录接着扫，条数上限才不会被最新那批已处理的记录白白吃掉。
        var cursor = savedCursor()
        val resumedFrom = cursor
        var pages = 0
        var scanned = 0
        var work = 0
        var skippedDone = 0
        var stop = ""
        var hitScanLimit = false
        var reachedEnd = false
        var lastScannedAt = 0L

        var scanComplete = !scopeChanged && scanDoneFlag() && pending.isNotEmpty()
        if (scanComplete) {
            log("📺 上一段已扫描完（范围：${scope.label}），接着补 ${pending.size} 条")
        } else {
            if (pending.isNotEmpty()) log("📺 继续上次没扫完的那段（已有 ${pending.size} 条待补），扫完一起补")
            log(
                "📺 扫描起点（范围：${scope.label}）：" + if (resumedFrom > 0L) "接着上次的位置（${stamp(resumedFrom)} 之前的记录）"
                else "从最新记录开始",
            )
            scan@ while (pages < maxPages) {
                if (cancelled()) { stop = "已取消"; break }
                if (scanned >= scanLimit) { hitScanLimit = true; break }
                val page = PetResult.read { history(PAGE, cursor) }.getOrNull()
                if (cancelled()) { stop = "已取消"; break }
                if (page == null) { stop = "记录读取失败"; break }
                if (page.records.isEmpty()) { reachedEnd = true; break }
                for (r in page.records) {
                    if (scanned >= scanLimit) { hitScanLimit = true; break@scan }
                    if (!seen.add(r.storyId)) continue
                    scanned++
                    if (r.atMs > 0) lastScannedAt = r.atMs
                    if (!isEligibleStoryId(r.storyId, scope)) continue
                    work++
                    if (r.result <= 0) continue
                    if (r.storyId in done) { skippedDone++; continue }
                    candidates += r
                    pending += r.storyId
                }
                pages++
                report(
                    scanned = scanned,
                    pending = pending.size,
                    scanAt = lastScannedAt,
                    current = (if (resumedFrom > 0L) "接着上次的位置" else "从最新记录开始") + " · 本轮已扫描 $scanned 条",
                )
                val next = page.nextCursorMs
                if (next <= 0L || (cursor > 0L && next >= cursor)) { reachedEnd = true; break }
                cursor = next
                saveCheckpoint(cursor, pending, scanComplete = false, scope = scope.key)
            }
            if (hitScanLimit) {
                stop = if (scanLimit == Int.MAX_VALUE) "" else "本次扫描条数已扫完"
                if (lastScannedAt > 0L) cursor = lastScannedAt
            }
            if (reachedEnd) cursor = 0L
            scanComplete = reachedEnd || hitScanLimit
            saveCheckpoint(cursor, pending, scanComplete, scope = scope.key)
        }
        if (!scanComplete || cancelled()) {
            if (cancelled()) stop = "已取消"
            if (stop.isBlank()) stop = "扫描未完成"
            report(running = false, scanned = scanned, skippedDone = skippedDone, pending = pending.size,
                scanAt = lastScannedAt, stop = stop)
            return Outcome(scanned = scanned, work = work, skippedDone = skippedDone, stop = stop, scope = scope)
        }

        var tried = 0
        var ok = 0
        var refused = 0
        var failed = 0
        var streak = 0
        report(scanned = scanned, total = candidates.size, skippedDone = skippedDone, pending = pending.size, scanAt = lastScannedAt, current = "")
        for (r in candidates) {
            if (cancelled()) { stop = "已取消"; break }
            tried++
            val res = watch(petId, r.storyId, background, cancelled)
            // 取消与已确认的结果同时到达时，先记下结果再停止，避免再次补领同一条。
            if (res.code == RewardAdApi.CODE_CANCELLED || (cancelled() && !res.ok && res.remote.isEmpty())) {
                tried--
                stop = "已取消"
                break
            }
            val kindTag = if (r.storyId.startsWith("6100_10_")) "学习" else "打工"
            when {
                res.ok -> {
                    ok++; streak = 0; done += r.storyId; pending -= r.storyId
                    log("📺 历史广告($kindTag) ${r.title}（${r.storyId}）：已领")
                }
                res.remote.isNotEmpty() -> {
                    refused++; streak = 0; done += r.storyId; pending -= r.storyId
                    log("📺 历史广告($kindTag) ${r.title}（${r.storyId}）：${res.message}，记为已处理")
                }
                else -> {
                    failed++; streak++
                    log("📺 历史广告($kindTag) ${r.title}（${r.storyId}）：${res.message}")
                    if (res.message.contains("广告组件不可用")) { stop = "广告组件不可用"; break }
                    if (streak >= FAIL_STREAK_LIMIT) { stop = "连续 $FAIL_STREAK_LIMIT 条失败，停手"; break }
                }
            }
            saveCheckpoint(cursor, pending, scanComplete = true, done = done, scope = scope.key)
            report(
                scanned = scanned, total = candidates.size, done = tried, ok = ok,
                refused = refused, failed = failed, skippedDone = skippedDone, pending = pending.size,
                scanAt = lastScannedAt, current = r.title, stop = "",
            )
            if (cancelled()) { stop = "已取消"; break }
            if (tried == candidates.size) break
            val gapEnd = System.currentTimeMillis() + 1_000L + Random.nextLong(600L)
            while (!cancelled()) {
                val rem = gapEnd - System.currentTimeMillis()
                if (rem <= 0L) break
                try {
                    Thread.sleep(rem.coerceAtMost(200L))
                } catch (_: InterruptedException) {
                    stop = "已取消"
                    break
                }
            }
            if (cancelled() || stop == "已取消") { stop = "已取消"; break }
        }
        if (stop.isEmpty() && candidates.isEmpty()) stop = "没有可补领的记录"
        report(
            running = false, scanned = scanned, total = candidates.size, done = tried,
            ok = ok, refused = refused, failed = failed, skippedDone = skippedDone,
            pending = pending.size, scanAt = lastScannedAt, stop = stop,
        )
        return Outcome(scanned, work, tried, ok, refused, failed, skippedDone, stop, scope)
    }

    private fun doneSet(): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DONE, "").orEmpty()
            .split(',').filter { it.isNotBlank() }.toSet()

    private fun savedCursor(): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_CURSOR, 0L)

    private fun savedScope(): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SCOPE, null)

    private fun stamp(ms: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(ms))

    private fun pendingIds(): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PENDING, "").orEmpty()
            .split(',').filter { it.isNotBlank() }.toSet()

    private fun scanDoneFlag(): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SCAN_DONE, false)

    /** 游标与待处理条目一起提交，避免取消后只推进了游标。不限条数时也不能截掉队尾。 */
    private fun saveCheckpoint(
        cursor: Long,
        pending: Set<String>,
        scanComplete: Boolean,
        done: Set<String>? = null,
        scope: String? = null,
    ) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_CURSOR, cursor)
            .putString(KEY_PENDING, pending.joinToString(","))
            .putBoolean(KEY_SCAN_DONE, scanComplete && pending.isNotEmpty())
        if (scope != null) edit.putString(KEY_SCOPE, scope)
        if (done != null) edit.putString(KEY_DONE, done.toList().takeLast(MAX_DONE).joinToString(","))
        edit.apply()
    }
}

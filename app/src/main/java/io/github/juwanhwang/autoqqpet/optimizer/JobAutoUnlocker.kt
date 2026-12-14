package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.JobUnlockStore
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * 跨模式安全职业树自动解锁器（支持 1~4 层与万象宗师，严格防重复扣费）。
 *
 * 安全护栏：
 * 1. `ReentrantLock.tryLock()` 防并发重入；
 * 2. 未开启或范围不匹配时绝不发送任何写请求；
 * 3. 任何写请求前先将持久化 `job_unlock_pending` 与最新 `0x9b62` 对账：
 *    - 已确认 `isOwned == true` → 清理 pending、补记花费与 `noteModuleGoldSpend`、触发目录失效；
 *    - 仍未拥有且距今 `< 10 分钟` → 跳过绝不重发；
 *    - 距今 `>= 10 分钟` → 清理陈旧 pending（仍受单节点每日最多 2 次尝试上限约束）；
 * 4. 逐节点校验金币预留、单次上限、每日上限、30 分钟拒绝冷却与每日 2 次尝试上限；
 * 5. 单次运行最多确认 3 个解锁，**每次写包后立刻重读最新 `0x9b62` 验证**；
 *    `Unverified`/`Transport`/重读失败或未点亮一律转入 `job_unlock_pending`，绝不在同轮重发。
 */
class JobAutoUnlocker(
    private val gateway: JobTreeGateway,
    private val store: JobUnlockStore,
    private val readCoins: () -> Long?,
    private val onCatalogChanged: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val SCOPE_TARGET = "target"
        const val SCOPE_ALL = "all"

        const val MAX_UNLOCKS_PER_RUN = 3
        const val MAX_ATTEMPTS_PER_DAY_PER_NODE = 2
        const val PENDING_TTL_MS = 10 * 60_000L
        const val REJECT_COOLDOWN_MS = 30 * 60_000L
        const val LOG_THROTTLE_MS = 30 * 60_000L
    }

    data class Policy(
        val enabled: Boolean,
        val scope: String = SCOPE_TARGET,
        val goldReserve: Int = 300,
        val maxSingleCost: Int = 0,
        val maxDailyCost: Int = 0,
        val targetKeys: Set<String> = emptySet(),
        val preferredKeys: List<String> = emptyList(),
    )

    enum class SkipReason {
        DISABLED,
        LOCK_BUSY,
        SCOPE_EMPTY,
        TREE_READ_FAILED,
        COINS_READ_FAILED,
        PENDING_RECENT,
        REJECT_COOLDOWN,
        DAILY_ATTEMPT_LIMIT,
        INVALID_COST,
        INSUFFICIENT_COINS,
        EXCEEDS_SINGLE_CAP,
        EXCEEDS_DAILY_CAP,
        WRITE_UNVERIFIED,
        WRITE_REJECTED,
        REREAD_PENDING,
    }

    data class UnlockedEntry(
        val nodeKey: String,
        val name: String,
        val cost: Long,
        val fromPendingReconcile: Boolean = false,
    )

    data class BlockedEntry(
        val nodeKey: String,
        val name: String,
        val cost: Long,
        val reason: SkipReason,
        val detail: String,
    )

    data class RunReport(
        val ran: Boolean,
        val unlocked: List<UnlockedEntry> = emptyList(),
        val pendingMarked: List<String> = emptyList(),
        val blocked: List<BlockedEntry> = emptyList(),
        val latestTree: JobTree? = null,
        val latestCoins: Long? = null,
        val abortReason: SkipReason? = null,
        val message: String = "",
    ) {
        val anyUnlocked: Boolean get() = unlocked.isNotEmpty()
    }

    private val lock = ReentrantLock()
    private val rejectCooldownUntil = ConcurrentHashMap<String, Long>()
    private val logThrottle = ConcurrentHashMap<String, Long>()

    /** 仅针对单个目标节点执行一次安全解锁（供「开职业」冲刺目标直调）。 */
    fun unlockTarget(
        node: CareerNode,
        policy: Policy,
        initialTree: JobTree? = null,
        initialCoins: Long? = null,
    ): RunReport = run(
        policy = policy.copy(
            scope = SCOPE_TARGET,
            targetKeys = setOf(node.nodeKey),
            preferredKeys = listOf(node.nodeKey),
        ),
        initialTree = initialTree,
        initialCoins = initialCoins,
    )

    /** 执行一轮职业树对账与自动解锁。 */
    fun run(
        policy: Policy,
        initialTree: JobTree? = null,
        initialCoins: Long? = null,
    ): RunReport {
        if (!policy.enabled) {
            return RunReport(ran = false, abortReason = SkipReason.DISABLED, message = "职业自动解锁未开启")
        }

        val hasPendingBefore = store.jobUnlockPending().isNotEmpty()
        if (policy.scope != SCOPE_ALL && policy.targetKeys.isEmpty() && !hasPendingBefore) {
            return RunReport(ran = false, abortReason = SkipReason.SCOPE_EMPTY, message = "当前范围无目标职业")
        }

        if (!lock.tryLock()) {
            return RunReport(ran = false, abortReason = SkipReason.LOCK_BUSY, message = "职业自动解锁正在执行中")
        }

        try {
            var tree = initialTree ?: when (val r = gateway.fetchTree()) {
                is PetResult.Ok -> r.value
                else -> {
                    logThrottled("_tree", "read_fail", "⚠️ 职业自动解锁跳过：读取职业树失败（${r.describe()}）")
                    return RunReport(ran = false, abortReason = SkipReason.TREE_READ_FAILED, message = "读取职业树失败")
                }
            }

            val unlocked = ArrayList<UnlockedEntry>()
            val pendingMarked = ArrayList<String>()
            val blocked = ArrayList<BlockedEntry>()

            // 第 1 步：任何写操作之前，先拿最新 0x9b62 对账所有 pending 项
            reconcilePending(tree, unlocked)

            if (policy.scope != SCOPE_ALL && policy.targetKeys.isEmpty()) {
                return RunReport(
                    ran = true,
                    unlocked = unlocked,
                    latestTree = tree,
                    message = if (unlocked.isNotEmpty()) "已对账确认 ${unlocked.size} 项职业解锁" else "当前范围无目标职业",
                )
            }

            val initialCandidates = tree.unlockableNodes().filter { scopeMatches(it, policy) }
            if (initialCandidates.isEmpty()) {
                return RunReport(
                    ran = true,
                    unlocked = unlocked,
                    latestTree = tree,
                    message = if (unlocked.isNotEmpty()) "已对账确认 ${unlocked.size} 项，暂无其他可解锁职业" else "暂无可自动解锁的职业",
                )
            }

            val initialCoinsVal = initialCoins ?: readCoins()
            if (initialCoinsVal == null || initialCoinsVal < 0L) {
                logThrottled("_coins", "read_fail", "⚠️ 职业自动解锁跳过：读取金币余额失败")
                return RunReport(
                    ran = false,
                    unlocked = unlocked,
                    latestTree = tree,
                    abortReason = SkipReason.COINS_READ_FAILED,
                    message = "读取金币失败",
                )
            }
            var coins: Long = initialCoinsVal

            // 第 2 步：逐个解锁并立即重读确认，每轮最多确认 MAX_UNLOCKS_PER_RUN 次
            var confirmedThisRun = 0
            val visitedThisRun = HashSet<String>()

            while (confirmedThisRun < MAX_UNLOCKS_PER_RUN) {
                val pendingNow = store.jobUnlockPending()
                val now = nowMs()
                val ordered = sortCandidates(
                    tree.unlockableNodes().filter { scopeMatches(it, policy) && it.nodeKey !in visitedThisRun },
                    policy.preferredKeys,
                )
                if (ordered.isEmpty()) break

                var candidate: CareerNode? = null
                for (node in ordered) {
                    val key = node.nodeKey
                    val name = node.displayName
                    val cost = node.unlockCost

                    if (key in pendingNow) {
                        visitedThisRun += key
                        val msg = "职业「$name」上次解锁待确认（10分钟内不重发）"
                        blocked += BlockedEntry(key, name, cost, SkipReason.PENDING_RECENT, msg)
                        logThrottled(key, "pending_recent", "⏳ $msg")
                        continue
                    }

                    val coolUntil = rejectCooldownUntil[key] ?: 0L
                    if (now < coolUntil) {
                        visitedThisRun += key
                        val msg = "职业「$name」处于拒绝冷却中"
                        blocked += BlockedEntry(key, name, cost, SkipReason.REJECT_COOLDOWN, msg)
                        logThrottled(key, "reject_cooldown", "⏳ $msg")
                        continue
                    }

                    if (store.jobUnlockAttemptsToday(key) >= MAX_ATTEMPTS_PER_DAY_PER_NODE) {
                        visitedThisRun += key
                        val msg = "职业「$name」今日解锁尝试已达上限（${MAX_ATTEMPTS_PER_DAY_PER_NODE}次）"
                        blocked += BlockedEntry(key, name, cost, SkipReason.DAILY_ATTEMPT_LIMIT, msg)
                        logThrottled(key, "daily_attempt_limit", "🛑 $msg")
                        continue
                    }

                    if (cost < 0L) {
                        visitedThisRun += key
                        val msg = "职业「$name」解锁费用异常（$cost）"
                        blocked += BlockedEntry(key, name, cost, SkipReason.INVALID_COST, msg)
                        logThrottled(key, "invalid_cost", "⚠️ $msg")
                        continue
                    }

                    if (policy.maxSingleCost > 0 && cost > policy.maxSingleCost.toLong()) {
                        visitedThisRun += key
                        val msg = "职业「$name」需 $cost 金币，超出单次上限 ${policy.maxSingleCost}"
                        blocked += BlockedEntry(key, name, cost, SkipReason.EXCEEDS_SINGLE_CAP, msg)
                        logThrottled(key, "single_cap", "🛡 $msg")
                        continue
                    }

                    val spentToday = store.jobUnlockSpentToday()
                    if (policy.maxDailyCost > 0 && spentToday + cost > policy.maxDailyCost.toLong()) {
                        visitedThisRun += key
                        val msg = "职业「$name」需 $cost 金币，今日已花 $spentToday 将超出每日上限 ${policy.maxDailyCost}"
                        blocked += BlockedEntry(key, name, cost, SkipReason.EXCEEDS_DAILY_CAP, msg)
                        logThrottled(key, "daily_cap", "🛡 $msg")
                        continue
                    }

                    if (coins - cost < policy.goldReserve.toLong()) {
                        visitedThisRun += key
                        val need = (cost + policy.goldReserve.toLong() - coins).coerceAtLeast(1L)
                        val msg = "职业「$name」需 $cost 金币且保留 ${policy.goldReserve}，当前 $coins（还差 $need）"
                        blocked += BlockedEntry(key, name, cost, SkipReason.INSUFFICIENT_COINS, msg)
                        logThrottled(key, "insufficient_coins", "💰 $msg")
                        continue
                    }

                    candidate = node
                    break
                }

                val cand = candidate ?: break
                val key = cand.nodeKey
                val name = cand.displayName
                val cost = cand.unlockCost

                // 同轮绝不重发同一节点；写前先计尝试次数
                visitedThisRun += key
                store.incJobUnlockAttempt(key)

                when (val writeRes = gateway.unlockCareer(cand.careerType, cand.level)) {
                    is PetResult.Ok -> {
                        // 写包返回成功后立即重读最新 0x9b62 验证
                        when (val reread = gateway.fetchTree()) {
                            is PetResult.Ok -> {
                                tree = reread.value
                                val freshNode = tree.findNode(cand.careerType, cand.level)
                                if (freshNode != null && freshNode.isOwned) {
                                    confirmedThisRun++
                                    recordConfirmedUnlock(
                                        nodeKey = key,
                                        name = name,
                                        cost = cost,
                                        fromPending = false,
                                        unlocked = unlocked,
                                    )
                                    coins = readCoins()?.takeIf { it >= 0L } ?: (coins - cost).coerceAtLeast(0L)
                                } else {
                                    store.putJobUnlockPending(key, nowMs(), cost, name)
                                    pendingMarked += key
                                    val msg = "职业「$name」写包成功但重读尚未点亮，已标记待确认"
                                    blocked += BlockedEntry(key, name, cost, SkipReason.REREAD_PENDING, msg)
                                    logThrottled(key, "reread_not_owned", "⏳ $msg")
                                }
                            }
                            else -> {
                                store.putJobUnlockPending(key, nowMs(), cost, name)
                                pendingMarked += key
                                val msg = "职业「$name」写包成功但重读职业树失败，已标记待确认"
                                blocked += BlockedEntry(key, name, cost, SkipReason.REREAD_PENDING, msg)
                                logThrottled(key, "reread_fail", "⏳ $msg")
                                break
                            }
                        }
                    }

                    is PetResult.Unverified, is PetResult.Transport -> {
                        store.putJobUnlockPending(key, nowMs(), cost, name)
                        pendingMarked += key
                        val msg = "职业「$name」解锁结果未确认（${writeRes.describe()}），已标记待确认且本轮停止继续解锁"
                        blocked += BlockedEntry(key, name, cost, SkipReason.WRITE_UNVERIFIED, msg)
                        logThrottled(key, "unverified", "⏳ $msg")
                        break
                    }

                    is PetResult.Rejected -> {
                        rejectCooldownUntil[key] = nowMs() + REJECT_COOLDOWN_MS
                        val msg = "职业「$name」解锁被服务端拒绝（${writeRes.describe()}），30分钟内冷却"
                        blocked += BlockedEntry(key, name, cost, SkipReason.WRITE_REJECTED, msg)
                        logThrottled(key, "rejected_${writeRes.code}", "⛔ $msg")
                    }

                    is PetResult.Skipped -> {
                        logThrottled(key, "skipped", "⏭ 职业「$name」跳过：${writeRes.reason}")
                    }
                }
            }

            val summary = when {
                unlocked.isNotEmpty() -> "本次确认解锁 ${unlocked.size} 项（${unlocked.joinToString("、") { it.name }}）"
                pendingMarked.isNotEmpty() -> "已标记 ${pendingMarked.size} 项待确认"
                blocked.isNotEmpty() -> blocked.first().detail
                else -> "暂无可自动解锁的职业"
            }

            return RunReport(
                ran = true,
                unlocked = unlocked,
                pendingMarked = pendingMarked,
                blocked = blocked,
                latestTree = tree,
                latestCoins = coins,
                message = summary,
            )
        } finally {
            lock.unlock()
        }
    }

    private fun reconcilePending(tree: JobTree, unlocked: MutableList<UnlockedEntry>) {
        val pendingMap = store.jobUnlockPending()
        if (pendingMap.isEmpty()) return
        val now = nowMs()
        for ((nodeKey, pending) in pendingMap) {
            val node = tree.findNodeByKey(nodeKey)
            if (node != null && node.isOwned) {
                store.removeJobUnlockPending(nodeKey)
                val label = pending.name.ifBlank { node.displayName }
                recordConfirmedUnlock(
                    nodeKey = nodeKey,
                    name = label,
                    cost = pending.cost.coerceAtLeast(0L),
                    fromPending = true,
                    unlocked = unlocked,
                )
            } else {
                val age = now - pending.atMs
                if (age >= PENDING_TTL_MS) {
                    store.removeJobUnlockPending(nodeKey)
                    val label = pending.name.ifBlank { nodeKey }
                    logThrottled(nodeKey, "pending_expired", "⏳ 职业「$label」待确认已满 10 分钟仍未解锁，已清理待确认标记")
                }
            }
        }
    }

    private fun recordConfirmedUnlock(
        nodeKey: String,
        name: String,
        cost: Long,
        fromPending: Boolean,
        unlocked: MutableList<UnlockedEntry>,
    ) {
        val safeCost = cost.coerceAtLeast(0L)
        store.addJobUnlockSpend(safeCost)
        if (safeCost > 0L) {
            store.noteModuleGoldSpend(safeCost.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        val text = if (fromPending) {
            "已对账确认解锁「$name」（消耗 $safeCost 金币）"
        } else {
            "已自动解锁「$name」（消耗 $safeCost 金币）"
        }
        store.noteLastJobUnlock(text, nowMs())
        onCatalogChanged("职业树解锁：$name")
        log("🔓 $text")
        unlocked += UnlockedEntry(nodeKey = nodeKey, name = name, cost = safeCost, fromPendingReconcile = fromPending)
    }

    private fun scopeMatches(node: CareerNode, policy: Policy): Boolean = when (policy.scope) {
        SCOPE_ALL -> true
        else -> node.nodeKey in policy.targetKeys
    }

    private fun sortCandidates(nodes: List<CareerNode>, preferredKeys: List<String>): List<CareerNode> {
        val prefIndex = HashMap<String, Int>(preferredKeys.size)
        preferredKeys.forEachIndexed { idx, key -> prefIndex.putIfAbsent(key, idx) }
        return nodes.sortedWith(
            compareBy<CareerNode> { prefIndex[it.nodeKey] ?: Int.MAX_VALUE }
                .thenBy { it.level }
                .thenBy { it.unlockCost }
                .thenBy { it.careerType },
        )
    }

    private fun logThrottled(nodeKey: String, reason: String, message: String) {
        val k = "$nodeKey|$reason"
        val now = nowMs()
        val prev = logThrottle[k]
        if (prev == null || now - prev >= LOG_THROTTLE_MS) {
            logThrottle[k] = now
            log(message)
        }
    }
}

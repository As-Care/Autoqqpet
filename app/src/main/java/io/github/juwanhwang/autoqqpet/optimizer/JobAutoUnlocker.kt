package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.JobUnlockStore
import io.github.juwanhwang.autoqqpet.pet.PendingUnlock
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.parse.RichText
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
 *    - 已确认 `isOwned == true` → 一次性核销 pending 与记账、触发目录失效；
 *    - 仍未拥有且距今 `< 10 分钟` → 跳过绝不重发；
 *    - 距今 `>= 10 分钟` → 清理陈旧 pending（仍受单节点每日最多 2 次尝试上限约束）；
 * 4. 逐节点校验金币预留、单次上限、每日上限、30 分钟拒绝冷却与每日 2 次尝试上限；
 * 5. 单次运行最多确认 3 个解锁，**每次写包后立刻重读最新 `0x9b62` 验证**；
 *    `Unverified`/`Transport`/重读失败或未点亮保留写前登记的 `job_unlock_pending`，绝不在同轮重发。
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

        // 重建托管实例时，旧实例可能还在等待回包。限额检查到写前登记之间也不能并发。
        private val lock = ReentrantLock()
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
        OWNER_CHANGED,
        STORE_FAILED,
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

    private val rejectCooldownUntil = ConcurrentHashMap<String, Long>()
    private val logThrottle = ConcurrentHashMap<String, Long>()

    /** 仅针对单个目标节点执行一次安全解锁（供「开职业」冲刺目标直调）。 */
    fun unlockTarget(
        node: CareerNode,
        policy: Policy,
        initialTree: JobTree? = null,
        initialCoins: Long? = null,
        expectedOwner: String = store.jobUnlockOwner(),
    ): RunReport = run(
        policy = policy.copy(
            scope = SCOPE_TARGET,
            targetKeys = setOf(node.nodeKey),
            preferredKeys = listOf(node.nodeKey),
        ),
        initialTree = initialTree,
        initialCoins = initialCoins,
        expectedOwner = expectedOwner,
    )

    /** 用已有的只读结果核销待确认项。无目标、无额外读请求，也绝不写入职业树。 */
    fun reconcileOnly(tree: JobTree, owner: String): RunReport =
        run(Policy(enabled = true), initialTree = tree, expectedOwner = owner)

    private fun ownerChanged() = RunReport(
        ran = false, abortReason = SkipReason.OWNER_CHANGED, message = "当前账号或宠物已变化，等待重新读取职业树",
    )

    private fun storeFailed() = RunReport(
        ran = false, abortReason = SkipReason.STORE_FAILED, message = "解锁记录未能确认保存，已停止本轮解锁",
    )

    /** 执行一轮职业树对账与自动解锁。 */
    fun run(
        policy: Policy,
        initialTree: JobTree? = null,
        initialCoins: Long? = null,
        expectedOwner: String = store.jobUnlockOwner(),
        policyForTree: ((JobTree) -> Policy)? = null,
    ): RunReport {
        if (!policy.enabled) {
            return RunReport(ran = false, abortReason = SkipReason.DISABLED, message = "职业自动解锁未开启")
        }

        if (expectedOwner != store.jobUnlockOwner() || (initialTree != null && expectedOwner.isBlank())) return ownerChanged()
        if (policyForTree == null && policy.scope != SCOPE_ALL &&
            policy.targetKeys.isEmpty() && store.jobUnlockPending().isEmpty()
        ) {
            return RunReport(ran = false, abortReason = SkipReason.SCOPE_EMPTY, message = "当前范围无目标职业")
        }

        if (lock.isHeldByCurrentThread || !lock.tryLock()) {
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

            // 首次 fetchTree 可能同时完成宠物绑定。外部传入的树必须在读取前捕获归属。
            val owner = expectedOwner.ifBlank { store.jobUnlockOwner() }
            if (owner.isBlank() || owner != store.jobUnlockOwner()) return ownerChanged()
            val active = policyForTree?.invoke(tree) ?: policy
            val unlocked = ArrayList<UnlockedEntry>()
            val pendingMarked = ArrayList<String>()
            val blocked = ArrayList<BlockedEntry>()

            // 第 1 步：任何写操作之前，先拿最新 0x9b62 对账所有 pending 项
            val reconciled = reconcilePending(owner, tree, unlocked)
            if (owner != store.jobUnlockOwner()) return ownerChanged()
            if (!reconciled) return storeFailed()

            if (!active.enabled || (active.scope != SCOPE_ALL && active.targetKeys.isEmpty())) {
                return RunReport(
                    ran = true,
                    unlocked = unlocked,
                    latestTree = tree,
                    message = if (unlocked.isNotEmpty()) "已对账确认 ${unlocked.size} 项职业解锁" else "当前范围无目标职业",
                )
            }

            val initialCandidates = tree.unlockableNodes().filter { scopeMatches(it, active) }
            if (initialCandidates.isEmpty()) {
                return RunReport(
                    ran = true,
                    unlocked = unlocked,
                    latestTree = tree,
                    message = if (unlocked.isNotEmpty()) "已对账确认 ${unlocked.size} 项，暂无其他可解锁职业" else "暂无可自动解锁的职业",
                )
            }

            val initialCoinsVal = initialCoins ?: readCoins()
            if (owner != store.jobUnlockOwner()) return ownerChanged()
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
                if (owner != store.jobUnlockOwner()) return ownerChanged()
                val now = nowMs()
                val legacy = store.unassignedUnlocks()
                val pendingNow = legacy.pending.filterValues { now - it.atMs < PENDING_TTL_MS } + store.jobUnlockPending()
                // 待确认项可能已经扣费。先占用限额，核销后改由已确认支出占用，避免连续解锁越限。
                val pendingCost = pendingNow.values.sumOf { it.cost }
                val spentToday = store.jobUnlockSpentToday() + legacy.spent
                val ordered = sortCandidates(
                    tree.unlockableNodes().filter { scopeMatches(it, active) && it.nodeKey !in visitedThisRun },
                    active.preferredKeys,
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

                    val coolUntil = rejectCooldownUntil["$owner|$key"] ?: 0L
                    if (now < coolUntil) {
                        visitedThisRun += key
                        val msg = "职业「$name」处于拒绝冷却中"
                        blocked += BlockedEntry(key, name, cost, SkipReason.REJECT_COOLDOWN, msg)
                        logThrottled(key, "reject_cooldown", "⏳ $msg")
                        continue
                    }

                    if (store.jobUnlockAttemptsToday(key) + (legacy.attempts[key] ?: 0) >= MAX_ATTEMPTS_PER_DAY_PER_NODE) {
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

                    if (active.maxSingleCost > 0 && cost > active.maxSingleCost.toLong()) {
                        visitedThisRun += key
                        val msg = "职业「$name」需 $cost 金币，超出单次上限 ${active.maxSingleCost}"
                        blocked += BlockedEntry(key, name, cost, SkipReason.EXCEEDS_SINGLE_CAP, msg)
                        logThrottled(key, "single_cap", "🛡 $msg")
                        continue
                    }

                    if (active.maxDailyCost > 0 && cost > active.maxDailyCost.toLong() - spentToday - pendingCost) {
                        visitedThisRun += key
                        val msg = "职业「$name」需 $cost 金币，今日已花 $spentToday、待确认 $pendingCost，将超出每日上限 ${active.maxDailyCost}"
                        blocked += BlockedEntry(key, name, cost, SkipReason.EXCEEDS_DAILY_CAP, msg)
                        logThrottled(key, "daily_cap", "🛡 $msg")
                        continue
                    }

                    if (coins - cost - pendingCost < active.goldReserve.toLong()) {
                        visitedThisRun += key
                        val need = (cost + pendingCost + active.goldReserve.toLong() - coins).coerceAtLeast(1L)
                        val msg = "职业「$name」需 $cost 金币且保留 ${active.goldReserve}，当前 $coins（还差 $need）"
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

                // 先把尝试次数和待确认一起落盘，再发送。即使此刻进程被杀，重启也会先对账。
                visitedThisRun += key
                val request = PendingUnlock(nowMs(), cost, name)
                if (owner != store.jobUnlockOwner()) return ownerChanged()
                if (!store.beginJobUnlock(owner, key, request)) return storeFailed()
                if (owner != store.jobUnlockOwner()) return ownerChanged()
                val writeRes = gateway.unlockCareerForOwner(owner, cand.careerType, cand.level)
                if (owner != store.jobUnlockOwner()) return ownerChanged()
                when (writeRes) {
                    is PetResult.Ok -> {
                        // 写包返回成功后立即重读最新 0x9b62 验证
                        val reread = gateway.fetchTree()
                        if (owner != store.jobUnlockOwner()) return ownerChanged()
                        when (reread) {
                            is PetResult.Ok -> {
                                tree = reread.value
                                val freshNode = tree.findNode(cand.careerType, cand.level)
                                if (freshNode != null && freshNode.isOwned) {
                                    if (!recordConfirmedUnlock(owner, key, name, request, false, unlocked)) return storeFailed()
                                    confirmedThisRun++
                                    coins = readCoins()?.takeIf { it >= 0L } ?: (coins - cost).coerceAtLeast(0L)
                                } else {
                                    pendingMarked += key
                                    val msg = "职业「$name」尚未点亮，等待 QQ 确认解锁结果"
                                    blocked += BlockedEntry(key, name, cost, SkipReason.REREAD_PENDING, msg)
                                    logThrottled(key, "reread_not_owned", "⏳ $msg")
                                    break
                                }
                            }
                            else -> {
                                pendingMarked += key
                                val msg = "职业「$name」解锁后未能读取职业树，稍后再确认"
                                blocked += BlockedEntry(key, name, cost, SkipReason.REREAD_PENDING, msg)
                                logThrottled(key, "reread_fail", "⏳ $msg")
                                break
                            }
                        }
                    }

                    is PetResult.Unverified, is PetResult.Transport -> {
                        pendingMarked += key
                        val msg = "职业「$name」解锁结果未确认，本轮暂停解锁，稍后复查"
                        blocked += BlockedEntry(key, name, cost, SkipReason.WRITE_UNVERIFIED, msg)
                        logThrottled(key, "unverified", "⏳ $msg")
                        break
                    }

                    is PetResult.Rejected -> {
                        if (!store.finishJobUnlock(owner, key, request, null, nowMs())) return storeFailed()
                        rejectCooldownUntil["$owner|$key"] = nowMs() + REJECT_COOLDOWN_MS
                        val detail = RichText.career(writeRes.message).takeIf { RichText.isNarrative(it) }
                            ?.let { "（${RichText.truncate(it, 48)}）" }.orEmpty()
                        val msg = "职业「$name」解锁被拒$detail，30 分钟后再试"
                        blocked += BlockedEntry(key, name, cost, SkipReason.WRITE_REJECTED, msg)
                        logThrottled(key, "rejected_${writeRes.code}", "⛔ $msg")
                    }

                    is PetResult.Skipped -> {
                        if (!store.finishJobUnlock(owner, key, request, null, nowMs())) return storeFailed()
                        logThrottled(key, "skipped", "⏭ 职业「$name」跳过：${writeRes.reason}")
                    }
                }
            }

            if (owner != store.jobUnlockOwner()) return ownerChanged()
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

    private fun reconcilePending(owner: String, tree: JobTree, unlocked: MutableList<UnlockedEntry>): Boolean {
        val pendingMap = store.jobUnlockPending()
        if (owner != store.jobUnlockOwner()) return false
        val now = nowMs()
        for ((nodeKey, pending) in pendingMap) {
            // 残缺树不能证明职业未解锁。只有读到该节点且仍未拥有，才可按超时清除。
            val node = tree.findNodeByKey(nodeKey) ?: continue
            val label = pending.name.ifBlank { node.displayName }
            if (node.isOwned) {
                if (!recordConfirmedUnlock(owner, nodeKey, label, pending, true, unlocked)) return false
            } else if (now - pending.atMs >= PENDING_TTL_MS) {
                if (!store.finishJobUnlock(owner, nodeKey, pending, null, now)) return false
                logThrottled(nodeKey, "pending_expired", "⏳ 职业「$label」待确认已满 10 分钟仍未解锁，已清理待确认标记")
            }
        }
        return true
    }

    private fun recordConfirmedUnlock(
        owner: String,
        nodeKey: String,
        name: String,
        request: PendingUnlock,
        fromPending: Boolean,
        unlocked: MutableList<UnlockedEntry>,
    ): Boolean {
        val safeCost = request.cost.coerceAtLeast(0L)
        val text = if (fromPending) {
            "已对账确认解锁「$name」（消耗 $safeCost 金币）"
        } else {
            "已自动解锁「$name」（消耗 $safeCost 金币）"
        }
        if (!store.finishJobUnlock(owner, nodeKey, request, text, nowMs())) return false
        onCatalogChanged("职业树解锁：$name")
        log("🔓 $text")
        unlocked += UnlockedEntry(nodeKey = nodeKey, name = name, cost = safeCost, fromPendingReconcile = fromPending)
        return true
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
        val k = "${store.jobUnlockOwner()}|$nodeKey|$reason"
        val now = nowMs()
        val prev = logThrottle[k]
        if (prev == null || now - prev >= LOG_THROTTLE_MS) {
            logThrottle[k] = now
            log(message)
        }
    }
}

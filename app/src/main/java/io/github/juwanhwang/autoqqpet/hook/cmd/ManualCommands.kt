package io.github.juwanhwang.autoqqpet.hook.cmd

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import io.github.juwanhwang.autoqqpet.hook.DailyShareScheduler
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.optimizer.DailyFreebies
import io.github.juwanhwang.autoqqpet.optimizer.DailyShareRunner
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.pet.ManualAction
import io.github.juwanhwang.autoqqpet.store.SettingKeys

internal object ManualCommands {
    enum class ScheduledSparkOutcome {
        COMPLETED,
        EMPTY_TARGETS,
        INCOMPLETE,
    }

    // 此标记及所有分批工作都在同一条 tick 线程读写，@Volatile 供心跳补触发线程安全只读防重入。
    @Volatile private var sparkRunning = false
    private const val MAX_MANUAL_COOLDOWN_RESUMES = 6
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    internal fun isSparkRunning(): Boolean = sparkRunning

    internal fun setSparkRunningForTest(running: Boolean) {
        sparkRunning = running
    }

    val spec = CommandSpec(ManualAction.COMMAND, Lane.TICK, "执行设置页手动操作") { c ->
        @Suppress("DEPRECATION")
        val receiver = c.intent.getParcelableExtra<Messenger>("reply")
        fun report(text: String, finished: Boolean = true) {
            if (finished) HostRuntime.logLine("手动操作 · $text")
            runCatching {
                receiver?.send(Message.obtain().apply {
                    arg1 = if (finished) 1 else 0
                    data = Bundle().apply { putString("text", text) }
                })
            }
        }
        val action = ManualAction.entries.find { it.name == c.op } ?: return@CommandSpec
        report("QQ 已收到请求", false)
        executeOnTick(
            action = action,
            overrideUin = c.str("uin").trim(),
            overrideName = c.str("name").trim(),
            overrideTargets = c.str("targets").takeIf { it.isNotBlank() },
            overrideQuickSparkTargets = c.str("quick_spark_targets").takeIf { it.isNotBlank() },
            report = ::report,
        )
    }

    /** 供 QQ 首页快捷入口等宿主内 UI 复用：提交到 tick 线程串行执行。 */
    fun runAsync(action: ManualAction, report: (String, Boolean) -> Unit) {
        Workers.tick.execute {
            executeOnTick(action = action) { text, finished ->
                if (finished) HostRuntime.logLine("快捷入口 · $text")
                report(text, finished)
            }
        }
    }

    private fun executeOnTick(
        action: ManualAction,
        overrideUin: String = "",
        overrideName: String = "",
        overrideTargets: String? = null,
        overrideQuickSparkTargets: String? = null,
        report: (String, Boolean) -> Unit,
    ) {
        runCatching {
            when (action) {
                ManualAction.SPARK -> startSpark(report, overrideQuickSparkTargets)
                ManualAction.FOOD, ManualAction.ITEM -> {
                    val service = HostRuntime.service ?: error("QQ 宠物还未就绪")
                    val daily = HostRuntime.daily ?: error("托管记录还未就绪")
                    val reward = if (action == ManualAction.FOOD) DailyFreebies.Reward.FOOD else DailyFreebies.Reward.ITEM
                    report(DailyFreebies(daily).claim(service, reward, manual = true)!!, true)
                }
                ManualAction.DAILY_SHARE -> {
                    val service = HostRuntime.service ?: error("QQ 宠物还未就绪")
                    val daily = HostRuntime.daily ?: error("托管记录还未就绪")
                    val sp = HostRuntime.settings()
                    val uin = overrideUin.ifEmpty { sp?.let { SettingKeys.string(it, SettingKeys.DAILY_SHARE_TARGET_UIN) }.orEmpty() }
                    val name = overrideName.ifEmpty { sp?.let { SettingKeys.string(it, SettingKeys.DAILY_SHARE_TARGET_NAME) }.orEmpty() }
                    val runner = DailyShareRunner(daily, DailyShareRunner.clientOf(service.dailyShare), HostRuntime.dailyShareLock)
                    val res = runner.run(targetUin = uin, targetName = name, manual = true) { progress ->
                        report(progress, false)
                    }
                    DailyShareScheduler.sync()
                    report(res.summary, true)
                }
                ManualAction.PROFILE_LIKE -> {
                    val res = HostRuntime.runProfileLike(manual = true, overrideTargetsJson = overrideTargets) { progress ->
                        report(progress, false)
                    }
                    io.github.juwanhwang.autoqqpet.hook.ProfileLikeScheduler.sync()
                    report(res.summary, true)
                }
            }
        }.onFailure { report("未完成 · ${it.message ?: "请查看当日日志"}", true) }
    }

    /** 供 [DailySparkScheduler] 定时自动踩一踩调用：必须在 tick 线程上运行，完成后回调结果。 */
    fun runScheduledSpark(
        onBatchHeartbeat: () -> Unit = {},
        onComplete: (summary: String, outcome: ScheduledSparkOutcome, acctUin: String) -> Unit,
    ) {
        runCatching {
            startSpark(
                report = { _, _ -> },
                overrideQuickTargets = null,
                onBatchHeartbeat = onBatchHeartbeat,
                onFinished = onComplete,
            )
        }.onFailure {
            onComplete("未完成 · ${it.message ?: "请查看当日日志"}", ScheduledSparkOutcome.INCOMPLETE, "")
        }
    }

    private fun refreshSparkProgress(
        friends: io.github.juwanhwang.autoqqpet.pet.FriendManager,
        plan: io.github.juwanhwang.autoqqpet.pet.FriendManager.ManualSparkPlan,
        pushStatus: Boolean = false,
    ) {
        runCatching {
            HostRuntime.view.sparkProgress = friends.sparkProgress(plan.selfUin, plan.customTargets)
            if (pushStatus) HostRuntime.sendStatus(HostRuntime.lastState, heartbeat = true)
        }
    }

    internal fun startSpark(
        report: (String, Boolean) -> Unit,
        overrideQuickTargets: String? = null,
        onBatchHeartbeat: () -> Unit = {},
        onFinished: ((summary: String, outcome: ScheduledSparkOutcome, acctUin: String) -> Unit)? = null,
    ) {
        val isScheduled = onFinished != null
        // 手动点「手动踩踩」允许重试当天被服务端拒单写进 spark_skip 的好友；后台定时则跳过它们避免反复撞墙
        val includeSkipped = !isScheduled
        if (sparkRunning) {
            val msg = "已有一轮踩踩正在进行"
            report(msg, true)
            onFinished?.invoke(msg, ScheduledSparkOutcome.INCOMPLETE, "")
            return
        }
        val friends = HostRuntime.friends ?: error("好友列表还未就绪")
        val policy = HostRuntime.policy ?: error("火花名单还未就绪")
        val sp = HostRuntime.settings()
        val quickJson = overrideQuickTargets ?: sp?.let { SettingKeys.string(it, SettingKeys.QUICK_SPARK_TARGETS) }
        val day = Day.today()
        // 拉名册/火花列表可能耗时数十秒，提前置位防 60s 心跳在准备期误判空闲而并发补排
        sparkRunning = true
        val plan = try {
            friends.manualSparkPlan(quickJson, includeSkipped = includeSkipped)
        } catch (t: Throwable) {
            sparkRunning = false
            throw t
        }
        val targets = plan.targets
        val acctTag = "账号 ${plan.selfUin}"
        if (targets.isEmpty()) {
            sparkRunning = false
            refreshSparkProgress(friends, plan, pushStatus = true)
            val msg = when {
                plan.eligibleCount <= 0 -> "$acctTag 当前没有可踩的好友"
                plan.skippedCount > 0 -> "$acctTag 今天其余好友已踩完（有 ${plan.skippedCount} 人被拒跳过，点手动踩踩可重试）"
                plan.customMode -> "$acctTag 专属踩踩好友今天已全部踩完"
                else -> "$acctTag 今天没有待踩的好友"
            }
            report(msg, true)
            if (onFinished != null) {
                if (plan.eligibleCount > 0) {
                    if (plan.selfUin.isNotBlank()) {
                        HostRuntime.daily?.setCount(io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.doneKey(plan.selfUin), 1)
                    }
                    onFinished(msg, ScheduledSparkOutcome.COMPLETED, plan.selfUin)
                } else {
                    // 有效名单为空、未实际完成任何目标：不写死 daily_spark_done，避免误锁死当天
                    onFinished(msg, ScheduledSparkOutcome.EMPTY_TARGETS, plan.selfUin)
                }
            }
            return
        }
        var offset = 0
        var done = 0
        var skipped = 0
        var cooldownResumes = 0

        // 每批结束把执行权还给同一队列中等待的托管任务。
        fun batch() {
            try {
                onBatchHeartbeat()
                val settings = HostRuntime.settings() ?: error("无法读取火花设置")
                val cap = SettingKeys.int(settings, SettingKeys.SPARK_MAX)
                val now = System.currentTimeMillis()
                val backoffLeft = (policy.sparkBackoffUntil(plan.selfUin) - now).coerceAtLeast(0L)
                if (backoffLeft > 0L && offset < targets.size) {
                    // 定时任务交给 DailySparkScheduler 用抗 Doze 闹钟在冷却后补跑；手动触发则在退避后自动续踩
                    if (isScheduled || cooldownResumes >= MAX_MANUAL_COOLDOWN_RESUMES) {
                        sparkRunning = false
                        refreshSparkProgress(friends, plan, pushStatus = true)
                        val rem = targets.size - offset
                        val msg = "$acctTag · 本次已踩 $done / ${targets.size} 人 · 触发冷却（剩余 $rem 人，冷却后自动续踩）"
                        report(msg, true)
                        onFinished?.invoke(msg, ScheduledSparkOutcome.INCOMPLETE, plan.selfUin)
                        return
                    }
                    cooldownResumes++
                    val waitMs = backoffLeft.coerceAtMost(15 * 60_000L) + 2_000L
                    val mins = ((waitMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                    report("正在踩踩（$acctTag）· 已踩 $done / ${targets.size} 人 · 冷却约 ${mins} 分钟后自动续踩", false)
                    mainHandler.postDelayed({ Workers.tick.execute(::batch) }, waitMs)
                    return
                }
                val stop = when {
                    Day.today() != day || HostRuntime.friends !== friends -> "日期或会话已切换"
                    offset >= targets.size -> null
                    !plan.customMode && cap > 0 && policy.sparkDayCount(plan.selfUin) >= cap -> "已达每日上限"
                    else -> null
                }
                if (stop != null || offset >= targets.size) {
                    sparkRunning = false
                    refreshSparkProgress(friends, plan, pushStatus = true)
                    val completedAll = stop == null || stop == "已达每日上限"
                    val skipNote = if (skipped > 0) " · 被拒跳过 $skipped 人" else ""
                    val msg = "$acctTag · 本次已踩 $done / ${targets.size} 人$skipNote" + (stop?.let { " · $it" } ?: "")
                    report(msg, true)
                    if (onFinished != null) {
                        if (completedAll && plan.selfUin.isNotBlank()) {
                            HostRuntime.daily?.setCount(io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.doneKey(plan.selfUin), 1)
                        }
                        onFinished(
                            msg,
                            if (completedAll) ScheduledSparkOutcome.COMPLETED else ScheduledSparkOutcome.INCOMPLETE,
                            plan.selfUin,
                        )
                    }
                    return
                }
                val size = SettingKeys.int(settings, SettingKeys.SPARK_PER_ROUND).coerceIn(1, 30)
                val end = minOf(offset + size, targets.size)
                val res = friends.manualSparkBatchDetailed(
                    targets.subList(offset, end),
                    cap,
                    day,
                    accountUin = plan.selfUin,
                    customMode = plan.customMode,
                    includeSkipped = includeSkipped,
                )
                done += res.done
                skipped += res.skipped
                // 只按实际处理完的人数推进 offset，遇瞬态失败/离线时绝不跳过本批剩下的未踩好友
                offset += res.processed
                refreshSparkProgress(friends, plan, pushStatus = res.offline || res.hitCap)
                if (res.offline) {
                    sparkRunning = false
                    val rem = (targets.size - offset).coerceAtLeast(0)
                    val msg = "$acctTag · 本次已踩 $done / ${targets.size} 人 · QQ 已离线（剩余 $rem 人）"
                    report(msg, true)
                    onFinished?.invoke(msg, ScheduledSparkOutcome.INCOMPLETE, plan.selfUin)
                    return
                }
                if (res.hitCap) {
                    sparkRunning = false
                    val msg = "$acctTag · 本次已踩 $done / ${targets.size} 人 · 已达每日上限"
                    report(msg, true)
                    if (onFinished != null) {
                        if (plan.selfUin.isNotBlank()) {
                            HostRuntime.daily?.setCount(io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.doneKey(plan.selfUin), 1)
                        }
                        onFinished(msg, ScheduledSparkOutcome.COMPLETED, plan.selfUin)
                    }
                    return
                }
                if (offset < targets.size) {
                    report("正在踩踩（$acctTag）· 已踩 $done / ${targets.size} 人", false)
                }
                Workers.tick.execute(::batch)
            } catch (e: Exception) {
                sparkRunning = false
                refreshSparkProgress(friends, plan, pushStatus = true)
                val msg = "$acctTag · 本次已踩 $done 人，未完成 · ${e.message}"
                report(msg, true)
                onFinished?.invoke(msg, ScheduledSparkOutcome.INCOMPLETE, plan.selfUin)
            }
        }
        batch()
    }
}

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
    // 此标记及所有分批工作都在同一条 tick 线程读写。
    private var sparkRunning = false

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
    fun runScheduledSpark(onComplete: (summary: String, completedAll: Boolean, acctUin: String) -> Unit) {
        runCatching {
            startSpark(
                report = { _, _ -> },
                overrideQuickTargets = null,
                onFinished = onComplete,
            )
        }.onFailure {
            onComplete("未完成 · ${it.message ?: "请查看当日日志"}", false, "")
        }
    }

    private fun startSpark(
        report: (String, Boolean) -> Unit,
        overrideQuickTargets: String? = null,
        onFinished: ((summary: String, completedAll: Boolean, acctUin: String) -> Unit)? = null,
    ) {
        if (sparkRunning) {
            val msg = "已有一轮踩踩正在进行"
            report(msg, true)
            onFinished?.invoke(msg, false, "")
            return
        }
        val friends = HostRuntime.friends ?: error("好友列表还未就绪")
        val policy = HostRuntime.policy ?: error("火花名单还未就绪")
        val sp = HostRuntime.settings()
        val quickJson = overrideQuickTargets ?: sp?.let { SettingKeys.string(it, SettingKeys.QUICK_SPARK_TARGETS) }
        val day = Day.today()
        val plan = friends.manualSparkPlan(quickJson)
        val targets = plan.targets
        val acctTag = "账号 ${plan.selfUin}"
        if (targets.isEmpty()) {
            val msg = if (plan.customMode) "$acctTag 专属踩踩好友今天已全部踩完" else "$acctTag 今天没有待踩的好友"
            report(msg, true)
            if (plan.selfUin.isNotBlank()) {
                HostRuntime.daily?.setCount(io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.doneKey(plan.selfUin), 1)
            }
            if (onFinished != null) onFinished(msg, true, plan.selfUin)
            else io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.sync()
            return
        }
        var offset = 0
        var done = 0
        sparkRunning = true

        // 每批结束把执行权还给同一队列中等待的托管任务。
        fun batch() {
            try {
                val settings = HostRuntime.settings() ?: error("无法读取火花设置")
                val cap = SettingKeys.int(settings, SettingKeys.SPARK_MAX)
                val stop = when {
                    Day.today() != day || HostRuntime.friends !== friends -> "日期或会话已切换"
                    policy.sparkBackoffUntil() > System.currentTimeMillis() -> "火花请求正在冷却"
                    offset == targets.size -> null
                    !plan.customMode && cap > 0 && policy.dayCount("spark") >= cap -> "已达每日上限"
                    else -> null
                }
                if (stop != null || offset == targets.size) {
                    sparkRunning = false
                    val completedAll = stop == null || stop == "已达每日上限"
                    val msg = "$acctTag · 本次已踩 $done / ${targets.size} 人" + (stop?.let { " · $it" } ?: "")
                    report(msg, true)
                    if (completedAll && plan.selfUin.isNotBlank()) {
                        HostRuntime.daily?.setCount(io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.doneKey(plan.selfUin), 1)
                    }
                    if (onFinished != null) onFinished(msg, completedAll, plan.selfUin)
                    else io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.sync()
                    return
                }
                val size = SettingKeys.int(settings, SettingKeys.SPARK_PER_ROUND).coerceIn(1, 6)
                val end = minOf(offset + size, targets.size)
                done += friends.manualSparkBatch(targets.subList(offset, end), cap, day, accountUin = plan.selfUin, customMode = plan.customMode)
                offset = end
                report("正在踩踩（$acctTag）· 已踩 $done / ${targets.size} 人", false)
                Workers.tick.execute(::batch)
            } catch (e: Exception) {
                sparkRunning = false
                val msg = "$acctTag · 本次已踩 $done 人，未完成 · ${e.message}"
                report(msg, true)
                onFinished?.invoke(msg, false, plan.selfUin)
            }
        }
        batch()
    }
}

package io.github.juwanhwang.autoqqpet.hook

import android.content.Intent
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.pet.AdSweepState

/** 历史广告补领的当前进度：保存在 QQ 进程，按需广播给模块 App。 */
object AdSweepHost {
    @Volatile private var state = AdSweepState.Progress()
    @Volatile private var cancelRequested = false
    @Volatile private var workerThread: Thread? = null
    private val lock = Any()

    fun current(): AdSweepState.Progress = synchronized(lock) { state }

    fun attachWorker(t: Thread) {
        synchronized(lock) { workerThread = t }
    }

    fun detachWorker(t: Thread) {
        synchronized(lock) {
            if (workerThread === t) workerThread = null
        }
    }

    fun requestCancel() {
        val (cur, worker) = synchronized(lock) {
            cancelRequested = true
            state to workerThread
        }
        worker?.interrupt()
        if (cur.running) {
            publish(cur.copy(current = "正在取消…"))
        } else {
            // 若 QQ 侧并未在跑（如 QQ 重启后 App 侧缓存仍显示 running=true），立刻推一帧停止态清理界面
            publish(
                cur.copy(
                    running = false,
                    current = "",
                    stop = if (cur.stop.isNotEmpty()) cur.stop else "已取消",
                    endedAt = if (cur.endedAt > 0L) cur.endedAt else System.currentTimeMillis(),
                ),
            )
        }
    }

    fun clearCancel() { cancelRequested = false }

    fun isCancelRequested(): Boolean = cancelRequested

    fun publish(p: AdSweepState.Progress) {
        synchronized(lock) { state = p }
        val ctx = HostRuntime.appContext() ?: return
        runCatching {
            ctx.sendBroadcast(
                Intent(AdSweepState.ACTION)
                    .setPackage(BuildConfig.APPLICATION_ID)
                    .putExtra(AdSweepState.EXTRA, p.json()),
            )
        }
    }
}

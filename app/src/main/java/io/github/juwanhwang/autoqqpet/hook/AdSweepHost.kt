package io.github.juwanhwang.autoqqpet.hook

import android.content.Intent
import android.os.SystemClock
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.pet.AdSweepState
import io.github.juwanhwang.autoqqpet.pet.AdSweepState.Progress

/** 启动、查询和取消在命令到达时串行处理，只有实际扫描/补领在独立线程执行。 */
internal class AdSweepController(private val send: (Progress) -> Unit) {
    private var state = Progress()
    private var active: Session? = null

    private class Session {
        @Volatile var cancelled = false
        lateinit var worker: Thread
        var result: Progress? = null
    }

    @Synchronized fun current(): Progress = state

    // 查询只重播，不允许把查询时读到的旧进度写回去。
    @Synchronized fun query() { runCatching { send(state) } }

    @Synchronized fun start(work: (cancelled: () -> Boolean, progress: (Progress) -> Unit) -> Unit): Boolean {
        if (active != null) {
            query()
            return false
        }
        val session = Session()
        val startedAt = maxOf(System.currentTimeMillis(), state.startedAt + 1)
        session.worker = Thread({
            var error: Throwable? = null
            try {
                if (!session.cancelled) work({ session.cancelled }, { update(session, it) })
            } catch (t: Throwable) {
                error = t
            } finally {
                finish(session, error)
            }
        }, "AdHistorySweep").apply { isDaemon = true }
        active = session
        state = Progress(running = true, current = "正在准备", startedAt = startedAt)
        query()
        try {
            session.worker.start()
        } catch (t: Throwable) {
            finish(session, t)
            return false
        }
        return true
    }

    @Synchronized fun cancel(startedAt: Long = 0L) {
        val session = active
        // 迟到的旧页面取消指令不能中断刚开始的新一轮。
        if (session != null && (startedAt == 0L || startedAt == state.startedAt) && !session.cancelled) {
            session.cancelled = true
            state = state.copy(cancelling = true, current = "正在取消…")
            session.worker.interrupt()
        }
        query()
    }

    @Synchronized private fun update(session: Session, p: Progress) {
        if (active !== session) return
        if (!p.running) {
            // 工作线程退出、释放占位之后才允许界面再次启动。
            session.result = p
        } else if (!session.cancelled) {
            state = p.copy(startedAt = state.startedAt)
            query()
        }
    }

    @Synchronized private fun finish(session: Session, error: Throwable?) {
        if (active !== session) return
        val result = session.result
        val stop = when {
            session.cancelled || error is InterruptedException -> "已取消"
            error != null -> "补领中断（${error.javaClass.simpleName}），请重试"
            result == null -> "补领未启动，请检查 QQ 登录状态"
            else -> result.stop
        }
        active = null
        state = (result ?: state).copy(
            running = false, cancelling = false, current = "", stop = stop,
            startedAt = state.startedAt, endedAt = System.currentTimeMillis(),
        )
        query()
        if (error != null && !session.cancelled) PLog.e("Autoqqpet", "历史广告补领中断", error)
    }
}

internal val AdSweepHost = AdSweepController { p ->
    HostRuntime.appContext()?.sendBroadcast(
        Intent(AdSweepState.ACTION)
            .setPackage(BuildConfig.APPLICATION_ID)
            .putExtra(AdSweepState.EXTRA, p.json())
            .putExtra(AdSweepState.REVISION, SystemClock.elapsedRealtimeNanos()),
    )
}

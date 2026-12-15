package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.AdSweepController
import io.github.juwanhwang.autoqqpet.optimizer.AdHistorySweeper
import io.github.juwanhwang.autoqqpet.pet.AdSweepState.Progress
import io.github.juwanhwang.autoqqpet.pet.OutingPage
import io.github.juwanhwang.autoqqpet.pet.OutingRecord
import io.github.juwanhwang.autoqqpet.pet.service.RewardAdApi
import io.github.juwanhwang.autoqqpet.pet.service.RewardAdApi.AdResult
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdSweepTest {
    private val app: Context get() = ApplicationProvider.getApplicationContext()
    private val terminals = LinkedBlockingQueue<Progress>()
    private val host = AdSweepController { if (!it.running) terminals.add(it) }
    private val success = AdResult(true, 0, "已领取")
    private fun record(ms: Long) = OutingRecord("6400_$ms", "打工", 1, "", ms)
    private fun terminal() = checkNotNull(terminals.poll(3, TimeUnit.SECONDS)) { "未收到停止状态" }

    @Before fun reset() {
        app.getSharedPreferences("autoqqpet_ad_history", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun cancelAndRestartDoNotInheritWorkersOrStaleMessages() {
        val firstEntered = CountDownLatch(1)
        lateinit var firstProgress: (Progress) -> Unit
        assertTrue(host.start { cancelled, publish ->
            firstProgress = publish
            firstEntered.countDown()
            try {
                CountDownLatch(1).await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                if (cancelled()) publish(Progress(running = true, current = "旧进度"))
            }
        })
        assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
        val old = host.current().startedAt
        assertFalse(host.start { _, _ -> error("重复启动") })
        host.cancel(old)
        assertEquals("已取消", terminal().stop)
        val release = CountDownLatch(1)
        assertTrue(host.start { _, publish ->
            release.await(3, TimeUnit.SECONDS)
            publish(Progress(done = 1, ok = 1))
        })
        val second = host.current()
        assertTrue(second.running && second.startedAt > old)
        host.cancel(old)
        firstProgress(Progress(running = true, current = "迟到的旧轮进度"))
        host.query()
        assertEquals(second, host.current())
        release.countDown()
        val end = terminal()
        assertFalse(end.running)
        assertEquals(1, end.ok)
        host.query()
        assertEquals(end, terminal())
    }

    @Test fun failureAndMissingServiceAlwaysReleaseTheSlot() {
        assertTrue(host.start { _, report ->
            report(Progress(running = true, scanned = 8))
            error("模拟服务异常")
        })
        val failure = terminal()
        assertEquals(8, failure.scanned)
        assertTrue(failure.stop.contains("中断"))
        assertTrue(host.start { _, _ -> })
        assertTrue(terminal().stop.contains("未启动"))
        assertTrue(host.start { _, report -> report(Progress(ok = 1)) })
        assertEquals(1, terminal().ok)
    }

    @Test fun cancellationDuringScanKeepsEarlierPagesAndDeduplicatesOverlaps() {
        val seen = mutableListOf<String>()
        var cancel = false
        val first = AdHistorySweeper(app, {}, { if (it.scanned > 0) cancel = true }, { "pet" },
            { _, _ -> OutingPage(listOf(record(300))) },
            { _, _, _, _ -> error("扫描未完成不应补领") })
        assertEquals("已取消", first.sweep(cancelled = { cancel }).stop)
        val cursors = mutableListOf<Long>()
        val next = AdHistorySweeper(app, {}, {}, { "pet" },
            { _, cursor ->
                cursors += cursor
                if (cursor == 300L) OutingPage(listOf(record(300), record(200))) else OutingPage(emptyList())
            },
            { _, id, _, _ -> seen += id; success })
        assertEquals(2, next.sweep().ok)
        assertEquals(listOf(300L, 200L), cursors)
        assertEquals(listOf("6400_300", "6400_200"), seen)
    }

    @Test fun confirmedResultRacingCancelIsSavedAndOnlyRemainderIsRetried() {
        var cancel = false
        val calls = mutableListOf<String>()
        val sweep = AdHistorySweeper(app, {}, {}, { "pet" },
            { _, _ -> OutingPage(listOf(record(20), record(10))) },
            { _, id, _, _ -> calls += id; cancel = true; success })
        val stopped = sweep.sweep(2, cancelled = { cancel })
        assertEquals("已取消", stopped.stop)
        assertEquals(1, stopped.ok)
        val retry = AdHistorySweeper(app, {}, {}, { "pet" },
            { _, _ -> error("有待补记录，无需重新扫描") },
            { _, id, _, _ -> calls += id; success })
        assertEquals(1, retry.sweep().ok)
        assertEquals(listOf("6400_20", "6400_10"), calls)
    }

    @Test fun interruptedClaimStaysPendingAndNextStartCanComplete() {
        val entered = CountDownLatch(1)
        val calls = mutableListOf<String>()
        assertTrue(host.start { cancelled, publish ->
            AdHistorySweeper(app, {}, publish, { "pet" }, { _, _ -> OutingPage(listOf(record(10))) },
                { _, id, _, _ ->
                    calls += id
                    entered.countDown()
                    try { CountDownLatch(1).await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                    AdResult(false, RewardAdApi.CODE_CANCELLED, "已取消")
                }).sweep(1, cancelled = cancelled)
        })
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        host.cancel()
        val p = terminal()
        assertEquals(1, p.pending)
        assertEquals(0, p.done)
        assertTrue(host.start { cancelled, publish ->
            AdHistorySweeper(app, {}, publish, { "pet" }, { _, _ -> error("不应重复扫描") },
                { _, id, _, _ -> calls += id; success }).sweep(cancelled = cancelled)
        })
        val finished = terminal()
        assertEquals(1, finished.ok)
        assertEquals(0, finished.pending)
        assertEquals(listOf("6400_10", "6400_10"), calls)
    }
}

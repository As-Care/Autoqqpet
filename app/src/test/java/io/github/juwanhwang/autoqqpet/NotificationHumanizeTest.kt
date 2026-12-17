package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationHumanizeTest {

    @Test
    fun hidesInternalStoryUuidUsingStructuredSnapshot() {
        val now = 1_700_000_000_000L
        val snapshot = JSONObject()
            .put("config", JSONObject().put("mode", "auto"))
            .put(
                "task",
                JSONObject()
                    .put("kind", "study")
                    .put("name", "格斗训练")
                    .put("story_id", "6100_043fdd44-9b71-41ae-a8ce-1e9e97130fea")
                    .put("ends_at", now + 74_000L),
            )
            .toString()

        val copy = KeepAliveService.formatNotification(
            autoOn = true,
            offlineStopped = false,
            state = "busy:6100_043fdd44-9b71-41ae-a8ce-1e9e97130fea 剩 74s（30s后扫福袋）",
            healthy = true,
            hbSec = 3,
            wakeSec = 74,
            snapshotJson = snapshot,
            nowMs = now,
        )

        assertEquals("QQ 宠物托管 · 运行中 · 最优调度", copy.title)
        assertEquals("正在上课 · 格斗训练 · 剩 1分14秒（30s后扫福袋）", copy.text)
        assertEquals("正常 · 心跳 3秒前 · 下次唤醒 1分14秒后", copy.statusLine)
        assertFalse(copy.bigText.contains("6100_"))
        assertFalse(copy.bigText.contains("043fdd44"))
    }

    @Test
    fun fallbackSanitizesBusyUuidWhenSnapshotMissing() {
        val study = KeepAliveService.formatNotification(
            autoOn = true,
            offlineStopped = false,
            state = "busy:6100_043fdd44-9b71-41ae-a8ce-1e9e97130fea 剩 74s",
            healthy = true,
            hbSec = 10,
            wakeSec = 80,
            snapshotJson = "",
        )
        assertEquals("正在上课 · 剩 1分14秒", study.text)
        assertFalse(study.text.contains("6100_"))

        val work = KeepAliveService.formatNotification(
            autoOn = true,
            offlineStopped = false,
            state = "busy:6400_abcd-ef01 剩 3660s",
            healthy = true,
            hbSec = 5,
            wakeSec = 3660,
            snapshotJson = "",
        )
        assertEquals("正在打工 · 剩 1小时1分", work.text)

        val adv = KeepAliveService.formatNotification(
            autoOn = true,
            offlineStopped = false,
            state = "busy:6700_xyz 剩 35s",
            healthy = true,
            hbSec = 2,
            wakeSec = 35,
            snapshotJson = "",
        )
        assertEquals("正在冒险 · 剩 35秒", adv.text)
        assertTrue(adv.statusLine.contains("下次唤醒 35秒后"))
    }

    @Test
    fun formatDurationShortHandlesSecondsMinutesAndHours() {
        assertEquals("0秒", KeepAliveService.formatDurationShort(0))
        assertEquals("45秒", KeepAliveService.formatDurationShort(45))
        assertEquals("1分", KeepAliveService.formatDurationShort(60))
        assertEquals("1分14秒", KeepAliveService.formatDurationShort(74))
        assertEquals("1小时", KeepAliveService.formatDurationShort(3600))
        assertEquals("2小时5分", KeepAliveService.formatDurationShort(7500))
    }
}

package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.LiveState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Zygisk 零 Hook 注入模式的启用状态判定与快照字段解析测试。
 */
class ZygiskModeTest {

    @Test
    fun `LSPosed 绑定时直接判已启用`() {
        val r = LiveState.resolveModuleEnabled(
            xposedBound = true,
            lastHeartbeatAt = 0L,
            snapshotLoader = null,
            snapshotAt = 0L,
            now = 10_000L,
            processAgeMs = 5_000L,
        )
        assertEquals(true, r)
    }

    @Test
    fun `无 LSPosed 但收到 QQ 心跳时判已启用（Zygisk 模式）`() {
        val r = LiveState.resolveModuleEnabled(
            xposedBound = false,
            lastHeartbeatAt = 9_500L,
            snapshotLoader = null,
            snapshotAt = 0L,
            now = 10_000L,
            processAgeMs = 5_000L,
        )
        assertEquals(true, r)
    }

    @Test
    fun `无 LSPosed 且暂无心跳，但 24 小时内有过 Zygisk 快照仍判已启用`() {
        val now = 1_760_500_000_000L
        val r = LiveState.resolveModuleEnabled(
            xposedBound = false,
            lastHeartbeatAt = 0L,
            snapshotLoader = "zygisk",
            snapshotAt = now - 3_600_000L,
            now = now,
            processAgeMs = 5_000L,
        )
        assertEquals(true, r)
    }

    @Test
    fun `超过 24 小时的旧 Zygisk 快照不再误判已启用`() {
        val now = 1_760_500_000_000L
        val r = LiveState.resolveModuleEnabled(
            xposedBound = false,
            lastHeartbeatAt = 0L,
            snapshotLoader = "zygisk",
            snapshotAt = now - 25L * 3600_000L,
            now = now,
            processAgeMs = 5_000L,
        )
        assertEquals(false, r)
    }

    @Test
    fun `启动前 2_5 秒内返回 null 等待异步连接`() {
        val r = LiveState.resolveModuleEnabled(
            xposedBound = false,
            lastHeartbeatAt = 0L,
            snapshotLoader = null,
            snapshotAt = 0L,
            now = 10_000L,
            processAgeMs = 1_200L,
        )
        assertNull(r)
    }

    @Test
    fun `FullSnapshot 正确解析 health loader 字段`() {
        val json = """
            {
              "v": 2,
              "at": 1760500000000,
              "health": {
                "loader": "zygisk",
                "process": "com.tencent.mobileqq",
                "pid": 1234,
                "pet_ready": true
              }
            }
        """.trimIndent()
        val snap = FullSnapshot.parse(json)
        assertTrue(snap != null)
        assertEquals("zygisk", snap!!.health.loader)
        assertEquals("com.tencent.mobileqq", snap.health.process)
        assertEquals(true, snap.health.petReady)
    }

    @Test
    fun `postAppSpecialize 阶段未改名时的 zygote64 cmdline 视为未知而非子进程`() {
        assertNull(io.github.juwanhwang.autoqqpet.hook.LoaderProbes.parseCmdline("zygote64\u0000".toByteArray()))
        assertNull(io.github.juwanhwang.autoqqpet.hook.LoaderProbes.parseCmdline("zygote\u0000".toByteArray()))
        assertNull(io.github.juwanhwang.autoqqpet.hook.LoaderProbes.parseCmdline("usap64\u0000".toByteArray()))
        assertEquals(
            "com.tencent.mobileqq",
            io.github.juwanhwang.autoqqpet.hook.LoaderProbes.parseCmdline("com.tencent.mobileqq\u0000".toByteArray()),
        )
    }
}

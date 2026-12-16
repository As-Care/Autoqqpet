package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.screens.hostVersionMismatchHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForceRestartQQTest {

    @Test
    fun rootForceStopThenNativeLaunchReturnsRestarted() {
        val cmds = mutableListOf<String>()
        var slept = 0L
        var appInfoOpened = false

        val outcome = Backend.restartQQBlocking(
            runRootCommand = { cmd, _ -> cmds += cmd; true },
            sleepMs = { slept += it },
            launchQQ = { true },
            openAppInfo = { appInfoOpened = true; true },
        )

        assertEquals(Backend.RestartQQOutcome.RESTARTED, outcome)
        assertEquals(listOf(Backend.CMD_FORCE_STOP_QQ), cmds)
        assertEquals(500L, slept)
        assertTrue(!appInfoOpened)
    }

    @Test
    fun rootForceStopFallsBackToRootMonkeyWhenNativeLaunchFails() {
        val cmds = mutableListOf<String>()

        val outcome = Backend.restartQQBlocking(
            runRootCommand = { cmd, _ -> cmds += cmd; true },
            sleepMs = {},
            launchQQ = { false },
            openAppInfo = { false },
        )

        assertEquals(Backend.RestartQQOutcome.RESTARTED, outcome)
        assertEquals(listOf(Backend.CMD_FORCE_STOP_QQ, Backend.CMD_LAUNCH_QQ_FALLBACK), cmds)
    }

    @Test
    fun rootForceStopReturnsStoppedOnlyWhenAllLaunchesFail() {
        val outcome = Backend.restartQQBlocking(
            runRootCommand = { cmd, _ -> cmd == Backend.CMD_FORCE_STOP_QQ },
            sleepMs = {},
            launchQQ = { false },
            openAppInfo = { true },
        )

        assertEquals(Backend.RestartQQOutcome.STOPPED_ONLY, outcome)
    }

    @Test
    fun noRootFallsBackToOpeningQQAppInfoWithoutLaunching() {
        var launched = false
        var slept = false

        val outcome = Backend.restartQQBlocking(
            runRootCommand = { _, _ -> false },
            sleepMs = { slept = true },
            launchQQ = { launched = true; true },
            openAppInfo = { true },
        )

        assertEquals(Backend.RestartQQOutcome.OPENED_APP_INFO, outcome)
        assertTrue(!launched)
        assertTrue(!slept)
    }

    @Test
    fun noRootAndAppInfoFailedReturnsFailed() {
        val outcome = Backend.restartQQBlocking(
            runRootCommand = { _, _ -> false },
            sleepMs = {},
            launchQQ = { true },
            openAppInfo = { false },
        )

        assertEquals(Backend.RestartQQOutcome.FAILED, outcome)
    }

    @Test
    fun fullSnapshotParsesHealthModVersionAndDetectsMismatch() {
        val now = 1_797_409_000_000L
        val oldSnap = FullSnapshot.parse(
            """{"v":2,"at":${now - 5_000},"auto_on":true,"health":{"pid":12345,"mod_ver":"2.2.22","mod_code":86}}""",
        )
        assertNotNull(oldSnap)
        assertEquals("2.2.22", oldSnap!!.health.modVersion)
        assertEquals(86, oldSnap.health.modCode)

        val mismatch = hostVersionMismatchHint(
            PetSnapshot.EMPTY.copy(full = oldSnap),
            now = now,
            appVersionName = "2.2.23",
            appVersionCode = 87,
        )
        assertNotNull(mismatch)
        assertTrue(mismatch!!.contains("v2.2.22"))
        assertTrue(mismatch.contains("v2.2.23"))

        // 相同版本不提示
        val sameSnap = FullSnapshot.parse(
            """{"v":2,"at":${now - 5_000},"auto_on":true,"health":{"pid":12345,"mod_ver":"2.2.23","mod_code":87}}""",
        )
        assertNull(
            hostVersionMismatchHint(
                PetSnapshot.EMPTY.copy(full = sameSnap),
                now = now,
                appVersionName = "2.2.23",
                appVersionCode = 87,
            ),
        )

        // 旧版未上报 mod_code 但有真实 QQ 进程 pid>0 时仍提示
        val legacySnap = FullSnapshot.parse(
            """{"v":2,"at":${now - 5_000},"auto_on":true,"health":{"pid":12345}}""",
        )
        val legacyHint = hostVersionMismatchHint(
            PetSnapshot.EMPTY.copy(full = legacySnap),
            now = now,
            appVersionName = "2.2.23",
            appVersionCode = 87,
        )
        assertNotNull(legacyHint)
        assertTrue(legacyHint!!.contains("旧版模块"))

        // 过期快照或测试夹具（pid=0）不误报
        val staleSnap = FullSnapshot.parse(
            """{"v":2,"at":${now - PetSnapshot.STALE_MS - 1_000},"auto_on":true,"health":{"pid":12345,"mod_ver":"2.2.22","mod_code":86}}""",
        )
        assertNull(hostVersionMismatchHint(PetSnapshot.EMPTY.copy(full = staleSnap), now, "2.2.23", 87))
        val fixtureSnap = FullSnapshot.parse(
            """{"v":2,"at":${now - 1_000},"auto_on":true,"health":{"pid":0}}""",
        )
        assertNull(hostVersionMismatchHint(PetSnapshot.EMPTY.copy(full = fixtureSnap), now, "2.2.23", 87))
    }
}

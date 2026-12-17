package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.store.UserSpace
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UserSpaceCloneTest {

    @Test
    fun userIdExtractionAndCloneDetection() {
        assertEquals(0, UserSpace.currentUserId(10524))
        assertFalse(UserSpace.isCloneUser(0))

        assertEquals(999, UserSpace.currentUserId(99_910_524))
        assertTrue(UserSpace.isCloneUser(999))

        assertEquals(10, UserSpace.currentUserId(1_010_524))
        assertTrue(UserSpace.isCloneUser(10))
    }

    @Test
    fun restartQQBlockingScopesCommandsStrictlyToCurrentUser() {
        val mainCmds = mutableListOf<String>()
        val mainRes = Backend.restartQQBlocking(
            runRootCommand = { cmd, _ -> mainCmds += cmd; true },
            sleepMs = {},
            launchQQ = { false },
            openAppInfo = { false },
            userId = 0,
        )
        assertEquals(Backend.RestartQQOutcome.RESTARTED, mainRes)
        assertEquals(
            listOf(
                "am force-stop --user 0 com.tencent.mobileqq",
                "monkey -p com.tencent.mobileqq -c android.intent.category.LAUNCHER 1",
            ),
            mainCmds,
        )

        val cloneCmds = mutableListOf<String>()
        val cloneRes = Backend.restartQQBlocking(
            runRootCommand = { cmd, _ -> cloneCmds += cmd; true },
            sleepMs = {},
            launchQQ = { false },
            openAppInfo = { false },
            userId = 999,
        )
        assertEquals(Backend.RestartQQOutcome.RESTARTED, cloneRes)
        assertEquals(
            listOf(
                "am force-stop --user 999 com.tencent.mobileqq",
                "am start --user 999 -n com.tencent.mobileqq/.activity.SplashActivity",
            ),
            cloneCmds,
        )
    }

    @Test
    fun parseUsersAndDetectCloneSpacesPrioritizesCloneWithQQ() {
        val rawUsers = """
            Users:
            	UserInfo{0:机主:4c13} running
            	UserInfo{10:工作资料:1030} running
            	UserInfo{999:MultiApp:40000010} running
        """.trimIndent()

        val profiles = UserSpace.parseUsersOutput(rawUsers)
        assertEquals(listOf(999, 10), profiles.map { it.userId })

        val spaces = UserSpace.detectCloneSpaces("io.github.ascare.autoqqpet") { cmd, _ ->
            when (cmd) {
                "pm list users" -> rawUsers
                "pm list packages --user 999 com.tencent.mobileqq" -> "package:com.tencent.mobileqq\n"
                "pm list packages --user 999 io.github.ascare.autoqqpet" -> ""
                "pm list packages --user 10 com.tencent.mobileqq" -> ""
                "pm list packages --user 10 io.github.ascare.autoqqpet" -> ""
                else -> ""
            }
        }!!
        assertEquals(2, spaces.size)
        assertEquals(999, spaces[0].userId)
        assertTrue(spaces[0].hasQQ)
        assertFalse(spaces[0].hasAutoqqpet)
        assertEquals("应用分身（用户 999）", spaces[0].displayLabel)
        assertEquals(10, spaces[1].userId)
        assertFalse(spaces[1].hasQQ)
        assertEquals("工作资料（用户 10）", spaces[1].displayLabel)

        // 无 Root 时返回 null
        assertNull(UserSpace.detectCloneSpaces("io.github.ascare.autoqqpet") { _, _ -> null })
    }

    @Test
    fun cloneCommandsAndNotificationTitleIsolation() {
        assertEquals(
            "pm install-existing --user 999 io.github.ascare.autoqqpet",
            UserSpace.installCloneCommand(999, "io.github.ascare.autoqqpet"),
        )
        assertEquals(
            "pm uninstall --user 999 io.github.ascare.autoqqpet",
            UserSpace.uninstallCloneCommand(999, "io.github.ascare.autoqqpet"),
        )
        assertEquals(
            "am start --user 999 -n io.github.ascare.autoqqpet/io.github.juwanhwang.autoqqpet.ui.MainActivity",
            UserSpace.launchCloneAppCommand(999, "io.github.ascare.autoqqpet"),
        )

        val mainCopy = KeepAliveService.formatNotification(
            autoOn = true, offlineStopped = false, state = "idle",
            healthy = true, hbSec = 5, wakeSec = 60, isCloneSpace = false,
        )
        assertEquals("QQ 宠物托管 · 运行中", mainCopy.title)

        val cloneCopy = KeepAliveService.formatNotification(
            autoOn = true, offlineStopped = false, state = "idle",
            healthy = true, hbSec = 5, wakeSec = 60, isCloneSpace = true,
        )
        assertEquals("QQ 宠物托管(分身) · 运行中", cloneCopy.title)

        val cloneStopped = KeepAliveService.formatNotification(
            autoOn = false, offlineStopped = true, state = "idle",
            healthy = false, hbSec = 5, wakeSec = -1, isCloneSpace = true,
        )
        assertEquals("QQ 宠物托管(分身) · 已停止", cloneStopped.title)
    }
}

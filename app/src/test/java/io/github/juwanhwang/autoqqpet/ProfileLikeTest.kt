package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.optimizer.ProfileFriendSnapshot
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeClient
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeRunner
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeSchedule
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.service.ProfileFriend
import io.github.juwanhwang.autoqqpet.pet.service.ProfileLikeSendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
class ProfileLikeTest {

    @Test
    fun targetsAreIsolatedPerAccountAndExcludeSelf() {
        var json = ""
        json = ProfileLikeTargets.updateFor(json, "235703780", listOf("10001", "10002", "235703780"))
        json = ProfileLikeTargets.updateFor(json, "1603088717", listOf("20001", "10001"))

        assertEquals(listOf("10001", "10002"), ProfileLikeTargets.targetsFor(json, "235703780"))
        assertEquals(listOf("20001", "10001"), ProfileLikeTargets.targetsFor(json, "1603088717"))

        // 更新副号不影响主号
        json = ProfileLikeTargets.updateFor(json, "1603088717", listOf("30001"))
        assertEquals(listOf("10001", "10002"), ProfileLikeTargets.targetsFor(json, "235703780"))
        assertEquals(listOf("30001"), ProfileLikeTargets.targetsFor(json, "1603088717"))
    }

    @Test
    fun friendSnapshotRoundTripsCleanly() {
        val snap = ProfileFriendSnapshot(
            selfUin = "235703780",
            svip = true,
            fetchedAt = 123456789L,
            friends = listOf(ProfileFriend("10001", "小明"), ProfileFriend("10002", "小红")),
        )
        val parsed = ProfileFriendSnapshot.parse(snap.encode())
        assertNotNull(parsed)
        assertEquals(snap, parsed)
    }

    @Test
    fun scheduleCalculatesTodayOrTomorrowCorrectly() {
        val zone = ZoneId.of("Asia/Shanghai")
        val before = LocalDateTime.of(2026, 12, 3, 7, 50).atZone(zone).toInstant().toEpochMilli()
        val expectedToday = LocalDateTime.of(2026, 12, 3, 8, 30).atZone(zone).toInstant().toEpochMilli()
        val expectedTomorrow = LocalDateTime.of(2026, 12, 4, 8, 30).atZone(zone).toInstant().toEpochMilli()

        assertEquals(expectedToday, ProfileLikeSchedule.nextTriggerAtMillis(before, 8 * 60 + 30, doneToday = false, zone = zone))
        assertEquals(expectedTomorrow, ProfileLikeSchedule.nextTriggerAtMillis(before, 8 * 60 + 30, doneToday = true, zone = zone))

        val after = LocalDateTime.of(2026, 12, 3, 9, 0).atZone(zone).toInstant().toEpochMilli()
        // 今日已过点且未执行：默认 15s 后立刻补跑，绝不跳过一整天
        assertEquals(after + ProfileLikeSchedule.CATCHUP_DELAY_MS, ProfileLikeSchedule.nextTriggerAtMillis(after, 8 * 60 + 30, doneToday = false, zone = zone))
        // 显式关闭补跑或今日已完成时，排到明天
        assertEquals(expectedTomorrow, ProfileLikeSchedule.nextTriggerAtMillis(after, 8 * 60 + 30, doneToday = false, zone = zone, catchUpToday = false))
        assertEquals(expectedTomorrow, ProfileLikeSchedule.nextTriggerAtMillis(after, 8 * 60 + 30, doneToday = true, zone = zone))
    }

    @Test
    fun runnerSends10ForNormalAnd20ForSvipWithPerAccountDedup() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val daily = DailyStore(ctx)
        var targetsJson = ProfileLikeTargets.updateFor("", "111111", listOf("10001", "10002"))
        targetsJson = ProfileLikeTargets.updateFor(targetsJson, "222222", listOf("20001"))

        val sent = mutableListOf<Pair<String, Int>>()
        var curUin = "111111"
        var curSvip = true
        var curLoggedIn = true
        val client = object : ProfileLikeClient {
            override fun isLoggedIn() = curLoggedIn
            override fun currentAccountUin() = curUin
            override fun isSvip() = curSvip
            override fun sendFavoriteBatch(targetUin: String, count: Int): ProfileLikeSendResult {
                sent += targetUin to count
                return ProfileLikeSendResult.Sent(count)
            }
        }
        val runner = ProfileLikeRunner(daily, client, sleeper = {}, rng = Random(1))

        // 主号 SVIP 自动执行：每人 10 + 10 = 20 赞
        val r1 = runner.run(targetsJson, manual = false)
        assertFalse(r1.skipped)
        assertEquals(20, r1.likesPerFriend)
        assertEquals(2, r1.sentTargets)
        assertEquals(listOf("10001" to 10, "10001" to 10, "10002" to 10, "10002" to 10), sent)

        // 主号当天再次自动执行 → 跳过
        sent.clear()
        val r1Again = runner.run(targetsJson, manual = false)
        assertTrue(r1Again.skipped)
        assertTrue(sent.isEmpty())

        // 切到副号（普通号）手动/自动执行 → 不受主号已点影响，每人 10 赞
        curUin = "222222"
        curSvip = false
        val r2 = runner.run(targetsJson, manual = true)
        assertFalse(r2.skipped)
        assertEquals(10, r2.likesPerFriend)
        assertEquals(1, r2.sentTargets)
        assertEquals(listOf("20001" to 10), sent)

        // QQ 未登录时绝不发包
        sent.clear()
        curLoggedIn = false
        val rOff = runner.run(targetsJson, manual = true)
        assertTrue(rOff.skipped)
        assertTrue(sent.isEmpty())
    }
}

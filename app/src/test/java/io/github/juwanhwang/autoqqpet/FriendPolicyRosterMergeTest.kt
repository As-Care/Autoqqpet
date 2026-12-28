package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FriendPolicyRosterMergeTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var policy: FriendPolicy

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        policy = FriendPolicy(app)
    }

    @Test
    fun partialRosterRefreshUnconditionallyPreservesExistingUniqueFriends() {
        // 初始名册含 {A, B}（其中 A 仅来自 source=1 好友栏）
        policy.rememberRosterItems(
            listOf(
                FriendPolicy.RosterItem("10001", "仅好友栏A", "小A"),
                FriendPolicy.RosterItem("10002", "共有B", "小B"),
            ),
            full = true,
            accountUin = "99999",
        )

        // 1) items.size == existing.size（{B, C}）：不能因 size 不小于 existing 就丢掉 A
        policy.rememberRosterItems(
            listOf(
                FriendPolicy.RosterItem("10002", "共有B改名", ""),
                FriendPolicy.RosterItem("10003", "PK池C", "小C"),
            ),
            full = false,
            accountUin = "99999",
        )
        val afterEqual = policy.rosterItems("99999").associateBy { it.uin }
        assertEquals(setOf("10001", "10002", "10003"), afterEqual.keys)
        assertEquals("仅好友栏A", afterEqual["10001"]?.nick)
        assertEquals("共有B改名", afterEqual["10002"]?.nick)
        assertEquals("小B", afterEqual["10002"]?.petName) // 空宠物名不覆盖已有宠物名

        // 2) items.size > existing.size（{B, C, D, E}）：仍必须保留 A
        policy.rememberRosterItems(
            listOf(
                FriendPolicy.RosterItem("10002", "共有B改名", "小B新"),
                FriendPolicy.RosterItem("10003", "PK池C", "小C"),
                FriendPolicy.RosterItem("10004", "新友D", "小D"),
                FriendPolicy.RosterItem("10005", "新友E", "小E"),
            ),
            full = false,
            accountUin = "99999",
        )
        val afterLarger = policy.rosterItems("99999").associateBy { it.uin }
        assertEquals(setOf("10001", "10002", "10003", "10004", "10005"), afterLarger.keys)
        assertEquals("仅好友栏A", afterLarger["10001"]?.nick)
        assertEquals("小B新", afterLarger["10002"]?.petName)
    }

    @Test
    fun fullRosterRefreshReplacesListWhilePreservingAccountIsolation() {
        policy.rememberRosterItems(
            listOf(FriendPolicy.RosterItem("10001", "旧友1"), FriendPolicy.RosterItem("10002", "保留友2", "旧宠名")),
            full = true,
            accountUin = "111",
        )
        policy.rememberRosterItems(
            listOf(FriendPolicy.RosterItem("20001", "B号友1")),
            full = true,
            accountUin = "222",
        )
        // A 号全量刷新：删掉已删好友 10001，同时保留 10002 的非空宠物名兜底，不影响 B 号
        policy.rememberRosterItems(
            listOf(FriendPolicy.RosterItem("10002", "保留友2", "")),
            full = true,
            accountUin = "111",
        )
        val a = policy.rosterItems("111")
        assertEquals(1, a.size)
        assertEquals("10002", a[0].uin)
        assertEquals("旧宠名", a[0].petName)
        assertTrue(policy.rosterItems("222").map { it.uin } == listOf("20001"))
    }
}

package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IndependentFriendListsTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var policy: FriendPolicy

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        policy = FriendPolicy(app)
    }

    @Test
    fun splitPkCareMigrationInheritsLegacyListIdempotently() {
        val migrated = FriendPolicy.splitPkCareMigration(
            mapOf(
                FriendPolicy.KEY_FRIEND_LIST to "111,222",
                FriendPolicy.KEY_FRIEND_LIST_MODE to FriendPolicy.MODE_WL,
            ),
        )
        assertEquals("111,222", migrated[FriendPolicy.KEY_PK_LIST])
        assertEquals(FriendPolicy.MODE_WL, migrated[FriendPolicy.KEY_PK_LIST_MODE])
        assertEquals("111,222", migrated[FriendPolicy.KEY_CARE_LIST])
        assertEquals(FriendPolicy.MODE_WL, migrated[FriendPolicy.KEY_CARE_LIST_MODE])

        // 幂等：两端都已初始化时不再改写
        val second = FriendPolicy.splitPkCareMigration(migrated)
        assertTrue(second.isEmpty())
    }

    @Test
    fun pkLossOnlyExcludesFromPkListWithoutAffectingCareHireOrCoinBag() {
        policy.migrateFriendLists()
        policy.setHireList(listOf("888"))
        policy.setHireListMode(FriendPolicy.MODE_WL)

        // PK 输给 888 并拉黑
        assertEquals("bl", policy.excludeForPkLoss("888"))

        // PK 名单拦截 888，但照顾、雇佣、福袋全部不受影响
        assertFalse(policy.isPkEligible("888", "100"))
        assertTrue(policy.isCareEligible("888", "100"))
        assertTrue(policy.isHireEligible("888", "100"))
        assertTrue(policy.hireReuseAllowed("888", "100"))
        assertFalse(policy.bagBlocked("888"))
    }

    @Test
    fun careWhitelistDoesNotRestrictPkOrHire() {
        policy.migrateFriendLists()
        policy.setCareList(listOf("111"))
        policy.setCareListMode(FriendPolicy.MODE_WL)

        assertTrue(policy.isCareEligible("111", "100"))
        assertFalse(policy.isCareEligible("222", "100"))

        // PK 和雇佣完全不受照顾白名单影响
        assertTrue(policy.isPkEligible("222", "100"))
        assertTrue(policy.isHireEligible("222", "100"))
        assertFalse(policy.bagBlocked("222"))
    }

    @Test
    fun hireListIsCompletelyIndependentFromAutoBlacklistAndPkCareLists() {
        policy.migrateFriendLists()
        policy.setPkList(listOf("333"))
        policy.setPkListMode(FriendPolicy.MODE_BL)
        policy.setCareList(listOf("333"))
        policy.setCareListMode(FriendPolicy.MODE_BL)
        policy.setHireList(listOf("333"))
        policy.setHireListMode(FriendPolicy.MODE_WL)

        // 即使 333 在 PK 黑名单、照顾黑名单中，雇佣白名单里指定了 333 仍允许雇佣与复用
        assertFalse(policy.isPkEligible("333", "100"))
        assertFalse(policy.isCareEligible("333", "100"))
        assertTrue(policy.isHireEligible("333", "100"))
        assertTrue(policy.hireReuseAllowed("333", "100"))
        assertFalse(policy.isHireEligible("444", "100"))
    }

    @Test
    fun coinBagBlacklistAndWhitelistAreIndependentFromPkCareHire() {
        policy.migrateFriendLists()
        policy.setPkList(listOf("111"))
        policy.setPkListMode(FriendPolicy.MODE_BL)
        policy.setCareList(listOf("111"))
        policy.setCareListMode(FriendPolicy.MODE_BL)

        // 默认空名单：不受 PK/照顾名单影响，全部放行
        assertFalse(policy.bagBlocked("111"))
        assertFalse(policy.bagBlocked("222"))

        // 福袋黑名单：选中的好友不抢，未选中的照常抢
        policy.setCoinBagListMode(FriendPolicy.MODE_BL)
        policy.setCoinBagList(listOf("222"))
        assertTrue(policy.bagBlocked("222"))
        assertFalse(policy.bagBlocked("111"))
        assertFalse(policy.bagBlocked("333"))

        // 福袋白名单：只抢选中的好友，未选中的不抢
        policy.setCoinBagListMode(FriendPolicy.MODE_WL)
        policy.setCoinBagList(listOf("111", "333"))
        assertFalse(policy.bagBlocked("111"))
        assertFalse(policy.bagBlocked("333"))
        assertTrue(policy.bagBlocked("222"))
        assertTrue(policy.bagBlocked("444"))

        // 福袋白名单不影响 PK / 照顾 / 雇佣
        assertFalse(policy.isPkEligible("111", "100"))
        assertTrue(policy.isCareEligible("222", "100"))

        // 清空名单恢复不限
        policy.setCoinBagList(emptyList())
        assertFalse(policy.bagBlocked("222"))
    }
}

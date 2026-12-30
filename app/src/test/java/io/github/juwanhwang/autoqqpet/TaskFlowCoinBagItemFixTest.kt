package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.HumanJitter
import io.github.juwanhwang.autoqqpet.pet.FriendManager
import io.github.juwanhwang.autoqqpet.pet.ItemStack
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.pet.service.ItemApi
import io.github.juwanhwang.autoqqpet.pet.service.ItemFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 覆盖四项专项优化与协议修复的回归单测：
 *  1. 学习/打工结算后跳过 `task-gap` 无缝衔接下一轮，短冒险/被拒保留间隔；
 *  2. 福袋唤醒与短周期扫描抖动收紧，消除双重漂移；
 *  3. 加成道具真实背包解析（`0x975f_1` `Lv5/p.f16` + `0x9bd5_1` `Lo5/v`）与 `0x9d9e_0` 传真实 `itemId`；
 *  4. 自己福袋 `0x9acb_0` `msgType=14` 结构化解析、`0x9d71_0` 直取拆袋到账金币与瞬态失败重试判定。
 */
class TaskFlowCoinBagItemFixTest {

    @Test
    fun studyAndWorkSkipTaskGapWhileAdventureAndRejectedKeepGap() {
        assertTrue(AutoRunner.shouldSkipTaskGap("study"))
        assertTrue(AutoRunner.shouldSkipTaskGap("work"))
        assertFalse(AutoRunner.shouldSkipTaskGap("adventure"))
        assertFalse(AutoRunner.shouldSkipTaskGap("rejected"))
        assertFalse(AutoRunner.shouldSkipTaskGap(""))
    }

    @Test
    fun coinBagWakeAndShortIntervalJitterStayTight() {
        val rng = Random(2026)
        repeat(50) {
            val wake = HumanJitter.forWake("coinbag", 60_000L, rng)
            assertTrue("coinbag wake=$wake", wake in 0L until 1_500L)

            val shortInterval = HumanJitter.forCoinBagInterval(60_000L, rng)
            assertTrue("short coinbag interval=$shortInterval", shortInterval in 500L until 2_500L)

            val longInterval = HumanJitter.forCoinBagInterval(10 * 60_000L, rng)
            assertTrue("long coinbag interval=$longInterval", longInterval in 12_000L until 50_000L)
        }
    }

    @Test
    fun storyBagItemsParsesRealOwnedWorkPropsIncludingYuanQiAmericano() {
        // 构造 0x975f_1 (Lv5/p) 回包：f16 = repeated Lv5/m0 { f2 = repeated Lv5/d }
        val body = pb {
            msg(16) {
                num(1, 1)
                // 波波奶茶：itemId=1，背包持有 0 个（应过滤）
                msg(2) {
                    msg(1) {
                        num(1, 1)
                        str(7, "波波奶茶")
                        msg(8) { msg(2) { num(5, 0) } }
                        str(9, "打工金币+20%")
                    }
                    num(2, 1)
                }
                // 元气美式：itemId=2，背包持有 2 个，usable=true（应命中首位）
                msg(2) {
                    msg(1) {
                        num(1, 2)
                        str(7, "元气美式")
                        msg(8) { msg(2) { num(5, 2) } }
                        str(9, "打工金币+50%")
                    }
                    num(2, 1)
                }
                // 另一不可用道具：itemId=3，背包持有 5 个，usable=false（排在可用后面）
                msg(2) {
                    msg(1) {
                        num(1, 3)
                        str(7, "限定咖啡")
                        msg(8) { msg(2) { num(5, 5) } }
                        str(9, "当前不可用")
                    }
                    num(2, 0)
                }
            }
        }
        val items = Parsers.storyBagItems(body, ItemFamily.WORK)
        assertEquals(2, items.size)
        assertEquals(2L, items[0].itemId)
        assertEquals("元气美式", items[0].name)
        assertEquals(2L, items[0].count)
        assertTrue(items[0].usable)

        val selected = AutoRunner.selectUsableTaskItems(items, emptyList(), ItemFamily.WORK)
        assertEquals(1, selected.size)
        assertEquals(2L, selected[0].itemId)
        assertEquals("元气美式", selected[0].name)
    }

    @Test
    fun mallItemInventoryReadsRealBagCountAndItemIdInsteadOfMisreadingItemIdAsCount() {
        // 构造 0x9bd5_1 (Lo5/v) 真实回包：f1=family, f2=itemId, f3.f2.f5=inBagCount
        val body = pb {
            msg(1) {
                num(1, ItemFamily.WORK)
                num(2, 1) // itemId=1 (波波奶茶)
                msg(3) { msg(2) { num(5, 0) } } // 真实持有 0 个
                str(6, "波波奶茶")
                str(7, "打工加成")
            }
            msg(1) {
                num(1, ItemFamily.WORK)
                num(2, 2) // itemId=2 (元气美式)
                msg(3) { msg(2) { num(5, 2) } } // 真实持有 2 个
                str(6, "元气美式")
                str(7, "活动领取")
            }
        }
        val inv = Parsers.itemInventory(body)
        assertEquals(2, inv.size)
        assertEquals(1L, inv[0].itemId)
        assertEquals(0L, inv[0].count)
        assertEquals(2L, inv[1].itemId)
        assertEquals(2L, inv[1].count)
        assertEquals("元气美式", inv[1].name)

        // 兼容旧简版测试样本（无 f3/f4/f8 元数据时仍按旧口径把 f2 当数量）
        val legacy = Parsers.itemInventory(pb {
            msg(1) { num(1, ItemFamily.STUDY); num(2, 3); str(6, "高钙奶"); str(7, "学习+1") }
        })
        assertEquals(1, legacy.size)
        assertEquals(3L, legacy[0].count)
    }

    @Test
    fun itemUseBodyEncodesRealSkuItemIdInField4SubField2() {
        val raw = ItemApi.useBody(
            petId = "pet_self",
            storyId = "6400_abc",
            family = ItemFamily.WORK,
            itemId = 2L,
            traceId = "1700000000000_123456",
        )
        val root = ProtoBuf.parseMessage(raw)
        assertEquals("pet_self", ProtoBuf.firstString(root, 1))
        assertEquals("6400_abc", ProtoBuf.firstString(root, 2))
        assertEquals(ItemFamily.WORK, ProtoBuf.firstVarint(root, 3))
        val f4 = ProtoBuf.sub(root, 4)
        assertEquals(ItemFamily.WORK, ProtoBuf.firstVarint(f4, 1))
        assertEquals(2L, ProtoBuf.firstVarint(f4, 2)) // 必须是真实 itemId=2，而非场景号 1
        assertEquals(1L, ProtoBuf.firstVarint(f4, 3))
    }

    @Test
    fun ownCoinBagIdsParsesStructuredMsgType14AndFiltersExpiredOrOpened() {
        val body = pb {
            // msgType=14，未拆未过期，且是新前缀（不限于 6100~6900）
            msg(1) {
                num(1, 14)
                bytes(2, pb {
                    str(1, "7000-own-fresh-bag-001")
                    num(5, 1) // 正常未过期
                    num(31, 0) // 未拆
                })
            }
            // msgType=14，已过期（f5=4），应过滤（即使符合 6400- 正则）
            msg(1) {
                num(1, 14)
                bytes(2, pb {
                    str(1, "6400-expired-bag-999")
                    num(5, 4)
                    num(31, 0)
                })
            }
            // msgType=14，已拆开（f31=1），应过滤
            msg(1) {
                num(1, 14)
                bytes(2, pb {
                    str(1, "6400-opened-bag-888")
                    num(5, 1)
                    num(31, 1)
                })
            }
            // msgType=14，标准 6400 前缀未拆自家袋
            msg(1) {
                num(1, 14)
                bytes(2, pb {
                    str(1, "6400-own-fresh-bag-002")
                    num(5, 1)
                    num(31, 0)
                })
            }
        }
        val ids = Parsers.coinBagIds(body)
        assertEquals(listOf("7000-own-fresh-bag-001", "6400-own-fresh-bag-002"), ids)
    }

    @Test
    fun snatchCoinBagResponseReadsDirectGoldAndOwnerListFallback() {
        // 0x9d71_0 (j6/j0): f2.f4 直接带本次拆袋到账金币
        val directBody = pb {
            msg(1) {
                msg(1) { num(14, 3) }
                msg(3) { str(2, "5个福袋共 200 金币，已领1个"); num(4, 1) }
            }
            msg(2) {
                str(2, "self_pet")
                num(4, 48)
                num(5, 1)
            }
        }
        val direct = Parsers.coinBag("6400-bag-a", directBody, selfPetId = "self_pet", isOwn = true)
        assertEquals(48L, direct.snatchedGold)
        assertEquals(3, direct.leftTimes)
        assertEquals("5个福袋共 200 金币，已领1个", direct.summary)

        // 当 f2.f4 缺省时，从 f1.f2 列表中按 selfPetId 汇总
        val listBody = pb {
            msg(1) {
                msg(2) { str(2, "other_pet"); num(4, 30); num(5, 0) }
                msg(2) { str(2, "self_pet"); num(4, 62); num(5, 1) }
            }
        }
        val fromList = Parsers.coinBag("6400-bag-b", listBody, selfPetId = "self_pet", isOwn = true)
        assertEquals(62L, fromList.snatchedGold)
    }

    @Test
    fun coinBagPermanentVsTransientRejectionClassification() {
        assertTrue(FriendManager.isCoinBagPermanentRejection(135092, "福袋已领完"))
        assertTrue(FriendManager.isCoinBagPermanentRejection(135093, "来晚一步，福袋被抢光了"))
        assertTrue(FriendManager.isCoinBagPermanentRejection(135098, "今天开袋次数已达上限"))
        assertTrue(FriendManager.isCoinBagPermanentRejection(999999, "福袋已过期"))
        assertEquals(FriendManager.CoinBagRejectKind.DAILY_CAP, FriendManager.classifyCoinBagRejection(135098, "今天开袋次数已达上限"))
        assertEquals(FriendManager.CoinBagRejectKind.PERMANENT_BAG, FriendManager.classifyCoinBagRejection(135093, "来晚一步"))
        assertEquals(FriendManager.CoinBagRejectKind.RISK_CONTROL, FriendManager.classifyCoinBagRejection(10086, "当前账号存在安全风险，请稍后再试"))
        assertFalse(FriendManager.isCoinBagPermanentRejection(150, "no privilege"))
        assertFalse(FriendManager.isCoinBagPermanentRejection(-1, "network timeout"))
        assertFalse(FriendManager.isCoinBagPermanentRejection(10001, "系统繁忙请稍后重试"))
    }

    @Test
    fun structuredHomeEventsDoNotLeakBagIdsFromNonCoinBagMsgTypes() {
        val body = pb {
            // msgType=8 (非福袋事件) 混入了一条好友的 6400-... 字符串，不应被当成自家福袋
            msg(1) {
                num(1, 8)
                bytes(2, pb { str(1, "6400-friend-noise-123456") })
            }
            // msgType=14 为空/不存在 → 应返回空列表
        }
        assertEquals(emptyList<String>(), Parsers.coinBagIds(body))
    }

    @Test
    fun structuredFriendBarField21AcceptsActivityPrefixBagId() {
        assertEquals("7000-activity-bag-2026", Parsers.bagIdOf(pb { str(1, "7000-activity-bag-2026") }))
        assertEquals("6000-special-bag-abc123", Parsers.bagIdOf(pb { str(1, "6000-special-bag-abc123") }))
        assertEquals("", Parsers.bagIdOf(pb { str(1, "not_a_bag") }))
    }
}

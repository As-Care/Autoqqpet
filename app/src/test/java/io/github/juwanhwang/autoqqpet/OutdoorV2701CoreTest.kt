package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.HourglassPolicy
import io.github.juwanhwang.autoqqpet.optimizer.WorkOfferPolicy
import io.github.juwanhwang.autoqqpet.pet.V2701CostItem
import io.github.juwanhwang.autoqqpet.pet.V2701HourglassStock
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701RewardItem
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer
import io.github.juwanhwang.autoqqpet.pet.parse.OutdoorV2701Parser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * v2701 独立核心模块纯 JVM 单元测试：
 * 1. wire 请求编码（`0x9fc2_0` 免费/用券刷新、`0x9fc1_0`、`0x975e_1`、`0x9760_1`、`0x9d9e_0`）；
 * 2. 回包解析（`repeated f20` 刷新券、`f4`/`f12` 雇佣加成拆解、补码负数消耗、`0x9fc1_0`、`0x975f_1` `f19` & `repeated f16` 动态沙漏）；
 * 3. `WorkOfferPolicy` 选单评分、刷新状态机与全部边界（疲劳禁烧券、心情过滤与兜底、底线/上限/失败回退）；
 * 4. `HourglassPolicy` 批量规划、四策略、尾部防浪费、准入红线、`>=600ms` 节流与 `135105`/`133111` 隔离退避。
 */
class OutdoorV2701CoreTest {

    // =========================================================================
    // 1. Wire 编码测试（核验修正 Bug #1：刷新券编码 f30=1, f31=357, f32=[{1:{1:6},2:1}]）
    // =========================================================================

    @Test
    fun encodesWorkCatalogReadFreeRefreshAndTicketRefresh() {
        // 仅查询：f30=0, f31=0, 无 f32, f100=4
        val readBytes = OutdoorV2701Parser.workCatalogReqBody(
            petId = "pet-self",
            careerType = 6L,
            hiredPetId = "pet-friend",
        )
        val readMsg = ProtoBuf.parseMessage(readBytes)
        assertEquals("pet-self", ProtoBuf.firstString(readMsg, 2))
        assertEquals("pet-friend", ProtoBuf.firstString(readMsg, 3))
        assertEquals(6L, ProtoBuf.firstVarint(readMsg, 10))
        assertEquals(0L, ProtoBuf.firstVarint(readMsg, 30))
        assertEquals(0L, ProtoBuf.firstVarint(readMsg, 31))
        assertTrue(ProtoBuf.repeated(readMsg, 32).isEmpty())
        assertEquals(4L, ProtoBuf.firstVarint(readMsg, 100))

        // 免费刷新：f30=1, f31=0, 无 f32, f100=4
        val freeBytes = OutdoorV2701Parser.workCatalogReqBody(
            petId = "pet-self",
            careerType = 6L,
            refresh = true,
            useTicket = false,
        )
        val freeMsg = ProtoBuf.parseMessage(freeBytes)
        assertEquals(1L, ProtoBuf.firstVarint(freeMsg, 30))
        assertEquals(0L, ProtoBuf.firstVarint(freeMsg, 31))
        assertTrue(ProtoBuf.repeated(freeMsg, 32).isEmpty())
        assertEquals(4L, ProtoBuf.firstVarint(freeMsg, 100))

        // 用券刷新：必须 f30=1, f31=357L, f32=[{1:{1:6L}, 2:1L}], f100=4
        val ticketBytes = OutdoorV2701Parser.workCatalogReqBody(
            petId = "pet-self",
            careerType = 6L,
            refresh = true,
            useTicket = true,
            passThrough = "pt-1",
        )
        val ticketMsg = ProtoBuf.parseMessage(ticketBytes)
        assertEquals(1L, ProtoBuf.firstVarint(ticketMsg, 30))
        assertEquals(357L, ProtoBuf.firstVarint(ticketMsg, 31))
        val f32List = ProtoBuf.repeated(ticketMsg, 32)
        assertEquals(1, f32List.size)
        val usedItem = f32List.single()
        assertEquals(6L, ProtoBuf.firstVarint(ProtoBuf.sub(usedItem, 1), 1))
        assertEquals(1L, ProtoBuf.firstVarint(usedItem, 2))
        assertEquals(4L, ProtoBuf.firstVarint(ticketMsg, 100))
        assertEquals("pt-1", ProtoBuf.firstString(ticketMsg, 101))
    }

    @Test
    fun encodesStudyCatalogStartEventSettleAndHourglassRequests() {
        val studyReq = OutdoorV2701Parser.studyCatalogReqBody(
            petId = "pet-1",
            stage = 4,
            grade = 2,
            forceHighest = true,
            passThrough = "ctx",
        )
        val sm = ProtoBuf.parseMessage(studyReq)
        assertEquals("pet-1", ProtoBuf.firstString(sm, 2))
        assertEquals(4L, ProtoBuf.firstVarint(sm, 11))
        assertEquals(2L, ProtoBuf.firstVarint(sm, 12))
        assertEquals(1L, ProtoBuf.firstVarint(sm, 13))
        assertEquals(4L, ProtoBuf.firstVarint(sm, 100))
        assertEquals("ctx", ProtoBuf.firstString(sm, 101))

        // 开工雇佣参数顺序严格校验：f4.f1 = hiredPetId, f4.f2 = hiredUin, f8 = eventId, f100 = 4
        val startReq = OutdoorV2701Parser.startEventReqBody(
            scene = V2701Proto.SCENE_WORK,
            petId = "pet-self",
            eventId = "dream-2-10",
            name = "占卜失物下落",
            hiredPetId = "pet-friend",
            hiredUin = "10008888",
        )
        val stMsg = ProtoBuf.parseMessage(startReq)
        assertEquals(6400L, ProtoBuf.firstVarint(stMsg, 1))
        assertEquals("pet-self", ProtoBuf.firstString(stMsg, 2))
        assertEquals("", ProtoBuf.firstString(stMsg, 3))
        val f4 = ProtoBuf.sub(stMsg, 4)
        assertEquals("pet-friend", ProtoBuf.firstString(f4, 1))
        assertEquals("10008888", ProtoBuf.firstString(f4, 2))
        assertEquals("占卜失物下落", ProtoBuf.firstString(stMsg, 6))
        assertEquals("dream-2-10", ProtoBuf.firstString(stMsg, 8))
        assertEquals(0L, ProtoBuf.firstVarint(stMsg, 7))
        assertEquals(4L, ProtoBuf.firstVarint(stMsg, 100))

        // v2701 结算/召回：f2=6000, 自然到期 f4=0 / 召回 f4=3, f100=4
        val naturalSettle = ProtoBuf.parseMessage(OutdoorV2701Parser.settleReqBody("6400_10_abc", "pet-self", recall = false))
        assertEquals(6000L, ProtoBuf.firstVarint(naturalSettle, 2))
        assertEquals(0L, ProtoBuf.firstVarint(naturalSettle, 4))
        assertEquals(4L, ProtoBuf.firstVarint(naturalSettle, 100))

        val recallSettle = ProtoBuf.parseMessage(OutdoorV2701Parser.settleReqBody("6400_10_abc", "pet-self", recall = true))
        assertEquals(6000L, ProtoBuf.firstVarint(recallSettle, 2))
        assertEquals(3L, ProtoBuf.firstVarint(recallSettle, 4))
        assertEquals(4L, ProtoBuf.firstVarint(recallSettle, 100))

        // 沙漏批量消耗请求编码
        val hgReq = ProtoBuf.parseMessage(
            OutdoorV2701Parser.useHourglassReqBody("pet-self", "6400_10_abc", 7777L, 8888L, count = 5, traceId = "t-1"),
        )
        assertEquals("pet-self", ProtoBuf.firstString(hgReq, 1))
        assertEquals("6400_10_abc", ProtoBuf.firstString(hgReq, 2))
        assertEquals(7777L, ProtoBuf.firstVarint(hgReq, 3))
        val hgF4 = ProtoBuf.sub(hgReq, 4)
        assertEquals(7777L, ProtoBuf.firstVarint(hgF4, 1))
        assertEquals(8888L, ProtoBuf.firstVarint(hgF4, 2))
        assertEquals(5L, ProtoBuf.firstVarint(hgF4, 3))
        assertEquals("t-1", ProtoBuf.firstString(hgReq, 5))
    }

    // =========================================================================
    // 2. 回包解析测试（核验修正 Bug #2/#3/#4：repeated f20, repeated f16, f19）
    // =========================================================================

    @Test
    fun parsesWorkCatalogRepeatedF20TicketStockAndHireBonusRewards() {
        val body = pb {
            str(1, "云朵梦舍")
            str(2, "4星")
            num(8, 6)
            num(9, 400)
            num(21, 1) // 剩余免费刷新次数
            // 第一个 f20：非刷新券（itemId=2 元气美式），且 f3=3, f8=String（验证不误读 f3 或 f8！）
            msg(20) {
                msg(1) {
                    num(1, 2)
                    msg(8) { msg(2) { num(5, 99) } }
                }
                num(3, 3)
                num(7, 357)
                str(8, "金币+50%")
            }
            // 第二个 f20：真实刷新券（itemId=6），库存位于 f1.f8.f2.f5 = 12
            msg(20) {
                msg(1) {
                    num(1, 6)
                    msg(8) { msg(2) { num(5, 12) } }
                    str(7, "委托刷新券")
                }
                num(3, 3) // UnusableReason，绝不能当券数
                num(7, 357)
                str(8, "刷新委托")
            }
            // 委托 1：金色品质，带雇佣加成 f12（f4=450 已含 f12=150 → baseAmount=300），补码负数消耗
            msg(10) {
                str(1, "造梦师")
                str(3, "dream-4-01")
                num(6, 4) // 金色
                num(7, 7200) // 秒数直给 2 小时
                msg(10) {
                    str(13, "120分钟")
                    msg(11) {
                        msg(2) { str(1, "体力"); num(3, -30L) }
                        msg(2) { str(1, "清洁"); num(3, -12L) }
                    }
                    msg(12) {
                        msg(2) { str(1, "gold"); str(2, "金币"); num(4, 450); num(10, 1); num(12, 150) }
                        msg(2) { str(1, "work_credit"); str(2, "工分"); num(4, 24); num(10, 2) }
                    }
                    num(20, 0)
                    msg(30) {
                        num(22, 1)
                        str(24, "开始打工")
                    }
                }
            }
            // 委托 2：240 分钟耗心情且未给 f7，需按 f10.f13 解析时长，并带疲劳与需照顾标记
            msg(10) {
                str(1, "值守占卜馆")
                str(3, "dream-4-02")
                num(6, 2) // 蓝色
                msg(10) {
                    str(13, "240分钟")
                    msg(11) {
                        msg(2) { str(1, "体力"); num(3, -40L) }
                        msg(2) { str(1, "清洁"); num(3, -16L) }
                        msg(2) { str(1, "心情"); num(3, -10L) }
                    }
                    msg(12) {
                        msg(2) { str(1, "gold"); str(2, "金币"); num(4, 286); num(10, 1); num(12, 400) } // f12>f4 夹紧为 0
                    }
                    num(20, 1)
                    str(22, "今日累计超8小时")
                    msg(30) {
                        num(20, 1)
                        num(22, 0)
                        str(23, "宠物需要照顾")
                        str(24, "去照顾")
                    }
                }
            }
        }

        val cat = OutdoorV2701Parser.workCatalog(body)
        assertEquals("云朵梦舍", cat.careerName)
        assertEquals("4星", cat.starText)
        assertEquals(6L, cat.careerType)
        assertEquals(400, cat.careerLevel)
        assertEquals(1, cat.freeRefreshLeft)
        assertEquals(12L, cat.refreshTicketCount)
        assertEquals(357L, cat.refreshTicketFamily)
        assertEquals(2, cat.offers.size)

        val o1 = cat.offers[0]
        assertEquals("dream-4-01", o1.eventId)
        assertEquals("造梦师", o1.name)
        assertEquals(4, o1.quality)
        assertEquals("金", o1.qualityLabel)
        assertEquals(7200L, o1.durationSec)
        assertEquals(120, o1.durationMin)
        assertEquals(30L, o1.staminaCost)
        assertEquals(12L, o1.cleanCost)
        assertEquals(0L, o1.moodCost)
        assertEquals(450L, o1.goldTotal)
        assertEquals(150L, o1.goldHireBonus)
        assertEquals(300L, o1.goldBase)
        assertEquals(24L, o1.workCredit)
        assertTrue(o1.canDo)
        assertFalse(o1.isFatigue)

        val o2 = cat.offers[1]
        assertEquals(14400L, o2.durationSec)
        assertEquals(240, o2.durationMin)
        assertEquals(10L, o2.moodCost)
        assertEquals(0L, o2.goldBase) // coerceAtLeast(0L) 防负值
        assertTrue(o2.isFatigue)
        assertEquals("今日累计超8小时", o2.fatigueDesc)
        assertTrue(o2.ownerNeedCare)
        assertFalse(o2.canDo)
        assertEquals("宠物需要照顾", o2.toastMsg)
    }

    @Test
    fun workCatalogTicketFallsBackToDirectF2F5WhenF8Missing() {
        val body = pb {
            num(8, 2)
            msg(20) {
                msg(1) {
                    num(1, 6)
                    msg(2) { num(5, 7) } // 兜底路径 f1.f2.f5
                }
                num(7, 357)
            }
        }
        val cat = OutdoorV2701Parser.workCatalog(body)
        assertEquals(7L, cat.refreshTicketCount)
    }

    @Test
    fun parsesStudyCatalogWithGradesPackedTagsPrereqAndCosts() {
        val body = pb {
            msg(1) {
                str(1, "进修学院")
                msg(2) { str(1, "研修生Ⅰ"); num(4, 165); num(5, 1680); num(6, 1) }
                msg(2) { str(1, "研修生Ⅱ"); num(2, 1); num(5, 1920); num(6, 2) }
                msg(3) { str(1, "研修生Ⅰ"); num(4, 165); num(5, 1680); num(6, 1) }
                num(6, 4)
                num(8, 1)
            }
            msg(10) {
                str(1, "现场保护规范")
                str(3, "advanced-g01-02")
                num(4, 1)
                bytes(5, byteArrayOf(1, 2))
                msg(10) {
                    str(13, "45分钟")
                    msg(11) {
                        msg(2) { str(1, "金币"); num(3, -198L) }
                        msg(2) { str(1, "体力"); num(3, -20L) }
                        msg(2) { str(1, "清洁"); num(3, -8L) }
                    }
                    msg(12) {
                        msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 12) }
                    }
                    msg(14) { num(2, 5) }
                    msg(16) {
                        msg(11) { str(1, "high-g5-02"); num(2, 3); num(3, 5); str(4, "室内造景") }
                    }
                    msg(30) { str(23, "对应课程没解锁"); str(24, "未解锁") }
                }
            }
        }
        val cat = OutdoorV2701Parser.studyCatalog(body)
        assertEquals("进修学院", cat.schoolName)
        assertEquals(4, cat.stage)
        assertTrue(cat.forceHighest)
        assertEquals(2, cat.grades.size)
        assertEquals(165L, cat.currentGrade?.currentCredit)
        val ev = cat.offers.single()
        assertEquals("advanced-g01-02", ev.eventId)
        assertTrue(ev.locked)
        assertFalse(ev.canDo)
        assertEquals(listOf(1, 2), ev.attrTagIds)
        assertEquals(2700L, ev.durationSec)
        assertEquals(45, ev.durationMin)
        assertEquals(198L, ev.goldCost)
        assertEquals(20L, ev.staminaCost)
        assertEquals(8L, ev.cleanCost)
        assertEquals(12L, ev.studyCredit)
        assertEquals(5, ev.totalLessons)
        assertEquals("high-g5-02", ev.prereq?.eventId)
        assertEquals("室内造景", ev.prereq?.name)
    }

    @Test
    fun parsesProgressTimingAndEndAtPriority() {
        assertNull(OutdoorV2701Parser.progressTiming(ByteArray(0)))
        assertNull(OutdoorV2701Parser.progressTiming(pb { num(2, 1) }))

        val body = pb {
            msg(19) {
                num(10, 1_798_000_000L) // startedAtSec
                num(11, 1_798_002_700L) // expectedEndAtSec (+45m)
                num(12, 600L)           // deductedSec (-10m)
                num(13, 1_798_002_100L) // realEndAtSec
                num(14, 1_500L)         // remainingSec
            }
        }
        val t = OutdoorV2701Parser.progressTiming(body)
        assertNotNull(t)
        assertEquals(1_798_000_000L, t!!.startedAtSec)
        assertEquals(1_798_002_700L, t.expectedEndAtSec)
        assertEquals(600L, t.deductedSec)
        assertEquals(1_798_002_100L, t.realEndAtSec)
        assertEquals(1_500L, t.remainingSec)
        // 优先 f13 (realEndAtSec)
        assertEquals(1_798_002_100_000L, t.resolveEndAtMs(1_798_000_600_000L))

        // 缺少 f13 时优先 f11 - f12
        val noRealEnd = t.copy(realEndAtSec = 0L)
        assertEquals(1_798_002_100_000L, noRealEnd.resolveEndAtMs(1_798_000_600_000L))

        // 显式 remainingSec == 0 时立即结束
        val finished = OutdoorV2701Parser.progressTiming(pb {
            msg(19) {
                num(10, 1_798_000_000L)
                num(11, 1_798_002_700L)
                num(12, 2_700L)
                num(14, 0L)
            }
        })!!
        assertEquals(1_798_000_999_000L, finished.resolveEndAtMs(1_798_000_999_000L))
        assertEquals(0L, finished.resolveRemainingSec(1_798_000_999_000L))
    }

    @Test
    fun parsesProgressHourglassesAcrossRepeatedF16DynamicallyWithoutHardcodedIds() {
        val body = pb {
            // 第一个 f16 分组：只有普通加成道具（speedupSec = 0，应完全忽略）
            msg(16) {
                msg(2) {
                    msg(1) {
                        num(1, 2)
                        msg(8) { msg(2) { num(5, 5) } }
                        str(7, "元气美式")
                    }
                    num(2, 1)
                    num(7, 357)
                }
            }
            // 第二个 f16 分组：隐藏沙漏(f3=1 过滤)、零库存沙漏(count=0 过滤)、两个不同未知 ID 的真实沙漏 + 一个不可用(f3=3)沙漏
            msg(16) {
                // 隐藏项（unusableReason = 1）：必须过滤
                msg(2) {
                    msg(1) { num(1, 5001); msg(2) { num(5, 9) }; str(7, "隐藏沙漏") }
                    num(3, 1)
                    msg(6) { msg(3) { num(1, 60) } }
                    num(7, 9001)
                }
                // 零库存：必须过滤
                msg(2) {
                    msg(1) { num(1, 5002); msg(2) { num(5, 0) }; str(7, "空沙漏") }
                    num(2, 1)
                    msg(6) { msg(3) { num(1, 60) } }
                    num(7, 9001)
                }
                // 可用小沙漏（任意服务端下发 ID，库存走 f1.f2.f5）
                msg(2) {
                    msg(1) { num(1, 424242L); msg(2) { num(5, 18) }; str(7, "未知1分沙漏"); str(9, "加速1分钟") }
                    num(2, 1)
                    num(4, 15)
                    num(5, 2)
                    msg(6) { num(1, 1); num(2, 0); msg(3) { num(1, 60) } }
                    num(7, 888001L)
                    str(8, "-1分钟")
                }
                // 可用大沙漏（库存走 f1.f8.f2.f5，加速 900 秒）
                msg(2) {
                    msg(1) { num(1, 777777L); msg(8) { msg(2) { num(5, 3) } }; str(7, "大沙漏") }
                    num(2, 1)
                    num(4, 5)
                    num(5, 0)
                    msg(6) { num(1, 0); msg(3) { num(1, 900) } }
                    num(7, 888002L)
                    str(8, "-15分钟")
                }
                // 临时不可用沙漏（unusableReason = 3，未发 f2）：保留供展示，但 usable=false / canUseNow=false
                msg(2) {
                    msg(1) { num(1, 666666L); msg(2) { num(5, 10) }; str(7, "冷却中沙漏") }
                    num(3, 3)
                    num(4, 10)
                    msg(6) { num(1, 1); num(2, 1_798_261_809L); msg(3) { num(1, 120) } }
                    num(7, 888003L)
                }
            }
        }

        val stocks = OutdoorV2701Parser.progressHourglasses(body, family = 357L)
        assertEquals(3, stocks.size)

        // 排序：可用优先，其次 speedupSec 降序
        assertEquals(777777L, stocks[0].itemId)
        assertEquals(888002L, stocks[0].familyId)
        assertEquals(3L, stocks[0].count)
        assertEquals(900, stocks[0].speedupSec)
        assertTrue(stocks[0].canUseNow)

        assertEquals(424242L, stocks[1].itemId)
        assertEquals(888001L, stocks[1].familyId)
        assertEquals(18L, stocks[1].count)
        assertEquals(60, stocks[1].speedupSec)
        assertEquals(13L, stocks[1].remainingUseLimit)
        assertTrue(stocks[1].isRecoverPausedFull)
        assertTrue(stocks[1].canUseNow)

        assertEquals(666666L, stocks[2].itemId)
        assertEquals(888003L, stocks[2].familyId)
        assertFalse(stocks[2].usable)
        assertEquals(3, stocks[2].unusableReason)
        assertFalse(stocks[2].canUseNow)
        assertEquals(1_798_261_809L, stocks[2].recoverEndTsSec)
    }

    // =========================================================================
    // 3. WorkOfferPolicy 选单评分与刷新状态机测试
    // =========================================================================

    private fun workOffer(
        id: String,
        quality: Int = V2701Proto.QUALITY_BLUE,
        durMin: Int = 45,
        goldTotal: Long = 100,
        hireBonus: Long = 0,
        credit: Long = 10,
        stamina: Long = 20,
        clean: Long = 10,
        mood: Long = 0,
        canDo: Boolean = true,
        isFatigue: Boolean = false,
        isSick: Boolean = false,
        ownerNeedCare: Boolean = false,
    ): V2701WorkOffer = V2701WorkOffer(
        eventId = id,
        name = "委托-$id",
        quality = quality,
        durationText = "${durMin}分钟",
        durationSec = durMin * 60L,
        costs = listOfNotNull(
            if (stamina > 0) V2701CostItem("体力", stamina) else null,
            if (clean > 0) V2701CostItem("清洁", clean) else null,
            if (mood > 0) V2701CostItem("心情", mood) else null,
        ),
        rewards = listOf(
            V2701RewardItem("gold", "金币", totalAmount = goldTotal, hireBonusAmount = hireBonus, rewardType = 1),
            V2701RewardItem("work_credit", "工分", totalAmount = credit, rewardType = 2),
        ),
        isFatigue = isFatigue,
        isSick = isSick,
        canDo = canDo,
        ownerNeedCare = ownerNeedCare,
    )

    @Test
    fun workOfferPolicyEvaluatesAllFourStrategiesAndHireBonus() {
        val shortHighRate = workOffer("short", quality = 3, durMin = 45, goldTotal = 180, hireBonus = 60, credit = 20, stamina = 20, clean = 10)
        val longBigGold = workOffer("long", quality = 4, durMin = 120, goldTotal = 360, hireBonus = 120, credit = 30, stamina = 40, clean = 20)
        val cfg = WorkOfferPolicy.Config(biscuitPrice = 5, soapPrice = 2)

        // net_gold_hr（不雇佣，使用 goldBase）：short=(120-6)*60/45=152/hr > long=(240-12)*60/120=114/hr
        val pickNetNoHire = WorkOfferPolicy.selectBest(listOf(shortHighRate, longBigGold), cfg.copy(strategy = WorkOfferPolicy.Strategy.NET_GOLD_HR), WorkOfferPolicy.Context(withHire = false))
        assertEquals("short", pickNetNoHire.best?.eventId)

        // 雇佣时按 goldTotal 算分
        val scoreNoHire = WorkOfferPolicy.score(shortHighRate, WorkOfferPolicy.Strategy.MAX_GOLD, cfg, withHire = false)
        val scoreWithHire = WorkOfferPolicy.score(shortHighRate, WorkOfferPolicy.Strategy.MAX_GOLD, cfg, withHire = true)
        assertEquals(120.0, scoreNoHire, 1e-6)
        assertEquals(180.0, scoreWithHire, 1e-6)

        // max_gold：long(360) > short(180)
        val pickMaxGold = WorkOfferPolicy.selectBest(listOf(shortHighRate, longBigGold), cfg.copy(strategy = WorkOfferPolicy.Strategy.MAX_GOLD), WorkOfferPolicy.Context(withHire = true))
        assertEquals("long", pickMaxGold.best?.eventId)

        // points_hr：short(20*60/45=26.67) > long(30*60/120=15)
        val pickPts = WorkOfferPolicy.selectBest(listOf(shortHighRate, longBigGold), cfg.copy(strategy = WorkOfferPolicy.Strategy.POINTS_HR))
        assertEquals("short", pickPts.best?.eventId)

        // balanced：quality*1000 + netGoldHr → 金色 long(4000+...) > 紫色 short(3000+...)
        val pickBalanced = WorkOfferPolicy.selectBest(listOf(shortHighRate, longBigGold), cfg.copy(strategy = WorkOfferPolicy.Strategy.BALANCED))
        assertEquals("long", pickBalanced.best?.eventId)
    }

    @Test
    fun workOfferPolicyRefreshesFreeFirstThenTicketsUntilQualityReserveOrCap() {
        val cfg = WorkOfferPolicy.Config(
            refreshEnabled = true,
            freeRefreshEnabled = true,
            ticketRefreshEnabled = true,
            minQuality = WorkOfferPolicy.MinQuality.GOLD,
            maxTicketsPerRound = 2,
            ticketReserve = 5,
        )

        val initial = V2701WorkCatalog(
            freeRefreshLeft = 1,
            refreshTicketCount = 7,
            offers = listOf(workOffer("b1", quality = V2701Proto.QUALITY_BLUE, goldTotal = 100)),
        )
        val afterFree = V2701WorkCatalog(
            freeRefreshLeft = 0,
            refreshTicketCount = 7,
            offers = listOf(workOffer("p1", quality = V2701Proto.QUALITY_PURPLE, goldTotal = 160)),
        )
        val afterTicket1 = V2701WorkCatalog(
            freeRefreshLeft = 0,
            refreshTicketCount = 6,
            offers = listOf(workOffer("g1", quality = V2701Proto.QUALITY_GOLD, goldTotal = 300)),
        )

        val calls = mutableListOf<Boolean>()
        val res = WorkOfferPolicy.runSession(
            initial = initial,
            cfg = cfg,
            refresh = { useTicket ->
                calls.add(useTicket)
                if (!useTicket) WorkOfferPolicy.RefreshOutcome.Ok(afterFree)
                else WorkOfferPolicy.RefreshOutcome.Ok(afterTicket1)
            },
        )
        assertEquals(listOf(false, true), calls) // 免费优先 → 再用券
        assertEquals("g1", res.chosen?.eventId)
        assertEquals(1, res.freeRefreshUsed)
        assertEquals(1, res.ticketRefreshUsed)
        assertFalse(res.refreshFailed)

        // 触及保留底线（ticketCount == ticketReserve = 5）时停止用券
        val atReserve = V2701WorkCatalog(
            freeRefreshLeft = 0,
            refreshTicketCount = 5,
            offers = listOf(workOffer("p2", quality = V2701Proto.QUALITY_PURPLE)),
        )
        val actionAtReserve = WorkOfferPolicy.decideNext(atReserve, cfg, stepsDone = 1, ticketsUsed = 0)
        assertTrue(actionAtReserve is WorkOfferPolicy.StepAction.Pick)
        assertEquals("p2", (actionAtReserve as WorkOfferPolicy.StepAction.Pick).offer.eventId)

        // 达单轮用券上限（ticketsUsed == maxTicketsPerRound = 2）时停止用券
        val plentyTickets = atReserve.copy(refreshTicketCount = 20)
        val actionAtMax = WorkOfferPolicy.decideNext(plentyTickets, cfg, stepsDone = 2, ticketsUsed = 2)
        assertTrue(actionAtMax is WorkOfferPolicy.StepAction.Pick)
    }

    @Test
    fun workOfferPolicyBlocksTicketsInFatigueUnlessPointsHrAndHandlesMoodCostFallback() {
        val cfg = WorkOfferPolicy.Config(
            refreshEnabled = true,
            freeRefreshEnabled = true,
            ticketRefreshEnabled = true,
            strategy = WorkOfferPolicy.Strategy.NET_GOLD_HR,
            minQuality = WorkOfferPolicy.MinQuality.GOLD,
            ticketReserve = 0,
            allowMoodCost = false,
        )

        // 疲劳期：有免费次数时仍允许免费刷新
        val fatigueWithFree = V2701WorkCatalog(
            freeRefreshLeft = 1,
            refreshTicketCount = 10,
            offers = listOf(workOffer("b1", quality = 2, isFatigue = true)),
        )
        assertTrue(WorkOfferPolicy.decideNext(fatigueWithFree, cfg) is WorkOfferPolicy.StepAction.RefreshFree)

        // 疲劳期：免费用尽后禁止烧刷新券（无论是 offer.isFatigue 还是 fatigueMinutesToday >= 480）
        val fatigueNoFree = fatigueWithFree.copy(freeRefreshLeft = 0)
        assertTrue(WorkOfferPolicy.decideNext(fatigueNoFree, cfg) is WorkOfferPolicy.StepAction.Pick)

        val fatigueByMinutes = V2701WorkCatalog(
            freeRefreshLeft = 0,
            refreshTicketCount = 10,
            offers = listOf(workOffer("b2", quality = 2, isFatigue = false)),
        )
        assertTrue(
            WorkOfferPolicy.decideNext(fatigueByMinutes, cfg, WorkOfferPolicy.Context(fatigueMinutesToday = 480))
                is WorkOfferPolicy.StepAction.Pick,
        )
        // 例外：points_hr / 冲榜模式下允许继续用券
        assertTrue(
            WorkOfferPolicy.decideNext(fatigueByMinutes, cfg.copy(strategy = WorkOfferPolicy.Strategy.POINTS_HR), WorkOfferPolicy.Context(fatigueMinutesToday = 480))
                is WorkOfferPolicy.StepAction.RefreshTicket,
        )

        // moodCost > 0 默认过滤：有不耗心情的蓝色单和耗心情的红色单 → 选不耗心情的
        val mixedMood = listOf(
            workOffer("red-mood", quality = 5, durMin = 240, goldTotal = 600, mood = 10),
            workOffer("blue-safe", quality = 2, durMin = 45, goldTotal = 120, mood = 0),
        )
        val pickSafe = WorkOfferPolicy.selectBest(mixedMood, cfg)
        assertEquals("blue-safe", pickSafe.best?.eventId)
        assertFalse(pickSafe.usedMoodFallback)

        // 全部耗心情时：能刷新则先刷新，不能刷新则兜底选中不阻塞开工
        val allMoodCatalog = V2701WorkCatalog(
            freeRefreshLeft = 1,
            refreshTicketCount = 0,
            offers = listOf(workOffer("gold-mood", quality = 4, durMin = 240, goldTotal = 500, mood = 10)),
        )
        assertTrue(WorkOfferPolicy.decideNext(allMoodCatalog, cfg) is WorkOfferPolicy.StepAction.RefreshFree)
        val noRefreshMood = allMoodCatalog.copy(freeRefreshLeft = 0)
        val fallbackPick = WorkOfferPolicy.decideNext(noRefreshMood, cfg)
        assertTrue(fallbackPick is WorkOfferPolicy.StepAction.Pick)
        assertEquals("gold-mood", (fallbackPick as WorkOfferPolicy.StepAction.Pick).offer.eventId)
    }

    @Test
    fun workOfferPolicyFallsBackOnRefreshFailureRespectsHardStepCapAndLockout() {
        val cfg = WorkOfferPolicy.Config(
            refreshEnabled = true,
            freeRefreshEnabled = true,
            ticketRefreshEnabled = true,
            minQuality = WorkOfferPolicy.MinQuality.RED,
            maxTicketsPerRound = 20,
            ticketReserve = 0,
            maxStepsPerRound = 99, // 即使配置超大，仍受 HARD_MAX_STEPS=10 硬限
        )
        val baseCatalog = V2701WorkCatalog(
            freeRefreshLeft = 0,
            refreshTicketCount = 50,
            offers = listOf(workOffer("p1", quality = 3, goldTotal = 200)),
        )

        // 刷新失败立刻停刷并回退采用当前在线目录最优
        val failedSession = WorkOfferPolicy.runSession(
            initial = baseCatalog,
            cfg = cfg,
            refresh = { WorkOfferPolicy.RefreshOutcome.Rejected(135100, "刷新受限") },
        )
        assertTrue(failedSession.refreshFailed)
        assertEquals("p1", failedSession.chosen?.eventId)
        assertEquals(0, failedSession.stepsDone)

        // 硬上限 10 步截断
        var stepCounter = 0
        val cappedSession = WorkOfferPolicy.runSession(
            initial = baseCatalog,
            cfg = cfg,
            refresh = {
                stepCounter++
                WorkOfferPolicy.RefreshOutcome.Ok(
                    baseCatalog.copy(offers = listOf(workOffer("p-step-$stepCounter", quality = 3, goldTotal = 200L + stepCounter))),
                )
            },
        )
        assertEquals(WorkOfferPolicy.HARD_MAX_STEPS, cappedSession.stepsDone)
        assertEquals("p-step-10", cappedSession.chosen?.eventId)

        // 冲榜尾盘禁刷
        val lockoutAction = WorkOfferPolicy.decideNext(
            baseCatalog.copy(freeRefreshLeft = 1),
            cfg,
            WorkOfferPolicy.Context(inRankMode = true, rankFinaleLockout = true),
        )
        assertTrue(lockoutAction is WorkOfferPolicy.StepAction.Pick)

        // 全部需照顾时返回 NeedCare
        val careCatalog = V2701WorkCatalog(
            freeRefreshLeft = 1,
            offers = listOf(workOffer("care1", canDo = false, ownerNeedCare = true)),
        )
        assertTrue(WorkOfferPolicy.decideNext(careCatalog, cfg) is WorkOfferPolicy.StepAction.NeedCare)
    }

    @Test
    fun workOfferPolicyPrefersTargetQualityOverHigherHourlyLowerQualityWhenRefreshEnabled() {
        // 复现真机截图场景：开启委托刷新 + 选单策略=净时薪金币 + 达标停刷=仅红色 + 允许耗心情长单=开
        // 同板面出现 10 分钟紫单（50金 → 300金/时）与 240 分钟红单（328金 → 82金/时）时：
        // 必须优先命中红单直接停刷开工，绝不能因紫单净时薪更高而把红单误刷飞或在疲劳兜底时跳过红单！
        val cfg = WorkOfferPolicy.Config(
            refreshEnabled = true,
            freeRefreshEnabled = true,
            ticketRefreshEnabled = true,
            strategy = WorkOfferPolicy.Strategy.NET_GOLD_HR,
            minQuality = WorkOfferPolicy.MinQuality.RED,
            maxTicketsPerRound = 3,
            ticketReserve = 5,
            allowMoodCost = true,
        )
        val shortPurple = workOffer("purple-10m", quality = V2701Proto.QUALITY_PURPLE, durMin = 10, goldTotal = 50, hireBonus = 0, stamina = 5, clean = 5)
        val longRed = workOffer("red-240m", quality = V2701Proto.QUALITY_RED, durMin = 240, goldTotal = 328, hireBonus = 0, stamina = 40, clean = 20, mood = 10)
        val midRed = workOffer("red-45m", quality = V2701Proto.QUALITY_RED, durMin = 45, goldTotal = 200, hireBonus = 0, stamina = 15, clean = 10)

        val catalogWithOneRed = V2701WorkCatalog(
            freeRefreshLeft = 2,
            refreshTicketCount = 10,
            offers = listOf(shortPurple, longRed),
        )
        val act1 = WorkOfferPolicy.decideNext(catalogWithOneRed, cfg)
        assertTrue("同板面已有红单时应直接停刷选中红单，不得继续刷掉红单", act1 is WorkOfferPolicy.StepAction.Pick)
        assertEquals("red-240m", (act1 as WorkOfferPolicy.StepAction.Pick).offer.eventId)

        // 疲劳期无免费次数且禁用刷新券时，板面有红单同样必须选红单而非紫短单
        val fatiguedWithRed = catalogWithOneRed.copy(
            freeRefreshLeft = 0,
            offers = listOf(shortPurple.copy(isFatigue = true), longRed.copy(isFatigue = true)),
        )
        val actFatigue = WorkOfferPolicy.decideNext(fatiguedWithRed, cfg, WorkOfferPolicy.Context(fatigueMinutesToday = 520))
        assertTrue(actFatigue is WorkOfferPolicy.StepAction.Pick)
        assertEquals("red-240m", (actFatigue as WorkOfferPolicy.StepAction.Pick).offer.eventId)

        // 同板面有多张红单时，仍在红单之间按净时薪金币择优（red-45m > red-240m）
        val catalogWithTwoReds = catalogWithOneRed.copy(offers = listOf(shortPurple, longRed, midRed))
        val act2 = WorkOfferPolicy.decideNext(catalogWithTwoReds, cfg)
        assertTrue(act2 is WorkOfferPolicy.StepAction.Pick)
        assertEquals("red-45m", (act2 as WorkOfferPolicy.StepAction.Pick).offer.eventId)

        // 未开启自动刷新时保持纯策略评分（短紫单净时薪仍高于长红单）
        val pickNoRefresh = WorkOfferPolicy.selectBest(listOf(shortPurple, longRed), cfg.copy(refreshEnabled = false))
        assertEquals("purple-10m", pickNoRefresh.best?.eventId)
    }

    @Test
    fun workOfferPolicyNeverBurnsRefreshesOnUnplayableBoardAndDistinguishesPartialFatigue() {
        val cfg = WorkOfferPolicy.Config(
            refreshEnabled = true,
            freeRefreshEnabled = true,
            ticketRefreshEnabled = true,
            strategy = WorkOfferPolicy.Strategy.NET_GOLD_HR,
            minQuality = WorkOfferPolicy.MinQuality.GOLD,
            maxTicketsPerRound = 3,
            ticketReserve = 0,
        )

        // 1) 整板因被雇好友宠物需照顾（hireeNeedCare=true, canDo=false）不可执行时：
        // 绝不消耗任何免费刷新或刷新券，直接返回 unplayableBoard=true 且带清晰原因
        var refreshCalls = 0
        val hireeCareCat = V2701WorkCatalog(
            freeRefreshLeft = 2,
            refreshTicketCount = 24,
            offers = listOf(
                workOffer("w10", quality = 2, durMin = 10, canDo = false).copy(hireeNeedCare = true),
                workOffer("w45", quality = 4, durMin = 45, canDo = false).copy(hireeNeedCare = true),
                workOffer("w240", quality = 2, durMin = 240, canDo = false, isFatigue = true).copy(hireeNeedCare = true),
            ),
        )
        val hireeSession = WorkOfferPolicy.runSession(
            initial = hireeCareCat,
            cfg = cfg,
            ctx = WorkOfferPolicy.Context(withHire = true, fatigueMinutesToday = 380),
            refresh = { refreshCalls++; WorkOfferPolicy.RefreshOutcome.Ok(hireeCareCat) },
        )
        assertEquals("整板不可执行时绝不烧免费次数或刷新券", 0, refreshCalls)
        assertNull(hireeSession.chosen)
        assertTrue(hireeSession.action is WorkOfferPolicy.StepAction.NoneAvailable)
        val na = hireeSession.action as WorkOfferPolicy.StepAction.NoneAvailable
        assertTrue(na.unplayableBoard)
        assertTrue("原因应指明好友宠物需照顾: ${na.reason}", na.reason.contains("雇佣好友宠物需先照顾"))

        // 2) 服务端给 toastMsg（如对方出行中/体力不足）且全 canDo=false：同样 0 刷新且透出 toastMsg
        val toastCat = V2701WorkCatalog(
            freeRefreshLeft = 1,
            refreshTicketCount = 20,
            offers = listOf(
                workOffer("t1", quality = 3, durMin = 10, canDo = false).copy(toastMsg = "好友宠物状态异常"),
            ),
        )
        val toastAct = WorkOfferPolicy.decideNext(toastCat, cfg, WorkOfferPolicy.Context(withHire = true))
        assertTrue(toastAct is WorkOfferPolicy.StepAction.NoneAvailable)
        assertTrue((toastAct as WorkOfferPolicy.StepAction.NoneAvailable).unplayableBoard)
        assertTrue(toastAct.reason.contains("好友宠物状态异常"))

        // 3) 仅单张 240m 长单因跨 8 小时线标 isFatigue=true，而 10m/45m 未疲劳且当日仅 380m < 480m：
        // 不算全员疲劳，仍允许消耗刷新券把蓝/紫短单刷出金单
        val partialFatigueCat = V2701WorkCatalog(
            freeRefreshLeft = 0,
            refreshTicketCount = 24,
            offers = listOf(
                workOffer("s10", quality = 2, durMin = 10, canDo = true, isFatigue = false),
                workOffer("s45", quality = 3, durMin = 45, canDo = true, isFatigue = false),
                workOffer("l240", quality = 2, durMin = 240, canDo = true, isFatigue = true),
            ),
        )
        assertFalse(WorkOfferPolicy.isInFatigue(partialFatigueCat, WorkOfferPolicy.Context(fatigueMinutesToday = 380)))
        assertTrue(
            "未满 8h 且存在未疲劳短单时应允许用券刷新",
            WorkOfferPolicy.decideNext(partialFatigueCat, cfg, WorkOfferPolicy.Context(fatigueMinutesToday = 380))
                is WorkOfferPolicy.StepAction.RefreshTicket,
        )

        // 全员均标 isFatigue=true 时仍严格禁烧刷新券
        val allFatiguedCat = partialFatigueCat.copy(offers = partialFatigueCat.offers.map { it.copy(isFatigue = true) })
        assertTrue(WorkOfferPolicy.isInFatigue(allFatiguedCat, WorkOfferPolicy.Context(fatigueMinutesToday = 380)))
        assertTrue(
            WorkOfferPolicy.decideNext(allFatiguedCat, cfg, WorkOfferPolicy.Context(fatigueMinutesToday = 380))
                is WorkOfferPolicy.StepAction.Pick,
        )
    }

    // =========================================================================
    // 4. HourglassPolicy 批量规划、安全闸门、节流与隔离退避测试
    // =========================================================================

    private fun hourglass(
        itemId: Long = 1001L,
        familyId: Long = 9001L,
        count: Long = 20L,
        speedupSec: Int = 60,
        usable: Boolean = true,
        unusableReason: Int = 0,
        useLimit: Long = 0L,
        usedCount: Long = 0L,
        hasRecover: Boolean = false,
        recoverEndTsSec: Long = 0L,
    ): V2701HourglassStock = V2701HourglassStock(
        familyId = familyId,
        itemId = itemId,
        name = "沙漏-${speedupSec}s",
        count = count,
        usable = usable,
        unusableReason = unusableReason,
        useLimit = useLimit,
        usedCount = usedCount,
        speedupSec = speedupSec,
        hasRecover = hasRecover,
        recoverEndTsSec = recoverEndTsSec,
    )

    @Test
    fun hourglassPolicyEnforcesAdmissionGatesOnlyOwnNonHiredWorkOrStudy() {
        val cfg = HourglassPolicy.Config(enabled = true, scope = HourglassPolicy.Scope.BOTH, strategy = HourglassPolicy.Strategy.BURN_ALL)
        val stock = listOf(hourglass(count = 10, speedupSec = 60))

        // 非本模块开启的任务（外部/手动）：硬拒
        assertTrue(
            HourglassPolicy.plan(stock, cfg, HourglassPolicy.TaskContext("work", isMine = false, hiredNow = false, remainingSec = 1800)).isEmpty,
        )
        // 被好友雇佣打工：硬拒（保护 71% 分成）
        assertTrue(
            HourglassPolicy.plan(stock, cfg, HourglassPolicy.TaskContext("work", isMine = true, hiredNow = true, remainingSec = 1800)).isEmpty,
        )
        // 冒险/PK：协议无加速入口，一律硬拒
        assertTrue(
            HourglassPolicy.plan(stock, cfg, HourglassPolicy.TaskContext("adventure", isMine = true, hiredNow = false, remainingSec = 1800)).isEmpty,
        )
        assertTrue(
            HourglassPolicy.plan(stock, cfg, HourglassPolicy.TaskContext("pk", isMine = true, hiredNow = false, remainingSec = 1800)).isEmpty,
        )
        // 范围不匹配（scope=WORK 但任务是 study）：硬拒
        assertTrue(
            HourglassPolicy.plan(stock, cfg.copy(scope = HourglassPolicy.Scope.WORK), HourglassPolicy.TaskContext("study", isMine = true, hiredNow = false, remainingSec = 1800)).isEmpty,
        )
        // 不可用项（unusableReason=3）不规划
        assertTrue(
            HourglassPolicy.plan(listOf(hourglass(usable = false, unusableReason = 3)), cfg, HourglassPolicy.TaskContext("work", isMine = true, hiredNow = false, remainingSec = 1800)).isEmpty,
        )
    }

    @Test
    fun hourglassPolicyPlansAllFourStrategiesWithReserveLimitsAndAntiTailWaste() {
        // 1) anti_overflow：仅当 hasRecover=true 且 recoverEndTsSec<=0（满仓停恢复）时消耗 1 颗
        val antiCfg = HourglassPolicy.Config(enabled = true, scope = HourglassPolicy.Scope.WORK, strategy = HourglassPolicy.Strategy.ANTI_OVERFLOW)
        val recovering = hourglass(count = 10, speedupSec = 60, hasRecover = true, recoverEndTsSec = 1_800_000_000L)
        val fullPaused = hourglass(count = 10, speedupSec = 60, hasRecover = true, recoverEndTsSec = 0L)
        assertEquals(0, HourglassPolicy.planBatch(recovering, remainingSec = 1800, usedInTask = 0, cfg = antiCfg, inRankMode = false))
        assertEquals(1, HourglassPolicy.planBatch(fullPaused, remainingSec = 1800, usedInTask = 0, cfg = antiCfg, inRankMode = false))
        // 防尾部浪费：仅剩 10s 时不浪费 60s 沙漏
        assertEquals(0, HourglassPolicy.planBatch(fullPaused, remainingSec = 10, usedInTask = 0, cfg = antiCfg, inRankMode = false))

        // 2) min_remain：未达 30 分钟不触发；达到后按 floor 消耗（防尾部浪费），冲榜余数 >= speedup/2 可 +1
        val minCfg = HourglassPolicy.Config(enabled = true, scope = HourglassPolicy.Scope.WORK, strategy = HourglassPolicy.Strategy.MIN_REMAIN, minRemainMin = 30, reserve = 5, maxPerTask = 0)
        val s60 = hourglass(count = 50, speedupSec = 60)
        assertEquals(0, HourglassPolicy.planBatch(s60, remainingSec = 29 * 60L, usedInTask = 0, cfg = minCfg, inRankMode = false))
        assertEquals(30, HourglassPolicy.planBatch(s60, remainingSec = 30 * 60L + 40L, usedInTask = 0, cfg = minCfg, inRankMode = false))
        assertEquals(31, HourglassPolicy.planBatch(s60, remainingSec = 30 * 60L + 40L, usedInTask = 0, cfg = minCfg, inRankMode = true))

        // 3) rank_only：仅冲榜模式生效，向上取整清完剩余时间
        val rankCfg = HourglassPolicy.Config(enabled = true, scope = HourglassPolicy.Scope.WORK, strategy = HourglassPolicy.Strategy.RANK_ONLY, reserve = 0, maxPerTask = 0)
        assertEquals(0, HourglassPolicy.planBatch(s60, remainingSec = 125, usedInTask = 0, cfg = rankCfg, inRankMode = false))
        assertEquals(3, HourglassPolicy.planBatch(s60, remainingSec = 125, usedInTask = 0, cfg = rankCfg, inRankMode = true))

        // 4) burn_all：防尾部浪费（60s 沙漏剩 45s 不用；900s 沙漏剩 200s 不用，剩 400s 用 1 颗）
        val burnCfg = HourglassPolicy.Config(enabled = true, scope = HourglassPolicy.Scope.WORK, strategy = HourglassPolicy.Strategy.BURN_ALL, reserve = 0, maxPerTask = 0)
        assertEquals(0, HourglassPolicy.planBatch(s60, remainingSec = 45, usedInTask = 0, cfg = burnCfg, inRankMode = false))
        assertEquals(2, HourglassPolicy.planBatch(s60, remainingSec = 130, usedInTask = 0, cfg = burnCfg, inRankMode = false))
        val s900 = hourglass(itemId = 2002L, count = 5, speedupSec = 900)
        assertEquals(0, HourglassPolicy.planBatch(s900, remainingSec = 200, usedInTask = 0, cfg = burnCfg, inRankMode = false))
        assertEquals(1, HourglassPolicy.planBatch(s900, remainingSec = 400, usedInTask = 0, cfg = burnCfg, inRankMode = false))

        // 约束联合校验：reserve / maxPerTask / useLimit-usedCount 取最小
        val constrainedStock = hourglass(count = 10, speedupSec = 60, useLimit = 8, usedCount = 5) // limitLeft=3
        val constrainedCfg = HourglassPolicy.Config(enabled = true, strategy = HourglassPolicy.Strategy.BURN_ALL, reserve = 6, maxPerTask = 5) // avail=4, taskBudget=5-3=2
        assertEquals(2, HourglassPolicy.planBatch(constrainedStock, remainingSec = 600, usedInTask = 3, cfg = constrainedCfg, inRankMode = false))
        assertEquals(3, HourglassPolicy.planBatch(constrainedStock, remainingSec = 600, usedInTask = 0, cfg = constrainedCfg.copy(reserve = 0), inRankMode = false))

        // 多档位联合规划（900s + 60s，剩余 2000s，min_remain=30m）：1 颗 900s + 18 颗 60s = 省 1980s（留 20s 不浪费）
        val multiPlan = HourglassPolicy.plan(
            stocks = listOf(s60, s900.copy(count = 1)),
            cfg = HourglassPolicy.Config(enabled = true, scope = HourglassPolicy.Scope.WORK, strategy = HourglassPolicy.Strategy.MIN_REMAIN, minRemainMin = 30, reserve = 0, maxPerTask = 0),
            ctx = HourglassPolicy.TaskContext("work", isMine = true, hiredNow = false, remainingSec = 2000),
        )
        assertEquals(2, multiPlan.steps.size)
        assertEquals(2002L, multiPlan.steps[0].stock.itemId)
        assertEquals(1, multiPlan.steps[0].count)
        assertEquals(1001L, multiPlan.steps[1].stock.itemId)
        assertEquals(18, multiPlan.steps[1].count)
        assertEquals(1980L, multiPlan.totalSavedSec)
    }

    @Test
    fun hourglassExecutionEnforcesThrottleBackoffSplitAndBoostBucketIsolation() {
        val stock = hourglass(itemId = 3003L, familyId = 9009L, count = 10, speedupSec = 60)

        // 1) 135105 / 133111 指数退避 1500ms -> 3000ms，第三次成功，且不污染普通加成道具桶
        var clock = 10_000L
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        val retryRes = HourglassPolicy.executeBatch(
            stock = stock,
            count = 3,
            send = { fam, id, cnt ->
                assertEquals(9009L, fam)
                assertEquals(3003L, id)
                assertEquals(3, cnt)
                attempts++
                when (attempts) {
                    1 -> HourglassPolicy.UseOutcome.Rejected(V2701Proto.CODE_ITEM_BUSY, "操作太频繁")
                    2 -> HourglassPolicy.UseOutcome.Rejected(V2701Proto.CODE_ITEM_CONFLICT, "状态冲突")
                    else -> HourglassPolicy.UseOutcome.Ok
                }
            },
            sleepMs = { ms -> sleeps.add(ms); clock += ms },
            nowMs = { clock },
            lastSendAtMs = 9_800L, // 仅隔 200ms，必须补齐节流到 >= 600ms
            throttleMs = { 750L },
        )
        assertEquals(3, retryRes.usedCount)
        assertEquals(180L, retryRes.expectedSavedSec)
        assertEquals(2, retryRes.retryCount)
        assertFalse(retryRes.pollutesBoostBucket)
        // 首包补齐 550ms，退避 1500ms，退避 3000ms
        assertEquals(listOf(550L, 1_500L, 3_000L), sleeps)

        // 2) 重试耗尽仍失败：不死循环，且 pollutesBoostBucket 保持 false
        val exhaustedSleeps = mutableListOf<Long>()
        var exhaustedClock = 50_000L
        val exhausted = HourglassPolicy.executeBatch(
            stock = stock,
            count = 2,
            send = { _, _, _ -> HourglassPolicy.UseOutcome.Rejected(V2701Proto.CODE_ITEM_BUSY, "繁忙") },
            sleepMs = { ms -> exhaustedSleeps.add(ms); exhaustedClock += ms },
            nowMs = { exhaustedClock },
            throttleMs = { 600L },
        )
        assertEquals(0, exhausted.usedCount)
        assertEquals(2, exhausted.retryCount)
        assertEquals(V2701Proto.CODE_ITEM_BUSY, exhausted.lastRejectedCode)
        assertFalse(exhausted.pollutesBoostBucket)
        assertEquals(listOf(1_500L, 3_000L), exhaustedSleeps)

        // 3) 单包超上限自动降级逐颗发送，且每颗严格间隔 >= 600ms
        var splitClock = 100_000L
        val sendTimes = mutableListOf<Long>()
        val sentCounts = mutableListOf<Int>()
        val splitRes = HourglassPolicy.executeBatch(
            stock = stock,
            count = 3,
            send = { _, _, cnt ->
                sendTimes.add(splitClock)
                sentCounts.add(cnt)
                if (cnt > 1) HourglassPolicy.UseOutcome.Rejected(135199, "超过单次使用上限")
                else HourglassPolicy.UseOutcome.Ok
            },
            sleepMs = { ms -> splitClock += ms },
            nowMs = { splitClock },
            throttleMs = { 500L }, // 即使外部给 500ms，内部强制钳位到 MIN_THROTTLE_MS = 600ms
        )
        assertEquals(3, splitRes.usedCount)
        assertEquals(listOf(3, 1, 1, 1), sentCounts)
        for (i in 1 until sendTimes.size) {
            assertTrue("gap=${sendTimes[i] - sendTimes[i - 1]}", sendTimes[i] - sendTimes[i - 1] >= HourglassPolicy.MIN_THROTTLE_MS)
        }

        // 随机节流值域校验
        val rng = Random(2701)
        repeat(50) {
            val d = HourglassPolicy.throttleDelayMs(rng)
            assertTrue("throttle=$d", d in HourglassPolicy.DEFAULT_THROTTLE_MIN_MS..HourglassPolicy.DEFAULT_THROTTLE_MAX_MS)
            assertTrue(d >= HourglassPolicy.MIN_THROTTLE_MS)
            val rd = WorkOfferPolicy.refreshDelayMs(rng)
            assertTrue("refreshDelay=$rd", rd in WorkOfferPolicy.REFRESH_DELAY_MIN_MS..WorkOfferPolicy.REFRESH_DELAY_MAX_MS)
        }
    }

    @Test
    fun hourglassPolicyProtectsFatigueWindowWithAntiOverflowDowngradePauseAndRankExemption() {
        val fullRecoverStock = hourglass(
            itemId = 1001L, count = 100, speedupSec = 60,
            hasRecover = true, recoverEndTsSec = 0L, // 满仓暂停恢复
        )
        val recoveringStock = fullRecoverStock.copy(count = 95, recoverEndTsSec = 1_800_000_000L)
        val nonRecoverStock = hourglass(
            itemId = 2002L, count = 20, speedupSec = 900,
            hasRecover = false, recoverEndTsSec = 0L,
        )

        val baseCfg = HourglassPolicy.Config(
            enabled = true,
            scope = HourglassPolicy.Scope.BOTH,
            strategy = HourglassPolicy.Strategy.BURN_ALL,
            reserve = 0,
            maxPerTask = 10,
        )
        assertEquals(HourglassPolicy.FatigueMode.ANTI_OVERFLOW, baseCfg.fatigueMode)

        // 1) 未疲劳期（前 8 小时，如 120m 开 45m 单）：全力按策略加速（10 颗）
        val freshPlan = HourglassPolicy.plan(
            stocks = listOf(recoveringStock),
            cfg = baseCfg,
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 2700,
                fatigueMinutesBeforeTask = 120, taskDurationMin = 45,
            ),
        )
        assertEquals(10, freshPlan.totalCount)
        assertFalse(freshPlan.fatigueDowngraded)
        assertFalse(freshPlan.blockedByFatigue)

        // 2) 临近 8 小时短单（440m 开 45m，40/45m 在满档 100% 区，tierFactor=0.917>=0.5）：仍算未疲劳，全力加速
        val nearBoundaryShort = HourglassPolicy.plan(
            stocks = listOf(recoveringStock),
            cfg = baseCfg,
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 2700,
                fatigueMinutesBeforeTask = 440, taskDurationMin = 45,
            ),
        )
        assertEquals(10, nearBoundaryShort.totalCount)
        assertFalse(nearBoundaryShort.blockedByFatigue)

        // 3) 跨 8 小时边界长单（450m 开 240m，210/240m 落在 25% 疲劳段，tierFactor=0.344<0.5）：判疲劳！
        //    在默认 anti_overflow 模式下：未满仓恢复中 → 0 颗（全部留给次日满档期）
        val nearBoundaryLong = HourglassPolicy.plan(
            stocks = listOf(recoveringStock),
            cfg = baseCfg,
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 14_400,
                fatigueMinutesBeforeTask = 450, taskDurationMin = 240,
            ),
        )
        assertTrue(nearBoundaryLong.isEmpty)
        assertTrue(nearBoundaryLong.fatigueDowngraded)
        assertTrue(nearBoundaryLong.blockedByFatigue)

        // 4) 疲劳期（>=480m 或 serverFatigued=true）+ 默认 ANTI_OVERFLOW 模式：
        //    4a) 恢复中（95/100）→ 0 颗
        val fatiguedRecovering = HourglassPolicy.plan(
            stocks = listOf(recoveringStock),
            cfg = baseCfg,
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 14_400,
                fatigueMinutesBeforeTask = 495, taskDurationMin = 240,
            ),
        )
        assertTrue(fatiguedRecovering.isEmpty)
        assertTrue(fatiguedRecovering.blockedByFatigue)

        //    4b) 满仓暂停恢复（100/100）→ 自动降级只用 1 颗防溢出，绝不批量烧 10 颗！
        val fatiguedFull = HourglassPolicy.plan(
            stocks = listOf(fullRecoverStock),
            cfg = baseCfg,
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 14_400,
                serverFatigued = true, fatigueMinutesBeforeTask = 0, taskDurationMin = 240,
            ),
        )
        assertEquals(1, fatiguedFull.totalCount)
        assertTrue(fatiguedFull.fatigueDowngraded)
        assertFalse(fatiguedFull.blockedByFatigue)
        assertEquals("疲劳期防溢出", fatiguedFull.downgradeLabel)
        assertTrue(fatiguedFull.steps.single().reason.contains("疲劳期防溢出"))

        //    4c) 不可恢复大沙漏（hasRecover=false）→ 疲劳期严格 0 消耗
        val fatiguedNonRecover = HourglassPolicy.plan(
            stocks = listOf(nonRecoverStock),
            cfg = baseCfg,
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 14_400,
                serverFatigued = true,
            ),
        )
        assertTrue(fatiguedNonRecover.isEmpty)
        assertTrue(fatiguedNonRecover.blockedByFatigue)

        //    4d) min_remain 降级为防溢出时，即使剩余仅 20m (<30m 门槛) 满仓仍允许点 1 颗重启恢复计时
        val minRemainDowngraded = HourglassPolicy.plan(
            stocks = listOf(fullRecoverStock),
            cfg = baseCfg.copy(strategy = HourglassPolicy.Strategy.MIN_REMAIN, minRemainMin = 30),
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 1200,
                serverFatigued = true,
            ),
        )
        assertEquals(1, minRemainDowngraded.totalCount)
        assertTrue(minRemainDowngraded.fatigueDowngraded)

        // 5) PAUSE 模式：疲劳期连满仓也严格 0 消耗
        val pausePlan = HourglassPolicy.plan(
            stocks = listOf(fullRecoverStock),
            cfg = baseCfg.copy(fatigueMode = HourglassPolicy.FatigueMode.PAUSE),
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 14_400,
                serverFatigued = true,
            ),
        )
        assertTrue(pausePlan.isEmpty)
        assertTrue(pausePlan.blockedByFatigue)
        assertFalse(pausePlan.fatigueDowngraded)

        // 6) ALLOW 模式：疲劳期照常批量消耗（10 颗）
        val allowPlan = HourglassPolicy.plan(
            stocks = listOf(recoveringStock),
            cfg = baseCfg.copy(fatigueMode = HourglassPolicy.FatigueMode.ALLOW),
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 14_400,
                serverFatigued = true,
            ),
        )
        assertEquals(10, allowPlan.totalCount)
        assertFalse(allowPlan.fatigueDowngraded)
        assertFalse(allowPlan.blockedByFatigue)

        // 7) 冲榜模式自动豁免疲劳限制（即使 PAUSE 模式在冲榜期也全力加速）
        val rankExemptPlan = HourglassPolicy.plan(
            stocks = listOf(recoveringStock),
            cfg = baseCfg.copy(fatigueMode = HourglassPolicy.FatigueMode.PAUSE),
            ctx = HourglassPolicy.TaskContext(
                taskKind = "work", isMine = true, hiredNow = false, remainingSec = 2700,
                inRankMode = true, serverFatigued = true, fatigueMinutesBeforeTask = 600,
            ),
        )
        assertEquals(10, rankExemptPlan.totalCount)
        assertFalse(rankExemptPlan.blockedByFatigue)
    }

    @Test
    fun hourglassPolicyRecognizesRealDeviceFullPausedRecoverAndChunksLargeBatches() {
        // QQ 9.3.95 真机实证：晨光沙漏满仓(10/10)停止恢复时，服务端发 hasRecover=false, recoverEndTsSec=0
        val morningFullByName = V2701HourglassStock(
            familyId = 357L, itemId = 7L, name = "晨光沙漏",
            desc = "缩短1分钟", additionalDesc = "每30分钟自动恢复1个，上限10个",
            count = 10L, usable = true, speedupSec = 60,
            hasRecover = false, recoverEndTsSec = 0L,
        )
        // 未知名字但历史曾观察到过恢复倒计时的沙漏，满仓时同样 hasRecover=false, recoverEndTsSec=0
        val unknownSkuFullByHistory = V2701HourglassStock(
            familyId = 9001L, itemId = 5555L, name = "未知沙漏",
            count = 10L, usable = true, speedupSec = 60,
            hasRecover = false, recoverEndTsSec = 0L,
        )
        // 正在倒计时恢复中（recoverEndTsSec > nowSec）：未满仓，疲劳期防溢出应返回 0
        val recoveringNow = morningFullByName.copy(count = 7L, hasRecover = true, recoverEndTsSec = 1_800_001_200L)
        // 商城购买不可恢复大沙漏：未记入 knownRecoverableKeys、文案无恢复 → 严格 0 消耗
        val boughtLarge = V2701HourglassStock(
            familyId = 357L, itemId = 99L, name = "星光沙漏",
            desc = "立即加速30分钟", count = 5L, usable = true, speedupSec = 1800,
            hasRecover = false, recoverEndTsSec = 0L,
        )

        val cfg = HourglassPolicy.Config(
            enabled = true,
            scope = HourglassPolicy.Scope.WORK,
            strategy = HourglassPolicy.Strategy.BURN_ALL,
            reserve = 0,
            maxPerTask = 0, // 不限
            fatigueMode = HourglassPolicy.FatigueMode.ANTI_OVERFLOW,
        )
        val fatiguedCtx = HourglassPolicy.TaskContext(
            taskKind = "work", isMine = true, hiredNow = false, remainingSec = 2700L,
            fatigueMinutesBeforeTask = 500, taskDurationMin = 45,
            nowSec = 1_800_000_000L,
            knownRecoverableKeys = setOf(9001L to 5555L),
        )

        // 1) 晨光沙漏真机满仓（hasRecover=false, recoverEndTsSec=0）→ 精准消耗 1 颗防溢出重启倒计时！
        val p1 = HourglassPolicy.plan(listOf(morningFullByName), cfg, fatiguedCtx)
        assertEquals(1, p1.totalCount)
        assertTrue(p1.fatigueDowngraded)
        assertFalse(p1.blockedByFatigue)

        // 2) 历史曾观察到恢复的未知沙漏满仓 → 精准消耗 1 颗
        val p2 = HourglassPolicy.plan(listOf(unknownSkuFullByHistory), cfg, fatiguedCtx)
        assertEquals(1, p2.totalCount)

        // 3) 正在恢复中（未满仓）→ 0 颗
        val p3 = HourglassPolicy.plan(listOf(recoveringNow), cfg, fatiguedCtx)
        assertTrue(p3.isEmpty)
        assertTrue(p3.blockedByFatigue)

        // 4) 不可恢复大沙漏 → 严格 0 颗，绝不误烧
        val p4 = HourglassPolicy.plan(listOf(boughtLarge), cfg, fatiguedCtx)
        assertTrue(p4.isEmpty)
        assertTrue(p4.blockedByFatigue)

        // 5) 单趟不限大批量消耗（25 颗）自动按 MAX_SINGLE_USE_BATCH=10 分片（10+10+5），且每片间隔 >= 600ms
        var clk = 200_000L
        val chunks = mutableListOf<Int>()
        val times = mutableListOf<Long>()
        val exec = HourglassPolicy.executeBatch(
            stock = morningFullByName.copy(count = 30L),
            count = 25,
            send = { _, _, n ->
                chunks += n
                times += clk
                HourglassPolicy.UseOutcome.Ok
            },
            sleepMs = { ms -> clk += ms },
            nowMs = { clk },
            throttleMs = { 750L },
        )
        assertEquals(25, exec.usedCount)
        assertEquals(listOf(10, 10, 5), chunks)
        for (i in 1 until times.size) {
            assertTrue(times[i] - times[i - 1] >= HourglassPolicy.MIN_THROTTLE_MS)
        }
    }

    @Test
    fun hourglassPolicyFillTaskInstantCompletesOnlyWhenProjectCanBeFullyFilled() {
        // 默认 maxPerTask=10 绝不能把「能堆满才秒结」策略截断为 10 颗
        val cfg = HourglassPolicy.Config(
            enabled = true,
            scope = HourglassPolicy.Scope.BOTH,
            strategy = HourglassPolicy.Strategy.FILL_TASK,
            reserve = 0,
            maxPerTask = 10,
            fatigueMode = HourglassPolicy.FatigueMode.ANTI_OVERFLOW,
        )
        val ctx45 = HourglassPolicy.TaskContext(
            taskKind = "work", isMine = true, hiredNow = false, remainingSec = 2700L,
            fatigueMinutesBeforeTask = 120, taskDurationMin = 45,
        )

        // 0) 向下兼容旧版 full_45 键名
        assertEquals(HourglassPolicy.Strategy.FILL_TASK, HourglassPolicy.Strategy.of("full_45"))
        assertEquals(HourglassPolicy.Strategy.FILL_TASK, HourglassPolicy.Strategy.of("fill_task"))
        assertEquals("fill_task", io.github.juwanhwang.autoqqpet.store.SettingKeys.coerce(
            io.github.juwanhwang.autoqqpet.store.SettingKeys.HOURGLASS_STRATEGY, "full_45",
        ))

        // 1) 45 分钟单：44 颗堆不满 → 严格 0 消耗；哪怕跑到只剩 5 分钟且手上有 5 颗也不偷花
        val under44 = HourglassPolicy.plan(listOf(hourglass(count = 44L, speedupSec = 60)), cfg, ctx45)
        assertTrue(under44.isEmpty)
        assertTrue(under44.skippedReason.contains("无法堆满"))
        assertEquals(0, HourglassPolicy.planBatch(hourglass(count = 44L, speedupSec = 60), 2700L, 0, cfg, false))

        val tailTrap = HourglassPolicy.plan(
            listOf(hourglass(count = 5L, speedupSec = 60)),
            cfg,
            ctx45.copy(remainingSec = 300L, taskDurationMin = 45),
        )
        assertTrue("45 分钟项目仅剩 5 分钟时不得偷花 5 颗沙漏", tailTrap.isEmpty)

        // 2) 45 分钟单：45 颗（整单 2700s 或刚开单剩 2695s）一口气规划 45 颗直接秒结，不受 maxPerTask=10 截断
        val exact45 = HourglassPolicy.plan(listOf(hourglass(count = 45L, speedupSec = 60)), cfg, ctx45)
        assertEquals(45, exact45.totalCount)
        assertEquals(2700L, exact45.totalSavedSec)
        val justStarted45 = HourglassPolicy.plan(
            listOf(hourglass(count = 45L, speedupSec = 60)),
            cfg,
            ctx45.copy(remainingSec = 2695L),
        )
        assertEquals(45, justStarted45.totalCount)
        assertEquals(2695L, justStarted45.totalSavedSec)

        // 3) 135 分钟长单：只有 45 颗堆不满（无论刚开工还是剩 45 分钟）→ 严格 0 消耗
        val longStart = HourglassPolicy.plan(
            listOf(hourglass(count = 45L, speedupSec = 60)),
            cfg,
            ctx45.copy(remainingSec = 8100L, taskDurationMin = 135),
        )
        assertTrue("135 分钟长单 45 颗堆不满必须不用", longStart.isEmpty)
        val longLate = HourglassPolicy.plan(
            listOf(hourglass(count = 45L, speedupSec = 60)),
            cfg,
            ctx45.copy(remainingSec = 2700L, taskDurationMin = 135),
        )
        assertTrue("135 分钟项目本体无法被 45 颗堆满，中后期亦不偷花", longLate.isEmpty)

        // 4) 10 分钟短单：9 颗堆不满不用；10 颗或 45 颗能直接堆满 → 精准只用 10 颗秒结
        val ctx10 = ctx45.copy(remainingSec = 595L, taskDurationMin = 10)
        assertTrue(HourglassPolicy.plan(listOf(hourglass(count = 9L, speedupSec = 60)), cfg, ctx10).isEmpty)
        val exact10 = HourglassPolicy.plan(listOf(hourglass(count = 10L, speedupSec = 60)), cfg, ctx10)
        assertEquals(10, exact10.totalCount)
        val rich10 = HourglassPolicy.plan(listOf(hourglass(count = 45L, speedupSec = 60)), cfg, ctx10)
        assertEquals(10, rich10.totalCount)

        // 5) 多档沙漏组合：1 颗 15 分钟(900s) + 15 颗 1 分钟(60s) 正好堆满 30 分钟单；少 1 颗则 0 消耗
        val ctx30 = ctx45.copy(remainingSec = 1795L, taskDurationMin = 30)
        val big15 = hourglass(itemId = 2002L, count = 1L, speedupSec = 900)
        val small14 = hourglass(itemId = 1001L, count = 14L, speedupSec = 60)
        val small15 = hourglass(itemId = 1001L, count = 15L, speedupSec = 60)
        assertTrue(HourglassPolicy.plan(listOf(big15, small14), cfg, ctx30).isEmpty)
        val combo30 = HourglassPolicy.plan(listOf(big15, small15), cfg, ctx30)
        assertEquals(2, combo30.steps.size)
        assertEquals(1, combo30.steps[0].count)
        assertEquals(900, combo30.steps[0].stock.speedupSec)
        assertEquals(15, combo30.steps[1].count)
        assertEquals(60, combo30.steps[1].stock.speedupSec)

        // 6) 保留底线（reserve=10）：45 颗扣底线仅剩 35 颗堆不满 45 分单不用；55 颗扣底线满 45 颗才用 45 颗秒结
        val reserveCfg = cfg.copy(reserve = 10)
        assertTrue(HourglassPolicy.plan(listOf(hourglass(count = 45L, speedupSec = 60)), reserveCfg, ctx45).isEmpty)
        assertEquals(45, HourglassPolicy.plan(listOf(hourglass(count = 55L, speedupSec = 60)), reserveCfg, ctx45).totalCount)

        // 7) 服务端单趟 useLimit=20：即使有 45 颗也无法把 45 分钟单堆满 → 严格 0 消耗（不再半途消耗 20 颗）
        val serverLimited = HourglassPolicy.plan(
            listOf(hourglass(count = 45L, speedupSec = 60, useLimit = 20L, usedCount = 0L)),
            cfg,
            ctx45,
        )
        assertTrue("受服务端单趟上限约束无法堆满时不得半途消耗", serverLimited.isEmpty)

        // 8) 尾数防浪费：剩 5 秒（<20s）直接自然结束，不浪费整颗沙漏
        assertTrue(HourglassPolicy.plan(listOf(hourglass(count = 45L, speedupSec = 60)), cfg, ctx45.copy(remainingSec = 5L)).isEmpty)

        // 9) 中途分片发包中断收尾：本趟已消耗 20 颗、剩 25 分钟且库存剩 25 颗 → 允许把剩余 25 分钟秒结收尾
        val resumeFinish = HourglassPolicy.plan(
            listOf(hourglass(count = 25L, speedupSec = 60)),
            cfg,
            ctx45.copy(remainingSec = 1500L, usedInTask = 20, taskDurationMin = 45),
        )
        assertEquals(25, resumeFinish.totalCount)

        // 10) 疲劳期保护：FILL_TASK 绝不在 ANTI_OVERFLOW 默认模式下零散扣 1 颗；切为 ALLOW 或冲榜模式才照常秒结
        val fullMorning45 = V2701HourglassStock(
            familyId = 357L, itemId = 7L, name = "晨光沙漏",
            count = 45L, usable = true, speedupSec = 60,
            hasRecover = false, recoverEndTsSec = 0L,
        )
        val fatiguedCtx = ctx45.copy(fatigueMinutesBeforeTask = 500, serverFatigued = true)
        val fatiguedDefault = HourglassPolicy.plan(listOf(fullMorning45), cfg, fatiguedCtx)
        assertTrue("能堆满才秒结策略疲劳默认模式不得零散扣1颗", fatiguedDefault.isEmpty)
        assertTrue(fatiguedDefault.blockedByFatigue)
        assertFalse(fatiguedDefault.fatigueDowngraded)

        val fatiguedAllow = HourglassPolicy.plan(
            listOf(fullMorning45),
            cfg.copy(fatigueMode = HourglassPolicy.FatigueMode.ALLOW),
            fatiguedCtx,
        )
        assertEquals(45, fatiguedAllow.totalCount)

        val fatiguedRank = HourglassPolicy.plan(
            listOf(fullMorning45),
            cfg.copy(fatigueMode = HourglassPolicy.FatigueMode.PAUSE),
            fatiguedCtx.copy(inRankMode = true),
        )
        assertEquals(45, fatiguedRank.totalCount)

        // 11) 执行 45 颗自动分片为 10+10+10+10+5，每包间隔 >= 600ms
        var clk = 300_000L
        val chunks = mutableListOf<Int>()
        val times = mutableListOf<Long>()
        val exec45 = HourglassPolicy.executeBatch(
            stock = fullMorning45,
            count = 45,
            send = { _, _, n ->
                chunks += n
                times += clk
                HourglassPolicy.UseOutcome.Ok
            },
            sleepMs = { ms -> clk += ms },
            nowMs = { clk },
            throttleMs = { 750L },
        )
        assertEquals(45, exec45.usedCount)
        assertEquals(listOf(10, 10, 10, 10, 5), chunks)
        for (i in 1 until times.size) {
            assertTrue(times[i] - times[i - 1] >= HourglassPolicy.MIN_THROTTLE_MS)
        }
    }

    @Test
    fun parsesStudyEventProcessCompletionAndSelectsUnfinishedBonusCourses() {
        val body = pb {
            msg(1) {
                str(1, "中级学园")
                msg(2) { str(1, "四年级"); num(2, 0); num(3, 1); num(4, 900); num(5, 900); num(6, 4) }
                msg(3) { str(1, "四年级"); num(2, 0); num(3, 1); num(4, 900); num(5, 900); num(6, 4) }
                num(6, 2)
            }
            // 课 1：已结课 (2/2, f4=true) — 不再有结课奖励，必须跳过
            msg(10) {
                str(1, "密室结构勘查")
                str(3, "mid-g4-done")
                bytes(5, byteArrayOf(2)) // 力量
                msg(10) {
                    str(13, "45分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, -100L) } }
                    msg(12) { msg(2) { str(1, "strength"); str(2, "力量"); num(4, 49) } }
                    msg(14) { num(1, 2); num(2, 2); num(4, 1) }
                    msg(30) { num(22, 1); str(24, "去学习") }
                }
            }
            // 课 2：力量未结课 1/2 (45分钟) — 只差 1 节拿结课奖励
            msg(10) {
                str(1, "果木烤制技法")
                str(3, "mid-g4-str-1of2")
                bytes(5, byteArrayOf(2)) // 力量
                msg(10) {
                    str(13, "45分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, -100L) } }
                    msg(12) { msg(2) { str(1, "strength"); str(2, "力量"); num(4, 49) } }
                    msg(14) { num(1, 1); num(2, 2); num(4, 0) }
                    msg(30) { num(22, 1); str(24, "去学习") }
                }
            }
            // 课 3：智力未结课 0/2 (20分钟) — 差 2 节
            msg(10) {
                str(1, "空间储物符文")
                str(3, "mid-g4-int-0of2")
                bytes(5, byteArrayOf(1)) // 智力
                msg(10) {
                    str(13, "20分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, -79L) } }
                    msg(12) { msg(2) { str(1, "intel"); str(2, "智力"); num(4, 25) } }
                    msg(14) { num(1, 0); num(2, 2); num(4, 0) }
                    msg(30) { num(22, 1); str(24, "去学习") }
                }
            }
        }

        val cat = OutdoorV2701Parser.studyCatalog(body)
        assertTrue(cat.currentGrade?.graduated == true)
        assertEquals(3, cat.offers.size)
        val doneOffer = cat.offers[0]
        val str1of2 = cat.offers[1]
        val int0of2 = cat.offers[2]

        assertTrue(doneOffer.isCompleted)
        assertEquals(0, doneOffer.remainingLessons)
        assertFalse(doneOffer.hasCompletionBonusRemaining)

        assertFalse(str1of2.isCompleted)
        assertEquals(1, str1of2.completedLessons)
        assertEquals(2, str1of2.totalLessons)
        assertEquals(1, str1of2.remainingLessons)
        assertTrue(str1of2.hasCompletionBonusRemaining)

        val scoped = cat.offers.map {
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.ScopedStudyOffer(
                stage = cat.stage, grade = 4, schoolName = cat.schoolName, gradeName = "四年级", offer = it,
            )
        }

        // 自动模式（全属性）：跳过已结课，优先差 1 节结课的「果木烤制技法」
        val autoPick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectUnfinishedBonus(
            scoped,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.UnfinishedBonusContext(attrFilter = "auto", goldAvailable = 500),
        )
        assertEquals("mid-g4-str-1of2", autoPick.target?.offer?.eventId)

        // 指定智力属性：严格过滤只选智力未结课「空间储物符文」，绝不跨属性学力量
        val intelPick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectUnfinishedBonus(
            scoped,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.UnfinishedBonusContext(attrFilter = "智力", goldAvailable = 500),
        )
        assertEquals("mid-g4-int-0of2", intelPick.target?.offer?.eventId)

        // 指定魅力属性：无未结课魅力课 → 返回 null
        val charmPick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectUnfinishedBonus(
            scoped,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.UnfinishedBonusContext(attrFilter = "魅力", goldAvailable = 500),
        )
        assertNull(charmPick.target)

        // 午夜不跨零点保护（只剩 30 分钟）：45 分钟力量课被挡，自动改选 20 分钟智力课
        val midnightPick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectUnfinishedBonus(
            scoped,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.UnfinishedBonusContext(
                attrFilter = "auto", goldAvailable = 500, maxDurationSec = 30 * 60L,
            ),
        )
        assertEquals("mid-g4-int-0of2", midnightPick.target?.offer?.eventId)

        // 金币预留保护（预算仅 50 金币）：两门课学费均超预算 → 返回 null
        val poorPick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectUnfinishedBonus(
            scoped,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.UnfinishedBonusContext(attrFilter = "auto", goldAvailable = 50),
        )
        assertNull(poorPick.target)
    }

    @Test
    fun studyOfferCompletionHandlesAdvancedButtonFractionMismatchAndFatigueField() {
        val body = pb {
            msg(1) {
                str(1, "初级学园")
                msg(3) { str(1, "1年级"); num(6, 1) }
                num(6, 1)
            }
            // 实盘形态 1：f14 省略 f1/f4 只下发 f2=1，但 buttonText="进阶学习" 且 progressText="已完成课时 1/1"
            msg(10) {
                str(1, "基础跨栏")
                str(3, "primary-g1-01")
                bytes(5, byteArrayOf(2))
                str(7, "ui_study_default")
                msg(10) {
                    str(10, "已完成课时 1/1")
                    str(13, "10分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, -15L) } }
                    msg(12) { msg(2) { str(1, "strength"); str(2, "力量"); num(4, 1) } }
                    msg(14) { num(2, 1) }
                    num(20, 1)
                    str(22, "今日疲劳收益下降")
                    msg(30) { num(22, 1); str(24, "进阶学习") }
                }
            }
            // 实盘形态 2：f14.f2 为标志位 1，但 progressText="已完成课时 0/4" 且 buttonText="去学习"
            msg(10) {
                str(1, "陶泥塑形入门")
                str(3, "primary-g5-01")
                bytes(5, byteArrayOf(2))
                str(7, "ui_study_default")
                msg(10) {
                    str(10, "已完成课时 0/4")
                    str(13, "10分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, -27L) } }
                    msg(12) { msg(2) { str(1, "strength"); str(2, "力量"); num(4, 2) } }
                    msg(14) { num(2, 1) }
                    num(20, 1)
                    msg(30) { num(22, 1); str(24, "去学习") }
                }
            }
        }

        val cat = OutdoorV2701Parser.studyCatalog(body)
        assertEquals(2, cat.offers.size)

        val doneByText = cat.offers[0]
        assertTrue("进阶学习 + 1/1 必须判为已结课防死循环", doneByText.effectiveIsCompleted)
        assertEquals(1, doneByText.effectiveTotalLessons)
        assertEquals(1, doneByText.effectiveCompletedLessons)
        assertEquals(0, doneByText.remainingLessons)
        assertFalse(doneByText.hasCompletionBonusRemaining)
        assertTrue(doneByText.isFatigue)
        assertEquals("今日疲劳收益下降", doneByText.fatigueDesc)
        assertTrue(doneByText.toSceneOption().isFatigue)

        val todo0of4 = cat.offers[1]
        assertFalse(todo0of4.effectiveIsCompleted)
        assertEquals(4, todo0of4.effectiveTotalLessons)
        assertEquals(0, todo0of4.effectiveCompletedLessons)
        assertEquals(4, todo0of4.remainingLessons)
        assertTrue(todo0of4.hasCompletionBonusRemaining)
        assertTrue(todo0of4.isFatigue)

        val scoped = cat.offers.map {
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.ScopedStudyOffer(
                stage = 1, grade = 1, schoolName = "初级学园", gradeName = "1年级", offer = it,
            )
        }
        val sel = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectUnfinishedBonus(
            scoped,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.UnfinishedBonusContext(attrFilter = "auto", goldAvailable = 500),
        )
        assertEquals("primary-g5-01", sel.target?.offer?.eventId)
    }

    @Test
    fun yesterdayStatGridResponsiveColumnsAndPinnedScheduleModelsRoundTrip() {
        // 1) 响应式统计卡片列数：小屏/6位大数值(+40838)/大字体切 3 列，大屏维持 4 列
        assertEquals(3, io.github.juwanhwang.autoqqpet.ui.screens.statGridColumns(296f, 1.0f, 6, 4, 3))
        assertEquals(4, io.github.juwanhwang.autoqqpet.ui.screens.statGridColumns(352f, 1.0f, 6, 4, 3))
        assertEquals(3, io.github.juwanhwang.autoqqpet.ui.screens.statGridColumns(328f, 1.15f, 5, 4, 3))
        assertEquals(3, io.github.juwanhwang.autoqqpet.ui.screens.statGridColumns(350f, 1.0f, 7, 4, 3))
        assertEquals(4, io.github.juwanhwang.autoqqpet.ui.screens.statGridColumns(420f, 1.0f, 7, 4, 3))

        // 2) Step 学院/年级/钉课程 JSON 双向序列化与老排班向后兼容
        val pinned = io.github.juwanhwang.autoqqpet.pet.Step(
            id = "s_pin",
            kind = io.github.juwanhwang.autoqqpet.pet.StepKind.STUDY,
            attr = "力量",
            itemName = "古法机构原理",
            dur = 45,
            goal = io.github.juwanhwang.autoqqpet.pet.GoalType.COUNT,
            n = 5,
            schoolStage = 4,
            schoolGrade = 1,
            schoolLabel = "进修学院 1年级",
            eventId = "advanced-g01-01",
        )
        val encoded = io.github.juwanhwang.autoqqpet.pet.Schedule.encode(
            io.github.juwanhwang.autoqqpet.pet.Schedule(steps = listOf(pinned)),
        )
        val decoded = io.github.juwanhwang.autoqqpet.pet.Schedule.parse(encoded).steps.single()
        assertEquals(4, decoded.schoolStage)
        assertEquals(1, decoded.schoolGrade)
        assertEquals("进修学院 1年级", decoded.schoolLabel)
        assertEquals("advanced-g01-01", decoded.eventId)
        assertEquals("古法机构原理", decoded.itemName)
        assertTrue(decoded.hasPinnedSchool)
        assertTrue(decoded.hasPinnedCourse)
        assertTrue(decoded.summary().contains("进修学院 1年级"))
        assertTrue(decoded.summary().contains("古法机构原理"))

        // 3) JobCatalog.SchoolGradeCatalog 双向编解码保留未结课课时与前置课名
        val rawCat = io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog(
            schoolName = "进修学院",
            stage = 4,
            currentGrade = io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade(name = "1年级", grade = 1),
            grades = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade(name = "1年级", locked = false, grade = 1),
                io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade(name = "2年级", locked = true, grade = 2),
            ),
            offers = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "advanced-g01-01",
                    name = "古法机构原理",
                    locked = true,
                    attrTagIds = listOf(2),
                    durationText = "45分钟",
                    durationSec = 2700L,
                    costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 198L)),
                    rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("strength", "力量", 32L)),
                    completedLessons = 0,
                    totalLessons = 5,
                    prereq = io.github.juwanhwang.autoqqpet.pet.V2701PrereqCourse("high-g5-01", 3, 5, "室内造景"),
                    canDo = false,
                    buttonText = "未解锁",
                    progressText = "已完成课时 0/5",
                ),
            ),
        )
        val snap = io.github.juwanhwang.autoqqpet.pet.JobCatalog.SchoolGradeCatalog.fromV2701(rawCat, nowMs = 12345L)
        val parsed = io.github.juwanhwang.autoqqpet.pet.JobCatalog.SchoolGradeCatalog.parseJson(snap.encodeJson())!!
        assertEquals(4, parsed.stage)
        assertEquals(1, parsed.grade)
        assertEquals(2, parsed.grades.size)
        assertTrue(parsed.grades[1].locked)
        val course = parsed.courses.single()
        assertEquals("advanced-g01-01", course.eventId)
        assertEquals(1, course.grade)
        assertEquals(0, course.completedLessons)
        assertEquals(5, course.totalLessons)
        assertTrue(course.isUnfinishedCourse)
        assertEquals("室内造景", course.prereqName)
    }

    @Test
    fun serverCareTargetsCardHireeNeedCareAndHomeIdleStageLookSpecEliminateMisleadingRest() {
        // 1) 服务端强制照顾目标：低地板下（当前 42 >= 地板30+消耗10）也必须把低项拉到 ≥80，不浪费已达标项
        assertEquals(80 to 40, io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.serverCareTargets(currentStamina = 42, currentClean = 85, baseNeedFeed = 40, baseNeedClean = 40))
        assertEquals(80 to 80, io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.serverCareTargets(currentStamina = 42, currentClean = 45, baseNeedFeed = 40, baseNeedClean = 40))
        assertEquals(92 to 40, io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.serverCareTargets(currentStamina = 82, currentClean = 88, baseNeedFeed = 40, baseNeedClean = 40))
        assertEquals(95 to 95, io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.serverCareTargets(currentStamina = 90, currentClean = 90, baseNeedFeed = 40, baseNeedClean = 40))

        // 2) CardCollectPolicy 识别被雇好友需照顾（hireeNeedCare）与服务端提示文案
        val hireeBlockedOffer = V2701WorkOffer(
            eventId = "card_hiree_blocked",
            name = "美术课助教",
            quality = 4,
            durationSec = 2700L,
            canDo = false,
            ownerNeedCare = false,
            hireeNeedCare = true,
            toastMsg = "好友宠物状态不佳",
        )
        val cardSel = io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.selectBest(
            listOf(hireeBlockedOffer),
            io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.Config(),
            io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.Context(withHire = true),
        )
        assertNull(cardSel.offer)
        assertTrue(cardSel.hireeNeedCare)
        assertTrue(cardSel.unplayableBoard)
        assertTrue(cardSel.reason.contains("雇佣好友宠物需先照顾"))
        val cardStep = io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.decideStep(
            V2701WorkCatalog(offers = listOf(hireeBlockedOffer), freeRefreshLeft = 2),
            io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.Config(),
            io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.Context(withHire = true),
            ticketsUsedSoFar = 0,
            stepsDoneSoFar = 0,
        ) as io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.StepAction.NoneAvailable
        assertTrue(cardStep.hireeNeedCare)
        assertTrue(cardStep.unplayableBoard)

        // 3) HomeScreen.idleStageLookSpec：各种真实非空闲等待态不再笼统显示「稍作休息」
        val now = 1_798_200_000_000L
        val base = io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot.EMPTY.copy(
            moduleEnabled = true,
            agreed = true,
            autoOn = true,
            mode = "preset",
            lastHeartbeatAt = now - 5_000L,
            nextWakeAt = now + 60_000L,
            phase = io.github.juwanhwang.autoqqpet.ui.data.Phase.IDLE,
        )
        val emptyHealth = io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot.Health(
            feedBlocked = false,
            bathBlocked = false,
            payTired = false,
            penalized = 0,
            mailClaimable = 0,
            lastError = null,
            petReady = true,
            lastTickAt = now - 5_000L,
            alarmKind = "exactIdle",
            exactAlarmOk = true,
            netBadAt = 0L,
        )
        fun fullWith(act: String? = null, taskEndsAt: Long? = null) = io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot(
            version = 2,
            at = now - 1_000L,
            pet = null,
            task = taskEndsAt?.let {
                io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot.SnapTask(
                    kind = io.github.juwanhwang.autoqqpet.ui.data.TaskKind.WORK,
                    rawKind = "work",
                    name = "美术课助教",
                    totalSec = 2700L,
                    progress = 1f,
                    startedAt = it - 2_700_000L,
                    endsAt = it,
                    mine = true,
                    recallable = true,
                    narrative = null,
                )
            },
            today = null,
            yesterday = null,
            alerts = emptyList(),
            health = emptyHealth,
            activityText = act,
            decision = null,
        )

        val settling = io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec(
            base.copy(full = fullWith(taskEndsAt = now - 5_000L)),
            now,
        )
        assertEquals("等待结算", settling.first)
        assertTrue(settling.second.contains("美术课助教"))

        val paused = io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec(
            base.copy(status = "paused:夜间暂停中（至 07:00）"),
            now,
        )
        assertEquals("已按规则暂停", paused.first)
        assertTrue(paused.second.contains("夜间暂停"))

        val linkWait = io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec(
            base.copy(status = "link-work-wait:大号当前正在忙", full = fullWith(act = "等待雇佣大号「大团子」打工（约 60s 后重试）")),
            now,
        )
        assertEquals("等待雇佣大号", linkWait.first)
        assertTrue(linkWait.second.contains("大团子"))

        val blocked = io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec(
            base.copy(status = "v2701-blocked:当前无可执行打工委托"),
            now,
        )
        assertEquals("暂缓等待", blocked.first)
        assertEquals("warning", blocked.third)
        assertTrue(blocked.second.contains("当前无可执行打工委托"))

        val careBan = io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec(
            base.copy(status = "care-ban", full = fullWith(act = "喂食被服务端临时禁止，等待冷却")),
            now,
        )
        assertEquals("等待补给", careBan.first)
        assertEquals("warning", careBan.third)

        val pending = io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec(
            base.copy(status = "busy-pending"),
            now,
        )
        assertEquals("核对开工结果", pending.first)
    }
}

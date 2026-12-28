package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.diag.Redactor
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AdHistorySweeper
import io.github.juwanhwang.autoqqpet.optimizer.TaskClock
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.service.ItemApi
import io.github.juwanhwang.autoqqpet.pet.service.ItemFamily
import io.github.juwanhwang.autoqqpet.pet.service.OutdoorV2701Api
import io.github.juwanhwang.autoqqpet.pet.service.RewardAdApi
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 A2 纯 JVM 单测，覆盖：
 * 1. `Commands` / `Proto` v2701 命令号与错误码常量；
 * 2. `ItemApi.use` / `useBody` 批量 `count` 编码与默认兼容性；
 * 3. `RewardAdApi` `TYPE_STUDY_V2701(63)`、`storyRewardType` 分流与 `watchStoryReward` 调度；
 * 4. `OutdoorV2701Api` 与 `QQPetService.outdoorV2701` 挂载、读/写通道与编解码端到端；
 * 5. `Redactor.scrub` 兼容 `6100_10_<uuid>` / `6400_10_<uuid>`；
 * 6. `TaskClock.endAt` 兼容 `deductedSec` 与 `realEndAtSec` 优先序；
 * 7. `AdHistorySweeper.isEligibleStoryId` 兼容 `_10_` 历史记录识别。
 */
class OutdoorV2701ServiceAndTimingTest {

    interface FakeBridgeCb {
        fun onResult(code: Int, data: ByteArray?, extras: android.os.Bundle?)
    }

    class ScriptedDelegate {
        companion object {
            @Volatile var handler: ((ByteArray, String, Int, Int) -> Pair<Int, ByteArray>)? = null
        }

        @Suppress("unused")
        fun c(body: ByteArray, oidbName: String, cmd: Int, sub: Int, cb: FakeBridgeCb) {
            val h = handler ?: run { cb.onResult(-1, null, null); return }
            val (code, resp) = h(body, oidbName, cmd, sub)
            cb.onResult(code, resp, null)
        }
    }

    interface FakeAdCallback {
        fun invoke(arg: Any?): Any?
    }

    class FakeRewardModule {
        companion object {
            val seenTypes = mutableListOf<Int>()
            val seenItems = mutableListOf<String>()
        }

        @Suppress("unused")
        fun call(method: String, params: String, cb: FakeAdCallback): Any {
            val json = JSONObject(params)
            when (method) {
                "loadRewardVideoAd" -> {
                    seenTypes.add(json.getInt("rewardType"))
                    seenItems.add(json.getString("rewardItem"))
                    cb.invoke(JSONObject().put("code", 0).put("adSequence", 2701L))
                }
                "reportRewardVideoAd" -> {
                    assertEquals(json.getInt("rewardType"), seenTypes.last())
                    cb.invoke(JSONObject().put("code", 0).put("remoteCode", 0))
                }
            }
            return Unit
        }
    }

    @After
    fun tearDown() {
        ScriptedDelegate.handler = null
        FakeRewardModule.seenTypes.clear()
        FakeRewardModule.seenItems.clear()
    }

    private fun scriptedService(handler: (ByteArray, String, Int, Int) -> Pair<Int, ByteArray>): QQPetService {
        ScriptedDelegate.handler = handler
        val cl = object : ClassLoader(OutdoorV2701ServiceAndTimingTest::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == "com.tencent.mobileqq.qqpet.delegate.m") ScriptedDelegate::class.java
                else super.loadClass(name, resolve)
        }
        return QQPetService(QQPetBridge(cl))
    }

    @Test
    fun commandsAndProtoExposeV2701Constants() {
        assertEquals(4L, Proto.OUTDOOR_V2701)
        assertEquals(357L, Proto.REFRESH_TICKET_FAMILY)
        assertEquals(6L, Proto.REFRESH_TICKET_ITEM_ID)

        assertEquals("OidbSvcTrpcTcp.0x975c_1", Commands.STORY_STATUS_V2.name)
        assertEquals(0x975c, Commands.STORY_STATUS_V2.command)
        assertEquals(1, Commands.STORY_STATUS_V2.subCommand)

        assertEquals("OidbSvcTrpcTcp.0x9fc1_0", Commands.STUDY_V2701_CATALOG.name)
        assertEquals(0x9fc1, Commands.STUDY_V2701_CATALOG.command)
        assertEquals(0, Commands.STUDY_V2701_CATALOG.subCommand)

        assertEquals("OidbSvcTrpcTcp.0x9fc2_0", Commands.WORK_V2701_CATALOG.name)
        assertEquals(0x9fc2, Commands.WORK_V2701_CATALOG.command)
        assertEquals(0, Commands.WORK_V2701_CATALOG.subCommand)

        assertEquals(135105, Commands.CODE_ITEM_BUSY)
        assertEquals(133111, Commands.CODE_ITEM_CONFLICT)
        assertEquals(135109, Commands.CODE_BOOST_LIMIT)
        assertEquals(135105, Proto.CODE_ITEM_BUSY)
        assertEquals(133111, Proto.CODE_ITEM_CONFLICT)
        assertEquals(135109, Proto.CODE_BOOST_LIMIT)
    }

    @Test
    fun itemApiUseSupportsBatchCountAndPreservesDefaultOne() {
        val defaultBody = ProtoBuf.parseMessage(
            ItemApi.useBody("pet-1", "6400_10_abc", ItemFamily.WORK, itemId = 2L, traceId = "t0"),
        )
        assertEquals(1L, ProtoBuf.firstVarint(ProtoBuf.sub(defaultBody, 4), 3))

        val batchBody = ProtoBuf.parseMessage(
            ItemApi.useBody("pet-1", "6400_10_abc", 9001L, itemId = 4242L, traceId = "t1", count = 7),
        )
        val f4 = ProtoBuf.sub(batchBody, 4)
        assertEquals(9001L, ProtoBuf.firstVarint(f4, 1))
        assertEquals(4242L, ProtoBuf.firstVarint(f4, 2))
        assertEquals(7L, ProtoBuf.firstVarint(f4, 3))

        val clampedBody = ProtoBuf.parseMessage(
            ItemApi.useBody("pet-1", "6400_10_abc", 9001L, itemId = 4242L, traceId = "t2", count = 0),
        )
        assertEquals(1L, ProtoBuf.firstVarint(ProtoBuf.sub(clampedBody, 4), 3))

        var capturedCount = 0L
        val svc = scriptedService { body, oidbName, _, _ ->
            when (oidbName) {
                Commands.OWN_PROFILE.name -> 0 to pb { msg(1) { str(1, "团子"); str(5, "10001"); str(8, "pet_self") } }
                Commands.ITEM_USE.name -> {
                    capturedCount = ProtoBuf.firstVarint(ProtoBuf.sub(ProtoBuf.parseMessage(body), 4), 3)
                    0 to pb { num(1, 0); str(3, "ok") }
                }
                else -> -1 to ByteArray(0)
            }
        }
        svc.item.use(family = 888001L, storyId = "6400_10_xyz", itemId = 424242L, count = 4)
        assertEquals(4L, capturedCount)
    }

    @Test
    fun rewardAdApiRoutesV2701StudyTo63AndOthersTo60() {
        assertEquals(63, RewardAdApi.TYPE_STUDY_V2701)
        assertEquals(60, RewardAdApi.TYPE_STORY_COIN)

        // 仅 6100_10_* 走 63，绝不误伤旧版 6100_<uuid>
        assertEquals(63, RewardAdApi.storyRewardType("6100_10_24d16f14-3d02-4ff0-811e-b04bbc11e472"))
        assertEquals(60, RewardAdApi.storyRewardType("6100_24d16f14-3d02-4ff0-811e-b04bbc11e472"))
        assertEquals(60, RewardAdApi.storyRewardType("6400_10_216b9146-f46f-439a-9bea-2016cd57d36e"))
        assertEquals(60, RewardAdApi.storyRewardType("6400_216b9146-f46f-439a-9bea-2016cd57d36e"))

        val api = RewardAdApi(
            loader = javaClass.classLoader!!,
            moduleClassName = FakeRewardModule::class.java.name,
            activityProvider = { null },
            mainThreadRunner = { it() },
            backgroundDelayMs = { 0L },
            backgroundActionValue = { 18 },
            retryDelayMs = 0L,
            coldStartWaitMs = 0L,
        )
        val studyRes = api.watchStoryReward("pet-1", "6100_10_abcd-1234", background = true)
        val workRes = api.watchStoryReward("pet-1", "6400_10_efgh-5678", background = true)
        assertTrue(studyRes.ok)
        assertTrue(workRes.ok)
        assertEquals(listOf(63, 60), FakeRewardModule.seenTypes)
        assertTrue(FakeRewardModule.seenItems[0].contains("6100_10_abcd-1234"))
        assertTrue(FakeRewardModule.seenItems[1].contains("6400_10_efgh-5678"))
    }

    @Test
    fun outdoorV2701ApiIsMountedAndDispatchesCatalogRefreshAndStart() {
        val sent = mutableListOf<Pair<String, ByteArray>>()
        val svc = scriptedService { body, oidbName, _, _ ->
            sent.add(oidbName to body)
            when (oidbName) {
                Commands.OWN_PROFILE.name -> 0 to pb { msg(1) { str(1, "团子"); str(5, "10001"); str(8, "pet_self") } }
                Commands.STUDY_V2701_CATALOG.name -> 0 to pb {
                    msg(1) { str(1, "进修学院"); num(6, 4) }
                    msg(10) { str(1, "基础跨栏"); str(3, "primary-g1-01"); msg(10) { str(13, "10分钟") } }
                }
                Commands.WORK_V2701_CATALOG.name -> 0 to pb {
                    str(1, "云朵梦舍"); num(8, 6); num(9, 400); num(21, 1)
                    msg(20) {
                        msg(1) { num(1, 6); msg(8) { msg(2) { num(5, 9) } } }
                        num(7, 357)
                    }
                    msg(10) { str(1, "造梦师"); str(3, "dream-4-01"); num(6, 4); num(7, 2700) }
                }
                Commands.STORY_START.name -> 0 to pb {
                    // 故意省略 f6，验证不丢有效 storyId
                    str(1, "6400_10_216b9146-f46f-439a-9bea-2016cd57d36e")
                    msg(4) { num(1, 51); num(2, 2700); num(3, 2700); num(4, 1_798_259_000L) }
                }
                else -> -1 to ByteArray(0)
            }
        }

        // 1) 学习目录 0x9fc1_0
        val studyCat = svc.outdoorV2701.studyCatalog(stage = 4, grade = 1, forceHighest = true)
        assertEquals("进修学院", studyCat.schoolName)
        assertEquals("primary-g1-01", studyCat.offers.single().eventId)

        // 2) 打工目录只读 0x9fc2_0
        val workCat = svc.outdoorV2701.workCatalog(careerType = 6L, hiredPetId = "pet-friend")
        assertEquals(9L, workCat.refreshTicketCount)
        assertEquals("dream-4-01", workCat.offers.single().eventId)

        // 3) 打工委托用券刷新 0x9fc2_0（验证 f30=1, f31=357, f32=[{1:{1:6},2:1}], f100=4）
        svc.outdoorV2701.refreshWorkOffers(careerType = 6L, useTicket = true, hiredPetId = "pet-friend")
        val refreshReq = ProtoBuf.parseMessage(sent.last().second)
        assertEquals(Commands.WORK_V2701_CATALOG.name, sent.last().first)
        assertEquals(1L, ProtoBuf.firstVarint(refreshReq, 30))
        assertEquals(357L, ProtoBuf.firstVarint(refreshReq, 31))
        val f32 = ProtoBuf.repeated(refreshReq, 32).single()
        assertEquals(6L, ProtoBuf.firstVarint(ProtoBuf.sub(f32, 1), 1))
        assertEquals(1L, ProtoBuf.firstVarint(f32, 2))
        assertEquals(4L, ProtoBuf.firstVarint(refreshReq, 100))

        // 4) v2701 雇佣开工 0x975e_1（验证 hired = uin to petId -> f4={1:petId, 2:uin}, f8=eventId, f100=4）
        val started = svc.outdoorV2701.startEvent(
            scene = Proto.SCENE_WORK,
            eventId = "dream-4-01",
            hired = "1008611" to "pet-friend",
        )
        assertEquals("6400_10_216b9146-f46f-439a-9bea-2016cd57d36e", started.storyId)
        assertEquals(2700L, started.durationSeconds)
        val startReq = ProtoBuf.parseMessage(sent.last().second)
        val f4 = ProtoBuf.sub(startReq, 4)
        assertEquals("pet-friend", ProtoBuf.firstString(f4, 1))
        assertEquals("1008611", ProtoBuf.firstString(f4, 2))
        assertEquals("dream-4-01", ProtoBuf.firstString(startReq, 8))
        assertEquals(4L, ProtoBuf.firstVarint(startReq, 100))

        // 纯函数 body 构造同步校验
        val freeBody = ProtoBuf.parseMessage(OutdoorV2701Api.workCatalogBody("pet-1", 6L, refresh = true, useTicket = false))
        assertEquals(1L, ProtoBuf.firstVarint(freeBody, 30))
        assertEquals(0L, ProtoBuf.firstVarint(freeBody, 31))
        assertTrue(ProtoBuf.repeated(freeBody, 32).isEmpty())
    }

    @Test
    fun redactorScrubsBothLegacyAndV2701StoryIds() {
        val legacy = "6400_216b9146-f46f-439a-9bea-2016cd57d36e"
        val v27Work = "6400_10_216b9146-f46f-439a-9bea-2016cd57d36e"
        val v27Study = "6100_10_24d16f14-3d02-4ff0-811e-b04bbc11e472"

        val out = Redactor.scrub("a=$legacy b=$v27Work c=$v27Study")
        assertFalse(out.contains("216b9146"))
        assertFalse(out.contains("24d16f14"))
        assertTrue(out.contains("a=6400_${Redactor.tag(legacy)}"))
        assertTrue(out.contains("b=6400_10_${Redactor.tag(v27Work)}"))
        assertTrue(out.contains("c=6100_10_${Redactor.tag(v27Study)}"))
        assertNotEquals(Redactor.tag(legacy), Redactor.tag(v27Work))
    }

    @Test
    fun taskClockEndAtRespectsRealEndAtAndDeductedSec() {
        val startSec = 1_798_000_000L
        val nowMs = (startSec + 600L) * 1000L

        // 1) remainingSec == 0 最高优先 → 立刻返回 now
        assertEquals(
            nowMs,
            TaskClock.endAt(startSec, 2700L, nowMs, remainingSec = 0L, deductedSec = 600L, realEndAtSec = startSec + 2100L),
        )
        // 2) realEndAtSec 次高优先（覆盖 startSec + duration - deducted）
        assertEquals(
            (startSec + 2050L) * 1000L,
            TaskClock.endAt(startSec, 2700L, nowMs, remainingSec = 1500L, deductedSec = 600L, realEndAtSec = startSec + 2050L),
        )
        // 3) 无 realEndAtSec 时按 startSec + (durationSec - deductedSec)
        assertEquals(
            (startSec + 2100L) * 1000L,
            TaskClock.endAt(startSec, 2700L, nowMs, remainingSec = 1500L, deductedSec = 600L),
        )
        // 4) deductedSec 超过 durationSec 时不倒退早于 startSec
        assertEquals(
            startSec * 1000L,
            TaskClock.endAt(startSec, 600L, nowMs, remainingSec = 10L, deductedSec = 999L),
        )
        // 5) 兼容旧调用（默认 deductedSec=0, realEndAtSec=0）
        assertEquals((startSec + 2700L) * 1000L, TaskClock.endAt(startSec, 2700L, nowMs))
    }

    @Test
    fun adHistorySweeperRecognizesV2701StoryIdsAndSkipsNonAdScenes() {
        // 打工（旧版 + v2701 _10_）：workOnly=true/false 均入选
        assertTrue(AdHistorySweeper.isEligibleStoryId("6400_216b9146-f46f-439a-9bea-2016cd57d36e", workOnly = true))
        assertTrue(AdHistorySweeper.isEligibleStoryId("6400_10_216b9146-f46f-439a-9bea-2016cd57d36e", workOnly = true))
        assertTrue(AdHistorySweeper.isEligibleStoryId("6400_10_216b9146-f46f-439a-9bea-2016cd57d36e", workOnly = false))

        // v2701 新版学习（6100_10_*）：workOnly=true 时跳过，workOnly=false 时入选（走 rewardType=63）
        assertFalse(AdHistorySweeper.isEligibleStoryId("6100_10_24d16f14-3d02-4ff0-811e-b04bbc11e472", workOnly = true))
        assertTrue(AdHistorySweeper.isEligibleStoryId("6100_10_24d16f14-3d02-4ff0-811e-b04bbc11e472", workOnly = false))

        // 旧版学习（6100_<uuid> 无 _10_）、冒险（6700_*）、PK（6900_*）：无结算广告，一律跳过
        assertFalse(AdHistorySweeper.isEligibleStoryId("6100_24d16f14-3d02-4ff0-811e-b04bbc11e472", workOnly = false))
        assertFalse(AdHistorySweeper.isEligibleStoryId("6700_24d16f14-3d02-4ff0-811e-b04bbc11e472", workOnly = false))
        assertFalse(AdHistorySweeper.isEligibleStoryId("6900_24d16f14-3d02-4ff0-811e-b04bbc11e472", workOnly = false))
        assertFalse(AdHistorySweeper.isEligibleStoryId("", workOnly = false))
    }
}

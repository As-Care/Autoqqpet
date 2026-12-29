package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.Scheduler
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import io.github.juwanhwang.autoqqpet.optimizer.WorkOfferPolicy
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumList
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSummary
import io.github.juwanhwang.autoqqpet.pet.V2701CostItem
import io.github.juwanhwang.autoqqpet.pet.V2701DroppedCard
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701RewardItem
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCollect
import io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer
import io.github.juwanhwang.autoqqpet.pet.parse.OutdoorV2701Parser
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 纪念卡收集模式 & 疲劳后动作（刷纪念卡）全链路单测：
 * 1. `0x9fc2_0` `WorkEventCollect`、`0x9fbf_0` 图鉴总览、`0x9760_1` 结算掉卡解析；
 * 2. `CardCollectPolicy` 三策略排序、午夜窗护栏、4单全齐换池状态机、职业↔图鉴别名映射；
 * 3. `AutoRunner` 独立纪念卡不被疲劳补修抢占、疲劳后刷纪念卡8h前后分流与全齐退回、不指定职业早停巡检、指定职业集齐回调；
 * 4. `SettingKeys`/`RunnerConfig`/`StatusSnapshot`/`FullSnapshot`/`Copy.homeModes` 3+4 布局契约。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardCollectTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        ctx.getSharedPreferences(DailyStore.LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("card_test_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // =========================================================================
    // 1. 协议编码与解析（0x9fc2_0 f17 / 0x9fbf_0 / 0x9760_1 f19）
    // =========================================================================

    @Test
    fun parsesWorkCollectMetadataAndInvertedCanCollectFlag() {
        val raw = pb {
            str(1, "万象宗师")
            num(8, 8)
            num(21, 1) // freeRefreshLeft
            msg(10) {
                // 委托1：f17 明确给出 1/3（f3 里 1 张已解锁、2 张未解锁），canCollect=1，jumpUrl 带 album_id
                str(1, "缝补帆布包")
                str(3, "beggar-1-10")
                num(6, 2)
                num(7, 600)
                msg(10) {
                    str(10, "纪念卡 1/3")
                    msg(17) {
                        num(1, 1)
                        num(2, 3)
                        msg(3) { str(1, "c1"); num(2, 0) } // unlocked
                        msg(3) { str(1, "c2"); num(2, 1) } // locked
                        msg(3) { str(1, "c3"); num(2, 1) } // locked
                        num(4, 1) // canCollect = true
                        str(5, "mqqapi://pet/gallery?album_id=album_beggar_1&tab=2")
                    }
                    msg(30) { num(22, 1) }
                }
            }
            msg(10) {
                // 委托2：f4=0（服务端明确不可再收集，即使 f1 < f2 也应判定为已集齐）
                str(1, "打理小花圃")
                str(3, "beggar-2-45")
                num(6, 3)
                num(7, 2700)
                msg(10) {
                    str(10, "纪念卡 3/3")
                    msg(17) {
                        num(1, 2)
                        num(2, 3)
                        num(4, 0) // canCollect = false -> 已集齐
                        str(5, "mqqapi://pet/gallery?album_id=album_beggar_1")
                    }
                    msg(30) { num(22, 1) }
                }
            }
            msg(10) {
                // 委托3：无 f17，兜底从 progressText "纪念卡 0/3" 解析
                str(1, "修缮百年钟亭")
                str(3, "beggar-3-120")
                num(6, 4)
                num(7, 7200)
                msg(10) {
                    str(10, "纪念卡 0/3")
                    msg(30) { num(22, 1) }
                }
            }
        }

        val cat = OutdoorV2701Parser.workCatalog(raw)
        assertEquals(3, cat.offers.size)
        assertEquals("album_beggar_1", cat.albumId)
        assertEquals(2, cat.uncollectedOfferCount)
        assertTrue(cat.hasCardMetadata)

        val o1 = cat.offers[0]
        assertTrue(o1.needsCardCollect)
        assertFalse(o1.cardCollected)
        assertEquals(1, o1.collect.collectedCount)
        assertEquals(3, o1.collect.maxCount)
        assertEquals(2, o1.cardMissingCount)
        assertEquals("1/3", o1.cardProgressLabel)

        val o2 = cat.offers[1]
        assertTrue(o2.cardCollected)
        assertFalse(o2.needsCardCollect)
        assertEquals(0, o2.cardMissingCount)
        assertEquals("已集齐", o2.cardProgressLabel)

        val o3 = cat.offers[2]
        assertTrue(o3.needsCardCollect)
        assertEquals(0, o3.collect.collectedCount)
        assertEquals(3, o3.collect.maxCount)
        assertEquals(3, o3.cardMissingCount)
    }

    @Test
    fun encodesAndParsesCollectionListAndSettlementDroppedCard() {
        val req = OutdoorV2701Parser.collectionListReqBody("pet-self", V2701Proto.COLLECTION_TAB_JOB)
        val reqMsg = ProtoBuf.parseMessage(req)
        assertEquals("pet-self", ProtoBuf.firstString(reqMsg, 1))
        assertEquals(2L, ProtoBuf.firstVarint(reqMsg, 2))

        val resp = pb {
            msg(1) {
                str(1, "基础职业")
                msg(3) {
                    str(1, "album_beggar")
                    str(2, "小乞丐")
                    num(4, 1)
                    num(6, 12)
                    num(7, 12)
                }
                msg(3) {
                    str(1, "album_dream")
                    str(2, "造梦师")
                    num(4, 1)
                    num(6, 7)
                    num(7, 23) // 非 3 的倍数（含特殊卡）
                }
            }
        }
        val list = OutdoorV2701Parser.collectionList(resp, V2701Proto.COLLECTION_TAB_JOB)
        assertEquals(2, list.albums.size)
        assertEquals(19, list.totalCollected)
        assertEquals(35, list.totalCards)
        val beggar = list.findById("album_beggar")!!
        assertTrue(beggar.isComplete)
        assertEquals(0, beggar.missingCount)
        val dream = list.findById("album_dream")!!
        assertFalse(dream.isComplete)
        assertEquals(16, dream.missingCount)

        // 别名匹配：职业叫「万象宗师」但图鉴叫「小乞丐」，靠 jumpUrl 里的 albumId 精确命中
        val matched = CardCollectPolicy.matchAlbum(
            albumList = list,
            careerType = 8L,
            careerName = "万象宗师",
            catalog = V2701WorkCatalog(
                careerType = 8L,
                careerName = "万象宗师",
                offers = listOf(offer("b1", "缝补帆布包", 600L, 1, 3, albumId = "album_beggar")),
            ),
        )
        assertEquals("album_beggar", matched?.albumId)
        assertEquals("小乞丐", matched?.name)

        // 0x9760_1 结算回包掉落鎏金纪念卡
        val settleWithCard = pb {
            msg(1) {
                str(2, "工作完成")
                msg(19) {
                    num(11, 1) // dropped = true
                    msg(12) {
                        str(1, "card_99")
                        num(2, 2)
                        str(3, "整理占星古卷")
                        num(6, 1103) // 鎏金
                        str(16, "album_dream")
                    }
                }
            }
        }
        val outcome = Parsers.storyOutcome(settleWithCard)
        val dropped = outcome.droppedCard
        assertNotNull(dropped)
        assertEquals("整理占星古卷", dropped!!.name)
        assertEquals("鎏金", dropped.qualityLabel)
        assertEquals("整理占星古卷（鎏金）", dropped.displayText)
        assertEquals("album_dream", dropped.albumId)

        // f11=0（未掉卡）返回 null
        val settleNoCard = pb {
            msg(1) {
                str(2, "工作完成")
                msg(19) { num(11, 0) }
            }
        }
        assertNull(Parsers.storyOutcome(settleNoCard).droppedCard)
    }

    // =========================================================================
    // 2. CardCollectPolicy 策略与换池状态机
    // =========================================================================

    @Test
    fun policyStrategiesRespectShortestMostMissingNetGoldAndMidnightGuard() {
        val oShort2of3 = offer("e1", "10分差1卡", 600L, collected = 2, max = 3, gold = 30)
        val oMid0of3 = offer("e2", "45分差3卡", 2700L, collected = 0, max = 3, gold = 450)
        val oLong1of3 = offer("e3", "120分差2卡", 7200L, collected = 1, max = 3, gold = 2400)
        val oFullHuge = offer("e4", "已齐超高薪", 600L, collected = 3, max = 3, gold = 9999)
        val offers = listOf(oShort2of3, oMid0of3, oLong1of3, oFullHuge)

        // 1) 最短耗时优先：挑 10 分的 e1（忽略已齐的 e4）
        val s1 = CardCollectPolicy.selectBest(
            offers,
            CardCollectPolicy.Config(strategy = CardCollectPolicy.Strategy.SHORTEST),
            CardCollectPolicy.Context(),
        )
        assertTrue(s1.isUncollectedTarget)
        assertEquals("e1", s1.offer?.eventId)

        // 2) 缺卡最多优先：挑 0/3 的 e2
        val s2 = CardCollectPolicy.selectBest(
            offers,
            CardCollectPolicy.Config(strategy = CardCollectPolicy.Strategy.MOST_MISSING),
            CardCollectPolicy.Context(),
        )
        assertTrue(s2.isUncollectedTarget)
        assertEquals("e2", s2.offer?.eventId)

        // 3) 兼顾净时薪：在未集齐委托里 e3 (1200/h) > e2 (600/h) > e1 (180/h)，且绝不挑已齐的 e4
        val s3 = CardCollectPolicy.selectBest(
            offers,
            CardCollectPolicy.Config(strategy = CardCollectPolicy.Strategy.NET_GOLD),
            CardCollectPolicy.Context(),
        )
        assertTrue(s3.isUncollectedTarget)
        assertEquals("e3", s3.offer?.eventId)

        // 4) 午夜护栏：仅剩 30 分钟且未集齐单全是 120 分钟 → 不误判为板面已集齐，降级选可完成的短单
        val onlyLongUncollected = listOf(oLong1of3, oFullHuge)
        val s4 = CardCollectPolicy.selectBest(
            onlyLongUncollected,
            CardCollectPolicy.Config(strategy = CardCollectPolicy.Strategy.SHORTEST),
            CardCollectPolicy.Context(maxDurationSec = 1800L),
        )
        assertFalse(s4.isUncollectedTarget)
        assertFalse("未集齐单被时间窗过滤时不得误判板面全齐", s4.allBoardCollected)
        assertEquals("e4", s4.offer?.eventId)
    }

    @Test
    fun policyAllFourCollectedUsesFreeThenTicketThenRotateFastest() {
        val full45 = offer("f1", "45分已齐", 2700L, collected = 3, max = 3, gold = 300)
        val full10 = offer("f2", "10分已齐", 600L, collected = 3, max = 3, gold = 50)
        val fresh10 = offer("n1", "刷新出新单", 600L, collected = 0, max = 3, gold = 60)

        // A) 有免费刷新 → 消耗 1 次免费刷新命中新单，不碰刷新券
        val initFree = V2701WorkCatalog("云朵梦舍", careerType = 6L, freeRefreshLeft = 1, refreshTicketCount = 10, offers = listOf(full45, full10))
        val refreshedOk = initFree.copy(freeRefreshLeft = 0, offers = listOf(fresh10, full45))
        val callsA = mutableListOf<Boolean>()
        val resA = CardCollectPolicy.runCareerSession(
            initial = initFree,
            cfg = CardCollectPolicy.Config(freeRefreshEnabled = true, ticketRefreshEnabled = true),
            ctx = CardCollectPolicy.Context(),
            refresh = { useTicket ->
                callsA += useTicket
                WorkOfferPolicy.RefreshOutcome.Ok(refreshedOk)
            },
        )
        assertEquals(listOf(false), callsA)
        assertEquals(1, resA.freeRefreshUsed)
        assertEquals(0, resA.ticketRefreshUsed)
        assertTrue(resA.isUncollectedTarget)
        assertEquals("n1", resA.chosen?.eventId)

        // B) 无免费刷新 + 开刷新券（留底5，现有6 → 最多刷1张）但仍全齐 → 停刷并回退选最短 10m 换池
        val initTicket = V2701WorkCatalog("云朵梦舍", careerType = 6L, freeRefreshLeft = 0, refreshTicketCount = 6, offers = listOf(full45, full10))
        val afterOneTicket = initTicket.copy(refreshTicketCount = 5)
        var ticketCalls = 0
        val resB = CardCollectPolicy.runCareerSession(
            initial = initTicket,
            cfg = CardCollectPolicy.Config(freeRefreshEnabled = true, ticketRefreshEnabled = true, ticketReserve = 5, maxTicketsPerRound = 3),
            ctx = CardCollectPolicy.Context(),
            refresh = { useTicket ->
                assertTrue(useTicket)
                ticketCalls++
                WorkOfferPolicy.RefreshOutcome.Ok(afterOneTicket)
            },
        )
        assertEquals(1, ticketCalls)
        assertEquals(1, resB.ticketRefreshUsed)
        assertFalse(resB.isUncollectedTarget)
        assertTrue(resB.action is CardCollectPolicy.StepAction.RotateFastest)
        assertEquals("f2", resB.chosen?.eventId)

        // C) 刷新全关 → 0 刷新，直接挑最短 10m 换池
        var zeroCalls = 0
        val resC = CardCollectPolicy.runCareerSession(
            initial = initFree,
            cfg = CardCollectPolicy.Config(freeRefreshEnabled = false, ticketRefreshEnabled = false),
            ctx = CardCollectPolicy.Context(),
            refresh = { zeroCalls++; WorkOfferPolicy.RefreshOutcome.Ok(refreshedOk) },
        )
        assertEquals(0, zeroCalls)
        assertFalse(resC.isUncollectedTarget)
        assertEquals("f2", resC.chosen?.eventId)
    }

    // =========================================================================
    // 3. AutoRunner 集成测试（独立模式 / 疲劳后刷卡 / 不指定早停 / 集齐自动切回）
    // =========================================================================

    @Test
    fun standaloneCardModeNotPreemptedByFatigueStudyAndFatigueCollectCardsTriggersOnlyAfter8h() {
        val startedEvents = mutableListOf<String>()
        val workCatalogRequests = mutableListOf<Long>()
        val albumResp = pb {
            msg(1) {
                str(1, "基础职业")
                msg(3) { str(1, "alb_1"); str(2, "小乞丐"); num(4, 1); num(6, 12); num(7, 12) } // 已齐
                msg(3) { str(1, "alb_6"); str(2, "造梦师"); num(4, 1); num(6, 7); num(7, 23) } // 未齐
                msg(3) { str(1, "alb_8"); str(2, "画师"); num(4, 1); num(6, 1); num(7, 12) } // 未齐
            }
        }
        val cat1Full = workCatalogPb("万象宗师", 1L, "alb_1", listOf(Triple("b1", "缝补帆布包", true)))
        val cat6Need = workCatalogPb("云朵梦舍", 6L, "alb_6", listOf(Triple("dream-1-10", "占卜失物", false)))

        val svc = createMockService(
            uin = "20001",
            petId = "pet_card",
            startedEvents = startedEvents,
            onCustom = { name, body ->
                when (name) {
                    Commands.COLLECTION_V2701_LIST.name -> albumResp
                    Commands.WORK_V2701_CATALOG.name -> {
                        val ct = ProtoBuf.firstVarint(ProtoBuf.parseMessage(body), 10)
                        workCatalogRequests += ct
                        when (ct) {
                            1L -> cat1Full
                            6L -> cat6Need
                            else -> cat1Full
                        }
                    }
                    else -> ByteArray(0)
                }
            },
        )
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }

        val offer6 = offer("dream-1-10", "占卜失物", 600L, collected = 0, max = 3, gold = 80, albumId = "alb_6")
        val offer1 = offer("b1", "缝补帆布包", 600L, collected = 3, max = 3, gold = 80, albumId = "alb_1")
        val snapTired = Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 500,
            courses = emptyList(),
            jobs = listOf(offer1.toJobInfo(1L), offer6.toJobInfo(6L)),
            biscuits = 10, soap = 10,
            studyWorkTired = true,
            v2701WorkCatalogs = mapOf(
                1L to V2701WorkCatalog("万象宗师", careerType = 1L, offers = listOf(offer1)),
                6L to V2701WorkCatalog("云朵梦舍", careerType = 6L, offers = listOf(offer6)),
            ),
        )

        // 1) 手动【纪念卡】模式即使同时配置了 fatigueAction="study_unfinished" 且已满 8h，也绝不被疲劳补修抢占
        val cfgStandalone = RunnerConfig(
            cardMode = true,
            cardCareer = 0L,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_STUDY_UNFINISHED,
            pkOn = false, sparkOn = false, sparkTonightOn = false, coinBagOn = false,
            encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )
        assertFalse("手动纪念卡模式应屏蔽 fatigueStudyUnfinishedOn", cfgStandalone.fatigueStudyUnfinishedOn)
        val view1 = RunnerView().apply { v2701Enabled = true }
        val runner1 = AutoRunner(svc, DailyStore(ctx), null, null, sched, cfgStandalone, {}, Alerts(), view1)
        assertNull("手动纪念卡模式中 tryRunFatiguePostAction 必须返回 null", runner1.tryRunFatiguePostAction(snapTired, minuteOfDayOverride = 600))
        val res1 = runner1.runCardCollectTick(snapTired, minuteOfDayOverride = 600)
        assertEquals("started:work:占卜失物", res1)
        assertEquals(listOf("dream-1-10"), startedEvents)
        assertEquals("collecting", view1.cardSnapshot?.phase)
        assertEquals(6L, view1.cardSnapshot?.activeCareerType)

        // 2) 疲劳后动作 = collect_cards：未满 8h 不触发；满 8h 后自动接管刷纪念卡
        startedEvents.clear()
        val daily2 = DailyStore(ctx).also { it.clearPending() }
        val cfgFatigueCard = RunnerConfig(
            presetMode = true,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_COLLECT_CARDS,
            cardCareer = 0L,
            pkOn = false, sparkOn = false, sparkTonightOn = false, coinBagOn = false,
            encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )
        assertTrue(cfgFatigueCard.fatigueCollectCardsOn)
        val view2 = RunnerView().apply { v2701Enabled = true }
        val runner2 = AutoRunner(svc, daily2, null, null, sched, cfgFatigueCard, {}, Alerts(), view2)
        val snapFresh = snapTired.copy(fatigueMin = 120, studyWorkTired = false)
        assertNull("未疲劳前不得触发疲劳刷纪念卡", runner2.tryRunFatiguePostAction(snapFresh, minuteOfDayOverride = 600))
        val res2 = runner2.tryRunFatiguePostAction(snapTired, minuteOfDayOverride = 600)
        assertEquals("started:work:占卜失物", res2)
        assertEquals(listOf("dream-1-10"), startedEvents)
    }

    @Test
    fun specifiedCareerCompletionTriggersOnCardDoneAndFatigueFallsBackWhenComplete() {
        val startedEvents = mutableListOf<String>()
        val albumDoneResp = pb {
            msg(1) {
                str(1, "基础职业")
                msg(3) { str(1, "alb_done"); str(2, "小乞丐"); num(4, 1); num(6, 12); num(7, 12) }
            }
        }
        val svc = createMockService(
            uin = "20002",
            petId = "pet_done",
            startedEvents = startedEvents,
            onCustom = { name, _ ->
                if (name == Commands.COLLECTION_V2701_LIST.name) albumDoneResp else ByteArray(0)
            },
        )
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val offerDone = offer("b1", "缝补帆布包", 600L, collected = 3, max = 3, gold = 80, albumId = "alb_done")
        val snapDone = Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 500,
            courses = emptyList(), jobs = listOf(offerDone.toJobInfo(8L)),
            biscuits = 10, soap = 10, studyWorkTired = true,
            v2701WorkCatalogs = mapOf(8L to V2701WorkCatalog("万象宗师", careerType = 8L, offers = listOf(offerDone))),
        )

        // 1) 独立纪念卡模式：目标职业 100% 集齐 → 回调 onCardDone 切回原模式 (preset)
        var switchedTo = ""
        val cfgCard = RunnerConfig(
            cardMode = true,
            cardCareer = 8L,
            cardAfterDone = "prev",
            cardPrevMode = "preset",
        )
        val view = RunnerView().apply { v2701Enabled = true }
        val runner = AutoRunner(
            svc, DailyStore(ctx), null, null, sched, cfgCard, {}, Alerts(), view,
            modeEpoch = 42L,
            onCardDone = { target, epoch, _ ->
                assertEquals(42L, epoch)
                switchedTo = target
                true
            },
        )
        val res = runner.runCardCollectTick(snapDone, minuteOfDayOverride = 600)
        assertEquals("card-switched:preset", res)
        assertEquals("preset", switchedTo)
        assertEquals("done", view.cardSnapshot?.phase)
        assertTrue("集齐时不得再开新工", startedEvents.isEmpty())

        // 2) 疲劳后刷纪念卡模式：目标已 100% 集齐 → 返回 null 无缝退回原模式
        val cfgFatigue = RunnerConfig(
            presetMode = true,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_COLLECT_CARDS,
            cardCareer = 8L,
        )
        val runnerF = AutoRunner(svc, DailyStore(ctx), null, null, sched, cfgFatigue, {}, Alerts(), RunnerView().apply { v2701Enabled = true })
        assertNull(runnerF.tryRunFatiguePostAction(snapDone, minuteOfDayOverride = 600))
    }

    // =========================================================================
    // 4. SettingKeys / RunnerConfig / StatusSnapshot / FullSnapshot / Copy 3+4 契约
    // =========================================================================

    @Test
    fun settingsSnapshotAndHomeModesThreePlusFourContractRoundTrip() {
        // 1) 主页 3+4 布局：共 7 挡，前 3 个（最优排班/最优调度/开职业）+ 后 4 个（冲榜/只冒险/排班/纪念卡）
        assertEquals(
            listOf("preset", "auto", "career", "rank", "only", "custom", "card"),
            Copy.homeModes.map { it.key },
        )
        assertEquals("纪念卡", Copy.homeModes.last().label)

        // 2) SettingKeys & RunnerConfig 往返
        val sp = ctx.getSharedPreferences("card_test_prefs", Context.MODE_PRIVATE)
        sp.edit()
            .putString(SettingKeys.ADV_MODE.key, "card")
            .putLong(SettingKeys.CARD_CAREER.key, 6L)
            .putString(SettingKeys.CARD_STRATEGY.key, "most_missing")
            .putBoolean(SettingKeys.CARD_FREE_REFRESH.key, false)
            .putBoolean(SettingKeys.CARD_TICKET_REFRESH.key, true)
            .putString(SettingKeys.CARD_AFTER_DONE.key, "preset")
            .putString(SettingKeys.CARD_PREV_MODE.key, "auto")
            .putString(SettingKeys.FATIGUE_ACTION.key, "collect_cards")
            .commit()
        val cfg = RunnerConfig.fromPrefs(sp)
        assertTrue(cfg.cardMode)
        assertEquals("card", cfg.mode)
        assertEquals(6L, cfg.cardCareer)
        assertEquals("most_missing", cfg.cardStrategy)
        assertEquals(CardCollectPolicy.Strategy.MOST_MISSING, cfg.cardCollectConfig.strategy)
        assertFalse(cfg.cardFreeRefresh)
        assertTrue(cfg.cardTicketRefresh)
        assertEquals("preset", cfg.cardAfterDone)
        assertEquals("auto", cfg.cardPrevMode)
        assertFalse("独立纪念卡模式时 fatigueCollectCardsOn 应为 false（直接走独立模式）", cfg.fatigueCollectCardsOn)

        // 3) StatusSnapshot.buildCardJson -> FullSnapshot.parse 往返
        val daily = DailyStore(ctx)
        daily.noteCardDrop("缝补帆布包（鎏金）", atMs = 1_798_500_000_000L)
        val view = RunnerView().apply {
            noteCardDrop(V2701DroppedCard("alb_6", "c1", "缝补帆布包", 1103), nowMs = 1_798_500_000_000L)
            cardSnapshot = CardCollectPolicy.CardProgressSnapshot(
                at = 1_798_500_001_000L,
                targetCareerType = 6L,
                activeCareerType = 6L,
                activeCareerName = "云朵梦舍",
                activeAlbumName = "造梦师",
                phase = "collecting",
                reason = "选未集齐「占卜失物」（0/3）",
                albumCollected = 7,
                albumTotal = 23,
                totalCollected = 19,
                totalCards = 35,
                todayDrops = 1,
                lastDropText = "缝补帆布包（鎏金）",
                offers = listOf(CardCollectPolicy.OfferCardBrief("占卜失物", 10, 0, 3, false)),
                careers = listOf(CardCollectPolicy.CareerCardProgress(6L, "云朵梦舍", "alb_6", "造梦师", 7, 23, 1, 4)),
            )
        }
        val cardJson = StatusSnapshot.buildCardJson(cfg, view, daily, now = 1_798_500_002_000L)
        assertNotNull(cardJson)
        val fullRaw = org.json.JSONObject()
            .put("v", StatusSnapshot.VERSION)
            .put("at", 1_798_500_002_000L)
            .put("card", cardJson)
            .toString()
        val parsed = FullSnapshot.parse(fullRaw)
        assertNotNull(parsed?.card)
        val cs = parsed!!.card!!
        assertEquals(6L, cs.targetCareer)
        assertEquals("云朵梦舍", cs.activeCareerName)
        assertEquals("造梦师", cs.activeAlbumName)
        assertEquals(7, cs.albumCollected)
        assertEquals(23, cs.albumTotal)
        assertEquals(1, cs.todayDrops)
        assertEquals("缝补帆布包（鎏金）", cs.lastDropText)
        assertEquals(1, cs.offers.size)
        assertEquals("占卜失物", cs.offers.single().name)
        assertEquals(1, cs.careers.size)
        assertEquals("云朵梦舍（造梦师）", cs.careers.single().displayTitle)
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun offer(
        id: String,
        name: String,
        durSec: Long,
        collected: Int,
        max: Int,
        gold: Long = 100L,
        albumId: String = "alb_default",
    ): V2701WorkOffer = V2701WorkOffer(
        eventId = id,
        name = name,
        quality = 2,
        durationText = "${durSec / 60}分钟",
        durationSec = durSec,
        costs = listOf(V2701CostItem("体力", 5), V2701CostItem("清洁", 2)),
        rewards = listOf(
            V2701RewardItem("gold", "金币", gold, rewardType = 1),
            V2701RewardItem("work_credit", "工分", 10),
        ),
        collect = V2701WorkCollect(
            collectedCount = collected,
            maxCount = max,
            canCollect = collected < max,
            jumpUrl = "mqqapi://pet/gallery?album_id=$albumId",
            present = true,
        ),
    )

    private fun workCatalogPb(
        careerName: String,
        careerType: Long,
        albumId: String,
        items: List<Triple<String, String, Boolean>>,
    ): ByteArray = pb {
        str(1, careerName)
        num(8, careerType)
        num(21, 1)
        for ((eid, nm, full) in items) {
            msg(10) {
                str(1, nm)
                str(3, eid)
                num(6, 2)
                num(7, 600)
                msg(10) {
                    msg(17) {
                        num(1, if (full) 3 else 0)
                        num(2, 3)
                        num(4, if (full) 0 else 1)
                        str(5, "mqqapi://pet/gallery?album_id=$albumId")
                    }
                    msg(30) { num(22, 1) }
                }
            }
        }
    }

    private fun createMockService(
        uin: String,
        petId: String,
        startedEvents: MutableList<String>,
        onCustom: (String, ByteArray) -> ByteArray = { _, _ -> ByteArray(0) },
    ): QQPetService {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = uin
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, uin); str(8, petId) } }, null)
                Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0); num(30, 4) }; msg(101) { num(1, 4) } }, null)
                Commands.STORY_START.name -> {
                    val eid = ProtoBuf.firstString(ProtoBuf.parseMessage(body), 8)
                    startedEvents += eid
                    cb.onResult(0, pb {
                        str(1, "6400_10_card_${startedEvents.size}")
                        msg(4) { num(1, 51); num(2, 600); num(3, 600); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, onCustom(name, body), null)
            }
        }
        return QQPetService(QQPetBridge(loader)).also { it.ensurePetId() }
    }
}

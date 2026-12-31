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
import io.github.juwanhwang.autoqqpet.pet.AdventureInfo
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.JobInfo
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.QQPetService
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumDetail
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
    fun parsesWorkCollectRealSmaliWireFormat() {
        val raw = pb {
            str(1, "妙笔丹青")
            num(8, 1)
            num(9, 400)
            num(21, 1) // freeRefreshLeft
            msg(10) {
                // 委托1：真机 0/3（u2.f2 全 0、s2.f4 = 0）→ 必须识别为 0/3 未集齐（绝不能反转成 3/3 已齐）
                str(1, "美术赛出题")
                str(3, "painter-4-10")
                num(6, 2)
                num(7, 600)
                msg(10) {
                    msg(17) {
                        num(1, 0)
                        num(2, 3)
                        msg(3) { str(1, "c1"); num(2, 0) } // 未获得
                        msg(3) { str(1, "c2"); num(2, 0) } // 未获得
                        msg(3) { str(1, "c3"); num(2, 0) } // 未获得
                        num(4, 0) // serverCollected = false
                        str(5, "mqqapi://pet/gallery?album_id=rank_painter_400&tab=2")
                    }
                    msg(30) { num(22, 1) }
                }
            }
            msg(10) {
                // 委托2：真机 1/3（u2.f2 = [0, 1, 0]，s2.f4 = 0）→ 必须识别为 1/3 未集齐
                str(1, "美术学院授课")
                str(3, "painter-4-45")
                num(6, 3)
                num(7, 2700)
                msg(10) {
                    msg(17) {
                        num(1, 1)
                        num(2, 3)
                        msg(3) { str(1, "c4"); num(2, 0) } // 未获得
                        msg(3) { str(1, "c5"); num(2, 1) } // 已获得（珍藏）
                        msg(3) { str(1, "c6"); num(2, 0) } // 未获得
                        num(4, 0) // serverCollected = false
                        str(5, "mqqapi://pet/gallery?album_id=rank_painter_400")
                    }
                    msg(30) { num(22, 1) }
                }
            }
            msg(10) {
                // 委托3：真机 3/3 已集齐（u2.f2 全 1，s2.f4 = 1）→ 必须识别为已集齐（绝不能反转成 0/3 死循环）
                str(1, "削素描铅笔")
                str(3, "painter-1-10")
                num(6, 2)
                num(7, 600)
                msg(10) {
                    msg(17) {
                        num(1, 3)
                        num(2, 3)
                        msg(3) { str(1, "c7"); num(2, 1) }
                        msg(3) { str(1, "c8"); num(2, 1) }
                        msg(3) { str(1, "c9"); num(2, 1) }
                        num(4, 1) // serverCollected = true -> 已集齐
                        str(5, "mqqapi://pet/gallery?album_id=rank_painter_100")
                    }
                    msg(30) { num(22, 1) }
                }
            }
            msg(10) {
                // 委托4：s2.f4 = 1（服务端显式标记已集齐，即使 f1 < f2 也认定已集齐）
                str(1, "打理小花圃")
                str(3, "beggar-2-45")
                num(6, 3)
                num(7, 2700)
                msg(10) {
                    msg(17) {
                        num(1, 2)
                        num(2, 3)
                        num(4, 1) // serverCollected = true -> 已集齐
                        str(5, "mqqapi://pet/gallery?album_id=rank_wanderer_100")
                    }
                    msg(30) { num(22, 1) }
                }
            }
            msg(10) {
                // 委托5：无 f17，兜底从 progressText "纪念卡 0/3" 解析
                str(1, "修缮百年钟亭")
                str(3, "beggar-3-120")
                num(6, 4)
                num(7, 7200)
                msg(10) {
                    str(10, "纪念卡 0/3")
                    msg(30) { num(22, 1) }
                }
            }
            msg(10) {
                // 委托6：完全无纪念卡字段时 hasCards=false 且不可误标为 cardCollected=true（已齐）
                str(1, "普通杂活")
                str(3, "plain-1-10")
                num(6, 2)
                num(7, 600)
                msg(10) {
                    msg(30) { num(22, 1) }
                }
            }
        }

        val cat = OutdoorV2701Parser.workCatalog(raw)
        assertEquals(6, cat.offers.size)
        assertEquals("rank_painter_400", cat.albumId)
        assertEquals(3, cat.uncollectedOfferCount)
        assertTrue(cat.hasCardMetadata)

        val o1 = cat.offers[0]
        assertTrue(o1.needsCardCollect)
        assertFalse(o1.cardCollected)
        assertEquals(0, o1.collect.collectedCount)
        assertEquals(3, o1.collect.maxCount)
        assertEquals(3, o1.cardMissingCount)
        assertEquals("0/3", o1.cardProgressLabel)

        val o2 = cat.offers[1]
        assertTrue(o2.needsCardCollect)
        assertFalse(o2.cardCollected)
        assertEquals(1, o2.collect.collectedCount)
        assertEquals(3, o2.collect.maxCount)
        assertEquals(2, o2.cardMissingCount)
        assertEquals("1/3", o2.cardProgressLabel)

        val o3 = cat.offers[2]
        assertTrue(o3.cardCollected)
        assertFalse(o3.needsCardCollect)
        assertEquals(3, o3.collect.collectedCount)
        assertEquals(0, o3.cardMissingCount)
        assertEquals("已集齐", o3.cardProgressLabel)

        val o4 = cat.offers[3]
        assertTrue(o4.cardCollected)
        assertFalse(o4.needsCardCollect)
        assertEquals("已集齐", o4.cardProgressLabel)

        val o5 = cat.offers[4]
        assertTrue(o5.needsCardCollect)
        assertEquals(0, o5.collect.collectedCount)
        assertEquals(3, o5.collect.maxCount)
        assertEquals("0/3", o5.cardProgressLabel)

        val o6 = cat.offers[5]
        assertFalse(o6.collect.hasCards)
        assertFalse(o6.cardCollected)
        assertFalse(o6.needsCardCollect)
        assertEquals("", o6.cardProgressLabel)
    }

    @Test
    fun encodesAndParsesCollectionListDetailAndSettlementDroppedCard() {
        val req = OutdoorV2701Parser.collectionListReqBody("pet-self", V2701Proto.COLLECTION_TAB_JOB)
        val reqMsg = ProtoBuf.parseMessage(req)
        assertEquals("pet-self", ProtoBuf.firstString(reqMsg, 1))
        assertEquals(2L, ProtoBuf.firstVarint(reqMsg, 2))

        val detailReq = OutdoorV2701Parser.collectionDetailReqBody("pet-self", "rank_painter_300")
        val detailReqMsg = ProtoBuf.parseMessage(detailReq)
        assertEquals("pet-self", ProtoBuf.firstString(detailReqMsg, 1))
        assertEquals("rank_painter_300", ProtoBuf.firstString(detailReqMsg, 2))

        val resp = pb {
            msg(1) {
                str(1, "基础职业")
                num(2, 1)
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
                    num(7, 23)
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

        // 0x9fc0_0 详情：调色师 19 组共 57 张卡，其中「画小说封面」1 张 + 「画水墨屏风」2 张 = 3 张已解锁（非 2 组）
        val detailResp = albumDetailPb(
            title = "调色师",
            rawCollected = 2,
            rawTotal = 19,
            groupUnlockedCounts = listOf(1, 2) + List(17) { 0 },
        )
        val detail = OutdoorV2701Parser.collectionDetail(detailResp, "rank_painter_300")!!
        assertEquals("rank_painter_300", detail.albumId)
        assertEquals("调色师", detail.title)
        assertEquals(19, detail.groupCount)
        assertEquals(2, detail.collectedGroups)
        assertEquals(3, detail.collectedCards)
        assertEquals(57, detail.totalCards)
        assertFalse(detail.isComplete)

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

    @Test
    fun aggregatesPainterMultiTierFiveOf195GuardsPartialGroupCompletionAndComputesAllCareerTotal() {
        val albumList = V2701AlbumList(
            tab = V2701Proto.COLLECTION_TAB_JOB,
            albums = listOf(
                V2701AlbumSummary("rank_painter_100", "涂鸦小徒", unlocked = true, collectedCount = 0, totalCount = 8, sectionName = "画师"),
                V2701AlbumSummary("rank_painter_200", "素描画手", unlocked = true, collectedCount = 1, totalCount = 15, sectionName = "画师"),
                V2701AlbumSummary("rank_painter_300", "调色师", unlocked = true, collectedCount = 2, totalCount = 19, sectionName = "画师"),
                V2701AlbumSummary("rank_painter_400", "妙笔丹青", unlocked = true, collectedCount = 1, totalCount = 23, sectionName = "画师"),
                V2701AlbumSummary("rank_detective_100", "见习侦探", unlocked = true, collectedCount = 0, totalCount = 8, sectionName = "侦探"),
                V2701AlbumSummary("rank_detective_200", "现场勘查员", unlocked = false, collectedCount = 0, totalCount = 15, sectionName = "侦探"),
                V2701AlbumSummary("rank_detective_300", "推理专家", unlocked = false, collectedCount = 0, totalCount = 19, sectionName = "侦探"),
                V2701AlbumSummary("rank_detective_400", "名侦探", unlocked = false, collectedCount = 0, totalCount = 23, sectionName = "侦探"),
                V2701AlbumSummary("rank_wanderer_100", "小乞丐", unlocked = true, collectedCount = 12, totalCount = 12, sectionName = "流浪者"),
            ),
        )
        val details = mapOf(
            "rank_painter_200" to V2701AlbumDetail("rank_painter_200", collectedCards = 1, totalCards = 45, groupCount = 15, collectedGroups = 1),
            "rank_painter_300" to V2701AlbumDetail("rank_painter_300", collectedCards = 3, totalCards = 57, groupCount = 19, collectedGroups = 2),
            "rank_painter_400" to V2701AlbumDetail("rank_painter_400", collectedCards = 1, totalCards = 69, groupCount = 23, collectedGroups = 1),
            // 12/12 组但每组只亮了 1/3 张（共 12/36 张），绝不能误判已集齐！
            "rank_wanderer_100" to V2701AlbumDetail("rank_wanderer_100", collectedCards = 12, totalCards = 36, groupCount = 12, collectedGroups = 12),
        )

        // 1) 画师 L400（妙笔丹青）：可获得 <=400 全部 4 阶 = 0/24 + 1/45 + 3/57 + 1/69 = 5/195
        val painterL400 = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 1L,
            majorCareerName = "画师",
            careerLevel = 400,
            knownAlbumIds = mapOf(1L to "rank_painter_400"),
            albumDetails = details,
        )
        assertEquals(5, painterL400.collected)
        assertEquals(195, painterL400.total)
        assertEquals(65, painterL400.totalGroups)
        assertTrue(painterL400.exact)
        assertFalse(painterL400.isComplete)
        assertEquals("画师", CardCollectPolicy.resolveMajorCareerName(1L, sectionName = painterL400.sectionName, tierName = "妙笔丹青", careerLevel = 400))

        // 2) 画师 L200（素描画手）：仅计 <=200 两阶（涂鸦小徒 24 + 素描画手 45 = 69 张）
        val painterL200 = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 1L,
            majorCareerName = "画师",
            careerLevel = 200,
            albumDetails = details,
        )
        assertEquals(1, painterL200.collected)
        assertEquals(69, painterL200.total)

        // 3) 侦探 L100（仅 100 阶已解锁）：仅计 100 阶 0/24
        val detectiveL100 = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 2L,
            majorCareerName = "侦探",
            careerLevel = 100,
            albumDetails = details,
        )
        assertEquals(0, detectiveL100.collected)
        assertEquals(24, detectiveL100.total)

        // 4) 防误判集齐：小乞丐 12/12 组但仅 12/36 张卡 → isComplete 必须为 false；缺少 0x9fc0_0 详情也必须为 false；仅 36/36 才 true
        val wandererPartial = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 8L,
            majorCareerName = "小乞丐",
            careerLevel = 100,
            knownAlbumIds = mapOf(8L to "rank_wanderer_100"),
            albumDetails = details,
        )
        assertEquals(12, wandererPartial.collected)
        assertEquals(36, wandererPartial.total)
        assertFalse("12/12 组但每组仅 1/3 张卡绝不得误判集齐", wandererPartial.isComplete)

        val wandererNoDetail = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 8L,
            majorCareerName = "小乞丐",
            careerLevel = 100,
            knownAlbumIds = mapOf(8L to "rank_wanderer_100"),
            albumDetails = emptyMap(),
        )
        assertFalse("未拿到 0x9fc0_0 单卡详情时不得仅凭 12/12 组数误判集齐", wandererNoDetail.isComplete)

        val wandererFull = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 8L,
            majorCareerName = "小乞丐",
            careerLevel = 100,
            knownAlbumIds = mapOf(8L to "rank_wanderer_100"),
            albumDetails = mapOf(
                "rank_wanderer_100" to V2701AlbumDetail("rank_wanderer_100", collectedCards = 36, totalCards = 36, groupCount = 12, collectedGroups = 12),
            ),
        )
        assertTrue(wandererFull.isComplete)

        // 5) 全职业图鉴总计（画师 5/195 + 侦探 0/195 + 小乞丐 12/36 = 17/426，142 组）
        val all = CardCollectPolicy.aggregateAllCareers(albumList, details)
        assertEquals(17, all.collected)
        assertEquals(426, all.total)
        assertEquals(142, all.totalGroups)
        assertTrue(all.exact)
    }

    @Test
    fun refreshCardPreviewShowsMajorCareerNameFiveOf195AllCareerTotalAndSkipsEmptyDetailRpc() {
        val detailRequestedIds = mutableListOf<String>()
        val albumListResp = pb {
            msg(1) {
                str(1, "画师"); num(2, 1)
                msg(3) { str(1, "rank_painter_100"); str(2, "涂鸦小徒"); num(4, 1); num(6, 0); num(7, 8) }
                msg(3) { str(1, "rank_painter_200"); str(2, "素描画手"); num(4, 1); num(6, 1); num(7, 15) }
                msg(3) { str(1, "rank_painter_300"); str(2, "调色师"); num(4, 1); num(6, 2); num(7, 19) }
                msg(3) { str(1, "rank_painter_400"); str(2, "妙笔丹青"); num(4, 1); num(6, 1); num(7, 23) }
            }
            msg(1) {
                str(1, "侦探"); num(2, 2)
                msg(3) { str(1, "rank_detective_100"); str(2, "见习侦探"); num(4, 1); num(6, 0); num(7, 8) }
                msg(3) { str(1, "rank_detective_200"); str(2, "现场勘查员"); num(4, 0); num(6, 0); num(7, 15) }
                msg(3) { str(1, "rank_detective_300"); str(2, "推理专家"); num(4, 0); num(6, 0); num(7, 19) }
                msg(3) { str(1, "rank_detective_400"); str(2, "名侦探"); num(4, 0); num(6, 0); num(7, 23) }
            }
            msg(1) {
                str(1, "小乞丐"); num(2, 8)
                msg(3) { str(1, "rank_wanderer_100"); str(2, "小乞丐"); num(4, 1); num(6, 1); num(7, 12) }
            }
        }
        val painterCatalogResp = pb {
            str(1, "妙笔丹青")
            num(8, 1)
            num(9, 400)
            num(21, 1)
            fun addOffer(eid: String, name: String, dur: Long, unlockedCount: Int) {
                msg(10) {
                    str(1, name)
                    str(3, eid)
                    num(6, 2)
                    num(7, dur)
                    msg(10) {
                        msg(17) {
                            num(1, unlockedCount)
                            num(2, 3)
                            for (i in 0 until 3) {
                                msg(3) { str(1, "${eid}_c$i"); num(2, if (i < unlockedCount) 1 else 0) }
                            }
                            num(4, if (unlockedCount >= 3) 1 else 0)
                            str(5, "mqqapi://pet/gallery?album_id=rank_painter_400&tab=2")
                        }
                        msg(30) { num(22, 1) }
                    }
                }
            }
            addOffer("p-1", "美术赛出题", 600L, 0)
            addOffer("p-2", "美术学院授课", 2700L, 1)
            addOffer("p-3", "指导画廊策展", 7200L, 0)
            addOffer("p-4", "美术馆布展", 14400L, 0)
        }
        val svc = createMockService(
            uin = "20003",
            petId = "pet_painter",
            startedEvents = mutableListOf(),
            onCustom = { name, body ->
                when (name) {
                    Commands.COLLECTION_V2701_LIST.name -> albumListResp
                    Commands.WORK_V2701_CATALOG.name -> painterCatalogResp
                    Commands.COLLECTION_V2701_DETAIL.name -> {
                        val aid = ProtoBuf.firstString(ProtoBuf.parseMessage(body), 2)
                        detailRequestedIds += aid
                        when (aid) {
                            "rank_painter_200" -> albumDetailPb("素描画手", 1, 15, listOf(1) + List(14) { 0 })
                            "rank_painter_300" -> albumDetailPb("调色师", 2, 19, listOf(1, 2) + List(17) { 0 })
                            "rank_painter_400" -> albumDetailPb("妙笔丹青", 1, 23, listOf(1) + List(22) { 0 })
                            "rank_wanderer_100" -> albumDetailPb("小乞丐", 1, 12, listOf(2) + List(11) { 0 })
                            else -> ByteArray(0)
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
        val view = RunnerView().apply { v2701Enabled = true }
        val runner = AutoRunner(
            svc, DailyStore(ctx), null, null, sched,
            RunnerConfig(cardMode = true, cardCareer = 1L),
            {}, Alerts(), view,
        )
        assertTrue(runner.refreshCardPreviewNow(forceFetch = true))

        // 0 收集的涂鸦小徒与全部侦探子册不发 0x9fc0_0 请求
        assertEquals(
            setOf("rank_painter_200", "rank_painter_300", "rank_painter_400", "rank_wanderer_100"),
            detailRequestedIds.toSet(),
        )
        val snap = view.cardSnapshot!!
        assertEquals("画师", snap.activeCareerName)
        assertEquals("", snap.activeAlbumName)
        assertEquals("collecting", snap.phase)
        assertEquals(5, snap.albumCollected)
        assertEquals(195, snap.albumTotal)
        assertEquals(7, snap.totalCollected)
        assertEquals(426, snap.totalCards)
        assertEquals(142, snap.totalGroups)
        assertEquals(4, snap.offers.size)
        assertTrue("4 项委托进度应均为未集齐", snap.offers.none { it.isCollected })
        assertEquals(listOf(0, 1, 0, 0), snap.offers.map { it.collected })
        val painterChip = snap.careers.first { it.careerType == 1L }
        assertEquals("画师", painterChip.displayTitle)
        assertEquals(5, painterChip.collected)
        assertEquals(195, painterChip.total)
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
                    Commands.COLLECTION_V2701_DETAIL.name -> {
                        when (ProtoBuf.firstString(ProtoBuf.parseMessage(body), 2)) {
                            "alb_1" -> albumDetailPb("小乞丐", 12, 12, List(12) { 3 })
                            "alb_6" -> albumDetailPb("造梦师", 7, 23, List(7) { 1 } + List(16) { 0 })
                            else -> ByteArray(0)
                        }
                    }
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
            onCustom = { name, body ->
                when (name) {
                    Commands.COLLECTION_V2701_LIST.name -> albumDoneResp
                    Commands.COLLECTION_V2701_DETAIL.name -> {
                        if (ProtoBuf.firstString(ProtoBuf.parseMessage(body), 2) == "alb_done") {
                            albumDetailPb("小乞丐", 12, 12, List(12) { 3 })
                        } else ByteArray(0)
                    }
                    else -> ByteArray(0)
                }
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
        // 1) 主页 3+4 布局：共 7 挡，前 3 个（最优排班/最优调度/开职业）+ 后 4 个（冲榜/只冒险/排班/纪念册）
        assertEquals(
            listOf("preset", "auto", "career", "rank", "only", "custom", "card"),
            Copy.homeModes.map { it.key },
        )
        assertEquals("纪念册", Copy.homeModes.last().label)
        assertEquals(listOf("work", "study", "both"), Copy.cardTracks.map { it.key })

        // 2) SettingKeys & RunnerConfig 往返
        val sp = ctx.getSharedPreferences("card_test_prefs", Context.MODE_PRIVATE)
        sp.edit()
            .putString(SettingKeys.ADV_MODE.key, "card")
            .putString(SettingKeys.CARD_TRACK.key, "both")
            .putLong(SettingKeys.CARD_CAREER.key, 6L)
            .putInt(SettingKeys.CARD_SCHOOL_STAGE.key, 3)
            .putInt(SettingKeys.CARD_SCHOOL_GRADE.key, 2)
            .putString(SettingKeys.CARD_STUDY_ATTR.key, "智力")
            .putBoolean(SettingKeys.CARD_STUDY_GRADUATE_ON.key, false)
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
        assertEquals("both", cfg.cardTrack)
        assertEquals(CardCollectPolicy.Track.BOTH, cfg.cardCollectConfig.track)
        assertEquals(6L, cfg.cardCareer)
        assertEquals(3, cfg.cardSchoolStage)
        assertEquals(2, cfg.cardSchoolGrade)
        assertEquals(2, cfg.cardCollectConfig.targetSchoolGrade)
        assertEquals("智力", cfg.cardStudyAttr)
        assertFalse(cfg.cardStudyGraduateOn)
        assertEquals("most_missing", cfg.cardStrategy)
        assertEquals(CardCollectPolicy.Strategy.MOST_MISSING, cfg.cardCollectConfig.strategy)
        assertFalse(cfg.cardFreeRefresh)
        assertTrue(cfg.cardTicketRefresh)
        assertEquals("preset", cfg.cardAfterDone)
        assertEquals("auto", cfg.cardPrevMode)
        assertFalse("独立纪念册模式时 fatigueCollectCardsOn 应为 false（直接走独立模式）", cfg.fatigueCollectCardsOn)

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
                careers = listOf(CardCollectPolicy.CareerCardProgress(6L, "梦境旅人", "alb_6", "", 7, 195, 1, 4)),
                totalGroups = 140,
                track = "both",
                targetSchoolStage = 3,
                targetSchoolGrade = 2,
                activeSchoolStage = 3,
                activeSchoolGrade = 2,
                activeSchoolName = "高级学园",
                activeGradeName = "二年级",
                studyAlbumCollected = 14,
                studyAlbumTotal = 18,
                studyTotalCollected = 42,
                studyTotalCards = 80,
                studyDiplomasCollected = 2,
                studyDiplomasTotal = 4,
                studyOffers = listOf(CardCollectPolicy.OfferCardBrief("逻辑推演", 15, 2, 3, false)),
                studySchools = listOf(
                    CardCollectPolicy.StudySchoolProgress(
                        stage = 1,
                        schoolName = "初级学园",
                        collected = 20,
                        total = 20,
                        diplomaUnlocked = true,
                        hasDiploma = true,
                        unlocked = true,
                        exact = true,
                        totalGroups = 7,
                        grades = listOf(
                            CardCollectPolicy.StudyGradeProgress(1, "一年级", "st_1_1", 9, 9, 3, exact = true, unlocked = true),
                        ),
                    ),
                    CardCollectPolicy.StudySchoolProgress(
                        stage = 3,
                        schoolName = "高级学园",
                        collected = 14,
                        total = 20,
                        diplomaUnlocked = false,
                        hasDiploma = true,
                        unlocked = true,
                        exact = true,
                        totalGroups = 7,
                        grades = listOf(
                            CardCollectPolicy.StudyGradeProgress(2, "二年级", "st_3_2", 14, 18, 6, exact = true, unlocked = true),
                        ),
                    ),
                ),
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
        assertEquals("both", cs.track)
        assertEquals(6L, cs.targetCareer)
        assertEquals("云朵梦舍", cs.activeCareerName)
        assertEquals("造梦师", cs.activeAlbumName)
        assertEquals(7, cs.albumCollected)
        assertEquals(23, cs.albumTotal)
        assertEquals(140, cs.totalGroups)
        assertEquals(3, cs.targetSchool)
        assertEquals(2, cs.targetSchoolGrade)
        assertEquals(3, cs.activeSchool)
        assertEquals(2, cs.activeSchoolGrade)
        assertEquals("高级学园", cs.activeSchoolName)
        assertEquals("二年级", cs.activeGradeName)
        assertEquals(14, cs.studyAlbumCollected)
        assertEquals(18, cs.studyAlbumTotal)
        assertEquals(42, cs.studyTotalCollected)
        assertEquals(80, cs.studyTotalCards)
        assertEquals(2, cs.studyDiplomasCollected)
        assertEquals(4, cs.studyDiplomasTotal)
        assertEquals(1, cs.studyOffers.size)
        assertEquals("逻辑推演", cs.studyOffers.single().name)
        assertEquals(2, cs.studyOffers.single().collected)
        assertEquals(3, cs.studyOffers.single().maxCount)
        assertEquals(2, cs.studySchools.size)
        assertTrue(cs.studySchools[0].isComplete)
        assertEquals(1, cs.studySchools[0].grades.size)
        assertTrue(cs.studySchools[0].gradeProgress(1)?.isComplete == true)
        assertFalse(cs.studySchools[1].isComplete)
        assertEquals(14, cs.studySchools[1].gradeProgress(2)?.collected)
        assertEquals(18, cs.studySchools[1].gradeProgress(2)?.total)
        assertEquals(1, cs.todayDrops)
        assertEquals("缝补帆布包（鎏金）", cs.lastDropText)
        assertEquals(1, cs.offers.size)
        assertEquals("占卜失物", cs.offers.single().name)
        assertEquals(1, cs.careers.size)
        assertEquals("梦境旅人", cs.careers.single().displayTitle)
    }

    // =========================================================================
    // 5. 学习成长纪念册协议解析 + 结课/毕业双阶段收集 + 双轨(both)切换
    // =========================================================================

    @Test
    fun parseStudyCollectionListAndDetailWithGraduationDiploma() {
        // 模拟 QQ 9.3.95+ 0x9fbf_0(tab=1) 回包：含分区毕业证书 f6(o5/d) 与各年级课程组数 f3[](o5/a)，每门课 3 张单卡（纪念/珍藏/鎏金）
        val studyListPb = pb {
            msg(1) {
                str(1, "初级学园")
                num(2, 1)
                msg(3) { str(1, "study_1_1"); str(2, "一年级"); num(4, 1); num(6, 3); num(7, 3) }
                msg(3) { str(1, "study_1_2"); str(2, "二年级"); num(4, 1); num(6, 0); num(7, 6) }
                msg(6) {
                    str(1, "dip_1")
                    num(2, V2701Proto.CARD_TYPE_GRADUATION_CERT.toLong())
                    str(3, "初级学园毕业证书")
                    num(5, 1) // 已毕业解锁
                    str(16, "study_school_1")
                }
            }
            msg(1) {
                str(1, "中级学园")
                num(2, 2)
                msg(3) { str(1, "study_2_1"); str(2, "1年级"); num(4, 1); num(6, 2); num(7, 2) }
                msg(6) {
                    str(1, "dip_2")
                    num(2, V2701Proto.CARD_TYPE_GRADUATION_CERT.toLong())
                    str(3, "中级学园毕业证书")
                    num(5, 0) // 尚未毕业
                    str(16, "study_school_2")
                }
            }
        }
        val list = OutdoorV2701Parser.collectionList(studyListPb, tab = V2701Proto.COLLECTION_TAB_STUDY)
        assertEquals(V2701Proto.COLLECTION_TAB_STUDY, list.tab)
        assertEquals(2, list.sections.size)
        assertEquals(3, list.albums.size)
        assertTrue(list.sections[0].diplomaUnlocked)
        assertFalse(list.sections[1].diplomaUnlocked)
        assertEquals("初级学园毕业证书", list.sections[0].specialCard?.name)

        // 学习页签默认每门课 3 张单卡（纪念/珍藏/鎏金）：未拉取 0x9fc0_0 详情前，有收集的年级标记 exact=false，绝不把 3/3 组误判为 9/9 单卡已齐
        assertEquals(3, CardCollectPolicy.resolveCardsPerGroup(list, emptyMap()))
        val unverified = CardCollectPolicy.aggregateStudySchools(list)
        assertEquals(2, unverified.size)
        assertEquals(1, unverified[0].stage)
        assertEquals(27, unverified[0].total) // (3 + 6) × 3
        assertFalse("未拉取 0x9fc0_0 单卡明细前不得误判学园集齐", unverified[0].isComplete)
        assertFalse(unverified[0].gradeProgress(1)!!.exact)
        assertTrue("0 收集年级零发包直接精确 0/18", unverified[0].gradeProgress(2)!!.exact)
        assertEquals(0, unverified[0].gradeProgress(2)!!.collected)
        assertEquals(18, unverified[0].gradeProgress(2)!!.total)

        // 0x9fc0_0 单册详情：每门课 3 张单卡（纪念/珍藏/鎏金），含 f6 毕业证书
        val grade1DetailPb = studyAlbumDetailPb(
            title = "一年级",
            courses = listOf(
                Triple("基础跨栏", 3, ""),
                Triple("图形分类", 3, ""),
                Triple("色彩搭配", 2, ""), // 纪念✓ 珍藏✓ 鎏金✗
            ),
        )
        val grade21DetailPb = pb {
            num(1, V2701Proto.COLLECTION_TAB_STUDY.toLong())
            str(2, "中级学园")
            num(4, 2)
            num(5, 2)
            msg(6) {
                str(1, "dip_2")
                num(2, V2701Proto.CARD_TYPE_GRADUATION_CERT.toLong())
                str(3, "中级学园毕业证书")
                num(5, 0)
            }
            msg(7) {
                str(1, "基础格斗")
                msg(5) { str(1, "c1_1"); num(2, 1); str(3, "基础格斗"); num(5, 1); num(6, 1101) }
                msg(5) { str(1, "c1_2"); num(2, 1); str(3, "基础格斗"); num(5, 1); num(6, 1102) }
                msg(5) { str(1, "c1_3"); num(2, 1); str(3, "基础格斗"); num(5, 1); num(6, 1103) }
            }
            msg(7) {
                str(1, "进阶拳法")
                msg(5) { str(1, "c2_1"); num(2, 1); str(3, "进阶拳法"); num(5, 1); num(6, 1101) }
                msg(5) { str(1, "c2_2"); num(2, 1); str(3, "进阶拳法"); num(5, 0); num(6, 1102) }
                msg(5) { str(1, "c2_3"); num(2, 1); str(3, "进阶拳法"); num(5, 0); num(6, 1103) }
            }
        }
        val det1 = OutdoorV2701Parser.collectionDetail(grade1DetailPb, "study_1_1")!!
        val det2 = OutdoorV2701Parser.collectionDetail(grade21DetailPb, "study_2_1")!!
        assertEquals(8, det1.collectedCards)
        assertEquals(9, det1.totalCards)
        assertEquals(listOf("鎏金"), det1.findCourseGroup("色彩搭配")!!.missingQualityLabels())
        assertEquals(4, det2.collectedCards)
        assertEquals(6, det2.totalCards)
        assertEquals("中级学园毕业证书", det2.specialCard?.name)
        assertTrue(det2.specialCard?.isGraduationCert == true)

        val exactSchools = CardCollectPolicy.aggregateStudySchools(list, mapOf("study_1_1" to det1, "study_2_1" to det2))
        assertEquals(8, exactSchools[0].collected)
        assertEquals(27, exactSchools[0].total)
        assertTrue(exactSchools[0].exact)
        assertEquals(8, exactSchools[0].gradeProgress(1)!!.collected)
        assertEquals(9, exactSchools[0].gradeProgress(1)!!.total)
        assertFalse(exactSchools[0].gradeProgress(1)!!.isComplete)
        assertEquals(4, exactSchools[1].collected)
        assertEquals(6, exactSchools[1].total)
        assertTrue(exactSchools[1].exact)

        val totals = CardCollectPolicy.aggregateStudyAll(exactSchools)
        assertEquals(12, totals.collected)
        assertEquals(33, totals.total)
        assertEquals(1, totals.diplomasCollected)
        assertEquals(2, totals.diplomasTotal)
        assertTrue(totals.exact)
        assertFalse(totals.isComplete)

        // 年级名解析覆盖中文（一年级..十六年级）、阿拉伯数字与 albumId 尾缀
        assertEquals(1, V2701AlbumSummary.parseStudyGrade("一年级"))
        assertEquals(5, V2701AlbumSummary.parseStudyGrade("五年级"))
        assertEquals(10, V2701AlbumSummary.parseStudyGrade("十年级"))
        assertEquals(16, V2701AlbumSummary.parseStudyGrade("十六年级"))
        assertEquals(3, V2701AlbumSummary.parseStudyGrade("3年级"))
        assertEquals(4, V2701AlbumSummary.parseStudyGrade("", "study_1_4"))

        // 结算掉落证书类型文案区分结课证书 / 毕业证书
        val dropCourse = V2701DroppedCard("study_2_1", "cert_2", "", 0, V2701Proto.CARD_TYPE_COURSE_CERT)
        val dropDip = V2701DroppedCard("study_2", "dip_2", "", 0, V2701Proto.CARD_TYPE_GRADUATION_CERT)
        assertEquals("结课证书", dropCourse.displayText)
        assertEquals("毕业证书", dropDip.displayText)
    }

    @Test
    fun studyAlbumCollectionUnfinishedThenThreeTierCardsThenGraduationThenComplete() {
        val started = mutableListOf<String>()
        var allCoursesFinished = false
        var basicCardCount = 1 // 基础体能已解锁卡数（0..3）
        var creditCardCount = 3 // 强化特训已解锁卡数（0..3）
        var gradeGraduated = false

        val studyListPb = pb {
            msg(1) {
                str(1, "初级学园")
                num(2, 1)
                msg(3) { str(1, "st_1_1"); str(2, "一年级"); num(4, 1); num(6, 2); num(7, 2) }
                msg(6) { str(1, "dip_1"); num(2, 2); str(3, "初级学园毕业证书"); num(5, 0) }
            }
        }

        val svc = createMockService("98801", "pet_98801", started) { cmd, _ ->
            when (cmd) {
                Commands.COLLECTION_V2701_LIST.name -> studyListPb
                Commands.COLLECTION_V2701_DETAIL.name -> studyAlbumDetailPb(
                    title = "一年级",
                    courses = listOf(
                        Triple("基础体能", basicCardCount, ""),
                        Triple("强化特训", creditCardCount, ""),
                    ),
                )
                Commands.STUDY_V2701_CATALOG.name -> pb {
                    msg(1) {
                        str(1, "初级学园")
                        num(6, 1)
                        msg(2) {
                            str(1, "一年级"); num(2, 0); num(3, if (gradeGraduated) 1 else 0)
                            num(4, if (gradeGraduated) 100 else 60); num(5, 100); num(6, 1)
                        }
                        msg(3) {
                            str(1, "一年级"); num(2, 0); num(3, if (gradeGraduated) 1 else 0)
                            num(4, if (gradeGraduated) 100 else 60); num(5, 100); num(6, 1)
                        }
                    }
                    // 课程 A：初始未结课（1/2，15 分钟）
                    msg(10) {
                        str(1, "基础体能")
                        str(3, "ev_course_unfinished")
                        num(4, 0)
                        num(5, 2) // 力量
                        msg(10) {
                            str(13, "15分钟")
                            msg(11) { msg(2) { str(1, "金币"); num(3, 50) } }
                            msg(12) { msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 10) } }
                            msg(14) {
                                num(1, if (allCoursesFinished) 2 else 1)
                                num(2, 2)
                                num(4, if (allCoursesFinished) 1 else 0)
                            }
                            msg(30) { num(22, 1); str(24, if (allCoursesFinished) "进阶学习" else "去学习") }
                        }
                    }
                    // 课程 B：已结课且 3/3 已集齐，学分时薪最高（45 分钟 +90 学分 = 120/h，冲毕业证书首选）
                    msg(10) {
                        str(1, "强化特训")
                        str(3, "ev_course_credit")
                        num(4, 0)
                        num(5, 2)
                        msg(10) {
                            str(13, "45分钟")
                            msg(11) { msg(2) { str(1, "金币"); num(3, 100) } }
                            msg(12) { msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 90) } }
                            msg(14) { num(1, 2); num(2, 2); num(4, 1) }
                            msg(30) { num(22, 1); str(24, "进阶学习") }
                        }
                    }
                }
                else -> ByteArray(0)
            }
        }

        val snap = Snapshot(gold = 2000, stamina = 100, clean = 100, fatigueMin = 0, courses = emptyList(), jobs = emptyList(), biscuits = 10, soap = 10)
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }

        // 1) 有未结课课程 → 优先选「基础体能」拿首张纪念卡并解锁后续课程
        val view1 = RunnerView().apply { v2701Enabled = true }
        val r1 = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardStudyGraduateOn = true),
            {}, Alerts(), view1,
        )
        val st1 = r1.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertEquals("started:study:基础体能", st1)
        assertEquals("ev_course_unfinished", started.lastOrNull())
        assertEquals("study", view1.cardSnapshot?.track)
        assertEquals("初级学园", view1.cardSnapshot?.activeSchoolName)
        assertEquals(2, view1.cardSnapshot?.studyOffers?.size)
        assertEquals(1, view1.cardSnapshot?.studyOffers?.first { it.name == "基础体能" }?.collected)
        assertEquals(3, view1.cardSnapshot?.studyOffers?.first { it.name == "基础体能" }?.maxCount)

        // 2) 全部课程已结课，但「基础体能」仅 2/3（缺鎏金）→ Phase 1.5 必须继续进阶学习「基础体能」，绝不能跳过或提前冲毕业！
        allCoursesFinished = true
        basicCardCount = 2
        val view15 = RunnerView().apply { v2701Enabled = true }
        val r15 = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardStudyGraduateOn = false),
            {}, Alerts(), view15,
        )
        val st15 = r15.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertEquals("started:study:基础体能", st15)
        assertEquals("已结课但仅 2/3（缺鎏金）时必须继续进阶复学补齐三档卡", "ev_course_unfinished", started.lastOrNull())
        assertTrue(view15.cardSnapshot?.reason.orEmpty().contains("2/3"))
        assertTrue(view15.cardSnapshot?.reason.orEmpty().contains("缺鎏金"))

        // 3) 全部课程三档纪念卡均已 3/3，但尚未毕业且开启冲毕业 → 改选最高学分时薪课程「强化特训」冲毕业证书
        basicCardCount = 3
        val r2 = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardStudyGraduateOn = true),
            {}, Alerts(), RunnerView().apply { v2701Enabled = true },
        )
        val st2 = r2.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertEquals("started:study:强化特训", st2)
        assertEquals("课程三档卡全齐但未毕业时应修最高学分课冲毕业证", "ev_course_credit", started.lastOrNull())

        // 4) 关闭「未毕业继续修学分冲毕业证」且全部课程已 3/3 → 立即判定完成并自动切回原模式
        var switchedTo = ""
        val r3 = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(
                cardMode = true, cardTrack = "study", cardSchoolStage = 1,
                cardStudyGraduateOn = false, cardAfterDone = "prev", cardPrevMode = "preset",
            ),
            {}, Alerts(), RunnerView().apply { v2701Enabled = true },
            onCardDone = { target, _, _ -> switchedTo = target; true },
        )
        val st3 = r3.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertEquals("card-switched:preset", st3)
        assertEquals("preset", switchedTo)

        // 5) 指定尚未解锁的高级学园（stage=3，当前最高仅 stage=1）→ 优雅暂缓并给出明确原因，不崩不误判集齐
        val view4 = RunnerView().apply { v2701Enabled = true }
        val r4 = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 3),
            {}, Alerts(), view4,
        )
        val st4 = r4.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertTrue("未解锁目标学园应暂缓，实际=$st4", st4.startsWith("card-blocked:"))
        assertEquals("blocked", view4.cardSnapshot?.phase)
        assertTrue(view4.cardSnapshot?.reason.orEmpty().contains("尚未解锁"))
    }

    @Test
    fun dualTrackBothRunsStudyFirstFallsThroughOnGoldShortageAndCompletesOnlyWhenBothDone() {
        val started = mutableListOf<String>()
        var studyDone = false
        var workDone = false

        val studyListPb = pb {
            msg(1) {
                str(1, "初级学园"); num(2, 1)
                msg(3) { str(1, "st_1"); str(2, "1年级"); num(4, 1); num(6, 1); num(7, 2) }
            }
        }
        val workListPb = pb {
            msg(1) {
                str(1, "画师"); num(2, 1)
                msg(3) { str(1, "rank_painter_100"); str(2, "涂鸦小徒"); num(4, 1); num(6, 1); num(7, 1) }
            }
        }
        val workDetailFullPb = albumDetailPb("涂鸦小徒", 1, 1, listOf(3))
        val workDetailPartialPb = albumDetailPb("涂鸦小徒", 1, 1, listOf(1))

        val svc = createMockService("98802", "pet_98802", started) { cmd, body ->
            when (cmd) {
                Commands.COLLECTION_V2701_LIST.name -> {
                    val tab = ProtoBuf.firstVarint(ProtoBuf.parseMessage(body), 2, 2L).toInt()
                    if (tab == V2701Proto.COLLECTION_TAB_STUDY) studyListPb else workListPb
                }
                Commands.COLLECTION_V2701_DETAIL.name -> {
                    val albumId = ProtoBuf.firstString(ProtoBuf.parseMessage(body), 2).trim()
                    if (albumId == "st_1") {
                        studyAlbumDetailPb("1年级", listOf(Triple("色彩启蒙", if (studyDone) 3 else 0, "")))
                    } else if (workDone) {
                        workDetailFullPb
                    } else {
                        workDetailPartialPb
                    }
                }
                Commands.STUDY_V2701_CATALOG.name -> pb {
                    msg(1) {
                        str(1, "初级学园"); num(6, 1)
                        msg(2) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                        msg(3) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                    }
                    msg(10) {
                        str(1, "色彩启蒙"); str(3, "ev_both_study"); num(4, 0); num(5, 1)
                        msg(10) {
                            str(13, "15分钟")
                            msg(11) { msg(2) { str(1, "金币"); num(3, 500) } }
                            msg(14) { num(1, if (studyDone) 1 else 0); num(2, 1); num(4, if (studyDone) 1 else 0) }
                            msg(30) { num(22, 1); str(24, if (studyDone) "进阶学习" else "去学习") }
                        }
                    }
                }
                Commands.WORK_V2701_CATALOG.name -> workCatalogPb(
                    careerName = "涂鸦小徒",
                    careerType = 1L,
                    albumId = "rank_painter_100",
                    items = listOf(Triple("ev_both_work", "街头速写", workDone)),
                )
                else -> ByteArray(0)
            }
        }
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val baseCfg = RunnerConfig(
            cardMode = true,
            cardTrack = "both",
            cardCareer = 1L,
            cardSchoolStage = 1,
            goldReserve = 300,
            cardAfterDone = "preset",
        )
        val painterJob = JobInfo("街头速写", 1L, 0L, 100, true, 10, 5, 2, 10, 600, 10, true)

        // 1) 金币充足（2000）且学习未完成 → 双轨优先做学习纪念册
        val snapRich = Snapshot(2000, 100, 100, 0, emptyList(), listOf(painterJob), 10, 10)
        val r1 = AutoRunner(svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, baseCfg, {}, Alerts(), RunnerView().apply { v2701Enabled = true })
        val st1 = r1.runCardCollectTick(snapRich, minuteOfDayOverride = 600)
        assertEquals("started:study:色彩启蒙", st1)
        assertEquals("both 模式下应优先清学习纪念册", "ev_both_study", started.lastOrNull())

        // 2) 金币不足交 500 学费（金币 400 - 预留 300 = 100 < 500）→ 自动无缝转刷职业纪念卡（顺便赚钱补学费）
        val snapPoor = Snapshot(400, 100, 100, 0, emptyList(), listOf(painterJob), 10, 10)
        val r2 = AutoRunner(svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, baseCfg, {}, Alerts(), RunnerView().apply { v2701Enabled = true })
        val st2 = r2.runCardCollectTick(snapPoor, minuteOfDayOverride = 600)
        assertEquals("started:work:街头速写", st2)
        assertEquals("学习因金币受阻时 both 应无缝转刷职业纪念卡", "ev_both_work", started.lastOrNull())

        // 3) 职业已集齐但学习仍因金币暂缓 → 绝不可误判双轨全齐切走！
        workDone = true
        var switched = false
        val r3 = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, baseCfg, {}, Alerts(), RunnerView().apply { v2701Enabled = true },
            onCardDone = { _, _, _ -> switched = true; true },
        )
        val st3 = r3.runCardCollectTick(snapPoor, minuteOfDayOverride = 600)
        assertFalse("学习尚因金币暂缓时不得误判双轨全齐", switched)
        assertTrue(st3.startsWith("card-blocked:"))

        // 4) 学习与职业均集齐 → 正式触发集齐自动切挡
        studyDone = true
        var switchedMode = ""
        val r4 = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, baseCfg, {}, Alerts(), RunnerView().apply { v2701Enabled = true },
            onCardDone = { target, _, _ -> switchedMode = target; true },
        )
        val st4 = r4.runCardCollectTick(snapRich, minuteOfDayOverride = 600)
        assertEquals("card-switched:preset", st4)
        assertEquals("preset", switchedMode)
    }

    @Test
    fun fatiguePostActionStudyAlbumRespectsEightHourBoundary() {
        val started = mutableListOf<String>()
        val svc = createMockService("98803", "pet_98803", started) { cmd, _ ->
            when (cmd) {
                Commands.STUDY_V2701_CATALOG.name -> pb {
                    msg(1) {
                        str(1, "初级学园"); num(6, 1)
                        msg(2) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                        msg(3) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                    }
                    msg(10) {
                        str(1, "音律入门"); str(3, "ev_fatigue_study_album"); num(4, 0); num(5, 3)
                        msg(10) {
                            str(13, "10分钟")
                            msg(11) { msg(2) { str(1, "金币"); num(3, 30) } }
                            msg(14) { num(1, 0); num(2, 1); num(4, 0) }
                            msg(30) { num(22, 1); str(24, "去学习") }
                        }
                    }
                }
                else -> ByteArray(0)
            }
        }
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val cfg = RunnerConfig(
            solverMode = true,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_COLLECT_CARDS,
            cardTrack = "study",
            cardSchoolStage = 1,
        )
        val runner = AutoRunner(svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, cfg, {}, Alerts(), RunnerView().apply { v2701Enabled = true })
        val snapFresh = Snapshot(1000, 100, 100, fatigueMin = 120, courses = emptyList(), jobs = emptyList(), biscuits = 10, soap = 10)
        assertNull("未满 8h 不得触发疲劳刷学习纪念册", runner.tryRunFatiguePostAction(snapFresh, minuteOfDayOverride = 600))
        val snapTired = snapFresh.copy(fatigueMin = 480)
        val res = runner.tryRunFatiguePostAction(snapTired, minuteOfDayOverride = 600)
        assertNotNull("满 8h 后应接管刷学习纪念册", res)
        assertEquals("ev_fatigue_study_album", started.lastOrNull())
    }

    @Test
    fun heavyFatigue12hLineSupportsTwoStageSwitchingAndAdventureFallback() {
        // 1) 纯函数双线解析：8h 轻度疲劳绝不提前误触发 12h 动作；12h=none 延续 8h；12h 有配则覆盖 8h
        assertEquals(
            "none" to false,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.resolveActiveFatigueAction(
                fatigueAction8h = "none",
                heavyFatigueAction12h = "collect_cards",
                fatigueMinutesToday = 500,
                payTired = true,
            ),
        )
        assertEquals(
            "collect_cards" to true,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.resolveActiveFatigueAction(
                fatigueAction8h = "none",
                heavyFatigueAction12h = "collect_cards",
                fatigueMinutesToday = 720,
                payTired = true,
            ),
        )
        assertEquals(
            "study_unfinished" to false,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.resolveActiveFatigueAction(
                fatigueAction8h = "study_unfinished",
                heavyFatigueAction12h = "none",
                fatigueMinutesToday = 750,
                payTired = true,
            ),
        )
        assertEquals(
            "adventure" to true,
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.resolveActiveFatigueAction(
                fatigueAction8h = "study_unfinished",
                heavyFatigueAction12h = "adventure",
                fatigueMinutesToday = 720,
                payTired = true,
            ),
        )

        // 2) SettingKeys & RunnerConfig 往返
        val sp = ctx.getSharedPreferences("heavy_fatigue_prefs", Context.MODE_PRIVATE)
        sp.edit()
            .putString(SettingKeys.FATIGUE_ACTION.key, "study_unfinished")
            .putString(SettingKeys.HEAVY_FATIGUE_ACTION.key, "adventure")
            .commit()
        val parsedCfg = RunnerConfig.fromPrefs(sp)
        assertEquals("study_unfinished", parsedCfg.fatigueAction)
        assertEquals("adventure", parsedCfg.heavyFatigueAction)
        assertTrue(parsedCfg.fatigueStudyUnfinishedOn)
        assertTrue(parsedCfg.fatigueAdventureOn)
        assertTrue(parsedCfg.hasAnyFatiguePostAction)

        // 3) 端到端 AutoRunner：8h 设「补未结课」、12h 设「去冒险」；以及仅设 12h「刷纪念册」
        val started = mutableListOf<String>()
        val svc = createMockService("98804", "pet_98804", started) { cmd, _ ->
            when (cmd) {
                Commands.STUDY_V2701_CATALOG.name -> pb {
                    msg(1) {
                        str(1, "初级学园"); num(6, 1)
                        msg(2) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                        msg(3) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                    }
                    msg(10) {
                        str(1, "绘本赏析"); str(3, "ev_8h_unfinished"); num(4, 0); num(5, 1)
                        msg(10) {
                            str(13, "10分钟")
                            msg(11) { msg(2) { str(1, "金币"); num(3, 20) } }
                            msg(14) { num(1, 0); num(2, 1); num(4, 0) }
                            msg(30) { num(22, 1); str(24, "去学习") }
                        }
                    }
                }
                else -> ByteArray(0)
            }
        }
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val advShort = AdventureInfo(
            name = "附近走走", subEventType = 0L, income = 10, incomeKnown = true,
            attr = io.github.juwanhwang.autoqqpet.pet.Attr.NONE, attrGain = 0,
            staminaCost = 5, cleanCost = 2, durationMin = 1, durationSec = 45L, canDo = true,
        )
        val advLong = AdventureInfo(
            name = "诗和远方", subEventType = 0L, income = 200, incomeKnown = true,
            attr = io.github.juwanhwang.autoqqpet.pet.Attr.NONE, attrGain = 0,
            staminaCost = 10, cleanCost = 5, durationMin = 120, durationSec = 7200L, canDo = true,
        )
        val rawAdvs = listOf(
            io.github.juwanhwang.autoqqpet.pet.SceneOption("附近走走", 0L, true, "体力5 清洁2", "45秒", "金币10"),
            io.github.juwanhwang.autoqqpet.pet.SceneOption("诗和远方", 0L, true, "体力10 清洁5", "120分钟", "金币200"),
        )
        val baseSnap = Snapshot(
            gold = 2000, stamina = 100, clean = 100, fatigueMin = 500,
            courses = emptyList(), jobs = emptyList(), biscuits = 10, soap = 10,
            adventures = listOf(advShort, advLong),
            rawAdventures = rawAdvs,
            adventureLeft = 5,
            studyWorkTired = true,
        )

        // 3a) 仅设 12h = 刷纪念册（学习）：8h（500m + studyWorkTired）不触发；12h（720m）触发
        val cfgOnly12 = RunnerConfig(
            solverMode = true,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_NONE,
            heavyFatigueAction = RunnerConfig.FATIGUE_ACTION_COLLECT_CARDS,
            cardTrack = "study",
            cardSchoolStage = 1,
        )
        val rOnly12 = AutoRunner(svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, cfgOnly12, {}, Alerts(), RunnerView().apply { v2701Enabled = true })
        assertNull("仅配 12h 动作时 8h 轻度疲劳不得提前触发", rOnly12.tryRunFatiguePostAction(baseSnap, minuteOfDayOverride = 600))
        val res12Card = rOnly12.tryRunFatiguePostAction(baseSnap.copy(fatigueMin = 720), minuteOfDayOverride = 600)
        assertNotNull("满 12h 重度疲劳后应触发 12h 刷纪念册", res12Card)
        assertEquals("ev_8h_unfinished", started.lastOrNull())

        // 3b) 8h = 补未结课，12h = 去冒险（偏好诗和远方）：500m 补修，720m 转冒险「诗和远方」
        val cfgTwoStage = RunnerConfig(
            solverMode = true,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_STUDY_UNFINISHED,
            heavyFatigueAction = RunnerConfig.FATIGUE_ACTION_ADVENTURE,
            autoAdvName = "诗和远方",
        )
        val rStage8 = AutoRunner(svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, cfgTwoStage, {}, Alerts(), RunnerView().apply { v2701Enabled = true })
        val res8 = rStage8.tryRunFatiguePostAction(baseSnap.copy(fatigueMin = 500), minuteOfDayOverride = 600)
        assertEquals("started:study:绘本赏析", res8)

        val rStage12 = AutoRunner(svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched, cfgTwoStage, {}, Alerts(), RunnerView().apply { v2701Enabled = true })
        val res12Adv = rStage12.tryRunFatiguePostAction(baseSnap.copy(fatigueMin = 720), minuteOfDayOverride = 600)
        assertEquals("started:adventure:诗和远方", res12Adv)
    }

    @Test
    fun auditFixesMajorChefNameMixedTierBoardAndFuzzyDetectiveLevel() {
        // 1) 官方职业树第 4 列为「大厨」
        assertEquals("大厨", CareerNode.majorCareerName(4))
        assertEquals("大厨", CardCollectPolicy.resolveMajorCareerName(careerType = 4L, tierName = "掌勺主厨", careerLevel = 300))

        // 2) 高阶职业板面同时混出 L100 与 L400 委托时，V2701WorkCatalog.albumId 必须取最高阶数 rank_dreamer_400
        val mixedCat = V2701WorkCatalog(
            careerName = "造梦师",
            careerType = 6L,
            offers = listOf(
                offer("dream-0-05", "记录梦境", 600L, 0, 3, albumId = "rank_dreamer_100"),
                offer("dream-3-21", "净化暗影魔物", 2700L, 1, 3, albumId = "rank_dreamer_400"),
            ),
        )
        assertEquals("rank_dreamer_400", mixedCat.albumId)

        // 3) view.jobTree 缺失时，模糊名「侦探」命中「见习侦探(100)」也不得截断 0x9fbf_0 中已解锁的 L100..L400 全部 4 阶
        val albumList = V2701AlbumList(
            tab = V2701Proto.COLLECTION_TAB_JOB,
            albums = listOf(
                V2701AlbumSummary("rank_detective_100", "见习侦探", unlocked = true, collectedCount = 0, totalCount = 8),
                V2701AlbumSummary("rank_detective_200", "初级侦探", unlocked = true, collectedCount = 0, totalCount = 15),
                V2701AlbumSummary("rank_detective_300", "高级侦探", unlocked = true, collectedCount = 0, totalCount = 19),
                V2701AlbumSummary("rank_detective_400", "推理大师", unlocked = true, collectedCount = 0, totalCount = 23),
            ),
        )
        val matched = CardCollectPolicy.matchCareerAlbums(
            albumList = albumList,
            careerType = 2L,
            majorCareerName = "侦探",
            careerLevel = 0,
            catalog = null,
            extraTierNames = listOf("侦探"),
        )
        assertEquals(4, matched.size)
        assertEquals(listOf(100, 200, 300, 400), matched.map { it.tierLevel })
        val agg = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 2L,
            majorCareerName = "侦探",
            careerLevel = 0,
            extraTierNames = listOf("侦探"),
        )
        assertEquals(195, agg.total)

        // 4) 若明确传入低阶 careerLevel=100（权威职业树确认只有 L100），仍严格收敛为 L100（24 张）
        val cappedL100 = CardCollectPolicy.aggregateCareerProgress(
            albumList = albumList,
            careerType = 2L,
            majorCareerName = "侦探",
            careerLevel = 100,
            extraTierNames = listOf("侦探"),
        )
        assertEquals(24, cappedL100.total)
    }

    @Test
    fun studyAlbumHighestSchoolWithoutDiplomaStillRunsGraduationAndPreviewGuards() {
        val started = mutableListOf<String>()
        // 真实 QQ 9.3.95 服务端行为：0x9fbf_0(tab=1) 不返回 o5/b.f6 毕业证字段（hasDiploma=false），
        // 且初级学园结课数已满 2/2，但 0x9fc1_0 显示 1 年级尚未毕业（60/100 学分）。
        val studyListWithoutDiploma = pb {
            msg(1) {
                str(1, "初级学园"); num(2, 1)
                msg(3) { str(1, "st_1_1"); str(2, "1年级"); num(4, 1); num(6, 2); num(7, 2) }
            }
        }
        val studyCatalogUngraduated = pb {
            msg(1) {
                str(1, "初级学园"); num(6, 1)
                msg(2) { str(1, "1年级"); num(2, 0); num(3, 0); num(4, 60); num(5, 100); num(6, 1) }
                msg(3) { str(1, "1年级"); num(2, 0); num(3, 0); num(4, 60); num(5, 100); num(6, 1) }
            }
            msg(10) {
                str(1, "高分冲刺课"); str(3, "ev_grad_push"); num(4, 0); num(5, 1) // 智力
                msg(10) {
                    str(13, "30分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, 40) } }
                    msg(12) { msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 60) } }
                    msg(14) { num(1, 2); num(2, 2); num(4, 1) } // 已结课
                    msg(30) { num(22, 1); str(24, "进阶学习") }
                }
            }
        }
        val svc = createMockService("98811", "pet_98811", started) { cmd, _ ->
            when (cmd) {
                Commands.COLLECTION_V2701_LIST.name -> studyListWithoutDiploma
                Commands.COLLECTION_V2701_DETAIL.name -> studyAlbumDetailPb(
                    title = "1年级",
                    courses = listOf(Triple("高分冲刺课", 3, "")),
                )
                Commands.STUDY_V2701_CATALOG.name -> studyCatalogUngraduated
                else -> ByteArray(0)
            }
        }
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val snap = Snapshot(2000, 100, 100, 0, emptyList(), emptyList(), 10, 10)

        // 1) 不指定学园（stage=0）且开启冲毕业：最高已解锁学园即使 hasDiploma=false 且结课 2/2，也不得跳过冲毕业！
        val rGrad = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 0, cardStudyGraduateOn = true),
            {}, Alerts(), RunnerView().apply { v2701Enabled = true },
        )
        val stGrad = rGrad.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertEquals("started:study:高分冲刺课", stGrad)
        assertEquals("ev_grad_push", started.lastOrNull())

        // 2) 预览：指定尚未解锁的进修学院（stage=4），服务端回落返回 stage=1 时不得张冠李戴展示初级学园课程
        val lockedView = RunnerView().apply { v2701Enabled = true }
        val rLocked = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 4),
            {}, Alerts(), lockedView,
        )
        assertTrue(rLocked.refreshCardPreviewNow(forceFetch = true))
        assertEquals("blocked", lockedView.cardSnapshot?.phase)
        assertTrue(
            "未解锁学园预览应提示尚未解锁，实际=${lockedView.cardSnapshot?.reason}",
            lockedView.cardSnapshot?.reason.orEmpty().contains("尚未解锁") &&
                lockedView.cardSnapshot?.reason.orEmpty().contains("进修学院"),
        )
        assertTrue("未解锁学园预览不得混入回落学园的课程", lockedView.cardSnapshot?.studyOffers.orEmpty().isEmpty())

        // 3) 预览：属性筛选为「力量」时，仅有未结课「智力」课程的年级不得误报“还有 1 门未结课”
        val svcAttr = createMockService("98812", "pet_98812", mutableListOf()) { cmd, _ ->
            when (cmd) {
                Commands.COLLECTION_V2701_LIST.name -> pb {
                    msg(1) {
                        str(1, "初级学园"); num(2, 1)
                        msg(3) { str(1, "st_1_1"); str(2, "1年级"); num(4, 1); num(6, 0); num(7, 2) }
                    }
                }
                Commands.STUDY_V2701_CATALOG.name -> pb {
                    msg(1) {
                        str(1, "初级学园"); num(6, 1)
                        msg(2) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                        msg(3) { str(1, "1年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                    }
                    msg(10) {
                        str(1, "纯智力课"); str(3, "ev_intel_only"); num(4, 0); num(5, 1) // 智力
                        msg(10) {
                            str(13, "15分钟")
                            msg(11) { msg(2) { str(1, "金币"); num(3, 20) } }
                            msg(14) { num(1, 0); num(2, 2); num(4, 0) }
                            msg(30) { num(22, 1); str(24, "去学习") }
                        }
                    }
                }
                else -> ByteArray(0)
            }
        }
        val attrView = RunnerView().apply { v2701Enabled = true }
        val rAttr = AutoRunner(
            svcAttr, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardStudyAttr = "力量", cardStudyGraduateOn = false),
            {}, Alerts(), attrView,
        )
        assertTrue(rAttr.refreshCardPreviewNow(forceFetch = true))
        assertFalse(
            "筛选力量时不得把智力未结课算进原因文案，实际=${attrView.cardSnapshot?.reason}",
            attrView.cardSnapshot?.reason.orEmpty().contains("还有 1 门"),
        )
    }

    @Test
    fun fatigueAdventureDoesNotHijackAdventureOnlyOrCustomHeavyTiredSchedule() {
        val started = mutableListOf<String>()
        val svc = createMockService("98813", "pet_98813", started) { _, _ -> ByteArray(0) }
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val advShort = io.github.juwanhwang.autoqqpet.pet.AdventureInfo(
            name = "附近走走", subEventType = 0L, durationMin = 1, durationSec = 45L,
            income = 10, attr = io.github.juwanhwang.autoqqpet.pet.Attr.NONE, attrGain = 0,
            canDo = true, staminaCost = 2, cleanCost = 1,
        )
        val snap12h = Snapshot(
            gold = 2000, stamina = 100, clean = 100, fatigueMin = 720,
            courses = emptyList(), jobs = emptyList(),
            adventures = listOf(advShort), adventureLeft = 5,
            biscuits = 10, soap = 10, studyWorkTired = true,
        )

        // 1) 「只冒险」模式下，全局疲劳后去冒险应直接退让（返回 null），不抢占只冒险原逻辑
        val rOnly = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(adventureOnly = true, heavyFatigueAction = RunnerConfig.FATIGUE_ACTION_ADVENTURE),
            {}, Alerts(), RunnerView(),
        )
        assertNull("只冒险模式不得被疲劳后去冒险抢占", rOnly.tryRunFatiguePostAction(snap12h, minuteOfDayOverride = 900))

        // 2) 自定义排班显式配置了 12h 重度疲劳规则时，全局 12h 动作应礼让排班自身规则（返回 null）
        val customWithHeavyRule = io.github.juwanhwang.autoqqpet.pet.Schedule(
            steps = listOf(
                io.github.juwanhwang.autoqqpet.pet.Step("s1", io.github.juwanhwang.autoqqpet.pet.StepKind.WORK, goal = io.github.juwanhwang.autoqqpet.pet.GoalType.FOREVER, n = 0),
            ),
            rules = listOf(
                io.github.juwanhwang.autoqqpet.pet.Rule(
                    id = "r12",
                    cond = io.github.juwanhwang.autoqqpet.pet.RuleWhen.HEAVY_TIRED,
                    then = io.github.juwanhwang.autoqqpet.pet.RuleThen.PAUSE,
                ),
            ),
        )
        val rCustom = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(
                scheduleMode = true,
                scheduleJson = io.github.juwanhwang.autoqqpet.pet.Schedule.encode(customWithHeavyRule),
                presetMode = false,
                heavyFatigueAction = RunnerConfig.FATIGUE_ACTION_ADVENTURE,
            ),
            {}, Alerts(), RunnerView(),
        )
        assertNull("自定义排班显式编写 12h 规则时应礼让排班自身执行", rCustom.tryRunFatiguePostAction(snap12h, minuteOfDayOverride = 900))
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    @Test
    fun studyThreeTierCardsAndSpecificGradeSelectorEndToEnd() {
        val started = mutableListOf<String>()
        var colorCards = 2 // 色彩搭配：纪念✓ 珍藏✓ 鎏金✗（已结课进阶学习）

        val studyListPb = pb {
            msg(1) {
                str(1, "初级学园"); num(2, 1)
                msg(3) { str(1, "st_1_1"); str(2, "一年级"); num(4, 1); num(6, 3); num(7, 3) }
                msg(3) { str(1, "st_1_2"); str(2, "二年级"); num(4, 1); num(6, 1); num(7, 2) }
                msg(3) { str(1, "st_1_5"); str(2, "五年级"); num(4, 0); num(6, 0); num(7, 15) }
            }
        }
        val grade1CatalogPb = pb {
            msg(1) {
                str(1, "初级学园"); num(6, 1)
                msg(2) { str(1, "一年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                msg(2) { str(1, "二年级"); num(2, 0); num(3, 0); num(4, 20); num(5, 100); num(6, 2) }
                msg(2) { str(1, "五年级"); num(2, 1); num(3, 0); num(4, 0); num(5, 100); num(6, 5) }
                msg(3) { str(1, "一年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
            }
            // 三门课全部已结课，基础跨栏/图形分类 3/3 已齐，色彩搭配 2/3 缺鎏金
            msg(10) {
                str(1, "基础跨栏"); str(3, "ev_g1_hurdle"); num(4, 0); num(5, 2)
                msg(10) {
                    str(13, "10分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, 20) } }
                    msg(14) { num(1, 2); num(2, 2); num(4, 1) }
                    msg(30) { num(22, 1); str(24, "进阶学习") }
                }
            }
            msg(10) {
                str(1, "图形分类"); str(3, "ev_g1_shape"); num(4, 0); num(5, 1)
                msg(10) {
                    str(13, "10分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, 20) } }
                    msg(14) { num(1, 2); num(2, 2); num(4, 1) }
                    msg(30) { num(22, 1); str(24, "进阶学习") }
                }
            }
            msg(10) {
                str(1, "色彩搭配"); str(3, "ev_g1_color"); num(4, 0); num(5, 3)
                msg(10) {
                    str(13, "10分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, 20) } }
                    msg(14) { num(1, 2); num(2, 2); num(4, 1) }
                    msg(30) { num(22, 1); str(24, "进阶学习") }
                }
            }
        }
        val grade2CatalogPb = pb {
            msg(1) {
                str(1, "初级学园"); num(6, 1)
                msg(2) { str(1, "一年级"); num(2, 0); num(3, 1); num(4, 100); num(5, 100); num(6, 1) }
                msg(2) { str(1, "二年级"); num(2, 0); num(3, 0); num(4, 20); num(5, 100); num(6, 2) }
                msg(2) { str(1, "五年级"); num(2, 1); num(3, 0); num(4, 0); num(5, 100); num(6, 5) }
                msg(3) { str(1, "二年级"); num(2, 0); num(3, 0); num(4, 20); num(5, 100); num(6, 2) }
            }
            msg(10) {
                str(1, "礼盒包装"); str(3, "ev_g2_gift"); num(4, 0); num(5, 3)
                msg(10) {
                    str(13, "30分钟")
                    msg(11) { msg(2) { str(1, "金币"); num(3, 40) } }
                    msg(14) { num(1, 0); num(2, 2); num(4, 0) }
                    msg(30) { num(22, 1); str(24, "去学习") }
                }
            }
        }

        val svc = createMockService("98815", "pet_98815", started) { cmd, body ->
            when (cmd) {
                Commands.COLLECTION_V2701_LIST.name -> studyListPb
                Commands.COLLECTION_V2701_DETAIL.name -> {
                    val albId = ProtoBuf.firstString(ProtoBuf.parseMessage(body), 2).trim()
                    when (albId) {
                        "st_1_1" -> studyAlbumDetailPb(
                            title = "一年级",
                            courses = listOf(
                                Triple("基础跨栏", 3, ""),
                                Triple("图形分类", 3, ""),
                                Triple("色彩搭配", colorCards, ""),
                            ),
                        )
                        "st_1_2" -> studyAlbumDetailPb(
                            title = "二年级",
                            courses = listOf(
                                Triple("礼盒包装", 0, ""),
                                Triple("盆栽种植", 1, ""),
                            ),
                        )
                        else -> ByteArray(0)
                    }
                }
                Commands.STUDY_V2701_CATALOG.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    val forceHighest = ProtoBuf.firstVarint(req, 13, 0L) != 0L
                    val grade = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                    when {
                        forceHighest -> grade2CatalogPb
                        grade == 1 -> grade1CatalogPb
                        grade == 2 || grade == 0 -> grade2CatalogPb
                        else -> ByteArray(0) // 五年级未解锁
                    }
                }
                else -> ByteArray(0)
            }
        }
        val sched = object : Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val snap = Snapshot(2000, 100, 100, 0, emptyList(), emptyList(), 10, 10)

        // 1) 预览指定「初级学园 · 一年级」：展示精确单卡 8/9 及 3 门课的 0/3 进度芯片（色彩搭配 2/3、另两门已齐）
        val prevView = RunnerView().apply { v2701Enabled = true }
        val rPrev = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardSchoolGrade = 1),
            {}, Alerts(), prevView,
        )
        assertTrue(rPrev.refreshCardPreviewNow(forceFetch = true))
        val ps = prevView.cardSnapshot!!
        assertEquals(1, ps.targetSchoolStage)
        assertEquals(1, ps.targetSchoolGrade)
        assertEquals(1, ps.activeSchoolGrade)
        assertEquals("一年级", ps.activeGradeName)
        assertEquals(8, ps.studyAlbumCollected)
        assertEquals(9, ps.studyAlbumTotal)
        assertEquals("collecting", ps.phase)
        assertEquals(3, ps.studyOffers.size)
        val colorBrief = ps.studyOffers.first { it.name == "色彩搭配" }
        assertEquals(2, colorBrief.collected)
        assertEquals(3, colorBrief.maxCount)
        assertFalse(colorBrief.isCollected)
        assertTrue(ps.studyOffers.first { it.name == "基础跨栏" }.isCollected)

        // 2) 执行「初级学园 · 一年级」：即便二年级还有未结课的礼盒包装，也严格只在一年级内挑「色彩搭配（2/3 缺鎏金）」进阶复学！
        val rRun = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardSchoolGrade = 1),
            {}, Alerts(), RunnerView().apply { v2701Enabled = true },
        )
        val stRun = rRun.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertEquals("started:study:色彩搭配", stRun)
        assertEquals("ev_g1_color", started.lastOrNull())

        // 3) 色彩搭配集齐 3/3（9/9）且一年级已毕业 → 立即判定一年级已全部集齐并切回原模式（不越界跑二年级）
        colorCards = 3
        var switched = ""
        val rDone = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(
                cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardSchoolGrade = 1,
                cardAfterDone = "prev", cardPrevMode = "preset",
            ),
            {}, Alerts(), RunnerView().apply { v2701Enabled = true },
            onCardDone = { target, _, _ -> switched = target; true },
        )
        val stDone = rDone.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertEquals("card-switched:preset", stDone)
        assertEquals("preset", switched)

        // 4) 指定尚未解锁的「初级学园 · 五年级」：预览与运行都严格暂缓并提示尚未解锁，绝不静默回退到一年级
        val lockView = RunnerView().apply { v2701Enabled = true }
        val rLock = AutoRunner(
            svc, DailyStore(ctx).also { it.clearPending() }, null, null, sched,
            RunnerConfig(cardMode = true, cardTrack = "study", cardSchoolStage = 1, cardSchoolGrade = 5),
            {}, Alerts(), lockView,
        )
        assertTrue(rLock.refreshCardPreviewNow(forceFetch = true))
        assertEquals("blocked", lockView.cardSnapshot?.phase)
        assertTrue(lockView.cardSnapshot?.reason.orEmpty().contains("尚未解锁"))
        assertTrue(lockView.cardSnapshot?.reason.orEmpty().contains("五年级"))
        val stLock = rLock.runCardCollectTick(snap, minuteOfDayOverride = 600)
        assertTrue("未解锁年级应暂缓，实际=$stLock", stLock.startsWith("card-blocked:"))
        assertTrue(stLock.contains("五年级"))
    }

    private fun studyAlbumDetailPb(
        title: String,
        courses: List<Triple<String, Int, String>>,
    ): ByteArray = pb {
        num(1, V2701Proto.COLLECTION_TAB_STUDY.toLong())
        str(2, title)
        num(4, courses.count { it.second > 0 }.toLong())
        num(5, courses.size.toLong())
        val qualities = listOf(1101L, 1102L, 1103L)
        courses.forEachIndexed { idx, (name, unlocked, jumpUrl) ->
            msg(7) {
                str(1, name)
                for (qIdx in 0 until 3) {
                    msg(5) {
                        str(1, "study_card_${idx}_$qIdx")
                        num(2, V2701Proto.CARD_TYPE_COURSE_CERT.toLong())
                        str(3, name)
                        num(5, if (qIdx < unlocked) 1 else 0)
                        num(6, qualities[qIdx])
                        if (qIdx == 2 && unlocked >= 3) num(7, 1)
                        if (jumpUrl.isNotEmpty()) str(10, jumpUrl)
                    }
                }
            }
        }
    }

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
            serverCollected = max > 0 && collected >= max,
            jumpUrl = "mqqapi://pet/gallery?album_id=$albumId",
            present = true,
        ),
    )

    private fun albumDetailPb(
        title: String,
        rawCollected: Int,
        rawTotal: Int,
        groupUnlockedCounts: List<Int>,
    ): ByteArray = pb {
        num(1, V2701Proto.COLLECTION_TAB_JOB.toLong())
        str(2, title)
        num(4, rawCollected.toLong())
        num(5, rawTotal.toLong())
        groupUnlockedCounts.forEachIndexed { idx, unlockedCount ->
            msg(7) {
                str(1, "grp_$idx")
                str(2, "事件$idx")
                for (c in 0 until 3) {
                    msg(5) {
                        str(1, "card_${idx}_$c")
                        str(3, "卡_${idx}_$c")
                        num(5, if (c < unlockedCount) 1L else 0L)
                        num(6, 1101L + c)
                    }
                }
            }
        }
    }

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
                        for (i in 0 until 3) {
                            msg(3) { str(1, "${eid}_c$i"); num(2, if (full) 1L else 0L) }
                        }
                        num(4, if (full) 1L else 0L)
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

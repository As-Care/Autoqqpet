package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.Attr
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredCourse
import io.github.juwanhwang.autoqqpet.pet.parse.JobTreeParser
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeApi
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobTreeParserTest {

    private fun buildNodePb(
        name: String,
        level: Int,
        unlocked: Boolean = false,
        equipped: Boolean = false,
        promoted: Boolean = false,
        conditionText: String = "",
        introText: String = "",
        upgradeText: String = "",
        isBlank: Boolean = false,
        maxStars: Int = 5,
        curStars: Int = 0,
        canUnlock: Boolean = false,
        unlockCost: Long = 0L,
        canGoStudy: Boolean = false,
        canGoWork: Boolean = false,
    ): ByteArray = pb {
        if (name.isNotEmpty()) str(1, name)
        str(2, "https://icon/$name")
        num(3, level)
        if (unlocked) num(4, 1)
        if (equipped) num(5, 1)
        if (promoted) num(6, 1)
        if (conditionText.isNotEmpty() || introText.isNotEmpty() || upgradeText.isNotEmpty()) {
            msg(7) {
                if (conditionText.isNotEmpty()) str(1, conditionText)
                if (introText.isNotEmpty()) str(2, introText)
                if (upgradeText.isNotEmpty()) str(3, upgradeText)
            }
        }
        if (isBlank) num(8, 1)
        str(9, "https://locked/$name")
        num(10, maxStars)
        num(11, curStars)
        if (canUnlock) num(12, 1)
        if (unlockCost > 0) num(13, unlockCost)
        if (canGoStudy) num(14, 1)
        if (canGoWork) num(15, 1)
    }

    @Test
    fun commandsJobUnlockUsesSubZeroAndEncodesRequests() {
        assertEquals(0x9c1d, Commands.JOB_UNLOCK.command)
        assertEquals(0, Commands.JOB_UNLOCK.subCommand)
        assertEquals("OidbSvcTrpcTcp.0x9c1d_0", Commands.JOB_UNLOCK.name)
        assertEquals(0x9b62, Commands.JOB_TREE.command)
        assertEquals(1, Commands.JOB_TREE.subCommand)

        val treeReq = ProtoBuf.parseMessage(JobTreeParser.encodeTreeReq("pet_abc"))
        assertEquals("pet_abc", ProtoBuf.firstString(treeReq, 1))
        assertEquals(Proto.OUTDOOR_V, ProtoBuf.firstVarint(treeReq, 100))

        val unlockReq = ProtoBuf.parseMessage(JobTreeParser.encodeUnlockReq("pet_abc", 8, 400))
        assertEquals("pet_abc", ProtoBuf.firstString(unlockReq, 1))
        assertEquals(8L, ProtoBuf.firstVarint(unlockReq, 2))
        assertEquals(400L, ProtoBuf.firstVarint(unlockReq, 3))
        assertEquals(Proto.OUTDOOR_V, ProtoBuf.firstVarint(unlockReq, 100))
    }

    @Test
    fun parsesStructuredAttrsAndFullJobTreeIncludingHiddenAndMaster() {
        val body = pb {
            str(1, "职业树总览")
            msg(2) {
                msg(1) { str(1, "力量"); str(2, "icon_s"); num(3, 1280) }
                msg(2) { str(1, "智力"); str(2, "icon_i"); num(3, 950) }
                msg(3) { str(1, "魅力"); str(2, "icon_c"); num(3, 2510) }
            }
            // 普通职业 1：含 100..400 + 未上线 500
            msg(3) {
                num(1, 1); str(2, "col1"); str(3, "程序员")
                bytes(4, buildNodePb("见习程序员", 100, unlocked = true, promoted = true))
                bytes(4, buildNodePb("初级程序员", 200, unlocked = true, promoted = false, canUnlock = true, unlockCost = 1000))
                bytes(4, buildNodePb("中级程序员", 300, canUnlock = true, unlockCost = 5000, canGoStudy = true))
                bytes(4, buildNodePb("高级程序员", 400, canUnlock = true, unlockCost = 12000, canGoWork = true))
                bytes(4, buildNodePb("大师程序员", 500, canUnlock = true, unlockCost = 99999))
            }
            // 隐藏职业 5/6/7
            msg(3) {
                num(1, 5); str(3, "武术家")
                bytes(4, buildNodePb("", 100, isBlank = true, canUnlock = true, unlockCost = 100))
                bytes(4, buildNodePb("武术学徒", 200, conditionText = "力量达到要求", canUnlock = true, unlockCost = 3000))
                bytes(4, buildNodePb("武术宗师", 400, conditionText = "高级要求"))
            }
            msg(3) {
                num(1, 6); str(3, "梦境旅人")
                bytes(4, buildNodePb("见习旅人", 100, unlocked = true, promoted = true, conditionText = "智力达到要求"))
            }
            msg(3) {
                num(1, 7); str(3, "大明星")
                bytes(4, buildNodePb("见习明星", 100, conditionText = "魅力达到要求"))
            }
            // 万象宗师 8: 100/200/300 blank, 400 有效
            msg(3) {
                num(1, 8); str(3, "万象宗师")
                bytes(4, buildNodePb("", 100, isBlank = true))
                bytes(4, buildNodePb("", 200, isBlank = true))
                bytes(4, buildNodePb("", 300, isBlank = true))
                bytes(4, buildNodePb("万象宗师", 400, canUnlock = true, unlockCost = 80000, conditionText = "三属性达到2500"))
            }
        }

        val tree = JobTreeParser.parseTree(body)
        assertNotNull(tree)
        tree!!
        assertEquals("职业树总览", tree.title)
        val attrs = tree.attrs!!
        assertEquals(1280L, attrs.strength)
        assertEquals(950L, attrs.intel)
        assertEquals(2510L, attrs.charm)

        // 普通职业 1 的各层级判定
        val n100 = tree.findNode(1, 100)!!
        assertTrue(n100.isValidTier)
        assertTrue(n100.isOwned)
        assertFalse(n100.isUnlockable)
        assertEquals("1_100", n100.nodeKey)

        // unlocked=true 但 promoted=false → 不是 isOwned，且 canUnlock=true → isUnlockable
        val n200 = tree.findNode(1, 200)!!
        assertFalse(n200.isOwned)
        assertTrue(n200.isUnlockable)
        assertEquals(1000L, n200.unlockCost)

        // canGoStudy=true 或 canGoWork=true → 不可直接解锁
        assertFalse(tree.findNode(1, 300)!!.isUnlockable)
        assertFalse(tree.findNode(1, 400)!!.isUnlockable)

        // level=500 必须被忽略
        val n500 = tree.findNode(1, 500)!!
        assertFalse(n500.isValidTier)
        assertFalse(n500.isOwned)
        assertFalse(n500.isUnlockable)

        // 隐藏 5 的 100 是 isBlank → hiddenTier1 自动选最低有效层 200
        val h5 = tree.hiddenTier1(5)!!
        assertEquals(200, h5.level)
        assertEquals("5_200", h5.nodeKey)
        assertTrue(h5.isUnlockable)
        assertEquals("力量达到要求", h5.detail.conditionText)

        // 隐藏 6 已拥有
        assertTrue(tree.hiddenTier1(6)!!.isOwned)
        // 隐藏 7 未拥有且未可解锁
        assertFalse(tree.hiddenTier1(7)!!.isOwned)
        assertFalse(tree.hiddenTier1(7)!!.isUnlockable)

        // 万象宗师 8_400
        val master = tree.masterNode()!!
        assertEquals(8, master.careerType)
        assertEquals(400, master.level)
        assertEquals("8_400", master.nodeKey)
        assertTrue(master.isUnlockable)
        assertEquals(80000L, master.unlockCost)

        // 全树可解锁列表严格排除 isBlank、level=500、canGoStudy、canGoWork
        assertEquals(setOf("1_200", "5_200", "8_400"), tree.unlockableNodes().map { it.nodeKey }.toSet())
    }

    @Test
    fun fallsBackToLegacyRegexAttributesOnlyWhenStructuredF2Absent() {
        val legacyBody = pb {
            str(1, "力量839/0 智力1607/0 魅力6468/0")
            msg(3) {
                num(1, 5); str(3, "武术家")
                bytes(4, buildNodePb("武术家", 100))
            }
        }
        // 确认旧 Parsers.attributes 保持完全兼容
        val legacyAttrs = Parsers.attributes(legacyBody)
        assertNotNull(legacyAttrs)
        assertEquals(839L, legacyAttrs!!.strength)

        val tree = JobTreeParser.parseTree(legacyBody)!!
        val treeAttrs = tree.attrs!!
        assertEquals(839L, treeAttrs.strength)
        assertEquals(1607L, treeAttrs.intel)
        assertEquals(6468L, treeAttrs.charm)

        // 若 f2 存在（哪怕值为 0），以结构化 f2 为准而不被文案干扰
        val zeroStructuredBody = pb {
            str(1, "力量999/0 智力999/0 魅力999/0")
            msg(2) {
                msg(1) { str(1, "力量"); num(3, 0) }
                msg(2) { str(1, "智力"); num(3, 10) }
                msg(3) { str(1, "魅力"); num(3, 20) }
            }
        }
        val tree2 = JobTreeParser.parseTree(zeroStructuredBody)!!
        val tree2Attrs = tree2.attrs!!
        assertEquals(0L, tree2Attrs.strength)
        assertEquals(10L, tree2Attrs.intel)
        assertEquals(20L, tree2Attrs.charm)
    }

    @Test
    fun parsesUnlockRspEmptyBodyOkAndNonZeroRejected() {
        // proto3 省略默认值 0 → 空包视为成功
        val emptyOk = JobTreeParser.parseUnlockRsp(ByteArray(0))
        assertTrue(emptyOk.ok)
        assertEquals(0, emptyOk.retCode)

        val explicitOk = JobTreeParser.parseUnlockRsp(pb { num(1, 0); str(2, "") })
        assertTrue(explicitOk.ok)

        val rejected = JobTreeParser.parseUnlockRsp(pb { num(1, 135099); str(2, "金币不足") })
        assertFalse(rejected.ok)
        assertEquals(135099, rejected.retCode)
        assertEquals("金币不足", rejected.retMsg)

        // 损坏的非空回包绝不误判成功
        val corrupt = JobTreeParser.parseUnlockRsp(byteArrayOf(0xFF.toByte(), 0xFF.toByte()))
        assertFalse(corrupt.ok)
    }

    @Test
    fun returnsNullOnEmptyOrCorruptTreeBody() {
        assertNull(JobTreeParser.parseTree(ByteArray(0)))
        assertNull(JobTreeParser.parseTree(byteArrayOf(0xFF.toByte(), 0xFF.toByte())))
        assertNull(JobTreeParser.parseTree(pb { str(1, "无属性也无职业列") }))
    }

    @Test
    fun careerMarkupStripsFormattingWithoutReadingStyleNumbersAsProgress() {
        val start = "[](mqqapi://markdown/html?tag=font&state=start&color=3C3C45C2&size=14)"
        val end = "[](mqqapi://markdown/html?tag=font&state=end)"
        val tree = JobTreeParser.parseTree(pb {
            msg(3) {
                num(1, 8)
                str(3, "流浪散人")
                bytes(4, buildNodePb(
                    "${start}小乞丐$end", 100, unlocked = true, promoted = true, curStars = 2,
                    upgradeText = "获得该星级工分 ${start}3801$end/???",
                ))
                bytes(4, buildNodePb(
                    "???", 400, conditionText = "${start}力量>?$end ${start}智力>?$end ${start}魅力>?$end",
                    upgradeText = "获得该星级工分 [](mqqapi://markdown/html?tag=font&state=start&color=0000",
                ))
            }
        })!!
        assertEquals("获得该星级工分 3801/???", tree.beggarNode()!!.detail.upgradeText)
        val master = tree.masterNode()!!
        assertEquals("万象宗师", master.displayName)
        assertEquals("力量>? 智力>? 魅力>?", master.detail.conditionText)
        assertEquals("", master.detail.upgradeText)
        val column = tree.columns.single()
        val apprenticeOnly = tree.copy(columns = listOf(column.copy(nodes = listOf(tree.beggarNode()!!))))
        assertNull(apprenticeOnly.masterNode())
    }

    @Test
    fun masterNodeFallsBackToLowestValidWhen400Missing() {
        val body = pb {
            msg(2) {
                msg(1) { num(3, 2500) }
                msg(2) { num(3, 2500) }
                msg(3) { num(3, 2500) }
            }
            msg(3) {
                num(1, CareerNode.MASTER_TYPE); str(3, "万象宗师")
                bytes(4, buildNodePb("宗师300", 300))
                bytes(4, buildNodePb("宗师500", 500))
            }
        }
        val tree = JobTreeParser.parseTree(body)!!
        val master = tree.masterNode()!!
        assertEquals(300, master.level)
    }

    @Test fun malformedUnlockRepliesRemainUnverifiedUntilTreeRecheck() {
        assertTrue(JobTreeApi.decodeUnlockResult(byteArrayOf(0xFF.toByte())) is PetResult.Unverified)
        assertTrue(JobTreeApi.decodeUnlockResult(pb { str(1, "损坏的返回码") }) is PetResult.Unverified)
        assertTrue(JobTreeApi.decodeUnlockResult(pb { num(1, 135099) }) is PetResult.Rejected)
        assertTrue(JobTreeApi.decodeUnlockResult(ByteArray(0)) is PetResult.Ok)
    }

    @Test
    fun encodesV2701TreeReqAndParsesCareerUpDetailWithRequiredCourses() {
        val v4Req = ProtoBuf.parseMessage(JobTreeParser.encodeTreeReq("pet_v4", Proto.OUTDOOR_V2701))
        assertEquals("pet_v4", ProtoBuf.firstString(v4Req, 1))
        assertEquals(Proto.OUTDOOR_V2701, ProtoBuf.firstVarint(v4Req, 100))

        // 默认调用保持兼容旧版 f100=2
        val v2Req = ProtoBuf.parseMessage(JobTreeParser.encodeTreeReq("pet_v2"))
        assertEquals(Proto.OUTDOOR_V, ProtoBuf.firstVarint(v2Req, 100))

        val body = pb {
            str(1, "职业树")
            msg(2) {
                msg(1) { str(1, "力量"); num(3, 1079) }
                msg(2) { str(1, "智力"); num(3, 18) }
                msg(3) { str(1, "魅力"); num(3, 1) }
            }
            msg(3) {
                num(1, 5)
                str(3, "武术家")
                msg(4) {
                    str(1, "见习武者")
                    num(3, 100)
                    num(4, 0)
                    num(6, 0)
                    num(12, 0)
                    num(13, 0) // 旧版费用为空，应由 detail.f8.f13 覆盖
                    num(14, 1)
                    msg(7) {
                        str(1, "力量 1079/1000")
                        msg(8) {
                            str(10, "晋升条件")
                            msg(11) {
                                str(1, "属性要求")
                                msg(2) {
                                    str(1, "力量")
                                    num(2, 1079)
                                    num(3, 1000)
                                    str(4, "1079/1000")
                                    num(10, 1) // satisfied = true
                                }
                            }
                            msg(12) {
                                str(1, "工分要求")
                                num(2, 3801)
                                num(3, 4400)
                                str(4, "3801/4400")
                                num(10, 0)
                            }
                            msg(13) {
                                num(1, 1) // needPay = true
                                str(2, "晋升费用")
                                num(3, 5000)
                                str(4, "5000金币")
                                num(10, 0)
                            }
                            msg(14) {
                                str(1, "前置课程")
                                str(2, "需刷出鎏金")
                                msg(10) {
                                    str(1, "站桩")
                                    str(2, "初级学园 3年级")
                                    str(4, "study_1_3_zhan")
                                    str(5, "mqqapi://pet/study?school_stage=1&school_grade=3&event_id=study_1_3_zhan")
                                    num(10, 0) // finished = false
                                }
                                msg(10) {
                                    str(1, "基础冥想")
                                    str(2, "高级学园 2年级")
                                    str(4, "study_3_2_med")
                                    num(10, 1) // finished = true
                                }
                            }
                        }
                    }
                }
            }
        }

        val tree = JobTreeParser.parseTree(body)!!
        val node = tree.findNode(5, 100)!!
        assertEquals(5000L, node.unlockCost)
        assertEquals("晋升条件", node.detail.upTitle)
        assertEquals(1, node.detail.requiredAttrs.size)
        assertEquals(Attr.STRENGTH, node.detail.requiredAttrs[0].attr)
        assertEquals(1000L, node.detail.requiredAttrs[0].target)
        assertTrue(node.detail.requiredAttrs[0].satisfied)
        val credit = node.detail.requiredCredit!!
        assertEquals(3801L, credit.current)
        assertEquals(4400L, credit.target)
        assertFalse(credit.satisfied)
        val pay = node.detail.requiredPayment!!
        assertEquals(5000L, pay.cost)
        assertTrue(pay.needPay)
        assertEquals(2, node.detail.requiredCourses.size)
        assertEquals(1, node.detail.unfinishedRequiredCourses.size)

        val zhan = node.detail.unfinishedRequiredCourses.single()
        assertEquals("站桩", zhan.name)
        assertEquals(1, zhan.schoolStage)
        assertEquals(3, zhan.schoolGrade)
        assertEquals("study_1_3_zhan", zhan.eventId)
        assertFalse(zhan.finished)

        val med = node.detail.requiredCourses[1]
        assertEquals(3, med.schoolStage)
        assertEquals(2, med.schoolGrade)
        assertEquals("study_3_2_med", med.eventId)
        assertTrue(med.finished)

        // 中文简写兜底解析核验（对齐 JobCatalog.V2701Schools: 1初/2中/3高/4进修）
        assertEquals(1 to 3, CareerRequiredCourse.parseSourceStageGrade("初三"))
        assertEquals(2 to 2, CareerRequiredCourse.parseSourceStageGrade("中二"))
        assertEquals(3 to 1, CareerRequiredCourse.parseSourceStageGrade("高一"))
        assertEquals(4 to 2, CareerRequiredCourse.parseSourceStageGrade("进修学院 研修生Ⅱ"))
        assertEquals(4 to 12, CareerRequiredCourse.parseSourceStageGrade("进修学院 12年级"))
    }
}

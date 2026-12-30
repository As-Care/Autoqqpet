package io.github.juwanhwang.autoqqpet.pet.parse

import io.github.juwanhwang.autoqqpet.net.Msg
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.CareerColumn
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.CareerNodeDetail
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredAttr
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredCourse
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredCredit
import io.github.juwanhwang.autoqqpet.pet.CareerRequiredPayment
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.UnlockOutcome

/**
 * 职业树查询（`0x9b62_1` `GetCareerLevelTreeReq/Rsp`）与晋升解锁（`0x9c1d_0` `UnlockCareerReq/Rsp`）编解码。
 *
 * 与既有 `Parsers.attributes(body)` 完全独立：
 * - 优先从 `0x9b62_1` 结构化 `f2` (`Attr`) 读取精确三属性数值；
 * - 仅当 `f2` 缺失或为空时回退 `Parsers.attributes(body)`，保证旧格式与边界样本兼容。
 */
object JobTreeParser {

    /** 构造 `0x9b62_1` (`GetCareerLevelTreeReq`)：`{1: petId, 100: outdoorVersion}`（旧版=2，v2701=4）。 */
    fun encodeTreeReq(petId: String, outdoorVersion: Long = Proto.OUTDOOR_V): ByteArray = pb {
        str(1, petId)
        num(100, outdoorVersion)
    }

    /** 构造 `0x9c1d_0` (`UnlockCareerReq`)：`{1: petId, 2: careerType, 3: careerLevel, 100: 2}`。 */
    fun encodeUnlockReq(petId: String, careerType: Int, careerLevel: Int): ByteArray = pb {
        str(1, petId)
        num(2, careerType)
        num(3, careerLevel)
        num(100, Proto.OUTDOOR_V)
    }

    /**
     * 解析 `0x9b62_1` `GetCareerLevelTreeRsp`。
     * 回包为空、损坏或既无属性也无职业列时返回 null（绝不返回伪造的空职业树）。
     */
    fun parseTree(body: ByteArray): JobTree? {
        if (body.isEmpty()) return null
        val root = runCatching { ProtoBuf.parseMessage(body) }.getOrNull() ?: return null
        if (root.isEmpty()) return null

        val title = ProtoBuf.firstString(root, 1).trim()
        val structuredAttrs = parseStructuredAttrs(ProtoBuf.sub(root, 2))
        val attrs = structuredAttrs ?: Parsers.attributes(body)

        val columns = ProtoBuf.repeated(root, 3).mapNotNull { colMsg ->
            val careerType = ProtoBuf.firstVarint(colMsg, 1, 0L).toInt()
            if (careerType <= 0) return@mapNotNull null
            val colIcon = ProtoBuf.firstString(colMsg, 2)
            val careerName = RichText.career(ProtoBuf.firstString(colMsg, 3))
            val nodes = ProtoBuf.repeated(colMsg, 4).map { nodeMsg ->
                parseNode(careerType, careerName, nodeMsg)
            }
            CareerColumn(
                careerType = careerType,
                icon = colIcon,
                careerName = careerName,
                nodes = nodes,
            )
        }

        if (columns.isEmpty() && attrs == null) return null
        return JobTree(title = title, attrs = attrs, columns = columns)
    }

    /**
     * 解析 `0x9c1d_0` `UnlockCareerRsp` (`Lf5/m`)：
     * - 空包按 proto3 默认 `retCode = 0` 视为成功（调用方已校验外层 OIDB `errCode == 0`）；
     * - 非空但 protobuf 损坏时返回非零错误，避免把乱码误判成功。
     */
    fun parseUnlockRsp(body: ByteArray): UnlockOutcome {
        if (body.isEmpty()) return UnlockOutcome(retCode = 0, retMsg = "")
        val root = runCatching { ProtoBuf.parseMessage(body) }.getOrNull()
            ?: return UnlockOutcome(retCode = -1, retMsg = "晋升回包解析失败")
        if (root.isEmpty() || root[1]?.any { it.wireType != ProtoBuf.WIRE_VARINT } == true ||
            root[2]?.any { it.wireType != ProtoBuf.WIRE_LEN } == true
        ) return UnlockOutcome(retCode = -1, retMsg = "晋升回包字段损坏")
        val retCode = ProtoBuf.firstVarint(root, 1, 0L).toInt()
        val retMsg = ProtoBuf.firstString(root, 2).trim()
        return UnlockOutcome(retCode = retCode, retMsg = retMsg)
    }

    /**
     * 结构化三属性 `root.f2` (`Lf5/a`)：`f1`=力量、`f2`=智力、`f3`=魅力，
     * 每项 `Lf5/b` (`AttrItem`)：`f1`=name、`f2`=icon、`f3`=int64 value。
     * 若项内带中文名则优先按名字归位，未带名字时按 f1/f2/f3 位置归位。
     */
    private fun parseStructuredAttrs(attrMsg: Msg): Attributes? {
        if (attrMsg.isEmpty()) return null
        val hasAny = attrMsg.containsKey(1) || attrMsg.containsKey(2) || attrMsg.containsKey(3)
        if (!hasAny) return null

        var strength: Long? = null
        var intel: Long? = null
        var charm: Long? = null

        fun applyItem(fieldNo: Int) {
            if (!attrMsg.containsKey(fieldNo)) return
            val item = ProtoBuf.sub(attrMsg, fieldNo)
            val name = ProtoBuf.firstString(item, 1).trim()
            val value = ProtoBuf.firstVarint(item, 3, 0L)
            when {
                name.contains("力量") -> strength = value
                name.contains("智力") -> intel = value
                name.contains("魅力") -> charm = value
                fieldNo == 1 -> strength = value
                fieldNo == 2 -> intel = value
                fieldNo == 3 -> charm = value
            }
        }

        applyItem(1)
        applyItem(2)
        applyItem(3)

        val s = strength ?: return null
        val i = intel ?: return null
        val c = charm ?: return null
        return Attributes(strength = s, intel = i, charm = c)
    }

    private fun parseNode(careerType: Int, careerName: String, m: Msg): CareerNode {
        val detailMsg = ProtoBuf.sub(m, 7)
        val upMsg = ProtoBuf.sub(detailMsg, 8)

        val reqAttrMsg = ProtoBuf.sub(upMsg, 11)
        val requiredAttrs = ProtoBuf.repeated(reqAttrMsg, 2).mapNotNull { item ->
            val attrName = RichText.career(ProtoBuf.firstString(item, 1))
            val cur = ProtoBuf.firstVarint(item, 2, 0L)
            val target = ProtoBuf.firstVarint(item, 3, 0L)
            val text = RichText.career(ProtoBuf.firstString(item, 4))
            val satisfied = ProtoBuf.firstVarint(item, 10, 0L) != 0L
            if (attrName.isBlank() && text.isBlank() && target <= 0L) return@mapNotNull null
            CareerRequiredAttr(
                name = attrName,
                current = cur,
                target = target,
                text = text,
                satisfied = satisfied,
            )
        }

        val reqCreditMsg = ProtoBuf.sub(upMsg, 12)
        val requiredCredit = if (reqCreditMsg.isNotEmpty()) {
            val cName = RichText.career(ProtoBuf.firstString(reqCreditMsg, 1))
            val cur = ProtoBuf.firstVarint(reqCreditMsg, 2, 0L)
            val target = ProtoBuf.firstVarint(reqCreditMsg, 3, 0L)
            val text = RichText.career(ProtoBuf.firstString(reqCreditMsg, 4))
            val satisfied = ProtoBuf.firstVarint(reqCreditMsg, 10, 0L) != 0L
            if (cName.isNotBlank() || text.isNotBlank() || target > 0L) {
                CareerRequiredCredit(name = cName, current = cur, target = target, text = text, satisfied = satisfied)
            } else null
        } else null

        val reqPayMsg = ProtoBuf.sub(upMsg, 13)
        val requiredPayment = if (reqPayMsg.isNotEmpty()) {
            val needPay = ProtoBuf.firstVarint(reqPayMsg, 1, 0L) != 0L
            val label = RichText.career(ProtoBuf.firstString(reqPayMsg, 2))
            val cost = ProtoBuf.firstVarint(reqPayMsg, 3, 0L)
            val text = RichText.career(ProtoBuf.firstString(reqPayMsg, 4))
            val satisfied = ProtoBuf.firstVarint(reqPayMsg, 10, 0L) != 0L
            if (needPay || cost > 0L || label.isNotBlank() || text.isNotBlank()) {
                CareerRequiredPayment(needPay = needPay, label = label, cost = cost, text = text, satisfied = satisfied)
            } else null
        } else null

        val reqCourseMsg = ProtoBuf.sub(upMsg, 14)
        val requiredCourseTitle = RichText.career(ProtoBuf.firstString(reqCourseMsg, 1))
        val requiredCourseSubtitle = RichText.career(ProtoBuf.firstString(reqCourseMsg, 2))
        val requiredCourses = ProtoBuf.repeated(reqCourseMsg, 10).mapNotNull { item ->
            val cName = RichText.career(ProtoBuf.firstString(item, 1))
            val source = RichText.career(ProtoBuf.firstString(item, 2))
            val cover = ProtoBuf.firstString(item, 3).trim()
            val courseId = ProtoBuf.firstString(item, 4).trim()
            val jumpUrl = ProtoBuf.firstString(item, 5).trim()
            val finished = ProtoBuf.firstVarint(item, 10, 0L) != 0L
            if (cName.isBlank() && courseId.isBlank() && jumpUrl.isBlank()) return@mapNotNull null
            CareerRequiredCourse(
                name = cName,
                source = source,
                cover = cover,
                courseId = courseId,
                jumpUrl = jumpUrl,
                finished = finished,
            )
        }

        val detail = CareerNodeDetail(
            conditionText = RichText.career(ProtoBuf.firstString(detailMsg, 1)),
            introText = ProtoBuf.firstString(detailMsg, 2).trim(),
            upgradeText = RichText.career(ProtoBuf.firstString(detailMsg, 3)),
            rewardTitle = ProtoBuf.firstString(detailMsg, 6).trim(),
            upTitle = RichText.career(ProtoBuf.firstString(upMsg, 10)),
            requiredAttrs = requiredAttrs,
            requiredCredit = requiredCredit,
            requiredPayment = requiredPayment,
            requiredCourseTitle = requiredCourseTitle,
            requiredCourseSubtitle = requiredCourseSubtitle,
            requiredCourses = requiredCourses,
        )
        val legacyUnlockCost = ProtoBuf.firstVarint(m, 13, 0L)
        val effectiveUnlockCost = if (requiredPayment != null && requiredPayment.needPay && requiredPayment.cost > 0L) {
            requiredPayment.cost
        } else {
            legacyUnlockCost
        }
        return CareerNode(
            careerType = careerType,
            careerName = careerName,
            name = RichText.career(ProtoBuf.firstString(m, 1)),
            icon = ProtoBuf.firstString(m, 2),
            level = ProtoBuf.firstVarint(m, 3, 0L).toInt(),
            unlocked = ProtoBuf.firstVarint(m, 4, 0L) != 0L,
            isEquipped = ProtoBuf.firstVarint(m, 5, 0L) != 0L,
            promoted = ProtoBuf.firstVarint(m, 6, 0L) != 0L,
            detail = detail,
            isBlank = ProtoBuf.firstVarint(m, 8, 0L) != 0L,
            lockedIcon = ProtoBuf.firstString(m, 9),
            maxStars = ProtoBuf.firstVarint(m, 10, 0L).toInt(),
            curStars = ProtoBuf.firstVarint(m, 11, 0L).toInt(),
            canUnlock = ProtoBuf.firstVarint(m, 12, 0L) != 0L,
            unlockCost = effectiveUnlockCost,
            canGoStudy = ProtoBuf.firstVarint(m, 14, 0L) != 0L,
            canGoWork = ProtoBuf.firstVarint(m, 15, 0L) != 0L,
        )
    }
}

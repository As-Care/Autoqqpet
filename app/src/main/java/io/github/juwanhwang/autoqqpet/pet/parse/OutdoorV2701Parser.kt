package io.github.juwanhwang.autoqqpet.pet.parse

import io.github.juwanhwang.autoqqpet.net.Msg
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumCard
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumCardGroup
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumDetail
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumList
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSection
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSpecialCard
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumSummary
import io.github.juwanhwang.autoqqpet.pet.V2701CostItem
import io.github.juwanhwang.autoqqpet.pet.V2701DroppedCard
import io.github.juwanhwang.autoqqpet.pet.V2701HourglassStock
import io.github.juwanhwang.autoqqpet.pet.V2701PrereqCourse
import io.github.juwanhwang.autoqqpet.pet.V2701ProgressTiming
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701RewardItem
import io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade
import io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCollect
import io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer
import kotlin.math.abs

/**
 * 新版出门协议（v2701，`f100 = 4`）纯函数编解码器（零 Android / 网络依赖）。
 *
 * 严格按 QQ 9.3.95 真机反编译结论实现，重点规避外部资料的编码与解析缺陷：
 * 1. `0x9fc2_0` 刷新请求：免费 `f30=1, f31=0`；刷新券 `f30=1, f31=357L, f32=[{1:{1:6L}, 2:1L}]`；
 * 2. `0x9fc2_0` 回包 `f20` 为 `repeated BagItemWrapper`，遍历匹配 `f1.f1 == 6L`，取 `f1.f8.f2.f5`（兜底 `f1.f2.f5`）；
 * 3. `0x975f_1` `f16` 为 `repeated StoreItems`，完整遍历全部分组，按 `f6.f3.f1 > 0` 动态识别沙漏并读取 `wrapper.f7` 作为 `familyId`。
 */
object OutdoorV2701Parser {

    private val HOURS_RE = Regex("(\\d+)\\s*小时")
    private val MINS_RE = Regex("(\\d+)\\s*分(?:钟)?")
    private val SECS_RE = Regex("(\\d+)\\s*秒")
    private val CARD_FRACTION_RE = Regex("(\\d+)\\s*/\\s*(\\d+)")

    private fun parseSafe(body: ByteArray): Msg =
        if (body.isEmpty()) emptyMap() else runCatching { ProtoBuf.parseMessage(body) }.getOrDefault(emptyMap())

    // ———————————————— 纯函数请求编码 ————————————————

    /** 编码 `0x9fbf_0`（成长图鉴总览请求体 `o5/g`：`f1=petId, f2=tab(1学习/2职业/3活动)`）。 */
    fun collectionListReqBody(petId: String, tab: Int = V2701Proto.COLLECTION_TAB_JOB): ByteArray = pb {
        str(1, petId)
        num(2, tab.toLong())
    }

    /** 编码 `0x9fc0_0`（成长图鉴单册详情请求体 `o5/e`：`f1=petId, f2=albumId, f3=passThrough`）。 */
    fun collectionDetailReqBody(petId: String, albumId: String, passThrough: String = ""): ByteArray = pb {
        str(1, petId)
        str(2, albumId)
        if (passThrough.isNotEmpty()) str(3, passThrough)
    }

    /**
     * 编码 `0x9fc2_0`（打工委托列表 / 刷新请求体，`z5/b0` + `z5/p2` + `d7/a.java:2486`）。
     *
     * - 仅查询：`refresh=false, useTicket=false` → `f30=0, f31=0, f100=4`；
     * - 免费刷新：`refresh=true, useTicket=false` → `f30=1, f31=0, f100=4`（不带 `f32`）；
     * - 用刷新券：`useTicket=true` → `f30=1, f31=357L, f32=[{1:{1:6L}, 2:1L}], f100=4`。
     */
    fun workCatalogReqBody(
        petId: String,
        careerType: Long,
        hiredPetId: String = "",
        refresh: Boolean = false,
        useTicket: Boolean = false,
        ticketFamily: Long = V2701Proto.REFRESH_TICKET_FAMILY,
        ticketItemId: Long = V2701Proto.REFRESH_TICKET_ITEM_ID,
        ticketCount: Long = 1L,
        passThrough: String = "",
    ): ByteArray {
        val doRefresh = refresh || useTicket
        return pb {
            str(2, petId)
            if (hiredPetId.isNotEmpty()) str(3, hiredPetId)
            if (careerType > 0L) num(10, careerType)
            if (doRefresh) {
                num(30, 1L)
                if (useTicket) {
                    num(31, ticketFamily)
                    msg(32) {
                        msg(1) { num(1, ticketItemId) }
                        num(2, ticketCount.coerceAtLeast(1L))
                    }
                } else {
                    num(31, 0L)
                }
            } else {
                num(30, 0L)
                num(31, 0L)
            }
            num(100, V2701Proto.OUTDOOR_V2701)
            if (passThrough.isNotEmpty()) str(101, passThrough)
        }
    }

    /** 编码 `0x9fc1_0`（v2701 学习课程目录请求体，`z5/z`）。 */
    fun studyCatalogReqBody(
        petId: String,
        stage: Int = 0,
        grade: Int = 0,
        forceHighest: Boolean = false,
        passThrough: String = "",
    ): ByteArray = pb {
        str(2, petId)
        if (stage > 0) num(11, stage)
        if (grade > 0) num(12, grade)
        if (forceHighest) num(13, 1L)
        num(100, V2701Proto.OUTDOOR_V2701)
        if (passThrough.isNotEmpty()) str(101, passThrough)
    }

    /**
     * 编码 `0x975e_1`（v2701 开课 / 开工请求体）：
     * `f1=scene(6100/6400)`, `f2=petId`, `f3=""`, `[f4={1:hiredPetId, 2:hiredUin}]`, `[f6=name]`, `f8=eventId`, `f100=4`。
     * 注意 `f4.f1` 必须是 `hiredPetId`、`f4.f2` 必须是 `hiredUin`（写反会报 1000002）。
     */
    fun startEventReqBody(
        scene: Long,
        petId: String,
        eventId: String,
        name: String = "",
        hiredPetId: String = "",
        hiredUin: String = "",
        passThrough: String = "",
    ): ByteArray = pb {
        num(1, scene)
        str(2, petId)
        str(3, "")
        if (hiredPetId.isNotEmpty() || hiredUin.isNotEmpty()) {
            msg(4) {
                if (hiredPetId.isNotEmpty()) str(1, hiredPetId)
                if (hiredUin.isNotEmpty()) str(2, hiredUin)
            }
        }
        if (name.isNotEmpty()) str(6, name)
        str(8, eventId)
        num(100, V2701Proto.OUTDOOR_V2701)
        if (passThrough.isNotEmpty()) str(101, passThrough)
    }

    /** 编码 `0x975f_1`（v2701 进度轮询请求体）：`f1=storyId, f2=petId, f100=4`。 */
    fun progressReqBody(storyId: String, petId: String): ByteArray = pb {
        str(1, storyId)
        str(2, petId)
        num(100, V2701Proto.OUTDOOR_V2701)
    }

    /** 编码 `0x9760_1`（v2701 结算 / 召回请求体）：自然到期 `f2=6000, f4=0, f100=4`；召回 `f2=6000, f4=3, f100=4`。 */
    fun settleReqBody(storyId: String, petId: String, recall: Boolean = false): ByteArray = pb {
        str(1, storyId)
        num(2, V2701Proto.SETTLE_ACTION_V2701)
        str(3, petId)
        num(4, if (recall) V2701Proto.SETTLE_F4_RECALL else V2701Proto.SETTLE_F4_NATURAL)
        num(100, V2701Proto.OUTDOOR_V2701)
    }

    /** 编码 `0x9d9e_0`（使用加速沙漏请求体，支持单包批量 `count`）。 */
    fun useHourglassReqBody(
        petId: String,
        storyId: String,
        familyId: Long,
        itemId: Long,
        count: Int = 1,
        traceId: String,
    ): ByteArray = pb {
        str(1, petId)
        str(2, storyId)
        num(3, familyId)
        msg(4) {
            num(1, familyId)
            num(2, itemId)
            num(3, count.coerceAtLeast(1).toLong())
        }
        str(5, traceId)
    }

    // ———————————————— 响应解析 ————————————————

    /**
     * 解析 `0x9fc2_0`（打工委托目录回包 `z5/c0`）：
     * - `f1`=职业名、`f2`=星级、`f8`=careerType、`f9`=careerLevel、`f21`=免费刷新次数；
     * - `repeated f20`（`z5/f`）：遍历匹配 `f1.f1 == 6L`，取 `f1.f8.f2.f5`（兜底 `f1.f2.f5`）作为刷新券真实库存；
     * - `f10[]`：打工委托列表（补码负数消耗 `abs()`、`f4` 总收益与 `f12` 雇佣加成）。
     */
    fun workCatalog(body: ByteArray): V2701WorkCatalog {
        if (body.isEmpty()) return V2701WorkCatalog()
        val root = parseSafe(body)
        if (root.isEmpty()) return V2701WorkCatalog()

        var ticketCount = 0L
        var ticketFamily = V2701Proto.REFRESH_TICKET_FAMILY
        for (wrapper in ProtoBuf.repeated(root, 20)) {
            val bagItem = ProtoBuf.sub(wrapper, 1)
            val itemId = ProtoBuf.firstVarint(bagItem, 1, 0L)
            if (itemId != V2701Proto.REFRESH_TICKET_ITEM_ID) continue
            val count = extractBagItemCount(bagItem)
            if (count > ticketCount) ticketCount = count
            val fam = ProtoBuf.firstVarint(wrapper, 7, 0L)
            if (fam > 0L) ticketFamily = fam
        }

        val freeLeft = ProtoBuf.firstVarint(root, 21, 0L).toInt().coerceAtLeast(0)
        val offers = ProtoBuf.repeated(root, 10).mapNotNull { parseWorkOffer(it) }

        return V2701WorkCatalog(
            careerName = ProtoBuf.firstString(root, 1).trim(),
            starText = ProtoBuf.firstString(root, 2).trim(),
            careerType = ProtoBuf.firstVarint(root, 8, 0L),
            careerLevel = ProtoBuf.firstVarint(root, 9, 0L).toInt(),
            freeRefreshLeft = freeLeft,
            refreshTicketCount = ticketCount,
            offers = offers,
            refreshTicketFamily = ticketFamily,
            refreshTicketItemId = V2701Proto.REFRESH_TICKET_ITEM_ID,
        )
    }

    private fun parseSpecialCard(msg: Msg): V2701AlbumSpecialCard? {
        if (msg.isEmpty()) return null
        val cardId = ProtoBuf.firstString(msg, 1).trim()
        val cardType = ProtoBuf.firstVarint(msg, 2, 0L).toInt()
        val name = ProtoBuf.firstString(msg, 3).trim()
        val unlocked = ProtoBuf.firstVarint(msg, 5, 0L) != 0L
        val quality = ProtoBuf.firstVarint(msg, 6, 0L).toInt()
        val albumId = ProtoBuf.firstString(msg, 16).trim()
        if (cardId.isEmpty() && name.isEmpty() && cardType == 0 && !unlocked) return null
        return V2701AlbumSpecialCard(
            cardId = cardId,
            name = name,
            cardType = cardType,
            unlocked = unlocked,
            albumId = albumId,
            quality = quality,
        )
    }

    /** 解析 `0x9fbf_0`（成长图鉴总览回包 `o5/h`：`f1[]` 分区 → `f3[]` `o5/a` 单册进度 + `f6` `o5/d` 毕业证书）。 */
    fun collectionList(body: ByteArray, tab: Int = V2701Proto.COLLECTION_TAB_JOB): V2701AlbumList {
        if (body.isEmpty()) return V2701AlbumList(tab = tab)
        val root = parseSafe(body)
        if (root.isEmpty()) return V2701AlbumList(tab = tab)
        val albums = ArrayList<V2701AlbumSummary>()
        val sections = ArrayList<V2701AlbumSection>()
        for (section in ProtoBuf.repeated(root, 1)) {
            val sectionName = ProtoBuf.firstString(section, 1).trim()
            val sectionId = ProtoBuf.firstVarint(section, 2, 0L).toInt()
            val secAlbums = ArrayList<V2701AlbumSummary>()
            for (item in ProtoBuf.repeated(section, 3)) {
                val id = ProtoBuf.firstString(item, 1).trim()
                val name = ProtoBuf.firstString(item, 2).trim()
                if (id.isEmpty() && name.isEmpty()) continue
                val sum = V2701AlbumSummary(
                    albumId = id,
                    name = name,
                    unlocked = ProtoBuf.firstVarint(item, 4, 0L) != 0L,
                    collectedCount = ProtoBuf.firstVarint(item, 6, 0L).toInt().coerceAtLeast(0),
                    totalCount = ProtoBuf.firstVarint(item, 7, 0L).toInt().coerceAtLeast(0),
                    sectionName = sectionName,
                    sectionId = sectionId,
                )
                albums += sum
                secAlbums += sum
            }
            val specialCard = parseSpecialCard(ProtoBuf.sub(section, 6))
            if (sectionName.isNotEmpty() || secAlbums.isNotEmpty() || specialCard != null) {
                sections += V2701AlbumSection(
                    name = sectionName,
                    sectionId = sectionId,
                    albums = secAlbums,
                    specialCard = specialCard,
                )
            }
        }
        return V2701AlbumList(tab = tab, albums = albums, sections = sections)
    }

    /**
     * 解析 `0x9fc0_0`（成长图鉴单册详情回包 `o5/f`）：
     * - `f6`（`o5/d`）为特殊证书（如学园毕业证书）；
     * - `f7[]`（`o5/c` `CardGroup`）→ `f5[]`（`o5/d` `CollectionCard`），其中 `o5/d.f5 != 0L` 为已获得单卡
     *   （QQ 9.3.95 `pet_outdoor.apk` `b2/h.smali` / `l6/b.smali` 字节码实锤）；
     * - 当 `f7[]` 非空时直接统计精确单卡张数（如职业 23 组 × 3 = 69 张；学习每课 1 张结课证书），避免总览组数与单卡张数混淆。
     */
    fun collectionDetail(body: ByteArray, albumId: String): V2701AlbumDetail? {
        if (body.isEmpty()) return null
        val root = parseSafe(body)
        if (root.isEmpty()) return null
        val specialCard = parseSpecialCard(ProtoBuf.sub(root, 6))
        val groups = ProtoBuf.repeated(root, 7)
        var collectedCards = 0
        var totalCards = 0
        var collectedGroups = 0
        val parsedGroups = ArrayList<V2701AlbumCardGroup>(groups.size)
        for (g in groups) {
            val groupTitle = ProtoBuf.firstString(g, 1).trim()
            val groupSubtitle = ProtoBuf.firstString(g, 2).trim()
            val cards = ProtoBuf.repeated(g, 5)
            val parsedCards = ArrayList<V2701AlbumCard>(cards.size)
            var groupUnlocked = 0
            for (c in cards) {
                val unlocked = ProtoBuf.firstVarint(c, 5, 0L) != 0L
                if (unlocked) groupUnlocked++
                parsedCards += V2701AlbumCard(
                    cardId = ProtoBuf.firstString(c, 1).trim(),
                    cardType = ProtoBuf.firstVarint(c, 2, 0L).toInt(),
                    name = ProtoBuf.firstString(c, 3).trim(),
                    unlocked = unlocked,
                    quality = ProtoBuf.firstVarint(c, 6, 0L).toInt(),
                    isGildedFlag = ProtoBuf.firstVarint(c, 7, 0L) != 0L,
                    jumpUrl = ProtoBuf.firstString(c, 10).trim(),
                )
            }
            if (groupTitle.isNotEmpty() || parsedCards.isNotEmpty()) {
                parsedGroups += V2701AlbumCardGroup(
                    title = groupTitle,
                    subtitle = groupSubtitle,
                    cards = parsedCards,
                )
            }
            collectedCards += groupUnlocked
            totalCards += cards.size
            if (groupUnlocked > 0) collectedGroups++
        }
        val rawCol = ProtoBuf.firstVarint(root, 4, 0L).toInt().coerceAtLeast(0)
        val rawTot = ProtoBuf.firstVarint(root, 5, 0L).toInt().coerceAtLeast(0)
        if (totalCards <= 0 && rawTot <= 0 && specialCard == null) return null
        return V2701AlbumDetail(
            albumId = albumId,
            tab = ProtoBuf.firstVarint(root, 1, V2701Proto.COLLECTION_TAB_JOB.toLong()).toInt(),
            title = ProtoBuf.firstString(root, 2).trim(),
            subtitle = ProtoBuf.firstString(root, 3).trim(),
            rawCollected = rawCol,
            rawTotal = rawTot,
            collectedCards = if (totalCards > 0) collectedCards else rawCol,
            totalCards = if (totalCards > 0) totalCards else rawTot,
            groupCount = groups.size,
            collectedGroups = collectedGroups,
            specialCard = specialCard,
            cardGroups = parsedGroups,
        )
    }

    /**
     * 解析 `0x9760_1` 结算回包中的掉落纪念卡（`body.f1.f19` = `w5/b0`，`f11=是否掉卡, f12=p5/a CollectionCard`）。
     * [storyRoot] 为 `ProtoBuf.sub(parse(body), 1)`。
     */
    fun droppedCard(storyRoot: Msg): V2701DroppedCard? {
        val v2End = ProtoBuf.sub(storyRoot, 19)
        if (v2End.isEmpty()) return null
        if (ProtoBuf.firstVarint(v2End, 11, 0L) == 0L) return null
        val card = ProtoBuf.sub(v2End, 12)
        if (card.isEmpty()) return null
        val cardId = ProtoBuf.firstString(card, 1).trim()
        val name = ProtoBuf.firstString(card, 3).trim()
        val albumId = ProtoBuf.firstString(card, 16).trim()
        if (cardId.isEmpty() && name.isEmpty()) return null
        return V2701DroppedCard(
            albumId = albumId,
            cardId = cardId,
            name = name,
            quality = ProtoBuf.firstVarint(card, 6, 0L).toInt(),
            cardType = ProtoBuf.firstVarint(card, 2, 0L).toInt(),
        )
    }

    /** 解析 `0x9fc1_0`（学习课程目录回包 `z5/a0`）。 */
    fun studyCatalog(body: ByteArray): V2701StudyCatalog {
        if (body.isEmpty()) return V2701StudyCatalog()
        val root = parseSafe(body)
        if (root.isEmpty()) return V2701StudyCatalog()

        val school = ProtoBuf.sub(root, 1)
        val grades = ProtoBuf.repeated(school, 2).map { parseGrade(it) }
        val currentGrade = ProtoBuf.sub(school, 3).takeIf { it.isNotEmpty() }?.let { parseGrade(it) }
        val offers = ProtoBuf.repeated(root, 10).mapNotNull { parseStudyOffer(it) }

        return V2701StudyCatalog(
            schoolName = ProtoBuf.firstString(school, 1).trim(),
            stage = ProtoBuf.firstVarint(school, 6, 0L).toInt(),
            currentGrade = currentGrade,
            grades = grades,
            forceHighest = ProtoBuf.firstVarint(school, 8, 0L) != 0L,
            offers = offers,
        )
    }

    /**
     * 解析 `0x975f_1` 进度回包中的 `f19`（`z5/x1`：`f10..f14` 计时与加速扣减信息）。
     * 回包为空或 `f19` 不含任何计时字段时返回 `null`。
     */
    fun progressTiming(body: ByteArray): V2701ProgressTiming? {
        if (body.isEmpty()) return null
        val root = parseSafe(body)
        val detail = ProtoBuf.sub(root, 19)
        if (detail.isEmpty()) return null
        val hasAny = detail.containsKey(10) || detail.containsKey(11) || detail.containsKey(12) ||
            detail.containsKey(13) || detail.containsKey(14)
        if (!hasAny) return null
        return V2701ProgressTiming(
            startedAtSec = ProtoBuf.firstVarint(detail, 10, 0L),
            expectedEndAtSec = ProtoBuf.firstVarint(detail, 11, 0L),
            deductedSec = ProtoBuf.firstVarint(detail, 12, 0L).coerceAtLeast(0L),
            realEndAtSec = ProtoBuf.firstVarint(detail, 13, 0L),
            remainingSec = ProtoBuf.firstVarint(detail, 14, 0L).coerceAtLeast(0L),
            hasRemainingField = detail.containsKey(14),
        )
    }

    /**
     * 遍历 `0x975f_1` **`repeated f16`**，动态识别全部加速沙漏：
     * - 识别条件：`f6.f3.f1 (speedupSec) > 0` 且 `f3 (unusableReason) != 1`（非隐藏）且库存 `> 0`；
     * - 绝不硬编码 `itemId` / `familyId`，优先读取 `wrapper.f7` 作为真实 `familyId`（缺省兜底 [family]）；
     * - 仅保留 `unusableReason == 3` 等非隐藏不可用项（`usable = false`）供展示库存/恢复时间，实际使用时由策略层判 `canUseNow`。
     */
    fun progressHourglasses(body: ByteArray, family: Long = 0L): List<V2701HourglassStock> {
        if (body.isEmpty()) return emptyList()
        val root = parseSafe(body)
        if (root.isEmpty()) return emptyList()

        val byKey = LinkedHashMap<Pair<Long, Long>, V2701HourglassStock>()
        for (block in ProtoBuf.repeated(root, 16)) {
            for (wrapper in ProtoBuf.repeated(block, 2)) {
                val f6 = ProtoBuf.sub(wrapper, 6)
                val speedupSec = ProtoBuf.firstVarint(ProtoBuf.sub(f6, 3), 1, 0L).toInt()
                if (speedupSec <= 0) continue

                val unusableReason = ProtoBuf.firstVarint(wrapper, 3, 0L).toInt()
                if (unusableReason == 1) continue

                val bagItem = ProtoBuf.sub(wrapper, 1)
                val itemId = ProtoBuf.firstVarint(bagItem, 1, 0L)
                if (itemId <= 0L) continue

                val count = extractBagItemCount(bagItem)
                if (count <= 0L) continue

                val resolvedFamily = ProtoBuf.firstVarint(wrapper, 7, 0L).takeIf { it > 0L } ?: family
                val usable = if (wrapper.containsKey(2)) {
                    ProtoBuf.firstVarint(wrapper, 2, 0L) != 0L
                } else {
                    unusableReason == 0
                }
                val stock = V2701HourglassStock(
                    familyId = resolvedFamily,
                    itemId = itemId,
                    name = ProtoBuf.firstString(bagItem, 7).trim(),
                    desc = ProtoBuf.firstString(bagItem, 9).trim(),
                    additionalDesc = ProtoBuf.firstString(bagItem, 12).trim(),
                    effectLabel = ProtoBuf.firstString(wrapper, 8).trim(),
                    count = count,
                    usable = usable,
                    unusableReason = unusableReason,
                    useLimit = ProtoBuf.firstVarint(wrapper, 4, 0L).coerceAtLeast(0L),
                    usedCount = ProtoBuf.firstVarint(wrapper, 5, 0L).coerceAtLeast(0L),
                    speedupSec = speedupSec,
                    hasRecover = ProtoBuf.firstVarint(f6, 1, 0L) != 0L,
                    recoverEndTsSec = ProtoBuf.firstVarint(f6, 2, 0L).coerceAtLeast(0L),
                )
                val key = resolvedFamily to itemId
                val prev = byKey[key]
                if (prev == null || (stock.canUseNow && !prev.canUseNow) || stock.count > prev.count) {
                    byKey[key] = stock
                }
            }
        }
        return byKey.values.sortedWith(
            compareByDescending<V2701HourglassStock> { it.canUseNow }
                .thenByDescending { it.speedupSec }
                .thenByDescending { it.count }
                .thenBy { it.itemId },
        )
    }

    // ———————————————— 内部解析辅助 ————————————————

    /**
     * 统一读取 `BagItem`（`r5/b` / `o5/b`）持有数量：
     * 优先 `f8.f2.f5`（`MarketingEntries.Ownership.inBagCount`），兜底 `f2.f5`（非商城直挂 `Ownership.inBagCount`）。
     */
    internal fun extractBagItemCount(bagItem: Msg): Long {
        val shopCount = ProtoBuf.firstVarint(ProtoBuf.sub(ProtoBuf.sub(bagItem, 8), 2), 5, 0L)
        if (shopCount > 0L) return shopCount
        val directCount = ProtoBuf.firstVarint(ProtoBuf.sub(bagItem, 2), 5, 0L)
        return directCount.coerceAtLeast(0L)
    }

    private fun parseWorkOffer(msg: Msg): V2701WorkOffer? {
        val name = ProtoBuf.firstString(msg, 1).trim()
        val eventId = ProtoBuf.firstString(msg, 3).trim()
        if (eventId.isEmpty() && name.isEmpty()) return null

        val detail = ProtoBuf.sub(msg, 10)
        val btn = ProtoBuf.sub(detail, 30)
        val durationText = ProtoBuf.firstString(detail, 13).trim()
        val rawDurationSec = ProtoBuf.firstVarint(msg, 7, 0L)
        val durationSec = if (rawDurationSec > 0L) rawDurationSec else parseDurationSec(durationText)

        val isFatigue = ProtoBuf.firstVarint(detail, 20, 0L) != 0L
        val isSick = ProtoBuf.firstVarint(detail, 21, 0L) != 0L
        val fatigueDesc = ProtoBuf.firstString(detail, 22).trim()

        val ownerNeedCare = ProtoBuf.firstVarint(btn, 20, 0L) != 0L
        val hireeNeedCare = ProtoBuf.firstVarint(btn, 21, 0L) != 0L
        val toastMsg = ProtoBuf.firstString(btn, 23).trim()
        val buttonText = ProtoBuf.firstString(btn, 24).trim()
        val canDo = if (btn.containsKey(22)) {
            ProtoBuf.firstVarint(btn, 22, 0L) != 0L
        } else {
            !isSick && !ownerNeedCare && !hireeNeedCare && toastMsg.isEmpty() && buttonText != "未解锁"
        }

        val progressText = ProtoBuf.firstString(detail, 10).trim()
        val collect = parseWorkCollect(ProtoBuf.sub(detail, 17), progressText)

        return V2701WorkOffer(
            eventId = eventId,
            name = name,
            quality = ProtoBuf.firstVarint(msg, 6, 0L).toInt(),
            durationText = durationText,
            durationSec = durationSec,
            costs = parseCosts(ProtoBuf.sub(detail, 11)),
            rewards = parseRewards(ProtoBuf.sub(detail, 12)),
            isFatigue = isFatigue,
            isSick = isSick,
            fatigueDesc = fatigueDesc,
            canDo = canDo,
            ownerNeedCare = ownerNeedCare,
            hireeNeedCare = hireeNeedCare,
            toastMsg = toastMsg,
            buttonText = buttonText,
            uiTheme = ProtoBuf.firstString(msg, 8).trim(),
            progressText = progressText,
            collect = collect,
        )
    }

    /**
     * 解析 `WorkEventCollect`（`detail.f17` = `z5/s2`，口径与 QQ 9.3.95 `d7/a$i.smali` 字节码严格一致）：
     * - `f3[]`（`z5/u2` `WorkPostCard`）非空时统计 **`f2 != 0L`（已获得）** 张数，否则回退 `f1`；
     * - `f4` 为 **`serverCollected`（`true` 表示已集齐，`false` 表示未集齐）**；
     * - 若测试夹具/旧回包未下发 `f17` 但 `progressText` 写了 `纪念卡 X/Y` 或 `已集齐`，做兜底解析。
     */
    internal fun parseWorkCollect(collectMsg: Msg, progressText: String = ""): V2701WorkCollect {
        if (collectMsg.isNotEmpty()) {
            val cards = ProtoBuf.repeated(collectMsg, 3)
            val collected = if (cards.isNotEmpty()) {
                cards.count { ProtoBuf.firstVarint(it, 2, 0L) != 0L }
            } else {
                ProtoBuf.firstVarint(collectMsg, 1, 0L).toInt().coerceAtLeast(0)
            }
            val rawMax = ProtoBuf.firstVarint(collectMsg, 2, 0L).toInt().coerceAtLeast(0)
            val maxCount = if (rawMax > 0) rawMax else cards.size
            val serverCollected = ProtoBuf.firstVarint(collectMsg, 4, 0L) != 0L
            val jumpUrl = ProtoBuf.firstString(collectMsg, 5).trim()
            return V2701WorkCollect(
                collectedCount = collected,
                maxCount = maxCount,
                serverCollected = serverCollected,
                jumpUrl = jumpUrl,
                present = true,
            )
        }
        if (progressText.contains("纪念卡")) {
            val m = CARD_FRACTION_RE.find(progressText)
            if (m != null) {
                val got = m.groupValues[1].toIntOrNull()?.coerceAtLeast(0) ?: 0
                val total = m.groupValues[2].toIntOrNull()?.coerceAtLeast(0) ?: 0
                return V2701WorkCollect(
                    collectedCount = got,
                    maxCount = total,
                    serverCollected = total > 0 && got >= total,
                    present = true,
                )
            }
            if (progressText.contains("已集齐")) {
                return V2701WorkCollect(collectedCount = 3, maxCount = 3, serverCollected = true, present = true)
            }
        }
        return V2701WorkCollect()
    }

    private fun parseGrade(msg: Msg): V2701SchoolGrade = V2701SchoolGrade(
        name = ProtoBuf.firstString(msg, 1).trim(),
        locked = ProtoBuf.firstVarint(msg, 2, 0L) != 0L,
        graduated = ProtoBuf.firstVarint(msg, 3, 0L) != 0L,
        currentCredit = ProtoBuf.firstVarint(msg, 4, 0L),
        targetCredit = ProtoBuf.firstVarint(msg, 5, 0L),
        grade = ProtoBuf.firstVarint(msg, 6, 0L).toInt(),
    )

    private fun parseStudyOffer(msg: Msg): V2701StudyOffer? {
        val name = ProtoBuf.firstString(msg, 1).trim()
        val eventId = ProtoBuf.firstString(msg, 3).trim()
        if (eventId.isEmpty() && name.isEmpty()) return null

        val locked = ProtoBuf.firstVarint(msg, 4, 0L) != 0L
        val detail = ProtoBuf.sub(msg, 10)
        val btn = ProtoBuf.sub(detail, 30)
        val durationText = ProtoBuf.firstString(detail, 13).trim()
        // 0x9fc1_0 中 msg.f7 实际是 string uiTheme，时长优先由 detail.f13 解析，仅缺失时兼容 varint f7
        val durationSec = parseDurationSec(durationText).takeIf { it > 0L } ?: ProtoBuf.firstVarint(msg, 7, 0L)
        val isFatigue = ProtoBuf.firstVarint(detail, 20, 0L) != 0L
        val fatigueDesc = ProtoBuf.firstString(detail, 22).trim()

        val prereqMsg = ProtoBuf.sub(ProtoBuf.sub(detail, 16), 11)
        val prereq = if (prereqMsg.isNotEmpty()) {
            V2701PrereqCourse(
                eventId = ProtoBuf.firstString(prereqMsg, 1).trim(),
                stage = ProtoBuf.firstVarint(prereqMsg, 2, 0L).toInt(),
                grade = ProtoBuf.firstVarint(prereqMsg, 3, 0L).toInt(),
                name = ProtoBuf.firstString(prereqMsg, 4).trim(),
            )
        } else {
            null
        }

        val ownerNeedCare = ProtoBuf.firstVarint(btn, 20, 0L) != 0L
        val toastMsg = ProtoBuf.firstString(btn, 23).trim()
        val buttonText = ProtoBuf.firstString(btn, 24).trim()
        val canDo = if (btn.containsKey(22)) {
            ProtoBuf.firstVarint(btn, 22, 0L) != 0L
        } else {
            !locked && !ownerNeedCare && toastMsg.isEmpty() && buttonText != "未解锁"
        }

        val processMsg = ProtoBuf.sub(detail, 14)
        val completedLessons = ProtoBuf.firstVarint(processMsg, 1, 0L).toInt().coerceAtLeast(0)
        val totalLessons = ProtoBuf.firstVarint(processMsg, 2, 0L).toInt().coerceAtLeast(0)
        val isCompleted = ProtoBuf.firstVarint(processMsg, 4, 0L) != 0L

        return V2701StudyOffer(
            eventId = eventId,
            name = name,
            locked = locked,
            attrTagIds = parsePackedVarints(msg, 5),
            durationText = durationText,
            durationSec = durationSec,
            costs = parseCosts(ProtoBuf.sub(detail, 11)),
            rewards = parseRewards(ProtoBuf.sub(detail, 12)),
            completedLessons = completedLessons,
            totalLessons = totalLessons,
            isCompleted = isCompleted,
            prereq = prereq,
            canDo = canDo,
            ownerNeedCare = ownerNeedCare,
            toastMsg = toastMsg,
            buttonText = buttonText,
            recommended = ProtoBuf.firstVarint(msg, 6, 0L) != 0L,
            uiTheme = ProtoBuf.firstString(msg, 7).trim(),
            careerHint = ProtoBuf.firstString(msg, 8).trim(),
            progressText = ProtoBuf.firstString(detail, 10).trim(),
            isFatigue = isFatigue,
            fatigueDesc = fatigueDesc,
        )
    }

    private fun parseCosts(group: Msg): List<V2701CostItem> =
        ProtoBuf.repeated(group, 2).map { item ->
            val raw = ProtoBuf.firstVarint(item, 3, 0L)
            V2701CostItem(
                name = ProtoBuf.firstString(item, 1).trim(),
                amount = if (raw == Long.MIN_VALUE) Long.MAX_VALUE else abs(raw),
            )
        }

    private fun parseRewards(group: Msg): List<V2701RewardItem> =
        ProtoBuf.repeated(group, 2).map { item ->
            V2701RewardItem(
                code = ProtoBuf.firstString(item, 1).trim(),
                name = ProtoBuf.firstString(item, 2).trim(),
                totalAmount = ProtoBuf.firstVarint(item, 4, 0L).coerceAtLeast(0L),
                hireBonusAmount = ProtoBuf.firstVarint(item, 12, 0L).coerceAtLeast(0L),
                rewardType = ProtoBuf.firstVarint(item, 10, 0L).toInt(),
                label = ProtoBuf.firstString(item, 7).trim(),
            )
        }

    private fun parsePackedVarints(msg: Msg, field: Int): List<Int> {
        val values = msg[field] ?: return emptyList()
        val out = ArrayList<Int>()
        for (wv in values) {
            when (wv.wireType) {
                ProtoBuf.WIRE_VARINT -> out.add((wv.value as Long).toInt())
                ProtoBuf.WIRE_LEN -> {
                    val bytes = wv.value as? ByteArray ?: continue
                    var pos = 0
                    while (pos < bytes.size) {
                        var v = 0L
                        var shift = 0
                        while (pos < bytes.size) {
                            val b = bytes[pos++].toInt() and 0xFF
                            v = v or ((b and 0x7F).toLong() shl shift)
                            if ((b and 0x80) == 0) break
                            shift += 7
                            if (shift > 63) break
                        }
                        out.add(v.toInt())
                    }
                }
            }
        }
        return out
    }

    /** 解析时长文本为秒数（兼容 `"45分钟"`、`"240分钟"`、`"2小时"`、`"1小时30分钟"`、`"90秒"`）。 */
    internal fun parseDurationSec(text: String): Long {
        if (text.isBlank()) return 0L
        val hours = HOURS_RE.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val mins = MINS_RE.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val secs = SECS_RE.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        return hours * 3600L + mins * 60L + secs
    }
}

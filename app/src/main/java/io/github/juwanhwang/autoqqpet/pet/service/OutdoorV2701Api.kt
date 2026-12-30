package io.github.juwanhwang.autoqqpet.pet.service

import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.pet.StartedStory
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumDetail
import io.github.juwanhwang.autoqqpet.pet.V2701AlbumList
import io.github.juwanhwang.autoqqpet.pet.V2701Proto
import io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog
import io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog
import io.github.juwanhwang.autoqqpet.pet.parse.OutdoorV2701Parser
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers

/**
 * v2701 新版出门协议（`OUTDOOR_V2701 = 4`）服务层封装：
 * - `0x9fc1_0` 学习课程目录（只读）；
 * - `0x9fc2_0` 打工委托目录（只读）与刷新（one-shot 写，免费 `f30=1,f31=0` / 刷新券 `f30=1,f31=357,f32=[{1:{1:6},2:1}]`）；
 * - `0x975e_1` v2701 开课/开工（one-shot 写，`f8=eventId, f100=4`，`f4={1:hiredPetId, 2:hiredUin}`）。
 */
class OutdoorV2701Api(private val s: PetSession) {

    /** `0x9fbf_0`：读取成长图鉴总览列表（只读；默认 `tab=2` 职业纪念卡）。 */
    fun collectionList(tab: Int = V2701Proto.COLLECTION_TAB_JOB): V2701AlbumList =
        OutdoorV2701Parser.collectionList(
            s.read(
                Commands.COLLECTION_V2701_LIST,
                collectionListBody(petId = s.ensurePetId(), tab = tab),
            ),
            tab = tab,
        )

    /** `0x9fc0_0`：读取单册成长图鉴精确单卡进度（只读，按 `albumId` 返回每组单卡解锁真值）。 */
    fun collectionDetail(albumId: String, passThrough: String = ""): V2701AlbumDetail? {
        if (albumId.isBlank()) return null
        return OutdoorV2701Parser.collectionDetail(
            s.read(
                Commands.COLLECTION_V2701_DETAIL,
                collectionDetailBody(petId = s.ensurePetId(), albumId = albumId, passThrough = passThrough),
            ),
            albumId = albumId,
        )
    }

    /** `0x9fc1_0`：读取 v2701 学习课程目录（只读）。 */
    fun studyCatalog(
        stage: Int = 0,
        grade: Int = 0,
        forceHighest: Boolean = false,
        passThrough: String = "",
    ): V2701StudyCatalog = OutdoorV2701Parser.studyCatalog(
        s.read(
            Commands.STUDY_V2701_CATALOG,
            studyCatalogBody(
                petId = s.ensurePetId(),
                stage = stage,
                grade = grade,
                forceHighest = forceHighest,
                passThrough = passThrough,
            ),
        ),
    )

    /** `0x9fc2_0`：读取当前职业 4 张打工委托与免费/刷新券库存（只读，不消耗刷新）。 */
    fun workCatalog(
        careerType: Long,
        hiredPetId: String = "",
        passThrough: String = "",
    ): V2701WorkCatalog = OutdoorV2701Parser.workCatalog(
        s.read(
            Commands.WORK_V2701_CATALOG,
            workCatalogBody(
                petId = s.ensurePetId(),
                careerType = careerType,
                hiredPetId = hiredPetId,
                refresh = false,
                useTicket = false,
                passThrough = passThrough,
            ),
        ),
    )

    /**
     * `0x9fc2_0`：刷新当前职业打工委托（one-shot 写包，绝不可重试重发）。
     * - [useTicket] = false：消耗每日免费刷新（`f30=1, f31=0`）；
     * - [useTicket] = true：消耗委托刷新券（`f30=1, f31=357L, f32=[{1:{1:6L}, 2:1L}]`）。
     */
    fun refreshWorkOffers(
        careerType: Long,
        useTicket: Boolean,
        hiredPetId: String = "",
        passThrough: String = "",
    ): V2701WorkCatalog = OutdoorV2701Parser.workCatalog(
        s.write(Commands.WORK_V2701_CATALOG) {
            workCatalogBody(
                petId = s.ensurePetId(),
                careerType = careerType,
                hiredPetId = hiredPetId,
                refresh = true,
                useTicket = useTicket,
                passThrough = passThrough,
            )
        },
    )

    /**
     * `0x975e_1`：v2701 开课 / 开工（one-shot 写包，`f8 = eventId`, `f100 = 4`）。
     * [hired] 沿用全仓统一顺序 `(好友 uin, 好友 petId)`，wire 编码严格输出 `f4 = {1: hired.second, 2: hired.first}`。
     * 回包直接走 [Parsers.startedStory]，缺 `f6` 也不丢失有效 `storyId`。
     */
    fun startEvent(
        scene: Long,
        eventId: String,
        hired: Pair<String, String>? = null,
        passThrough: String = "",
        name: String = "",
    ): StartedStory = Parsers.startedStory(
        s.write(Commands.STORY_START) {
            startEventBody(
                scene = scene,
                petId = s.ensurePetId(),
                eventId = eventId,
                hired = hired,
                passThrough = passThrough,
                name = name,
            )
        },
    )

    companion object {
        fun collectionListBody(
            petId: String,
            tab: Int = V2701Proto.COLLECTION_TAB_JOB,
        ): ByteArray = OutdoorV2701Parser.collectionListReqBody(petId = petId, tab = tab)

        fun collectionDetailBody(
            petId: String,
            albumId: String,
            passThrough: String = "",
        ): ByteArray = OutdoorV2701Parser.collectionDetailReqBody(
            petId = petId,
            albumId = albumId,
            passThrough = passThrough,
        )

        fun studyCatalogBody(
            petId: String,
            stage: Int = 0,
            grade: Int = 0,
            forceHighest: Boolean = false,
            passThrough: String = "",
        ): ByteArray = OutdoorV2701Parser.studyCatalogReqBody(
            petId = petId,
            stage = stage,
            grade = grade,
            forceHighest = forceHighest,
            passThrough = passThrough,
        )

        fun workCatalogBody(
            petId: String,
            careerType: Long,
            hiredPetId: String = "",
            refresh: Boolean = false,
            useTicket: Boolean = false,
            passThrough: String = "",
        ): ByteArray = OutdoorV2701Parser.workCatalogReqBody(
            petId = petId,
            careerType = careerType,
            hiredPetId = hiredPetId,
            refresh = refresh,
            useTicket = useTicket,
            ticketFamily = Proto.REFRESH_TICKET_FAMILY,
            ticketItemId = Proto.REFRESH_TICKET_ITEM_ID,
            ticketCount = 1L,
            passThrough = passThrough,
        )

        fun startEventBody(
            scene: Long,
            petId: String,
            eventId: String,
            hired: Pair<String, String>? = null,
            passThrough: String = "",
            name: String = "",
        ): ByteArray = OutdoorV2701Parser.startEventReqBody(
            scene = scene,
            petId = petId,
            eventId = eventId,
            name = name,
            hiredPetId = hired?.second.orEmpty(),
            hiredUin = hired?.first.orEmpty(),
            passThrough = passThrough,
        )
    }
}

package io.github.juwanhwang.autoqqpet.pet.parse

import io.github.juwanhwang.autoqqpet.net.Msg
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.BathItem
import io.github.juwanhwang.autoqqpet.pet.DailyExp
import io.github.juwanhwang.autoqqpet.pet.DailyGift
import io.github.juwanhwang.autoqqpet.pet.DailyShareArk
import io.github.juwanhwang.autoqqpet.pet.DailyShareClaim
import io.github.juwanhwang.autoqqpet.pet.DailySharePanel
import io.github.juwanhwang.autoqqpet.pet.DailyShareStatus
import io.github.juwanhwang.autoqqpet.pet.DiaryEntry
import io.github.juwanhwang.autoqqpet.pet.ItemStack
import io.github.juwanhwang.autoqqpet.pet.ExpTask
import io.github.juwanhwang.autoqqpet.pet.HiredNotice
import io.github.juwanhwang.autoqqpet.pet.LikeVisitor
import io.github.juwanhwang.autoqqpet.pet.Mail
import io.github.juwanhwang.autoqqpet.pet.SparkEntry
import io.github.juwanhwang.autoqqpet.pet.SparkStage
import io.github.juwanhwang.autoqqpet.pet.StoryEntry
import io.github.juwanhwang.autoqqpet.pet.StoryOutcome
import io.github.juwanhwang.autoqqpet.pet.VipGift
import io.github.juwanhwang.autoqqpet.pet.CareerInfo
import io.github.juwanhwang.autoqqpet.pet.CoinBag
import io.github.juwanhwang.autoqqpet.pet.FoodItem
import io.github.juwanhwang.autoqqpet.pet.FriendStatus
import io.github.juwanhwang.autoqqpet.pet.OwnPetProfile
import io.github.juwanhwang.autoqqpet.pet.PKPower
import io.github.juwanhwang.autoqqpet.pet.PageRules
import io.github.juwanhwang.autoqqpet.pet.PetValues
import io.github.juwanhwang.autoqqpet.pet.Reward
import io.github.juwanhwang.autoqqpet.pet.SceneOption
import io.github.juwanhwang.autoqqpet.pet.Settlement
import io.github.juwanhwang.autoqqpet.pet.StartedStory
import io.github.juwanhwang.autoqqpet.pet.StoryProgress
import io.github.juwanhwang.autoqqpet.pet.StoryStatus

/**
 * 回包解析（纯函数，不碰 bridge/Android，单元测试直接喂字节）。
 *
 * 两类写法，注释里分清：
 *  - **按字段号**：字段布局已真机实测（profile/数值/状态/目录/规则……）；
 *  - **按内容**：命令含义已定、但字段号没完整记下来的（结算明细、进度叙事、福袋、好友状态文案）——
 *    按“文本形如 X +N”“含‘雇佣’‘上限’”去认，宁可漏也不错认。
 */
object Parsers {

    private fun parse(b: ByteArray): Msg = if (b.isEmpty()) emptyMap() else ProtoBuf.parseMessage(b)

    /** 0x99f2：field1=profile{f1=名, f5=uin, f8=petId}。null=没开通/缺 petId。 */
    fun ownProfile(body: ByteArray): OwnPetProfile? {
        val p = ProtoBuf.sub(parse(body), 1)
        val petId = ProtoBuf.firstString(p, 8).trim()
        if (petId.isEmpty()) return null
        return OwnPetProfile(ProtoBuf.firstString(p, 5).trim(), petId, ProtoBuf.firstString(p, 1).trim())
    }

    /** 0x96f2：root.f1 → {f1..f5 各 {f3=float}}=心情/体力/清洁/综合/金币。 */
    fun displayRoot(body: ByteArray): Msg = ProtoBuf.sub(parse(body), 1)

    fun currentOf(root: Msg, field: Int): Double = ProtoBuf.firstFloat(ProtoBuf.sub(root, field), 3)

    /** 消耗饼干前须分清真正的 0 和缺字段，后者不能当成饿了。 */
    fun hungerOrNull(root: Msg): Double? =
        ProtoBuf.firstFloat(ProtoBuf.sub(root, 2), 3, Double.NaN).takeIf { it in 0.0..100.0 }

    fun values(common: Msg, gold: Msg?): PetValues = PetValues(
        feel = currentOf(common, 1), hunger = currentOf(common, 2), clean = currentOf(common, 3),
        total = currentOf(common, 4), gold = gold?.let { currentOf(it, 5) } ?: 0.0,
    )

    /** 0x9949：根 f4 重复 {f1=余量,f2=resourceId,f3=名,f4=foodId}。 */
    fun foods(body: ByteArray): List<FoodItem> = ProtoBuf.repeated(parse(body), 4).map {
        FoodItem(ProtoBuf.firstString(it, 4), ProtoBuf.firstString(it, 3), ProtoBuf.firstVarint(it, 1), ProtoBuf.firstVarint(it, 2))
    }

    /** 0x9bf1：根 f1 重复 {f1=名,f2=itemId,f5=价,f6=清洁,f12=心情}。 */
    fun bathItems(body: ByteArray): List<BathItem> = ProtoBuf.repeated(parse(body), 1).map {
        BathItem(
            ProtoBuf.firstString(it, 2), ProtoBuf.firstString(it, 1), ProtoBuf.firstVarint(it, 5),
            ProtoBuf.firstVarint(it, 6), ProtoBuf.firstVarint(it, 12),
        )
    }

    /** 0x9bf2：根 f1 {f1 重复 {f1=itemId,f2=数量}}。 */
    fun bathInventory(body: ByteArray): Map<String, Long> =
        ProtoBuf.repeated(ProtoBuf.sub(parse(body), 1), 1).associate { ProtoBuf.firstString(it, 1) to ProtoBuf.firstVarint(it, 2) }

    /** 0x975a：root.f2=storyId；root.f1={1:状态,2:剩余,3:总,4:开始,5:recallable,7:deductedSec,30:outdoorVersion}；root.f101.f1=serverVersion。 */
    fun storyStatus(body: ByteArray): StoryStatus {
        val root = parse(body)
        val d = ProtoBuf.sub(root, 1)
        return StoryStatus(
            storyId = ProtoBuf.firstString(root, 2),
            stateCode = ProtoBuf.firstVarint(d, 1),
            remainingSeconds = ProtoBuf.firstVarint(d, 2),
            durationSeconds = ProtoBuf.firstVarint(d, 3),
            startedAt = ProtoBuf.firstVarint(d, 4),
            recallable = ProtoBuf.firstVarint(d, 5) != 0L,
            deductedSeconds = ProtoBuf.firstVarint(d, 7).coerceAtLeast(0L),
            outdoorVersion = ProtoBuf.firstVarint(d, 30).toInt().coerceAtLeast(0),
            serverVersion = ProtoBuf.firstVarint(ProtoBuf.sub(root, 101), 1).toInt().coerceAtLeast(0),
        )
    }

    /** 0x975e 回包：f1=storyId；f4={1:state,2:总秒,3:剩余秒,4:开始秒}（抓包实测 2026-10-14 19:50:11）。空回包 → 空 storyId。 */
    fun startedStory(body: ByteArray): StartedStory {
        if (body.isEmpty()) return StartedStory("")
        val root = parse(body)
        val t = ProtoBuf.sub(root, 4)
        return StartedStory(
            ProtoBuf.firstString(root, 1), ProtoBuf.firstVarint(t, 1), ProtoBuf.firstVarint(t, 2),
            ProtoBuf.firstVarint(t, 3), ProtoBuf.firstVarint(t, 4),
        )
    }

    /** 0x9ab2 目录：根 f1 重复 {f1 名,f6 消耗,f7 时长,f8 收获,f10/f14 描述,f15 “+N点”,f50 canDo,f51 原因,f52 subEvent}。 */
    fun sceneOptions(body: ByteArray): List<SceneOption> = ProtoBuf.repeated(parse(body), 1).map {
        SceneOption(
            name = ProtoBuf.firstString(it, 1),
            subEventType = ProtoBuf.firstVarint(it, 52),
            canDo = ProtoBuf.firstVarint(it, 50) != 0L,
            cost = ProtoBuf.firstString(it, 6),
            duration = ProtoBuf.firstString(it, 7),
            reward = ProtoBuf.firstString(it, 8),
            unavailableReason = ProtoBuf.firstString(it, 51),
            extra = ProtoBuf.firstString(it, 15),
            description = textOf(it, 14).ifBlank { textOf(it, 10) },
            wageRange = ProtoBuf.firstString(it, 12),
        )
    }

    /** 同字段号在岗位上放图标二进制、在冒险上放中文描述：乱码一律当空。 */
    private fun textOf(msg: Msg, field: Int): String {
        val raw = ProtoBuf.firstBytes(msg, field)
        if (raw.isEmpty()) return ""
        val s = String(raw, Charsets.UTF_8)
        val bad = s.count { it == '\uFFFD' || (it.code < 0x20 && it != '\n') || it.code in 0x80..0x7ff }
        return if (bad == 0) s.trim() else ""
    }

    /** 0x9b60(f1=6100) 学园阶段：resp f4。 */
    fun schoolStage(body: ByteArray): Long = ProtoBuf.firstVarint(parse(body), 4)

    /** 0x9b60(f1=6400) 职业：resp f1 重复 {f1 名,f4 状态,f5 文案,f20 type}。 */
    fun careers(body: ByteArray): List<CareerInfo> = ProtoBuf.repeated(parse(body), 1).map {
        CareerInfo(ProtoBuf.firstString(it, 1), ProtoBuf.firstVarint(it, 20), ProtoBuf.firstVarint(it, 4), ProtoBuf.firstString(it, 5))
    }

    /** 0x96a4：f1=trace(JSON 含 count)，f2*=event{f1=path{1:page,2:eventType,3:subEvent}}。 */
    fun pageRules(body: ByteArray): PageRules {
        val root = parse(body)
        val trace = ProtoBuf.firstString(root, 1)
        val count = Regex("\"count\"\\s*:\\s*(-?\\d+)").find(trace)?.groupValues?.get(1)?.toIntOrNull()
        val paths = ProtoBuf.repeated(root, 2).mapNotNull { ev ->
            val p = ProtoBuf.sub(ev, 1)
            if (p.isEmpty()) null else Triple(ProtoBuf.firstVarint(p, 1), ProtoBuf.firstVarint(p, 2), ProtoBuf.firstVarint(p, 3))
        }
        return PageRules(trace, count, paths)
    }

    /** 0x9ad4：只有**自身**响应 info#4 是战力（#3 主导属性）；好友响应字段含义未定 → 0 表示不知道。 */
    fun pkPower(petId: String, body: ByteArray): PKPower {
        val info = ProtoBuf.sub(parse(body), 1)
        val selfShape = ProtoBuf.firstBytes(info, 4).isNotEmpty() || ProtoBuf.firstVarint(info, 4) > 0
        return if (selfShape) PKPower(petId, ProtoBuf.firstVarint(info, 4), ProtoBuf.firstVarint(info, 3)) else PKPower(petId, 0, 0)
    }

    /** PK 好友池一页。 */
    data class PkPage(
        val items: List<PkItem>,
        val cursor: ProtoBuf.WireValue?,
        val hasMore: Boolean,
        /** 本页被过滤掉的陌生人数量（`f8 isStranger = 1`，见 `pet_friend.apk` `Lk4/d;.l`）。 */
        val filteredStrangers: Int = 0,
    )
    data class PkItem(
        val uin: String,
        val petId: String,
        val powerF3: Long,
        val powerF4: Long,
        val nick: String,
        val bagId: String = "",
        val isStranger: Boolean = false,
        val petName: String = "",
        /** 0x985d_0(source=7) f7：不可雇状态文案（非空时服务端禁止雇为保镖）。 */
        val statusDesc: String = "",
        /** 0x985d_0(source=7) f15：服务端下发的 PK 保镖雇佣费用（金币）。 */
        val pkGuardHireGold: Long = 0L,
        /** 0x985d_0(source=7) f17：当前保镖契约剩余秒数（>0 表示正被聘为保镖）。 */
        val pkGuardLeftTs: Long = 0L,
        /** 0x985d_0(source=7) f22：当前保镖雇主 UIN（等于自己时可免费复用）。 */
        val pkGuardHirerUin: String = "",
    )

    /**
     * 0x985d：f1 重复记录（反编译 `pet_friend.apk` `Lk4/d;` 定案）：
     *  - `f1` = Profile `{f1 宠物名, f5 uin 串, f8 petId, f11 品种名}`；
     *  - `f2` = UserProfile `{f1 uin varint, f2 QQ 昵称}`；
     *  - `f7` = 状态文案；`f8` = `isStranger`（1 = 广场推荐陌生人，0/缺省 = 真实好友）；
     *  - `f14` = power `{f3, f4}`；`f21` = 福袋标记。
     * 顶层 `f2` = cursor，`f3` = hasMore。
     *
     * [requirePetId]=true（默认，用于 PK/雇佣/代照顾/摸好友等需 petId 的场景）；
     * [requirePetId]=false（用于踩踩名册：0x985b_0 只需要 uin，避免缺 petId 的好友被丢弃导致漏踩）；
     * [excludeStrangers]=true（默认：过滤 `f8=1` 陌生人，绝不把推荐广场里的陌生人混进好友名册）。
     */
    fun pkPage(body: ByteArray, requirePetId: Boolean = true, excludeStrangers: Boolean = true): PkPage {
        val root = parse(body)
        var filteredStrangers = 0
        val items = ProtoBuf.repeated(root, 1).mapNotNull {
            val isStranger = ProtoBuf.firstVarint(it, 8) > 0L
            if (excludeStrangers && isStranger) {
                filteredStrangers++
                return@mapNotNull null
            }
            val profile = ProtoBuf.sub(it, 1)
            val user = ProtoBuf.sub(it, 2)
            val power = ProtoBuf.sub(it, 14)
            val petId = ProtoBuf.firstString(profile, 8).trim()
            val userUin = uinOf(user, 1)
            val uin = userUin.ifEmpty { uinOf(profile, 5) }
            if ((requirePetId && petId.isEmpty()) || uin.isEmpty() || uin == "0") null
            else PkItem(
                uin, petId, ProtoBuf.firstVarint(power, 3), ProtoBuf.firstVarint(power, 4),
                if (userUin.isNotEmpty()) ProtoBuf.firstString(user, 2).ifBlank { ProtoBuf.firstString(profile, 1) }
                else ProtoBuf.firstString(profile, 1).ifBlank { ProtoBuf.firstString(user, 2) },
                bagId = bagIdOf(ProtoBuf.firstBytes(it, 21)),
                isStranger = isStranger,
                petName = ProtoBuf.firstString(profile, 1).trim(),
                statusDesc = ProtoBuf.firstString(it, 7).trim(),
                pkGuardHireGold = ProtoBuf.firstVarint(it, 15),
                pkGuardLeftTs = ProtoBuf.firstVarint(it, 17),
                pkGuardHirerUin = uinOf(it, 22),
            )
        }
        return PkPage(items, root[2]?.firstOrNull(), ProtoBuf.firstVarint(root, 3) > 0, filteredStrangers)
    }

    /** uin 有时是串（新形态 `.1.5`）有时是 varint：两种都认，只收纯数字。 */
    private fun uinOf(m: Msg, field: Int): String {
        val v = ProtoBuf.firstVarint(m, field)
        if (v > 0) return v.toString()
        return ProtoBuf.firstString(m, field).trim().takeIf { t -> t.isNotEmpty() && t.all { c -> c.isDigit() } }.orEmpty()
    }

    private val BAG_IN_TEXT = Regex("6[1-9]00-[0-9A-Za-z_\\-]{4,80}")

    private val STRUCTURED_BAG_ID = Regex("^[0-9A-Za-z_\\-]{8,96}$")

    /**
     * 福袋标记 `.21` → 袋 id。线上形如 `⏎16100-<hash>`：其实是子消息 `{1:"6100-<hash>"}`（0x0a=字段1、0x31=长度）；
     * 交接里“去掉换行与前导 1”是把它当文本看的等价读法。两种都认：先按子消息取 f1（支持任意场景/活动前缀），
     * 失败再按文本剥 `\n` 与前导 `1`。
     */
    fun bagIdOf(raw: ByteArray): String {
        if (raw.isEmpty()) return ""
        runCatching { ProtoBuf.parseMessage(raw) }.getOrNull()?.let { m ->
            val f1 = ProtoBuf.firstString(m, 1).trim()
            if (f1.contains('-') && STRUCTURED_BAG_ID.matches(f1)) return f1
        }
        var t = String(raw, Charsets.UTF_8).trim { it == '\n' || it == '\r' || it.isWhitespace() }
        if (t.startsWith("1") && BAG_ID.matches(t.substring(1))) t = t.substring(1)
        return if (BAG_ID.matches(t)) t else BAG_IN_TEXT.find(t)?.value.orEmpty()
    }

    /**
     * 0x9875 好友状态。字段 f1.1=每日被雇佣上限 是抓包对齐过的；阻断文案按内容收（f1.6 是“已达上限”，
     * 忙碌文案的位置没记下来），所以文案部分扫整棵树。
     */
    fun friendStatus(body: ByteArray): FriendStatus {
        val root = parse(body)
        val cap = ProtoBuf.firstVarint(ProtoBuf.sub(root, 1), 1).toInt()
        val notices = ProtoBuf.strings(body).map { it.second.trim() }
            .filter { s ->
                s.isNotEmpty() && s.length <= 60 &&
                    listOf("雇佣", "被雇", "上限", "已满", "无法继续", "不能再", "稍后", "正在", "明天", "明日").any { s.contains(it) }
            }
            .distinct()
        return FriendStatus(cap, notices)
    }

    private val REWARD_TEXT = Regex("^(.{1,10}?)\\s*[+＋xX×*]\\s*(\\d{1,7})$")

    /**
     * 奖励名清洗：真机统计里混进过「工分 +」「疲惫，收益减少」这类杂键——前者是带运算符的标签被整段当成名，
     * 后者是结算页的疲劳文案被“短文本 + 任意 varint + 图标”的形态②误捞。真奖励名（金币/学分/工分/魅力…）
     * 都不带标点、运算符与这些文案词；不合规的直接丢弃，别让它进今日实收统计。
     */
    fun rewardNameOk(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || n.length > 8) return false
        if (n.any { it in "，、+＋xX×*" }) return false
        if (listOf("收益", "疲惫", "雇佣", "上限").any { n.contains(it) }) return false
        return true
    }

    /** 已知奖励本体：带变体前缀的名字折回本体用。 */
    private val REWARD_BASES = setOf("金币", "工分", "力量", "智力", "魅力", "学分", "心情值", "体力值", "清洁值")
    private val REWARD_VARIANT_PREFIXES = listOf("基础", "奖励", "额外")

    /**
     * 奖励入口统一口径（2026-11-04 推广）：三个入口（结算文本形态①、拼凑形态②、故事结局结构化条目）
     * 一律只收名字折回后落在已知集合内、且单条数量在界内的条目。「看视频」是服务器实发的
     * 加成名（不在本体集合里，单独加进来）。单条数量上限 9999：真实单次发放到不了万，
     * 超过的都是 id 类大数字配着台词被误捞（2026-11-03 嘻嘻 +2050888、2026-11-04 谁还不是宝宝 +927873，
     * 后者正是从没设闸的形态①/结构化条目漏进来的）。
     */
    private val REWARD_KNOWN = REWARD_BASES + "看视频"
    private const val REWARD_MAX_QTY = 9_999L

    /**
     * 同物异名折叠（2026-10-19 用户裁定）：服务器同一种奖励会换着名字报——「基础魅力」「奖励魅力」
     * 实际上就是魅力。基础X/奖励X/额外X 折回本体 X（X 须是已知本体，不认识的不动），
     * 让台账、日志、收益统计从解析源头就只有一个名字。
     */
    fun foldRewardVariant(name: String): String {
        for (p in REWARD_VARIANT_PREFIXES) {
            if (name.startsWith(p)) {
                val base = name.substring(p.length)
                if (base in REWARD_BASES) return base
            }
        }
        return name
    }

    /**
     * 服务器奖励标签洗名（与 [settlement] 同规）：标签可能是「工分 +」「金币 +120」这种带运算符
     * 尾巴的整段文本，先剥掉尾部的运算符/数字后缀，再折叠同物异名（基础魅力→魅力），
     * 最后按折叠后的名字过 [rewardNameOk]；不合规（疲劳文案等伪条目）返回 null 丢弃。
     * 数量仍以条目自带字段为准，这里只洗名。
     */
    fun cleanRewardName(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val m = REWARD_TEXT.find(t)
        val name = (m?.groupValues?.get(1) ?: t).trim().trimEnd('+', '＋', 'x', 'X', '×', '*', ' ').trim()
        val folded = foldRewardVariant(name)
        return folded.takeIf { rewardNameOk(it) }
    }

    /**
     * 0x9874 结算展示页：奖励条目有“名称/数量/图标URL”三样（抓包实测 2026-10-14 19:33:12，如“工分 +3”；
     * 2026-10-31 抓包复核：条目是 f1=图标、f2=“名称 +数量”文本、f4=拆账明细）。
     * 两种形态都认：① 一条文本就是“名称 +数量”（服务器渲染的展示文本）；
     * ② 同一子消息里一个短名称 + 一个数量 varint + 图标 URL（拼凑推断）。
     * 两形态共用 [REWARD_KNOWN] 的统一口径（只认已知奖励名、单条数量 ≤9999）：
     * 2026-11-03 群友实证台词「嘻嘻」被形态②误捞成“嘻嘻 +2050888”后，闸先只加在形态②上；
     * 2026-11-04 又有台词「谁还不是宝宝 +927873」从没设闸的形态①漏进来，遂推广到全部入口。
     * 其余长文本当叙事。
     */
    fun settlement(storyId: String, body: ByteArray): Settlement {
        val rewards = LinkedHashMap<String, Long>()
        val narrative = ArrayList<String>()
        val strs = ProtoBuf.strings(body)
        for ((_, s) in strs) {
            val t = s.trim()
            if (t.isEmpty() || t.startsWith("http")) continue
            val m = REWARD_TEXT.find(t)
            if (m != null) {
                val name = foldRewardVariant(m.groupValues[1].trim())
                val qty = m.groupValues[2].toLong()
                if (name in REWARD_KNOWN && rewardNameOk(name) && qty in 1..REWARD_MAX_QTY && name !in rewards) rewards[name] = qty
            } else if (t.length >= 6) RichText.clean(t).takeIf { RichText.isNarrative(it) }?.let { narrative += it }
        }
        // 形态②：子消息 {短名称, 数量}
        fun walk(msg: Msg, depth: Int) {
            if (depth > 6) return
            val texts = msg.values.flatten().filter { it.wireType == ProtoBuf.WIRE_LEN }
                .map { it.value as ByteArray }.filter { ProtoBuf.looksText(it) }.map { String(it, Charsets.UTF_8).trim() }
            val name = texts.firstOrNull { it.length in 1..8 && !it.startsWith("http") && REWARD_TEXT.find(it) == null && !it.any { c -> c.isDigit() } }
            val qty = msg.values.flatten().firstOrNull { it.wireType == ProtoBuf.WIRE_VARINT && (it.value as Long) in 1..REWARD_MAX_QTY }?.value as? Long
            val folded = name?.let { foldRewardVariant(it) }
            if (folded != null && qty != null && folded in REWARD_KNOWN && rewardNameOk(folded) && folded !in rewards && texts.any { it.startsWith("http") }) rewards[folded] = qty
            for (v in msg.values.flatten()) {
                if (v.wireType != ProtoBuf.WIRE_LEN) continue
                val raw = v.value as ByteArray
                if (ProtoBuf.looksText(raw) && (raw[0].toInt() and 0xFF) !in setOf(0x08, 0x0a, 0x10, 0x12, 0x18, 0x1a)) continue
                runCatching { ProtoBuf.parseMessage(raw) }.getOrNull()?.let { walk(it, depth + 1) }
            }
        }
        runCatching { walk(parse(body), 0) }
        return Settlement(storyId, narrative.distinct(), rewards.map { Reward(it.key, it.value) }, storyEntries(body))
    }

    /**
     * 结算/召回回包（0x9760/0x9874）body.f1.9 条目表 → 逐条见闻。
     * 每条 `{1:出现时刻秒, 2:当时剩余秒, 3:JSON 富文本}`；JSON 抽各段 `text` 拼接后按 [RichText.clean] 洗成纯文本。
     * 同一叙事在回包里会出现两次（回放表与条目表各一份，2026-10-19 实测 6 段里有重复、实际约 4 条），
     * 按文本去重、只留第一次出现（带它自己的时刻/剩余秒）。
     */
    fun storyEntries(body: ByteArray): List<StoryEntry> {
        if (body.isEmpty()) return emptyList()
        val r = ProtoBuf.sub(parse(body), 1)
        return ProtoBuf.repeated(r, 9).mapNotNull { e ->
            val text = RichText.clean(ProtoBuf.firstString(e, 3))
            if (text.isEmpty()) null else StoryEntry(ProtoBuf.firstVarint(e, 1), ProtoBuf.firstVarint(e, 2), text)
        }.distinctBy { it.text }
    }

    /** 非叙事纯标签短词（v2701 0x975f_1 的 f19 奖励预览/道具栏等），绝不充当主页实时叙事。 */
    private val PROGRESS_NON_NARRATIVE_LABELS = setOf(
        "金币", "工分", "学分", "经验", "体力", "清洁", "心情",
        "体力值", "清洁值", "心情值", "力量", "智力", "魅力",
        "刷新券", "加速沙漏", "晨光沙漏",
    )

    /**
     * 0x975f 进度轮询：收叙事文本（昵称、流水、坏天气提示等）。
     * 跳过顶层 `f16`（背包加成/沙漏道具）与 `f19`（v2701 计时与奖励预览，含「金币」「工分」短标签），
     * 防止 v2701 进行中主页实时叙事被末尾的「工分」覆盖（2026-12-28 实机快照复盘修复）。
     */
    fun storyProgress(storyId: String, body: ByteArray): StoryProgress {
        if (body.isEmpty()) return StoryProgress(storyId, emptyList())
        val root = parse(body)
        val rawTexts = ArrayList<String>()
        for ((field, values) in root.entries.sortedBy { it.key }) {
            if (field == 16 || field == 19) continue
            for (v in values) {
                if (v.wireType != ProtoBuf.WIRE_LEN) continue
                val raw = v.value as ByteArray
                for (t in textsOf(raw)) {
                    val trimmed = t.trim()
                    if (trimmed.isNotEmpty() && trimmed != storyId) rawTexts += trimmed
                }
            }
        }
        val lines = RichText.narrativeLines(rawTexts).filterNot { it in PROGRESS_NON_NARRATIVE_LABELS }
        return StoryProgress(storyId, lines)
    }

    /**
     * 0x9d71_0 拆袋 / 0x9d70_0 详情：
     *  - `0x9d71_0` (`j6/j0`)：`f1=CoinBagDetail(j6/e)`，`f2=CoinBagSnatchInfo(j6/g)`，其中 `f2.f4` 为本次直接到账金币；
     *    若 `f2.f4` 为 0，再按 `c7/u.java` 口径从 `f1.f2`（已抢列表）中筛选本人 `petId`（或 `isOwner`）条目求和；
     *  - `0x9d70_0` (`j6/o`)：`f1=CoinBagDetail(j6/e)`，`f3=shareButtonStatus(2=可分享翻倍)`，`f1.f3.f2=汇总文案`，`f1.f1.f14=剩余份数`。
     */
    fun coinBag(bagId: String, body: ByteArray, selfPetId: String = "", isOwn: Boolean = false): CoinBag {
        val root = parse(body)
        val f1 = ProtoBuf.sub(root, 1)
        val layer = if (root.containsKey(11) || root.containsKey(12)) root else f1
        val f1f3 = ProtoBuf.sub(f1, 3)
        val fixed = ProtoBuf.firstString(f1f3, 2)   // body.1.3.2「5个福袋共 330 金币，已领2个」
        val summary = fixed.ifBlank { ProtoBuf.strings(body).map { it.second }.firstOrNull { it.contains("福袋") || it.contains("金币") }.orEmpty() }
        val shareButtonStatus = ProtoBuf.firstVarint(root, 3).toInt()
        val canShare = ProtoBuf.firstVarint(f1f3, 4) != 0L
        val f1f1 = ProtoBuf.sub(f1, 1)
        val leftTimes = if (f1f1.containsKey(14)) ProtoBuf.firstVarint(f1f1, 14).toInt() else -1
        val directSnatch = ProtoBuf.firstVarint(ProtoBuf.sub(root, 2), 4)
        val snatchedGold = if (directSnatch > 0L) {
            directSnatch
        } else if (selfPetId.isNotEmpty() || isOwn) {
            ProtoBuf.repeated(f1, 2).sumOf { item ->
                val itemPetId = ProtoBuf.firstString(item, 2).trim()
                val itemIsOwner = ProtoBuf.firstVarint(item, 5) != 0L
                val match = (selfPetId.isNotEmpty() && itemPetId == selfPetId) || (isOwn && itemIsOwner)
                if (match) ProtoBuf.firstVarint(item, 4).coerceAtLeast(0L) else 0L
            }
        } else {
            0L
        }
        return CoinBag(
            bagId = bagId,
            total = ProtoBuf.firstVarint(layer, 11),
            remaining = ProtoBuf.firstVarint(layer, 12),
            summary = summary,
            shareButtonStatus = shareButtonStatus,
            canShare = canShare,
            leftTimes = leftTimes,
            snatchedGold = snatchedGold,
        )
    }

    /** 0x9ae7_0 福袋模板分享 Ark：回包 `f1 = arkJson bytes`。 */
    fun coinBagTemplateArk(body: ByteArray): String =
        ProtoBuf.firstString(parse(body), 1).trim()

    /** 0xa0aa_1 福袋随机分享 Ark：回包 `f1 = arkId, f2 = arkJson bytes`。 */
    fun coinBagRandomArk(body: ByteArray): String =
        ProtoBuf.firstString(parse(body), 2).trim()

    /** 0x96a6_1 福袋分享上报回包：`f3 = bagShareAddCoin`（额外到账的翻倍金币数）。 */
    fun coinBagShareAddCoin(body: ByteArray): Long =
        ProtoBuf.firstVarint(parse(body), 3)

    /** 袋 id 的样子：`<场景号>-<随机串>`（抓包 `6400-…`，前缀=来源场景）。 */
    private val BAG_ID = Regex("^6[1-9]00-[0-9A-Za-z_\\-]{6,64}$")

    /**
     * 0x9acb_0 首页事件聚合回包里的未领福袋 id：
     *  1. 结构化主路径（反编译 `pet_home.apk` `k8/b.java:945` + `c7/c.java:488` + `j6/d.java`）：
     *     `root.f1` 为事件列表 `{f1=msgType, f2=payload bytes}`；当 `msgType == 14` (`PET_COINBAG`) 时，
     *     `f2` 解为 `j6/d`（`f1=coinbagId`, `f5=status(4=已过期)`, `f31=alreadyOpened`）。
     *     跳过已过期（`f5 == 4`）或已拆开（`f31 == true`）的袋子，其余直接采纳其 `coinbagId`（不受前缀限制）。
     *  2. 兜底路径：兼容任意非标准嵌套回包与单测样本，按 `BAG_ID` 正则扫描其余字符串（排除已确认过期/已拆的 id）。
     */
    fun coinBagIds(body: ByteArray): List<String> {
        if (body.isEmpty()) return emptyList()
        val root = parse(body)
        val events = ProtoBuf.repeated(root, 1)
        val hasStructuredEvents = events.any { ev ->
            ev.containsKey(1) && ProtoBuf.firstVarint(ev, 1) in 1L..50L && ev.containsKey(2)
        }
        if (hasStructuredEvents) {
            val out = LinkedHashSet<String>()
            for (ev in events) {
                if (ProtoBuf.firstVarint(ev, 1) != 14L) continue
                val payload = ProtoBuf.firstBytes(ev, 2)
                if (payload.isEmpty()) continue
                val bagMsg = parse(payload)
                val id = ProtoBuf.firstString(bagMsg, 1).trim()
                if (id.isEmpty()) continue
                val status = ProtoBuf.firstVarint(bagMsg, 5)
                val opened = ProtoBuf.firstVarint(bagMsg, 31) != 0L
                if (status != 4L && !opened) out += id
            }
            return out.toList()
        }
        val out = LinkedHashSet<String>()
        for ((_, s) in ProtoBuf.strings(body)) {
            val t = s.trim()
            if (BAG_ID.matches(t)) out += t
        }
        return out.toList()
    }

    /**
     * 0x9c11_0 信箱（交接 §9.6）：body.f1 = repeated 邮件
     * `{1:id, 3:标题, 4:正文, 5:发件人, 6:时间ms, 7:附件{1:活动id, 2:领取token, 4:[{1:类型,2:物品名,3:图标,4:数量}]}, 8:URL}`。
     * 有附件（f7 带 token 或物品）就算“有东西可领”。id/token 是账号数据，不往外带。
     */
    fun mails(body: ByteArray): List<Mail> = ProtoBuf.repeated(parse(body), 1).map { m ->
        val att = ProtoBuf.sub(m, 7)
        val items = ProtoBuf.repeated(att, 4).mapNotNull { it2 ->
            val name = ProtoBuf.firstString(it2, 2).trim()
            if (name.isEmpty()) null else Reward(name, ProtoBuf.firstVarint(it2, 4))
        }
        Mail(ProtoBuf.firstString(m, 3).trim(), items, att.isNotEmpty() && (ProtoBuf.firstString(att, 2).isNotEmpty() || items.isNotEmpty()))
    }

    /** 可领附件数（提醒用）。 */
    fun mailClaimable(body: ByteArray): Long = mails(body).count { it.hasAttachment }.toLong()

    // ———————————————— 2026-10-15 交接新增 ————————————————

    private val ATTR_PAIR = Regex("(力量|智力|魅力)\\s*(\\d+)\\s*/\\s*(\\d+)")
    private val ATTR_ONLY = Regex("(力量|智力|魅力)\\s*(\\d+)")

    /**
     * 0x9b62_1 职业树 → 三属性总量。数在**文案**里：`力量839/0 智力1607/0 魅力6468/0` 是自己的总量（分母 0 那组），
     * 后面逐职业的 `力量839/225` 是“当前/历史门槛”（交接 §9.5：门槛不当决策输入）。
     * 36KB 回包里的文本可能超过 [ProtoBuf.looksText] 的 4KB 上限 → 直接把整包按 UTF-8 解码后跑正则（中文与数字在同一字段里是连续字节）。
     * 三项缺一返回 null。
     */
    fun attributes(body: ByteArray): Attributes? {
        if (body.isEmpty()) return null
        val text = String(body, Charsets.UTF_8)
        val got = HashMap<String, Long>()
        for (m in ATTR_PAIR.findAll(text)) if (m.groupValues[3] == "0") got.putIfAbsent(m.groupValues[1], m.groupValues[2].toLong())
        if (got.size < 3) for (m in ATTR_PAIR.findAll(text)) got.putIfAbsent(m.groupValues[1], m.groupValues[2].toLong())
        if (got.size < 3) for (m in ATTR_ONLY.findAll(text)) got.putIfAbsent(m.groupValues[1], m.groupValues[2].toLong())
        val s = got["力量"] ?: return null
        val i = got["智力"] ?: return null
        val c = got["魅力"] ?: return null
        return Attributes(s, i, c)
    }

    private val TARGET_PAGE = Regex("target_page=(\\d+)")

    /** 0x9abe_0 每日经验：body f1=倍率(float) f2=今日经验 f3=上限 f4*=子任务（字段表见交接 §9.3）。 */
    fun dailyExp(body: ByteArray): DailyExp? {
        if (body.isEmpty()) return null
        val root = parse(body)
        if (!root.containsKey(2) && !root.containsKey(3)) return null
        val tasks = ProtoBuf.repeated(root, 4).map {
            ExpTask(
                key = ProtoBuf.firstString(it, 1), name = ProtoBuf.firstString(it, 2).trim(),
                done = ProtoBuf.firstVarint(it, 4), cap = ProtoBuf.firstVarint(it, 5),
                gotExp = ProtoBuf.firstVarint(it, 10), expCap = ProtoBuf.firstVarint(it, 11),
                targetPage = TARGET_PAGE.find(ProtoBuf.firstString(it, 6))?.groupValues?.get(1)?.toLongOrNull() ?: 0L,
                rule = ProtoBuf.firstString(it, 13).trim(),
            )
        }
        return DailyExp(ProtoBuf.firstVarint(root, 2), ProtoBuf.firstVarint(root, 3), ProtoBuf.firstFloat(root, 1), tasks)
    }

    private val GAP_DAYS = Regex("(\\d+)\\s*天没互踩")

    /** 0x9b87_1 火花列表一页（反编译 pet_like_list.apk `Ly3/e;` 定案）：f1=items, f2=extra 翻页游标串, f3=hasMore, f4=totalSparkCount。 */
    data class SparkPage(
        val items: List<SparkEntry>,
        val extra: String,
        val hasMore: Boolean,
        val total: Long,
    )

    /**
     * 0x9b87 火花列表（交接 §9.9 + 反编译 `Ly3/e;`）：body.f1 = repeated 记录
     * `{1:{1 宠物名, 5 uin, 8 petId, 11 品种名}, 7 状态文案, 10:{1 阶段 1/2/3, 2 连续天数}, 16 文案}`。
     * 文案“小火苗升腾中”= 今日已互踩；“N天没互踩，今日互踩即可重燃”给出断了几天。
     */
    fun sparks(body: ByteArray): List<SparkEntry> = ProtoBuf.repeated(parse(body), 1).mapNotNull { r ->
        val p = ProtoBuf.sub(r, 1)
        val uin = uinOf(p, 5)
        if (uin.isEmpty()) return@mapNotNull null
        val st = ProtoBuf.sub(r, 10)
        val text = textsOf(ProtoBuf.firstBytes(r, 16)).joinToString("")
        SparkEntry(
            uin = uin, nick = ProtoBuf.firstString(p, 1).trim(), petId = ProtoBuf.firstString(p, 8).trim(),
            stage = SparkStage.of(ProtoBuf.firstVarint(st, 1)), days = ProtoBuf.firstVarint(st, 2).toInt(),
            gapDays = GAP_DAYS.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: -1,
            pokedToday = text.contains("升腾"), text = text.trim(),
        )
    }

    /** 解析 0x9b87_1 单页火花回包（含 `f2=extra` 分页游标与 `f3=hasMore`）。 */
    fun sparksPage(body: ByteArray): SparkPage {
        val root = parse(body)
        return SparkPage(
            items = sparks(body),
            extra = ProtoBuf.firstString(root, 2).trim(),
            hasMore = ProtoBuf.firstVarint(root, 3) > 0L,
            total = ProtoBuf.firstVarint(root, 4),
        )
    }

    /**
     * 0x9762 日记月列表：root.f1（容器）→ 重复「天」`{1:"YYYY-MM-DD", 2:重复{1:日记uuid, 3:字节, 7:petId}}`。
     * 抓包 2026-11-11。
     */
    fun diaryMonth(body: ByteArray): List<DiaryEntry> =
        ProtoBuf.repeated(ProtoBuf.sub(parse(body), 1), 1).flatMap { day ->
            val date = ProtoBuf.firstString(day, 1).trim()
            if (date.isEmpty()) emptyList() else ProtoBuf.repeated(day, 2).mapNotNull { item ->
                val uuid = ProtoBuf.firstString(item, 1).trim()
                if (uuid.isEmpty()) null else DiaryEntry(date, uuid)
            }
        }

    /** 0x9ba3 日记点赞回包：`.1`=日记的感谢文案；空回包=已经点过（服务器静默忽略）。 */
    fun diaryLikeText(body: ByteArray): String =
        if (body.isEmpty()) "" else ProtoBuf.firstString(parse(body), 1).trim()

    /**
     * 0x9bd5_1 道具商店列表（反编译 `pet_play.apk` `Lo5/v` + `Li6/l` 定案）：
     *  - `f1 = familyId`（356=学习、357=打工）
     *  - `f2 = itemId`（SKU ID，**不是数量**！此前误把 `f2` 当持有数量）
     *  - `f3 = MarketingEntries(Lo5/n)` → `f2 = Lo5/p` → `f5 = inBagCount`（真实背包持有量）
     *  - `f6 = name`、`f7 = desc`
     * 若回包里无 `f3`（兼容旧测试样本），回退按旧口径读 `f2` 为数量。
     */
    fun itemInventory(body: ByteArray): List<ItemStack> {
        val root = parse(body)
        val inner = ProtoBuf.sub(root, 4)
        val d = if (inner.isNotEmpty() && ProtoBuf.repeated(inner, 1).isNotEmpty()) inner else root
        return ProtoBuf.repeated(d, 1).mapNotNull {
            val fam = ProtoBuf.firstVarint(it, 1)
            if (fam <= 0L) return@mapNotNull null
            val rawF2 = ProtoBuf.firstVarint(it, 2)
            val marketing = ProtoBuf.sub(it, 3)
            val hasMallMeta = marketing.isNotEmpty() || it.containsKey(4) || it.containsKey(8)
            val (itemId, count) = if (hasMallMeta) {
                val bagMeta = ProtoBuf.sub(marketing, 2)
                rawF2 to ProtoBuf.firstVarint(bagMeta, 5)
            } else {
                0L to rawF2
            }
            ItemStack(
                family = fam,
                count = count,
                name = ProtoBuf.firstString(it, 6).trim(),
                desc = ProtoBuf.firstString(it, 7).trim(),
                itemId = itemId,
                usable = true,
            )
        }
    }

    /**
     * 判定某背包条目是否属于非加成饮料道具（加速沙漏 / 打工委托刷新券），
     * 绝不可进入高钙奶/元气美式自动喝饮料候选（防 0x9bd5_1 把 357/6 刷新券当饮料连拒 3 次触发当日熔断）。
     */
    fun isNonBoostItem(item: ItemStack): Boolean {
        if (item.isHourglass) return true
        if (item.family == io.github.juwanhwang.autoqqpet.pet.V2701Proto.REFRESH_TICKET_FAMILY &&
            item.itemId == io.github.juwanhwang.autoqqpet.pet.V2701Proto.REFRESH_TICKET_ITEM_ID
        ) return true
        val n = item.name.trim()
        return n.contains("刷新券") || n.contains("刷新卡") || n.contains("沙漏")
    }

    /**
     * 0x975f_1 故事进度回包（`Lv5/p`）里的真实可用背包（反编译 `pet_play.apk` + `pet_outdoor.apk` 定案）：
     *  - `root.f16` = `repeated Lv5/m0`（`storeItems` 分组，全量遍历绝不漏分组）
     *  - `m0.f2` = `repeated Lv5/d`（`BagItemWrapper`）：
     *    - `d.f1` = `Lo5/b`：`f1 = itemId`、`f7 = name`、`f8.f2.f5`（兜底 `f2.f5`）= `ownedCount`、`f9 = desc`、`f11 = appId(可选)`
     *    - `d.f2` = `usable`、`d.f3` = `unusableReason`（1=隐藏）、`d.f4` = `useLimit`、`d.f5` = `usedCount`
     *    - `d.f6` = `BagItemExtraInfo`：`f1=hasRecover, f2=recoverEndTsSec, f3.f1=speedupSec`
     *    - `d.f7` = `familyId`
     *
     * **严格隔离**：[includeHourglass]=false（默认）时自动过滤掉 `speedupSec > 0` 的加速沙漏，
     * 防止普通加成道具流程误把沙漏当高钙奶/美式消耗。
     */
    fun storyBagItems(body: ByteArray, family: Long, includeHourglass: Boolean = false): List<ItemStack> {
        if (body.isEmpty()) return emptyList()
        val root = parse(body)
        val byKey = LinkedHashMap<Pair<Long, Long>, ItemStack>()
        for (block in ProtoBuf.repeated(root, 16)) {
            for (entry in ProtoBuf.repeated(block, 2)) {
                val bagItem = ProtoBuf.sub(entry, 1)
                val itemId = ProtoBuf.firstVarint(bagItem, 1)
                if (itemId <= 0L) continue
                val f6 = ProtoBuf.sub(entry, 6)
                val speedupSec = ProtoBuf.firstVarint(ProtoBuf.sub(f6, 3), 1, 0L).toInt().coerceAtLeast(0)
                val isHourglass = speedupSec > 0
                if (!includeHourglass && isHourglass) continue
                val wrapperFamily = ProtoBuf.firstVarint(entry, 7, 0L)
                val itemAppId = ProtoBuf.firstVarint(bagItem, 11)
                if (!isHourglass && family > 0L) {
                    if ((itemAppId == 356L || itemAppId == 357L) && itemAppId != family) continue
                    if ((wrapperFamily == 356L || wrapperFamily == 357L) && wrapperFamily != family) continue
                }
                val count = OutdoorV2701Parser.extractBagItemCount(bagItem)
                if (count <= 0L) continue
                val unusableReason = ProtoBuf.firstVarint(entry, 3, 0L).toInt()
                val usable = if (entry.containsKey(2)) {
                    ProtoBuf.firstVarint(entry, 2) != 0L
                } else {
                    unusableReason == 0
                }
                val resolvedFamily = if (isHourglass) wrapperFamily.takeIf { it > 0L } ?: family else family
                val stack = ItemStack(
                    family = resolvedFamily,
                    count = count,
                    name = ProtoBuf.firstString(bagItem, 7).trim(),
                    desc = ProtoBuf.firstString(bagItem, 9).trim(),
                    itemId = itemId,
                    usable = usable,
                    speedupSec = speedupSec,
                    hasRecover = ProtoBuf.firstVarint(f6, 1, 0L) != 0L,
                    recoverEndTsSec = ProtoBuf.firstVarint(f6, 2, 0L).coerceAtLeast(0L),
                    useLimit = ProtoBuf.firstVarint(entry, 4, 0L).coerceAtLeast(0L),
                    usedCount = ProtoBuf.firstVarint(entry, 5, 0L).coerceAtLeast(0L),
                    unusableReason = unusableReason,
                )
                if (!includeHourglass && isNonBoostItem(stack)) continue
                val key = resolvedFamily to itemId
                val prev = byKey[key]
                if (prev == null || (stack.usable && !prev.usable) || stack.count > prev.count) {
                    byKey[key] = stack
                }
            }
        }
        return byKey.values.sortedWith(
            compareByDescending<ItemStack> { it.usable }
                .thenByDescending { it.speedupSec }
                .thenByDescending { it.count }
                .thenBy { it.itemId },
        )
    }

    /**
     * 0x975f_1 动态识别加速沙漏列表（绝不硬编码 itemId，严格基于 `speedupSec > 0 && unusableReason != 1 && count > 0`）。
     */
    fun storyHourglasses(body: ByteArray, family: Long = 0L): List<ItemStack> =
        storyBagItems(body, family, includeHourglass = true)
            .filter { it.isHourglass && it.unusableReason != 1 && it.count > 0L }

    /** 0x975f_1 `f19` (`z5/x1`) v2701 计时与加速扣减信息。 */
    fun storyProgressTiming(body: ByteArray): io.github.juwanhwang.autoqqpet.pet.V2701ProgressTiming? =
        OutdoorV2701Parser.progressTiming(body)

    /**
     * 0x9bd4 VIP/SVIP 礼包：{1=领取状态(1可领/2已领), 2=重复{2:奖励文案}, 3=SubActId}。
     * 模块自读拿到的是**内层 body**（OIDB 信封已被桥剥掉）；抓包日志里看到的 `.4.x` 是信封内的位置，两种都兼容。抓包 2026-11-10。
     */
    fun vipGift(body: ByteArray): VipGift {
        val root = parse(body)
        val inner = ProtoBuf.sub(root, 4)
        val d = if (inner.isNotEmpty()) inner else root
        val items = ProtoBuf.repeated(d, 2).mapNotNull { ProtoBuf.firstString(it, 2).trim().ifEmpty { null } }
        return VipGift(ProtoBuf.firstVarint(d, 1).toInt(), ProtoBuf.firstString(d, 3).trim(), items)
    }

    /**
     * 0x9e9c_1 道具商店每日福利列表（pet_home.apk `Lx5/s;` → repeated `Lx5/w;`）：
     * f1=giftId, f2=name, f5={f1=tagType(4免费/5广告)}, f6=actId, f7=ruleId(SubActId), f8=aid, f9=claimStatus(1可领/2已领/3失效), f11=claimRemain。
     */
    fun dailyGifts(body: ByteArray): List<DailyGift> {
        if (body.isEmpty()) return emptyList()
        val root = parse(body)
        val inner = ProtoBuf.sub(root, 4)
        val d = if (inner.isNotEmpty() && ProtoBuf.repeated(inner, 1).isNotEmpty()) inner else root
        return ProtoBuf.repeated(d, 1).mapNotNull { item ->
            val giftId = ProtoBuf.firstVarint(item, 1)
            val name = ProtoBuf.firstString(item, 2).trim()
            val ruleId = ProtoBuf.firstString(item, 7).trim()
            if (giftId <= 0L && name.isEmpty() && ruleId.isEmpty()) null
            else DailyGift(
                giftId = giftId,
                name = name,
                tagType = ProtoBuf.firstVarint(ProtoBuf.sub(item, 5), 1).toInt(),
                actId = ProtoBuf.firstString(item, 6).trim(),
                ruleId = ruleId,
                aid = ProtoBuf.firstString(item, 8).trim(),
                claimStatus = ProtoBuf.firstVarint(item, 9).toInt(),
                claimRemain = ProtoBuf.firstVarint(item, 11).toInt(),
            )
        }
    }

    /**
     * 摸好友回包 0x96a6：{2: {1:次数, 2:心情增量(float)}}（内层）；抓包信封里是 `.4.2`。读不到=0。
     */
    fun patMoodDelta(body: ByteArray): Double {
        if (body.isEmpty()) return 0.0
        val root = parse(body)
        val inner = ProtoBuf.sub(root, 4)
        val d = if (inner.isNotEmpty()) inner else root
        return ProtoBuf.firstFloat(ProtoBuf.sub(d, 2), 2)
    }

    private val SS_KEY = Regex("^ss:(\\d+):(\\d+):(\\d+)$")

    /**
     * 0x985e 被踩明细。**权威结构以 meanings.tsv 0x985e_0 条为准**（2026-10-15 01:28 完整抓包 16672 字节、
     * 13 条记录与界面逐项对账）：顶层 f4 是汇总消息 `{.1=repeated 记录, .3=总获得"312", .4=今日新增"1", .5=分页JSON}`，
     * 记录内层 `{1:{2 访客昵名, 6:{4 "ss:<自己uin>:<对方uin>:<ms>"}, 7:{6 累计次数, 7 状态文案}}}`。
     * 旧实现把记录与今日数都读在根上（根 f1 / 根 f4）——回包真回来也一条都解不出，这是回踩长期为 0 的解析侧主因。
     * 现按嵌套形态读，根形态仅作兜底（旧单测样本）；“今日”= 列表前 todayN 条（列表按时间倒序），
     * 今日数两处都读不到时按 0（宁可不回踩也不错踩）。
     */
    fun likeVisitors(body: ByteArray, selfUin: String, todayNOverride: Int = -1, indexOffset: Int = 0): List<LikeVisitor> {
        val root = parse(body)
        val wrap = ProtoBuf.sub(root, 4)
        val todayN = if (todayNOverride >= 0) todayNOverride else likeTodayCount(body)
        val records = ProtoBuf.repeated(wrap, 1).ifEmpty { ProtoBuf.repeated(root, 1) }
        return records.mapIndexedNotNull { idx, r ->
            val rec: Msg = ProtoBuf.sub(r, 1).ifEmpty { r }
            val raw = ProtoBuf.firstBytes(r, 1)
            val keys = (textsOf(raw) + textsOf(ProtoBuf.firstBytes(rec, 6))).mapNotNull { SS_KEY.find(it.trim()) }
            val uin = keys.firstNotNullOfOrNull { k -> listOf(k.groupValues[1], k.groupValues[2]).firstOrNull { it != selfUin } }
                ?: ProtoBuf.firstVarint(rec, 1).takeIf { it > 0 }?.toString()
                ?: return@mapIndexedNotNull null
            val more = ProtoBuf.sub(rec, 7)
            LikeVisitor(uin, ProtoBuf.firstString(rec, 2).trim(), ProtoBuf.firstVarint(more, 6).toInt(), indexOffset + idx < todayN)
        }.distinctBy { it.uin }
    }

    /** 0x985e 回包里的“今日新增”条数（汇总消息 .4.4，串或数；根 f4 兜底）。读不到按 0。 */
    fun likeTodayCount(body: ByteArray): Int {
        val root = parse(body)
        val wrap = ProtoBuf.sub(root, 4)
        return ProtoBuf.firstVarint(wrap, 4).takeIf { it > 0 }?.toInt()
            ?: ProtoBuf.firstString(wrap, 4).trim().toIntOrNull()
            ?: ProtoBuf.firstVarint(root, 4).takeIf { it > 0 }?.toInt()
            ?: ProtoBuf.firstString(root, 4).trim().toIntOrNull() ?: 0
    }

    /** 0x985e 回包的下一页游标（汇总消息 .4.5 的分页 JSON，如 `{"start":20,"limit":20}`）；没有返回空串。 */
    fun likeNextCursor(body: ByteArray): String {
        val wrap = ProtoBuf.sub(parse(body), 4)
        return ProtoBuf.firstString(wrap, 5).trim().takeIf { it.startsWith("{") }.orEmpty()
    }

    /**
     * 0x994a 通知列表：每条 `{1:对方uin, 2:富文本[“01:45 雇佣了”,“<昵名>”,“，快去看看TA吧！”], 3:时间戳ms, 5:昵名, 6:场景 6400}`。
     * 只挑“雇佣了”那类（交接 §9.10）。字段位置没完整定，文本按内容认、时刻取 f3。
     */
    fun hiredNotices(body: ByteArray): List<HiredNotice> = ProtoBuf.repeated(parse(body), 1).mapNotNull { r ->
        val texts = textsOfMsg(r)
        if (texts.none { it.contains("雇佣了") } && !texts.joinToString("").contains("雇佣了")) return@mapNotNull null
        val nick = ProtoBuf.firstString(r, 5).trim().ifEmpty { texts.firstOrNull { !it.contains("雇佣") && !it.contains("看看") && it.length in 1..24 }.orEmpty() }
        val rawTs = ProtoBuf.firstVarint(r, 3)
        val atMs = when {
            rawTs in SEC_RANGE -> rawTs * 1000L
            rawTs > 0L -> rawTs
            else -> timestampMs(r, skip = setOf(1, 6))
        }
        HiredNotice(nick, atMs, ProtoBuf.firstVarint(r, 6), employerUin = uinOf(r, 1))
    }

    /**
     * 0x976c_0 好友资料兜底解析好友 petId（递归查找含 f8=petId 的 profile 子消息，优先匹配 f5==targetUin）。
     */
    fun friendPetId(body: ByteArray, targetUin: String = ""): String {
        if (body.isEmpty()) return ""
        val cleanTarget = targetUin.trim()
        var fallback = ""
        fun walk(msg: Msg, depth: Int): String? {
            if (depth > 8) return null
            val petId = ProtoBuf.firstString(msg, 8).trim()
            val uin = uinOf(msg, 5)
            if (petId.length >= 6 && !petId.contains(' ') && (uin.isNotEmpty() || msg.containsKey(1))) {
                if (cleanTarget.isNotEmpty() && uin == cleanTarget) return petId
                if (fallback.isEmpty() && uin.isNotEmpty()) fallback = petId
            }
            for (v in msg.values.flatten()) {
                if (v.wireType != ProtoBuf.WIRE_LEN) continue
                val raw = v.value as ByteArray
                if (raw.size < 4) continue
                val sub = runCatching { ProtoBuf.parseMessage(raw) }.getOrNull() ?: continue
                walk(sub, depth + 1)?.let { return it }
            }
            return null
        }
        return walk(parse(body), 0) ?: fallback
    }

    /** 0x9c6d 签到回包：f1 = 操作后的现有库存；**空回包 = 今天已领**（返回 null）。 */
    fun checkinStock(body: ByteArray): Long? {
        if (body.isEmpty()) return null
        val stock = ProtoBuf.firstVarint(parse(body), 1, -1)
        require(stock >= 0) { "签到回包缺少饼干库存" }
        return stock
    }

    /** 0x9bf3 洗澡回包 f1 = 洗后清洁（写包回包首数 = 服务器新值，交接 §9.7④）；空 → null。 */
    fun bathClean(body: ByteArray): Long? = if (body.isEmpty()) null else ProtoBuf.firstVarint(parse(body), 1).takeIf { it > 0 }

    /** 0x9760/0x9874 回包的故事结局（字段表见 [StoryOutcome]）。 */
    fun storyOutcome(body: ByteArray): StoryOutcome {
        if (body.isEmpty()) return StoryOutcome()
        val r = ProtoBuf.sub(parse(body), 1)
        val rawRewards = ProtoBuf.repeated(ProtoBuf.sub(r, 3), 1).mapNotNull {
            // 名称字段是服务器的显示标签（「工分 +」这类带运算符的整段），必须洗名再收，
            // 否则日志渲染成「工分 ++6」、统计里还多一本杂账（与 settlement 同规，2026-10-19）。
            // 2026-11-04 推广统一口径：洗名后还须是已知奖励、数量在界内——结构化条目同样会
            // 混进台词配大数字（「谁还不是宝宝 +927873」），「字段分开」不等于可信。
            // 数量留负数余地（体力值等净消耗条目可能为负），只拦绝对值超界与 0。
            val n = cleanRewardName(ProtoBuf.firstString(it, 2)) ?: return@mapNotNull null
            val qty = ProtoBuf.firstVarint(it, 3)
            if (foldRewardVariant(n) !in REWARD_KNOWN || qty == 0L || qty > REWARD_MAX_QTY || qty < -REWARD_MAX_QTY) return@mapNotNull null
            Reward(n, qty)
        }
        // 洗名折叠后同名的条目（魅力/基础魅力/奖励魅力）在这里并成一条、数值相加，源头只出一个名字
        val mergedRewards = LinkedHashMap<String, Long>()
        rawRewards.forEach { mergedRewards[it.name] = (mergedRewards[it.name] ?: 0L) + it.amount }
        val rewards = mergedRewards.map { Reward(it.key, it.value) }
        return StoryOutcome(
            name = ProtoBuf.firstString(r, 7).trim().ifEmpty { ProtoBuf.firstString(ProtoBuf.sub(r, 16), 1).trim() },
            notice = ProtoBuf.firstString(r, 12).trim(),
            title = ProtoBuf.firstString(ProtoBuf.sub(r, 18), 8).trim(),
            rewards = rewards,
            recallGold = ProtoBuf.firstVarint(ProtoBuf.sub(r, 16), 7),
            entries = storyEntries(body),
            droppedCard = OutdoorV2701Parser.droppedCard(r),
        )
    }

    /** 一段字节里的全部可读文本（是文本就自己，是消息就递归）。 */
    fun textsOf(raw: ByteArray): List<String> {
        if (raw.isEmpty()) return emptyList()
        val nested = ProtoBuf.strings(raw).map { it.second }
        if (nested.isNotEmpty()) return nested
        return if (ProtoBuf.looksText(raw)) listOf(String(raw, Charsets.UTF_8)) else emptyList()
    }

    private fun textsOfMsg(m: Msg): List<String> = m.toSortedMap().values.flatten().filter { it.wireType == ProtoBuf.WIRE_LEN }
        .flatMap { v -> textsOf(v.value as ByteArray) }

    /** 写命令通用回包：{f1=result, f3=msg}。 */
    fun describe(body: ByteArray): String {
        if (body.isEmpty()) return "(空回包)"
        val root = parse(body)
        return "result=${ProtoBuf.firstVarint(root, 1)} msg='${ProtoBuf.firstString(root, 3)}' bytes=${body.size}"
    }
    // ———————————————— 出门记录 / 单条详情（2026-10-16）————————————————

    private val STORY_ID = Regex("^\\d{4}_(?:10_)?[0-9A-Za-z-]{6,}$")
    /** 毫秒时间戳的合理区间（2020-09 ~ 2040）：记录里认时间戳只认这个范围的 varint。 */
    private val MS_RANGE = 1_600_000_000_000L..2_200_000_000_000L
    private val SEC_RANGE = 1_600_000_000L..2_200_000_000L

    /**
     * 0x9876_1 出门记录：body.f1 = repeated `{1:storyId, 3:标题, 4:结果, 5:叙事, 8:2}`。
     * 抓包记的是 `.1.1` 形式，可能多包一层 → item.f1 不像 storyId 就再往 item.f1 里找一层。
     * 时间戳字段号没记 → 在条目直接字段里找第一个落在毫秒区间（或秒区间×1000）的 varint，认不出为 0。
     */
    fun outingHistory(body: ByteArray): io.github.juwanhwang.autoqqpet.pet.OutingPage {
        if (body.isEmpty()) return io.github.juwanhwang.autoqqpet.pet.OutingPage(emptyList())
        val recs = ProtoBuf.repeated(parse(body), 1).mapNotNull { r0 ->
            val r = if (STORY_ID.matches(ProtoBuf.firstString(r0, 1).trim())) r0 else ProtoBuf.sub(r0, 1)
            val sid = ProtoBuf.firstString(r, 1).trim()
            if (!STORY_ID.matches(sid)) return@mapNotNull null
            io.github.juwanhwang.autoqqpet.pet.OutingRecord(
                storyId = sid,
                title = RichText.title(ProtoBuf.firstString(r, 3)),
                result = ProtoBuf.firstVarint(r, 4).toInt(),
                narrative = RichText.clean(ProtoBuf.firstString(r, 5)),
                atMs = timestampMs(r, skip = setOf(1, 3, 4, 5, 8)),
            )
        }.distinctBy { it.storyId }
        return io.github.juwanhwang.autoqqpet.pet.OutingPage(recs)
    }

    private fun timestampMs(r: Msg, skip: Set<Int>): Long {
        for ((f, vs) in r.entries.sortedBy { it.key }) {
            if (f in skip) continue
            for (v in vs) {
                if (v.wireType != ProtoBuf.WIRE_VARINT) continue
                val n = v.value as Long
                if (n in MS_RANGE) return n
                if (n in SEC_RANGE) return n * 1000
            }
        }
        return 0L
    }

    /**
     * 0x9874_1 单条详情（body.f1）：.7 标题 / .8 结果（缺省取 .15.4）/ .10 开始秒 / .11 场景 / .13 课程 id / .15.12 课程分钟 /
     * .9 叙事流水 {2:第几秒, 3:文案} / .12 文案（PK 每日上限）/ .3.1 奖励条目 {2:名称, 3:数值, 7:同值}。
     */
    fun storyDetail(storyId: String, body: ByteArray): io.github.juwanhwang.autoqqpet.pet.StoryDetail {
        if (body.isEmpty()) return io.github.juwanhwang.autoqqpet.pet.StoryDetail(storyId)
        val r = ProtoBuf.sub(parse(body), 1)
        val f15 = ProtoBuf.sub(r, 15)
        val rewards = ProtoBuf.repeated(ProtoBuf.sub(r, 3), 1).mapNotNull {
            val n = RichText.title(ProtoBuf.firstString(it, 2))
            val v = ProtoBuf.firstVarint(it, 3).takeIf { x -> x != 0L } ?: ProtoBuf.firstVarint(it, 7)
            if (n.isEmpty()) null else io.github.juwanhwang.autoqqpet.pet.Reward(n, v)
        }
        val beats = ProtoBuf.repeated(r, 9).mapNotNull {
            val t = RichText.clean(ProtoBuf.firstString(it, 3))
            if (!RichText.isNarrative(t)) null else io.github.juwanhwang.autoqqpet.pet.StoryBeat(ProtoBuf.firstVarint(it, 2), t)
        }
        val start = ProtoBuf.firstVarint(r, 10).let { if (it in MS_RANGE) it / 1000 else it }
        return io.github.juwanhwang.autoqqpet.pet.StoryDetail(
            storyId = storyId,
            title = RichText.title(ProtoBuf.firstString(r, 7)).ifEmpty { RichText.title(ProtoBuf.firstString(ProtoBuf.sub(r, 16), 1)) },
            result = (ProtoBuf.firstVarint(r, 8).takeIf { it > 0 } ?: ProtoBuf.firstVarint(f15, 4)).toInt(),
            scene = ProtoBuf.firstVarint(r, 11),
            startSec = start.takeIf { it in SEC_RANGE } ?: 0L,
            courseId = ProtoBuf.firstVarint(r, 13),
            courseMinutes = ProtoBuf.firstVarint(f15, 12),
            notice = RichText.clean(ProtoBuf.firstString(r, 12)),
            beats = beats,
            rewards = rewards,
        )
    }

    /**
     * 每日分享面板（0x9f34_1 / 0x9ef5_1 / 0x9ef6_1 的 f1）：
     * `f1=DailySharePanel{f1=shareKey, f3=RewardInfo{f2=count, f3=rewardText, f4=shareText}, f4=ButtonInfo{f1=status, f2=text}}`。
     * 注意 proto3 默认值 0 可能在 wire 上省略：只要 `panel` 有效（shareKey / reward / button 任一存在），
     * 缺失的 `btn.f1` 即表示 `0 (待分享)`；空回包或空 panel 返回 null（绝不误判为待分享或已领取）。
     */
    fun dailySharePanel(body: ByteArray): DailySharePanel? {
        if (body.isEmpty()) return null
        val root = runCatching { parse(body) }.getOrNull() ?: return null
        val panel = ProtoBuf.sub(root, 1)
        if (panel.isEmpty()) return null
        val shareKey = ProtoBuf.firstString(panel, 1).trim()
        val reward = ProtoBuf.sub(panel, 3)
        val btn = ProtoBuf.sub(panel, 4)
        if (shareKey.isEmpty() && reward.isEmpty() && btn.isEmpty()) return null
        val code = ProtoBuf.firstVarint(btn, 1, 0L).toInt()
        return DailySharePanel(
            shareKey = shareKey,
            status = DailyShareStatus.of(code),
            buttonText = ProtoBuf.firstString(btn, 2).trim(),
            rewardCount = ProtoBuf.firstString(reward, 2).trim(),
            rewardText = ProtoBuf.firstString(reward, 3).trim(),
            shareText = ProtoBuf.firstString(reward, 4).trim(),
        )
    }

    /** 每日分享 Ark 回包（0x9ef4_1）：`f2=arkJson bytes, f3=shareToken`。缺任一项返回 null。 */
    fun dailyShareArk(body: ByteArray): DailyShareArk? {
        if (body.isEmpty()) return null
        val root = runCatching { parse(body) }.getOrNull() ?: return null
        val arkBytes = ProtoBuf.firstBytes(root, 2)
        val arkJson = if (arkBytes.isEmpty()) "" else String(arkBytes, Charsets.UTF_8).trim()
        val shareToken = ProtoBuf.firstString(root, 3).trim()
        if (arkJson.isEmpty() || shareToken.isEmpty()) return null
        return DailyShareArk(arkJson, shareToken)
    }

    /** 每日分享领奖回包（0x9ef6_1）：`f1=DailySharePanel, f2=AwardPanel{f1=repeated AwardItem{f2=desc}}`。 */
    fun dailyShareAward(body: ByteArray): DailyShareClaim {
        if (body.isEmpty()) return DailyShareClaim(null, emptyList())
        val root = runCatching { parse(body) }.getOrNull() ?: return DailyShareClaim(null, emptyList())
        val panel = dailySharePanel(body)
        val awardPanel = ProtoBuf.sub(root, 2)
        val awards = ProtoBuf.repeated(awardPanel, 1).mapNotNull { item ->
            ProtoBuf.firstString(item, 2).trim().ifEmpty { null }
        }
        return DailyShareClaim(panel, awards)
    }

}

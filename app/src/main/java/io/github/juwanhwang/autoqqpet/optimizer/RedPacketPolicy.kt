package io.github.juwanhwang.autoqqpet.optimizer

import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * 特殊功能（非 QQ 宠物）：自动抢红包纯逻辑策略与数据模型（零 Android/QQ 依赖，100% 可单测）。
 *
 * 规则要点：
 *  1. 名单模式严格遵循：
 *     - 白名单（`wl`）：只抢勾选的群聊和好友；一个都不勾选 = 全都不抢；
 *     - 黑名单（`bl`）：不抢勾选的群聊和好友；一个都不勾选 = 全部都抢；
 *  2. 红包类型：支持普通红包、拼手气红包（`redChannel=1`）、给自己的专属红包（`redChannel=1024` 且 `selfUin ∈ grapUin`）
 *     与普通口令红包（`redChannel=32` 且开启口令开关）；语音/画图/接龙等不支持类型一律跳过；
 *  3. 延迟策略：支持固定延迟（`fixed`）或范围随机延迟（`range`，自动纠正 `min > max`）；
 *  4. 感谢文案：独立开关，仅在确认拆包领到金额且非自己发出的红包时按配置秒数延迟发送。
 */
object RedPacketPolicy {

    const val CHAT_TYPE_C2C = 1
    const val CHAT_TYPE_GROUP = 2
    const val CHAT_TYPE_GUILD = 4

    const val CHANNEL_NORMAL_OR_LUCKY = 1
    const val CHANNEL_PASSWORD_LEGACY = 6
    const val CHANNEL_PASSWORD = 32
    const val CHANNEL_EXCLUSIVE = 1024
    /** QQ 9.3.95 `GrapHbActivity.ERR_GRPB_HB_RETRY`：大群高并发抢包限流重试码。 */
    const val ERR_GRAB_RETRY = 109028013
    /** QQ `HBUtil.isH5CommonHb`：hb_from >= 100 属于 H5 活动跳转红包，后台直拆无意义。 */
    const val HB_FROM_H5_MIN = 100

    const val MAX_DELAY_MS = 60_000
    const val MAX_THANKS_DELAY_SEC = 60
    const val DEFAULT_THANKS_TEXT = "谢谢老板"
    /** 仅处理新鲜消息，防止断线重连拉取离线历史消息时误抢旧红包或误发感谢。 */
    const val FRESH_WINDOW_SEC = 90L
    /** 手动补领历史未领红包窗口：QQ 红包有效期 24 小时。 */
    const val HISTORICAL_WINDOW_SEC = 24L * 3600L

    /** DailyStore 每日计数器键（跨天自动清零）。 */
    const val KEY_GRAB_OK = "red_packet_grab_ok"
    const val KEY_GRAB_FEN = "red_packet_grab_fen"

    enum class ListMode(val key: String, val label: String) {
        WHITELIST("wl", "白名单"),
        BLACKLIST("bl", "黑名单"),
        ;

        companion object {
            fun of(raw: String?): ListMode = when (raw?.trim()?.lowercase()) {
                BLACKLIST.key -> BLACKLIST
                else -> WHITELIST
            }
        }
    }

    enum class DelayMode(val key: String, val label: String) {
        FIXED("fixed", "固定延迟"),
        RANGE("range", "范围随机"),
        ;

        companion object {
            fun of(raw: String?): DelayMode = when (raw?.trim()?.lowercase()) {
                FIXED.key -> FIXED
                else -> RANGE
            }
        }
    }

    enum class PacketKind(val label: String) {
        NORMAL_OR_LUCKY("普通/拼手气红包"),
        EXCLUSIVE("专属红包"),
        PASSWORD("口令红包"),
        UNSUPPORTED("不支持类型"),
    }

    data class Config(
        val enabled: Boolean = false,
        val listMode: ListMode = ListMode.WHITELIST,
        val selectedGroups: Set<String> = emptySet(),
        val selectedFriends: Set<String> = emptySet(),
        val skipSelf: Boolean = true,
        val passwordOn: Boolean = true,
        val delayMode: DelayMode = DelayMode.RANGE,
        val delayFixedMs: Int = 1_500,
        val delayMinMs: Int = 1_000,
        val delayMaxMs: Int = 2_500,
        val thanksOn: Boolean = false,
        val thanksDelaySec: Int = 3,
        val thanksText: String = DEFAULT_THANKS_TEXT,
    )

    data class IncomingPacket(
        val billNo: String,
        val authkey: String,
        val chatType: Int,
        /** 群聊为群号；私聊为对方好友 QQ 号。 */
        val peerUin: String,
        /** 群聊通常为群号字符串；私聊为好友 NT UID（u_xxx）。 */
        val peerUid: String,
        val peerName: String = "",
        val senderUin: String,
        val senderName: String = "",
        val selfUin: String,
        val redChannel: Int,
        val channelId: Int = 0,
        val title: String = "",
        val grapUin: List<Long> = emptyList(),
        val msgTimeSec: Long = 0L,
        val msgSeq: Long = 0L,
        val grabState: Int = 0,
        val sendType: Int = 0,
        val payFlag: Int = 0,
        val hbFrom: Int = 0,
        val subChannel: Int = 0,
    ) {
        val effectiveChannel: Int get() = if (redChannel > 0) redChannel else channelId
        val isFromSelf: Boolean
            get() {
                if (sendType == 1 || sendType == 2 || sendType == 4) return true
                val self = normalizeId(selfUin)
                val sender = normalizeId(senderUin)
                return self.isNotEmpty() && self == sender
            }
    }

    sealed interface Decision {
        data class Grab(
            val kind: PacketKind,
            val channel: Int,
            val delayMs: Long,
            val needSendPassword: Boolean,
            val passwordText: String,
        ) : Decision

        data class Skip(val reason: String) : Decision
    }

    sealed interface GrabOutcome {
        data class Grabbed(val amountFen: Long, val retMsg: String = "") : GrabOutcome {
            val amountYuanText: String get() = "%.2f".format(amountFen.coerceAtLeast(0L) / 100.0)
        }
        /** 本人早前已领过该红包（state=1/10），不计入「未抢到」统计。 */
        data class AlreadyGrabbedByMe(val retCode: Int, val retMsg: String) : GrabOutcome
        data class EmptyOrAlready(val retCode: Int, val retMsg: String) : GrabOutcome
        data class RiskBlocked(val retCode: Int, val retMsg: String) : GrabOutcome
        data class Failed(val retCode: Int, val retMsg: String) : GrabOutcome
    }

    fun normalizeId(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() && it != "0" && it.all(Char::isDigit) }.orEmpty()

    fun parseIdCsv(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',', '，', ';', '；', ' ', '\n', '\t')
            .mapNotNull { normalizeId(it).takeIf { id -> id.isNotEmpty() } }
            .toCollection(LinkedHashSet())
    }

    fun encodeIdCsv(ids: Collection<String>): String =
        ids.mapNotNull { normalizeId(it).takeIf { id -> id.isNotEmpty() } }
            .distinct()
            .sorted()
            .joinToString(",")

    fun classifyKind(redChannel: Int, channelId: Int, grapUin: List<Long>): PacketKind {
        val ch = if (redChannel > 0) redChannel else channelId
        return when (ch) {
            CHANNEL_NORMAL_OR_LUCKY -> if (grapUin.isNotEmpty()) PacketKind.EXCLUSIVE else PacketKind.NORMAL_OR_LUCKY
            CHANNEL_EXCLUSIVE -> PacketKind.EXCLUSIVE
            CHANNEL_PASSWORD, CHANNEL_PASSWORD_LEGACY -> PacketKind.PASSWORD
            else -> PacketKind.UNSUPPORTED
        }
    }

    /**
     * 名单匹配判定：
     *  - 白名单：群聊要求 `peerUin ∈ selectedGroups`，私聊要求 `peerUin ∈ selectedFriends`（未勾任何项 → 必返回 false）；
     *  - 黑名单：群聊若 `peerUin ∈ selectedGroups` 则拒绝，私聊若 `peerUin ∈ selectedFriends` 则拒绝（未勾任何项 → 必返回 true）。
     */
    fun isTargetAllowed(
        mode: ListMode,
        chatType: Int,
        peerUin: String,
        selectedGroups: Set<String>,
        selectedFriends: Set<String>,
    ): Boolean {
        val peer = normalizeId(peerUin)
        if (peer.isEmpty()) return false
        val inSelected = when (chatType) {
            CHAT_TYPE_GROUP -> peer in selectedGroups
            CHAT_TYPE_C2C -> peer in selectedFriends
            else -> false
        }
        return when (mode) {
            ListMode.WHITELIST -> inSelected
            ListMode.BLACKLIST -> !inSelected
        }
    }

    /** 计算本次抢红包延迟（ms）。 */
    fun computeDelayMs(cfg: Config, rng: Random = Random.Default): Long = when (cfg.delayMode) {
        DelayMode.FIXED -> cfg.delayFixedMs.coerceIn(0, MAX_DELAY_MS).toLong()
        DelayMode.RANGE -> {
            val a = cfg.delayMinMs.coerceIn(0, MAX_DELAY_MS)
            val b = cfg.delayMaxMs.coerceIn(0, MAX_DELAY_MS)
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            if (hi <= lo) lo.toLong() else rng.nextLong(lo.toLong(), hi.toLong() + 1L)
        }
    }

    /** 对应 QQ 财付通 `grouptype` 参数（对齐 QQ 9.x `MsgRecordExt.a(chatType)`）。 */
    fun groupTypeForChat(chatType: Int): Int = when (chatType) {
        CHAT_TYPE_C2C -> 0
        CHAT_TYPE_GROUP -> 1
        CHAT_TYPE_GUILD -> 11
        else -> 0
    }

    /** 对应 QQ 财付通 `groupid` 参数（对齐 QQ 9.x `gz3/b$a`：私聊收他人红包用自己 UIN，群聊用群号）。 */
    fun groupIdForChat(chatType: Int, selfUin: String, senderUin: String, peerUin: String): String {
        val self = normalizeId(selfUin)
        val sender = normalizeId(senderUin)
        val peer = normalizeId(peerUin)
        return if (chatType == CHAT_TYPE_C2C && self.isNotEmpty() && sender != self) self else peer
    }

    /** 综合判定是否抢该红包以及抢包参数。 */
    fun decide(
        cfg: Config,
        pkt: IncomingPacket,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        rng: Random = Random.Default,
    ): Decision {
        if (!cfg.enabled) return Decision.Skip("自动抢红包未开启")
        if (pkt.billNo.isBlank() || pkt.authkey.isBlank()) return Decision.Skip("红包参数不完整")
        if (pkt.chatType != CHAT_TYPE_C2C && pkt.chatType != CHAT_TYPE_GROUP) {
            return Decision.Skip("仅处理群聊与好友私聊红包（chatType=${pkt.chatType}）")
        }
        if (pkt.grabState != 0) return Decision.Skip("红包已被标记为已处理（grabState=${pkt.grabState}）")
        if (pkt.msgTimeSec > 0L && nowSec > pkt.msgTimeSec && (nowSec - pkt.msgTimeSec) > FRESH_WINDOW_SEC) {
            return Decision.Skip("历史红包消息（超过 ${FRESH_WINDOW_SEC}s），跳过防误抢")
        }
        if (pkt.hbFrom >= HB_FROM_H5_MIN) {
            return Decision.Skip("跳过 H5 活动跳转红包（hb_from=${pkt.hbFrom}）")
        }
        // 私聊自己发出的红包按 QQ 规则本人永远无法领取（state=6），无论 skipSelf 开关如何一律跳过
        if (pkt.chatType == CHAT_TYPE_C2C && pkt.isFromSelf) {
            return Decision.Skip("私聊自己发出的红包无法自领，跳过")
        }
        if (cfg.skipSelf && pkt.isFromSelf) return Decision.Skip("跳过自己发出的红包")

        val kind = classifyKind(pkt.redChannel, pkt.channelId, pkt.grapUin)
        when (kind) {
            PacketKind.UNSUPPORTED -> return Decision.Skip("跳过不支持的红包类型（channel=${pkt.effectiveChannel}）")
            PacketKind.EXCLUSIVE -> {
                val selfLong = normalizeId(pkt.selfUin).toLongOrNull()
                if (selfLong == null || selfLong !in pkt.grapUin) {
                    return Decision.Skip("专属红包接收人不是自己，跳过")
                }
            }
            PacketKind.PASSWORD -> {
                if (!cfg.passwordOn) return Decision.Skip("未开启自动抢口令红包")
                if (pkt.title.isBlank()) return Decision.Skip("口令红包口令为空")
            }
            PacketKind.NORMAL_OR_LUCKY -> Unit
        }

        val targetId = if (pkt.chatType == CHAT_TYPE_C2C) {
            normalizeId(pkt.peerUin).ifEmpty { normalizeId(pkt.senderUin) }
        } else {
            normalizeId(pkt.peerUin)
        }
        if (!isTargetAllowed(cfg.listMode, pkt.chatType, targetId, cfg.selectedGroups, cfg.selectedFriends)) {
            val scope = if (pkt.chatType == CHAT_TYPE_GROUP) "群聊 $targetId" else "好友 $targetId"
            return Decision.Skip(
                if (cfg.listMode == ListMode.WHITELIST) "$scope 不在白名单内" else "$scope 在黑名单内",
            )
        }

        val delayMs = computeDelayMs(cfg, rng)
        val ch = when (kind) {
            PacketKind.PASSWORD -> if (pkt.effectiveChannel == CHANNEL_PASSWORD_LEGACY) CHANNEL_PASSWORD_LEGACY else CHANNEL_PASSWORD
            PacketKind.EXCLUSIVE -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_EXCLUSIVE
            else -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_NORMAL_OR_LUCKY
        }
        return Decision.Grab(
            kind = kind,
            channel = ch,
            delayMs = delayMs,
            needSendPassword = kind == PacketKind.PASSWORD,
            passwordText = if (kind == PacketKind.PASSWORD) pkt.title.trim() else "",
        )
    }

    /**
     * 手动一键补领历史未领红包判定（独立于自动监听总开关 `enabled`）：
     * - 仅允许 24 小时有效期内的未处理红包（`grabState == 0`）；
     * - 严格遵守用户的黑白名单、跳过自己发的、口令红包开关与专属红包接收人过滤；
     * - 补领节流由外层慢速循环统一控制（`delayMs = 0`），且补领绝不自动发送感谢文案。
     */
    fun decideSweep(
        cfg: Config,
        pkt: IncomingPacket,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Decision {
        if (pkt.billNo.isBlank() || pkt.authkey.isBlank()) return Decision.Skip("红包参数不完整")
        if (pkt.chatType != CHAT_TYPE_C2C && pkt.chatType != CHAT_TYPE_GROUP) {
            return Decision.Skip("仅处理群聊与好友私聊红包")
        }
        if (pkt.grabState != 0) return Decision.Skip("红包已处理")
        if (pkt.msgTimeSec > 0L && nowSec > pkt.msgTimeSec && (nowSec - pkt.msgTimeSec) > HISTORICAL_WINDOW_SEC) {
            return Decision.Skip("超过 24 小时已过期")
        }
        if (pkt.hbFrom >= HB_FROM_H5_MIN) {
            return Decision.Skip("跳过 H5 活动跳转红包")
        }
        if (pkt.chatType == CHAT_TYPE_C2C && pkt.isFromSelf) {
            return Decision.Skip("私聊自己发出的红包无法自领")
        }
        if (cfg.skipSelf && pkt.isFromSelf) return Decision.Skip("跳过自己发出的红包")

        val kind = classifyKind(pkt.redChannel, pkt.channelId, pkt.grapUin)
        when (kind) {
            PacketKind.UNSUPPORTED -> return Decision.Skip("跳过不支持的红包类型")
            PacketKind.EXCLUSIVE -> {
                val selfLong = normalizeId(pkt.selfUin).toLongOrNull()
                if (selfLong == null || selfLong !in pkt.grapUin) {
                    return Decision.Skip("专属红包接收人不是自己")
                }
            }
            PacketKind.PASSWORD -> {
                if (!cfg.passwordOn) return Decision.Skip("未开启自动抢口令红包")
                if (pkt.title.isBlank()) return Decision.Skip("口令红包口令为空")
            }
            PacketKind.NORMAL_OR_LUCKY -> Unit
        }

        val targetId = if (pkt.chatType == CHAT_TYPE_C2C) {
            normalizeId(pkt.peerUin).ifEmpty { normalizeId(pkt.senderUin) }
        } else {
            normalizeId(pkt.peerUin)
        }
        if (!isTargetAllowed(cfg.listMode, pkt.chatType, targetId, cfg.selectedGroups, cfg.selectedFriends)) {
            return Decision.Skip(if (cfg.listMode == ListMode.WHITELIST) "不在白名单内" else "在黑名单内")
        }

        val ch = when (kind) {
            PacketKind.PASSWORD -> if (pkt.effectiveChannel == CHANNEL_PASSWORD_LEGACY) CHANNEL_PASSWORD_LEGACY else CHANNEL_PASSWORD
            PacketKind.EXCLUSIVE -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_EXCLUSIVE
            else -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_NORMAL_OR_LUCKY
        }
        return Decision.Grab(
            kind = kind,
            channel = ch,
            delayMs = 0L,
            needSendPassword = kind == PacketKind.PASSWORD,
            passwordText = if (kind == PacketKind.PASSWORD) pkt.title.trim() else "",
        )
    }

    private val RISK_KEYWORDS = listOf("验证", "风控", "实名", "安全", "异常", "冻结", "限制", "银行卡")
    private val EMPTY_KEYWORDS = listOf("领完", "抢完", "手慢", "已领", "过期", "已退", "已拆")

    /** 解析 `qpay_hb_na_grap` 解密后的 JSON 响应，严控只有真实领到金额才算成功。 */
    fun parseGrabReplyJson(jsonStr: String): GrabOutcome {
        val trimmed = jsonStr.trim()
        if (trimmed.isEmpty()) return GrabOutcome.Failed(-1, "回包为空")
        return try {
            val root = JSONObject(trimmed)
            val retCode = root.optString("retcode", root.optInt("retcode", -1).toString()).toIntOrNull() ?: -1
            val retMsg = root.optString("retmsg", "").trim()
            val state = root.optInt("state", -1)
            val recvObj = root.optJSONObject("recv_object")
            val amountFen = recvObj?.optString("amount", "")?.toLongOrNull()
                ?: recvObj?.optLong("amount", 0L)
                ?: 0L

            if (RISK_KEYWORDS.any { retMsg.contains(it) }) {
                return GrabOutcome.RiskBlocked(retCode, retMsg.ifBlank { "触发安全/实名限制" })
            }
            if (retCode == 0 && state == 5) {
                return GrabOutcome.RiskBlocked(state, retMsg.ifBlank { "领取达到限制" })
            }
            if (retCode == 0 && state == 7) {
                return GrabOutcome.RiskBlocked(state, retMsg.ifBlank { "需要先在 QQ 钱包同意红包协议" })
            }
            if (retCode == 0 && amountFen > 0L && (state == 0 || state == -1)) {
                return GrabOutcome.Grabbed(amountFen, retMsg)
            }
            if (retCode == 0 && (state == 1 || state == 10)) {
                return GrabOutcome.AlreadyGrabbedByMe(state, retMsg.ifBlank { "本人已领过该红包" })
            }
            if (retCode == 0 && state == 2) {
                return GrabOutcome.EmptyOrAlready(state, retMsg.ifBlank { "来晚一步，红包已被领完" })
            }
            if (retCode == 0 && (state != 0 || amountFen <= 0L)) {
                return GrabOutcome.EmptyOrAlready(state, retMsg.ifBlank { "红包已被领完或已过期" })
            }
            if (EMPTY_KEYWORDS.any { retMsg.contains(it) }) {
                return GrabOutcome.EmptyOrAlready(retCode, retMsg)
            }
            GrabOutcome.Failed(retCode, retMsg.ifBlank { "retcode=$retCode" })
        } catch (t: Throwable) {
            GrabOutcome.Failed(-2, "JSON 解析失败：${t.message}")
        }
    }

    /** 是否应自动发送感谢文案（仅在开关开启、文案非空、确认抢到金额且非自己发出时发送）。 */
    fun shouldSendThanks(cfg: Config, outcome: GrabOutcome, isFromSelf: Boolean): Boolean =
        cfg.thanksOn &&
            !isFromSelf &&
            cfg.thanksText.trim().isNotEmpty() &&
            outcome is GrabOutcome.Grabbed &&
            outcome.amountFen > 0L
}

/** 供 UI 勾选的群聊/好友条目。 */
data class RedPacketTarget(
    val id: String,
    val name: String,
)

/** QQ 进程通过 Messenger 回传给 UI 的当前号群聊与全量好友快照。 */
data class RedPacketContactSnapshot(
    val selfUin: String,
    val groups: List<RedPacketTarget>,
    val friends: List<RedPacketTarget>,
) {
    fun encode(): String = JSONObject().apply {
        put("selfUin", selfUin)
        put("groups", JSONArray().apply {
            groups.forEach { g -> put(JSONObject().put("id", g.id).put("name", g.name)) }
        })
        put("friends", JSONArray().apply {
            friends.forEach { f -> put(JSONObject().put("id", f.id).put("name", f.name)) }
        })
    }.toString()

    companion object {
        fun parse(raw: String?): RedPacketContactSnapshot? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                val selfUin = RedPacketPolicy.normalizeId(obj.optString("selfUin", ""))
                if (selfUin.isEmpty()) return null
                fun parseArr(key: String): List<RedPacketTarget> {
                    val arr = obj.optJSONArray(key) ?: return emptyList()
                    val out = ArrayList<RedPacketTarget>(arr.length())
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = RedPacketPolicy.normalizeId(item.optString("id", ""))
                        if (id.isEmpty()) continue
                        val name = item.optString("name", "").trim().ifBlank { id }
                        out += RedPacketTarget(id, name)
                    }
                    return out
                }
                RedPacketContactSnapshot(
                    selfUin = selfUin,
                    groups = parseArr("groups"),
                    friends = parseArr("friends"),
                )
            }.getOrNull()
        }
    }
}

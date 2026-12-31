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
 *  2. 红包类型三开关：
 *     - 普通及拼手气（`normalOn`）：普通红包、拼手气红包（`redChannel=1`）及给自己的专属红包（`redChannel=1024` 且 `selfUin ∈ grapUin`）；
 *     - 口令（`passwordOn`）：文字口令红包（`redChannel=32/6`，先发口令文本并捕获发出消息的 `msgRandom`/`clientSeq` + `msg_md5` 后直拆，跳过 `HBPreGrab`）；
 *     - 语音提醒（`voiceOn`）：语音口令红包（`redChannel=65536`，因腾讯服务端强校验 BDH 音频 ASR 无法免录音直拆，开启后收到时弹高优通知，点击直达原消息手动按住抢）；
 *     画图/K歌/接龙/表情等其余类型一律跳过；
 *  3. 关键词过滤：命中过滤关键词（忽略大小写与零宽/空格干扰）一律跳过不抢（实时监听与历史补领均生效）；
 *  4. 延迟策略：支持固定延迟（`fixed`）或范围随机延迟（`range`，自动纠正 `min > max`）；
 *  5. 感谢文案与系统通知：均独立开关，仅在确认拆包领到金额后触发。
 */
object RedPacketPolicy {

    const val CHAT_TYPE_C2C = 1
    const val CHAT_TYPE_GROUP = 2
    const val CHAT_TYPE_GUILD = 4

    const val CHANNEL_NORMAL_OR_LUCKY = 1
    const val CHANNEL_PASSWORD_LEGACY = 6
    const val CHANNEL_PASSWORD = 32
    const val CHANNEL_EXCLUSIVE = 1024
    /** QQ 9.3.95 `HBUtil.HB_VOICE_LING`：语音口令红包（与 K 歌红包 131072 区分）。 */
    const val CHANNEL_VOICE = 65536
    /** QQ 9.3.95 `GrapHbActivity.ERR_GRPB_HB_RETRY`：大群高并发抢包限流重试码。 */
    const val ERR_GRAB_RETRY = 109028013
    /** QQ `HBUtil.isH5CommonHb`：hb_from >= 100 属于 H5 活动跳转红包，后台直拆无意义。 */
    const val HB_FROM_H5_MIN = 100

    const val MAX_DELAY_MS = 60_000
    const val MAX_THANKS_DELAY_SEC = 60
    const val DEFAULT_THANKS_TEXT = "谢谢老板"
    /** 默认防钓鱼/防测挂过滤关键词（与用户界面预设一致，可自由增删清空）。 */
    val DEFAULT_FILTER_KEYWORDS_LIST: List<String> = listOf(
        "挂", "瓜", "外挂", "卦", "外卦", "外瓜", "桂", "开桂", "测挂", "钓鱼",
    )
    const val DEFAULT_FILTER_KEYWORDS: String = "挂,瓜,外挂,卦,外卦,外瓜,桂,开桂,测挂,钓鱼"
    /** 仅处理新鲜消息，防止断线重连拉取离线历史消息时误抢旧红包或误发感谢。 */
    const val FRESH_WINDOW_SEC = 90L
    /**
     * 监听已在线期间的延迟送达兜底窗口（10 分钟）：
     * 后台/息屏期间若因系统省电或 MSF 休眠导致红包晚到超过 90s，只要该红包发出时间晚于监听绑定时刻，
     * 仍允许在有效窗口内补抢（并自动抑制迟到的感谢文案），不再被 90s 窗口一刀切误杀。
     */
    const val DELAYED_DELIVERY_WINDOW_SEC = 600L
    const val DELAYED_DELIVERY_MAX_WINDOW_SEC = 900L
    /** 监听绑定时间容差（秒），吸收设备本地时钟与腾讯服务器之间的轻微偏差。 */
    const val BOUND_CLOCK_SKEW_GRACE_SEC = 15L
    /** 通知栏厂商推送唤醒后的新鲜窗口（放宽至 5 分钟以覆盖厂商推送延迟、Doze 节流与解冻同步耗时）。 */
    const val PUSH_WAKE_FRESH_WINDOW_SEC = 300L
    /** 息屏长连接保活默认间隔与边界（分钟）。 */
    const val KEEPALIVE_DEFAULT_INTERVAL_MIN = 3
    const val KEEPALIVE_MIN_INTERVAL_MIN = 1
    const val KEEPALIVE_MAX_INTERVAL_MIN = 15
    /** 手动补领历史未领红包窗口：QQ 红包有效期 24 小时。 */
    const val HISTORICAL_WINDOW_SEC = 24L * 3600L

    /** QQ 自身结果/语音提醒通知渠道与 ID 段（推送监听器严格排除，防止自触发回环）。 */
    const val SELF_RESULT_CHANNEL_ID = "autoqqpet_red_packet_result"
    const val SELF_RESULT_NOTIF_ID_MIN = 24_000
    const val SELF_RESULT_NOTIF_ID_MAX = 28_000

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
        VOICE("语音红包"),
        UNSUPPORTED("不支持类型"),
    }

    data class Config(
        val enabled: Boolean = false,
        val listMode: ListMode = ListMode.WHITELIST,
        val selectedGroups: Set<String> = emptySet(),
        val selectedFriends: Set<String> = emptySet(),
        val skipSelf: Boolean = true,
        val normalOn: Boolean = true,
        val passwordOn: Boolean = true,
        val voiceOn: Boolean = false,
        val keywordFilterOn: Boolean = true,
        val filterKeywords: List<String> = DEFAULT_FILTER_KEYWORDS_LIST,
        val notifyOn: Boolean = true,
        val delayMode: DelayMode = DelayMode.RANGE,
        val delayFixedMs: Int = 1_500,
        val delayMinMs: Int = 1_000,
        val delayMaxMs: Int = 2_500,
        val thanksOn: Boolean = false,
        val thanksDelaySec: Int = 3,
        val thanksText: String = DEFAULT_THANKS_TEXT,
        val keepAliveOn: Boolean = false,
        val keepAliveIntervalMin: Int = KEEPALIVE_DEFAULT_INTERVAL_MIN,
        val pushWakeOn: Boolean = false,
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
        val msgId: Long = 0L,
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
            /** 传递给财付通 `qpay_hb_na_grap` 的 `answer` 字段（文字口令红包携带）。 */
            val answerText: String = passwordText,
            /** >0 表示消息超过实时新鲜窗口、经「监听在线延迟送达兜底」放行的延迟秒数（此时不自动发感谢文案）。 */
            val delayedDeliverySec: Long = 0L,
        ) : Decision

        /** 无法后台免交互直拆的红包（如语音红包需真人录音过腾讯 ASR），仅发点击直达原消息的通知提醒。 */
        data class NotifyOnly(
            val kind: PacketKind,
            val reason: String,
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

    /** 解析过滤关键词列表（支持中英文逗号、顿号、分号、空格、竖线与换行分隔，按大小写无关去重保序）。 */
    fun parseKeywords(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (part in raw.split(',', '，', '、', ';', '；', '|', '\n', '\r', '\t', ' ')) {
            val clean = stripZeroWidth(part).trim()
            if (clean.isEmpty()) continue
            val key = clean.lowercase()
            if (seen.add(key)) out += clean
        }
        return out
    }

    fun encodeKeywords(keywords: Collection<String>): String {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (item in keywords) {
            val clean = stripZeroWidth(item).trim()
            if (clean.isEmpty()) continue
            val key = clean.lowercase()
            if (seen.add(key)) out += clean
        }
        return out.joinToString(",")
    }

    /** 界面摘要展示（如 `挂、瓜、外挂、卦、外卦、外瓜、桂、开桂、…`）。 */
    fun formatKeywordsPreview(keywords: List<String>, maxShow: Int = 8): String {
        if (keywords.isEmpty()) return "未设置（不过滤）"
        val head = keywords.take(maxShow).joinToString("、")
        return if (keywords.size > maxShow) "$head、…" else head
    }

    private fun stripZeroWidth(s: String): String =
        s.replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace("\uFEFF", "")

    private fun compactForKeywordMatch(s: String): String = buildString(s.length) {
        for (ch in stripZeroWidth(s)) {
            if (!ch.isWhitespace()) append(ch)
        }
    }

    /**
     * 判断红包标题/祝福语或口令是否命中过滤关键词；命中则返回命中的关键词，否则返回 null。
     * 同时检测原文与去除零宽字符/空白后的紧凑文本，可拦住「外 挂」「开\u200B桂」等插空变体。
     */
    fun matchBlockedKeyword(title: String, keywords: Collection<String>): String? {
        if (title.isBlank() || keywords.isEmpty()) return null
        val cleanTitle = stripZeroWidth(title)
        val compactTitle = compactForKeywordMatch(cleanTitle)
        for (rawKw in keywords) {
            val kw = stripZeroWidth(rawKw).trim()
            if (kw.isEmpty()) continue
            if (cleanTitle.contains(kw, ignoreCase = true)) return kw
            val compactKw = compactForKeywordMatch(kw)
            if (compactKw.isNotEmpty() && compactTitle.contains(compactKw, ignoreCase = true)) return kw
        }
        return null
    }

    fun classifyKind(redChannel: Int, channelId: Int, grapUin: List<Long>): PacketKind {
        val ch = if (redChannel > 0) redChannel else channelId
        return when (ch) {
            CHANNEL_NORMAL_OR_LUCKY -> if (grapUin.isNotEmpty()) PacketKind.EXCLUSIVE else PacketKind.NORMAL_OR_LUCKY
            CHANNEL_EXCLUSIVE -> PacketKind.EXCLUSIVE
            CHANNEL_PASSWORD, CHANNEL_PASSWORD_LEGACY -> PacketKind.PASSWORD
            CHANNEL_VOICE -> PacketKind.VOICE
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

    /** 计算监听在线期间的延迟送达兜底窗口（秒）：至少覆盖 10 分钟与保活周期 + 3 分钟余量，封顶 15 分钟。 */
    fun delayedDeliveryWindowSec(keepAliveIntervalMin: Int): Long {
        val intervalSec = keepAliveIntervalMin.coerceIn(
            KEEPALIVE_MIN_INTERVAL_MIN,
            KEEPALIVE_MAX_INTERVAL_MIN,
        ) * 60L
        return maxOf(DELAYED_DELIVERY_WINDOW_SEC, intervalSec + 180L)
            .coerceAtMost(DELAYED_DELIVERY_MAX_WINDOW_SEC)
    }

    /** 综合判定是否抢该红包以及抢包参数。 */
    fun decide(
        cfg: Config,
        pkt: IncomingPacket,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        rng: Random = Random.Default,
        freshWindowSec: Long = FRESH_WINDOW_SEC,
        listenerBoundAtSec: Long = 0L,
        delayedWindowSec: Long = DELAYED_DELIVERY_WINDOW_SEC,
    ): Decision {
        if (!cfg.enabled) return Decision.Skip("自动抢红包未开启")
        if (pkt.billNo.isBlank() || pkt.authkey.isBlank()) return Decision.Skip("红包参数不完整")
        if (pkt.chatType != CHAT_TYPE_C2C && pkt.chatType != CHAT_TYPE_GROUP) {
            return Decision.Skip("仅处理群聊与好友私聊红包（chatType=${pkt.chatType}）")
        }
        if (pkt.grabState != 0) return Decision.Skip("红包已被标记为已处理（grabState=${pkt.grabState}）")
        var delayedDeliverySec = 0L
        if (pkt.msgTimeSec > 0L && nowSec > pkt.msgTimeSec) {
            val ageSec = nowSec - pkt.msgTimeSec
            if (ageSec > freshWindowSec) {
                val sentAfterBind = listenerBoundAtSec > 0L &&
                    pkt.msgTimeSec >= (listenerBoundAtSec - BOUND_CLOCK_SKEW_GRACE_SEC)
                val effectiveDelayedCap = maxOf(freshWindowSec, delayedWindowSec)
                if (sentAfterBind && ageSec <= effectiveDelayedCap) {
                    delayedDeliverySec = ageSec
                } else {
                    val limitSec = if (sentAfterBind) effectiveDelayedCap else freshWindowSec
                    return Decision.Skip("历史红包消息（已发出 ${ageSec}s，超过 ${limitSec}s），跳过防误抢")
                }
            }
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
            PacketKind.NORMAL_OR_LUCKY -> {
                if (!cfg.normalOn) return Decision.Skip("未开启普通及拼手气红包")
            }
            PacketKind.EXCLUSIVE -> {
                if (!cfg.normalOn) return Decision.Skip("未开启普通及拼手气红包")
                val selfLong = normalizeId(pkt.selfUin).toLongOrNull()
                if (selfLong == null || selfLong !in pkt.grapUin) {
                    return Decision.Skip("专属红包接收人不是自己，跳过")
                }
            }
            PacketKind.PASSWORD -> {
                if (!cfg.passwordOn) return Decision.Skip("未开启口令红包")
                if (pkt.title.isBlank()) return Decision.Skip("口令红包口令为空")
            }
            PacketKind.VOICE -> {
                if (!cfg.voiceOn) return Decision.Skip("未开启语音红包提醒")
                if (pkt.title.isBlank()) return Decision.Skip("语音红包口令为空")
            }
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

        if (cfg.keywordFilterOn && cfg.filterKeywords.isNotEmpty()) {
            val hit = matchBlockedKeyword(pkt.title, cfg.filterKeywords)
            if (hit != null) {
                return Decision.Skip("命中过滤关键词「$hit」，跳过")
            }
        }

        // 语音红包受腾讯服务端 BDH 音频 ASR 校验约束，不能免录音直拆：命中名单且未触发关键词过滤时发直达通知提醒手动抢
        if (kind == PacketKind.VOICE) {
            return Decision.NotifyOnly(
                kind = PacketKind.VOICE,
                reason = "语音红包需按住录制人声通过腾讯语音识别，已发通知点击直达原消息手动抢",
            )
        }

        val delayMs = computeDelayMs(cfg, rng)
        val ch = when (kind) {
            PacketKind.PASSWORD -> if (pkt.effectiveChannel == CHANNEL_PASSWORD_LEGACY) CHANNEL_PASSWORD_LEGACY else CHANNEL_PASSWORD
            PacketKind.EXCLUSIVE -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_EXCLUSIVE
            else -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_NORMAL_OR_LUCKY
        }
        val cleanTitle = pkt.title.trim()
        return Decision.Grab(
            kind = kind,
            channel = ch,
            delayMs = delayMs,
            needSendPassword = kind == PacketKind.PASSWORD,
            passwordText = if (kind == PacketKind.PASSWORD) cleanTitle else "",
            answerText = if (kind == PacketKind.PASSWORD) cleanTitle else "",
            delayedDeliverySec = delayedDeliverySec,
        )
    }

    /**
     * 手动一键补领历史未领红包判定（独立于自动监听总开关 `enabled`）：
     * - 仅允许 24 小时有效期内的未处理红包（`grabState == 0`）；
     * - 严格遵守用户的黑白名单、跳过自己发的、三大红包类型开关、关键词过滤与专属红包接收人过滤；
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
            PacketKind.NORMAL_OR_LUCKY -> {
                if (!cfg.normalOn) return Decision.Skip("未开启普通及拼手气红包")
            }
            PacketKind.EXCLUSIVE -> {
                if (!cfg.normalOn) return Decision.Skip("未开启普通及拼手气红包")
                val selfLong = normalizeId(pkt.selfUin).toLongOrNull()
                if (selfLong == null || selfLong !in pkt.grapUin) {
                    return Decision.Skip("专属红包接收人不是自己")
                }
            }
            PacketKind.PASSWORD -> {
                if (!cfg.passwordOn) return Decision.Skip("未开启口令红包")
                if (pkt.title.isBlank()) return Decision.Skip("口令红包口令为空")
            }
            PacketKind.VOICE -> return Decision.Skip("语音红包需按住录音通过腾讯语音识别，不支持后台自动补领")
        }

        val targetId = if (pkt.chatType == CHAT_TYPE_C2C) {
            normalizeId(pkt.peerUin).ifEmpty { normalizeId(pkt.senderUin) }
        } else {
            normalizeId(pkt.peerUin)
        }
        if (!isTargetAllowed(cfg.listMode, pkt.chatType, targetId, cfg.selectedGroups, cfg.selectedFriends)) {
            return Decision.Skip(if (cfg.listMode == ListMode.WHITELIST) "不在白名单内" else "在黑名单内")
        }

        if (cfg.keywordFilterOn && cfg.filterKeywords.isNotEmpty()) {
            val hit = matchBlockedKeyword(pkt.title, cfg.filterKeywords)
            if (hit != null) {
                return Decision.Skip("命中过滤关键词「$hit」，跳过")
            }
        }

        val ch = when (kind) {
            PacketKind.PASSWORD -> if (pkt.effectiveChannel == CHANNEL_PASSWORD_LEGACY) CHANNEL_PASSWORD_LEGACY else CHANNEL_PASSWORD
            PacketKind.EXCLUSIVE -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_EXCLUSIVE
            else -> if (pkt.effectiveChannel > 0) pkt.effectiveChannel else CHANNEL_NORMAL_OR_LUCKY
        }
        val cleanTitle = pkt.title.trim()
        return Decision.Grab(
            kind = kind,
            channel = ch,
            delayMs = 0L,
            needSendPassword = kind == PacketKind.PASSWORD,
            passwordText = if (kind == PacketKind.PASSWORD) cleanTitle else "",
            answerText = if (kind == PacketKind.PASSWORD) cleanTitle else "",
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

    /** 是否应自动发送感谢文案（仅在开关开启、文案非空、确认抢到金额、非自己发出且非延迟补达时发送）。 */
    fun shouldSendThanks(
        cfg: Config,
        outcome: GrabOutcome,
        isFromSelf: Boolean,
        delayedDeliverySec: Long = 0L,
    ): Boolean =
        cfg.thanksOn &&
            !isFromSelf &&
            delayedDeliverySec <= 0L &&
            cfg.thanksText.trim().isNotEmpty() &&
            outcome is GrabOutcome.Grabbed &&
            outcome.amountFen > 0L

    /** 系统通知栏文案（纯逻辑，供单测直接验证）。 */
    data class GrabNotificationCopy(
        val title: String,
        val content: String,
        val bigText: String,
    )

    fun formatGrabNotification(
        pkt: IncomingPacket,
        kind: PacketKind,
        amountFen: Long,
        resolvedPeerName: String = pkt.peerName,
        resolvedSenderName: String = pkt.senderName,
    ): GrabNotificationCopy {
        val yuan = RedPacketHistory.formatYuan(amountFen)
        val kindPrefix = when (kind) {
            PacketKind.PASSWORD -> "口令红包"
            PacketKind.VOICE -> "语音红包"
            PacketKind.EXCLUSIVE -> "专属红包"
            else -> "红包"
        }
        val title = "领到$kindPrefix +$yuan 元"
        val peerLabel = resolvedPeerName.trim().ifBlank { pkt.peerUin }
        val senderLabel = resolvedSenderName.trim().ifBlank { pkt.senderUin }
        val cleanWish = pkt.title.trim()
        val content = buildString {
            if (pkt.chatType == CHAT_TYPE_GROUP) {
                append("群「").append(peerLabel).append("」")
                if (senderLabel.isNotEmpty()) append(" · ").append(senderLabel)
            } else {
                append("好友「").append(peerLabel.ifBlank { senderLabel }).append("」")
            }
            if (cleanWish.isNotEmpty()) append("：「").append(cleanWish.take(36)).append("」")
        }
        val bigText = "$content\n点击定位到原红包消息"
        return GrabNotificationCopy(title = title, content = content, bigText = bigText)
    }

    /** 语音红包仅提醒文案（点击系统通知直达原消息手动按住抢）。 */
    fun formatVoiceAlertNotification(
        pkt: IncomingPacket,
        resolvedPeerName: String = pkt.peerName,
        resolvedSenderName: String = pkt.senderName,
    ): GrabNotificationCopy {
        val peerLabel = resolvedPeerName.trim().ifBlank { pkt.peerUin }
        val senderLabel = resolvedSenderName.trim().ifBlank { pkt.senderUin }
        val cleanWish = pkt.title.trim()
        val content = buildString {
            if (pkt.chatType == CHAT_TYPE_GROUP) {
                append("群「").append(peerLabel).append("」")
                if (senderLabel.isNotEmpty()) append(" · ").append(senderLabel)
            } else {
                append("好友「").append(peerLabel.ifBlank { senderLabel }).append("」")
            }
            if (cleanWish.isNotEmpty()) append("：「").append(cleanWish.take(36)).append("」")
        }
        val bigText = "$content\n语音红包需真人录音验证，点击直达原消息手动抢"
        return GrabNotificationCopy(
            title = "收到语音红包 · 点击去手动抢",
            content = content,
            bigText = bigText,
        )
    }

    /** 是否为文字口令红包通道（QQ 官方 `CommandHbGrabber`：跳过 `HBPreGrab`，提交发出口令消息的 `msg_md5`/`msgRandom`/`clientSeq`）。 */
    fun isCommandChannel(channel: Int): Boolean =
        channel == CHANNEL_PASSWORD || channel == CHANNEL_PASSWORD_LEGACY

    /** 计算口令文本的小写 32 位 UTF-8 MD5（对齐 QQ `CommandHbGrabber`：`toMD5(answer).lowercase(Locale.ROOT)`）。 */
    fun md5HexLower(text: String): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"

    /** 系统通知栏厂商推送红包命中提示。 */
    data class PushWakeHint(
        val peerHint: String,
        val bodyHint: String,
        val isVoiceHint: Boolean,
    )

    /** 推送唤醒定位用的候选会话。 */
    data class PushWakePeer(
        val chatType: Int,
        val peerUin: String,
        val peerUid: String,
        val peerName: String,
        val msgTimeSec: Long = 0L,
    )

    private val PUSH_COUNT_SUFFIX_RE = Regex("""\s*[（(]\s*\d+\s*条(?:(?:新)?消息)?\s*[)）]\s*$""")
    private val PUSH_COUNT_PREFIX_RE = Regex("""^[\[【(（]\s*\d+\s*条(?:(?:新)?消息)?\s*[\]】)）]\s*""")
    private val PUSH_LINE_PREFIX_RE = Regex("""^([^:：]{1,40})[:：]\s*(.+)$""")
    private val GENERIC_QQ_TITLES = setOf("qq", "手机qq", "腾讯qq", "新消息", "qq消息")

    /**
     * 判定一条系统通知栏通知是否为 QQ / 厂商推送的红包通知（纯函数，零 Android 依赖）：
     * - 仅匹配 QQ 包名（`com.tencent.mobileqq`），绝不读取其他应用；
     * - 严格排除本模块自己发出的领取结果/语音提醒通知（渠道或 ID 段命中一律忽略防回环）；
     * - 同时扫描 `bigText`、`text`、`tickerText`、`subText` 与 InboxStyle/MessagingStyle 的 [extraLines]，
     *   避免多条未读消息折叠后 `EXTRA_TEXT` 仅显示「3条新消息」而漏掉红包行；
     * - 严格只匹配 QQ 红包占位符（`[QQ红包]` / `[红包]` / `[语音红包]` / `发来一个红包` / `发了一个红包` / `收到一个红包`）；
     * - 提取群名/好友名提示并去除 `(N条新消息)` / `[N条]` 合并前缀后缀，供 QQ 侧精准拉取目标会话。
     */
    fun matchPushNotification(
        packageName: String?,
        channelId: String?,
        notificationId: Int,
        title: String?,
        text: String?,
        bigText: String? = null,
        subText: String? = null,
        tickerText: String? = null,
        extraLines: List<String> = emptyList(),
    ): PushWakeHint? {
        if (packageName?.trim() != "com.tencent.mobileqq") return null
        if (channelId == SELF_RESULT_CHANNEL_ID) return null
        if (notificationId in SELF_RESULT_NOTIF_ID_MIN until SELF_RESULT_NOTIF_ID_MAX) return null

        val rawTitle = title.orEmpty().trim()
        val bodies = buildList {
            extraLines.asReversed().forEach { line -> line.trim().takeIf { it.isNotEmpty() }?.let(::add) }
            bigText?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            text?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            tickerText?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            subText?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        if (bodies.isEmpty() && rawTitle.isEmpty()) return null

        val matchedLine = bodies
            .flatMap { it.lineSequence().map(String::trim).filter(String::isNotEmpty) }
            .firstOrNull(::containsRedPacketPushMarker)
            ?: rawTitle.takeIf(::containsRedPacketPushMarker)
            ?: return null

        val cleanedTitle = cleanPushTitle(rawTitle)
        val cleanedMatchedLine = matchedLine.replace(PUSH_COUNT_PREFIX_RE, "").trim()
        val peerHint = when {
            cleanedTitle.isNotEmpty() && cleanedTitle.lowercase() !in GENERIC_QQ_TITLES -> cleanedTitle
            else -> {
                val fromLine = PUSH_LINE_PREFIX_RE.find(cleanedMatchedLine)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                cleanPushTitle(fromLine).takeIf { it.lowercase() !in GENERIC_QQ_TITLES }.orEmpty()
            }
        }
        val isVoiceHint = matchedLine.contains("[语音红包]") || matchedLine.contains("语音红包")
        return PushWakeHint(
            peerHint = peerHint.take(48),
            bodyHint = cleanedMatchedLine.take(96),
            isVoiceHint = isVoiceHint,
        )
    }

    private fun containsRedPacketPushMarker(s: String): Boolean =
        s.contains("[QQ红包]", ignoreCase = true) ||
            s.contains("【QQ红包】", ignoreCase = true) ||
            s.contains("[红包]") ||
            s.contains("【红包】") ||
            s.contains("[语音红包]") ||
            s.contains("【语音红包】") ||
            s.contains("发来一个红包") ||
            s.contains("发了一个红包") ||
            s.contains("收到一个红包")

    private fun cleanPushTitle(raw: String): String =
        raw.trim()
            .replace(PUSH_COUNT_PREFIX_RE, "")
            .replace(PUSH_COUNT_SUFFIX_RE, "")
            .trim()

    /**
     * 根据推送通知里的会话名提示（[peerHint]）与用户黑白名单，精选最多 [maxTargets] 个待同步目标：
     *  1. 先按名称精确匹配（忽略大小写），再按包含关系匹配（适配超长群名被系统省略）；
     *  2. 若无名称提示或未命中（例如锁屏隐藏通知详情仅显示「QQ: [QQ红包]」），回落到最近活跃且符合黑白名单的会话前 [maxTargets] 个，
     *     再回落到白名单前 [maxTargets] 个群/好友，硬上限防滥刷。
     */
    fun selectPushWakePeers(
        peerHint: String,
        cfg: Config,
        groups: List<RedPacketTarget>,
        recentChats: List<PushWakePeer>,
        maxTargets: Int = 3,
    ): List<PushWakePeer> {
        val cap = maxTargets.coerceIn(1, 5)
        val hint = cleanPushTitle(peerHint)
        val hintLow = hint.lowercase()

        // 汇总全部符合黑白名单的候选（近期会话优先保留 UID 与时间戳，再补入群聊名册）
        val allowed = LinkedHashMap<String, PushWakePeer>()
        fun keyOf(ct: Int, uin: String) = "$ct|$uin"
        for (rc in recentChats.sortedByDescending { it.msgTimeSec }) {
            val uin = normalizeId(rc.peerUin)
            if (uin.isEmpty()) continue
            if (!isTargetAllowed(cfg.listMode, rc.chatType, uin, cfg.selectedGroups, cfg.selectedFriends)) continue
            allowed.putIfAbsent(keyOf(rc.chatType, uin), rc.copy(peerUin = uin))
        }
        for (g in groups) {
            val gid = normalizeId(g.id)
            if (gid.isEmpty()) continue
            if (!isTargetAllowed(cfg.listMode, CHAT_TYPE_GROUP, gid, cfg.selectedGroups, cfg.selectedFriends)) continue
            val k = keyOf(CHAT_TYPE_GROUP, gid)
            val prev = allowed[k]
            if (prev == null) {
                allowed[k] = PushWakePeer(CHAT_TYPE_GROUP, gid, gid, g.name.ifBlank { gid }, 0L)
            } else if ((prev.peerName.isBlank() || prev.peerName == gid) && g.name.isNotBlank()) {
                allowed[k] = prev.copy(peerName = g.name)
            }
        }
        if (allowed.isEmpty()) return emptyList()

        val result = ArrayList<PushWakePeer>(cap)
        val pickedKeys = HashSet<String>()
        fun addIfRoom(p: PushWakePeer) {
            if (result.size >= cap) return
            val k = keyOf(p.chatType, p.peerUin)
            if (pickedKeys.add(k)) result += p
        }

        if (hintLow.isNotEmpty()) {
            // 1) 精确匹配（名称或 QQ/群号）
            allowed.values
                .filter { it.peerName.trim().lowercase() == hintLow || it.peerUin == hint }
                .sortedByDescending { it.msgTimeSec }
                .forEach(::addIfRoom)
            // 2) 包含匹配（例如超长群名被系统截断或通知带备注后缀）
            if (result.isEmpty() && hintLow.length >= 2) {
                allowed.values
                    .filter { p ->
                        val n = p.peerName.trim().lowercase()
                        n.isNotEmpty() && (n.contains(hintLow) || hintLow.contains(n))
                    }
                    .sortedByDescending { it.msgTimeSec }
                    .forEach(::addIfRoom)
            }
        }

        // 3) 未命中具体名称时，兜底取最近活跃的允许会话（或白名单优先群），最多 cap 个
        if (result.isEmpty()) {
            allowed.values
                .sortedWith(compareByDescending<PushWakePeer> { it.msgTimeSec }.thenBy { it.chatType != CHAT_TYPE_GROUP })
                .forEach(::addIfRoom)
        }
        return result
    }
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

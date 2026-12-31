package io.github.juwanhwang.autoqqpet.pet

import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.pet.service.FriendApi
import kotlin.random.Random

/**
 * 好友互动编排：PK / 访问 / 踩踩 / 代喂代洗 / 一键照顾 / 福袋。
 * 全部经 [FriendPolicy] 名单门控 + 每日上限 + 失败自动拉黑；动作间随机间隔（风控敏感，参考 copilot #19）。
 */
class FriendManager(
    private val service: QQPetService,
    private val policy: FriendPolicy,
    private val selfUin: String?,
    private val daily: DailyStore? = null,
    private val log: (String) -> Unit = { PLog.i("Friend", it) },
    /** 一次可能连喂多块，设置中途关闭或改量后不能继续执行旧计划。 */
    private val hireFeedCurrent: (HireFeedPlan) -> Boolean = { true },
    /** PK 输了是否拉黑对方（设置「PK 输了拉黑对方」，默认开＝旧行为）；每次打之前现读，改设置立即生效。 */
    private val pkBlacklistOnLoss: () -> Boolean = { true },
) {

    /** 踩踩被服务端拒绝时的分类（纯函数，可单测）。 */
    enum class PokeRejectKind { REPEAT, TRANSIENT_RATE_LIMIT, PERMANENT_SKIP }

    /**
     * 拆福袋（`0x9d71_0`）被服务端拒绝时的精细分类（纯函数，可单测）：
     *  - [DAILY_CAP]：账号级今日开袋次数达上限（如 `code=135098 今天开袋次数已达上限`），必须立即中止本轮并当日停扫；
     *  - [RISK_CONTROL]：安全/风控/封控/频控/验证拦截，必须立即中止本轮并进入长冷却或当日熔断；
     *  - [PERMANENT_BAG]：仅当前单个福袋终态（已领完/来晚一步/过期/已拆/不存在），标该袋已见后可继续；
     *  - [TRANSIENT]：偶发网络/繁忙瞬态错误，不标已见，连续命中则停本轮短退避防止刷包。
     */
    enum class CoinBagRejectKind { DAILY_CAP, RISK_CONTROL, PERMANENT_BAG, TRANSIENT }

    companion object {
        /** 每轮代照顾/福袋最多看几个好友（一轮发包数有上限）。 */
        private const val ROUND_FRIENDS = 6
        /** 选 PK 对手时最多为几个候选现读战力（每个一条 0x9b62，结果缓存 6 小时）。 */
        private const val PK_PROBE = 8
        private const val POWER_TTL_MS = 6 * 3600_000L
        private const val SELF_POWER_TTL_MS = 3600_000L
        /** 火花/全量刷新最多翻页数（每页 10 人，300 页 = 3000 好友上限，彻底突破 200 人短池限制）。 */
        private const val FULL_ROSTER_MAX_PAGES = 300
        /** 火花名册多久全量翻一次（好友上千时一次要翻上百页）。 */
        private const val ROSTER_TTL_MS = 6 * 3600_000L
        /** 同轮复用好友池缓存时长（避免一轮 tick 内 careRound/coinBagRound/pkOnce 连续 3 次重复拉 0x985d）。 */
        private const val POOL_SHORT_TTL_MS = 60_000L
        /** PK 扫完一轮找不到合格对手后的冷却时长（30 分钟，避免频繁扫 5 个好友战力 0x9b62）。 */
        private const val PK_NO_OPP_COOLDOWN_MS = 30 * 60_000L

        /**
         * PK 对手资格集合（纯函数，可单测）：
         *  - [ignorePowerLimit] 为真（PK 白名单指定好友）时跳过战力上限筛选，保留全部候选；
         *  - 战力已知时只留 ≤ 我方 [marginPct]% 的（使用 Long 防高倍率溢出）；
         *  - 我方战力未知、或没人战力已知时资格无从判，整批候选都算（名单 + 输一次拉黑兜底）。
         */
        fun qualified(
            cands: List<Pair<FriendApi.Friend, Long>>,
            mine: Long,
            marginPct: Int,
            ignorePowerLimit: Boolean = false,
        ): List<FriendApi.Friend> {
            if (cands.isEmpty()) return emptyList()
            if (ignorePowerLimit) return cands.map { it.first }
            val known = cands.filter { it.second > 0 }
            if (mine <= 0 || known.isEmpty()) return cands.map { it.first }
            val limitPct = marginPct.toLong()
            return known.filter { it.second * 100L <= mine * limitPct }.map { it.first }
        }

        private val POKE_REPEAT_HINTS = listOf("今天已", "今日已", "已踩过", "已经踩", "重复踩", "已赞过", "已经赞")
        private val POKE_PERMANENT_HINTS = listOf("上限", "非好友", "不是好友", "不存在", "未开通", "黑名单", "拉黑", "已删除", "无权限")
        private val POKE_RATE_LIMIT_HINTS = listOf(
            "频", "过快", "太快", "限流", "繁忙", "稍后再试", "稍后重试", "系统忙", "服务忙", "超时", "网络", "系统错误",
            "安全", "风控", "封控", "封禁", "冻结", "验证", "拦截", "异常",
        )
        /** 账号级「今日开袋次数已达上限」业务码（真机实证：`code=135098 今天开袋次数...`）。 */
        const val CODE_COINBAG_DAILY_CAP = 135098
        private val COINBAG_DAILY_CAP_CODES = setOf(CODE_COINBAG_DAILY_CAP)
        private val COINBAG_DAILY_CAP_HINTS = listOf(
            "今天开袋", "今日开袋", "开袋次数", "领取次数", "次数已达上限",
            "今日上限", "今天上限", "每日上限", "已达上限", "达到上限", "上限", "明天再来", "明日再来",
        )
        private val COINBAG_SEVERE_RISK_HINTS = listOf(
            "安全", "风控", "封控", "封禁", "冻结", "验证码", "验证", "风险", "拦截", "异常",
        )
        private val COINBAG_RISK_HINTS = COINBAG_SEVERE_RISK_HINTS + listOf(
            "频繁", "操作过快", "太快", "限流", "请求过多", "限制", "禁止", "黑名单", "不可操作",
        )
        /** 仅针对单个福袋的永久不可领业务码（不含 135098 今日全局上限）：已领完/来晚一步/过期/已拆等，命中才记 `markBag`。 */
        private val COINBAG_PERMANENT_BAG_CODES = setOf(135079, 135091, 135092, 135093, 135094, 135095, 135096)
        private val COINBAG_PERMANENT_BAG_HINTS = listOf("已领", "领完", "抢光", "来晚", "已拆", "过期", "失效", "不存在", "已结束")

        /**
         * 对拆福袋服务端拒单分类（纯函数，可单测）：
         * 优先级：`DAILY_CAP`（如 135098/上限） > `RISK_CONTROL`（安全/风控/频控） > `PERMANENT_BAG`（单袋领完/来晚/过期） > `TRANSIENT`。
         */
        internal fun classifyCoinBagRejection(code: Int, message: String): CoinBagRejectKind {
            val m = message.trim()
            if (code in COINBAG_DAILY_CAP_CODES || COINBAG_DAILY_CAP_HINTS.any { m.contains(it) }) {
                return CoinBagRejectKind.DAILY_CAP
            }
            if (COINBAG_RISK_HINTS.any { m.contains(it) }) {
                return CoinBagRejectKind.RISK_CONTROL
            }
            if (code in COINBAG_PERMANENT_BAG_CODES || COINBAG_PERMANENT_BAG_HINTS.any { m.contains(it) }) {
                return CoinBagRejectKind.PERMANENT_BAG
            }
            return CoinBagRejectKind.TRANSIENT
        }

        /** 是否属于严重安全/封控/验证类风控拒单（首次直接冷却 2 小时，二次当日熔断）。 */
        internal fun isCoinBagSevereRisk(code: Int, message: String): Boolean {
            val m = message.trim()
            return COINBAG_SEVERE_RISK_HINTS.any { m.contains(it) }
        }

        /** 兼容旧调用：判断拆袋拒单是否不再重试当前袋（含单袋终态与今日上限）。 */
        internal fun isCoinBagPermanentRejection(code: Int, message: String): Boolean =
            when (classifyCoinBagRejection(code, message)) {
                CoinBagRejectKind.PERMANENT_BAG, CoinBagRejectKind.DAILY_CAP -> true
                CoinBagRejectKind.RISK_CONTROL, CoinBagRejectKind.TRANSIENT -> false
            }

        /**
         * 区分踩踩拒单原因：
         *  - `REPEAT`（136202 或文案提示今日已踩）→ 视作今日已完成，记入 `pokedToday`；
         *  - `TRANSIENT_RATE_LIMIT`（频控/过快/繁忙/超时）→ **绝不**记入 `spark_skip`，走退避后原位重试，防止连环误跳过几十个好友；
         *  - `PERMANENT_SKIP`（非好友/未开通/对方限制等业务拒单）→ 记入 `spark_skip`（自动踩跳过，手动踩踩允许重试）。
         */
        internal fun classifyPokeRejection(code: Int, message: String): PokeRejectKind {
            val m = message.trim()
            if (code == Proto.CODE_POKE_REPEAT || POKE_REPEAT_HINTS.any { m.contains(it) }) {
                return PokeRejectKind.REPEAT
            }
            if (POKE_PERMANENT_HINTS.none { m.contains(it) } && POKE_RATE_LIMIT_HINTS.any { m.contains(it) }) {
                return PokeRejectKind.TRANSIENT_RATE_LIMIT
            }
            return PokeRejectKind.PERMANENT_SKIP
        }

        /**
         * PK 选敌（纯函数，可单测）：在 [qualified] 资格集合里均匀随机抽一个。
         * 以前固定挑最弱的那个，2026-10-18 全天 10 场全打在同一个人身上，用户要求打散；
         * 有人知道战力而没人够弱 → 集合为空 → 不打（与原口径一致）。
         */
        fun choose(
            cands: List<Pair<FriendApi.Friend, Long>>,
            mine: Long,
            marginPct: Int,
            random: Random = Random.Default,
            ignorePowerLimit: Boolean = false,
        ): FriendApi.Friend? =
            qualified(cands, mine, marginPct, ignorePowerLimit).randomOrNull(random)
    }

    private var selfPowerCache = -1L
    /** 共用节流器：上次好友写请求的时刻（进程级，跨轮）。 */
    @Volatile private var lastFriendWriteAt = 0L
    /** 被踩明细第一次读通时留一行日志（每进程一次）：成功读取默认无痕，出问题时无从分辨“读通了没人”与“根本没读通”。 */
    @Volatile private var visitorReadLogged = false
    private var selfPowerAt = 0L
    private val powerCache = HashMap<String, Pair<Long, Long>>()   // petId → (战力, 读取时刻)
    private var shortPoolCache: Pair<Long, List<FriendApi.Friend>>? = null
    private val friendPetIdCache = HashMap<String, String>()       // uin → petId（账号级缓存，切号清空）
    @Volatile private var cachedAccountUin: String = selfUin.orEmpty()
    /** 大小号联动受保护的 QQ 集合（目标大号 ∪ 信任伙伴）：输局或失败绝不允许自动拉黑。 */
    @Volatile var protectedPkUins: Set<String> = emptySet()
    /** PK 8.5~10.5s 结算等待钩子（生产走 sleepRandom；单测可注入空实现加速）。 */
    @Volatile internal var pkSettleSleep: (Int, Int) -> Unit = ::sleepRandom
    /** 连续拆多个福袋之间的防风控节流等待钩子（生产默认 1.2~2.5s 随机；单测可注入空实现加速）。 */
    @Volatile internal var coinBagSleep: (Int, Int) -> Unit = ::sleepRandom

    /** 检测运行中是否切换了 QQ 账号；若已切号则清空内存级好友/战力缓存，防止拿上一账号缓存跨号操作。 */
    private fun ensureAccountCachesFresh(): String {
        val cur = liveSelfUin()
        if (cur.isNotEmpty() && cachedAccountUin.isNotEmpty() && cur != cachedAccountUin) {
            shortPoolCache = null
            patPoolCache = null
            selfPowerCache = -1L
            selfPowerAt = 0L
            powerCache.clear()
            friendPetIdCache.clear()
            log("🔄 好友缓存检测到 QQ 切号（$cachedAccountUin → $cur），已清空旧账号内存缓存")
        }
        if (cur.isNotEmpty()) cachedAccountUin = cur
        return cur
    }

    /**
     * 稳定解析目标好友的 petId（账号级内存缓存）：
     * `activeHire`（匹配 uin）→ 短池 `pool()` → 火花缓存 → 全量名册 `rosterWithStatus()` → 兜底 `0x976c_0`（直接用 UIN 查）。
     */
    fun resolveFriendPetId(targetUin: String, forceRefresh: Boolean = false): String {
        val clean = AccountLinkPolicy.normalizeUin(targetUin)
        if (clean.isEmpty()) return ""
        val self = ensureAccountCachesFresh()
        if (!forceRefresh) {
            friendPetIdCache[clean]?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        policy.activeHire()?.takeIf { it.first == clean && it.second.isNotEmpty() }?.let {
            friendPetIdCache[clean] = it.second
            return it.second
        }
        pool(forceFresh = forceRefresh).firstOrNull { it.uin == clean && it.petId.isNotEmpty() }?.let {
            friendPetIdCache[clean] = it.petId
            return it.petId
        }
        policy.sparks(self).firstOrNull { it.uin == clean && it.petId.isNotEmpty() }?.let {
            friendPetIdCache[clean] = it.petId
            return it.petId
        }
        PetResult.read { service.friend.rosterWithStatus(maxPages = FULL_ROSTER_MAX_PAGES) }.getOrNull()
            ?.friends?.firstOrNull { it.uin == clean && it.petId.isNotEmpty() }?.let {
                friendPetIdCache[clean] = it.petId
                return it.petId
            }
        val fromProfile = PetResult.read { service.profile.friendProfileRaw(clean) }.getOrNull()
            ?.let { Parsers.friendPetId(it, clean) }.orEmpty()
        if (fromProfile.isNotEmpty()) {
            friendPetIdCache[clean] = fromProfile
        }
        return fromProfile
    }

    /** 我方战力：三属性之和（0x9b62）优先，读不到退回 0x9ad4。 */
    fun selfPower(): Long {
        val now = System.currentTimeMillis()
        if (selfPowerCache < 0 || now - selfPowerAt > SELF_POWER_TTL_MS) {
            val attrs = PetResult.read { service.profile.attributes() }.getOrNull()
            selfPowerCache = attrs?.power ?: PetResult.read { service.profile.pkPower().power }.getOrNull() ?: 0L
            selfPowerAt = now
            log("⚔️ 我方战力=${if (selfPowerCache > 0) selfPowerCache else "未读到"}${attrs?.let { "（力${it.strength}/智${it.intel}/魅${it.charm}）" } ?: ""}")
        }
        return selfPowerCache
    }

    /** 好友战力：0x9b62 传好友 petId → 三属性求和（交接 §1）；好友池自带战力字段时先用它。缓存 6 小时。 */
    fun friendPower(f: FriendApi.Friend): Long {
        if (f.power > 0) return f.power
        val now = System.currentTimeMillis()
        powerCache[f.petId]?.let { (p, at) -> if (now - at < POWER_TTL_MS) return p }
        val p = PetResult.read { service.profile.attributes(f.petId)?.power ?: 0L }.getOrNull() ?: 0L
        powerCache[f.petId] = p to now
        return p
    }

    private fun pool(forceFresh: Boolean = false): List<FriendApi.Friend> {
        val self = ensureAccountCachesFresh()
        val now = System.currentTimeMillis()
        if (!forceFresh) {
            shortPoolCache?.let { (at, list) ->
                if (list.isNotEmpty() && now - at < POOL_SHORT_TTL_MS) return list
            }
        }
        val p = PetResult.read { service.friend.pool() }.getOrNull().orEmpty()
        if (p.isNotEmpty()) {
            shortPoolCache = now to p
            policy.rememberRosterItems(p.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) }, full = false, accountUin = self)
        }
        return p
    }

    /** 福袋专用实时池：跳过 60s 短池缓存，直拉主页好友栏（source=1，最多 500 人），失败回退 PK 池。 */
    private fun freshCoinBagPool(): List<FriendApi.Friend> {
        val self = ensureAccountCachesFresh()
        val now = System.currentTimeMillis()
        val p = PetResult.read { service.friend.coinBagPool() }.getOrNull().orEmpty()
        if (p.isNotEmpty()) {
            shortPoolCache = now to p
            policy.rememberRosterItems(p.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) }, full = false, accountUin = self)
        }
        return p
    }

    private fun eligible(): List<FriendApi.Friend> = pool().filter { it.petId.isNotEmpty() && policy.isCareEligible(it.uin, liveSelfUin()) }

    /** 主动刷名册（界面“刷新好友列表”/冷启刷新）：拉取底部好友栏(source=1)∪PK池(source=6)全量并集（过滤 f8=1 陌生人），绝不把残缺翻页当全量覆盖缓存。 */
    fun refreshRoster(): Int {
        val self = ensureAccountCachesFresh()
        val res = PetResult.read { service.friend.rosterWithStatus(maxPages = FULL_ROSTER_MAX_PAGES) }.getOrNull()
        if (res != null && res.friends.isNotEmpty()) {
            val withPetId = res.friends.filter { it.petId.isNotEmpty() }
            if (withPetId.isNotEmpty()) shortPoolCache = System.currentTimeMillis() to withPetId
            policy.rememberRosterItems(res.friends.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) }, full = res.complete, accountUin = self)
            return policy.roster(self).size
        }
        return policy.roster(self).size
    }

    /** QQ 冷启动用：仅在本地尚无全量名册或距上次全量刷新已超过 6 小时时才翻页，避免每次冷启动突发上百条 0x985d。 */
    fun refreshRosterIfStale(now: Long = System.currentTimeMillis()): Int {
        val self = ensureAccountCachesFresh()
        val cached = policy.roster(self)
        if (cached.isNotEmpty() && now - policy.fullRosterAt(self) < ROSTER_TTL_MS) return 0
        return refreshRoster()
    }

    internal fun pickOpponent(
        pool: List<FriendApi.Friend>,
        marginPct: Int = 90,
        fallbackPool: (() -> List<FriendApi.Friend>)? = null,
        random: Random = Random.Default,
    ): FriendApi.Friend? {
        val self = liveSelfUin()
        if (policy.isPkDesignatedWhitelist()) {
            // 白名单指定好友：不受超战力限制、不截断 PK_PROBE，且跳过批量探测战力；短池未命中时可退回全量名册兜底
            var el = pool.filter { it.petId.isNotEmpty() && policy.isPkEligible(it.uin, self) }
            if (el.isEmpty() && fallbackPool != null) {
                el = fallbackPool().filter { it.petId.isNotEmpty() && policy.isPkEligible(it.uin, self) }
            }
            val pick = el.randomOrNull(random)
            if (pick == null) log("⚔️ PK 白名单指定的 ${policy.pkList().size} 位好友在可用好友池中未命中，本轮不打 PK")
            return pick
        }
        val el = pool.filter { policy.isPkEligible(it.uin, self) }.take(PK_PROBE)
        val mine = selfPower()
        val cands = el.map { it to friendPower(it) }
        val pick = choose(cands, mine, marginPct, random)
        if (pick == null) log("⚔️ 看了 ${cands.size} 个好友，没人战力 ≤ 我方 $mine 的 $marginPct%，本轮不打 PK")
        return pick
    }

    private fun benign(r: PetResult<*>): Boolean {
        val m = when (r) { is PetResult.Rejected -> r.message; is PetResult.Unverified -> r.message; else -> "" }
        return listOf("重复", "已", "上限", "累", "频", "次数").any { m.contains(it) } || (r as? PetResult.Rejected)?.code == 136202
    }

    /**
     * 打一场 PK：开始(0x975e f1=6900) → 等 8~10s（PK 只有 8 秒）→ 结算 0x9760 action=6000（被拒再试 1000：页面两种都发过）。
     * **输赢只读结算称号 `.1.18.8`（大获全胜/惜败）**，回包没有就读 0x9874 结算页；绝不拿金币差判（输局也给 15 金币）。
     * 省包：不再前后各读一次数值。输了拉黑（「PK 输了拉黑对方」开着时，用户定的）；读不出输赢不拉黑。
     */
    @Volatile internal var pkNoOppUntilMs: Long = 0L

    /** 清除“无合格 PK 对手”的 30 分钟冷却（修改 pk_margin 或调整 PK 名单后立即生效）。 */
    fun clearPkCooldown() {
        pkNoOppUntilMs = 0L
    }

    fun pkOnce(
        cap: Int = FriendPolicy.DAY_CAP_PK,
        marginPct: Int = 90,
        protectedUins: Set<String> = emptySet(),
    ): Boolean {
        if (!Caps.allows(policy.dayCount("pk"), cap)) return false
        val now = System.currentTimeMillis()
        if (now < pkNoOppUntilMs) return false
        val allProtected = this.protectedPkUins + protectedUins
        service.ensurePetId()
        val opp = pickOpponent(
            pool(),
            marginPct,
            fallbackPool = {
                val res = PetResult.read { service.friend.rosterWithStatus(maxPages = FULL_ROSTER_MAX_PAGES) }.getOrNull()
                res?.friends.orEmpty().also { list ->
                    if (list.isNotEmpty()) {
                        policy.rememberRosterItems(
                            list.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) },
                            full = res?.complete == true,
                            accountUin = liveSelfUin(),
                        )
                    }
                }
            },
        ) ?: run {
            pkNoOppUntilMs = now + PK_NO_OPP_COOLDOWN_MS
            log("无通过名单的可用对手（30 分钟内不再重复探测）")
            return false
        }
        if (!policy.tryAcquire("pk", cap)) return false
        val power = friendPower(opp)
        val sid = PetResult.write { service.story.startPk(opp.uin, opp.petId) }.getOrNull()?.storyId.orEmpty()
        if (!sid.startsWith("6900_")) {
            log("⚔️ PK 未开成 uin=${opp.uin} sid='$sid'")
            if (opp.uin !in allProtected) policy.noteFailure(opp.uin)
            policy.rememberPk(opp.uin, false, power)
            return false
        }
        pkSettleSleep(8_500, 10_500)
        var r: PetResult<StoryOutcome> = PetResult.write { service.story.recall(sid) }
        if (r is PetResult.Rejected) r = PetResult.write { service.story.settle(sid) }
        var o = r.getOrNull() ?: StoryOutcome()
        if (o.pkWon == null) PetResult.read { service.story.settlementOutcome(sid, System.currentTimeMillis()) }.getOrNull()?.let { v -> if (!v.empty) o = v }
        daily?.increment("pk")
        if (o.rewards.isNotEmpty()) daily?.addRewards(o.rewards)
        val loot = o.rewards.joinToString(" ") { "${it.name}${if (it.amount >= 0) "+" else ""}${it.amount}" }
        return when (o.pkWon) {
            true -> {
                policy.noteSuccess(opp.uin); policy.rememberPk(opp.uin, true, power); daily?.increment("pk_win")
                log("⚔️ PK「${o.title}」赢 ${opp.displayName}（战力 $power）$loot"); true
            }
            false -> {
                policy.rememberPk(opp.uin, false, power)
                if (opp.uin in allProtected) {
                    log("⚔️ PK「${o.title}」输给联动账号 ${opp.displayName}（战力 $power）$loot → 受大小号联动保护，绝不拉黑")
                } else if (pkBlacklistOnLoss()) {
                    val how = policy.excludeForPkLoss(opp.uin)
                    val note = when (how) {
                        "bl" -> "已加入 PK 名单（黑名单模式，不再与其 PK，不影响照顾与雇佣）"
                        "wl" -> "已从 PK 名单移除（白名单模式，不再与其 PK，不影响照顾与雇佣）"
                        else -> "对方本来就不在 PK 范围内"
                    }
                    log("⚔️ PK「${o.title}」输给 ${opp.displayName}（战力 $power）$loot → $note")
                } else {
                    log("⚔️ PK「${o.title}」输给 ${opp.displayName}（战力 $power）$loot → 按设置不拉黑")
                }
                false
            }
            null -> {
                log("⚔️ PK ${opp.displayName} 结算 ${r.describe()}：读不出输赢（无结算称号），不拉黑"); r.ok
            }
        }
    }

    /** 雇佣大号当 PK 保镖的结果（供联动调度决策是否退避、记当日上限或继续）。 */
    sealed interface BodyguardPkResult {
        data class Played(
            val won: Boolean?,
            val oppName: String,
            val oppUin: String,
            val rewardText: String,
            val hireGold: Long,
            val cancelledAfter: Boolean = false,
        ) : BodyguardPkResult
        data class CappedToday(val reason: String) : BodyguardPkResult
        data class Busy(val reason: String, val retryAfterMs: Long = AccountLinkPolicy.PK_GUARD_BUSY_BACKOFF_MS) : BodyguardPkResult
        data class InsufficientGold(val needGold: Long, val haveGold: Int) : BodyguardPkResult
        data class Skipped(val reason: String) : BodyguardPkResult
    }

    /** 向大号送败 PK 的结果。 */
    sealed interface LosePkResult {
        data class Lost(val title: String, val rewardText: String) : LosePkResult
        data class UnexpectedWin(val title: String, val rewardText: String) : LosePkResult
        data class UnknownOutcome(val detail: String) : LosePkResult
        data class CappedToday(val reason: String) : LosePkResult
        data class Busy(val reason: String) : LosePkResult
    }

    /**
     * 雇大号 PK 选敌（纯过滤逻辑，严格排除 selfUin 与 mainUin）：
     *  - 战力阈值按 `effectivePower = maxOf(selfPower, mainPower)` + `marginPct`；
     *  - 遵循 PK 名单；若用户把白名单只勾了大号一人导致零对手，自动放宽到“非大号好友池”并记日志避免死锁。
     */
    internal fun pickBodyguardOpponent(
        pool: List<FriendApi.Friend>,
        mainUin: String,
        effectivePower: Long,
        marginPct: Int,
        fallbackPool: (() -> List<FriendApi.Friend>)? = null,
        random: Random = Random.Default,
    ): FriendApi.Friend? {
        val self = liveSelfUin()
        val cleanMain = AccountLinkPolicy.normalizeUin(mainUin)
        fun nonSelfOrMain(list: List<FriendApi.Friend>) =
            list.filter { it.petId.isNotEmpty() && it.uin != self && it.uin != cleanMain }

        if (policy.isPkDesignatedWhitelist()) {
            val wlNonMain = policy.pkList().filter { it != cleanMain && it != self }
            if (wlNonMain.isNotEmpty()) {
                var el = nonSelfOrMain(pool).filter { policy.isPkEligible(it.uin, self) }
                if (el.isEmpty() && fallbackPool != null) {
                    el = nonSelfOrMain(fallbackPool()).filter { policy.isPkEligible(it.uin, self) }
                }
                return el.randomOrNull(random)
            }
            log("🛡️ 联动雇大号 PK：PK 白名单仅含大号，自动放宽为非大号好友池按战力阈值选敌避免死锁")
            val relaxed = nonSelfOrMain(pool).take(PK_PROBE)
            val cands = relaxed.map { it to friendPower(it) }
            return choose(cands, effectivePower, marginPct, random)
        }
        val el = nonSelfOrMain(pool).filter { policy.isPkEligible(it.uin, self) }.take(PK_PROBE)
        val cands = el.map { it to friendPower(it) }
        return choose(cands, effectivePower, marginPct, random)
    }

    /**
     * 取消大号 PK 保镖雇佣（`0x9bb3_0`，仅在刷佣金模式开启后主动调用，绝不影响打工雇佣槽位）。
     * 若服务端明确返回“未雇佣/不存在”类提示也同步清掉待取消标记防死循环。
     */
    fun cancelPkBodyguard(mainUin: String): Pair<Boolean, String> {
        val cleanMain = AccountLinkPolicy.normalizeUin(mainUin)
        if (cleanMain.isEmpty()) {
            daily?.setCount(AccountLinkPolicy.KEY_PK_GUARD_NEED_CANCEL, 0)
            return true to "大号为空"
        }
        service.ensurePetId()
        var guardPetId = resolveFriendPetId(cleanMain)
        if (guardPetId.isEmpty()) {
            val guardPool = PetResult.read { service.friend.pkGuardPool() }.getOrNull().orEmpty()
            guardPetId = guardPool.firstOrNull { it.uin == cleanMain }?.petId.orEmpty()
            if (guardPetId.isNotEmpty()) friendPetIdCache[cleanMain] = guardPetId
        }
        if (guardPetId.isEmpty()) {
            return false to "暂未找到大号($cleanMain)的宠物 ID"
        }
        return when (val r = PetResult.write { service.friend.cancelHire(guardPetId) }) {
            is PetResult.Ok -> {
                daily?.setCount(AccountLinkPolicy.KEY_PK_GUARD_NEED_CANCEL, 0)
                val desc = r.value.ifBlank { "成功" }
                log("🔓 已取消大号($cleanMain) PK 保镖雇佣（$desc）")
                true to desc
            }
            is PetResult.Rejected -> {
                val msg = r.message.ifBlank { r.describe() }
                if (listOf("未雇佣", "没有雇佣", "不存在", "已取消", "未找到").any { msg.contains(it) }) {
                    daily?.setCount(AccountLinkPolicy.KEY_PK_GUARD_NEED_CANCEL, 0)
                    log("🔓 大号($cleanMain) PK 保镖当前无在约合约（$msg），已清除待取消标记")
                    true to msg
                } else {
                    log("⚠️ 取消大号($cleanMain) PK 保镖雇佣被拒（${r.describe()}）")
                    false to r.describe()
                }
            }
            else -> {
                log("⚠️ 取消大号($cleanMain) PK 保镖雇佣未确认（${r.describe()}）")
                false to r.describe()
            }
        }
    }

    /**
     * 动作一：雇佣指定大号当保镖打 1 场 PK（严格对齐 #17 真机协议实证）：
     *  1. 先查 `0x985d_0(source=7)` 的 `f7(statusDesc)` / `f15(pkGuardHireGold)` / `f17(pkGuardLeftTs)` / `f22(pkGuardHirerUin)`；
     *  2. 发 `0x975e_1(6900)` 带原始字符串 `str(5, mainPetId)`（绝非子消息）；常规模式绝不调用 `0x9bb3_0`，
     *     仅当用户显式开启刷佣金模式（`cancelAfterMatch` / `requireFreshContract`）时才按周期调用 `0x9bb3_0`；
     *  3. 识别业务拒码 `135030..135099` 并记入当日上限/退避避免死循环；
     *  4. 独立于 `pk_on`，同步计入 `daily.increment("pk")`、`policy.tryAcquire("pk", -1)`、`link_pk_hire_done`
     *     （新付费建约时同步计入 `link_pk_hire_contracts`）。
     */
    fun pkWithBodyguard(
        mainUin: String,
        marginPct: Int = 83,
        currentGold: Int = Int.MAX_VALUE,
        protectedUins: Set<String> = emptySet(),
        cancelAfterMatch: Boolean = false,
        requireFreshContract: Boolean = false,
        reuseFinalContract: Boolean = false,
    ): BodyguardPkResult {
        val cleanMain = AccountLinkPolicy.normalizeUin(mainUin)
        val self = ensureAccountCachesFresh()
        if (cleanMain.isEmpty() || cleanMain == self) {
            return BodyguardPkResult.Skipped("目标大号无效或与当前账号相同")
        }
        service.ensurePetId()
        var guardPool = PetResult.read { service.friend.pkGuardPool() }.getOrNull().orEmpty()
        var guardEntry = guardPool.firstOrNull { it.uin == cleanMain }
        var hireGold = 0L
        var alreadyContracted = false
        var guardPetId: String
        if (guardEntry != null) {
            if (guardEntry.petId.isNotEmpty()) friendPetIdCache[cleanMain] = guardEntry.petId
            when (val avail = AccountLinkPolicy.evaluatePkGuardAvailability(
                statusDesc = guardEntry.statusDesc,
                pkGuardHireGold = guardEntry.pkGuardHireGold,
                pkGuardLeftTs = guardEntry.pkGuardLeftTs,
                pkGuardHirerUin = guardEntry.pkGuardHirerUin,
                selfUin = self,
                currentGold = currentGold,
            )) {
                is AccountLinkPolicy.PkGuardAvailability.CappedToday -> {
                    daily?.setCount(AccountLinkPolicy.KEY_PK_HIRE_CAPPED, 1)
                    log("🛡️ 雇大号($cleanMain) PK 今日已不可雇（${avail.reason}），当日停止雇佣大号 PK")
                    return BodyguardPkResult.CappedToday(avail.reason)
                }
                is AccountLinkPolicy.PkGuardAvailability.Busy -> {
                    log("🛡️ 大号($cleanMain) PK 保镖暂忙（${avail.reason}），5 分钟后重试")
                    return BodyguardPkResult.Busy(avail.reason)
                }
                is AccountLinkPolicy.PkGuardAvailability.InsufficientGold -> {
                    val reason = "金币不足雇佣大号保镖（需 ${avail.needGold}，当前 ${avail.haveGold}）"
                    log("🛡️ $reason，暂缓 PK 等打工攒够金币后再继续")
                    return BodyguardPkResult.InsufficientGold(avail.needGold, avail.haveGold)
                }
                is AccountLinkPolicy.PkGuardAvailability.Available -> {
                    hireGold = avail.hireGold
                    alreadyContracted = avail.alreadyContracted
                }
            }
            guardPetId = guardEntry.petId
        } else {
            guardPetId = resolveFriendPetId(cleanMain)
        }
        if (guardPetId.isEmpty()) {
            log("🛡️ 暂未查到大号($cleanMain)的宠物 ID，稍后重试雇大号 PK")
            return BodyguardPkResult.Busy("暂未找到大号($cleanMain)的宠物 ID")
        }
        // 刷佣金模式新开付费合约前，若大号上还挂着上次残留的在约保镖合约，先 0x9bb3_0 解雇再重读实价
        if (requireFreshContract && alreadyContracted) {
            log("🔓 刷佣金模式：检测到与大号($cleanMain)仍有旧保镖合约，先取消雇佣再重新付费建约")
            val (okCancel, cancelDesc) = cancelPkBodyguard(cleanMain)
            if (!okCancel) {
                return BodyguardPkResult.Busy("取消旧保镖合约失败（$cancelDesc），稍后重试", retryAfterMs = 60_000L)
            }
            alreadyContracted = false
            guardPool = PetResult.read { service.friend.pkGuardPool() }.getOrNull().orEmpty()
            guardEntry = guardPool.firstOrNull { it.uin == cleanMain }
            if (guardEntry != null) {
                when (val avail2 = AccountLinkPolicy.evaluatePkGuardAvailability(
                    statusDesc = guardEntry.statusDesc,
                    pkGuardHireGold = guardEntry.pkGuardHireGold,
                    pkGuardLeftTs = guardEntry.pkGuardLeftTs,
                    pkGuardHirerUin = guardEntry.pkGuardHirerUin,
                    selfUin = self,
                    currentGold = currentGold,
                )) {
                    is AccountLinkPolicy.PkGuardAvailability.CappedToday -> {
                        daily?.setCount(AccountLinkPolicy.KEY_PK_HIRE_CAPPED, 1)
                        log("🛡️ 取消旧合约后查得大号($cleanMain)今日已不可再雇（${avail2.reason}）")
                        return BodyguardPkResult.CappedToday(avail2.reason)
                    }
                    is AccountLinkPolicy.PkGuardAvailability.Busy -> {
                        return BodyguardPkResult.Busy(avail2.reason)
                    }
                    is AccountLinkPolicy.PkGuardAvailability.InsufficientGold -> {
                        val reason = "金币不足重新雇佣大号保镖（需 ${avail2.needGold}，当前 ${avail2.haveGold}）"
                        log("🛡️ $reason，暂缓 PK 等打工攒够金币后再继续")
                        return BodyguardPkResult.InsufficientGold(avail2.needGold, avail2.haveGold)
                    }
                    is AccountLinkPolicy.PkGuardAvailability.Available -> {
                        hireGold = avail2.hireGold
                        alreadyContracted = avail2.alreadyContracted
                    }
                }
            }
        }
        val mainPower = guardEntry?.power?.takeIf { it > 0L }
            ?: friendPower(FriendApi.Friend(cleanMain, guardPetId, 0L, 0L))
        val effectivePower = maxOf(selfPower(), mainPower)
        val opp = pickBodyguardOpponent(
            pool = pool(),
            mainUin = cleanMain,
            effectivePower = effectivePower,
            marginPct = marginPct,
            fallbackPool = {
                PetResult.read { service.friend.rosterWithStatus(maxPages = FULL_ROSTER_MAX_PAGES) }.getOrNull()?.friends.orEmpty()
            },
        ) ?: run {
            log("🛡️ 雇大号 PK 未找到符合战力阈值($effectivePower × $marginPct%)的非大号对手，本轮跳过")
            return BodyguardPkResult.Skipped("暂无符合条件的非大号对手")
        }

        daily?.increment(AccountLinkPolicy.KEY_PK_HIRE_ATTEMPTS)
        val startRes = PetResult.write { service.story.startPk(opp.uin, opp.petId, bodyguardPetId = guardPetId) }
        if (startRes is PetResult.Rejected) {
            return when (AccountLinkPolicy.classifyPkGuardReject(startRes.code, startRes.message)) {
                AccountLinkPolicy.PkGuardRejectAction.CAPPED_TODAY -> {
                    daily?.setCount(AccountLinkPolicy.KEY_PK_HIRE_CAPPED, 1)
                    val why = "code=${startRes.code} ${startRes.message}".trim()
                    log("🛡️ 雇大号($cleanMain) PK 触发业务拒码（$why），记为今日上限避免死循环")
                    BodyguardPkResult.CappedToday(why)
                }
                AccountLinkPolicy.PkGuardRejectAction.INSUFFICIENT_GOLD -> {
                    val why = "金币不足（${startRes.describe()}）"
                    log("🛡️ 雇大号($cleanMain) PK 失败：$why，暂缓 PK 等打工攒够金币后再继续")
                    BodyguardPkResult.InsufficientGold(hireGold.coerceAtLeast(250L), currentGold)
                }
                AccountLinkPolicy.PkGuardRejectAction.BUSY_RETRY -> {
                    val why = startRes.describe()
                    log("🛡️ 雇大号($cleanMain) PK 暂被拒（$why），5 分钟后重试")
                    BodyguardPkResult.Busy(why)
                }
            }
        }
        val sid = startRes.getOrNull()?.storyId.orEmpty()
        if (!sid.startsWith("6900_")) {
            log("🛡️ 雇大号($cleanMain) PK 未确认开成 sid='$sid'（${startRes.describe()}）")
            return BodyguardPkResult.Busy("未收到有效 PK storyId")
        }
        if (!alreadyContracted && hireGold > 0L) {
            daily?.noteModuleGoldSpend(hireGold.toInt())
        }
        policy.tryAcquire("pk", -1)
        daily?.increment("pk")
        daily?.increment(AccountLinkPolicy.KEY_PK_HIRE_DONE)
        if (!alreadyContracted && !reuseFinalContract) {
            daily?.increment(AccountLinkPolicy.KEY_PK_HIRE_CONTRACTS)
        }
        if (cancelAfterMatch || requireFreshContract || reuseFinalContract) {
            daily?.setCount(AccountLinkPolicy.KEY_PK_GUARD_NEED_CANCEL, 1)
        }

        pkSettleSleep(8_500, 10_500)
        var r: PetResult<StoryOutcome> = PetResult.write { service.story.recall(sid) }
        if (r is PetResult.Rejected) r = PetResult.write { service.story.settle(sid) }
        var o = r.getOrNull() ?: StoryOutcome()
        if (o.pkWon == null) {
            PetResult.read { service.story.settlementOutcome(sid, System.currentTimeMillis()) }.getOrNull()
                ?.let { v -> if (!v.empty) o = v }
        }
        if (o.rewards.isNotEmpty()) daily?.addRewards(o.rewards)
        val loot = o.rewards.joinToString(" ") { "${it.name}${if (it.amount >= 0) "+" else ""}${it.amount}" }
        val allProtected = this.protectedPkUins + protectedUins + cleanMain
        val oppPower = friendPower(opp)
        when (o.pkWon) {
            true -> {
                policy.noteSuccess(opp.uin); policy.rememberPk(opp.uin, true, oppPower); daily?.increment("pk_win")
                log("🛡️ 雇大号($cleanMain) PK「${o.title}」赢 ${opp.displayName}（有效战力 $effectivePower）$loot")
            }
            false -> {
                policy.rememberPk(opp.uin, false, oppPower)
                if (opp.uin !in allProtected && pkBlacklistOnLoss()) {
                    policy.excludeForPkLoss(opp.uin)
                }
                log("🛡️ 雇大号($cleanMain) PK「${o.title}」输给 ${opp.displayName} $loot")
            }
            null -> {
                log("🛡️ 雇大号($cleanMain) PK 对阵 ${opp.displayName} 结算 ${r.describe()}（未读出胜负称号）")
            }
        }
        var cancelledAfter = false
        if (cancelAfterMatch) {
            val (okCancel, _) = cancelPkBodyguard(cleanMain)
            cancelledAfter = okCancel
        }
        return BodyguardPkResult.Played(
            won = o.pkWon,
            oppName = opp.displayName,
            oppUin = opp.uin,
            rewardText = loot,
            hireGold = if (alreadyContracted) 0L else hireGold,
            cancelledAfter = cancelledAfter,
        )
    }

    /**
     * 动作三：主动向大号发起 1 场送败 PK（不带保镖）：
     *  - 绕过 `pk_max` / `pk_margin` / `pk_list` / 自动拉黑；
     *  - **第一层防拉黑保护**：绝不调用 `policy.excludeForPkLoss` 与 `policy.noteFailure`；
     *  - 胜负严格只认结算称号 `.1.18.8`（`o.pkWon`），绝不看金币；
     *  - 仅确认 `pkWon == false` 时递增 `link_pk_lose_losses` 并清零连赢计数；
     *    意外打赢（`pkWon == true`）不计送败次数，递增 `link_pk_lose_win_streak` 交由上层触发熔断。
     */
    fun pkToLoseToMain(mainUin: String, mainName: String = ""): LosePkResult {
        val cleanMain = AccountLinkPolicy.normalizeUin(mainUin)
        val self = ensureAccountCachesFresh()
        if (cleanMain.isEmpty() || cleanMain == self) {
            return LosePkResult.Busy("目标大号无效或与当前账号相同")
        }
        service.ensurePetId()
        val mainPetId = resolveFriendPetId(cleanMain)
        if (mainPetId.isEmpty()) {
            log("🏳️ 送败 PK：暂未查到大号($cleanMain)的宠物 ID，稍后重试")
            return LosePkResult.Busy("暂未找到大号($cleanMain)的宠物 ID")
        }
        val label = mainName.trim().ifEmpty { cleanMain }
        daily?.increment(AccountLinkPolicy.KEY_PK_LOSE_ATTEMPTS)
        val startRes = PetResult.write { service.story.startPk(cleanMain, mainPetId) }
        if (startRes is PetResult.Rejected) {
            val capped = startRes.code in AccountLinkPolicy.PK_GUARD_BUSINESS_CODE_RANGE ||
                listOf("上限", "次数", "已满", "明日", "明天").any { startRes.message.contains(it) }
            if (capped) {
                daily?.setCount(AccountLinkPolicy.KEY_PK_LOSE_CAPPED, 1)
                log("🏳️ 送败 PK 被服务端拒绝达上限（${startRes.describe()}），今日停止送败")
                return LosePkResult.CappedToday(startRes.describe())
            }
            log("🏳️ 送败 PK 暂被拒（${startRes.describe()}），不拉黑大号，稍后重试")
            return LosePkResult.Busy(startRes.describe())
        }
        val sid = startRes.getOrNull()?.storyId.orEmpty()
        if (!sid.startsWith("6900_")) {
            log("🏳️ 送败 PK 未开成 sid='$sid'（${startRes.describe()}），不拉黑大号")
            return LosePkResult.Busy("未收到有效 PK storyId")
        }
        policy.tryAcquire("pk", -1)
        daily?.increment("pk")

        pkSettleSleep(8_500, 10_500)
        var r: PetResult<StoryOutcome> = PetResult.write { service.story.recall(sid) }
        if (r is PetResult.Rejected) r = PetResult.write { service.story.settle(sid) }
        var o = r.getOrNull() ?: StoryOutcome()
        if (o.pkWon == null) {
            PetResult.read { service.story.settlementOutcome(sid, System.currentTimeMillis()) }.getOrNull()
                ?.let { v -> if (!v.empty) o = v }
        }
        if (o.rewards.isNotEmpty()) daily?.addRewards(o.rewards)
        val loot = o.rewards.joinToString(" ") { "${it.name}${if (it.amount >= 0) "+" else ""}${it.amount}" }
        return when (o.pkWon) {
            false -> {
                daily?.increment(AccountLinkPolicy.KEY_PK_LOSE_LOSSES)
                daily?.setCount(AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK, 0)
                log("🏳️ 送败 PK「${o.title}」已确认输给大号 $label（今日送败 ${daily?.count(AccountLinkPolicy.KEY_PK_LOSE_LOSSES) ?: 1} 场，不拉黑）$loot")
                LosePkResult.Lost(o.title, loot)
            }
            true -> {
                daily?.increment("pk_win")
                daily?.increment(AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK)
                val streak = daily?.count(AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK) ?: 1
                log("⚠️ 送败 PK「${o.title}」意外打赢了大号 $label（不计送败次数，已连赢 $streak 场）$loot")
                LosePkResult.UnexpectedWin(o.title, loot)
            }
            null -> {
                log("⚠️ 送败 PK 对阵大号 $label 结算未读出胜负称号（${r.describe()}），不计送败且绝不拉黑")
                LosePkResult.UnknownOutcome(r.describe())
            }
        }
    }

    fun visitOnce(): Boolean {
        service.ensurePetId()
        val f = eligible().firstOrNull() ?: run { log("无可用好友"); return false }
        if (!policy.tryAcquire("visit", FriendPolicy.DAY_CAP_VISIT)) return false
        val r = PetResult.write { service.friend.visit(f.uin, f.petId) }
        if (r.ok) policy.noteSuccess(f.uin) else policy.noteFailure(f.uin)
        log("🏠 访问 ${f.displayName} → ${r.describe()}")
        return r.ok
    }

    fun pokeOnce(): Boolean {
        val f = eligible().firstOrNull() ?: run { log("无可用好友"); return false }
        if (!policy.tryAcquire("poke", FriendPolicy.DAY_CAP_POKE)) return false
        val r = PetResult.write { service.friend.poke(f.uin) }
        when {
            r.ok -> policy.noteSuccess(f.uin)
            benign(r) -> Unit
            else -> policy.noteFailure(f.uin)
        }
        log("👋 踩踩 ${f.displayName} → ${r.describe()}")
        return r.ok
    }

    /** 好友三属性（0x96f2 f1=好友 petId，抓包实测；取代旧 0x976c 递归找字段）。 */
    fun friendValues(petId: String): PetValues? = PetResult.read { service.profile.friendValues(petId) }.getOrNull()

    /** 仅喂这趟实际雇到的好友。与 careRound 独立，不读写 fcare 额度，也不走一键照顾；联动雇大号时经 [allowUnlistedUin] 放行大号。 */
    fun feedAfterHire(hired: Pair<String, String>, owner: String, plan: HireFeedPlan, allowUnlistedUin: String = "") {
        if (!plan.enabled) return
        val (uin, petId) = hired
        val cleanAllowed = AccountLinkPolicy.normalizeUin(allowUnlistedUin)
        val prefix = "🍪 雇佣后喂食 $uin"
        runCatching {
            fun allowed(): Boolean {
                val ownerUin = owner.substringBefore(':')
                val listOk = (cleanAllowed.isNotEmpty() && uin == cleanAllowed) || policy.hireReuseAllowed(uin, ownerUin)
                return !Thread.currentThread().isInterrupted &&
                    owner.isNotBlank() && service.session.boundCareerOwner() == owner &&
                    uin.isNotBlank() && uin != "0" && uin != ownerUin &&
                    petId.isNotBlank() && petId != service.petId &&
                    listOk && hireFeedCurrent(plan)
            }

            if (!allowed()) {
                log("$prefix 跳过，账号、宠物、名单或喂食设置不符")
                return
            }
            val result = plan.run(
                hunger = { PetResult.read { service.profile.friendHunger(petId) }.getOrNull() },
                stock = { PetResult.read { service.inventory.biscuits() }.getOrNull() },
                feedOne = {
                    pace()
                    if (!allowed()) PetResult.Skipped("登录状态、名单或喂食设置已变化")
                    else {
                        val sent = PetResult.write { service.inventory.feedFriend(uin, petId) }
                        if (sent !is PetResult.Rejected) sleepRandom(700, 1200)
                        sent
                    }
                },
            )
            log("$prefix 确认喂了 ${result.confirmed} 块，${result.reason}")
        }.onFailure { log("$prefix 中止，${it.message}") }
    }

    /**
     * 代喂代洗一轮：好友体力/清洁低于 [floor] 就用**自己的**饼干/香皂（不替好友花金币买）照顾一下，
     * 以好友数值前后差判生效。[oneClick]=true 时改用 0x9b80 一键照顾（服务器会自动花金币补道具，另有上限）。
     * @return 本轮成功照顾的次数
     */
    fun careRound(floor: Int, cap: Int, oneClick: Boolean, oneClickCap: Int, specific: Pair<String, String>? = null, push: Boolean = false): Int {
        service.ensurePetId()
        val targets = if (specific != null) listOf(FriendApi.Friend(specific.first, specific.second, 0, 0))
        else eligible().shuffled().take(ROUND_FRIENDS)
        var done = 0
        for (f in targets) {
            if (!service.isLoggedIn()) {
                log("⚠️ 代照顾中止：检测到 QQ 已离线")
                break
            }
            if (f.petId.isEmpty()) continue
            val v = friendValues(f.petId) ?: continue
            val needFeed = v.hunger < floor
            val needBath = v.clean < floor
            if (!needFeed && !needBath) continue
            if (oneClick) {
                if (!policy.tryAcquire("foneclick", oneClickCap)) break
                pace()
                val r = PetResult.write { service.friend.oneClickCare(f.petId) }
                sleepRandom(800, 1500)
                val after = friendValues(f.petId)
                val ok = r.getOrNull() == true || (after != null && (after.hunger > v.hunger || after.clean > v.clean))
                log("🧺 一键照顾 ${f.displayName}：体力 ${v.hunger.toInt()}→${after?.hunger?.toInt() ?: "?"} 清洁 ${v.clean.toInt()}→${after?.clean?.toInt() ?: "?"} ${r.describe()}")
                if (ok) { done++; daily?.increment("friend_oneclick"); policy.noteSuccess(f.uin) } else policy.noteFailure(f.uin)
                continue
            }
            if (needFeed && Caps.allows(policy.dayCount("fcare"), cap)) {
                val stock = PetResult.read { service.inventory.biscuits() }.getOrNull() ?: 0L
                if (stock <= 0) log("🍪 自己没饼干了，不代喂 ${f.displayName}")
                else if (policy.tryAcquire("fcare", cap)) {
                    pace()
                    val r = PetResult.write { service.inventory.feedFriend(f.uin, f.petId) }
                    sleepRandom(700, 1200)
                    val after = friendValues(f.petId)
                    val ok = after != null && after.hunger > v.hunger
                    log("🍖 代喂 ${f.displayName} 体力 ${v.hunger.toInt()}→${after?.hunger?.toInt() ?: "?"}：${if (ok) "成功" else "未见上涨 ${r.describe()}"}")
                    if (ok) {
                        done++; daily?.increment("friend_care")
                        if (push) log("📨 通知 ${f.displayName}「我喂了你宠物」→ " + PetResult.write { service.inventory.feedPush(f.uin) }.describe())
                    } else policy.noteFailure(f.uin)
                }
            }
            if (needBath && Caps.allows(policy.dayCount("fcare"), cap)) {
                if (!service.isLoggedIn()) break
                val soap = PetResult.read { service.inventory.soap() }.getOrNull() ?: 0L
                if (soap <= 0) log("🧼 自己没香皂了，不代洗 ${f.displayName}")
                else if (policy.tryAcquire("fcare", cap)) {
                    pace()
                    val r = PetResult.write { service.inventory.bath(Proto.SOAP_ITEM_ID, 1, f.uin, f.petId) }
                    sleepRandom(700, 1200)
                    val after = friendValues(f.petId)
                    val ok = after != null && after.clean > v.clean
                    log("🛁 代洗 ${f.displayName} 清洁 ${v.clean.toInt()}→${after?.clean?.toInt() ?: "?"}：${if (ok) "成功" else "未见上涨 ${r.describe()}"}")
                    if (ok) { done++; daily?.increment("friend_care") } else policy.noteFailure(f.uin)
                }
            }
            if (!Caps.allows(policy.dayCount("fcare"), cap) && !oneClick) break
        }
        return done
    }

    /** 今日好友开福袋是否已达服务端上限（同时检查 DailyStore 与 FriendPolicy，按当前 QQ 账号隔离）。 */
    fun isFriendCoinBagCappedToday(): Boolean {
        val self = ensureAccountCachesFresh()
        return daily?.isFriendCoinBagCappedToday() == true || policy.isFriendCoinBagCappedToday(self)
    }

    /** 今日自家福袋是否也已达服务端上限（同时检查 DailyStore 与 FriendPolicy，按当前 QQ 账号隔离）。 */
    fun isOwnCoinBagCappedToday(): Boolean {
        val self = ensureAccountCachesFresh()
        return daily?.isOwnCoinBagCappedToday() == true || policy.isOwnCoinBagCappedToday(self)
    }

    /** 距离福袋风控/频控冷却结束还剩多少毫秒（0=未冷却或已跨天自动解封）。 */
    fun coinBagBackoffWaitMs(now: Long = System.currentTimeMillis()): Long {
        val self = ensureAccountCachesFresh()
        val until = policy.coinBagBackoffUntil(self, now)
        if (until == Long.MAX_VALUE) return Long.MAX_VALUE
        return (until - now).coerceAtLeast(0L)
    }

    private fun todayCoinBagCount(): Int =
        maxOf(daily?.count("coinbag") ?: 0, policy.dayCount("coinbag"))

    private fun markFriendCoinBagCapped(self: String) {
        daily?.markFriendCoinBagCappedToday()
        policy.markFriendCoinBagCapped(self)
    }

    private fun markOwnCoinBagCapped(self: String) {
        daily?.markOwnCoinBagCappedToday()
        policy.markOwnCoinBagCapped(self)
    }

    /**
     * 福袋一轮。反编译 `pet_home.apk` `c7/u.java` + `c7/c.java` + `j6/d.java` 实锤协议链：
     *  - **拆/领写命令**：`0x9d71_0` (`snatchCoinBag`)，回包 `f2.f4` 直接带本次到账金币（无需额外读余额差）；
     *  - **详情只读查询**：`0x9d70_0` (`openCoinBag`，`source=1` 自己家 / `2` 好友家)，仅在开启「福袋分享翻倍」时补拉 `shareButtonStatus` 与 `leftTimes`；
     *  - **防上限死循环与安全封控**：
     *    1) 命中服务端今日上限（如 `code=135098 今天开袋次数已达上限`）立即中止本轮并落盘当日上限，彻底停止后续扫好友栏与拆袋，次日零点自动恢复；
     *    2) 命中安全/风控/频控或连续瞬态失败立即中止本轮并进入指数退避/当日熔断，绝不顶风连发；
     *    3) 单轮节流拆袋（1.2~2.5s 随机间隔，单轮默认上限 8 个），杜绝毫秒级连刷触发风控。
     */
    fun coinBagRound(
        cap: Int,
        perRound: Int = 8,
        shareDoubleOn: Boolean = false,
        shareTargetUin: String = "",
    ): Int {
        if (!service.isLoggedIn()) return 0
        val self = ensureAccountCachesFresh()
        if (!Caps.allows(todayCoinBagCount(), cap)) return 0
        val backoffWait = coinBagBackoffWaitMs()
        if (backoffWait > 0L) {
            val desc = if (backoffWait == Long.MAX_VALUE) "当日已熔断暂停" else "还剩 ${(backoffWait + 59_999L) / 60_000L} 分钟"
            log("🛡️ 福袋处于安全/频控冷却期（$desc），跳过本轮扫描")
            return 0
        }
        val friendCapped = isFriendCoinBagCappedToday()
        val ownCapped = isOwnCoinBagCappedToday()
        if (friendCapped && ownCapped) {
            log("🧧 今日开福袋已达服务端上限，跳过本轮扫描（次日自动恢复）")
            return 0
        }
        service.ensurePetId()
        // 好友开袋已达上限时绝不再拉 50 页 0x985d_0 好友栏，仅在自家未上限（例如手动命令触发）时轻量查自家福袋
        val allFriendBags = if (friendCapped) {
            log("🧧 今日好友开袋已达服务端上限，已跳过扫好友栏（次日自动恢复）")
            emptyList()
        } else {
            freshCoinBagPool().filter { it.bagId.isNotEmpty() && it.uin != self }
        }
        val withBag = allFriendBags.filter { !policy.bagBlocked(it.uin) }
        val friendBagIds = allFriendBags.map { it.bagId }.toSet()
        val ownIds = if (ownCapped) {
            emptyList()
        } else {
            PetResult.read { service.friend.ownCoinBagIds() }.getOrNull().orEmpty()
                .filter { it !in friendBagIds }
        }
        val targets = ArrayList<Triple<String, String, Pair<String, Boolean>>>(ownIds.size + withBag.size)
        val selfPetId = service.ensurePetId()
        for (bag in ownIds) targets += Triple(selfPetId, "自己", bag to true)
        for (f in withBag) targets += Triple(f.petId, f.displayName, f.bagId to false)
        return claimCoinBagTargets(
            targets = targets,
            cap = cap,
            budget = perRound.coerceIn(1, 10),
            shareDoubleOn = shareDoubleOn,
            shareTargetUin = shareTargetUin,
        )
    }

    /**
     * 轻量检查并立即领取自己宠物带回来的福袋（仅发 1 条 `0x9acb_0`，不扫好友池）。
     * 用于主任务（学习/打工/冒险）结算完成后的即时收袋，避免自家福袋滞留到手动进页面才领。
     */
    fun claimOwnCoinBags(
        cap: Int,
        shareDoubleOn: Boolean = false,
        shareTargetUin: String = "",
    ): Int {
        if (!service.isLoggedIn()) return 0
        if (!Caps.allows(todayCoinBagCount(), cap)) return 0
        if (isOwnCoinBagCappedToday()) return 0
        if (coinBagBackoffWaitMs() > 0L) return 0
        val selfPetId = runCatching { service.ensurePetId() }.getOrDefault("")
        if (selfPetId.isEmpty()) return 0
        val self = liveSelfUin()
        val cachedFriendBagIds = shortPoolCache?.second
            ?.filter { it.bagId.isNotEmpty() && it.uin != self }
            ?.map { it.bagId }
            ?.toSet()
            .orEmpty()
        val ownIds = PetResult.read { service.friend.ownCoinBagIds() }.getOrNull().orEmpty()
            .filter { it !in cachedFriendBagIds && !policy.bagSeen(it) }
        if (ownIds.isEmpty()) return 0
        return claimCoinBagTargets(
            targets = ownIds.map { Triple(selfPetId, "自己", it to true) },
            cap = cap,
            budget = ownIds.size.coerceIn(1, 5),
            shareDoubleOn = shareDoubleOn,
            shareTargetUin = shareTargetUin,
        )
    }

    private fun claimCoinBagTargets(
        targets: List<Triple<String, String, Pair<String, Boolean>>>,
        cap: Int,
        budget: Int,
        shareDoubleOn: Boolean,
        shareTargetUin: String,
    ): Int {
        if (targets.isEmpty()) return 0
        val self = ensureAccountCachesFresh()
        var opened = 0
        var attempted = 0
        var consecutiveTransientFails = 0
        val cleanShareUin = shareTargetUin.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }.orEmpty()
        var cachedPetName: String? = null

        fun tryShareDouble(bag: String, bagInfo: CoinBag, label: String) {
            if (!shareDoubleOn) return
            if (cleanShareUin.isEmpty()) {
                log("🧧 福袋分享翻倍已开启，但尚未指定分享对象好友，跳过翻倍")
                return
            }
            if (!bagInfo.canShareDouble) return
            if (policy.bagShared(bag)) return
            val petName = cachedPetName ?: runCatching { service.readOwnProfile().petName }.getOrDefault("").also { cachedPetName = it }
            val arkJson = if (bagInfo.leftTimes > 0) {
                PetResult.read { service.friend.fetchCoinBagTemplateArk(bag, petName) }.getOrNull().orEmpty()
                    .ifBlank { PetResult.read { service.friend.fetchCoinBagRandomArk() }.getOrNull().orEmpty() }
            } else {
                PetResult.read { service.friend.fetchCoinBagRandomArk() }.getOrNull().orEmpty()
            }
            if (arkJson.isBlank()) {
                log("🧧 $label 福袋分享翻倍失败：未能拉取分享卡片")
                return
            }
            // 先标记已尝试分享再发卡片，避免回调超时/异常时同袋重复骚扰好友
            policy.markBagShared(bag)
            when (val sent = service.dailyShare.sendArkToFriend(cleanShareUin, arkJson)) {
                is io.github.juwanhwang.autoqqpet.pet.service.DailyShareSendResult.Failed -> {
                    log("🧧 $label 福袋分享翻倍发送卡片失败（target=$cleanShareUin）：${sent.reason}")
                    return
                }
                is io.github.juwanhwang.autoqqpet.pet.service.DailyShareSendResult.Uncertain -> {
                    log("🧧 $label 福袋分享翻倍卡片发送状态待确认（${sent.reason}），仍尝试上报领取")
                }
                is io.github.juwanhwang.autoqqpet.pet.service.DailyShareSendResult.Sent -> Unit
            }
            sleepRandom(350, 650)
            var rep = PetResult.write { service.friend.reportCoinBagShare(bag, cleanShareUin) }
            if (!rep.ok) {
                sleepRandom(450, 800)
                rep = PetResult.write { service.friend.reportCoinBagShare(bag, cleanShareUin) }
            }
            val addCoin = rep.getOrNull() ?: 0L
            if (addCoin > 0L) {
                daily?.let { d ->
                    d.increment("coinbag_double")
                    d.setCount("coinbag_gold", d.count("coinbag_gold") + addCoin.toInt())
                }
                log("🧧 $label 福袋分享翻倍成功 → 额外 +$addCoin 金币（已发给 $cleanShareUin）")
            } else {
                log("🧧 $label 福袋分享翻倍上报 → ${rep.describe()}（addCoin=$addCoin）")
            }
        }

        for ((ownerPetId, label, bagPair) in targets) {
            val (bag, isOwn) = bagPair
            if (!service.isLoggedIn()) {
                log("⚠️ 领福袋中止：检测到 QQ 已离线")
                break
            }
            if (isOwn && isOwnCoinBagCappedToday()) break
            if (!isOwn && isFriendCoinBagCappedToday()) break
            if (policy.bagSeen(bag)) continue
            if (opened >= budget) break
            if (!Caps.allows(todayCoinBagCount(), cap)) break
            if (attempted > 0) coinBagSleep(1_200, 2_500)
            attempted++

            val r = PetResult.write { service.friend.snatchCoinBag(bag, isOwn = isOwn) }
            when (r) {
                is PetResult.Ok -> {
                    consecutiveTransientFails = 0
                    policy.clearCoinBagBackoff(self)
                    policy.markBag(bag)
                    policy.tryAcquire("coinbag", cap)
                    val bagResp = r.value
                    val got = bagResp.snatchedGold.coerceAtLeast(0L)
                    val summaryPart = bagResp.summary.takeIf { it.isNotBlank() }?.let { "$it " }.orEmpty()
                    log("🧧 领 $label 的福袋 → 成功；${summaryPart}到手 $got 金币")
                    opened++
                    daily?.let { d ->
                        d.increment("coinbag")
                        if (got > 0L) d.setCount("coinbag_gold", d.count("coinbag_gold") + got.toInt())
                    }
                    if (shareDoubleOn && cleanShareUin.isNotEmpty() && !policy.bagShared(bag)) {
                        val detail = PetResult.read {
                            service.friend.openCoinBag(ownerPetId, bag, source = if (isOwn) 1 else 2)
                        }.getOrNull()
                        if (detail != null && detail.canShareDouble) {
                            tryShareDouble(bag, detail, label)
                        }
                    }
                }
                is PetResult.Rejected -> {
                    when (classifyCoinBagRejection(r.code, r.message)) {
                        CoinBagRejectKind.DAILY_CAP -> {
                            if (isOwn) markOwnCoinBagCapped(self) else markFriendCoinBagCapped(self)
                            log("🧧 领 $label 的福袋 → ${r.describe()}（今日开袋次数已达服务端上限，立即停止本轮并暂停今日扫福袋，次日自动恢复）")
                            break
                        }
                        CoinBagRejectKind.RISK_CONTROL -> {
                            val severe = isCoinBagSevereRisk(r.code, r.message)
                            val waitMs = policy.noteCoinBagBackoff(
                                now = System.currentTimeMillis(),
                                accountUin = self,
                                severe = severe,
                                transientOnly = false,
                            )
                            if (waitMs == Long.MAX_VALUE) {
                                daily?.markOwnCoinBagCappedToday()
                                log("🛡️ 领 $label 的福袋触发安全/频控限制 → ${r.describe()}，已触发当日熔断暂停扫福袋（次日自动恢复）")
                            } else {
                                log("🛡️ 领 $label 的福袋触发安全/频控限制 → ${r.describe()}，立即中止本轮并冷却 ${waitMs / 60_000L} 分钟")
                            }
                            break
                        }
                        CoinBagRejectKind.PERMANENT_BAG -> {
                            consecutiveTransientFails = 0
                            policy.markBag(bag)
                            log("🧧 领 $label 的福袋 → ${r.describe()}（已跳过）")
                        }
                        CoinBagRejectKind.TRANSIENT -> {
                            consecutiveTransientFails++
                            if (consecutiveTransientFails >= 2) {
                                val waitMs = policy.noteCoinBagBackoff(
                                    now = System.currentTimeMillis(),
                                    accountUin = self,
                                    severe = false,
                                    transientOnly = true,
                                )
                                log("🧧 领 $label 的福袋连续暂时被拒 → ${r.describe()}，立即中止本轮并冷却 ${waitMs / 60_000L} 分钟防刷包")
                                break
                            }
                            log("🧧 领 $label 的福袋暂时被拒 → ${r.describe()}（稍后重试）")
                        }
                    }
                }
                else -> {
                    consecutiveTransientFails++
                    if (consecutiveTransientFails >= 2) {
                        val waitMs = policy.noteCoinBagBackoff(
                            now = System.currentTimeMillis(),
                            accountUin = self,
                            severe = false,
                            transientOnly = true,
                        )
                        log("🧧 领 $label 的福袋连续未确认 → ${r.describe()}，立即中止本轮并冷却 ${waitMs / 60_000L} 分钟防刷包")
                        break
                    }
                    log("🧧 领 $label 的福袋未确认 → ${r.describe()}（稍后重试）")
                }
            }
        }
        return opened
    }

    /**
     * 火花名册：好友列表 0x985d（不含陌生人）。好友可能上千 → **6 小时才全量翻一次页**（最多 300 页 / 3000 人），
     * 平时用落盘的全量名册（按 [FriendPolicy.fullRosterAt] 判过期，不被 PK/福袋 20 页短池顶掉）。
     *
     * 关键防截断守卫：
     *  - 只有 `poolWithStatus` 确实翻到服务端 `hasMore=false`（`complete=true`）才覆盖全量缓存并刷新 `fullRosterAt`；
     *  - 中途某页失败/截断时只做并集合并（绝不把 500 人缩水成 380 人或把 200 人缩水成 100 人），也不刷新 `fullRosterAt`，下轮自动补读；
     *  - 返回值并集火花列表与白名单内 UIN（白名单模式下绝不漏掉用户指定的好友）。
     */
    fun sparkRoster(now: Long = System.currentTimeMillis()): List<String> {
        val self = ensureAccountCachesFresh()
        val cached = policy.roster(self).map { it.first }
        val base = if (cached.isNotEmpty() && now - policy.fullRosterAt(self) < ROSTER_TTL_MS) {
            cached
        } else {
            val res = PetResult.read { service.friend.rosterWithStatus(maxPages = FULL_ROSTER_MAX_PAGES) }.getOrNull()
            when {
                res == null || res.friends.isEmpty() -> cached
                res.complete -> {
                    val items = res.friends.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) }
                    policy.rememberRosterItems(items, full = true, accountUin = self)
                    items.map { it.uin }
                }
                else -> {
                    val items = res.friends.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) }
                    policy.rememberRosterItems(items, full = false, accountUin = self)
                    val merged = policy.roster(self).map { it.first }
                    log("⚠️ 好友列表翻页未读完整（本次 ${items.size} 人，缓存合并后 ${merged.size} 人），保留完整缓存，下轮自动补读")
                    merged
                }
            }
        }
        return enrichSparkRoster(base, self)
    }

    /** 把当前账号的火花列表与（白名单模式下的）白名单 UIN 并入名册，确保不漏任何应踩好友。 */
    private fun enrichSparkRoster(base: List<String>, accountUin: String = liveSelfUin()): List<String> {
        val sparkUins = policy.sparks(accountUin).map { it.uin }
        val wlUins = if (policy.sparkListMode() == FriendPolicy.MODE_WL) policy.sparkBlacklist().toList() else emptyList()
        if (sparkUins.isEmpty() && wlUins.isEmpty()) return base
        val out = LinkedHashSet<String>(base.size + sparkUins.size + wlUins.size)
        out.addAll(base)
        out.addAll(sparkUins)
        out.addAll(wlUins)
        return out.toList()
    }

    /** 优先取 QQ 当前实际登录的 UIN（支持运行中切号），读不到再回退构造时的 selfUin。 */
    private fun liveSelfUin(): String =
        runCatching { service.selfUin() }.getOrDefault("").takeIf { it.isNotBlank() && it != "0" }
            ?: selfUin.orEmpty()

    /** 手动一键踩踩计划：[customMode]=true 表示命中了当前 QQ 号的专属快捷名单，不走宠物好友池。 */
    /**
     * 一键/定时踩踩计划。
     * @param eligibleCount 名单规则过滤后今日符合条件的候选人数（扣除已踩/跳过之前）；0 表示有效名单为空。
     * @param customTargets 专属名单模式下的原始目标列表（用于副号无名册时刷新进度快照）。
     * @param skippedCount 因今日被服务端拒单而跳过的人数（未踩且在 `spark_skip` 中；手动踩踩默认重试它们）。
     */
    data class ManualSparkPlan(
        val selfUin: String,
        val targets: List<String>,
        val customMode: Boolean,
        val eligibleCount: Int = targets.size,
        val customTargets: List<String> = emptyList(),
        val skippedCount: Int = 0,
    )

    /** 一批手动/定时踩踩的执行结果，供调度方决定推进多少位或退避后自动续跑。 */
    data class SparkBatchResult(
        val done: Int,
        val processed: Int,
        val transientFailed: Boolean = false,
        val hitCap: Boolean = false,
        val offline: Boolean = false,
        val backoffMs: Long = 0L,
        val skipped: Int = 0,
    )

    /**
     * 解析当前登录 QQ 的一键/定时踩踩计划：
     *  1. 若该账号配置了「快捷踩踩多号名单」（不为空），直接精准只踩这些 QQ 号（按该账号独立去重），
     *     不拉宠物好友列表也不覆盖主号名册（适合副号只踩固定 3~4 人）；
     *  2. 若该账号未配专属名单，全量拉取「底部好友栏(source=1) ∪ PK 好友池(source=6)」（过滤 f8=1 陌生人，每页自动重试 3 次，最多 3000 人）；
     *     若中途极少数翻页未完整且已有缓存名册，合并当前账号缓存继续踩，绝不因一页波动让全轮罢工；
     *     火花列表刷新失败或返回空时降级使用当前账号本地缓存继续踩；
     *  3. [includeSkipped]=true（手动点「手动踩踩」）：把当天因被拒写进 `spark_skip` 的好友也重新拉出来补踩一次；
     *     [includeSkipped]=false（后台定时自动踩）：跳过 `spark_skip` 避免反复撞墙，但在 `skippedCount` 里如实汇报。
     */
    fun manualSparkPlan(quickTargetsJson: String? = null, includeSkipped: Boolean = false): ManualSparkPlan {
        val self = ensureAccountCachesFresh()
        check(self.isNotBlank()) { "还没读到当前帐号" }
        val poked = policy.pokedToday(self)
        val skippedSet = policy.sparkSkipToday(self)
        val custom = io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets.targetsFor(quickTargetsJson, self)
            .filter { it != self }
        if (custom.isNotEmpty()) {
            val activeSkip = if (includeSkipped) poked else (poked + skippedSet)
            val skippedCount = if (includeSkipped) 0 else custom.count { it !in poked && it in skippedSet }
            return ManualSparkPlan(
                selfUin = self,
                targets = custom.filterNot { it in activeSkip },
                customMode = true,
                eligibleCount = custom.size,
                customTargets = custom,
                skippedCount = skippedCount,
            )
        }
        val poolRes = PetResult.read { service.friend.rosterWithStatus(maxPages = FULL_ROSTER_MAX_PAGES) }.getOrNull()
        val rosterUins = when {
            poolRes != null && poolRes.friends.isNotEmpty() && poolRes.complete -> {
                val items = poolRes.friends.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) }
                policy.rememberRosterItems(items, full = true, accountUin = self)
                items.map { it.uin }
            }
            poolRes != null && poolRes.friends.isNotEmpty() -> {
                val items = poolRes.friends.map { FriendPolicy.RosterItem(it.uin, it.displayName, it.petName) }
                policy.rememberRosterItems(items, full = false, accountUin = self)
                val merged = policy.roster(self).map { it.first }
                log("⚠️ 手动踩踩：好友列表未读完整（本次 ${items.size} 人），已合并本地缓存（共 ${merged.size} 人）继续踩")
                merged
            }
            else -> {
                val cached = policy.roster(self).map { it.first }
                if (cached.isNotEmpty()) {
                    log("⚠️ 手动踩踩：好友列表读取失败，回退使用本地缓存（${cached.size} 人）")
                    cached
                } else {
                    emptyList()
                }
            }
        }
        val freshSparks = refreshSparks()
        val sparks = if (!freshSparks.isNullOrEmpty()) {
            freshSparks
        } else {
            val cached = cachedSparks(self)
            if (freshSparks == null) {
                log("⚠️ 手动踩踩：火花列表刷新失败，降级使用本地缓存（${cached.size} 条）")
            } else if (cached.isNotEmpty()) {
                log("⚠️ 手动踩踩：火花列表返回为空，沿用本地缓存（${cached.size} 条）")
            }
            cached
        }
        val mode = policy.sparkListMode()
        val list = policy.sparkBlacklist()
        val extra = if (mode == FriendPolicy.MODE_WL && list.isNotEmpty()) list.toList() else emptyList()
        if (rosterUins.isEmpty() && sparks.isEmpty() && extra.isEmpty()) {
            error("好友列表读取失败")
        }
        val eligibleUins = (rosterUins + sparks.map { it.uin } + extra).asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.all(Char::isDigit) && it != self && FriendPolicy.listAllows(mode, list, it) }
            .distinct()
            .toList()
        val bySpark = sparks.associateBy { it.uin }
        val effectiveSkip = if (includeSkipped) emptySet() else skippedSet
        val skippedCount = if (includeSkipped) 0 else eligibleUins.count { u ->
            u !in poked && bySpark[u]?.pokedToday != true && u in skippedSet
        }
        val targets = SparkPolicy.manualTargets(rosterUins, sparks, mode,
            list, self, poked, effectiveSkip, policy.sparkLastDays())
        return ManualSparkPlan(self, targets, customMode = false, eligibleCount = eligibleUins.size, skippedCount = skippedCount)
    }

    /** 与火花页「全部好友」同源，手动操作使用本次读取的名册和互踩状态。 */
    fun manualSparkTargets(): List<String> = manualSparkPlan(null, includeSkipped = true).targets

    /** 零网络估算今日火花自动踩是否还有剩余待踩好友（供主循环决定是否按火花节拍唤醒）。 */
    fun hasRemainingDailySparkTargets(dailyOn: Boolean, dailyCap: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (!dailyOn) return false
        val self = ensureAccountCachesFresh()
        if (dailyCap > 0 && policy.sparkDayCount(self) >= dailyCap) return false
        val cached = policy.roster(self).map { it.first }
        // 尚无缓存或全量缓存已过期（或上次残缺未刷满）：需要唤醒去补拉名册并继续踩
        if (cached.isEmpty() || now - policy.fullRosterAt(self) >= ROSTER_TTL_MS) return true
        val roster = enrichSparkRoster(cached, self)
        val bl = roster.filter { !policy.sparkAllows(it) }.toSet()
        val remaining = SparkPolicy.dailyTargets(
            roster, bl, policy.pokedToday(self), self, policy.sparks(self), policy.sparkSkipToday(self), policy.sparkLastDays(),
        )
        return remaining.isNotEmpty()
    }

    /** 距离火花退避解禁还剩多少毫秒（0=未退避或已解禁）。 */
    fun sparkBackoffWaitMs(now: Long = System.currentTimeMillis()): Long =
        (policy.sparkBackoffUntil(liveSelfUin()) - now).coerceAtLeast(0L)

    /** 今日火花已踩计数（不含按号隔离的手动专属名单）。 */
    fun sparkDayCount(): Int = policy.sparkDayCount(liveSelfUin())

    /**
     * 火花一轮（2026-10-15 新逻辑）：**默认踩所有好友，除了黑名单**；可选回踩不在好友列表里的陌生人。
     * 规模与风控：每轮最多 [perRound] 人、每次之间 1.5~4s 随机间隔；今天已踩/今天被拒的持久化（重启不重踩）；
     * 单人瞬态失败先短重试 1 次，连续失败或频控拒单才停本轮并退避（5→10→20→40→60 分钟）；[dailyCap]>0 时另有每日总上限（<=0=不限）。
     * 踩 = 0x985b_0 `{1:好友uin}`，不伴随其他包（交接 §9.3）。136202（今天踩过了）也算完成。
     * @return 本轮踩成的人数
     */
    fun sparkRound(
        perRound: Int, dailyCap: Int, returnOn: Boolean, sparks: List<SparkEntry>, now: Long = System.currentTimeMillis(), dailyOn: Boolean = true,
    ): Int {
        if (!dailyOn && !returnOn) return 0
        val self = ensureAccountCachesFresh()
        val until = policy.sparkBackoffUntil(self)
        if (until > now) return 0
        val poked = policy.pokedToday(self)
        val roster = sparkRoster(now)
        val effectiveSparks = sparks.ifEmpty { policy.sparks(self) }
        // SparkPolicy 吃的是“排除集”：按火花名单模式把名单换算成这批名册里要排除的人
        val bl = roster.filter { !policy.sparkAllows(it) }.toSet()
        // 总开关关、回踩开：只跑回踩（好友也算进回踩对象）
        val targets = if (dailyOn) SparkPolicy.dailyTargets(roster, bl, poked, self, effectiveSparks, policy.sparkSkipToday(self), policy.sparkLastDays()) else emptyList()
        // 被踩明细只在本轮还有空位时才读：好友多时，回踩要等当天好友踩完才开始（省一包，见 DEV-NOTES）
        val visitors = if (returnOn && targets.size < perRound) PetResult.read { service.friend.likeVisitors() }.let { r ->
            r.getOrNull() ?: run { log("👣 读被踩明细失败：${r.describe()}"); emptyList() }
        } else emptyList()
        if (visitors.isNotEmpty() && !visitorReadLogged) {
            visitorReadLogged = true
            log("👣 被踩明细读通了：访客共 ${visitors.size} 人，其中今日 ${visitors.count { it.today }} 人")
        }
        val back = SparkPolicy.returnTargets(returnOn, visitors, roster.toSet(), bl, poked + targets + policy.sparkSkipToday(self), self, dailyOn)
        val plan = (targets.map { it to "火花" } + back.map { it to "回踩" }).take(perRound.coerceAtLeast(1))
        if (plan.isEmpty()) return 0
        val names = effectiveSparks.associate { it.uin to it.nick } + policy.roster(self).toMap()
        val res = executeSparkPlan(plan, dailyCap, now, accountUin = self, nameOf = { uin ->
            names[uin] ?: visitors.firstOrNull { it.uin == uin }?.nick ?: uin
        })
        val (x, y) = SparkPolicy.progress(roster, bl, policy.pokedToday(self), self)
        val skipNote = if (res.skipped > 0) "，跳过 ${res.skipped} 人" else ""
        log("👣 火花本轮踩 ${res.done} 人$skipNote（今日已踩 $x / $y）")
        return res.done
    }

    fun manualSparkBatch(batch: List<String>, cap: Int, day: Int, accountUin: String = liveSelfUin(), customMode: Boolean = false): Int =
        manualSparkBatchDetailed(batch, cap, day, accountUin, customMode).done

    fun manualSparkBatchDetailed(
        batch: List<String>,
        cap: Int,
        day: Int,
        accountUin: String = liveSelfUin(),
        customMode: Boolean = false,
        includeSkipped: Boolean = false,
    ): SparkBatchResult {
        val skip = policy.pokedToday(accountUin) + if (includeSkipped) emptySet() else policy.sparkSkipToday(accountUin)
        val plan = batch.map { it to if (it in skip) "跳过" else "火花" }
        return executeSparkPlan(plan, cap, System.currentTimeMillis(), manualDay = day, accountUin = accountUin, customMode = customMode) { it }
    }

    private fun executeSparkPlan(
        plan: List<Pair<String, String>>, dailyCap: Int, now: Long,
        manualDay: Int? = null, accountUin: String = "", customMode: Boolean = false, nameOf: (String) -> String,
    ): SparkBatchResult {
        var done = 0
        var processed = 0
        var skipped = 0
        var failed = false
        var hitCap = false
        var offline = false
        var backoffMs = 0L
        for (pair in plan) {
            if (!service.isLoggedIn()) {
                offline = true
                log("⚠️ 踩踩中止：检测到 QQ 已离线")
                break
            }
            val (uin, why) = pair
            if (why == "跳过") {
                processed++
                continue
            }
            if (manualDay != null) {
                pace()
                if (Day.today() != manualDay) break
                if (!customMode && !policy.sparkAllows(uin)) {
                    processed++
                    continue
                }
            }
            if (!customMode && dailyCap > 0 && !policy.canAcquireSpark(dailyCap, accountUin)) {
                hitCap = true
                break
            }
            if (manualDay == null) pace()
            var r = PetResult.write { service.friend.poke(uin) }
            // 单人偶发超时/网络抖动先等 2~3.5s 原地重试一次，避免一次瞬态抖动就打断整批 200~500 人踩踩
            if (!r.ok && r !is PetResult.Rejected && service.isLoggedIn()) {
                sleepRandom(2_000, 3_500)
                r = PetResult.write { service.friend.poke(uin) }
            }
            val rejectKind = (r as? PetResult.Rejected)?.let { classifyPokeRejection(it.code, it.message) }
            val name = nameOf(uin)
            when {
                r.ok || rejectKind == PokeRejectKind.REPEAT -> {
                    if (!customMode && dailyCap > 0 && r.ok) policy.recordSparkCap(dailyCap, accountUin)
                    policy.markPoked(uin, accountUin)
                    done++
                    processed++
                    daily?.increment(if (why == "回踩") "spark_return" else "spark_poke")
                }
                r is PetResult.Rejected && rejectKind == PokeRejectKind.TRANSIENT_RATE_LIMIT -> {
                    failed = true
                    backoffMs = policy.noteSparkFailure(if (manualDay == null) now else System.currentTimeMillis(), accountUin)
                    log("👣 $why 踩 $name 触发频控/繁忙（${r.code} ${r.message.take(60)}），保留待重踩，${backoffMs / 60_000} 分钟后自动继续")
                    break
                }
                r is PetResult.Rejected -> {
                    policy.markSparkSkip(uin, accountUin)
                    skipped++
                    processed++
                    log("👣 $why 踩 $name 被拒（${r.code} ${r.message.take(60)}），今天跳过此人（手动踩踩可重试）")
                }
                else -> {
                    failed = true
                    backoffMs = policy.noteSparkFailure(if (manualDay == null) now else System.currentTimeMillis(), accountUin)
                    log("👣 $why 踩 $name 未确认（${r.describe()}），本轮暂停，${backoffMs / 60_000} 分钟后自动继续")
                    break
                }
            }
        }
        if (done > 0 && !failed) policy.clearSparkBackoff(accountUin)
        return SparkBatchResult(
            done = done,
            processed = processed,
            transientFailed = failed,
            hitCap = hitCap,
            offline = offline,
            backoffMs = backoffMs,
            skipped = skipped,
        )
    }

    /** 摸好友池缓存（petId 只有好友池/火花列表里有；6 小时刷新一次，不放大请求量）。 */
    private var patPoolCache: Pair<Long, List<FriendApi.Friend>>? = null

    private fun patPool(now: Long): List<FriendApi.Friend> {
        val (at, list) = patPoolCache ?: (0L to emptyList())
        if (list.isNotEmpty() && now - at < ROSTER_TTL_MS) return list
        val p = pool()
        if (p.isNotEmpty()) patPoolCache = now to p
        return p
    }

    /**
     * 摸好友一轮（0x96a6，好友心情 +2）：默认摸所有好友；**名单口径与火花一致**——黑名单模式排除名单内的人、
     * 白名单模式只摸名单内的人（[policy.sparkAllows]）。[sparkOnly]=只摸火花列表里的人（火花条目自带 petId，不翻好友池）。
     * 每人每天一次（[FriendPolicy.patToday] 持久，跨天自动失效）；每轮最多 [perRound] 人，写请求沿用好友写节流。
     * @return 本轮摸成的人数
     */
    fun patRound(sparkOnly: Boolean, sparks: List<SparkEntry>, perRound: Int, now: Long = System.currentTimeMillis()): Int {
        val self = ensureAccountCachesFresh()
        val done = policy.patToday()
        val targets = ArrayList<FriendApi.Friend>()
        if (sparkOnly) {
            // 兼容旧版 6 字段火花缓存（petId 为空）：缺 petId 时按 uin 从好友池补查，不再静默过滤掉所有火花好友
            val poolByUin: Map<String, FriendApi.Friend> by lazy { patPool(now).associateBy { it.uin } }
            sparks.forEach { e ->
                if (e.uin.isEmpty() || e.uin == self || !policy.sparkAllows(e.uin) || e.uin in done) return@forEach
                val petId = e.petId.ifEmpty { poolByUin[e.uin]?.petId.orEmpty() }
                if (petId.isNotEmpty()) targets += FriendApi.Friend(e.uin, petId, 0, 0, e.nick)
            }
        } else {
            patPool(now).forEach { f ->
                if (f.petId.isNotEmpty() && f.uin != self && policy.sparkAllows(f.uin) && f.uin !in done) targets += f
            }
        }
        if (targets.isEmpty()) return 0
        val names = sparks.associate { it.uin to it.nick } + policy.roster(self).toMap()
        var n = 0
        for (f in targets.take(perRound.coerceAtLeast(1))) {
            if (!service.isLoggedIn()) {
                log("⚠️ 摸好友中止：检测到 QQ 已离线")
                break
            }
            pace()
            val r = PetResult.write { service.friend.pat(f.uin, f.petId, now) }
            val name = f.displayName.ifBlank { names[f.uin] ?: f.uin }
            when {
                r.ok -> {
                    policy.markPat(f.uin); n++
                    daily?.increment("pat")
                    log("🫳 摸 ${name}：好友心情 +${("%.1f".format(r.getOrNull() ?: 0.0)).trimEnd('0').trimEnd('.')}")
                }
                else -> log("🫳 摸 $name 未确认：${r.describe()}（今天先跳过）")
            }
        }
        return n
    }

    /** 现读火花列表并交主存（界面火花页的数据源）；失败返回 null（保留上次快照）。 */
    fun refreshSparks(): List<SparkEntry>? {
        val self = ensureAccountCachesFresh()
        val r = PetResult.read { service.friend.sparks() }
        val list = r.getOrNull() ?: run { log("🔥 读火花列表失败：${r.describe()}"); return null }
        if (list.isNotEmpty()) policy.rememberSparks(list, accountUin = self)
        return list
    }
    /** 上次读到的火花列表（当前账号本地副本）。 */
    fun cachedSparks(accountUin: String = liveSelfUin()): List<SparkEntry> = policy.sparks(accountUin)

    fun sparkBlacklist(): Set<String> = policy.sparkBlacklist()
    fun sparkAllows(uin: String): Boolean = policy.sparkAllows(uin)
    fun sparkRosterCached(accountUin: String = liveSelfUin()): List<String> =
        enrichSparkRoster(policy.roster(accountUin).map { it.first }, accountUin)
    fun pokedToday(): Set<String> = policy.pokedToday(liveSelfUin())
    fun selfUinOrEmpty(): String = liveSelfUin()

    /**
     * 计算当前账号的今日踩踩进度 `(已踩, 应踩)`：
     *  - 若命中快捷踩踩专属名单（[customTargets] 非空，如副号精准踩固定好友），优先按专属名单计算，避免被主号缓存名册遮挡；
     *  - 否则按当前账号宠物好友名册 + 火花名单规则计算（与火花页及 SideTasks 口径完全一致）。
     */
    fun sparkProgress(accountUin: String = liveSelfUin(), customTargets: List<String> = emptyList()): Pair<Int, Int> {
        val acc = accountUin.trim()
        val poked = policy.pokedToday(acc)
        if (customTargets.isNotEmpty()) {
            return SparkPolicy.progress(customTargets, emptySet(), poked, acc)
        }
        val roster = sparkRosterCached(acc)
        if (roster.isNotEmpty()) {
            val excluded = roster.filter { !policy.sparkAllows(it) }.toSet()
            return SparkPolicy.progress(roster, excluded, poked, acc)
        }
        return 0 to 0
    }

    /**
     * 好友写请求的共用节流器（火花踩、福袋共用）：任意两次好友写之间至少隔 1.5~4s 随机，跨轮也算
     *（风控靠节奏，不靠封顶）。
     */
    private fun pace() {
        val gap = Random.nextLong(1_500, 4_000)
        val wait = lastFriendWriteAt + gap - System.currentTimeMillis()
        if (wait > 0) sleepRandom(wait.toInt(), wait.toInt() + 1)
        lastFriendWriteAt = System.currentTimeMillis()
    }

    private fun sleepRandom(min: Int, max: Int) = try {
        Thread.sleep(Random.nextLong(min.toLong(), max.toLong()))
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

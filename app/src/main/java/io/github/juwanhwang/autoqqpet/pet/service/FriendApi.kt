package io.github.juwanhwang.autoqqpet.pet.service

import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.CoinBag
import io.github.juwanhwang.autoqqpet.pet.FriendStatus
import io.github.juwanhwang.autoqqpet.pet.HiredNotice
import io.github.juwanhwang.autoqqpet.pet.LikeVisitor
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.QQPetBridge
import io.github.juwanhwang.autoqqpet.pet.SparkEntry
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers

/** 好友族：好友池、踩踩、访问、好友状态(能否雇佣)、一键照顾、福袋、取消雇佣。 */
class FriendApi(private val s: PetSession) {

    /** PK 好友池一项（也是雇佣/互动/PK保镖候选）。 */
    data class Friend(
        val uin: String,
        val petId: String,
        val powerF3: Long,
        val powerF4: Long,
        val nick: String = "",
        val bagId: String = "",
        val petName: String = "",
        val statusDesc: String = "",
        val pkGuardHireGold: Long = 0L,
        val pkGuardLeftTs: Long = 0L,
        val pkGuardHirerUin: String = "",
    ) {
        /** 取非零的那个；两个都有值时信 f4（与自身 PK_POWER 一致）。 */
        val power: Long get() = if (powerF4 > 0) powerF4 else powerF3
        val displayName: String get() = nick.ifBlank { uin }
    }

    /** 翻页读好友池的结果：[complete]=true 表示确实翻到了服务端 `hasMore=false` 末尾，而非中途报错或撞页数上限截断。 */
    data class PoolResult(val friends: List<Friend>, val complete: Boolean)

    /**
     * 好友池 PK_FRIEND_LIST(0x985d_0)：f2=source（6=PK 池，3=底部好友栏并带 f6=0），翻页带 f1=cursor（原样回传 varint/bytes）。
     * 服务器一页只发 10 人：跟 cursor 翻到 hasMore=0（最多 [maxPages] 页，挡空页与 cursor 不前进）。
     */
    fun pool(source: Int = SOURCE_PK_POOL, maxPages: Int = 20, requireComplete: Boolean = false): List<Friend> =
        poolWithStatus(source = source, maxPages = maxPages, requireComplete = requireComplete).friends

    /**
     * 带完整性与单页重试的好友池翻页：
     *  - 每页遇到瞬态网络/频控异常自动重试最多 [pageRetries] 次，避免 200~500 好友翻页中途一抖就截断丢人；
     *  - 允许最多连续 2 页全重复（服务端排序微调导致窗口滑移）不误断，连续 3 页零新增才做死循环保护退出；
     *  - 只有明确收到 `!hasMore` 才返回 `complete = true`，调用方据此决定能否安全覆盖全量名册缓存。
     */
    fun poolWithStatus(
        source: Int = SOURCE_PK_POOL,
        maxPages: Int = 20,
        requireComplete: Boolean = false,
        pageRetries: Int = 3,
        retryDelayMs: Long = 450L,
        extraField6: Long? = null,
        requirePetId: Boolean = true,
        excludeStrangers: Boolean = true,
    ): PoolResult = paginatePool(
        readPage = { body -> s.read(Commands.PK_FRIEND_LIST, body) },
        source = source,
        maxPages = maxPages,
        requireComplete = requireComplete,
        pageRetries = pageRetries,
        retryDelayMs = retryDelayMs,
        extraField6 = extraField6,
        requirePetId = requirePetId,
        excludeStrangers = excludeStrangers,
    )

    /**
     * 全量宠物好友名册（踩踩/刷新名册用）：同时拉取**主页底部好友栏**（`source=1`，反编译 `pet_home.apk` `Lq0/e0;.B` 定案，仅真实好友）
     * 与 **PK 好友池**（`source=6`）做并集，且强制过滤 `f8(isStranger)=1` 陌生人、放开 `requirePetId = false`。
     * （注意：`source=3` 是好友广场 Tab，会在真实好友末尾追加数百名 `isStranger=1` 推荐陌生人，不能当纯好友列表使用。）
     */
    fun rosterWithStatus(
        maxPages: Int = 300,
        pageRetries: Int = 3,
        retryDelayMs: Long = 450L,
    ): PoolResult {
        val bar = PetResult.read {
            poolWithStatus(
                source = SOURCE_FRIEND_BAR,
                maxPages = maxPages,
                requireComplete = false,
                pageRetries = pageRetries,
                retryDelayMs = retryDelayMs,
                extraField6 = null,
                requirePetId = false,
                excludeStrangers = true,
            )
        }
        val pk = PetResult.read {
            poolWithStatus(
                source = SOURCE_PK_POOL,
                maxPages = maxPages,
                requireComplete = false,
                pageRetries = pageRetries,
                retryDelayMs = retryDelayMs,
                extraField6 = null,
                requirePetId = false,
                excludeStrangers = true,
            )
        }
        if (!bar.ok && !pk.ok) {
            throw QQPetBridge.NotReady("好友名册两路均读取失败（好友栏：${bar.describe()}；PK池：${pk.describe()}）")
        }
        return mergeRosterPools(bar, pk)
    }

    /**
     * 福袋专用实时好友池：优先拉取**主页底部好友栏**（`source=1`，权威携带 `.21` 福袋标记，覆盖最多 500 位真实好友），
     * 失败或为空时自动回退到 **PK 好友池**（`source=6`）。不走短池缓存，保证高频扫描每次拿到的都是最新福袋状态。
     */
    fun coinBagPool(maxPages: Int = 50): List<Friend> {
        val bar = PetResult.read {
            poolWithStatus(
                source = SOURCE_FRIEND_BAR,
                maxPages = maxPages,
                requireComplete = false,
                pageRetries = 2,
                retryDelayMs = 200L,
                extraField6 = null,
                requirePetId = true,
                excludeStrangers = true,
            )
        }.getOrNull()?.friends.orEmpty()
        if (bar.isNotEmpty()) return bar
        return poolWithStatus(
            source = SOURCE_PK_POOL,
            maxPages = maxPages,
            requireComplete = false,
            pageRetries = 2,
            retryDelayMs = 200L,
            extraField6 = null,
            requirePetId = true,
            excludeStrangers = true,
        ).friends
    }

    /**
     * PK 保镖选择列表（0x985d_0, source=7；真机 pet_pk.apk w5/k.java:251 实锤）：
     * 携带 `FriendPet.f7(statusDesc)`、`f15(pkGuardHireGold)`、`f17(pkGuardLeftTs)`、`f22(pkGuardHirerUin)`，
     * 用于判断目标大号当前保镖可用状态与雇佣费用（区别于只管打工雇佣的 0x9875_1）。
     */
    fun pkGuardPool(maxPages: Int = 30): List<Friend> = poolWithStatus(
        source = SOURCE_PK_GUARD,
        maxPages = maxPages,
        requireComplete = false,
        pageRetries = 2,
        retryDelayMs = 250L,
        extraField6 = null,
        requirePetId = true,
        excludeStrangers = true,
    ).friends

    companion object {
        /** 0x985d_0 主页底部好友栏数据源（反编译 `pet_home.apk` `FriendsSelectController` 定案：`f2=1`，仅真实好友）。 */
        const val SOURCE_FRIEND_BAR = 1
        /** 0x985d_0 好友广场数据源（`pet_friend.apk` `FriendTabViewModel`：`f2=3`，末尾带 `f8=1` 陌生人推荐）。 */
        const val SOURCE_FRIEND_TAB = 3
        /** 0x985d_0 PK 好友池数据源（实测 `{2:6}`）。 */
        const val SOURCE_PK_POOL = 6
        /** 0x985d_0 PK 保镖选择列表数据源（真机 `pet_pk.apk` `w5/k.java:251` 实锤：`f2=7`）。 */
        const val SOURCE_PK_GUARD = 7

        private val POKE_REPEAT_KEYWORDS = listOf("今天已", "今日已", "已踩过", "已经踩", "重复踩", "已赞过", "已经赞")
        private val POKE_ERROR_KEYWORDS = listOf(
            "失败", "频繁", "过快", "太快", "限流", "繁忙", "稍后", "上限", "非好友", "不是好友",
            "不存在", "未开通", "无权限", "权限", "禁止", "不可", "拒绝", "黑名单", "拉黑", "异常", "错误",
        )

        /** 合并同一 uin 的两条好友记录，保留更丰富的 petId/nick/bagId/power/保镖字段。 */
        internal fun mergeFriend(old: Friend, incoming: Friend): Friend = Friend(
            uin = old.uin,
            petId = old.petId.ifEmpty { incoming.petId },
            powerF3 = if (old.powerF3 > 0) old.powerF3 else incoming.powerF3,
            powerF4 = if (old.powerF4 > 0) old.powerF4 else incoming.powerF4,
            nick = old.nick.ifBlank { incoming.nick },
            bagId = old.bagId.ifEmpty { incoming.bagId },
            petName = old.petName.ifBlank { incoming.petName },
            statusDesc = old.statusDesc.ifBlank { incoming.statusDesc },
            pkGuardHireGold = if (old.pkGuardHireGold > 0L) old.pkGuardHireGold else incoming.pkGuardHireGold,
            pkGuardLeftTs = if (old.pkGuardLeftTs > 0L) old.pkGuardLeftTs else incoming.pkGuardLeftTs,
            pkGuardHirerUin = old.pkGuardHirerUin.ifEmpty { incoming.pkGuardHirerUin },
        )

        /**
         * 合并底部好友栏（source=3）与 PK 好友池（source=6）两路结果（纯函数，可单测）：
         *  - 好友列表取并集（同 uin 合并补全字段）；
         *  - 只有两路都翻完（或其中一路被服务端明确拒绝不支持且另一路完整翻完）才返回 `complete = true`；
         *  - 只要任一路发生瞬态通信失败或半路截断，就返回 `complete = false`，确保外层只做并集合并、绝不缩小缓存名册。
         */
        internal fun mergeRosterPools(bar: PetResult<PoolResult>, pk: PetResult<PoolResult>): PoolResult {
            val merged = LinkedHashMap<String, Friend>()
            fun addAll(list: List<Friend>) {
                for (f in list) {
                    val prev = merged[f.uin]
                    merged[f.uin] = if (prev == null) f else mergeFriend(prev, f)
                }
            }
            bar.getOrNull()?.friends?.let(::addAll)
            pk.getOrNull()?.friends?.let(::addAll)
            val complete = when {
                bar is PetResult.Ok && pk is PetResult.Ok -> bar.value.complete && pk.value.complete
                bar is PetResult.Ok && pk is PetResult.Rejected -> bar.value.complete && bar.value.friends.isNotEmpty()
                pk is PetResult.Ok && bar is PetResult.Rejected -> pk.value.complete && pk.value.friends.isNotEmpty()
                else -> false
            }
            return PoolResult(merged.values.toList(), complete)
        }

        /**
         * 核验 `0x985b_0` 踩踩回包内层结果（纯函数，可单测）：
         *  - 空回包、或无明确错误码/错误文案的正向回包（含 count 类小正数）一律放行；
         *  - 内层 `f1 == 136202` 或文案表明「今日已踩过」→ 抛出 `ServerError(136202)`（调用方按重复已踩处理）；
         *  - 内层 `f1 < 0` → 抛出 `NotReady`（瞬态传输/服务异常，走退避重试，绝不误标已踩）；
         *  - 内层 `f1 >= 100_000`（QQ 宠物业务错误码段）或 `f3` 含明确失败/频控/非好友文案 → 抛出 `ServerError`（避免假成功误标 `pokedToday`）。
         */
        internal fun verifyPokeResponse(body: ByteArray): String {
            if (body.isEmpty()) return "(空回包)"
            val root = runCatching { ProtoBuf.parseMessage(body) }.getOrNull() ?: return "(bytes=${body.size})"
            val hasCode = root.containsKey(1)
            val code = if (hasCode) ProtoBuf.firstVarint(root, 1) else 0L
            val msg = ProtoBuf.firstString(root, 3).trim()
            if (code == Proto.CODE_POKE_REPEAT.toLong() || (msg.isNotEmpty() && POKE_REPEAT_KEYWORDS.any { msg.contains(it) })) {
                throw QQPetBridge.ServerError(Proto.CODE_POKE_REPEAT, msg.ifEmpty { "今天已踩过" })
            }
            if (hasCode && code < 0L) {
                throw QQPetBridge.NotReady("poke inner code=$code $msg".trim())
            }
            if (hasCode && code >= 100_000L) {
                throw QQPetBridge.ServerError(code.toInt(), msg)
            }
            if (msg.isNotEmpty() && POKE_ERROR_KEYWORDS.any { msg.contains(it) }) {
                val errCode = if (hasCode && code > 0L && code <= Int.MAX_VALUE) code.toInt() else 1
                throw QQPetBridge.ServerError(errCode, msg)
            }
            return Parsers.describe(body)
        }

        /**
         * 纯分页状态机（可脱离宿主单测）：
         *  - 单页遇到瞬态失败自动重试 [pageRetries] 次；
         *  - 允许连续 2 页全重复（排序微调窗口滑移）不误断，连续 3 页零新增才防死循环退出；
         *  - 仅在明确收到 `!hasMore` 时返回 `complete = true`。
         */
        internal fun paginatePool(
            readPage: (ByteArray) -> ByteArray,
            source: Int = SOURCE_PK_POOL,
            maxPages: Int = 20,
            requireComplete: Boolean = false,
            pageRetries: Int = 3,
            retryDelayMs: Long = 450L,
            extraField6: Long? = null,
            requirePetId: Boolean = true,
            excludeStrangers: Boolean = true,
        ): PoolResult {
            val out = LinkedHashMap<String, Friend>()
            var cursor: ProtoBuf.WireValue? = null
            var page = 0
            var stalePages = 0
            var complete = false
            while (page++ < maxPages) {
                val c = cursor
                val body = pb {
                    num(2, source)
                    if (extraField6 != null) num(6, extraField6)
                    when {
                        c == null -> Unit
                        c.wireType == ProtoBuf.WIRE_VARINT -> num(1, c.value as Long)
                        else -> bytes(1, c.value as ByteArray)
                    }
                }
                val p = readPoolPageWithRetry(
                    readPage, body, pageRetries.coerceAtLeast(1), retryDelayMs,
                    rethrowOnFail = requireComplete,
                    rethrowServerError = out.isEmpty(),
                    requirePetId = requirePetId,
                    excludeStrangers = excludeStrangers,
                ) ?: break
                val before = out.size
                p.items.forEach { item ->
                    val f = Friend(
                        item.uin, item.petId, item.powerF3, item.powerF4, item.nick, item.bagId, item.petName,
                        statusDesc = item.statusDesc,
                        pkGuardHireGold = item.pkGuardHireGold,
                        pkGuardLeftTs = item.pkGuardLeftTs,
                        pkGuardHirerUin = item.pkGuardHirerUin,
                    )
                    val prev = out[item.uin]
                    out[item.uin] = if (prev == null) f else mergeFriend(prev, f)
                }
                // 服务端在真实好友段结束后开始发纯陌生人推荐页（整页全是 f8=1 陌生人）→ 真实好友已读完，立即收口
                if (!p.hasMore || (excludeStrangers && p.items.isEmpty() && p.filteredStrangers > 0)) {
                    complete = true
                    break
                }
                val grew = out.size > before
                stalePages = if (grew) 0 else stalePages + 1
                val nextCursor = p.cursor
                val cursorStuck = nextCursor == null || sameWireValue(nextCursor, cursor)
                if (cursorStuck || stalePages >= 3 || page >= maxPages) {
                    if (requireComplete) error("好友列表未读完整（已读 ${out.size} 人，第 $page 页中断）")
                    break
                }
                cursor = nextCursor
            }
            return PoolResult(out.values.toList(), complete)
        }

        private fun readPoolPageWithRetry(
            readPage: (ByteArray) -> ByteArray,
            body: ByteArray,
            attempts: Int,
            retryDelayMs: Long,
            rethrowOnFail: Boolean,
            rethrowServerError: Boolean,
            requirePetId: Boolean,
            excludeStrangers: Boolean,
        ): Parsers.PkPage? {
            var lastErr: Throwable? = null
            for (i in 0 until attempts) {
                val r = runCatching {
                    Parsers.pkPage(readPage(body), requirePetId = requirePetId, excludeStrangers = excludeStrangers)
                }
                if (r.isSuccess) return r.getOrThrow()
                lastErr = r.exceptionOrNull()
                // 服务端明确拒绝（如不支持某个 source 或无权限）直接退出重试，不白白等待
                if (lastErr is QQPetBridge.ServerError) break
                if (i + 1 < attempts && retryDelayMs > 0L) {
                    runCatching { Thread.sleep(retryDelayMs * (i + 1)) }
                }
            }
            if (rethrowOnFail && lastErr != null) throw lastErr
            if (rethrowServerError && lastErr is QQPetBridge.ServerError) throw lastErr
            return null
        }

        private fun sameWireValue(a: ProtoBuf.WireValue?, b: ProtoBuf.WireValue?): Boolean {
            if (a === b) return true
            if (a == null || b == null || a.wireType != b.wireType) return false
            return when {
                a.value is ByteArray && b.value is ByteArray -> a.value.contentEquals(b.value)
                else -> a.value == b.value
            }
        }

        /**
         * `0x9b87_1` 火花列表全量翻页（纯函数，可单测；反编译 `pet_like_list.apk` `Lh4/c;.c` + `Ly3/d;`/`Ly3/e;` 定案）：
         *  - 请求体 `{1: extra(非空时带), 2: 1}`；
         *  - 按回包 `f3 (hasMore)` + `f2 (extra)` 持续翻页，解决火花好友超出一页时漏掉靠后「在燃/待重燃」好友的问题；
         *  - 首页失败直接抛错由上层决定降级；后续页遇到瞬态失败自动重试，重试仍败则保留已拉到的记录安全结束。
         */
        internal fun paginateSparks(
            readPage: (ByteArray) -> ByteArray,
            maxPages: Int = 100,
            pageRetries: Int = 2,
            retryDelayMs: Long = 350L,
        ): List<SparkEntry> {
            val out = LinkedHashMap<String, SparkEntry>()
            var extra = ""
            var pageNo = 0
            var stalePages = 0
            while (pageNo++ < maxPages) {
                val req = pb {
                    if (extra.isNotEmpty()) str(1, extra)
                    num(2, 1)
                }
                val parsed = readSparkPageWithRetry(
                    readPage = readPage,
                    body = req,
                    attempts = pageRetries.coerceAtLeast(1),
                    retryDelayMs = retryDelayMs,
                    rethrowOnFail = pageNo == 1,
                ) ?: break
                val before = out.size
                parsed.items.forEach { entry ->
                    out.putIfAbsent(entry.uin, entry)
                }
                if (!parsed.hasMore) break
                val nextExtra = parsed.extra
                val grew = out.size > before
                stalePages = if (grew) 0 else stalePages + 1
                if (nextExtra.isEmpty() || nextExtra == extra || stalePages >= 3) break
                extra = nextExtra
            }
            return out.values.toList()
        }

        private fun readSparkPageWithRetry(
            readPage: (ByteArray) -> ByteArray,
            body: ByteArray,
            attempts: Int,
            retryDelayMs: Long,
            rethrowOnFail: Boolean,
        ): Parsers.SparkPage? {
            var lastErr: Throwable? = null
            for (i in 0 until attempts) {
                val r = runCatching { Parsers.sparksPage(readPage(body)) }
                if (r.isSuccess) return r.getOrThrow()
                lastErr = r.exceptionOrNull()
                if (lastErr is QQPetBridge.ServerError) break
                if (i + 1 < attempts && retryDelayMs > 0L) {
                    runCatching { Thread.sleep(retryDelayMs * (i + 1)) }
                }
            }
            if (rethrowOnFail && lastErr != null) throw lastErr
            return null
        }
    }

    /** 踩踩 FRIEND_POKE(0x985b_0)：f1=好友uin(varint)，并核验内层结果码/失败文案防假成功。 */
    fun poke(friendUin: String): String =
        verifyPokeResponse(s.write(Commands.FRIEND_POKE) { ProtoBuf.fieldVarint(1, friendUin.toLong()) })

    /** 访问好友家 = REPORT_EVENT：f1=好友petId,f2=好友uin,f3=path{1000,100,0}。 */
    fun visit(friendUin: String, friendPetId: String): String = Parsers.describe(s.write(Commands.REPORT_EVENT) { pb {
        str(1, friendPetId); str(2, friendUin)
        msg(3) { num(1, Proto.PAGE_FRIEND_HOME); num(2, 100); num(3, 0) }
        bytes(4, ByteArray(0))
    } })

    /**
     * 摸好友 = REPORT_EVENT(0x96a6_1)：f1=好友petId,f2=好友uin,f3=path{1000,300,301}。
     * 抓包实测 2026-11-10 23:09（AIRequestModule 通道）：回包 `.4.2={1:次数, 2:好友心情增量}`（实测 +2.0）。
     * f4/f90 是页面侧的埋点元数据（路径序列化 + 来源 ID），原样照抄抓包，时间戳用当前毫秒。
     * @return 好友心情增量（读不到回包=0.0；写失败由调用方 PetResult 包装）
     */
    fun pat(friendUin: String, friendPetId: String, nowMs: Long = System.currentTimeMillis()): Double =
        Parsers.patMoodDelta(s.write(Commands.REPORT_EVENT) { pb {
            str(1, friendPetId); str(2, friendUin)
            msg(3) { num(1, 1000); num(2, 300); num(3, 301) }
            msg(4) {
                num(6, 1); bytes(9, PAT_META); num(10, nowMs); num(11, 1000)
                num(12, 0); num(13, 0); num(20, 0); num(21, 0)
            }
            bytes(5, ByteArray(0))
            msg(90) { num(1, 0); bytes(2, PAT_META); num(4, 1); msg(6) { str(1, "ID"); str(2, "22686") } }
            num(99, 0)
        } })

    /** 摸好友请求里两处重复的路径元数据（抓包原文，恒定值）。 */
    private val PAT_META = byteArrayOf(
        0x12, 0x12, 0x0a, 0x05, 0x08, 0x01, 0x10, 0x90.toByte(), 0x4e, 0x12, 0x07,
        0x34, 0x30, 0x30, 0x30, 0x31, 0x32, 0x30, 0x30, 0x02,
    )

    /**
     * 好友宠物状态 FRIEND_STATUS(0x9875_1)：`{1:好友petId, 2:好友uin, 3:自己petId, 4:1, 100:2}`
     * （抓包实测 2026-10-14 20:49:24）。**能不能雇**直接看它（每日上限/已达上限/在忙文案）。
     */
    fun status(friendUin: String, friendPetId: String): FriendStatus = Parsers.friendStatus(s.read(Commands.FRIEND_STATUS, pb {
        str(1, friendPetId); str(2, friendUin); str(3, s.ensurePetId()); num(4, 1); num(100, Proto.OUTDOOR_V)
    }))

    /** 原始回包（福袋 id 发现用）。 */
    fun statusRaw(friendUin: String, friendPetId: String): ByteArray = s.read(Commands.FRIEND_STATUS, pb {
        str(1, friendPetId); str(2, friendUin); str(3, s.ensurePetId()); num(4, 1); num(100, Proto.OUTDOOR_V)
    })

    /**
     * 一键照顾执行 ONE_CLICK_CARE(0x9b80_1)：抓包实测 2026-10-14 20:50:00（对好友）：`{1:好友petId, 2:2, 5:4, 6:3}`，回包 {1:1}=成功。
     * f2/f5/f6 是客户端算好的“预期饼干/洗护/经验”小整数（模块日志 expectBiscuitCost/expectSoapCost/expectExpGain），
     * 我们**原样重放抓到的那组值**；服务器会按需自动下单（0x9bd0）花金币。
     */
    fun oneClickCare(targetPetId: String, f2: Long = 2, f5: Long = 4, f6: Long = 3): Boolean {
        val r = s.write(Commands.ONE_CLICK_CARE) { pb { str(1, targetPetId); num(2, f2); num(5, f5); num(6, f6) } }
        return r.isNotEmpty() && ProtoBuf.firstVarint(ProtoBuf.parseMessage(r), 1) == 1L
    }

    /**
     * 拆/领金币袋（`0x9d71_0`，反编译 `pet_home.apk` `c7/u.java` + `e6/f.java` + `j6/j0.java` 实锤）：
     * `{1:自己petId, 3:袋id}`——这才是真正执行拆袋入账的写命令，回包 `f2.f4` 直接返回本次到账金币（[CoinBag.snatchedGold]）。
     */
    fun snatchCoinBag(bagId: String, isOwn: Boolean = false): CoinBag {
        val selfPetId = s.ensurePetId()
        val raw = s.write(Commands.COIN_BAG_LIST) { pb { str(1, selfPetId); str(3, bagId) } }
        return Parsers.coinBag(bagId, raw, selfPetId = selfPetId, isOwn = isOwn)
    }

    /** 兼容旧名：0x9d71_0 拆袋。 */
    fun coinBagInfo(bagId: String): CoinBag = snatchCoinBag(bagId, isOwn = false)

    /**
     * 自己名下的福袋 id HOME_EVENTS(0x9acb_0)：`{1:自己petId, 2:[14]}`（反编译 `pet_home.apk` `c7/u.java:172` + `k8/b.java:1132` 定案，
     * 仅请求 `msgType=14 (PET_COINBAG)`，回包 `e6/j.f1` 中 `f1=14` 的 `f2` 即为 `j6/d`，彻底排除其它无关事件噪音）。
     */
    fun ownCoinBagIds(): List<String> = Parsers.coinBagIds(s.read(Commands.HOME_EVENTS, pb {
        str(1, s.ensurePetId())
        bytes(2, byteArrayOf(0x0e))
    }))

    /**
     * 查金币袋详情（`0x9d70_0`，反编译 `pet_home.apk` `c7/c.java` + `j6/n.java` + `j6/o.java` 实锤为只读详情查询）：
     * `{1:自己petId, 2:袋主petId, 3:袋id, 11:source(1=自己家, 2=好友家)}`。
     * 回包带 `shareButtonStatus`（f3=2 表示支持分享翻倍）、`leftTimes`（f1.f1.f14）与汇总文案（f1.f3.f2）。
     */
    fun openCoinBag(ownerPetId: String, bagId: String, source: Int = 2): CoinBag {
        val selfPetId = s.ensurePetId()
        return Parsers.coinBag(
            bagId = bagId,
            body = s.read(Commands.COIN_BAG_OPEN, pb {
                str(1, selfPetId); str(2, ownerPetId); str(3, bagId); num(11, source.toLong())
            }),
            selfPetId = selfPetId,
            isOwn = source == 1,
        )
    }

    /**
     * 福袋分享翻倍：福袋还有剩余份数（`leftTimes > 0`）时拉取带签名模板 Ark（`0x9ae7_0`）。
     * 请求 `{1:"com.tencent.tuwen.lua", 2:"ai_app_center.QQ_PET", 3:1, 11:{1:自己petId, 2:coinbagId, 3:宠物名}}`。
     */
    fun fetchCoinBagTemplateArk(bagId: String, petName: String): String =
        Parsers.coinBagTemplateArk(s.read(Commands.COIN_BAG_TEMPLATE_ARK, pb {
            str(1, "com.tencent.tuwen.lua")
            str(2, "ai_app_center.QQ_PET")
            num(3, 1)
            msg(11) {
                str(1, s.ensurePetId())
                str(2, bagId)
                str(3, petName)
            }
        }))

    /**
     * 福袋分享翻倍：福袋已被抢光（`leftTimes <= 0`）时拉取带签名随机 Ark（`0xa0aa_1`）。
     * 请求 `{1:40020}`（`EDAILY_SHARE_CONINBAG`）。
     */
    fun fetchCoinBagRandomArk(): String =
        Parsers.coinBagRandomArk(s.read(Commands.COIN_BAG_RANDOM_ARK, pb { num(1, 40020) }))

    /**
     * 福袋分享翻倍：向服务器（`0x96a6_1`）上报分享成功并领取翻倍金币。
     * 请求 `{1:自己petId, 3:{1:1000, 2:1100, 3:1110}, 5:{3:map{to_uin, channel=qq_friend, coinbag_id}}}`。
     * @return 回包 `f3` 的额外翻倍金币数（`bagShareAddCoin`）。
     */
    fun reportCoinBagShare(bagId: String, toUin: String): Long =
        Parsers.coinBagShareAddCoin(s.write(Commands.REPORT_EVENT) {
            pb {
                str(1, s.ensurePetId())
                msg(3) {
                    num(1, 1000)
                    num(2, 1100)
                    num(3, 1110)
                }
                msg(5) {
                    msg(3) { str(1, "to_uin"); str(2, toUin) }
                    msg(3) { str(1, "channel"); str(2, "qq_friend") }
                    msg(3) { str(1, "coinbag_id"); str(2, bagId) }
                }
            }
        })

    /** 取消雇佣 HIRE_CANCEL(0x9bb3_0)：`{1:自己petId, 2:好友petId}`（抓包实测 2026-10-14 20:42:47）。 */
    fun cancelHire(friendPetId: String): String = Parsers.describe(s.write(Commands.HIRE_CANCEL) { pb { str(1, s.ensurePetId()); str(2, friendPetId) } })

    /**
     * 火花列表 SPARK_LIST(0x9b87_1)：反编译 `pet_like_list.apk` 定案，请求 `{1:extra游标, 2:1}`，
     * 按回包 `f3(hasMore)` + `f2(extra)` 自动翻页拉齐全部火花好友（不再截断在第一页）。
     */
    fun sparks(): List<SparkEntry> = paginateSparks(
        readPage = { body -> s.sendFlexible(Commands.SPARK_LIST, { body }, write = false) },
    )

    /**
     * 被踩明细 LIKE_LIST(0x985e_0)：列的是“来踩过我的人”，可能是陌生人。
     * 请求体以抓包归档（recon-raw，2026-10-15 01:26/01:28/01:32 三次）为准：**首页就是空 body**，
     * 翻页才带 `{1: 回包 .4.5 的分页 JSON}`（实测原文 `{"start":20,"limit":20}`）。旧版猜的 `{1:petId, 100:2}` 已弃。
     * 今日访客超过一页（20 人）时按全局序号续读，最多 3 页；服务器拒绝（150 等）直接抛给调用方记日志——
     * 旧版“回一次 150 就在进程内永久停用”的做法已废，那会让回踩无声无息地死一整天、日志里还看不出死因。
     */
    fun likeVisitors(): List<LikeVisitor> {
        val self = s.selfUin()
        val first = s.read(Commands.LIKE_LIST, ByteArray(0))
        val todayN = Parsers.likeTodayCount(first)
        val out = Parsers.likeVisitors(first, self).toMutableList()
        var cursor = Parsers.likeNextCursor(first)
        var pages = 1
        while (cursor.isNotEmpty() && out.count { it.today } < todayN && pages < 3) {
            val next = runCatching { s.read(Commands.LIKE_LIST, pb { str(1, cursor) }) }.getOrNull() ?: break
            out += Parsers.likeVisitors(next, self, todayNOverride = todayN, indexOffset = out.size)
            cursor = Parsers.likeNextCursor(next)
            pages++
        }
        return out.distinctBy { it.uin }
    }

    /** 通知中心 NOTICE_LIST(0x994a_1)：请求体几乎空。只挑“雇佣了”。 */
    fun hiredNotices(): List<HiredNotice> = Parsers.hiredNotices(s.read(Commands.NOTICE_LIST, ByteArray(0)))
}

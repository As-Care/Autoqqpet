package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketHistory
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketRecord
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketTarget
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random

class RedPacketPolicyTest {

    private fun basePacket(
        chatType: Int = RedPacketPolicy.CHAT_TYPE_GROUP,
        peerUin: String = "900001",
        senderUin: String = "20002",
        selfUin: String = "10001",
        redChannel: Int = RedPacketPolicy.CHANNEL_NORMAL_OR_LUCKY,
        title: String = "恭喜发财",
        grapUin: List<Long> = emptyList(),
        msgTimeSec: Long = 1_798_000_000L,
        grabState: Int = 0,
        sendType: Int = 0,
    ) = RedPacketPolicy.IncomingPacket(
        billNo = "bill_123456",
        authkey = "auth_abcdef",
        chatType = chatType,
        peerUin = peerUin,
        peerUid = if (chatType == RedPacketPolicy.CHAT_TYPE_C2C) "u_$peerUin" else peerUin,
        senderUin = senderUin,
        selfUin = selfUin,
        redChannel = redChannel,
        title = title,
        grapUin = grapUin,
        msgTimeSec = msgTimeSec,
        grabState = grabState,
        sendType = sendType,
    )

    @Test
    fun whitelistEmptyBlocksAllAndMatchesSelectedGroupsAndFriendsOnly() {
        val now = 1_798_000_005L
        val emptyWl = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.WHITELIST,
            selectedGroups = emptySet(),
            selectedFriends = emptySet(),
        )
        // 白名单一个都不勾选 → 全都不抢
        assertTrue(RedPacketPolicy.decide(emptyWl, basePacket(chatType = 2, peerUin = "900001"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(emptyWl, basePacket(chatType = 1, peerUin = "20002"), now) is RedPacketPolicy.Decision.Skip)

        val wl = emptyWl.copy(selectedGroups = setOf("900001"), selectedFriends = setOf("20002"))
        assertTrue(RedPacketPolicy.decide(wl, basePacket(chatType = 2, peerUin = "900001"), now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decide(wl, basePacket(chatType = 2, peerUin = "900002"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(wl, basePacket(chatType = 1, peerUin = "20002"), now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decide(wl, basePacket(chatType = 1, peerUin = "20003"), now) is RedPacketPolicy.Decision.Skip)
    }

    @Test
    fun blacklistEmptyAllowsAllAndBlocksCheckedGroupsAndFriends() {
        val now = 1_798_000_005L
        val emptyBl = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
            selectedGroups = emptySet(),
            selectedFriends = emptySet(),
        )
        // 黑名单一个都不勾选 → 全都抢
        assertTrue(RedPacketPolicy.decide(emptyBl, basePacket(chatType = 2, peerUin = "900001"), now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decide(emptyBl, basePacket(chatType = 1, peerUin = "20002"), now) is RedPacketPolicy.Decision.Grab)

        val bl = emptyBl.copy(selectedGroups = setOf("900001"), selectedFriends = setOf("20002"))
        assertTrue(RedPacketPolicy.decide(bl, basePacket(chatType = 2, peerUin = "900001"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(bl, basePacket(chatType = 2, peerUin = "900002"), now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decide(bl, basePacket(chatType = 1, peerUin = "20002"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(bl, basePacket(chatType = 1, peerUin = "20003"), now) is RedPacketPolicy.Decision.Grab)
    }

    @Test
    fun packetKindsExclusivePasswordSkipSelfAndStaleFilteringWork() {
        val now = 1_798_000_005L
        val cfg = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
            skipSelf = true,
            passwordOn = true,
        )

        // 1. 自己发的红包默认跳过；关闭 skipSelf 后允许
        val selfPkt = basePacket(senderUin = "10001", selfUin = "10001")
        assertTrue(RedPacketPolicy.decide(cfg, selfPkt, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(cfg.copy(skipSelf = false), selfPkt, now) is RedPacketPolicy.Decision.Grab)

        // 2. 专属红包：接收人含自己才抢，不含自己跳过
        val exclusiveForMe = basePacket(redChannel = 1024, grapUin = listOf(10001L, 30003L))
        val exclusiveForOther = basePacket(redChannel = 1024, grapUin = listOf(30003L))
        val grabEx = RedPacketPolicy.decide(cfg, exclusiveForMe, now)
        assertTrue(grabEx is RedPacketPolicy.Decision.Grab)
        assertEquals(RedPacketPolicy.PacketKind.EXCLUSIVE, (grabEx as RedPacketPolicy.Decision.Grab).kind)
        assertTrue(RedPacketPolicy.decide(cfg, exclusiveForOther, now) is RedPacketPolicy.Decision.Skip)

        // 3. 口令红包：开启口令开关时要求先发口令文本；关闭开关时跳过
        val pwdPkt = basePacket(redChannel = 32, title = "新年快乐")
        val grabPwd = RedPacketPolicy.decide(cfg, pwdPkt, now)
        assertTrue(grabPwd is RedPacketPolicy.Decision.Grab)
        grabPwd as RedPacketPolicy.Decision.Grab
        assertEquals(RedPacketPolicy.PacketKind.PASSWORD, grabPwd.kind)
        assertTrue(grabPwd.needSendPassword)
        assertEquals("新年快乐", grabPwd.passwordText)
        assertTrue(RedPacketPolicy.decide(cfg.copy(passwordOn = false), pwdPkt, now) is RedPacketPolicy.Decision.Skip)

        // 4. 语音红包默认关闭开关时跳过；K歌(131072)/画图(1000001)等不支持红包自动跳过
        assertTrue(RedPacketPolicy.decide(cfg, basePacket(redChannel = 65536, title = "新年快乐"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(cfg, basePacket(redChannel = 131072, title = "唱歌"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(cfg, basePacket(redChannel = 1000001), now) is RedPacketPolicy.Decision.Skip)

        // 5. 超过 90 秒的历史消息跳过（防重连同步历史误抢）
        assertTrue(RedPacketPolicy.decide(cfg, basePacket(msgTimeSec = now - 120L), now) is RedPacketPolicy.Decision.Skip)
    }

    @Test
    fun delayFixedAndRandomRangeAndGroupParamsComputeCorrectly() {
        val fixedCfg = RedPacketPolicy.Config(delayMode = RedPacketPolicy.DelayMode.FIXED, delayFixedMs = 1234)
        assertEquals(1234L, RedPacketPolicy.computeDelayMs(fixedCfg))

        // 倒置的 min/max 自动纠正且落在闭区间内
        val rangeCfg = RedPacketPolicy.Config(delayMode = RedPacketPolicy.DelayMode.RANGE, delayMinMs = 2500, delayMaxMs = 1000)
        val rng = Random(99)
        repeat(50) {
            val d = RedPacketPolicy.computeDelayMs(rangeCfg, rng)
            assertTrue("随机延迟应在 1000..2500ms，实际=$d", d in 1000L..2500L)
        }

        // C2C vs Group 的 grouptype 与 groupid 对齐 QQ 9.x 实证
        assertEquals(0, RedPacketPolicy.groupTypeForChat(RedPacketPolicy.CHAT_TYPE_C2C))
        assertEquals(1, RedPacketPolicy.groupTypeForChat(RedPacketPolicy.CHAT_TYPE_GROUP))
        assertEquals("10001", RedPacketPolicy.groupIdForChat(RedPacketPolicy.CHAT_TYPE_C2C, "10001", "20002", "20002"))
        assertEquals("900001", RedPacketPolicy.groupIdForChat(RedPacketPolicy.CHAT_TYPE_GROUP, "10001", "20002", "900001"))
    }

    @Test
    fun replyJsonParsingAndThanksGuardPreventEmbarrassingReplies() {
        val ok = RedPacketPolicy.parseGrabReplyJson("""{"retcode":"0","state":0,"recv_object":{"amount":"188"}}""")
        assertTrue(ok is RedPacketPolicy.GrabOutcome.Grabbed)
        assertEquals(188L, (ok as RedPacketPolicy.GrabOutcome.Grabbed).amountFen)
        assertEquals("1.88", ok.amountYuanText)

        val empty = RedPacketPolicy.parseGrabReplyJson("""{"retcode":"0","state":2,"retmsg":"手慢了，红包派完了"}""")
        assertTrue(empty is RedPacketPolicy.GrabOutcome.EmptyOrAlready)

        val risk = RedPacketPolicy.parseGrabReplyJson("""{"retcode":"66201001","retmsg":"请先完成实名认证安全验证"}""")
        assertTrue(risk is RedPacketPolicy.GrabOutcome.RiskBlocked)
        assertTrue(RedPacketPolicy.parseGrabReplyJson("""{"retcode":"0","state":5}""") is RedPacketPolicy.GrabOutcome.RiskBlocked)
        assertTrue(RedPacketPolicy.parseGrabReplyJson("""{"retcode":"0","state":7}""") is RedPacketPolicy.GrabOutcome.RiskBlocked)

        val cfgOn = RedPacketPolicy.Config(thanksOn = true, thanksText = "谢谢老板")
        assertTrue(RedPacketPolicy.shouldSendThanks(cfgOn, ok, isFromSelf = false))
        assertFalse("自己发的红包不发感谢", RedPacketPolicy.shouldSendThanks(cfgOn, ok, isFromSelf = true))
        assertFalse("没抢到不发感谢", RedPacketPolicy.shouldSendThanks(cfgOn, empty, isFromSelf = false))
        assertFalse("风控拦截不发感谢", RedPacketPolicy.shouldSendThanks(cfgOn, risk, isFromSelf = false))
        assertFalse("开关关闭不发感谢", RedPacketPolicy.shouldSendThanks(cfgOn.copy(thanksOn = false), ok, isFromSelf = false))
    }

    @Test
    fun contactSnapshotAndSettingKeysRoundTripCleanly() {
        val snap = RedPacketContactSnapshot(
            selfUin = "10001",
            groups = listOf(RedPacketTarget("900001", "家人群")),
            friends = listOf(RedPacketTarget("20002", "张三")),
        )
        val parsed = RedPacketContactSnapshot.parse(snap.encode())
        assertNotNull(parsed)
        assertEquals("10001", parsed!!.selfUin)
        assertEquals(1, parsed.groups.size)
        assertEquals("家人群", parsed.groups[0].name)
        assertEquals(1, parsed.friends.size)
        assertEquals("张三", parsed.friends[0].name)

        assertEquals(false, SettingKeys.RED_PACKET_ON.default)
        assertEquals("wl", SettingKeys.RED_PACKET_LIST_MODE.default)
        assertEquals("谢谢老板", SettingKeys.RED_PACKET_THANKS_TEXT.default)
        assertNull(SettingKeys.coerce(SettingKeys.RED_PACKET_LIST_MODE, "invalid"))
        assertEquals("bl", SettingKeys.coerce(SettingKeys.RED_PACKET_LIST_MODE, "bl"))
        assertNull(SettingKeys.coerce(SettingKeys.RED_PACKET_DELAY_MODE, "weird"))
        assertEquals(1500, SettingKeys.coerce(SettingKeys.RED_PACKET_DELAY_FIXED_MS, "1500"))
        assertNull(SettingKeys.coerce(SettingKeys.RED_PACKET_DELAY_FIXED_MS, "70000"))
        assertEquals(3, SettingKeys.coerce(SettingKeys.RED_PACKET_THANKS_DELAY_SEC, "3"))
        assertNull(SettingKeys.coerce(SettingKeys.RED_PACKET_THANKS_DELAY_SEC, "61"))
    }

    @Test
    fun redPacketHistoryMergesSummarizesFiltersByYearAndExportsCleanly() {
        val zone = ZoneId.of("Asia/Shanghai")
        fun ms(y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
            LocalDateTime.of(y, m, d, h, min, 0).atZone(zone).toInstant().toEpochMilli()

        // 2026-12-28 是周一
        val nowMs = ms(2026, 12, 28, 18, 0)
        val rToday = RedPacketRecord(
            id = "b_today",
            atMs = ms(2026, 12, 28, 17, 50),
            chatType = RedPacketPolicy.CHAT_TYPE_C2C,
            peerUin = "754142876",
            peerName = "阿龙",
            senderUin = "754142876",
            senderName = "阿龙",
            kind = RedPacketRecord.KIND_NORMAL,
            title = "恭喜发财",
            status = RedPacketRecord.STATUS_OK,
            amountFen = 2000L,
            delayMs = 350L,
        )
        val rPrevWeekSameYear = RedPacketRecord(
            id = "b_lastweek",
            atMs = ms(2026, 12, 27, 22, 45),
            chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
            peerUin = "900001",
            peerName = "核心玩家群",
            senderUin = "20002",
            senderName = "张三",
            kind = RedPacketRecord.KIND_PASSWORD,
            title = "新年快乐",
            status = RedPacketRecord.STATUS_OK,
            amountFen = 90L,
        )
        val rMissed = RedPacketRecord(
            id = "b_missed",
            atMs = ms(2026, 12, 28, 12, 0),
            chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
            peerUin = "900001",
            peerName = "",
            senderUin = "20003",
            senderName = "李四",
            kind = RedPacketRecord.KIND_NORMAL,
            status = RedPacketRecord.STATUS_MISSED,
            amountFen = 0L,
            note = "来晚一步，红包已被领完",
        )
        val rLastYear = RedPacketRecord(
            id = "b_2025",
            atMs = ms(2025, 12, 31, 23, 59),
            chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
            peerUin = "900002",
            peerName = "旧群",
            senderUin = "20004",
            senderName = "王五",
            kind = RedPacketRecord.KIND_EXCLUSIVE,
            status = RedPacketRecord.STATUS_OK,
            amountFen = 500L,
        )

        // 1. 编解码 + 去重（同 billNo 下已抢到覆盖未抢到）
        val dupMissed = rToday.copy(status = RedPacketRecord.STATUS_MISSED, amountFen = 0L, peerName = "")
        val merged = RedPacketHistory.mergeRecords(
            existing = listOf(dupMissed, rPrevWeekSameYear),
            incoming = listOf(rToday, rMissed, rLastYear),
        )
        val roundTrip = RedPacketHistory.parseList(RedPacketHistory.encodeList(merged))
        assertEquals(4, roundTrip.size)
        assertEquals("b_today", roundTrip[0].id)
        assertTrue(roundTrip[0].isGrabbed)
        assertEquals(2000L, roundTrip[0].amountFen)

        // 2. 全量统计
        val allStats = RedPacketHistory.summarize(roundTrip, yearFilter = null, nowMs = nowMs, zone = zone)
        assertEquals(listOf(2026, 2025), allStats.availableYears)
        assertEquals(2590L, allStats.totalFen)
        assertEquals(3, allStats.grabbedCount)
        assertEquals("8.63", allStats.averageYuanText)
        assertEquals(1, allStats.missedCount)
        assertEquals(2000L, allStats.todayFen)
        assertEquals(1, allStats.todayCount)
        assertEquals(2000L, allStats.weekFen)
        assertEquals(1, allStats.weekCount)

        // 3. 按 2026 年筛选
        val stats2026 = RedPacketHistory.summarize(roundTrip, yearFilter = 2026, nowMs = nowMs, zone = zone)
        assertEquals("2026 年", stats2026.scopeLabel)
        assertEquals(2090L, stats2026.totalFen)
        assertEquals(2, stats2026.grabbedCount)
        assertEquals("10.45", stats2026.averageYuanText)
        assertEquals(1, stats2026.missedCount)
        assertEquals(3, stats2026.records.size)

        // 4. 清空墓碑：早于等于 clearedAtMs 的旧记录不会复活
        val afterClear = RedPacketHistory.mergeRecords(
            existing = emptyList(),
            incoming = roundTrip,
            clearedAtMs = ms(2026, 12, 28, 17, 0),
        )
        assertEquals(1, afterClear.size)
        assertEquals("b_today", afterClear[0].id)

        // 5. 导出文本包含汇总与明细
        val txt = RedPacketHistory.exportText(
            stats = stats2026,
            nowMs = nowMs,
            zone = zone,
            groupNames = mapOf("900001" to "核心玩家群"),
        )
        assertTrue(txt.contains("累计总额：20.90 元"))
        assertTrue(txt.contains("阿龙（754142876）"))
        assertTrue(txt.contains("核心玩家群（900001）"))
        assertTrue(txt.contains("来晚一步，红包已被领完"))
    }

    @Test
    fun decideSweepRespects24hWindowListsAndWorksWhenAutoGrabDisabled() {
        val now = 1_798_100_000L
        // 即使自动抢红包总开关关闭，手动一键补领仍应按黑白名单正常工作
        val wlOff = RedPacketPolicy.Config(
            enabled = false,
            listMode = RedPacketPolicy.ListMode.WHITELIST,
            selectedGroups = setOf("900001"),
            selectedFriends = setOf("20002"),
            skipSelf = true,
            passwordOn = true,
        )
        // 6 小时前（24h 内）在白名单群里 → 允许补领，且 delayMs=0
        val recentGroupPkt = basePacket(
            chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
            peerUin = "900001",
            msgTimeSec = now - 6 * 3600L,
        )
        val decOk = RedPacketPolicy.decideSweep(wlOff, recentGroupPkt, now)
        assertTrue("24h 内白名单群应允许补领", decOk is RedPacketPolicy.Decision.Grab)
        assertEquals(0L, (decOk as RedPacketPolicy.Decision.Grab).delayMs)

        // 超过 24 小时 → 过期跳过
        val expiredPkt = recentGroupPkt.copy(msgTimeSec = now - 24 * 3600L - 10L)
        assertTrue("超过 24h 应跳过", RedPacketPolicy.decideSweep(wlOff, expiredPkt, now) is RedPacketPolicy.Decision.Skip)

        // 不在白名单群 → 跳过；白名单好友 → 允许
        assertTrue(RedPacketPolicy.decideSweep(wlOff, recentGroupPkt.copy(peerUin = "900002"), now) is RedPacketPolicy.Decision.Skip)
        val c2cPkt = basePacket(chatType = RedPacketPolicy.CHAT_TYPE_C2C, peerUin = "20002", senderUin = "20002", msgTimeSec = now - 3600L)
        assertTrue(RedPacketPolicy.decideSweep(wlOff, c2cPkt, now) is RedPacketPolicy.Decision.Grab)

        // 白名单全空 → 全部跳过
        val emptyWl = wlOff.copy(selectedGroups = emptySet(), selectedFriends = emptySet())
        assertTrue(RedPacketPolicy.decideSweep(emptyWl, recentGroupPkt, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(emptyWl, c2cPkt, now) is RedPacketPolicy.Decision.Skip)

        // 黑名单全空 → 全部允许；勾中黑名单 → 跳过；自己发/已处理/专属非己/关口令 → 跳过
        val blOff = RedPacketPolicy.Config(
            enabled = false,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
            selectedGroups = setOf("900099"),
            skipSelf = true,
            passwordOn = false,
        )
        assertTrue(RedPacketPolicy.decideSweep(blOff, recentGroupPkt, now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decideSweep(blOff, recentGroupPkt.copy(peerUin = "900099"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(blOff, recentGroupPkt.copy(senderUin = "10001"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(blOff, recentGroupPkt.copy(grabState = 1), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(blOff, recentGroupPkt.copy(redChannel = 32, title = "口令"), now) is RedPacketPolicy.Decision.Skip)
        assertTrue(
            RedPacketPolicy.decideSweep(blOff, recentGroupPkt.copy(redChannel = 1024, grapUin = listOf(30003L)), now)
                is RedPacketPolicy.Decision.Skip,
        )
        assertTrue(
            RedPacketPolicy.decideSweep(blOff, recentGroupPkt.copy(redChannel = 1024, grapUin = listOf(10001L)), now)
                is RedPacketPolicy.Decision.Grab,
        )
    }

    @Test
    fun edgeCasesExclusiveEmptyC2cSelfLegacyPwdH5AndAlreadyGrabbedAreHandledSafely() {
        val now = 1_798_100_000L
        val cfgAllowSelf = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
            skipSelf = false,
            passwordOn = true,
        )

        // 1. 专属红包 grapUin 为空时绝不放行（避免盲拆别人专属触发 state=8）
        val exclusiveEmpty = basePacket(redChannel = 1024, grapUin = emptyList(), msgTimeSec = now - 5L)
        assertTrue(RedPacketPolicy.decide(cfgAllowSelf, exclusiveEmpty, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(cfgAllowSelf, exclusiveEmpty, now) is RedPacketPolicy.Decision.Skip)

        // 2. 私聊自己发出的红包：就算关闭 skipSelf 也必须跳过（QQ 规则本人不可自领）
        val c2cSelf = basePacket(
            chatType = RedPacketPolicy.CHAT_TYPE_C2C,
            peerUin = "20002",
            senderUin = "10001",
            selfUin = "10001",
            msgTimeSec = now - 5L,
        )
        assertTrue(RedPacketPolicy.decide(cfgAllowSelf, c2cSelf, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(cfgAllowSelf, c2cSelf, now) is RedPacketPolicy.Decision.Skip)
        // 群聊自己发出的红包在关闭 skipSelf 时依然允许
        val grpSelf = basePacket(
            chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
            peerUin = "900001",
            senderUin = "10001",
            selfUin = "10001",
            msgTimeSec = now - 5L,
        )
        assertTrue(RedPacketPolicy.decide(cfgAllowSelf, grpSelf, now) is RedPacketPolicy.Decision.Grab)

        // 3. 旧型文字口令红包 redChannel=6 同样归类为 PASSWORD 并保留 channel=6
        val legacyPwd = basePacket(redChannel = 6, title = "恭喜发财", msgTimeSec = now - 5L)
        val decLegacyPwd = RedPacketPolicy.decide(cfgAllowSelf, legacyPwd, now)
        assertTrue(decLegacyPwd is RedPacketPolicy.Decision.Grab)
        decLegacyPwd as RedPacketPolicy.Decision.Grab
        assertEquals(RedPacketPolicy.PacketKind.PASSWORD, decLegacyPwd.kind)
        assertEquals(6, decLegacyPwd.channel)
        assertTrue(decLegacyPwd.needSendPassword)

        // 4. H5 活动跳转红包（hbFrom >= 100）自动跳过
        val h5Pkt = basePacket(msgTimeSec = now - 5L).copy(hbFrom = 100)
        assertTrue(RedPacketPolicy.decide(cfgAllowSelf, h5Pkt, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(cfgAllowSelf, h5Pkt, now) is RedPacketPolicy.Decision.Skip)

        // 5. state=1 / state=10 识别为 AlreadyGrabbedByMe（与 state=2 未抢到清晰区分，且绝不发感谢）
        val already1 = RedPacketPolicy.parseGrabReplyJson("""{"retcode":"0","state":1}""")
        val already10 = RedPacketPolicy.parseGrabReplyJson("""{"retcode":"0","state":10}""")
        assertTrue(already1 is RedPacketPolicy.GrabOutcome.AlreadyGrabbedByMe)
        assertTrue(already10 is RedPacketPolicy.GrabOutcome.AlreadyGrabbedByMe)
        assertFalse(RedPacketPolicy.shouldSendThanks(cfgAllowSelf.copy(thanksOn = true), already1, isFromSelf = false))
    }

    @Test
    fun threeTypeSwitchesNormalPasswordVoiceControlLiveAndSweepIndependently() {
        val now = 1_798_100_000L
        val normalPkt = basePacket(redChannel = 1, title = "恭喜发财", msgTimeSec = now - 5L)
        val exclusivePkt = basePacket(redChannel = 1024, grapUin = listOf(10001L), title = "给你的", msgTimeSec = now - 5L)
        val pwdPkt = basePacket(redChannel = 32, title = "新年快乐", msgTimeSec = now - 5L)
        val voicePkt = basePacket(redChannel = 65536, title = "大家发财", msgTimeSec = now - 5L)

        // 1. 关闭「普通及拼手气」，仅开「口令」与「语音」
        val onlyPwdAndVoice = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
            normalOn = false,
            passwordOn = true,
            voiceOn = true,
        )
        assertTrue(RedPacketPolicy.decide(onlyPwdAndVoice, normalPkt, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(onlyPwdAndVoice, normalPkt, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(onlyPwdAndVoice, exclusivePkt, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decideSweep(onlyPwdAndVoice, exclusivePkt, now) is RedPacketPolicy.Decision.Skip)

        val grabPwd = RedPacketPolicy.decide(onlyPwdAndVoice, pwdPkt, now) as RedPacketPolicy.Decision.Grab
        assertEquals(RedPacketPolicy.PacketKind.PASSWORD, grabPwd.kind)
        assertTrue(grabPwd.needSendPassword)
        assertEquals("新年快乐", grabPwd.passwordText)
        assertEquals("新年快乐", grabPwd.answerText)

        // 语音红包（方案 A）：受腾讯服务端 BDH 音频 ASR 强校验限制，实时改为 NotifyOnly（发通知点击直达手动抢），历史补领跳过
        val notifyVoice = RedPacketPolicy.decide(onlyPwdAndVoice, voicePkt, now) as RedPacketPolicy.Decision.NotifyOnly
        assertEquals(RedPacketPolicy.PacketKind.VOICE, notifyVoice.kind)
        assertTrue(notifyVoice.reason.contains("语音"))

        val sweepVoice = RedPacketPolicy.decideSweep(onlyPwdAndVoice, voicePkt, now) as RedPacketPolicy.Decision.Skip
        assertTrue(sweepVoice.reason.contains("语音红包"))

        // 口令通道与 msg_md5 计算与 QQ CommandHbGrabber 严格对齐
        assertTrue(RedPacketPolicy.isCommandChannel(RedPacketPolicy.CHANNEL_PASSWORD))
        assertTrue(RedPacketPolicy.isCommandChannel(RedPacketPolicy.CHANNEL_PASSWORD_LEGACY))
        assertFalse(RedPacketPolicy.isCommandChannel(RedPacketPolicy.CHANNEL_NORMAL_OR_LUCKY))
        assertFalse(RedPacketPolicy.isCommandChannel(RedPacketPolicy.CHANNEL_VOICE))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", RedPacketPolicy.md5HexLower("abc"))
        assertEquals(32, RedPacketPolicy.md5HexLower("风止于秋水，我止于你").length)

        // 语音口令为空时跳过
        assertTrue(RedPacketPolicy.decide(onlyPwdAndVoice, voicePkt.copy(title = "   "), now) is RedPacketPolicy.Decision.Skip)

        // 2. 仅开「普通及拼手气」，关闭「口令」与「语音」
        val onlyNormal = onlyPwdAndVoice.copy(normalOn = true, passwordOn = false, voiceOn = false)
        assertTrue(RedPacketPolicy.decide(onlyNormal, normalPkt, now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decide(onlyNormal, exclusivePkt, now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decide(onlyNormal, pwdPkt, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(onlyNormal, voicePkt, now) is RedPacketPolicy.Decision.Skip)
    }

    @Test
    fun keywordFilterBlocksBaitPacketsIncludingObfuscatedTextAndRespectsListOrder() {
        val now = 1_798_100_000L
        // 1. 解析、编码与预览格式
        val parsed = RedPacketPolicy.parseKeywords("挂、瓜，外挂, 卦\n外卦 外瓜|桂;开桂；测挂 钓鱼 挂")
        assertEquals(RedPacketPolicy.DEFAULT_FILTER_KEYWORDS_LIST, parsed)
        assertEquals(RedPacketPolicy.DEFAULT_FILTER_KEYWORDS, RedPacketPolicy.encodeKeywords(parsed))
        assertEquals("挂、瓜、外挂、卦、外卦、外瓜、桂、开桂、…", RedPacketPolicy.formatKeywordsPreview(parsed))
        assertEquals("未设置（不过滤）", RedPacketPolicy.formatKeywordsPreview(emptyList()))

        // 2. 直接命中、大小写忽略、插空格与零宽字符混淆均拦截
        assertEquals("外挂", RedPacketPolicy.matchBlockedKeyword("测试外挂专用", listOf("外挂")))
        assertEquals("外挂", RedPacketPolicy.matchBlockedKeyword("领了是外 挂", listOf("外挂")))
        assertEquals("开桂", RedPacketPolicy.matchBlockedKeyword("开\u200B桂死全家", listOf("开桂")))
        assertEquals("bot", RedPacketPolicy.matchBlockedKeyword("Anti-BOT Trap", listOf("bot")))
        assertNull(RedPacketPolicy.matchBlockedKeyword("恭喜发财大吉大利", parsed))

        val cfg = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.WHITELIST,
            selectedGroups = setOf("900001"),
            normalOn = true,
            passwordOn = true,
            voiceOn = true,
            keywordFilterOn = true,
            filterKeywords = parsed,
        )

        // 3. 白名单内群聊命中关键词 → 实时与补领一律跳过（覆盖普通/口令/语音）
        val baitNormal = basePacket(peerUin = "900001", redChannel = 1, title = "领的都是开桂", msgTimeSec = now - 5L)
        val baitPwd = basePacket(peerUin = "900001", redChannel = 32, title = "我是外 挂", msgTimeSec = now - 5L)
        val baitVoice = basePacket(peerUin = "900001", redChannel = 65536, title = "测挂红包", msgTimeSec = now - 5L)

        val skipNormal = RedPacketPolicy.decide(cfg, baitNormal, now) as RedPacketPolicy.Decision.Skip
        assertTrue(skipNormal.reason.contains("命中过滤关键词"))
        assertTrue(RedPacketPolicy.decideSweep(cfg, baitNormal, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(cfg, baitPwd, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(RedPacketPolicy.decide(cfg, baitVoice, now) is RedPacketPolicy.Decision.Skip)

        // 4. 不在白名单的群聊先被白名单拦截，不会误报关键词过滤日志
        val outOfWlBait = baitNormal.copy(peerUin = "999999")
        val skipWl = RedPacketPolicy.decide(cfg, outOfWlBait, now) as RedPacketPolicy.Decision.Skip
        assertTrue(skipWl.reason.contains("不在白名单内"))

        // 5. 关闭关键词过滤开关或清空词表后恢复正常放行
        assertTrue(RedPacketPolicy.decide(cfg.copy(keywordFilterOn = false), baitNormal, now) is RedPacketPolicy.Decision.Grab)
        assertTrue(RedPacketPolicy.decide(cfg.copy(filterKeywords = emptyList()), baitNormal, now) is RedPacketPolicy.Decision.Grab)
    }

    @Test
    fun notificationCopyVoiceHistoryAndNewSettingKeysWorkCorrectly() {
        val grpPkt = basePacket(
            chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
            peerUin = "900001",
            senderUin = "20002",
            redChannel = 65536,
            title = "恭喜发财",
        ).copy(peerName = "核心玩家群", senderName = "张三", msgSeq = 12345L, msgId = 987654321L)
        val grpCopy = RedPacketPolicy.formatGrabNotification(grpPkt, RedPacketPolicy.PacketKind.VOICE, 666L)
        assertEquals("领到语音红包 +6.66 元", grpCopy.title)
        assertEquals("群「核心玩家群」 · 张三：「恭喜发财」", grpCopy.content)
        assertTrue(grpCopy.bigText.contains("点击定位到原红包消息"))

        val voiceAlertCopy = RedPacketPolicy.formatVoiceAlertNotification(grpPkt)
        assertEquals("收到语音红包 · 点击去手动抢", voiceAlertCopy.title)
        assertEquals("群「核心玩家群」 · 张三：「恭喜发财」", voiceAlertCopy.content)
        assertTrue(voiceAlertCopy.bigText.contains("点击直达原消息手动抢"))

        val c2cPkt = basePacket(
            chatType = RedPacketPolicy.CHAT_TYPE_C2C,
            peerUin = "20002",
            senderUin = "20002",
            title = "喝奶茶",
        ).copy(peerName = "阿龙", senderName = "阿龙")
        val c2cCopy = RedPacketPolicy.formatGrabNotification(c2cPkt, RedPacketPolicy.PacketKind.NORMAL_OR_LUCKY, 1888L)
        assertEquals("领到红包 +18.88 元", c2cCopy.title)
        assertEquals("好友「阿龙」：「喝奶茶」", c2cCopy.content)

        // 语音红包记录编解码与展示名
        assertEquals(RedPacketRecord.KIND_VOICE, RedPacketRecord.kindCodeOf(RedPacketPolicy.PacketKind.VOICE))
        val voiceRec = RedPacketRecord(
            id = "voice_1",
            atMs = 1_798_100_000_000L,
            chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
            peerUin = "900001",
            kind = RedPacketRecord.KIND_VOICE,
            status = RedPacketRecord.STATUS_OK,
            amountFen = 666L,
        )
        assertEquals("语音红包", RedPacketRecord.parse(voiceRec.encode())?.kindLabel)

        // 新增 SettingKeys 默认值核验
        assertEquals(true, SettingKeys.RED_PACKET_NORMAL_ON.default)
        assertEquals(true, SettingKeys.RED_PACKET_PASSWORD_ON.default)
        assertEquals(false, SettingKeys.RED_PACKET_VOICE_ON.default)
        assertEquals(true, SettingKeys.RED_PACKET_KEYWORD_FILTER_ON.default)
        assertEquals(RedPacketPolicy.DEFAULT_FILTER_KEYWORDS, SettingKeys.RED_PACKET_FILTER_KEYWORDS.default)
        assertEquals(true, SettingKeys.RED_PACKET_NOTIFY_ON.default)
        assertEquals(false, SettingKeys.RED_PACKET_KEEPALIVE_ON.default)
        assertEquals(3, SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN.default)
        assertEquals(false, SettingKeys.RED_PACKET_PUSH_WAKE_ON.default)
    }

    @Test
    fun pushNotificationMatchingFiltersSelfNonQqNormalChatAndExtractsPeerHint() {
        // 1. 群聊标准推送 + 去除末尾 (N条新消息) 合并后缀
        val grp = RedPacketPolicy.matchPushNotification(
            packageName = "com.tencent.mobileqq",
            channelId = "CHANNEL_ID_OTHER",
            notificationId = 100,
            title = "Care、M、学子 (3条新消息)",
            text = "阿龙: [QQ红包]恭喜发财",
        )
        assertNotNull(grp)
        assertEquals("Care、M、学子", grp!!.peerHint)
        assertFalse(grp.isVoiceHint)

        // 2. 私聊推送
        val c2c = RedPacketPolicy.matchPushNotification(
            packageName = "com.tencent.mobileqq",
            channelId = "CHANNEL_ID_OTHER",
            notificationId = 101,
            title = "阿龙",
            text = "[QQ红包]大吉大利",
        )
        assertEquals("阿龙", c2c?.peerHint)

        // 3. 多联系人汇总通知（标题为通用「QQ」，从 bigText 行首提取发送方/群名）
        val multi = RedPacketPolicy.matchPushNotification(
            packageName = "com.tencent.mobileqq",
            channelId = "CHANNEL_ID_OTHER",
            notificationId = 102,
            title = "QQ",
            text = "2个联系人发来3条消息",
            bigText = "张三: 晚上吃啥\n核心玩家群: [语音红包]床前明月光",
        )
        assertNotNull(multi)
        assertEquals("核心玩家群", multi!!.peerHint)
        assertTrue(multi.isVoiceHint)

        // 4. 严格防回环：排除模块自己发的结果/语音通知渠道与 ID 段
        assertNull(
            RedPacketPolicy.matchPushNotification(
                packageName = "com.tencent.mobileqq",
                channelId = RedPacketPolicy.SELF_RESULT_CHANNEL_ID,
                notificationId = 999,
                title = "领到红包 +0.01 元",
                text = "[QQ红包]恭喜发财",
            ),
        )
        assertNull(
            RedPacketPolicy.matchPushNotification(
                packageName = "com.tencent.mobileqq",
                channelId = "other",
                notificationId = 24_123,
                title = "领到红包 +0.01 元",
                text = "[QQ红包]恭喜发财",
            ),
        )

        // 5. 绝不处理非 QQ 应用与普通聊天消息
        assertNull(
            RedPacketPolicy.matchPushNotification(
                packageName = "com.tencent.mm",
                channelId = "msg",
                notificationId = 1,
                title = "家族群",
                text = "[QQ红包]恭喜发财",
            ),
        )
        assertNull(
            RedPacketPolicy.matchPushNotification(
                packageName = "com.tencent.mobileqq",
                channelId = "msg",
                notificationId = 2,
                title = "阿龙",
                text = "待会要不要发红包",
            ),
        )
    }

    @Test
    fun selectPushWakePeersRespectsHintListsAndHardCap() {
        val groups = listOf(
            RedPacketTarget("1141616656", "Care、M、学子"),
            RedPacketTarget("900002", "测试大群"),
            RedPacketTarget("900003", "黑名单群"),
        )
        val recents = listOf(
            RedPacketPolicy.PushWakePeer(RedPacketPolicy.CHAT_TYPE_C2C, "754142876", "u_along", "阿龙", 200L),
            RedPacketPolicy.PushWakePeer(RedPacketPolicy.CHAT_TYPE_GROUP, "900002", "900002", "测试大群", 150L),
            RedPacketPolicy.PushWakePeer(RedPacketPolicy.CHAT_TYPE_GROUP, "1141616656", "1141616656", "Care、M、学子", 100L),
        )
        val blCfg = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
            selectedGroups = setOf("900003"),
        )

        // 1. 精确命中群名 → 只查该群（零多余包）
        val exact = RedPacketPolicy.selectPushWakePeers("Care、M、学子", blCfg, groups, recents, maxTargets = 3)
        assertEquals(listOf("1141616656"), exact.map { it.peerUin })

        // 2. 精确命中好友私聊 → 保留 NT UID
        val c2cHit = RedPacketPolicy.selectPushWakePeers("阿龙", blCfg, groups, recents, maxTargets = 3)
        assertEquals(1, c2cHit.size)
        assertEquals("754142876", c2cHit[0].peerUin)
        assertEquals("u_along", c2cHit[0].peerUid)

        // 3. 黑名单群即使标题匹配也绝不返回；无命中且锁屏隐藏详情时兜底最多 maxTargets 个且排除黑名单
        val blockedOrFallback = RedPacketPolicy.selectPushWakePeers("黑名单群", blCfg, groups, recents, maxTargets = 2)
        assertEquals(2, blockedOrFallback.size)
        assertTrue(blockedOrFallback.none { it.peerUin == "900003" })

        // 4. 白名单只允许白名单内目标
        val wlCfg = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.WHITELIST,
            selectedGroups = setOf("1141616656"),
        )
        val wlHit = RedPacketPolicy.selectPushWakePeers("", wlCfg, groups, recents, maxTargets = 3)
        assertEquals(listOf("1141616656"), wlHit.map { it.peerUin })
    }

    @Test
    fun pushWakeFreshWindowKeepAliveNotificationAndSettingKeysBounds() {
        val now = 1_798_100_000L
        val cfg = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
        )
        // 120s/240s 前发出的红包：默认 90s 实时窗口跳过，但 300s 推送唤醒窗口放行；360s 前两者都跳过
        val delayed120 = basePacket(msgTimeSec = now - 120L)
        assertTrue(RedPacketPolicy.decide(cfg, delayed120, now) is RedPacketPolicy.Decision.Skip)
        assertTrue(
            RedPacketPolicy.decide(cfg, delayed120, now, freshWindowSec = RedPacketPolicy.PUSH_WAKE_FRESH_WINDOW_SEC)
                is RedPacketPolicy.Decision.Grab,
        )
        val delayed240 = basePacket(msgTimeSec = now - 240L)
        assertTrue(
            RedPacketPolicy.decide(cfg, delayed240, now, freshWindowSec = RedPacketPolicy.PUSH_WAKE_FRESH_WINDOW_SEC)
                is RedPacketPolicy.Decision.Grab,
        )
        val old360 = basePacket(msgTimeSec = now - 360L)
        assertTrue(
            RedPacketPolicy.decide(cfg, old360, now, freshWindowSec = RedPacketPolicy.PUSH_WAKE_FRESH_WINDOW_SEC)
                is RedPacketPolicy.Decision.Skip,
        )

        // SettingKeys 间隔边界校验（1..15 分钟）
        assertNull(SettingKeys.coerce(SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN, "0"))
        assertEquals(1, SettingKeys.coerce(SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN, "1"))
        assertEquals(15, SettingKeys.coerce(SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN, "15"))
        assertNull(SettingKeys.coerce(SettingKeys.RED_PACKET_KEEPALIVE_INTERVAL_MIN, "16"))

        // 宠物托管暂停但自动抢红包保活开启时，常驻通知展示清晰的红包保活态
        val copy = io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService.formatNotification(
            autoOn = false,
            offlineStopped = false,
            state = "待命",
            healthy = false,
            hbSec = -1,
            wakeSec = -1,
            redPacketKeepAliveMin = 3,
        )
        assertEquals("Autoqqpet · 红包保活中", copy.title)
        assertTrue(copy.text.contains("3 分钟"))

        // enabled_notification_listeners 匹配纯函数（完整类名与缩写类名均识别）
        val pkg = "io.github.ascare.autoqqpet"
        val cls = "io.github.juwanhwang.autoqqpet.keepalive.RedPacketPushListenerService"
        assertTrue(
            io.github.juwanhwang.autoqqpet.keepalive.RedPacketPushListenerService.isComponentEnabledInListenerString(
                "com.foo/.Other:$pkg/$cls",
                pkg,
                cls,
            ),
        )
        assertTrue(
            io.github.juwanhwang.autoqqpet.keepalive.RedPacketPushListenerService.isComponentEnabledInListenerString(
                "com.foo/.Other:io.github.ascare.autoqqpet/.keepalive.RedPacketPushListenerService",
                pkg,
                "io.github.ascare.autoqqpet.keepalive.RedPacketPushListenerService",
            ),
        )
        assertFalse(
            io.github.juwanhwang.autoqqpet.keepalive.RedPacketPushListenerService.isComponentEnabledInListenerString(
                "com.foo/.Other",
                pkg,
                cls,
            ),
        )
    }

    @Test
    fun pushNotificationMatchingHandlesFoldedInboxLinesAndCountPrefix() {
        // 1. InboxStyle 多条折叠通知：EXTRA_TEXT 仅显示「3条新消息」，[QQ红包] 在 extraLines 里
        val inbox = RedPacketPolicy.matchPushNotification(
            packageName = "com.tencent.mobileqq",
            channelId = "CHANNEL_ID_OTHER",
            notificationId = 200,
            title = "QQ",
            text = "3条新消息",
            extraLines = listOf(
                "普通群: 吃午饭了吗",
                "[2条]测试抢包群: 张三: [QQ红包]恭喜发财",
            ),
        )
        assertNotNull(inbox)
        assertEquals("测试抢包群", inbox!!.peerHint)
        assertFalse(inbox.isVoiceHint)

        // 2. 带 [N条] 前缀的标题同样剥离干净
        val prefixed = RedPacketPolicy.matchPushNotification(
            packageName = "com.tencent.mobileqq",
            channelId = "CHANNEL_ID_OTHER",
            notificationId = 201,
            title = "[5条] 家族大群",
            text = "5条新消息",
            extraLines = listOf("表哥: [语音红包]新年快乐"),
        )
        assertNotNull(prefixed)
        assertEquals("家族大群", prefixed!!.peerHint)
        assertTrue(prefixed.isVoiceHint)
    }

    @Test
    fun redPacketLogCodecMergesDedupsClearsCapsAndFormats() {
        val e1 = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry(
            atMs = 1_700_000_001_000L,
            cat = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.CAT_WAKE,
            source = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.SRC_APP,
            text = "通知栏捕获 QQ 红包推送（测试群）",
        )
        val e2 = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry(
            atMs = 1_700_000_002_000L,
            cat = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.CAT_SKIP,
            source = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.SRC_QQ,
            text = "跳过群「测试群」：命中关键词「挂」",
        )
        val e3 = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry(
            atMs = 1_700_000_003_000L,
            cat = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.CAT_GRAB,
            source = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry.SRC_QQ,
            text = "抢到 +0.88元",
        )

        // 编解码往返 + 去重 + 最新在前排序
        val merged = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.merge(
            existing = listOf(e1, e2),
            incoming = listOf(e2, e3),
        )
        assertEquals(listOf(e3, e2, e1), merged)
        val roundTrip = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.parseList(
            io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.encodeList(merged),
        )
        assertEquals(merged, roundTrip)

        // clearedAtMs 墓碑过滤旧日志 + cap 上限截断
        val afterClear = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.merge(
            existing = merged,
            incoming = emptyList(),
            clearedAtMs = 1_700_000_002_000L,
        )
        assertEquals(listOf(e3), afterClear)

        val capped = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.merge(
            existing = merged,
            incoming = emptyList(),
            cap = 2,
        )
        assertEquals(listOf(e3, e2), capped)

        // 导出复制文案包含来源与分类标签
        val copied = io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogCodec.formatForCopy(
            merged,
            zone = java.time.ZoneOffset.UTC,
        )
        assertTrue(copied.contains("[QQ/拆包] 抢到 +0.88元"))
        assertTrue(copied.contains("[QQ/跳过] 跳过群「测试群」：命中关键词「挂」"))
        assertTrue(copied.contains("[本机/唤醒/监听] 通知栏捕获 QQ 红包推送（测试群）"))
    }

    @Test
    fun pushNotificationMatchesFullWidthChineseBrackets() {
        val fullWidth = RedPacketPolicy.matchPushNotification(
            packageName = "com.tencent.mobileqq",
            channelId = "CHANNEL_ID_OTHER",
            notificationId = 150,
            title = "测试",
            text = "张三: 【QQ红包】恭喜发财",
        )
        assertNotNull(fullWidth)
        assertEquals("测试", fullWidth!!.peerHint)
        assertFalse(fullWidth.isVoiceHint)

        val fullWidthVoice = RedPacketPolicy.matchPushNotification(
            packageName = "com.tencent.mobileqq",
            channelId = "CHANNEL_ID_OTHER",
            notificationId = 151,
            title = "测试",
            text = "张三: 【语音红包】新年快乐",
        )
        assertNotNull(fullWidthVoice)
        assertTrue(fullWidthVoice!!.isVoiceHint)
    }

    @Test
    fun delayedDeliveryAfterListenerBoundRescuesPacketAndSuppressesLateThanks() {
        val boundAt = 1_798_100_000L
        val sentAt = boundAt + 300L       // 监听已在线 5 分钟后才发出的红包
        val deliveredAt = sentAt + 125L   // 后台/息屏延迟 125s 才送达 onRecvMsg（复现真机 12:28:03 场景）
        val cfg = RedPacketPolicy.Config(
            enabled = true,
            listMode = RedPacketPolicy.ListMode.BLACKLIST,
            thanksOn = true,
            thanksText = "谢谢老板",
        )
        val delayedPkt = basePacket(msgTimeSec = sentAt)

        // 1. 未传 listenerBoundAtSec 时（冷启动场景），125s 超过 90s 仍跳过且日志带上精确秒数
        val coldSkip = RedPacketPolicy.decide(cfg, delayedPkt, deliveredAt) as RedPacketPolicy.Decision.Skip
        assertTrue("跳过日志应写明已发出秒数，实际=${coldSkip.reason}", coldSkip.reason.contains("125s"))

        // 2. 监听早已在线（sentAt >= listenerBoundAtSec）：125s 延迟在 10 分钟兜底窗口内应放行补抢
        val rescued = RedPacketPolicy.decide(
            cfg = cfg,
            pkt = delayedPkt,
            nowSec = deliveredAt,
            listenerBoundAtSec = boundAt,
            delayedWindowSec = RedPacketPolicy.delayedDeliveryWindowSec(keepAliveIntervalMin = 3),
        ) as RedPacketPolicy.Decision.Grab
        assertEquals(125L, rescued.delayedDeliverySec)

        // 3. 延迟兜底抢到的红包抑制迟到感谢文案，实时新鲜包仍正常发感谢
        val ok = RedPacketPolicy.GrabOutcome.Grabbed(amountFen = 1L)
        assertFalse(
            "延迟 125s 补抢到的红包不应迟发感谢文案",
            RedPacketPolicy.shouldSendThanks(cfg, ok, isFromSelf = false, delayedDeliverySec = rescued.delayedDeliverySec),
        )
        assertTrue(
            "实时新鲜红包应正常发感谢文案",
            RedPacketPolicy.shouldSendThanks(cfg, ok, isFromSelf = false, delayedDeliverySec = 0L),
        )

        // 4. 监听绑定前早就发出的真正历史红包仍必须严格跳过（防冷启动/切号误抢旧消息）
        val beforeBindPkt = basePacket(msgTimeSec = boundAt - 120L)
        val skipHistorical = RedPacketPolicy.decide(
            cfg = cfg,
            pkt = beforeBindPkt,
            nowSec = deliveredAt,
            listenerBoundAtSec = boundAt,
        )
        assertTrue("绑定前发出的历史红包不得放行", skipHistorical is RedPacketPolicy.Decision.Skip)

        // 5. 超过延迟兜底窗口上限（如 10 分钟）即使绑定后发出也不再补抢
        val tooOldAfterBind = basePacket(msgTimeSec = sentAt)
        val skipTooOld = RedPacketPolicy.decide(
            cfg = cfg,
            pkt = tooOldAfterBind,
            nowSec = sentAt + 601L,
            listenerBoundAtSec = boundAt,
            delayedWindowSec = RedPacketPolicy.delayedDeliveryWindowSec(keepAliveIntervalMin = 3),
        )
        assertTrue("超过 600s 延迟兜底上限应跳过", skipTooOld is RedPacketPolicy.Decision.Skip)

        // 6. 动态延迟窗口按保活间隔扩展并封顶 900s
        assertEquals(600L, RedPacketPolicy.delayedDeliveryWindowSec(3))
        assertEquals(780L, RedPacketPolicy.delayedDeliveryWindowSec(10))
        assertEquals(900L, RedPacketPolicy.delayedDeliveryWindowSec(15))
    }
}

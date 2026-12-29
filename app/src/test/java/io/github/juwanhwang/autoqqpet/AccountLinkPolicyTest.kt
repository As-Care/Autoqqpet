package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.Config
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.DailyCounters
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.PkAction
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.PkGuardAvailability
import io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.PkGuardRejectAction
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.pet.service.FriendApi
import io.github.juwanhwang.autoqqpet.pet.service.StoryApi
import io.github.juwanhwang.autoqqpet.store.ConfigBackup
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.ui.AlertActions
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.settings.Group
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 大小号联动纯逻辑策略、协议编码（0x975e_1 f5 原始串 / 0x985d_0 source=7）、备份防自指与快照契约单测。
 */
class AccountLinkPolicyTest {

    @Test
    fun startPkBodyEncodesField5AsRawStringNotSubMessage() {
        val withGuard = StoryApi.startPkBody("self_pet_b64", "20002", "opp_pet_b64", bodyguardPetId = "main_guard_pet_b64")
        val msg = ProtoBuf.parseMessage(withGuard)
        assertEquals(Proto.SCENE_PK, ProtoBuf.firstVarint(msg, 1))
        assertEquals("self_pet_b64", ProtoBuf.firstString(msg, 2))
        val opp = ProtoBuf.sub(msg, 4)
        assertEquals("opp_pet_b64", ProtoBuf.firstString(opp, 1))
        assertEquals("20002", ProtoBuf.firstString(opp, 2))
        // 红线：f5 必须是原始字符串 str(5, bodyguardPetId)，绝不能是子消息
        val f5Raw = ProtoBuf.firstBytes(msg, 5)
        assertEquals("main_guard_pet_b64", String(f5Raw, Charsets.UTF_8))
        assertEquals("main_guard_pet_b64", ProtoBuf.firstString(msg, 5))
        assertEquals("PK", String(ProtoBuf.firstBytes(msg, 6), Charsets.UTF_8))
        assertEquals(Proto.PK_SUB_EVENT, ProtoBuf.firstVarint(msg, 7))
        assertEquals(Proto.OUTDOOR_V, ProtoBuf.firstVarint(msg, 100))

        // 无保镖时不写 f5
        val solo = StoryApi.startPkBody("self_pet_b64", "20002", "opp_pet_b64")
        val soloMsg = ProtoBuf.parseMessage(solo)
        assertFalse(soloMsg.containsKey(5))
    }

    @Test
    fun pkGuardSource7ParsesStatusFeeLeftTsAndHirerUin() {
        assertEquals(7, FriendApi.SOURCE_PK_GUARD)
        val body = pb {
            msg(1) {
                msg(1) { str(1, "大号宠物"); str(5, "88888"); str(8, "main_pet_1") }
                msg(2) { num(1, 88888); str(2, "大号昵称") }
                str(7, "今日被雇佣次数已达上限")
                msg(14) { num(4, 15000) }
                num(15, 250)
                num(17, 3600)
                str(22, "10001")
            }
            num(3, 0)
        }
        val page = Parsers.pkPage(body)
        assertEquals(1, page.items.size)
        val item = page.items.single()
        assertEquals("88888", item.uin)
        assertEquals("main_pet_1", item.petId)
        assertEquals("今日被雇佣次数已达上限", item.statusDesc)
        assertEquals(250L, item.pkGuardHireGold)
        assertEquals(3600L, item.pkGuardLeftTs)
        assertEquals("10001", item.pkGuardHirerUin)
    }

    @Test
    fun evaluatePkGuardAvailabilityCoversContractReuseBusyCapAndGold() {
        // 1. 已被自己聘用（f17>0 且 f22==selfUin）→ 免费复用
        val reuse = AccountLinkPolicy.evaluatePkGuardAvailability(
            statusDesc = "已被雇佣", pkGuardHireGold = 250L, pkGuardLeftTs = 1200L,
            pkGuardHirerUin = "10001", selfUin = "10001", currentGold = 0,
        )
        assertEquals(PkGuardAvailability.Available(hireGold = 0L, alreadyContracted = true), reuse)

        // 2. 正被他人聘用（f17>0 且 f22!=selfUin）→ Busy
        val hiredByOther = AccountLinkPolicy.evaluatePkGuardAvailability(
            statusDesc = "", pkGuardHireGold = 250L, pkGuardLeftTs = 600L,
            pkGuardHirerUin = "99999", selfUin = "10001", currentGold = 5000,
        )
        assertTrue(hiredByOther is PkGuardAvailability.Busy)

        // 3. f7 提示达上限 → CappedToday
        val capped = AccountLinkPolicy.evaluatePkGuardAvailability(
            statusDesc = "对方今日被雇佣保镖次数已达上限", pkGuardHireGold = 250L, pkGuardLeftTs = 0L,
            pkGuardHirerUin = "", selfUin = "10001", currentGold = 5000,
        )
        assertTrue(capped is PkGuardAvailability.CappedToday)

        // 4. 金币不足 → InsufficientGold
        val poor = AccountLinkPolicy.evaluatePkGuardAvailability(
            statusDesc = "", pkGuardHireGold = 250L, pkGuardLeftTs = 0L,
            pkGuardHirerUin = "", selfUin = "10001", currentGold = 120,
        )
        assertEquals(PkGuardAvailability.InsufficientGold(250L, 120), poor)

        // 5. 正常可雇
        val ok = AccountLinkPolicy.evaluatePkGuardAvailability(
            statusDesc = "", pkGuardHireGold = 250L, pkGuardLeftTs = 0L,
            pkGuardHirerUin = "", selfUin = "10001", currentGold = 1000,
        )
        assertEquals(PkGuardAvailability.Available(hireGold = 250L, alreadyContracted = false), ok)
    }

    @Test
    fun classifyPkGuardRejectHandlesBusinessErrorRange135030To135099() {
        assertEquals(PkGuardRejectAction.CAPPED_TODAY, AccountLinkPolicy.classifyPkGuardReject(135030, "保镖不可用"))
        assertEquals(PkGuardRejectAction.CAPPED_TODAY, AccountLinkPolicy.classifyPkGuardReject(135099, "已达上限"))
        assertEquals(PkGuardRejectAction.INSUFFICIENT_GOLD, AccountLinkPolicy.classifyPkGuardReject(135040, "金币不足"))
        assertEquals(PkGuardRejectAction.BUSY_RETRY, AccountLinkPolicy.classifyPkGuardReject(135045, "对方宠物正在忙，稍后再试"))
    }

    @Test
    fun pkSchedulerPrioritizesHirePkAndPreventsLosePkDeadlock() {
        val cfg = Config(
            enabled = true,
            mainUin = "88888",
            pkHireOn = true,
            pkHireTarget = 5,
            pkLoseOn = true,
            pkLoseTarget = 3,
            pkLoseTiming = AccountLinkPolicy.LOSE_TIMING_AFTER_REWARD,
        )
        // 小号关闭普通 PK，仅开启雇大号 5 次 PK + 输 3 次给大号
        val phase1 = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 0, pkHireDone = 0),
            normalPkOn = false, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertEquals(PkAction.HireMainPk("88888", 5), phase1)

        // 防死锁阈值：没开普通 PK 时自动下调为 5；打完 5 次雇大号 PK 立刻触发送 3 败！
        assertEquals(5, AccountLinkPolicy.pkLoseRewardThreshold(cfg, normalPkOn = false, normalPkMax = 10))
        val phase3 = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 5, pkHireDone = 5, pkLoseLosses = 0),
            normalPkOn = false, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertEquals(PkAction.LoseToMainPk("88888", 3), phase3)

        // 开启普通 PK（上限 10）时严格等满 10 次收益 PK 后才送败
        assertEquals(10, AccountLinkPolicy.pkLoseRewardThreshold(cfg, normalPkOn = true, normalPkMax = 10))
        val waitingReward = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 5, pkHireDone = 5, pkLoseLosses = 0),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertTrue(waitingReward is PkAction.None)

        val after10 = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 10, pkHireDone = 5, pkLoseLosses = 1),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertEquals(PkAction.LoseToMainPk("88888", 2), after10)

        // anytime 模式：雇完 5 次保镖立即送败（哪怕普通 PK 开着）
        val anytimeCfg = cfg.copy(pkLoseTiming = AccountLinkPolicy.LOSE_TIMING_ANYTIME)
        val anytimeAction = AccountLinkPolicy.decidePkAction(
            config = anytimeCfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 5, pkHireDone = 5, pkLoseLosses = 0),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertEquals(PkAction.LoseToMainPk("88888", 3), anytimeAction)
    }

    @Test
    fun loseCircuitBreakerSelfRefAndWorkBackoffAndRankSuspend() {
        val cfg = Config(enabled = true, mainUin = "88888", pkHireOn = false, pkLoseOn = true, pkLoseTarget = 3)
        // 连赢 3 次触发熔断
        val winStreakBreak = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkLoseLosses = 0, pkLoseAttempts = 3, pkLoseWinStreak = 3),
            normalPkOn = false, normalPkMax = 0, stamina = 80, clean = 80,
        )
        assertTrue(winStreakBreak is PkAction.CircuitBroken)

        // 总尝试达上限 max(3*2+2, 8) = 8 触发熔断
        assertEquals(8, AccountLinkPolicy.maxLoseAttempts(3))
        val attemptsBreak = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkLoseLosses = 1, pkLoseAttempts = 8, pkLoseWinStreak = 0),
            normalPkOn = false, normalPkMax = 0, stamina = 80, clean = 80,
        )
        assertTrue(attemptsBreak is PkAction.CircuitBroken)

        // 自指防呆
        assertTrue(cfg.isSelfReferencing("88888"))
        assertFalse(cfg.hasValidMain("88888"))
        assertEquals(
            PkAction.SelfRefBlocked("88888"),
            AccountLinkPolicy.decidePkAction(cfg, "88888", DailyCounters(), false, 0, 80, 80),
        )

        // 阶梯退避 2m → 3m → 5m
        assertEquals(2 * 60_000L, AccountLinkPolicy.workBusyBackoffMs(1))
        assertEquals(3 * 60_000L, AccountLinkPolicy.workBusyBackoffMs(2))
        assertEquals(5 * 60_000L, AccountLinkPolicy.workBusyBackoffMs(3))
        assertEquals(5 * 60_000L, AccountLinkPolicy.workBusyBackoffMs(10))

        // 冲榜模式自动挂起强约束雇大号打工
        val workCfg = Config(enabled = true, mainUin = "88888", workHireOn = true)
        assertTrue(workCfg.effectiveWorkHireOn(rankMode = false, selfUin = "10001"))
        assertFalse(workCfg.effectiveWorkHireOn(rankMode = true, selfUin = "10001"))
    }

    @Test
    fun configBackupSanitizeClearsSelfReferencingMainOnImport() {
        val raw = ConfigBackup.exportJsonFromRaw(
            JSONObject()
                .put(SettingKeys.LINK_ON.key, true)
                .put(SettingKeys.LINK_MAIN_UIN.key, "88888")
                .put(SettingKeys.LINK_MAIN_NAME.key, "我的大号")
                .put(SettingKeys.LINK_PARTNER_UINS.key, "88888,20001"),
        )
        val parsed = ConfigBackup.parse(raw).getOrThrow()

        // 导入到小号 10001：无冲突，保持原样
        val (forAlt, clearedAlt) = ConfigBackup.sanitizeForSelf(parsed, "10001")
        assertFalse(clearedAlt)
        assertEquals("88888", forAlt.settings[SettingKeys.LINK_MAIN_UIN.key])

        // 误导入到大号 88888 本人：清空 link_main_uin/link_main_name 并剔除伙伴表中的自己（保留另一伙伴 20001）
        val (forMain, clearedMain) = ConfigBackup.sanitizeForSelf(parsed, "88888")
        assertTrue(clearedMain)
        assertEquals("", forMain.settings[SettingKeys.LINK_MAIN_UIN.key])
        assertEquals("", forMain.settings[SettingKeys.LINK_MAIN_NAME.key])
        assertEquals("20001", forMain.settings[SettingKeys.LINK_PARTNER_UINS.key])
        assertEquals(true, forMain.settings[SettingKeys.LINK_ON.key])

        // 无其他伙伴时同步关闭 link_on
        val soloRaw = ConfigBackup.exportJsonFromRaw(
            JSONObject()
                .put(SettingKeys.LINK_ON.key, true)
                .put(SettingKeys.LINK_MAIN_UIN.key, "88888")
                .put(SettingKeys.LINK_MAIN_NAME.key, "大号"),
        )
        val (sanitizedSolo, clearedSolo) = ConfigBackup.sanitizeForSelf(ConfigBackup.parse(soloRaw).getOrThrow(), "88888")
        assertTrue(clearedSolo)
        assertEquals(false, sanitizedSolo.settings[SettingKeys.LINK_ON.key])
    }

    @Test
    fun alertsAreInfoOnlyAndLinkSnapshotParsesCleanly() {
        val alerts = Alerts()
        alerts.set(Alerts.LINK_WAIT, "大号今日被雇达上限", Alerts.Level.INFO)
        alerts.set(Alerts.LINK_WARN, "自指熔断", Alerts.Level.INFO)
        // 红线：绝不进入 ACTION 级系统推送通知
        assertNull(alerts.legacyText())
        assertEquals(Group.ACCOUNT_LINK, AlertActions.forId(Alerts.LINK_WAIT).first().group)
        assertEquals(Group.ACCOUNT_LINK, AlertActions.forId(Alerts.LINK_WARN).first().group)
        assertTrue(AlertActions.hasDismiss(AlertActions.forId(Alerts.LINK_WAIT)))

        val cfg = RunnerConfig(
            linkOn = true, linkMainUin = "88888", linkMainName = "主号",
            linkPkHireOn = true, linkPkHireTarget = 5,
            linkWorkHireOn = true, linkWorkWaitPolicy = "other_task",
            linkPkLoseOn = true, linkPkLoseTarget = 3,
            linkPartnerUins = "10001,10002", linkPartnerRecallMode = "none",
        )
        val snapJson = JSONObject()
            .put("v", 2)
            .put("at", 1_700_000_000_000L)
            .put("link", io.github.juwanhwang.autoqqpet.hook.StatusSnapshot.buildLinkJson(cfg, null, "10001"))
            .toString()
        val parsed = FullSnapshot.parse(snapJson)
        val link = parsed?.link
        assertNotNull(link)
        assertEquals("88888", link!!.mainUin)
        assertEquals("主号", link.mainName)
        assertEquals("other_task", link.workWaitPolicy)
        assertEquals(2, link.partnerCount)
        assertEquals("none", link.partnerRecallMode)
        assertFalse(link.selfRef)
    }

    @Test
    fun settingKeysLinkBoundsAreCoercedCorrectly() {
        assertEquals(5, SettingKeys.LINK_PK_HIRE_TARGET.default)
        assertNull(SettingKeys.coerce(SettingKeys.LINK_PK_HIRE_TARGET, "0"))
        assertEquals(20, SettingKeys.coerce(SettingKeys.LINK_PK_HIRE_TARGET, "20"))
        assertNull(SettingKeys.coerce(SettingKeys.LINK_PK_HIRE_TARGET, "21"))

        assertEquals(3, SettingKeys.LINK_PK_LOSE_TARGET.default)
        assertNull(SettingKeys.coerce(SettingKeys.LINK_PK_LOSE_TARGET, "0"))
        assertEquals(10, SettingKeys.coerce(SettingKeys.LINK_PK_LOSE_TARGET, "10"))
        assertNull(SettingKeys.coerce(SettingKeys.LINK_PK_LOSE_TARGET, "11"))

        assertEquals("wait", SettingKeys.coerce(SettingKeys.LINK_WORK_WAIT_POLICY, "wait"))
        assertEquals("other_task", SettingKeys.coerce(SettingKeys.LINK_WORK_WAIT_POLICY, "other_task"))
        assertNull(SettingKeys.coerce(SettingKeys.LINK_WORK_WAIT_POLICY, "solo"))

        assertEquals("best_split", SettingKeys.coerce(SettingKeys.LINK_PARTNER_RECALL_MODE, "best_split"))
        assertEquals("none", SettingKeys.coerce(SettingKeys.LINK_PARTNER_RECALL_MODE, "none"))
        assertEquals("follow", SettingKeys.coerce(SettingKeys.LINK_PARTNER_RECALL_MODE, "follow"))
        assertNull(SettingKeys.coerce(SettingKeys.LINK_PARTNER_RECALL_MODE, "immediate"))
        assertEquals(true, SettingKeys.LINK_WORK_CAP_FALLBACK.default)
        assertEquals(false, SettingKeys.coerce(SettingKeys.LINK_WORK_CAP_FALLBACK, "false"))
        assertEquals(true, SettingKeys.coerce(SettingKeys.LINK_WORK_CAP_FALLBACK, "true"))
    }

    @Test
    fun durationAndCountCapDetectionAndPerMainCappedIsolationWork() {
        // FriendStatus 同时识别次数上限与时间/时长上限，且不误判普通忙碌
        val countCap = io.github.juwanhwang.autoqqpet.pet.FriendStatus(20, listOf("对方宠物今天被雇佣次数已达上限"))
        assertTrue(countCap.hireCapReached)
        assertFalse(countCap.hireable)

        val timeCap = io.github.juwanhwang.autoqqpet.pet.FriendStatus(20, listOf("对方宠物今日被雇时间已达上限"))
        assertTrue(timeCap.hireCapReached)
        assertFalse(timeCap.hireable)

        val durFull = io.github.juwanhwang.autoqqpet.pet.FriendStatus(20, listOf("今日被雇时长已满"))
        assertTrue(durFull.hireCapReached)
        assertFalse(durFull.hireable)

        val normalBusy = io.github.juwanhwang.autoqqpet.pet.FriendStatus(20, listOf("宠物正在写作业呢，稍后再来吧"))
        assertFalse(normalBusy.hireCapReached)
        assertTrue(normalBusy.busy)
        assertFalse(normalBusy.hireable)

        // isWorkMainCappedReject 识别时间/时长/次数/明日上限文案
        assertTrue(AccountLinkPolicy.isWorkMainCappedReject("对方今日被雇时间已达上限"))
        assertTrue(AccountLinkPolicy.isWorkMainCappedReject("对方被雇时长已满"))
        assertTrue(AccountLinkPolicy.isWorkMainCappedReject("今日不能再被雇佣，明天再来"))
        assertFalse(AccountLinkPolicy.isWorkMainCappedReject("对方宠物正在打工中"))

        // 按大号 UIN 隔离上限标记
        assertTrue(AccountLinkPolicy.isMainCappedToday("88888", "88888", legacyCappedFlag = false))
        assertFalse(AccountLinkPolicy.isMainCappedToday("99999", "88888", legacyCappedFlag = true))
        assertTrue(AccountLinkPolicy.isMainCappedToday("88888", "", legacyCappedFlag = true))
        assertFalse(AccountLinkPolicy.isMainCappedToday("88888", "", legacyCappedFlag = false))
    }

    @Test
    fun cycleRehireFiveContractsThenSixReuseMatchesThenCancelThenThreeLosses() {
        val cfg = AccountLinkPolicy.Config(
            enabled = true,
            mainUin = "88888",
            pkHireOn = true,
            pkHireTarget = 5,
            pkCycleRehireOn = true,
            pkFillTenOn = true,
            pkLoseOn = true,
            pkLoseTarget = 3,
            pkLoseTiming = AccountLinkPolicy.LOSE_TIMING_AFTER_REWARD,
        )

        // 1. 第 1~4 次雇佣：每次要求新付费合约 + 打完立刻取消雇佣
        for (i in 0 until 4) {
            val act = AccountLinkPolicy.decidePkAction(
                config = cfg, selfUin = "10001",
                counters = DailyCounters(pkTotalToday = i, pkHireDone = i, pkHireContracts = i),
                normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
            )
            assertTrue("第 ${i + 1} 次应派发 HireMainPk，实际=$act", act is AccountLinkPolicy.PkAction.HireMainPk)
            act as AccountLinkPolicy.PkAction.HireMainPk
            assertTrue("第 ${i + 1} 次必须新付费建约", act.requireFreshContract)
            assertTrue("第 ${i + 1} 次打完必须立刻取消雇佣", act.cancelAfterMatch)
            assertFalse(act.reuseFinalContract)
        }

        // 2. 中途若残留未取消合约（例如上次解雇网络失败），下轮优先补取消
        val recoverCancel = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 2, pkHireDone = 2, pkHireContracts = 2, pkGuardNeedCancel = true),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertTrue("残留合约应先 CancelMainPkGuard", recoverCancel is AccountLinkPolicy.PkAction.CancelMainPkGuard)

        // 3. 第 5 次付费雇佣（第 5 场 PK）：新付费建约，但不取消（留着免费打第 6~10 场）
        val contract5 = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 4, pkHireDone = 4, pkHireContracts = 4),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        ) as AccountLinkPolicy.PkAction.HireMainPk
        assertTrue(contract5.requireFreshContract)
        assertFalse("第 5 次雇佣打完第 5 场暂不取消", contract5.cancelAfterMatch)
        assertFalse(contract5.reuseFinalContract)

        // 4. 第 6~9 场（免费复用第 5 次合约）：不取消、不要求新合约
        for (total in 5..8) {
            val reuse = AccountLinkPolicy.decidePkAction(
                config = cfg, selfUin = "10001",
                counters = DailyCounters(pkTotalToday = total, pkHireDone = total, pkHireContracts = 5, pkGuardNeedCancel = true),
                normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
            ) as AccountLinkPolicy.PkAction.HireMainPk
            assertFalse(reuse.requireFreshContract)
            assertTrue(reuse.reuseFinalContract)
            assertFalse("第 ${total + 1} 场尚未满 10 场，暂不取消", reuse.cancelAfterMatch)
        }

        // 5. 第 10 场（第 5 次合约的第 6 场）：打完立刻取消雇佣！
        val match10 = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 9, pkHireDone = 9, pkHireContracts = 5, pkGuardNeedCancel = true),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        ) as AccountLinkPolicy.PkAction.HireMainPk
        assertTrue(match10.reuseFinalContract)
        assertTrue("第 10 场打完必须立刻取消雇佣", match10.cancelAfterMatch)

        // 6. 满 10 场若尚未取消，送败前必先 CancelMainPkGuard
        val cancelBeforeLose = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 10, pkHireDone = 10, pkHireContracts = 5, pkGuardNeedCancel = true),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertTrue(cancelBeforeLose is AccountLinkPolicy.PkAction.CancelMainPkGuard)

        // 7. 取消完毕后，立刻进入阶段 3 给大号送 3 场败绩
        val losePhase = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001",
            counters = DailyCounters(pkTotalToday = 10, pkHireDone = 10, pkHireContracts = 5, pkGuardNeedCancel = false),
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80, nowMs = 1_000_000L,
        )
        assertTrue("解雇完毕后应立即送败给大号，实际=$losePhase", losePhase is AccountLinkPolicy.PkAction.LoseToMainPk)
        assertEquals(3, (losePhase as AccountLinkPolicy.PkAction.LoseToMainPk).remainingLosses)
    }

    @Test
    fun cycleRehireGoldShortageWaitsDuringDayAndReleasesLoseLateEvening() {
        val cfg = AccountLinkPolicy.Config(
            enabled = true,
            mainUin = "88888",
            pkHireOn = true,
            pkHireTarget = 5,
            pkCycleRehireOn = true,
            pkFillTenOn = true,
            pkLoseOn = true,
            pkLoseTarget = 3,
            pkLoseTiming = AccountLinkPolicy.LOSE_TIMING_AFTER_REWARD,
        )
        val counters = DailyCounters(pkTotalToday = 2, pkHireDone = 2, pkHireContracts = 2)

        // 白天（14:00）金币不足退避中：暂缓普通 PK 等打工攒够金币，不提前送败消耗收益名额
        val dayWait = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001", counters = counters,
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80,
            nowMs = 1_000_000L, pkGoldBackoffUntilMs = 1_300_000L,
            localHour = 14, localMinute = 0,
        )
        assertTrue("白天缺金币应暂缓等打工攒钱，实际=$dayWait", dayWait is AccountLinkPolicy.PkAction.DeferNormalPk)

        // 晚间 22:30 后仍缺金币：兜底放行送败 3 场，确保大号每日 3 胜绝不落空
        val lateFallback = AccountLinkPolicy.decidePkAction(
            config = cfg, selfUin = "10001", counters = counters,
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80,
            nowMs = 1_000_000L, pkGoldBackoffUntilMs = 1_300_000L,
            localHour = 22, localMinute = 35,
        )
        assertTrue("晚间 22:30 仍缺金币应兜底送败，实际=$lateFallback", lateFallback is AccountLinkPolicy.PkAction.LoseToMainPk)

        // 若设为随时送败（anytime）：白天缺金币期间也直接送败不阻塞
        val anytimeLose = AccountLinkPolicy.decidePkAction(
            config = cfg.copy(pkLoseTiming = AccountLinkPolicy.LOSE_TIMING_ANYTIME),
            selfUin = "10001", counters = counters,
            normalPkOn = true, normalPkMax = 10, stamina = 80, clean = 80,
            nowMs = 1_000_000L, pkGoldBackoffUntilMs = 1_300_000L,
            localHour = 14, localMinute = 0,
        )
        assertTrue("anytime 模式下缺金币不阻塞送败，实际=$anytimeLose", anytimeLose is AccountLinkPolicy.PkAction.LoseToMainPk)

        // 设置项默认值与边界校验
        assertEquals(false, SettingKeys.LINK_PK_CYCLE_REHIRE_ON.default)
        assertEquals(true, SettingKeys.LINK_PK_FILL_TEN_ON.default)
    }

    @Test
    fun roleSeparationIsolatesMainAndAltRuntimeAndLegacyAutoInference() {
        // 1. 界面角色解析：显式优先，留空时按存量字段推断，均空则待选
        assertEquals(AccountLinkPolicy.ROLE_AUTO, AccountLinkPolicy.resolveUiRole("", "", ""))
        assertEquals(AccountLinkPolicy.ROLE_ALT, AccountLinkPolicy.resolveUiRole("", "88888", ""))
        assertEquals(AccountLinkPolicy.ROLE_MAIN, AccountLinkPolicy.resolveUiRole("", "", "10001,10002"))
        assertEquals(AccountLinkPolicy.ROLE_MAIN, AccountLinkPolicy.resolveUiRole("main", "88888", ""))
        assertEquals(AccountLinkPolicy.ROLE_ALT, AccountLinkPolicy.resolveUiRole("alt", "", "10001"))

        // 2. 大号配置（ROLE_MAIN）：即使残留了 mainUin（甚至等于自己），也绝不触发小号雇佣/送败/自指告警
        val mainCfg = Config(
            enabled = true,
            role = AccountLinkPolicy.ROLE_MAIN,
            mainUin = "88888",
            pkHireOn = true,
            workHireOn = true,
            pkLoseOn = true,
            partnerUinsCsv = "10001,10002,88888",
            partnerRecallMode = AccountLinkPolicy.PARTNER_RECALL_BEST_SPLIT,
        )
        assertFalse(mainCfg.isSelfReferencing("88888"))
        assertFalse(mainCfg.hasValidMain("88888"))
        assertFalse(mainCfg.hasValidMain("10001"))
        assertFalse(mainCfg.effectiveWorkHireOn(rankMode = false, selfUin = "10001"))
        assertFalse(mainCfg.effectivePkHireOn("10001"))
        assertFalse(mainCfg.effectivePkLoseOn("10001"))
        assertEquals(setOf("10001", "10002"), mainCfg.trustedPartnerUins("88888"))
        assertEquals(setOf("10001", "10002"), mainCfg.protectedPkUins("88888"))
        val mainPkAct = AccountLinkPolicy.decidePkAction(mainCfg, "88888", DailyCounters(), true, 10, 80, 80)
        assertTrue("大号角色下不应执行小号联动 PK，实际=$mainPkAct", mainPkAct is PkAction.None)

        val mainRunnerCfg = RunnerConfig(
            linkOn = true,
            linkRole = AccountLinkPolicy.ROLE_MAIN,
            linkMainUin = "88888",
            linkWorkHireOn = true,
            linkPartnerUins = "10001",
        )
        assertFalse("大号角色下 RunnerConfig.effectiveLinkWorkHireOn 必须为 false", mainRunnerCfg.effectiveLinkWorkHireOn)
        val mainSnap = FullSnapshot.parse(
            JSONObject()
                .put("v", 2)
                .put("at", 1_700_000_000_000L)
                .put("link", io.github.juwanhwang.autoqqpet.hook.StatusSnapshot.buildLinkJson(mainRunnerCfg, null, "88888"))
                .toString(),
        )?.link
        assertNotNull(mainSnap)
        assertEquals(AccountLinkPolicy.ROLE_MAIN, mainSnap!!.role)
        assertEquals("", mainSnap.mainUin)
        assertFalse(mainSnap.pkHireOn)
        assertFalse(mainSnap.workHireOn)
        assertFalse(mainSnap.pkLoseOn)
        assertEquals(1, mainSnap.partnerCount)

        // 3. 小号配置（ROLE_ALT）：仅目标大号生效，残留的 partnerUins 不混入信任集合
        val altCfg = Config(
            enabled = true,
            role = AccountLinkPolicy.ROLE_ALT,
            mainUin = "88888",
            pkHireOn = true,
            workHireOn = true,
            pkLoseOn = true,
            partnerUinsCsv = "20001,20002",
        )
        assertTrue(altCfg.hasValidMain("10001"))
        assertTrue(altCfg.effectiveWorkHireOn(rankMode = false, selfUin = "10001"))
        assertTrue(altCfg.effectivePkHireOn("10001"))
        assertTrue(altCfg.effectivePkLoseOn("10001"))
        assertEquals(setOf("88888"), altCfg.trustedPartnerUins("10001"))
        assertEquals(setOf("88888"), altCfg.protectedPkUins("10001"))

        // 4. SettingKeys.LINK_ROLE 合法值校验与备份防自指清洗联动
        assertEquals("", SettingKeys.coerce(SettingKeys.LINK_ROLE, ""))
        assertEquals("main", SettingKeys.coerce(SettingKeys.LINK_ROLE, "main"))
        assertEquals("alt", SettingKeys.coerce(SettingKeys.LINK_ROLE, "alt"))
        assertNull(SettingKeys.coerce(SettingKeys.LINK_ROLE, "invalid"))

        val altBackupWithPartner = ConfigBackup.exportJsonFromRaw(
            JSONObject()
                .put(SettingKeys.LINK_ON.key, true)
                .put(SettingKeys.LINK_ROLE.key, AccountLinkPolicy.ROLE_ALT)
                .put(SettingKeys.LINK_MAIN_UIN.key, "88888")
                .put(SettingKeys.LINK_PARTNER_UINS.key, "10001"),
        )
        val (sanitizedToMain, cleared) = ConfigBackup.sanitizeForSelf(ConfigBackup.parse(altBackupWithPartner).getOrThrow(), "88888")
        assertTrue(cleared)
        assertEquals(AccountLinkPolicy.ROLE_MAIN, sanitizedToMain.settings[SettingKeys.LINK_ROLE.key])
        assertEquals(true, sanitizedToMain.settings[SettingKeys.LINK_ON.key])
    }
}

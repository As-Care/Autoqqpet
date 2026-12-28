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
    }
}

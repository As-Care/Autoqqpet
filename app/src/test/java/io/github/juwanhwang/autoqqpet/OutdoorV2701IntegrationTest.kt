package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.HourglassPolicy
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.optimizer.WorkOfferPolicy
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.V2701HourglassStock
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.pet.service.ItemFamily
import io.github.juwanhwang.autoqqpet.pet.service.StoryApi
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.Route
import io.github.juwanhwang.autoqqpet.ui.components.DialogSpec
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.screens.acceleratedBadgeText
import io.github.juwanhwang.autoqqpet.ui.screens.formatV2701Summary
import io.github.juwanhwang.autoqqpet.ui.settings.NumberSetting
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsEnv
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import io.github.juwanhwang.autoqqpet.ui.settings.Toggle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 阶段 B v2701 宿主接入与 UI 集成单测：
 * 1. `AutoRunner.resolveSettleDuration` 加速沙漏免早退误判 + 真手动召回仍正确拦截；
 * 2. `Parsers` 兼容 `_10_` 出门记录、`storyStatus` f7/f30/f101.f1、`storyBagItems` 隔离沙漏与 `storyHourglasses`/`storyProgressTiming`；
 * 3. `StoryApi` v2701 状态/进度/结算/召回请求体分流；
 * 4. `AutoRunner.shouldWatchSettleAd` 结算广告分流与冲榜屏蔽；
 * 5. `DailyStore` 加速挂起同步与计数 + `RunnerConfig.fromPrefs` 15 键往返；
 * 6. `SettingKeys` / `SettingsRegistry` 15 项联动显隐、`confirmOn` 与 `hh` 拼音安全；
 * 7. `StatusSnapshot` / `FullSnapshot` / 首页加速标签 / 诊断页 v2701 卡片兼容新旧快照。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OutdoorV2701IntegrationTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        ctx.getSharedPreferences(DailyStore.LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("v2701_test_settings", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun resolveSettleDurationExemptsHourglassAccelerationAndPreservesManualEarlyRecall() {
        val startMs = 1_798_000_000_000L
        val nominalSec = 2_700L // 45 分钟打工

        // 1) 模块自动用沙漏扣减 2400s（剩余 300s 跑完），pendEndMs 已更新 → 不误判早退
        val moduleAccel = AutoRunner.resolveSettleDuration(
            nominalSec = nominalSec,
            pendEndMs = startMs + 300_000L,
            startMs = startMs,
            nowMs = startMs + 300_000L,
            isPending = true,
            deductedSec = 2_400L,
        )
        assertEquals(nominalSec, moduleAccel.actualSec)
        assertFalse(moduleAccel.earlyEnd)
        assertFalse(moduleAccel.abortedEarly)

        // 2) 用户在 QQ 里手动吃沙漏扣减 2400s（pendEndMs 仍是旧的 +45m，但 status 带回 deductedSec=2400）→ 同样豁免早退！
        val manualHourglass = AutoRunner.resolveSettleDuration(
            nominalSec = nominalSec,
            pendEndMs = startMs + 2_700_000L,
            startMs = startMs,
            nowMs = startMs + 295_000L,
            isPending = true,
            deductedSec = 2_400L,
        )
        assertEquals(nominalSec, manualHourglass.actualSec)
        assertFalse(manualHourglass.earlyEnd)
        assertFalse(manualHourglass.abortedEarly)

        // 3) 仅微加速 60s 但在 2 分钟就被手动召回的 4h 打工 → 仍正确判为提前召回
        val recalledAfterTinyAccel = AutoRunner.resolveSettleDuration(
            nominalSec = 14_400L,
            pendEndMs = startMs + 14_340_000L,
            startMs = startMs,
            nowMs = startMs + 120_000L,
            isPending = true,
            deductedSec = 60L,
        )
        assertTrue(recalledAfterTinyAccel.earlyEnd)
        assertTrue(recalledAfterTinyAccel.abortedEarly)
        assertEquals(120L, recalledAfterTinyAccel.actualSec)

        // 4) 无加速的真实手动召回（45 分钟打工跑了 3 分钟召回）→ 仍保持 abortedEarly = true
        val trueManualRecall = AutoRunner.resolveSettleDuration(
            nominalSec = nominalSec,
            pendEndMs = startMs + 2_700_000L,
            startMs = startMs,
            nowMs = startMs + 180_000L,
            isPending = true,
            deductedSec = 0L,
        )
        assertTrue(trueManualRecall.earlyEnd)
        assertTrue(trueManualRecall.abortedEarly)
        assertEquals(180L, trueManualRecall.actualSec)
    }

    @Test
    fun parsersSupportV2701HistoryStatusAndIsolateHourglassesFromBoostItems() {
        // 1) STORY_ID 正则兼容 6100_10_<uuid> 与 6400_10_<uuid>
        val histBody = pb {
            msg(1) {
                str(1, "6100_10_24d16f14-3d02-4ff0-811e-b04bbc11e472")
                str(3, "基础跨栏")
                num(4, 1)
                num(8, 4)
            }
            msg(1) {
                str(1, "6400_10_216b9146-f46f-439a-9bea-2016cd57d36e")
                str(3, "占卜失物下落")
                num(4, 1)
                num(8, 4)
            }
        }
        val page = Parsers.outingHistory(histBody)
        assertEquals(2, page.records.size)
        assertEquals("6100_10_24d16f14-3d02-4ff0-811e-b04bbc11e472", page.records[0].storyId)
        assertEquals("6400_10_216b9146-f46f-439a-9bea-2016cd57d36e", page.records[1].storyId)

        // 2) storyStatus 读取 f7(deductedSeconds)、f30(outdoorVersion)、f101.f1(serverVersion)
        val statusBody = pb {
            msg(1) {
                num(1, 51)
                num(2, 1500)
                num(3, 2700)
                num(4, 1_798_000_000L)
                num(7, 600L)
                num(30, 4L)
            }
            str(2, "6400_10_216b9146-f46f-439a-9bea-2016cd57d36e")
            msg(101) { num(1, 4L) }
        }
        val st = Parsers.storyStatus(statusBody)
        assertEquals(600L, st.deductedSeconds)
        assertEquals(4, st.outdoorVersion)
        assertEquals(4, st.serverVersion)
        assertTrue(st.isV2701)

        // 3) 0x975f_1 storyBagItems 默认严格排除沙漏，storyHourglasses 动态识别且排除隐藏项
        val progBody = pb {
            msg(16) {
                // 普通打工加成道具：元气美式
                msg(2) {
                    msg(1) { num(1, 2); msg(8) { msg(2) { num(5, 3) } }; str(7, "元气美式") }
                    num(2, 1)
                    num(7, 357)
                }
            }
            msg(16) {
                // 真实沙漏（未知 ID，speedupSec=60）
                msg(2) {
                    msg(1) { num(1, 555666L); msg(2) { num(5, 12) }; str(7, "加速沙漏") }
                    num(2, 1)
                    num(4, 10)
                    num(5, 2)
                    msg(6) { num(1, 1); num(2, 1_798_261_809L); msg(3) { num(1, 60) } }
                    num(7, 777888L)
                }
                // 隐藏沙漏（unusableReason = 1）
                msg(2) {
                    msg(1) { num(1, 555667L); msg(2) { num(5, 8) }; str(7, "隐藏沙漏") }
                    num(3, 1)
                    msg(6) { msg(3) { num(1, 60) } }
                    num(7, 777888L)
                }
            }
            msg(19) {
                num(10, 1_798_000_000L)
                num(11, 1_798_002_700L)
                num(12, 600L)
                num(13, 1_798_002_100L)
                num(14, 1_500L)
            }
        }
        val boosts = Parsers.storyBagItems(progBody, ItemFamily.WORK)
        assertEquals(1, boosts.size)
        assertEquals(2L, boosts.single().itemId)
        assertFalse(boosts.single().isHourglass)

        val hgs = Parsers.storyHourglasses(progBody, ItemFamily.WORK)
        assertEquals(1, hgs.size)
        assertEquals(555666L, hgs.single().itemId)
        assertEquals(777888L, hgs.single().family)
        assertEquals(60, hgs.single().speedupSec)
        assertTrue(hgs.single().isHourglass)
        assertTrue(hgs.single().hasRecover)
        assertEquals(1_798_261_809L, hgs.single().recoverEndTsSec)

        val timing = Parsers.storyProgressTiming(progBody)
        assertNotNull(timing)
        assertEquals(600L, timing!!.deductedSec)
        assertEquals(1_798_002_100L, timing.realEndAtSec)
    }

    @Test
    fun storyApiEncodesV2701AndLegacyBodiesCorrectly() {
        val statusMsg = ProtoBuf.parseMessage(StoryApi.statusBody("pet-1"))
        assertEquals("pet-1", ProtoBuf.firstString(statusMsg, 1))
        assertEquals(0L, ProtoBuf.firstVarint(statusMsg, 2))
        assertEquals(Proto.OUTDOOR_V2701, ProtoBuf.firstVarint(statusMsg, 100))

        val v27Prog = ProtoBuf.parseMessage(StoryApi.progressBody("6400_10_abc-123", "pet-1"))
        assertEquals(4L, ProtoBuf.firstVarint(v27Prog, 100))
        val legacyProg = ProtoBuf.parseMessage(StoryApi.progressBody("6400_abc-123", "pet-1"))
        assertEquals(2L, ProtoBuf.firstVarint(legacyProg, 100))

        val v27Settle = ProtoBuf.parseMessage(StoryApi.settleBody("6400_10_abc-123", "pet-1"))
        assertEquals(6000L, ProtoBuf.firstVarint(v27Settle, 2))
        assertEquals(0L, ProtoBuf.firstVarint(v27Settle, 4))
        assertEquals(4L, ProtoBuf.firstVarint(v27Settle, 100))

        val legacySettle = ProtoBuf.parseMessage(StoryApi.settleBody("6400_abc-123", "pet-1"))
        assertEquals(1000L, ProtoBuf.firstVarint(legacySettle, 2))
        assertEquals(2L, ProtoBuf.firstVarint(legacySettle, 100))

        val v27Recall = ProtoBuf.parseMessage(StoryApi.recallBody("6100_10_abc-123", "pet-1"))
        assertEquals(6000L, ProtoBuf.firstVarint(v27Recall, 2))
        assertEquals(3L, ProtoBuf.firstVarint(v27Recall, 4))
        assertEquals(4L, ProtoBuf.firstVarint(v27Recall, 100))

        // 0x9874_1 详情/结算展示页也按 storyId 自动分流 f100=4/2（修复 v2701 6100_10_* 对账串条误判）
        val v27Detail = ProtoBuf.parseMessage(StoryApi.settleViewBody("pet-1", "6100_10_abc-123", 1_798_000_000_000L))
        assertEquals("pet-1", ProtoBuf.firstString(v27Detail, 1))
        assertEquals("6100_10_abc-123", ProtoBuf.firstString(v27Detail, 2))
        assertEquals(4L, ProtoBuf.firstVarint(v27Detail, 100))
        val legacyDetail = ProtoBuf.parseMessage(StoryApi.settleViewBody("pet-1", "6100_abc-123", 1_798_000_000_000L))
        assertEquals(2L, ProtoBuf.firstVarint(legacyDetail, 100))
    }

    @Test
    fun boostItemFilterBlocksRefreshTicketAndHourglassAndProgressSkipsV2701Labels() {
        // 0x9bd5_1 兜底列表可能带出 357/6 刷新券和沙漏：绝不能当饮料喝掉触发 135108 熔断
        val ticket = io.github.juwanhwang.autoqqpet.pet.ItemStack(
            family = ItemFamily.WORK, count = 30L, name = "刷新券", desc = "", itemId = 6L, usable = true,
        )
        val hourglass = io.github.juwanhwang.autoqqpet.pet.ItemStack(
            family = ItemFamily.WORK, count = 100L, name = "晨光沙漏", desc = "", itemId = 999L, usable = true, speedupSec = 60,
        )
        val americano = io.github.juwanhwang.autoqqpet.pet.ItemStack(
            family = ItemFamily.WORK, count = 2L, name = "元气美式", desc = "", itemId = 2L, usable = true,
        )
        assertTrue(Parsers.isNonBoostItem(ticket))
        assertTrue(Parsers.isNonBoostItem(hourglass))
        assertFalse(Parsers.isNonBoostItem(americano))

        val onlyNonBoost = AutoRunner.selectUsableTaskItems(
            fromProgress = emptyList(),
            fromMall = listOf(ticket, hourglass),
            family = ItemFamily.WORK,
        )
        assertTrue(onlyNonBoost.isEmpty())

        val withRealDrink = AutoRunner.selectUsableTaskItems(
            fromProgress = emptyList(),
            fromMall = listOf(ticket, americano, hourglass),
            family = ItemFamily.WORK,
        )
        assertEquals(listOf(2L), withRealDrink.map { it.itemId })

        // v2701 0x975f_1 的 f16（沙漏/道具）与 f19（工分/金币奖励预览）不得覆盖主页实时叙事
        val v27Prog = pb {
            msg(1) {
                num(1, 1_798_000_000L)
                num(2, 1_800L)
                str(3, """[{"text":"球球正在认真搭建时光回廊！"}]""")
            }
            msg(16) {
                msg(2) {
                    msg(1) { num(1, 555L); str(7, "晨光沙漏"); str(9, "加速1分钟") }
                }
            }
            msg(19) {
                str(2, "开启时光回廊")
                msg(20) { str(2, "金币") }
                msg(20) { str(2, "工分") }
            }
        }
        val parsed = Parsers.storyProgress("6400_10_xyz", v27Prog)
        assertEquals("球球正在认真搭建时光回廊！", parsed.latest)
        assertFalse(parsed.lines.any { it == "工分" || it == "金币" || it == "晨光沙漏" })

        // 未开启自动刷新时，WorkOfferPolicy.Context.goalOverrideStrategy 尊重主页目标；冲榜依然强制 points_hr
        val cfg = WorkOfferPolicy.Config(refreshEnabled = false, strategy = WorkOfferPolicy.Strategy.NET_GOLD_HR)
        assertEquals(
            WorkOfferPolicy.Strategy.POINTS_HR,
            WorkOfferPolicy.effectiveStrategy(cfg, WorkOfferPolicy.Context(goalOverrideStrategy = WorkOfferPolicy.Strategy.POINTS_HR)),
        )
        assertEquals(
            WorkOfferPolicy.Strategy.POINTS_HR,
            WorkOfferPolicy.effectiveStrategy(cfg, WorkOfferPolicy.Context(inRankMode = true, goalOverrideStrategy = WorkOfferPolicy.Strategy.NET_GOLD_HR)),
        )
    }

    @Test
    fun settleAdRoutingRespectsV2701StudyPrefixAndRankModeSuppression() {
        assertTrue(AutoRunner.shouldWatchSettleAd("6400_10_x", "work", stale = false, workAdOn = true, studyAdOn = false))
        assertTrue(AutoRunner.shouldWatchSettleAd("6100_10_x", "study", stale = false, workAdOn = false, studyAdOn = true))
        // 旧版学习单无广告，绝不触发
        assertFalse(AutoRunner.shouldWatchSettleAd("6100_legacy-uuid", "study", stale = false, workAdOn = true, studyAdOn = true))
        // 冒险 / PK / 过期旧任务绝不触发
        assertFalse(AutoRunner.shouldWatchSettleAd("6700_x", "adventure", stale = false, workAdOn = true, studyAdOn = true))
        assertFalse(AutoRunner.shouldWatchSettleAd("6100_10_x", "study", stale = true, workAdOn = true, studyAdOn = true))

        val rankNormalCfg = RunnerConfig(rankMode = true, rankTurboOn = false, adCoinOn = true, adStudyOn = true)
        assertTrue(rankNormalCfg.effectiveAdCoinOn)
        assertTrue(rankNormalCfg.effectiveAdStudyOn)

        val rankTurboCfg = rankNormalCfg.copy(rankTurboOn = true)
        assertFalse(rankTurboCfg.effectiveAdCoinOn)
        assertFalse(rankTurboCfg.effectiveAdStudyOn)
    }

    @Test
    fun dailyStoreAndRunnerConfigPersistV2701AccelerationAndAll15Keys() {
        val ds = DailyStore(ctx)
        ds.setPending("6400_10_sid", "work", 1_798_002_700_000L, 45, durationSec = 2700L, name = "造梦师", fatigued = true)
        assertEquals(0L, ds.pendingDeductedSec())
        assertEquals(0, ds.pendingHourglassUsed())
        assertTrue(ds.pendingFatigued())

        // 排除当前正在进行的 storyId 算开工前疲劳，避免把 45m 自身计入导致临近 8h 满档单被误判疲劳
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.ofEpochDay(io.github.juwanhwang.autoqqpet.pet.Day.today().toLong())
        val prevStartMs = today.atTime(0, 10).atZone(zone).toInstant().toEpochMilli()
        val curStartMs = today.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        assertTrue(ds.appendReconciled("6400_10_prev", "work", prevStartMs, 440 * 60L))
        assertTrue(ds.appendReconciled("6400_10_sid", "work", curStartMs, 45 * 60L))
        assertEquals(485, ds.fatigueMinutes())
        assertEquals(440, ds.fatigueMinutesExcluding("6400_10_sid"))

        ds.updatePendingAcceleration(newEndMs = 1_798_002_100_000L, deductedSec = 600L, addedHourglassCount = 10)
        assertEquals(1_798_002_100_000L, ds.pendingEnd())
        assertEquals(600L, ds.pendingDeductedSec())
        assertEquals(10, ds.pendingHourglassUsed())

        ds.noteWorkRefresh(useTicket = false)
        ds.noteWorkRefresh(useTicket = true, count = 2)
        ds.noteHourglassUsed(usedCount = 10, savedSec = 600L)
        assertEquals(1, ds.count(DailyStore.COUNT_WORK_REFRESH_FREE))
        assertEquals(2, ds.count(DailyStore.COUNT_WORK_REFRESH_TICKET))
        assertEquals(10, ds.count(DailyStore.COUNT_HOURGLASS_USED))
        assertEquals(600, ds.count(DailyStore.COUNT_HOURGLASS_SAVED_SEC))

        ds.clearPending()
        assertEquals(0L, ds.pendingDeductedSec())
        assertEquals(0, ds.pendingHourglassUsed())
        assertFalse(ds.pendingFatigued())

        // RunnerConfig.fromPrefs 往返校验
        val sp = ctx.getSharedPreferences("v2701_test_settings", Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(SettingKeys.WORK_REFRESH_ON.key, true)
            .putBoolean(SettingKeys.WORK_REFRESH_FREE_ON.key, false)
            .putBoolean(SettingKeys.WORK_REFRESH_TICKET_ON.key, true)
            .putString(SettingKeys.WORK_OFFER_STRATEGY.key, "balanced")
            .putString(SettingKeys.WORK_REFRESH_MIN_QUALITY.key, "red")
            .putInt(SettingKeys.WORK_REFRESH_MAX_TICKETS.key, 6)
            .putInt(SettingKeys.WORK_REFRESH_TICKET_RESERVE.key, 12)
            .putBoolean(SettingKeys.WORK_ALLOW_MOOD_COST.key, true)
            .putBoolean(SettingKeys.AD_STUDY_ON.key, true)
            .putBoolean(SettingKeys.HOURGLASS_ON.key, true)
            .putString(SettingKeys.HOURGLASS_SCOPE.key, "both")
            .putString(SettingKeys.HOURGLASS_STRATEGY.key, "anti_overflow")
            .putString(SettingKeys.HOURGLASS_FATIGUE_MODE.key, "pause")
            .putInt(SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key, 45)
            .putInt(SettingKeys.HOURGLASS_RESERVE.key, 15)
            .putInt(SettingKeys.HOURGLASS_MAX_PER_TASK.key, 0)
            .commit()
        val cfg = RunnerConfig.fromPrefs(sp)
        assertTrue(cfg.workRefreshOn)
        assertFalse(cfg.workRefreshFreeOn)
        assertTrue(cfg.workRefreshTicketOn)
        assertEquals(WorkOfferPolicy.Strategy.BALANCED, cfg.workOfferConfig.strategy)
        assertEquals(WorkOfferPolicy.MinQuality.RED, cfg.workOfferConfig.minQuality)
        assertEquals(6, cfg.workOfferConfig.maxTicketsPerRound)
        assertEquals(12, cfg.workOfferConfig.ticketReserve)
        assertTrue(cfg.workOfferConfig.allowMoodCost)
        assertTrue(cfg.adStudyOn)
        assertTrue(cfg.hourglassOn)
        assertEquals(HourglassPolicy.Scope.BOTH, cfg.hourglassConfig.scope)
        assertEquals(HourglassPolicy.Strategy.ANTI_OVERFLOW, cfg.hourglassConfig.strategy)
        assertEquals(HourglassPolicy.FatigueMode.PAUSE, cfg.hourglassConfig.fatigueMode)
        assertEquals(45, cfg.hourglassConfig.minRemainMin)
        assertEquals(15, cfg.hourglassConfig.reserve)
        assertEquals(0, cfg.hourglassConfig.maxPerTask)
    }

    @Test
    fun all15V2701SettingsRegisteredVisibleConfirmGatedAndSafeFromHhPinyinCollision() {
        val v2701Keys = listOf(
            SettingKeys.WORK_REFRESH_ON.key,
            SettingKeys.WORK_REFRESH_FREE_ON.key,
            SettingKeys.WORK_REFRESH_TICKET_ON.key,
            SettingKeys.WORK_OFFER_STRATEGY.key,
            SettingKeys.WORK_REFRESH_MIN_QUALITY.key,
            SettingKeys.WORK_REFRESH_MAX_TICKETS.key,
            SettingKeys.WORK_REFRESH_TICKET_RESERVE.key,
            SettingKeys.WORK_ALLOW_MOOD_COST.key,
            SettingKeys.AD_STUDY_ON.key,
            SettingKeys.HOURGLASS_ON.key,
            SettingKeys.HOURGLASS_SCOPE.key,
            SettingKeys.HOURGLASS_STRATEGY.key,
            SettingKeys.HOURGLASS_FATIGUE_MODE.key,
            SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key,
            SettingKeys.HOURGLASS_RESERVE.key,
            SettingKeys.HOURGLASS_MAX_PER_TASK.key,
        )
        assertEquals(16, v2701Keys.size)
        for (k in v2701Keys) {
            assertNotNull("SettingKeys 缺少 $k", SettingKeys.def(k))
            assertTrue("Store.SETTINGS_KEYS 缺少 $k", k in Store.SETTINGS_KEYS)
            assertNotNull("SettingsRegistry 缺少 $k", SettingsRegistry.all.firstOrNull { it.id == k })
        }

        val stateBools = mutableMapOf<String, Boolean>()
        val stateStrings = mutableMapOf<String, String>()
        val stateInts = mutableMapOf<String, Int>()
        val backend = Backend(ctx)
        val env = object : SettingsEnv {
            override val context: Context = ctx
            override val backend: Backend = backend
            override fun bool(key: String, def: Boolean): Boolean = stateBools[key] ?: def
            override fun string(key: String, def: String): String = stateStrings[key] ?: def
            override fun int(key: String, def: Int): Int = stateInts[key] ?: def
            override fun navigate(route: Route) {}
            override fun dialog(spec: DialogSpec) {}
            override fun openFriendList(which: String) {}
            override fun note(text: String) {}
        }

        fun setting(key: String) = SettingsRegistry.all.first { it.id == key }

        // 默认关闭时，子项全部折叠隐藏
        assertTrue(setting(SettingKeys.WORK_REFRESH_ON.key).visible(env))
        assertFalse(setting(SettingKeys.WORK_OFFER_STRATEGY.key).visible(env))
        assertFalse(setting(SettingKeys.WORK_REFRESH_TICKET_ON.key).visible(env))
        assertFalse(setting(SettingKeys.WORK_REFRESH_MAX_TICKETS.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_ON.key).visible(env))
        assertFalse(setting(SettingKeys.HOURGLASS_SCOPE.key).visible(env))
        assertFalse(setting(SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key).visible(env))

        // 开启刷新总开关与券开关 → 子项逐级展开
        stateBools[SettingKeys.WORK_REFRESH_ON.key] = true
        assertTrue(setting(SettingKeys.WORK_OFFER_STRATEGY.key).visible(env))
        assertTrue(setting(SettingKeys.WORK_REFRESH_TICKET_ON.key).visible(env))
        assertFalse(setting(SettingKeys.WORK_REFRESH_MAX_TICKETS.key).visible(env))
        stateBools[SettingKeys.WORK_REFRESH_TICKET_ON.key] = true
        assertTrue(setting(SettingKeys.WORK_REFRESH_MAX_TICKETS.key).visible(env))
        assertTrue(setting(SettingKeys.WORK_REFRESH_TICKET_RESERVE.key).visible(env))

        // 开启沙漏并切换策略 → min_remain 与 fatigue_mode 专属项按策略显隐
        stateBools[SettingKeys.HOURGLASS_ON.key] = true
        assertTrue(setting(SettingKeys.HOURGLASS_SCOPE.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_FATIGUE_MODE.key).visible(env))
        stateStrings[SettingKeys.HOURGLASS_STRATEGY.key] = "burn_all"
        assertFalse(setting(SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_FATIGUE_MODE.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_MAX_PER_TASK.key).visible(env))
        stateStrings[SettingKeys.HOURGLASS_STRATEGY.key] = "fill_task"
        assertFalse(setting(SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_FATIGUE_MODE.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_RESERVE.key).visible(env))
        assertFalse("能堆满才秒结策略应隐藏单趟上限项防误截断", setting(SettingKeys.HOURGLASS_MAX_PER_TASK.key).visible(env))
        assertTrue((setting(SettingKeys.HOURGLASS_ON.key) as Toggle).confirmOn!!(env).message.contains("堆满"))
        // 向下兼容旧版 full_45 配置值在 UI 显隐层亦表现一致
        stateStrings[SettingKeys.HOURGLASS_STRATEGY.key] = "full_45"
        assertFalse(setting(SettingKeys.HOURGLASS_MAX_PER_TASK.key).visible(env))
        stateStrings[SettingKeys.HOURGLASS_STRATEGY.key] = "anti_overflow"
        assertFalse(setting(SettingKeys.HOURGLASS_FATIGUE_MODE.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_MAX_PER_TASK.key).visible(env))
        stateStrings[SettingKeys.HOURGLASS_STRATEGY.key] = "rank_only"
        assertFalse(setting(SettingKeys.HOURGLASS_FATIGUE_MODE.key).visible(env))

        // 确认弹窗与不限值配置校验
        val ticketToggle = setting(SettingKeys.WORK_REFRESH_TICKET_ON.key) as Toggle
        assertNotNull(ticketToggle.confirmOn)
        assertTrue(ticketToggle.confirmOn!!(env).message.contains("刷新券"))
        val hgToggle = setting(SettingKeys.HOURGLASS_ON.key) as Toggle
        assertNotNull(hgToggle.confirmOn)
        assertTrue(hgToggle.confirmOn!!(env).message.contains("疲劳"))
        val maxHg = setting(SettingKeys.HOURGLASS_MAX_PER_TASK.key) as NumberSetting
        assertEquals(0, maxHg.unlimitedValue)

        // 严防拼音首字母 "hh" 误命中顶掉「火花」搜索（回归 SettingsSearchTest.searchByPinyinInitials）
        for (k in v2701Keys) {
            assertFalse(
                "设置 $k 语料误命中拼音首字母 hh，会干扰火花搜索",
                SettingsRegistry.matches(setting(k), env, "hh"),
            )
        }
    }

    @Test
    fun snapshotCompatHomeBadgeAndDiagnosticsSummaryHandleNewAndLegacyPayloads() {
        val ds = DailyStore(ctx)
        ds.noteWorkRefresh(useTicket = false)
        ds.noteWorkRefresh(useTicket = true, count = 2)
        ds.noteHourglassUsed(usedCount = 10, savedSec = 600L)

        val view = RunnerView()
        view.noteV2701Catalog(freeRefreshLeft = 1, refreshTicketCount = 8L)
        view.noteV2701Hourglasses(
            listOf(
                V2701HourglassStock(
                    familyId = 777888L, itemId = 555666L, name = "晨光沙漏",
                    count = 42L, speedupSec = 60, hasRecover = true, recoverEndTsSec = 1_798_261_809L,
                ),
            ),
        )
        val v27Json = StatusSnapshot.buildV2701Json(RunnerConfig(hourglassOn = true), view, ds)
        assertNotNull(v27Json)

        val pendTask = StatusSnapshot.pendingTask(
            id = "6400_10_abc", kind = "work",
            end = 1_798_002_100_000L, durSec = 2_700L, name = "造梦师",
            now = 1_798_000_600_000L, deductedSec = 600L,
        )
        assertNotNull(pendTask)
        assertEquals(600L, pendTask!!.getLong("deducted_sec"))

        // 新快照完整往返解析
        val newPayload = JSONObject()
            .put("v", 2)
            .put("at", 1_798_000_600_000L)
            .put("task", pendTask)
            .put("v2701", v27Json)
            .toString()
        val parsedNew = FullSnapshot.parse(newPayload)
        assertNotNull(parsedNew)
        assertEquals(600L, parsedNew!!.task?.deductedSec)
        val snapV27 = parsedNew.v2701
        assertNotNull(snapV27)
        assertTrue(snapV27!!.enabled)
        assertEquals(1, snapV27.freeRefreshLeft)
        assertEquals(8L, snapV27.refreshTickets)
        assertEquals(42L, snapV27.hourglassCount)
        assertEquals(60, snapV27.hourglassSpeedupSec)
        assertEquals(1_798_261_809L, snapV27.hourglassRecoverAt)
        assertEquals(1, snapV27.todayRefreshFree)
        assertEquals(2, snapV27.todayRefreshTicket)
        assertEquals(10, snapV27.todayHourglassUsed)
        assertEquals(600, snapV27.todayHourglassSavedSec)

        // 旧快照缺失 v2701 与 task.deducted_sec 时安全降级
        val legacyPayload = JSONObject()
            .put("v", 2)
            .put("at", 1_798_000_600_000L)
            .put("task", JSONObject().put("kind", "work").put("name", "老打工").put("total_sec", 2700).put("ends_at", 1_798_002_700_000L))
            .toString()
        val parsedLegacy = FullSnapshot.parse(legacyPayload)
        assertNotNull(parsedLegacy)
        assertNull(parsedLegacy!!.v2701)
        assertEquals(0L, parsedLegacy.task?.deductedSec)

        // 首页加速轻量标签
        assertNull(acceleratedBadgeText(0L))
        assertEquals("已加速 45s", acceleratedBadgeText(45L))
        assertEquals("已加速 10m", acceleratedBadgeText(600L))

        // 诊断页 v2701 摘要格式化
        val rows = formatV2701Summary(snapV27, nowMs = 1_798_260_000_000L)
        assertEquals(4, rows.size)
        assertTrue(rows[0].second.contains("已启用"))
        assertTrue(rows[1].second.contains("免费剩 1 次"))
        assertTrue(rows[1].second.contains("刷新券 8 张"))
        assertTrue(rows[2].second.contains("42 颗"))
        assertTrue(rows[2].second.contains("下次恢复"))
        assertTrue(rows[3].second.contains("10 颗"))
        assertTrue(rows[3].second.contains("10分钟"))
    }

    @Test
    fun afterHourglassJitterIsBriskAndStartMainArmsRecheckForLongWork() {
        val rng = kotlin.random.Random(42)
        repeat(20) {
            val j = io.github.juwanhwang.autoqqpet.optimizer.HumanJitter.forWake("after-hourglass", 1_000L, rng)
            assertTrue("after-hourglass 抖动应落在 500..1499ms，实际=$j", j in 500L until 1_500L)
        }

        // 验证长打工在 startMain 后排 5 分钟 recheck（及时发现手动沙漏结算，不再干等 20 分钟看门狗）
        val scheduled = mutableListOf<Pair<Long, String>>()
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {
                scheduled += (wallMillis - System.currentTimeMillis()).coerceAtLeast(0L) to tag
            }
            override fun scheduleAfter(delayMillis: Long, tag: String) {
                scheduled += delayMillis to tag
            }
        }
        val ds = DailyStore(ctx)
        val view = RunnerView()
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10001"
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, _, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10001"); str(8, "pet_1") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0) } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name ->
                    cb.onResult(0, pb {
                        str(1, "6400_10_long_work")
                        msg(4) { num(1, 51); num(2, 14_400); num(3, 14_400); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val cfg = RunnerConfig(
            workFirst = true, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )
        val runner = AutoRunner(svc, ds, null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), view)
        val rawJob = io.github.juwanhwang.autoqqpet.pet.SceneOption("长单打工", 101L, true, duration = "240分钟")
        val job = io.github.juwanhwang.autoqqpet.pet.JobInfo(
            name = "长单打工", careerType = 1L, subEventType = 101L,
            income = 500, incomeKnown = true, points = 80, staminaCost = 10, cleanCost = 10,
            durationMin = 240, durationSec = 14_400L, credit = 80, canDo = true,
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(job), biscuits = 10, soap = 10,
            rawCourses = emptyList(), rawJobs = listOf(rawJob),
        )
        val res = runner.startMain(io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, "长单打工", "test", sub = 101L), snap)
        assertTrue("应成功开工，实际=$res", res.startsWith("started:work:"))
        assertEquals("4 小时打工开工后应先排 recheck 而非 4 小时直睡", "recheck", scheduled.last().second)
        assertTrue("recheck 延迟应约 5 分钟，实际=${scheduled.last().first}", scheduled.last().first in 295_000L..330_000L)
    }

    @Test
    fun startMainHourglassFinishImmediatelySettlesAndArmsAfterHourglass() {
        val scheduled = mutableListOf<Pair<Long, String>>()
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {
                scheduled += (wallMillis - System.currentTimeMillis()).coerceAtLeast(0L) to tag
            }
            override fun scheduleAfter(delayMillis: Long, tag: String) {
                scheduled += delayMillis to tag
            }
        }
        val ds = DailyStore(ctx)
        val view = RunnerView()
        var progressReads = 0
        var settledCalled = false
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10001"
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, _, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10001"); str(8, "pet_1") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0) } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name ->
                    cb.onResult(0, pb {
                        str(1, "6400_10_hg_instant")
                        msg(4) { num(1, 51); num(2, 600); num(3, 600); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_PROGRESS.name -> {
                    progressReads++
                    if (progressReads == 1) {
                        cb.onResult(0, pb {
                            msg(16) {
                                msg(2) {
                                    msg(1) { num(1, 555666L); msg(2) { num(5, 20) }; str(7, "晨光沙漏") }
                                    num(2, 1); num(4, 20); num(5, 0)
                                    msg(6) { msg(3) { num(1, 60) } }
                                    num(7, 777888L)
                                }
                            }
                            msg(19) { num(14, 600L) }
                        }, null)
                    } else {
                        cb.onResult(0, pb { msg(19) { num(12, 600L); num(14, 0L) } }, null)
                    }
                }
                io.github.juwanhwang.autoqqpet.net.Commands.ITEM_USE.name ->
                    cb.onResult(0, pb { num(1, 0); str(3, "ok") }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_SETTLE.name -> {
                    settledCalled = true
                    cb.onResult(0, pb { msg(1) { str(2, "短单打工") } }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val cfg = RunnerConfig(
            workFirst = true, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false,
            hourglassOn = true, hourglassScope = "work", hourglassStrategy = "burn_all",
            hourglassFatigueMode = "allow", hourglassMaxPerTask = 10,
            settleClaimOn = true, settleViewOn = false,
        )
        val runner = AutoRunner(svc, ds, null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), view)
        runner.v2701Sleep = {}
        val rawJob = io.github.juwanhwang.autoqqpet.pet.SceneOption("短单打工", 101L, true, duration = "10分钟")
        val job = io.github.juwanhwang.autoqqpet.pet.JobInfo(
            name = "短单打工", careerType = 1L, subEventType = 101L,
            income = 100, incomeKnown = true, points = 20, staminaCost = 5, cleanCost = 5,
            durationMin = 10, durationSec = 600L, credit = 20, canDo = true,
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(job), biscuits = 10, soap = 10,
            rawCourses = emptyList(), rawJobs = listOf(rawJob),
        )
        val res = runner.startMain(io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, "短单打工", "test", sub = 101L), snap)
        assertTrue(res.startsWith("started:work:"))
        assertTrue("沙漏直接加速到 0 秒应立即结算", settledCalled)
        assertTrue("结算后应标记已完成", ds.isSettled("6400_10_hg_instant"))
        assertEquals("应立即排 after-hourglass 唤醒接下一轮刷新打工", "after-hourglass", scheduled.last().second)
        assertTrue("after-hourglass 延迟应在 5 秒内，实际=${scheduled.last().first}", scheduled.last().first <= 5_000L)
        assertEquals("waiting", view.activity)
        assertTrue(view.activityText.contains("即将自动刷新并重开"))
    }

    @Test
    fun startMainHourglassFillTaskInstantCompletesOnlyWhenProjectCanBeFilled() {
        val scheduled = mutableListOf<Pair<Long, String>>()
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {
                scheduled += (wallMillis - System.currentTimeMillis()).coerceAtLeast(0L) to tag
            }
            override fun scheduleAfter(delayMillis: Long, tag: String) {
                scheduled += delayMillis to tag
            }
        }
        val ds = DailyStore(ctx)
        val view = RunnerView()
        var currentStock = 44L
        var currentStoryId = "6400_10_hgfill_r1"
        var currentDurSec = 2700L
        var currentRemainingSec = 2700L
        val sentUseCounts = mutableListOf<Int>()

        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10045"
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10045"); str(8, "pet_45") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0) } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name ->
                    cb.onResult(0, pb {
                        str(1, currentStoryId)
                        msg(4) { num(1, 51); num(2, currentDurSec); num(3, currentDurSec); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_PROGRESS.name -> {
                    cb.onResult(0, pb {
                        if (currentStock > 0L) {
                            msg(16) {
                                msg(2) {
                                    msg(1) { num(1, 7L); msg(2) { num(5, currentStock) }; str(7, "晨光沙漏") }
                                    num(2, 1); num(4, 0); num(5, 0)
                                    msg(6) { msg(3) { num(1, 60) } }
                                    num(7, 357L)
                                }
                            }
                        }
                        msg(19) {
                            num(12, (currentDurSec - currentRemainingSec).coerceAtLeast(0L))
                            num(14, currentRemainingSec.coerceAtLeast(0L))
                        }
                    }, null)
                }
                io.github.juwanhwang.autoqqpet.net.Commands.ITEM_USE.name -> {
                    val msg = ProtoBuf.parseMessage(body)
                    val cnt = ProtoBuf.firstVarint(ProtoBuf.sub(msg, 4), 3).toInt()
                    sentUseCounts += cnt
                    currentStock = (currentStock - cnt).coerceAtLeast(0L)
                    currentRemainingSec = (currentRemainingSec - cnt * 60L).coerceAtLeast(0L)
                    cb.onResult(0, pb { num(1, 0); str(3, "ok") }, null)
                }
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_SETTLE.name ->
                    cb.onResult(0, pb { msg(1) { str(2, "打工") } }, null)
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val cfg = RunnerConfig(
            workFirst = true, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false, taskGapSec = 0,
            hourglassOn = true, hourglassScope = "work", hourglassStrategy = "fill_task",
            hourglassFatigueMode = "allow", hourglassMaxPerTask = 10, // 默认 10 不可截断 fill_task
            settleClaimOn = true, settleViewOn = false,
        )
        val runner = AutoRunner(svc, ds, null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), view)
        runner.v2701Sleep = {}

        fun runJob(sid: String, durMin: Int): String {
            currentStoryId = sid
            currentDurSec = durMin * 60L
            currentRemainingSec = currentDurSec
            val rawJob = io.github.juwanhwang.autoqqpet.pet.SceneOption("打工-$durMin", 101L, true, duration = "${durMin}分钟")
            val job = io.github.juwanhwang.autoqqpet.pet.JobInfo(
                name = "打工-$durMin", careerType = 1L, subEventType = 101L,
                income = 100, incomeKnown = true, points = 20, staminaCost = 5, cleanCost = 5,
                durationMin = durMin, durationSec = currentDurSec, credit = 20, canDo = true,
            )
            val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
                gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
                courses = emptyList(), jobs = listOf(job), biscuits = 10, soap = 10,
                rawCourses = emptyList(), rawJobs = listOf(rawJob),
            )
            return runner.startMain(
                io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, "打工-$durMin", "test", sub = 101L),
                snap,
            )
        }

        // 第 1 轮：45 分钟单只有 44 颗（堆不满）→ 严格 0 消耗
        assertTrue(runJob("6400_10_hgfill_r1", 45).startsWith("started:work:"))
        assertTrue("44 颗堆不满 45 分钟单不得消耗", sentUseCounts.isEmpty())
        assertEquals(44L, currentStock)

        // 第 2 轮：135 分钟长单有 45 颗（堆不满）→ 严格 0 消耗
        ds.clearPending()
        currentStock = 45L
        assertTrue(runJob("6400_10_hgfill_r2", 135).startsWith("started:work:"))
        assertTrue("45 颗堆不满 135 分钟长单不得消耗", sentUseCounts.isEmpty())
        assertEquals(45L, currentStock)

        // 第 3 轮：10 分钟短单有 45 颗（能直接堆满）→ 精准消耗 10 颗直接秒结，剩 35 颗
        ds.clearPending()
        assertTrue(runJob("6400_10_hgfill_r3", 10).startsWith("started:work:"))
        assertEquals(listOf(10), sentUseCounts)
        assertEquals(35L, currentStock)
        assertTrue(ds.isSettled("6400_10_hgfill_r3"))

        // 第 4 轮：45 分钟单库存仅剩 35 颗（堆不满）→ 严格 0 消耗（绝不续用这 35 颗）
        sentUseCounts.clear()
        assertTrue(runJob("6400_10_hgfill_r4", 45).startsWith("started:work:"))
        assertTrue("35 颗堆不满 45 分钟单不得半途消耗", sentUseCounts.isEmpty())
        assertEquals(35L, currentStock)

        // 第 5 轮：45 分钟单攒够 45 颗（能直接堆满）→ 自动分片 10+10+10+10+5 一口气秒结，库存归零
        ds.clearPending()
        currentStock = 45L
        assertTrue(runJob("6400_10_hgfill_r5", 45).startsWith("started:work:"))
        assertEquals(listOf(10, 10, 10, 10, 5), sentUseCounts)
        assertEquals(0L, currentStock)
        assertTrue(ds.isSettled("6400_10_hgfill_r5"))
    }

    @Test
    fun studyOfferPolicySelectsBestForRankDailyFinaleCareAndAffordability() {
        fun course(
            id: String,
            name: String,
            durSec: Long,
            credit: Long,
            attrName: String = "力量",
            attrGain: Long = 20L,
            goldCost: Long = 30L,
            staminaCost: Long = 10L,
            cleanCost: Long = 8L,
            locked: Boolean = false,
            canDo: Boolean = true,
            ownerNeedCare: Boolean = false,
        ) = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = id,
            name = name,
            locked = locked,
            durationSec = durSec,
            costs = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", goldCost),
                io.github.juwanhwang.autoqqpet.pet.V2701CostItem("体力", staminaCost),
                io.github.juwanhwang.autoqqpet.pet.V2701CostItem("清洁", cleanCost),
            ),
            rewards = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", credit),
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("attr", attrName, attrGain),
            ),
            canDo = canDo,
            ownerNeedCare = ownerNeedCare,
        )

        val lockedHigh = course("evt_lock", "未解锁高分课", 1800, 100, locked = true)
        val slowLowRate = course("evt_slow", "基础力量", 3600, 60, attrName = "力量", attrGain = 30, goldCost = 40)
        val fastHighRate = course("evt_fast", "冲刺智力", 1800, 50, attrName = "智力", attrGain = 25, goldCost = 50)
        val priceyBest = course("evt_pricey", "贵族学分课", 1800, 90, attrName = "魅力", attrGain = 40, goldCost = 500)

        // 1) 冲榜模式：忽略未解锁与买不起的，选学分时薪最高的 fastHighRate (100/h > 60/h)，即使 preferredName 是 slowLowRate
        val rankSel = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(lockedHigh, slowLowRate, fastHighRate, priceyBest),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(
                preferredName = "基础力量",
                preferredAttr = "力量",
                inRankMode = true,
                goldAvailable = 100,
            ),
        )
        assertEquals("evt_fast", rankSel.offer?.eventId)

        // 2) 周日尾盘剩余时长仅 2000s：过滤掉 3600s 的长课
        val finaleSel = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(slowLowRate, fastHighRate),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(
                preferredName = "基础力量",
                inRankMode = true,
                maxDurationSec = 2000L,
                goldAvailable = 100,
            ),
        )
        assertEquals("evt_fast", finaleSel.offer?.eventId)

        // 3) 日常模式：优先精确同名匹配
        val dailyExact = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(slowLowRate, fastHighRate),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(
                preferredName = "基础力量",
                preferredAttr = "力量",
                inRankMode = false,
                goldAvailable = 100,
            ),
        )
        assertEquals("evt_slow", dailyExact.offer?.eventId)

        // 4) 全课需补给时返回 ownerNeedCare=true 及最低体力/清洁需求
        val careSel = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(slowLowRate.copy(canDo = false, ownerNeedCare = true, costs = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701CostItem("体力", 18),
                io.github.juwanhwang.autoqqpet.pet.V2701CostItem("清洁", 12),
            ))),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(goldAvailable = 100),
        )
        assertNull(careSel.offer)
        assertTrue(careSel.ownerNeedCare)
        assertEquals(18, careSel.needStamina)
        assertEquals(12, careSel.needClean)
    }

    @Test
    fun startMainDispatchesV2701StudyVia9fc1AndFallsBackToLegacyWhenEmpty() {
        val scheduled = mutableListOf<Pair<Long, String>>()
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {
                scheduled += (wallMillis - System.currentTimeMillis()).coerceAtLeast(0L) to tag
            }
            override fun scheduleAfter(delayMillis: Long, tag: String) {
                scheduled += delayMillis to tag
            }
        }
        val ds = DailyStore(ctx)
        val view = RunnerView().apply { v2701Enabled = true }
        var returnEmptyCatalog = false
        var lastStartBody: ByteArray? = null

        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10001"
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10001"); str(8, "pet_1") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb {
                        msg(1) { num(1, 0); num(2, 0); num(30, 4) }
                        msg(101) { num(1, 4) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STUDY_V2701_CATALOG.name -> {
                    if (returnEmptyCatalog) {
                        cb.onResult(0, ByteArray(0), null)
                    } else {
                        cb.onResult(0, pb {
                            msg(1) {
                                str(1, "小学")
                                num(6, 1)
                                msg(3) { str(1, "三年级"); num(6, 3) }
                            }
                            msg(10) {
                                str(1, "高等跨栏")
                                str(3, "study_evt_99")
                                num(4, 0)
                                num(5, 2)
                                num(7, 2700)
                                msg(10) {
                                    str(13, "45分钟")
                                    msg(11) {
                                        msg(2) { str(1, "金币"); num(3, 50) }
                                        msg(2) { str(1, "体力"); num(3, 12) }
                                        msg(2) { str(1, "清洁"); num(3, 8) }
                                    }
                                    msg(12) {
                                        msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 90) }
                                        msg(2) { str(1, "strength"); str(2, "力量"); num(4, 30) }
                                    }
                                    msg(30) { num(20, 0); num(22, 1); str(24, "去上课") }
                                }
                            }
                        }, null)
                    }
                }
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    lastStartBody = body
                    val parsed = ProtoBuf.parseMessage(body)
                    val isV27 = ProtoBuf.firstVarint(parsed, 100, 0L) == Proto.OUTDOOR_V2701
                    val sid = if (isV27) "6100_10_study_v2701" else "6100_study_legacy"
                    cb.onResult(0, pb {
                        str(1, sid)
                        msg(4) { num(1, 51); num(2, 2700); num(3, 2700); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val cfg = RunnerConfig(
            rankMode = true,
            pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, studyItemOn = false, hourglassOn = false,
        )
        val runner = AutoRunner(svc, ds, null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), view)
        val rawCourse = io.github.juwanhwang.autoqqpet.pet.SceneOption("基础跨栏", 201L, true, duration = "45分钟")
        val courseInfo = io.github.juwanhwang.autoqqpet.pet.CourseInfo(
            name = "基础跨栏", subEventType = 201L, attr = io.github.juwanhwang.autoqqpet.pet.Attr.STRENGTH,
            attrGain = 20, fee = 30, staminaCost = 10, cleanCost = 8, durationMin = 45, durationSec = 2700L, canDo = true,
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = listOf(courseInfo), jobs = emptyList(), biscuits = 10, soap = 10,
            rawCourses = listOf(rawCourse), rawJobs = emptyList(),
        )

        // 1) v2701 账号走 0x9fc1_0 + 0x975e_1(f100=4, f8=study_evt_99) 生成 6100_10_*
        val resV27 = runner.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.STUDY, "基础跨栏", "rank", sub = 201L),
            snap,
        )
        assertEquals("started:study:高等跨栏", resV27)
        val reqV27 = ProtoBuf.parseMessage(lastStartBody!!)
        assertEquals(Proto.SCENE_SCHOOL, ProtoBuf.firstVarint(reqV27, 1))
        assertEquals("study_evt_99", ProtoBuf.firstString(reqV27, 8))
        assertEquals(Proto.OUTDOOR_V2701, ProtoBuf.firstVarint(reqV27, 100))
        assertEquals("6100_10_study_v2701", ds.pendingId())

        // 2) 当 0x9fc1_0 返回空目录时，平稳回退至旧版 startSchool（不带 f100=4，使用 f2=sub）
        ds.clearPending()
        returnEmptyCatalog = true
        lastStartBody = null
        val resLegacy = runner.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.STUDY, "基础跨栏", "rank", sub = 201L),
            snap,
        )
        assertEquals("started:study:基础跨栏", resLegacy)
        val reqLegacy = ProtoBuf.parseMessage(lastStartBody!!)
        assertEquals(Proto.SCENE_SCHOOL, ProtoBuf.firstVarint(reqLegacy, 1))
        assertEquals(201L, ProtoBuf.firstVarint(reqLegacy, 7))
        assertEquals(Proto.OUTDOOR_V, ProtoBuf.firstVarint(reqLegacy, 100, 0L))
        assertEquals("6100_study_legacy", ds.pendingId())
    }

    @Test
    fun studyOfferPolicyAttrTagIdsMatchQQWireAndEnforceStrictAttr() {
        // QQ 9.3.95 0x9fc1_0 实包口径：tagId 1 = 智力, 2 = 力量, 3 = 魅力（即便奖励项省略属性名/code 亦必须准确区分）
        val strengthByTagOnly = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = "middle-g5-03",
            name = "水培绿植培育",
            attrTagIds = listOf(2),
            durationText = "20分钟",
            durationSec = 1200L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 79)),
            rewards = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 20),
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("", "", 18),
            ),
            canDo = true,
        )
        val intelByTagOnly = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = "middle-g5-06",
            name = "引雷魔法入门",
            attrTagIds = listOf(1),
            durationText = "20分钟",
            durationSec = 1200L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 79)),
            rewards = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 20),
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("", "", 18),
            ),
            canDo = true,
        )
        val intelNamed = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = "middle-g5-07",
            name = "逻辑密码拼图",
            attrTagIds = listOf(1),
            durationText = "20分钟",
            durationSec = 1200L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 79)),
            rewards = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 20),
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("intelligence", "智力", 18),
            ),
            canDo = true,
        )
        val charmByTagOnly = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = "middle-g5-11",
            name = "分格漫画绘制",
            attrTagIds = listOf(3),
            durationText = "20分钟",
            durationSec = 1200L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 79)),
            rewards = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 20),
                io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("", "", 18),
            ),
            canDo = true,
        )

        assertEquals(setOf("力量"), io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.attrLabelsOf(strengthByTagOnly))
        assertEquals(setOf("智力"), io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.attrLabelsOf(intelByTagOnly))
        assertEquals(setOf("魅力"), io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.attrLabelsOf(charmByTagOnly))
        assertEquals(18L, intelByTagOnly.attrGain("智力"))
        assertEquals(0L, intelByTagOnly.attrGain("力量"))

        // 1) 旧排班「智力 · 机器人拆解课 20分钟」映射到新版目录时必须选智力课，绝不能跑去学水培绿植培育(力量)
        val legacySchedulePick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(strengthByTagOnly, intelByTagOnly, charmByTagOnly),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(
                preferredName = "机器人拆解课",
                preferredAttr = "智力",
                strictAttr = true,
                preferredDurationMin = 20,
                strictDurationMin = 20,
                goldAvailable = 500,
            ),
        )
        assertEquals("middle-g5-06", legacySchedulePick.offer?.eventId)

        // 1b) 魅力同样不能被「力」子串误伤成力量
        val charmPick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(strengthByTagOnly, intelByTagOnly, charmByTagOnly),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(
                preferredName = "旧魅力课",
                preferredAttr = "魅力",
                strictAttr = true,
                preferredDurationMin = 20,
                strictDurationMin = 20,
                goldAvailable = 500,
            ),
        )
        assertEquals("middle-g5-11", charmPick.offer?.eventId)

        // 2) 新排班直接选中新版课名「逻辑密码拼图」时精确命中该门课
        val v2701NamedPick = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(strengthByTagOnly, intelByTagOnly, intelNamed, charmByTagOnly),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(
                preferredName = "逻辑密码拼图",
                preferredAttr = "智力",
                strictAttr = true,
                preferredDurationMin = 20,
                strictDurationMin = 20,
                goldAvailable = 500,
            ),
        )
        assertEquals("middle-g5-07", v2701NamedPick.offer?.eventId)

        // 3) strictAttr=true 且当前年级智力课全锁时绝不跨属性改学力量，应返回 null 交给上层回查低年级/回退
        val lockedIntel = intelByTagOnly.copy(locked = true, canDo = false, buttonText = "未解锁")
        val strictNoCross = io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.selectBest(
            listOf(strengthByTagOnly, lockedIntel, charmByTagOnly),
            io.github.juwanhwang.autoqqpet.optimizer.StudyOfferPolicy.Context(
                preferredName = "机器人拆解课",
                preferredAttr = "智力",
                strictAttr = true,
                strictDurationMin = 20,
                goldAvailable = 500,
            ),
        )
        assertNull(strictNoCross.offer)
        assertTrue(strictNoCross.reason.contains("智力"))
    }

    @Test
    fun jobCatalogV2701StudyConversionRoundtripAndMerge() {
        val cat = io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog(
            schoolName = "中级学园",
            stage = 2,
            currentGrade = io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade("5年级", grade = 5),
            offers = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "middle-g5-08",
                    name = "月相周期观测",
                    locked = true,
                    attrTagIds = listOf(1),
                    durationText = "60分钟",
                    durationSec = 3600L,
                    costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 237)),
                    rewards = listOf(
                        io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 13),
                        io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("intelligence", "智力", 12),
                    ),
                    canDo = false,
                    buttonText = "未解锁",
                ),
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "middle-g5-03",
                    name = "水培绿植培育",
                    locked = false,
                    attrTagIds = listOf(2),
                    durationText = "20分钟",
                    durationSec = 1200L,
                    costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 79)),
                    rewards = listOf(
                        io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 20),
                        io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("", "", 18),
                    ),
                    // 模拟刷新瞬间体力不足导致 canDo=false，但课程本身已解锁，目录应标可做
                    canDo = false,
                    ownerNeedCare = true,
                    buttonText = "去学习",
                ),
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "middle-g5-07",
                    name = "逻辑密码拼图",
                    locked = false,
                    attrTagIds = listOf(1),
                    durationText = "20分钟",
                    durationSec = 1200L,
                    costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 79)),
                    rewards = listOf(
                        io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 20),
                        io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("intelligence", "智力", 18),
                    ),
                    canDo = true,
                    buttonText = "去学习",
                ),
            ),
        )

        val tiers = io.github.juwanhwang.autoqqpet.pet.JobCatalog.ofV2701Catalog(cat)
        assertEquals(3, tiers.size)
        // 已解锁排在前面，锁定排在末尾
        assertEquals("水培绿植培育", tiers[0].name)
        assertEquals("力量", tiers[0].attrLabel)
        assertEquals(18, tiers[0].attrGain)
        assertTrue(tiers[0].canDo)
        assertEquals("逻辑密码拼图", tiers[1].name)
        assertEquals("智力", tiers[1].attrLabel)
        assertEquals(20, tiers[1].studyCredit)
        assertEquals("中级学园 5年级", tiers[1].gradeName)
        assertEquals("月相周期观测", tiers[2].name)
        assertFalse(tiers[2].canDo)

        // 编码/解码往返保持 v2701 扩展字段完整，且不破坏旧 11 字段解码兼容
        val roundtrip = io.github.juwanhwang.autoqqpet.pet.JobCatalog.decodeCourses(
            io.github.juwanhwang.autoqqpet.pet.JobCatalog.encodeCourses(tiers),
        )
        assertEquals(tiers, roundtrip)

        // 旧版课程目录切到新版 v2701 目录时整套替换（不混杂旧课）
        val legacy = listOf(
            io.github.juwanhwang.autoqqpet.pet.JobCatalog.CourseTier(6101, "机器人拆解课", "20分钟", 20, "智力", 20, 70, 10, 4, true, stage = 2L),
        )
        val upgraded = io.github.juwanhwang.autoqqpet.pet.JobCatalog.mergeCourseTiersKeepingPeak(legacy, tiers)
        assertEquals(tiers, upgraded)

        // 同年级夜间疲劳折损读数合并时保留白天满额属性与学分
        val fatigued = tiers.map { it.copy(attrGain = 5, studyCredit = 5) }
        val kept = io.github.juwanhwang.autoqqpet.pet.JobCatalog.mergeCourseTiersKeepingPeak(tiers, fatigued)
        assertEquals(18, kept[1].attrGain)
        assertEquals(20, kept[1].studyCredit)
    }

    @Test
    fun customScheduleV2701StudyRespectsStepAttrAndExactV2701CourseName() {
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        }
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10002"
        var lastStartedEventId = ""
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10002"); str(8, "pet_2") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb {
                        msg(1) { num(1, 0); num(2, 0); num(30, 4) }
                        msg(101) { num(1, 4) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STUDY_V2701_CATALOG.name ->
                    cb.onResult(0, pb {
                        msg(1) {
                            str(1, "中级学园")
                            num(6, 2)
                            msg(3) { str(1, "5年级"); num(6, 5) }
                        }
                        // 第 1 门是力量课（tagId=2，故意省略奖励文字，模拟实机只靠 tagIds 判属性）
                        msg(10) {
                            str(1, "水培绿植培育")
                            str(3, "middle-g5-03")
                            num(4, 0)
                            bytes(5, byteArrayOf(2))
                            msg(10) {
                                str(13, "20分钟")
                                msg(11) {
                                    msg(2) { str(1, "金币"); num(3, -79L) }
                                    msg(2) { str(1, "体力"); num(3, -10L) }
                                    msg(2) { str(1, "清洁"); num(3, -4L) }
                                }
                                msg(12) {
                                    msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 20) }
                                    msg(2) { str(1, ""); str(2, ""); num(4, 18) }
                                }
                                msg(30) { num(20, 0); num(22, 1); str(24, "去学习") }
                            }
                        }
                        // 第 2 门是智力课（tagId=1）
                        msg(10) {
                            str(1, "引雷魔法入门")
                            str(3, "middle-g5-06")
                            num(4, 0)
                            bytes(5, byteArrayOf(1))
                            msg(10) {
                                str(13, "20分钟")
                                msg(11) {
                                    msg(2) { str(1, "金币"); num(3, -79L) }
                                    msg(2) { str(1, "体力"); num(3, -10L) }
                                    msg(2) { str(1, "清洁"); num(3, -4L) }
                                }
                                msg(12) {
                                    msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 20) }
                                    msg(2) { str(1, ""); str(2, ""); num(4, 18) }
                                }
                                msg(30) { num(20, 0); num(22, 1); str(24, "去学习") }
                            }
                        }
                        // 第 3 门也是智力课（tagId=1），检验新版排班点名命中
                        msg(10) {
                            str(1, "逻辑密码拼图")
                            str(3, "middle-g5-07")
                            num(4, 0)
                            bytes(5, byteArrayOf(1))
                            msg(10) {
                                str(13, "20分钟")
                                msg(11) {
                                    msg(2) { str(1, "金币"); num(3, -79L) }
                                    msg(2) { str(1, "体力"); num(3, -10L) }
                                    msg(2) { str(1, "清洁"); num(3, -4L) }
                                }
                                msg(12) {
                                    msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 20) }
                                    msg(2) { str(1, ""); str(2, ""); num(4, 18) }
                                }
                                msg(30) { num(20, 0); num(22, 1); str(24, "去学习") }
                            }
                        }
                        // 第 4 门是魅力课（tagId=3），检验开隐藏职业(大明星/魅力)即便是随机旧课兜底也绝不学力量
                        msg(10) {
                            str(1, "分格漫画绘制")
                            str(3, "middle-g5-11")
                            num(4, 0)
                            bytes(5, byteArrayOf(3))
                            msg(10) {
                                str(13, "20分钟")
                                msg(11) {
                                    msg(2) { str(1, "金币"); num(3, -79L) }
                                    msg(2) { str(1, "体力"); num(3, -10L) }
                                    msg(2) { str(1, "清洁"); num(3, -4L) }
                                }
                                msg(12) {
                                    msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 20) }
                                    msg(2) { str(1, ""); str(2, ""); num(4, 18) }
                                }
                                msg(30) { num(20, 0); num(22, 1); str(24, "去学习") }
                            }
                        }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    val parsed = ProtoBuf.parseMessage(body)
                    lastStartedEventId = ProtoBuf.firstString(parsed, 8)
                    cb.onResult(0, pb {
                        str(1, "6100_10_sched_test")
                        msg(4) { num(1, 51); num(2, 1200); num(3, 1200); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()

        val rawLegacyIntel = io.github.juwanhwang.autoqqpet.pet.SceneOption("机器人拆解课", 6101L, true, duration = "20分钟", reward = "智力+20")
        val legacyIntelInfo = io.github.juwanhwang.autoqqpet.pet.CourseInfo(
            name = "机器人拆解课", subEventType = 6101L, attr = io.github.juwanhwang.autoqqpet.pet.Attr.INTEL,
            attrGain = 20, fee = 70, staminaCost = 10, cleanCost = 4, durationMin = 20, durationSec = 1200L, canDo = true,
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = listOf(legacyIntelInfo), jobs = emptyList(), biscuits = 10, soap = 10,
            rawCourses = listOf(rawLegacyIntel), rawJobs = emptyList(),
        )

        // 场景 A：旧排班（学习·智力·机器人拆解课 20分钟），主页目标属性故意设为默认 STRENGTH 力量
        val dsA = DailyStore(ctx)
        val viewA = RunnerView().apply { v2701Enabled = true }
        val stepLegacy = io.github.juwanhwang.autoqqpet.pet.Step(
            id = "s1", kind = io.github.juwanhwang.autoqqpet.pet.StepKind.STUDY,
            attr = "智力", sub = 6101L, itemName = "机器人拆解课", dur = 20,
            goal = io.github.juwanhwang.autoqqpet.pet.GoalType.COUNT, n = 3,
        )
        val cfgA = RunnerConfig(
            scheduleMode = true, targetAttr = io.github.juwanhwang.autoqqpet.pet.Attr.STRENGTH,
            scheduleJson = io.github.juwanhwang.autoqqpet.pet.Schedule.encode(
                io.github.juwanhwang.autoqqpet.pet.Schedule(steps = listOf(stepLegacy)),
            ),
            pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, studyItemOn = false, hourglassOn = false,
        )
        val runnerA = AutoRunner(svc, dsA, null, null, sched, cfgA, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), viewA)
        val (decA, stepA) = runnerA.decideForTest(snap)
        assertEquals("s1", stepA?.id)
        val resA = runnerA.startMain(decA, snap)
        assertEquals("started:study:引雷魔法入门", resA)
        assertEquals("middle-g5-06", lastStartedEventId)

        // 场景 B：新版排班（学习·智力·逻辑密码拼图 20分钟，sub=0, dur=20），直接精确命中「逻辑密码拼图」
        dsA.clearPending()
        val dsB = DailyStore(ctx)
        val viewB = RunnerView().apply { v2701Enabled = true }
        val stepV27 = io.github.juwanhwang.autoqqpet.pet.Step(
            id = "s2", kind = io.github.juwanhwang.autoqqpet.pet.StepKind.STUDY,
            attr = "智力", sub = 0L, itemName = "逻辑密码拼图", dur = 20,
            goal = io.github.juwanhwang.autoqqpet.pet.GoalType.COUNT, n = 3,
        )
        val cfgB = cfgA.copy(
            scheduleJson = io.github.juwanhwang.autoqqpet.pet.Schedule.encode(
                io.github.juwanhwang.autoqqpet.pet.Schedule(steps = listOf(stepV27)),
            ),
        )
        val runnerB = AutoRunner(svc, dsB, null, null, sched, cfgB, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), viewB)
        val (decB, stepB) = runnerB.decideForTest(snap)
        assertEquals("s2", stepB?.id)
        val resB = runnerB.startMain(decB, snap)
        assertEquals("started:study:逻辑密码拼图", resB)
        assertEquals("middle-g5-07", lastStartedEventId)

        // 场景 C：开隐藏职业冲大明星(魅力)——即便旧目录退选随机课且主页默认 STRENGTH，凭借 Decision.targetAttr=CHARM 仍精准学魅力课
        dsB.clearPending()
        val rawRandom = io.github.juwanhwang.autoqqpet.pet.SceneOption("综合拓展课", 6199L, true, duration = "20分钟", reward = "随机属性+20")
        val randomInfo = io.github.juwanhwang.autoqqpet.pet.CourseInfo(
            name = "综合拓展课", subEventType = 6199L, attr = io.github.juwanhwang.autoqqpet.pet.Attr.RANDOM,
            attrGain = 20, fee = 70, staminaCost = 10, cleanCost = 4, durationMin = 20, durationSec = 1200L, canDo = true,
        )
        val snapC = snap.copy(courses = listOf(randomInfo), rawCourses = listOf(rawRandom))
        val cfgC = RunnerConfig(
            careerMode = true, targetAttr = io.github.juwanhwang.autoqqpet.pet.Attr.STRENGTH,
            pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, studyItemOn = false, hourglassOn = false,
        )
        val runnerC = AutoRunner(svc, DailyStore(ctx), null, null, sched, cfgC, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        val resC = runnerC.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(
                kind = io.github.juwanhwang.autoqqpet.optimizer.Kind.STUDY,
                detail = "综合拓展课",
                reason = "冲刺大明星(魅力)",
                sub = 6199L,
                cause = "开职业·三隐藏",
                targetAttr = io.github.juwanhwang.autoqqpet.pet.Attr.CHARM,
            ),
            snapC,
        )
        assertEquals("started:study:分格漫画绘制", resC)
        assertEquals("middle-g5-11", lastStartedEventId)
    }

    @Test
    fun fatiguePostActionScansUnfinishedCoursesAcrossStagesAndYieldsToRankMode() {
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        }
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10003"
        var lastStartedEventId = ""
        val queriedStageGrades = mutableListOf<Pair<Int, Int>>()

        fun studyCatBody(stage: Int, grade: Int, schoolName: String, gradeName: String, allGrades: List<Int>, offers: List<ByteArray>): ByteArray = pb {
            msg(1) {
                str(1, schoolName)
                allGrades.forEach { g ->
                    msg(2) { str(1, "${g}年级"); num(2, 0); num(4, 900); num(5, 900); num(6, g) }
                }
                msg(3) { str(1, gradeName); num(2, 0); num(4, 900); num(5, 900); num(6, grade) }
                num(6, stage)
            }
            offers.forEach { bytes(10, it) }
        }

        fun offerBytes(name: String, eventId: String, attrTag: Int, durMin: Int, fee: Long, done: Int, total: Int, completed: Boolean): ByteArray = pb {
            str(1, name)
            str(3, eventId)
            bytes(5, byteArrayOf(attrTag.toByte()))
            msg(10) {
                str(13, "${durMin}分钟")
                msg(11) {
                    msg(2) { str(1, "金币"); num(3, -fee) }
                    msg(2) { str(1, "体力"); num(3, -10L) }
                    msg(2) { str(1, "清洁"); num(3, -4L) }
                }
                msg(12) {
                    msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 45) }
                }
                msg(14) { num(1, done); num(2, total); num(4, if (completed) 1 else 0) }
                msg(30) { num(22, 1); str(24, "去学习") }
            }
        }

        var markAllDone = false
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10003"); str(8, "pet_fatigue") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb {
                        msg(1) { num(1, 0); num(2, 0); num(30, 4) }
                        msg(101) { num(1, 4) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STUDY_V2701_CATALOG.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    val st = ProtoBuf.firstVarint(req, 11, 0L).toInt()
                    val gr = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                    val forceHi = ProtoBuf.firstVarint(req, 13, 0L) != 0L
                    queriedStageGrades += st to gr
                    val resp = when {
                        // 最高学园（stage=2 中级学园 2年级）：全部已结课
                        forceHi || (st == 2 && (gr == 0 || gr == 2)) -> studyCatBody(
                            stage = 2, grade = 2, schoolName = "中级学园", gradeName = "二年级", allGrades = listOf(1, 2),
                            offers = listOf(offerBytes("中级结课力量", "mid-g2-done", 2, 45, 100, 2, 2, true)),
                        )
                        // stage=2 中级学园 1年级：全部已结课
                        st == 2 && gr == 1 -> studyCatBody(
                            stage = 2, grade = 1, schoolName = "中级学园", gradeName = "一年级", allGrades = listOf(1, 2),
                            offers = listOf(offerBytes("中级一年级已结", "mid-g1-done", 1, 45, 100, 2, 2, true)),
                        )
                        // stage=1 初级学园：有一门 1/2 未结课智力课和一门 0/2 力量课
                        st == 1 -> studyCatBody(
                            stage = 1, grade = 1, schoolName = "初级学园", gradeName = "一年级", allGrades = listOf(1),
                            offers = if (markAllDone) {
                                listOf(
                                    offerBytes("初级符文基础", "pri-g1-int", 1, 20, 50, 2, 2, true),
                                    offerBytes("初级力量基础", "pri-g1-str", 2, 20, 50, 2, 2, true),
                                )
                            } else {
                                listOf(
                                    offerBytes("初级符文基础", "pri-g1-int", 1, 20, 50, 1, 2, false),
                                    offerBytes("初级力量基础", "pri-g1-str", 2, 20, 50, 0, 2, false),
                                )
                            },
                        )
                        else -> ByteArray(0)
                    }
                    cb.onResult(0, resp, null)
                }
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    lastStartedEventId = ProtoBuf.firstString(req, 8)
                    cb.onResult(0, pb {
                        str(1, "6100_10_fatigue_01")
                        msg(4) { num(1, 51); num(2, 1200); num(3, 1200); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()

        val baseSnap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 480,
            courses = emptyList(), jobs = emptyList(), biscuits = 10, soap = 10,
        )
        val baseCfg = RunnerConfig(
            solverMode = true, autoGoal = io.github.juwanhwang.autoqqpet.optimizer.AutoGoal.GOLD,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_STUDY_UNFINISHED,
            fatigueStudyAttr = RunnerConfig.FATIGUE_ATTR_AUTO,
            goldReserve = 300, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, studyItemOn = false, hourglassOn = false,
        )

        // 1) 未满 8 小时疲劳（300m）→ 不触发疲劳补修，返回 null 交回原模式
        val runnerFresh = AutoRunner(svc, DailyStore(ctx), null, null, sched, baseCfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        assertNull(runnerFresh.tryRunFatiguePostAction(baseSnap.copy(fatigueMin = 300), minuteOfDayOverride = 12 * 60))

        // 2) 冲榜模式（优先级高于疲劳后动作）→ 即使满 8 小时疲劳也绝不接管
        val runnerRank = AutoRunner(svc, DailyStore(ctx), null, null, sched, baseCfg.copy(solverMode = false, rankMode = true), {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        assertNull(runnerRank.tryRunFatiguePostAction(baseSnap, minuteOfDayOverride = 14 * 60))

        // 3) 满 8 小时疲劳 + 自动属性：跳过已结课的中级学园 2/1 年级，跨学园找到初级学园 1/2 未结课「初级符文基础」并开课！
        val ds3 = DailyStore(ctx)
        val runnerAuto = AutoRunner(svc, ds3, null, null, sched, baseCfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        val res3 = runnerAuto.tryRunFatiguePostAction(baseSnap, minuteOfDayOverride = 15 * 60)
        assertEquals("started:study:初级符文基础", res3)
        assertEquals("pri-g1-int", lastStartedEventId)

        // 4) 指定仅补修「力量」：即使智力课 1/2 更近，也严格只选力量未结课「初级力量基础」
        ds3.clearPending()
        val ds4 = DailyStore(ctx)
        val runnerStr = AutoRunner(svc, ds4, null, null, sched, baseCfg.copy(fatigueStudyAttr = "力量"), {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        val res4 = runnerStr.tryRunFatiguePostAction(baseSnap, minuteOfDayOverride = 16 * 60)
        assertEquals("started:study:初级力量基础", res4)
        assertEquals("pri-g1-str", lastStartedEventId)

        // 5) 全部课程都已结课 → 返回 null 自动退回原模式
        markAllDone = true
        ds4.clearPending()
        val runnerClear = AutoRunner(svc, DailyStore(ctx), null, null, sched, baseCfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        assertNull(runnerClear.tryRunFatiguePostAction(baseSnap, minuteOfDayOverride = 17 * 60))
    }

    @Test
    fun fatiguePostActionDetectsServerFatigueUnlocksPrereqAndFallsBackOnStageRootMismatch() {
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        }
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10019"
        val queried = ArrayList<Pair<Int, Int>>()
        var startedEventId = ""
        var prereqDone = false

        fun studyCatBody(stage: Int, grade: Int, schoolName: String, gradeName: String, allGrades: List<Int>, offers: List<ByteArray>): ByteArray = pb {
            msg(1) {
                str(1, schoolName)
                allGrades.forEach { g ->
                    msg(2) { str(1, "${g}年级"); num(2, 0); num(4, 900); num(5, 900); num(6, g) }
                }
                msg(3) { str(1, gradeName); num(2, 0); num(4, 900); num(5, 900); num(6, grade) }
                num(6, stage)
            }
            offers.forEach { bytes(10, it) }
        }

        fun offerBytes(
            name: String,
            eventId: String,
            attrTag: Int,
            durMin: Int,
            fee: Long,
            progressText: String,
            buttonText: String,
            locked: Boolean = false,
            isFatigue: Boolean = true,
        ): ByteArray = pb {
            str(1, name)
            str(3, eventId)
            if (locked) num(4, 1)
            bytes(5, byteArrayOf(attrTag.toByte()))
            msg(10) {
                str(10, progressText)
                str(13, "${durMin}分钟")
                msg(11) {
                    msg(2) { str(1, "金币"); num(3, -fee) }
                    msg(2) { str(1, "体力"); num(3, -5L) }
                    msg(2) { str(1, "清洁"); num(3, -2L) }
                }
                msg(12) {
                    msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 12) }
                }
                msg(14) { num(2, 1) } // 模拟实盘仅下发 f2=1，依赖 progressText/buttonText 准确判定
                if (isFatigue) num(20, 1)
                msg(30) { num(22, if (locked) 0 else 1); str(24, buttonText) }
            }
        }

        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10019"); str(8, "pet_fatigue_edge") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb {
                        msg(1) { num(1, 0); num(2, 0); num(30, 4) }
                        msg(101) { num(1, 4) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STUDY_V2701_CATALOG.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    val st = ProtoBuf.firstVarint(req, 11, 0L).toInt()
                    val gr = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                    val forceHi = ProtoBuf.firstVarint(req, 13, 0L) != 0L
                    queried += st to gr
                    val resp = when {
                        // stage=2 中级学园 1年级：有一门已结课（进阶学习 1/1）+ 一门被前置锁住的智力课（0/4）
                        forceHi || (st == 2) || (st == 1 && gr == 0) -> {
                            // 故意让 (stage=1, grade=0) 返回错误学园 stage=2，验证自动回退到 (stage=1, grade=1)！
                            studyCatBody(
                                stage = 2, grade = 1, schoolName = "中级学园", gradeName = "1年级", allGrades = listOf(1),
                                offers = listOf(
                                    offerBytes("已结课基础", "mid-g1-done", 1, 10, 20, "已完成课时 1/1", "进阶学习", locked = false),
                                    offerBytes(
                                        "基础魔法护盾",
                                        "mid-g1-shield",
                                        1,
                                        10,
                                        27,
                                        "已完成课时 0/4",
                                        if (prereqDone) "去学习" else "未解锁",
                                        locked = !prereqDone,
                                    ),
                                ),
                            )
                        }
                        // stage=1 初级学园 1年级（仅显式带 grade=1 才能切入）：前置课「照明魔法入门」1/2
                        st == 1 && gr == 1 -> studyCatBody(
                            stage = 1, grade = 1, schoolName = "初级学园", gradeName = "1年级", allGrades = listOf(1),
                            offers = listOf(
                                offerBytes(
                                    "照明魔法入门",
                                    "pri-g1-light",
                                    1,
                                    30,
                                    75,
                                    if (prereqDone) "已完成课时 2/2" else "已完成课时 1/2",
                                    if (prereqDone) "进阶学习" else "去学习",
                                    locked = false,
                                ),
                            ),
                        )
                        else -> ByteArray(0)
                    }
                    cb.onResult(0, resp, null)
                }
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    startedEventId = ProtoBuf.firstString(req, 8)
                    cb.onResult(0, pb {
                        str(1, "6100_10_edge_${startedEventId}")
                        msg(4) { num(1, 51); num(2, 600); num(3, 600); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }

        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val ds = DailyStore(ctx)
        val view = RunnerView().apply { v2701Enabled = true; payTired = false }
        val cfg = RunnerConfig(
            solverMode = true, autoGoal = io.github.juwanhwang.autoqqpet.optimizer.AutoGoal.GOLD,
            fatigueAction = RunnerConfig.FATIGUE_ACTION_STUDY_UNFINISHED,
            fatigueStudyAttr = "智力",
            goldReserve = 100, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, studyItemOn = false, hourglassOn = false,
        )
        val runner = AutoRunner(svc, ds, null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), view)

        val fatiguedStudyOffer = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = "mid-g1-done", name = "已结课基础", attrTagIds = listOf(1),
            durationSec = 600L, canDo = true, buttonText = "进阶学习",
            progressText = "已完成课时 1/1", isFatigue = true,
        )
        // 本地疲劳计为 0 且 payTired=false，但服务端课程全标 isFatigue=true → 必须识别为已疲劳并接管！
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 1000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = emptyList(), jobs = emptyList(), biscuits = 10, soap = 10,
            v2701StudyOffers = mapOf(fatiguedStudyOffer.eventId to fatiguedStudyOffer),
        )

        // 第 1 轮：跳过 stage=2 进阶学习 1/1 与未解锁护盾，(1,0) 返回错学园后自动回退 (1,1) 找到「照明魔法入门」1/2 并开课
        val r1 = runner.tryRunFatiguePostAction(snap, minuteOfDayOverride = 14 * 60)
        assertEquals("started:study:照明魔法入门", r1)
        assertEquals("pri-g1-light", startedEventId)
        assertTrue("stage=1 grade=0 错学园时应回退查询 grade=1", (1 to 1) in queried)

        // 第 2 轮：前置课刚结课（2/2 进阶学习）→ 之前被锁的 stage=2「基础魔法护盾」解锁，绝不能被永久缓存跳过，应立刻开课！
        prereqDone = true
        ds.clearPending()
        val r2 = runner.tryRunFatiguePostAction(snap, minuteOfDayOverride = 15 * 60)
        assertEquals("started:study:基础魔法护盾", r2)
        assertEquals("mid-g1-shield", startedEventId)
    }

    @Test
    fun customSchedulePinnedSchoolGradeAndCourseRespectsExactEventIdAndUnfinishedPriority() {
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        }
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10025"
        var startedEventId = ""
        val queried = ArrayList<Pair<Int, Int>>()

        fun offerBytes(
            name: String,
            eventId: String,
            attrTag: Int,
            durMin: Int,
            fee: Long,
            progressText: String,
            buttonText: String,
            locked: Boolean = false,
        ): ByteArray = pb {
            str(1, name)
            str(3, eventId)
            if (locked) num(4, 1)
            bytes(5, byteArrayOf(attrTag.toByte()))
            msg(10) {
                str(10, progressText)
                str(13, "${durMin}分钟")
                msg(11) {
                    msg(2) { str(1, "金币"); num(3, -fee) }
                    msg(2) { str(1, "体力"); num(3, -10L) }
                    msg(2) { str(1, "清洁"); num(3, -4L) }
                }
                msg(12) {
                    msg(2) { str(1, "study_credit"); str(2, "学分"); num(4, 30) }
                }
                msg(14) { num(2, 1) }
                msg(30) { num(22, if (locked) 0 else 1); str(24, buttonText) }
            }
        }

        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10025"); str(8, "pet_pin_course") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb {
                        msg(1) { num(1, 0); num(2, 0); num(30, 4) }
                        msg(101) { num(1, 4) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STUDY_V2701_CATALOG.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    val st = ProtoBuf.firstVarint(req, 11, 0L).toInt()
                    val gr = ProtoBuf.firstVarint(req, 12, 0L).toInt()
                    queried += st to gr
                    val resp = when {
                        st == 1 && gr == 4 -> pb {
                            msg(1) {
                                str(1, "初级学园")
                                msg(3) { str(1, "4年级"); num(6, 4) }
                                num(6, 1)
                            }
                            bytes(10, offerBytes("饼干烘焙入门", "primary-g4-01", 2, 30, 75, "已完成课时 0/3", "去学习"))
                            bytes(10, offerBytes("照明魔法入门", "primary-g4-04", 1, 30, 75, "已完成课时 1/3", "去学习"))
                        }
                        st == 4 && gr == 1 -> pb {
                            msg(1) {
                                str(1, "进修学院")
                                msg(3) { str(1, "1年级"); num(6, 1) }
                                num(6, 4)
                            }
                            // 力量 1：已结课 1/1
                            bytes(10, offerBytes("旧力量已结课", "adv-g1-str-done", 2, 45, 198, "已完成课时 1/1", "进阶学习"))
                            // 力量 2：未结课但未解锁
                            bytes(10, offerBytes("古法机构原理", "adv-g1-str-lock", 2, 45, 198, "已完成课时 0/5", "未解锁", locked = true))
                            // 力量 3：未结课且已解锁
                            bytes(10, offerBytes("千层开酥工艺", "adv-g1-str-open", 2, 45, 198, "已完成课时 0/5", "去学习"))
                            // 智力 1：未结课且更短（测试绝对不跨属性）
                            bytes(10, offerBytes("符文阵列推演", "adv-g1-int-open", 1, 20, 90, "已完成课时 0/2", "去学习"))
                        }
                        else -> ByteArray(0)
                    }
                    cb.onResult(0, resp, null)
                }
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    startedEventId = ProtoBuf.firstString(req, 8)
                    cb.onResult(0, pb {
                        str(1, "6100_10_pin_$startedEventId")
                        msg(4) { num(1, 51); num(2, 1800); num(3, 1800); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }

        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        // 当前快照处于中级学园 5年级（不包含初级学园 4年级或进修学院 1年级的课程）
        val snapMid = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 60,
            courses = emptyList(), jobs = emptyList(), biscuits = 10, soap = 10,
        )

        // 1) 跨学园精确钉课：钉住 初级学园 4年级 · 智力 · 照明魔法入门（primary-g4-04）→ 精确拉 (1,4) 并开课
        val sch1 = io.github.juwanhwang.autoqqpet.pet.Schedule(
            steps = listOf(
                io.github.juwanhwang.autoqqpet.pet.Step(
                    id = "p1", kind = io.github.juwanhwang.autoqqpet.pet.StepKind.STUDY,
                    attr = "智力", itemName = "照明魔法入门", dur = 30,
                    schoolStage = 1, schoolGrade = 4, schoolLabel = "初级学园 4年级", eventId = "primary-g4-04",
                    goal = io.github.juwanhwang.autoqqpet.pet.GoalType.COUNT, n = 2,
                ),
            ),
        )
        val cfg1 = RunnerConfig(
            scheduleMode = true, scheduleJson = io.github.juwanhwang.autoqqpet.pet.Schedule.encode(sch1),
            goldReserve = 200, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, studyItemOn = false, hourglassOn = false,
        )
        val ds1 = DailyStore(ctx)
        val r1 = AutoRunner(svc, ds1, null, null, sched, cfg1, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        val (d1, _) = r1.decideForTest(snapMid)
        val out1 = r1.startMain(d1, snapMid)
        assertEquals("started:study:照明魔法入门", out1)
        assertEquals("primary-g4-04", startedEventId)
        assertTrue((1 to 4) in queried)

        // 2) 钉住未解锁的课程（adv-g1-str-lock）→ 必须暂缓拦截，绝不偷换成同年级其他课程！
        ds1.clearPending()
        startedEventId = ""
        val sch2 = io.github.juwanhwang.autoqqpet.pet.Schedule(
            steps = listOf(
                io.github.juwanhwang.autoqqpet.pet.Step(
                    id = "p2", kind = io.github.juwanhwang.autoqqpet.pet.StepKind.STUDY,
                    attr = "力量", itemName = "古法机构原理", dur = 45,
                    schoolStage = 4, schoolGrade = 1, schoolLabel = "进修学院 1年级", eventId = "adv-g1-str-lock",
                    goal = io.github.juwanhwang.autoqqpet.pet.GoalType.COUNT, n = 2,
                ),
            ),
        )
        val ds2 = DailyStore(ctx)
        val r2 = AutoRunner(
            svc, ds2, null, null, sched,
            cfg1.copy(scheduleJson = io.github.juwanhwang.autoqqpet.pet.Schedule.encode(sch2)),
            {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true },
        )
        val (d2, _) = r2.decideForTest(snapMid)
        val out2 = r2.startMain(d2, snapMid)
        assertTrue("未解锁钉课必须被拦截：$out2", out2.startsWith("v2701-blocked:"))
        assertEquals("", startedEventId)

        // 3) 钉住学院/年级 + 属性选「自动」：跳过已结课与未解锁，优先选未结课力量「千层开酥工艺」，绝不跨属性学智力
        ds2.clearPending()
        val sch3 = io.github.juwanhwang.autoqqpet.pet.Schedule(
            steps = listOf(
                io.github.juwanhwang.autoqqpet.pet.Step(
                    id = "p3", kind = io.github.juwanhwang.autoqqpet.pet.StepKind.STUDY,
                    attr = "力量", itemName = "", dur = 0,
                    schoolStage = 4, schoolGrade = 1, schoolLabel = "进修学院 1年级", eventId = "",
                    goal = io.github.juwanhwang.autoqqpet.pet.GoalType.COUNT, n = 2,
                ),
            ),
        )
        val ds3 = DailyStore(ctx)
        val r3 = AutoRunner(
            svc, ds3, null, null, sched,
            cfg1.copy(scheduleJson = io.github.juwanhwang.autoqqpet.pet.Schedule.encode(sch3)),
            {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true },
        )
        val (d3, _) = r3.decideForTest(snapMid)
        val out3 = r3.startMain(d3, snapMid)
        assertEquals("started:study:千层开酥工艺", out3)
        assertEquals("adv-g1-str-open", startedEventId)
        ds3.clearPending()
    }

    @Test
    fun goldGoalOverridesLingeringPointsHrOfferStrategyOnV2701Work() {
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
        }
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10004"
        var startedEventId = ""
        val workCatalogBody = pb {
            str(1, "云朵梦舍")
            num(8, 6)
            num(21, 0)
            // 单 1：高工分/h 但低金币/h（45m: 金币 300, 工分 54 → 72 工分/h, 392 净金/h）
            msg(10) {
                str(1, "高工分低金币单")
                str(3, "dream-pts-high")
                num(6, 4) // 金
                num(7, 2700)
                msg(10) {
                    str(13, "45分钟")
                    msg(11) { msg(2) { str(1, "体力"); num(3, -10L) }; msg(2) { str(1, "清洁"); num(3, -4L) } }
                    msg(12) {
                        msg(2) { str(1, "gold"); str(2, "金币"); num(4, 300); num(10, 1) }
                        msg(2) { str(1, "work_credit"); str(2, "工分"); num(4, 54); num(10, 2) }
                    }
                    msg(30) { num(22, 1); str(24, "去打工") }
                }
            }
            // 单 2：高净金币/h 但工分/h 略低（10m: 金币 130, 工分 10 → 60 工分/h, 762 净金/h）
            msg(10) {
                str(1, "高净时薪金币单")
                str(3, "dream-gold-high")
                num(6, 4) // 金
                num(7, 600)
                msg(10) {
                    str(13, "10分钟")
                    msg(11) { msg(2) { str(1, "体力"); num(3, -5L) }; msg(2) { str(1, "清洁"); num(3, -2L) } }
                    msg(12) {
                        msg(2) { str(1, "gold"); str(2, "金币"); num(4, 130); num(10, 1) }
                        msg(2) { str(1, "work_credit"); str(2, "工分"); num(4, 10); num(10, 2) }
                    }
                    msg(30) { num(22, 1); str(24, "去打工") }
                }
            }
        }
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10004"); str(8, "pet_gold") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb {
                        msg(1) { num(1, 0); num(2, 0); num(30, 4) }
                        msg(101) { num(1, 4) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.WORK_V2701_CATALOG.name ->
                    cb.onResult(0, workCatalogBody, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    startedEventId = ProtoBuf.firstString(ProtoBuf.parseMessage(body), 8)
                    cb.onResult(0, pb {
                        str(1, "6400_10_gold_01")
                        msg(4) { num(1, 51); num(2, 600); num(3, 600); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()

        val rawJob = io.github.juwanhwang.autoqqpet.pet.SceneOption("定制造梦剧场", 6464501L, true, duration = "10分钟", reward = "119", extra = "+10点")
        val jobInfo = io.github.juwanhwang.autoqqpet.pet.JobInfo(
            name = "定制造梦剧场", subEventType = 6464501L, careerType = 6L,
            income = 119, incomeKnown = true, points = 10, staminaCost = 5, cleanCost = 2, durationMin = 10, durationSec = 600L, credit = 10, canDo = true,
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(jobInfo), biscuits = 10, soap = 10,
            rawJobs = listOf(rawJob),
        )
        // 主页设为「金币优先」，同时开启刷单且策略残留着之前的 points_hr
        val cfg = RunnerConfig(
            solverMode = true, autoGoal = io.github.juwanhwang.autoqqpet.optimizer.AutoGoal.GOLD,
            workRefreshOn = true, workOfferStrategy = WorkOfferPolicy.Strategy.POINTS_HR.key,
            pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )
        val runner = AutoRunner(svc, DailyStore(ctx), null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        val res = runner.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, "定制造梦剧场", "金币优先", sub = 6464501L),
            snap,
        )
        assertEquals("started:work:高净时薪金币单", res)
        assertEquals("dream-gold-high", startedEventId)
    }

    @Test
    fun catalogReaderV2701FirstColdStartUpgradesLegacyCacheAndMergesMissingAttrGrade() {
        io.github.juwanhwang.autoqqpet.optimizer.CatalogReader.resetMemoryForTest()
        val cache = object : io.github.juwanhwang.autoqqpet.optimizer.CatalogReader.JobCache {
            var json = ""
            override fun load() = json
            override fun save(json: String) { this.json = json }
        }
        // 预先塞入一份今天的旧版磁盘岗位缓存（缺少 v2701EventId），模拟从旧版本刚升级
        val nowMs = java.time.ZonedDateTime.of(2026, 12, 29, 10, 0, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val today = io.github.juwanhwang.autoqqpet.optimizer.CatalogReader.gameDay(nowMs)
        val legacyCache = JSONObject(
            io.github.juwanhwang.autoqqpet.optimizer.CatalogReader.JobCache.encode(
                mapOf(1L to ("彩虹画室" to listOf(io.github.juwanhwang.autoqqpet.pet.SceneOption("涂鸦小徒", 6401L, true, duration = "45分钟", reward = "288", extra = "+54点")))),
                nowMs,
            ),
        )
            .put("owner", "u1:p1")
            .put("day", today)
            .put("stage", 2L)
            .put("career_list", org.json.JSONArray().put(JSONObject().put("t", 1L).put("name", "彩虹画室")).put(JSONObject().put("t", 6L).put("name", "云朵梦舍")))
        cache.save(legacyCache.toString())

        var legacyStudyCalls = 0
        var legacyWorkCalls = 0
        var v27Detected = false
        val gradeCalls = mutableListOf<Pair<Int, Int>>()

        val topStudy = io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog(
            schoolName = "中级学园",
            stage = 2,
            currentGrade = io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade("6年级", locked = false, grade = 6),
            grades = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade("5年级", locked = false, grade = 5),
                io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade("6年级", locked = false, grade = 6),
            ),
            offers = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "mid-g6-str", name = "六年级力量课", locked = false, attrTagIds = listOf(2),
                    durationText = "30分钟", durationSec = 1800L,
                    costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 90), io.github.juwanhwang.autoqqpet.pet.V2701CostItem("体力", 10)),
                    rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("strength", "力量", 28), io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 36)),
                ),
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "mid-g6-int", name = "六年级智力课", locked = false, attrTagIds = listOf(1),
                    durationText = "30分钟", durationSec = 1800L,
                    costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 90)),
                    rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("intel", "智力", 28), io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 36)),
                ),
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "mid-g6-cha", name = "六年级魅力课", locked = true, attrTagIds = listOf(3),
                    durationText = "30分钟", durationSec = 1800L,
                    prereq = io.github.juwanhwang.autoqqpet.pet.V2701PrereqCourse("mid-g5-cha", stage = 2, grade = 5, name = "五年级魅力课"),
                    canDo = false, buttonText = "未解锁",
                ),
            ),
        )
        val g5Study = io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog(
            schoolName = "中级学园",
            stage = 2,
            currentGrade = io.github.juwanhwang.autoqqpet.pet.V2701SchoolGrade("5年级", locked = false, grade = 5),
            offers = listOf(
                io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
                    eventId = "mid-g5-cha", name = "五年级魅力课", locked = false, attrTagIds = listOf(3),
                    durationText = "20分钟", durationSec = 1200L,
                    costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 79)),
                    rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("charm", "魅力", 20), io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 24)),
                ),
            ),
        )

        val reader = io.github.juwanhwang.autoqqpet.optimizer.CatalogReader(
            service = null,
            daily = null,
            config = RunnerConfig(solverMode = true, autoGoal = io.github.juwanhwang.autoqqpet.optimizer.AutoGoal.GOLD, workAllowMoodCost = false),
            log = {},
            cache = cache,
            fetchJobs = { _, _ -> legacyWorkCalls++; emptyList() },
            fetchCareers = {
                listOf(
                    io.github.juwanhwang.autoqqpet.pet.CareerInfo("彩虹画室", 1L),
                    io.github.juwanhwang.autoqqpet.pet.CareerInfo("云朵梦舍", 6L),
                )
            },
            fetchStage = { legacyStudyCalls++; 2L },
            fetchCourses = { legacyStudyCalls++; emptyList() },
            currentOwner = { "u1:p1" },
            fetchV2701Study = { topStudy },
            fetchV2701StudyGrade = { st, gr -> gradeCalls += st to gr; g5Study },
            fetchV2701Work = { type ->
                if (type == 6L) {
                    io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog(
                        careerName = "云朵梦舍", careerType = 6L, freeRefreshLeft = 2, refreshTicketCount = 5,
                        offers = listOf(
                            io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer(
                                eventId = "dream-gold-60", name = "织梦星河", quality = 4,
                                durationText = "60分钟", durationSec = 3600L,
                                costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("体力", 10), io.github.juwanhwang.autoqqpet.pet.V2701CostItem("清洁", 4)),
                                rewards = listOf(
                                    io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("gold", "金币", 720, hireBonusAmount = 180, rewardType = 1),
                                    io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("work_credit", "工分", 72),
                                ),
                            ),
                            io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer(
                                eventId = "dream-mood-30", name = "耗心情高薪单", quality = 5,
                                durationText = "30分钟", durationSec = 1800L,
                                costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("心情", 10)),
                                rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("gold", "金币", 900, rewardType = 1)),
                            ),
                        ),
                    )
                } else {
                    io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog(
                        careerName = "彩虹画室", careerType = 1L, freeRefreshLeft = 2, refreshTicketCount = 5,
                        offers = listOf(
                            io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer(
                                eventId = "paint-blue-45", name = "涂鸦壁画", quality = 2,
                                durationText = "45分钟", durationSec = 2700L,
                                costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("体力", 10), io.github.juwanhwang.autoqqpet.pet.V2701CostItem("清洁", 4)),
                                rewards = listOf(
                                    io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("gold", "金币", 288, rewardType = 1),
                                    io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("work_credit", "工分", 54),
                                ),
                            ),
                        ),
                    )
                }
            },
            onV2701Detected = { v27Detected = true },
        ).also { it.clock = { nowMs } }

        val cat = reader.read()
        // 1) 空闲冷启动自动点亮 v2701，0 次旧版学工目录读包，并自动触发旧版缓存升级全刷
        assertTrue(v27Detected)
        assertTrue(cat.fullRefresh)
        assertEquals(0, legacyStudyCalls)
        assertEquals(0, legacyWorkCalls)
        // 2) 最高年级缺失已解锁魅力课时自动补查前置 5 年级并合并进来
        assertEquals(listOf(2 to 5), gradeCalls)
        assertTrue(cat.courses.any { it.v2701EventId == "mid-g5-cha" && it.attr == io.github.juwanhwang.autoqqpet.pet.Attr.CHARM && it.canDo })
        assertTrue(cat.courses.any { it.v2701EventId == "mid-g6-int" && it.credit == 36 })
        // 3) 耗心情委托在 workAllowMoodCost=false 且存在无耗心情单时被过滤，不污染规划器
        assertTrue(cat.jobs.any { it.v2701EventId == "dream-gold-60" && it.income == 540 && it.hireBonusCap == 180 })
        assertFalse(cat.jobs.any { it.v2701EventId == "dream-mood-30" })
        // 4) 第二轮温缓存读：自动选出净金币/h 更高的 6 号职业「云朵梦舍」为焦点
        val cat2 = reader.read()
        assertFalse(cat2.fullRefresh)
        assertEquals("fresh", cat2.jobSources[6L])
        assertEquals("cache", cat2.jobSources[1L])
        // 5) UI 目录缓存包含完整 v2701 品质与金币信息
        val tiers = reader.cachedTiers("u1:p1")
        assertTrue(tiers.any { it.isV2701 && it.eventId == "dream-gold-60" && it.goldBase == 540 && it.quality == 4 })
    }

    @Test
    fun v2701MidnightGuardBlocksOversizedOffersWithoutLeakingToLegacyAndAllowsFittingOffer() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10005"
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val startedIds = mutableListOf<String>()
        var onlyLongOffers = true

        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10005"); str(8, "pet_mid") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0); num(30, 4) }; msg(101) { num(1, 4) } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    startedIds += ProtoBuf.firstString(ProtoBuf.parseMessage(body), 8)
                    cb.onResult(0, pb {
                        str(1, "6400_10_mid_${startedIds.size}")
                        msg(4) { num(1, 51); num(2, 1200); num(3, 1200); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()

        val offerLong = io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer(
            eventId = "dream-red-120", name = "超长红单", quality = 5, durationText = "120分钟", durationSec = 7200L,
            rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("gold", "金币", 1200, rewardType = 1)),
        )
        val offerShort = io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer(
            eventId = "dream-blue-20", name = "短蓝单", quality = 2, durationText = "20分钟", durationSec = 1200L,
            rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("gold", "金币", 180, rewardType = 1)),
        )
        val cfg = RunnerConfig(
            presetMode = true, presetSchedule = io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_GOLD_SAFE,
            workRefreshOn = false, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )

        // 场景 A：23:30 仅剩 25 分钟（1500s），但 4 张委托全是 120 分钟 → 必须拦截，绝不违规降级旧版开工
        val catLongOnly = io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog(careerName = "云朵梦舍", careerType = 6L, offers = listOf(offerLong))
        val snapA = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(offerLong.toJobInfo(6L)), biscuits = 10, soap = 10,
            rawJobs = listOf(offerLong.toSceneOption()),
            v2701WorkCatalogs = mapOf(6L to catLongOnly),
        )
        val runnerA = AutoRunner(svc, DailyStore(ctx), null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        val resA = runnerA.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(
                io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, offerLong.name, "午夜护栏测试",
                sub = offerLong.toJobInfo(6L).subEventType, v2701EventId = offerLong.eventId, maxDurationSec = 1500L,
            ),
            snapA,
        )
        assertTrue("超时委托应被 v2701 拦截而非跨零点：$resA", resA.startsWith("v2701-blocked:"))
        assertTrue("拦截时不得发出任何 STORY_START 包", startedIds.isEmpty())

        // 场景 B：同样 23:30（1500s 上限），存在 20m 短单 + 120m 高薪红单 → 必须跳过 120m 红单、只开 20m 短单
        val catMixed = io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog(careerName = "云朵梦舍", careerType = 6L, offers = listOf(offerLong, offerShort))
        val snapB = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(offerLong.toJobInfo(6L), offerShort.toJobInfo(6L)), biscuits = 10, soap = 10,
            rawJobs = listOf(offerLong.toSceneOption(), offerShort.toSceneOption()),
            v2701WorkCatalogs = mapOf(6L to catMixed),
        )
        val resB = runnerA.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(
                io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, offerShort.name, "午夜放行短单",
                sub = offerShort.toJobInfo(6L).subEventType, v2701EventId = offerShort.eventId, maxDurationSec = 1500L,
            ),
            snapB,
        )
        assertEquals("started:work:短蓝单", resB)
        assertEquals(listOf("dream-blue-20"), startedIds)
    }

    @Test
    fun v2701RankCrossMidnightPicksLongestOfferAndMondayStudyRanksByCreditPerHour() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "10006"
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) {}
            override fun scheduleAfter(delayMillis: Long, tag: String) {}
        }
        val startedEvents = mutableListOf<String>()
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "10006"); str(8, "pet_rank") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0); num(30, 4) }; msg(101) { num(1, 4) } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    startedEvents += ProtoBuf.firstString(ProtoBuf.parseMessage(body), 8)
                    cb.onResult(0, pb {
                        str(1, "6100_10_rank_${startedEvents.size}")
                        msg(4) { num(1, 51); num(2, 8100); num(3, 8100); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }
        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()

        // 短课学分时薪更高（20m +30学分 = 90/h），长课学分时薪低但可跨零点（135m +120学分 = 53.3/h）
        val shortHighRate = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = "rank-short-20", name = "高效短课", locked = false, attrTagIds = listOf(1),
            durationText = "20分钟", durationSec = 1200L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 50)),
            rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("intel", "智力", 20), io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 30)),
        )
        val longCross = io.github.juwanhwang.autoqqpet.pet.V2701StudyOffer(
            eventId = "rank-long-135", name = "跨零点长课", locked = false, attrTagIds = listOf(1),
            durationText = "135分钟", durationSec = 8100L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("金币", 200)),
            rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("intel", "智力", 60), io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("study_credit", "学分", 120)),
        )
        val studyCat = io.github.juwanhwang.autoqqpet.pet.V2701StudyCatalog(
            schoolName = "高级学园", stage = 3, offers = listOf(shortHighRate, longCross),
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 60_000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = listOf(shortHighRate.toCourseInfo(), longCross.toCourseInfo()),
            jobs = emptyList(), biscuits = 20, soap = 20,
            rawCourses = listOf(shortHighRate.toSceneOption(), longCross.toSceneOption()),
            v2701StudyCatalog = studyCat,
            v2701StudyOffers = mapOf(shortHighRate.eventId to shortHighRate, longCross.eventId to longCross),
        )
        val zone = java.time.ZoneId.systemDefault()
        // 周日 21:48（距离下周一 00:00 还有 132 分钟，135 分钟长课刚好周一 00:03 结算）
        val sunday2148 = java.time.ZonedDateTime.of(2026, 12, 27, 21, 48, 0, 0, zone).toInstant().toEpochMilli()
        val mondayEpochDay = java.time.LocalDate.of(2026, 12, 28).toEpochDay().toInt()
        val cfg = RunnerConfig(
            rankMode = true, rankTrack = io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.Track.STUDY,
            rankTargetWeekMonday = mondayEpochDay, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, studyItemOn = false, hourglassOn = false,
        )
        val runner = AutoRunner(svc, DailyStore(ctx), null, null, sched, cfg, {}, io.github.juwanhwang.autoqqpet.optimizer.Alerts(), RunnerView().apply { v2701Enabled = true })
        val resSun = runner.runRankTick(snap, nowMs = sunday2148, zone = zone)
        assertEquals("started:study:跨零点长课", resSun)
        assertEquals(listOf("rank-long-135"), startedEvents)

        // 周一正常连轴：按 v2701 学分时薪最高应选中「高效短课」（90/h > 53.3/h）
        val monday1000 = java.time.ZonedDateTime.of(2026, 12, 28, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val monPlan = io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.decide(
            io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.Input(
                track = io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.Track.STUDY,
                nowMs = monday1000, zone = zone, targetWeekMonday = mondayEpochDay,
                gold = 60_000, stamina = 90, clean = 90,
                courses = snap.courses,
            ),
        )
        val monDec = monPlan.decision as io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.RankDecision.DispatchStudy
        assertEquals("rank-short-20", monDec.course.v2701EventId)
    }

    @Test
    fun v2701PresetAndCustomScheduleAdaptToDynamicWorkDurationsWithoutStallingOrWastingTickets() {
        // 1) 最优排班「金币优先·最优排班」满 8h 疲劳后步骤写着 dur=45，但 v2701 动态委托只有 30m 蓝单 & 60m 金单（无 45m）
        val offer30Blue = io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer(
            eventId = "dyn-30-blue", name = "短蓝委托", quality = 2, durationText = "30分钟", durationSec = 1800L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("体力", 5), io.github.juwanhwang.autoqqpet.pet.V2701CostItem("清洁", 2)),
            rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("gold", "金币", 200, rewardType = 1), io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("work_credit", "工分", 30)),
        )
        val offer60Gold = io.github.juwanhwang.autoqqpet.pet.V2701WorkOffer(
            eventId = "dyn-60-gold", name = "高薪金委托", quality = 4, durationText = "60分钟", durationSec = 3600L,
            costs = listOf(io.github.juwanhwang.autoqqpet.pet.V2701CostItem("体力", 10), io.github.juwanhwang.autoqqpet.pet.V2701CostItem("清洁", 4)),
            rewards = listOf(io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("gold", "金币", 640, rewardType = 1), io.github.juwanhwang.autoqqpet.pet.V2701RewardItem("work_credit", "工分", 72)),
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 2000, stamina = 90, clean = 90, fatigueMin = 480,
            courses = emptyList(),
            jobs = listOf(offer30Blue.toJobInfo(6L), offer60Gold.toJobInfo(6L)),
            biscuits = 10, soap = 10, studyWorkTired = true,
        )
        val schPlanner = io.github.juwanhwang.autoqqpet.optimizer.SchedulePlanner(
            io.github.juwanhwang.autoqqpet.optimizer.DayPlanner(io.github.juwanhwang.autoqqpet.pet.Attr.STRENGTH),
        )
        val goldPreset = io.github.juwanhwang.autoqqpet.pet.Schedule.presetSchedule(io.github.juwanhwang.autoqqpet.pet.Schedule.PRESET_GOLD_SAFE)
        val res = schPlanner.decide(
            goldPreset, 0,
            { st -> io.github.juwanhwang.autoqqpet.pet.Schedule.presetProgress(st, 0 to 0, totalFatigueMin = 480) },
            snap, maxDurationMin = 300,
        )
        // 不得因无 45m 委托报 NO_SUCH_SUB 停摆
        assertEquals(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, res.decision.kind)
        assertEquals(io.github.juwanhwang.autoqqpet.optimizer.BlockReason.NONE, res.blocked)

        // 2) WorkOfferPolicy 在「已有达标金单 + 非硬性时长偏好」下绝不白烧刷新券
        var refreshCalls = 0
        val wCat = io.github.juwanhwang.autoqqpet.pet.V2701WorkCatalog(
            careerName = "云朵梦舍", careerType = 6L, freeRefreshLeft = 2, refreshTicketCount = 10,
            offers = listOf(offer30Blue, offer60Gold),
        )
        val session = WorkOfferPolicy.runSession(
            initial = wCat,
            cfg = WorkOfferPolicy.Config(
                refreshEnabled = true, freeRefreshEnabled = true, ticketRefreshEnabled = true,
                strategy = WorkOfferPolicy.Strategy.NET_GOLD_HR, minQuality = WorkOfferPolicy.MinQuality.GOLD,
            ),
            ctx = WorkOfferPolicy.Context(preferredDurationMin = 45),
            refresh = { refreshCalls++; WorkOfferPolicy.RefreshOutcome.Ok(wCat) },
        )
        assertEquals(0, refreshCalls)
        assertEquals("dyn-60-gold", session.chosen?.eventId)

        // 3) JobCatalog v2701 打工目录编解码无损 + SettingsRegistry 职业提示走新版口径
        val tiers = io.github.juwanhwang.autoqqpet.pet.JobCatalog.ofV2701WorkCatalog(wCat)
        val decoded = io.github.juwanhwang.autoqqpet.pet.JobCatalog.decode(io.github.juwanhwang.autoqqpet.pet.JobCatalog.encode(tiers))
        assertEquals(2, decoded.size)
        assertTrue(decoded.all { it.isV2701 })
        assertEquals(640, decoded.first { it.eventId == "dyn-60-gold" }.goldBase)
        assertEquals(4, decoded.first { it.eventId == "dyn-60-gold" }.quality)
        val sp = ctx.getSharedPreferences("v2701_test_settings", Context.MODE_PRIVATE)
        sp.edit().putString(io.github.juwanhwang.autoqqpet.pet.JobCatalog.KEY_CATALOG, io.github.juwanhwang.autoqqpet.pet.JobCatalog.encode(tiers)).commit()
        val note = SettingsRegistry.careerNote(sp)
        assertNotNull(note)
        assertTrue("v2701 职业提示应展示新版动态委托与金币：$note", note!!.contains("新版动态委托") && note.contains("云朵梦舍"))
    }

    @Test
    fun v2701AutoHireFallsBackToSoloWhenHireeBoardUnplayableWithoutBurningTickets() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("autoqqpet_daily", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "30001"

        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
            override fun cancel() = Unit
        }

        // 带好友「球球」(pet_qiuqiu) 查 0x9fc2_0：全部委托 canDo=false, hireeNeedCare=true（且 240m 标疲劳）
        val hireeBlockedCatalog = pb {
            str(1, "画师"); num(8, 1); num(9, 400); num(21, 1) // freeRefreshLeft=1
            msg(20) {
                msg(1) { num(1, 6); msg(2) { num(5, 24) } } // 24 张刷新券
                num(7, 357)
            }
            msg(10) {
                str(1, "手绘贺卡"); str(3, "paint-10"); num(6, 2); num(7, 600)
                msg(10) {
                    str(13, "10分钟")
                    msg(12) { msg(2) { str(1, "gold"); str(2, "金币"); num(4, 74); num(10, 1) } }
                    msg(30) { num(21, 1); num(22, 0); str(24, "不可打工") } // hireeNeedCare=1, canDo=0
                }
            }
            msg(10) {
                str(1, "临摹古画"); str(3, "paint-240"); num(6, 2); num(7, 14400)
                msg(10) {
                    str(13, "240分钟"); num(20, 1) // 240m 跨 8h 线标疲劳
                    msg(12) { msg(2) { str(1, "gold"); str(2, "金币"); num(4, 872); num(10, 1) } }
                    msg(30) { num(21, 1); num(22, 0); str(24, "不可打工") }
                }
            }
        }
        // 独自查 0x9fc2_0（hiredPetId=""）：全部可执行，含达标金单「美术课助教」
        val soloCatalog = pb {
            str(1, "画师"); num(8, 1); num(9, 400); num(21, 1)
            msg(20) {
                msg(1) { num(1, 6); msg(2) { num(5, 24) } }
                num(7, 357)
            }
            msg(10) {
                str(1, "美术课助教"); str(3, "paint-45-gold"); num(6, 4); num(7, 2700)
                msg(10) {
                    str(13, "45分钟")
                    msg(11) { msg(2) { str(1, "体力"); num(3, -10L) }; msg(2) { str(1, "清洁"); num(3, -4L) } }
                    msg(12) {
                        msg(2) { str(1, "gold"); str(2, "金币"); num(4, 386); num(10, 1) }
                        msg(2) { str(1, "work_credit"); str(2, "工分"); num(4, 54); num(10, 2) }
                    }
                    msg(30) { num(22, 1); str(24, "去打工") }
                }
            }
        }

        var refreshPackets = 0
        var startedEventId = ""
        var startedHiredPetId = "UNSET"
        val queriedHireIds = mutableListOf<String>()

        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "30001"); str(8, "pet_owner") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb {
                        msg(1) { num(1, 0); num(2, 0); num(30, 4) }
                        msg(101) { num(1, 4) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.FRIEND_STATUS.name ->
                    // 0x9875 返回球球表面可雇（f2=1, f5=10）
                    cb.onResult(0, pb { num(2, 1); num(5, 10) }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.WORK_V2701_CATALOG.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    val doRefresh = ProtoBuf.firstVarint(req, 30, 0L) != 0L
                    if (doRefresh) refreshPackets++
                    val hiredPet = ProtoBuf.firstString(req, 3)
                    queriedHireIds += hiredPet
                    cb.onResult(0, if (hiredPet == "pet_qiuqiu") hireeBlockedCatalog else soloCatalog, null)
                }
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    startedEventId = ProtoBuf.firstString(req, 8)
                    val f4 = ProtoBuf.sub(req, 4)
                    startedHiredPetId = ProtoBuf.firstString(f4, 1)
                    cb.onResult(0, pb {
                        str(1, "6400_10_solo_ok")
                        msg(4) { num(1, 51); num(2, 2700); num(3, 2700); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }

        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val fPolicy = io.github.juwanhwang.autoqqpet.pet.FriendPolicy(ctx)
        // 预设「球球」为已建立可复用雇佣对象，复现真机每次都命中球球并卡死 1 小时的场景
        fPolicy.setActiveHire("38000052", "pet_qiuqiu")

        val rawJob = io.github.juwanhwang.autoqqpet.pet.SceneOption("美术课助教", 6411002L, true, duration = "45分钟", reward = "386", extra = "+54点")
        val jobInfo = io.github.juwanhwang.autoqqpet.pet.JobInfo(
            name = "美术课助教", subEventType = 6411002L, careerType = 1L,
            income = 386, incomeKnown = true, points = 54, staminaCost = 10, cleanCost = 4,
            durationMin = 45, durationSec = 2700L, credit = 54, canDo = true,
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 56121, stamina = 80, clean = 75, fatigueMin = 380,
            courses = emptyList(), jobs = listOf(jobInfo), biscuits = 0, soap = 0,
            rawJobs = listOf(rawJob),
        )
        val cfg = RunnerConfig(
            solverMode = true,
            autoGoal = io.github.juwanhwang.autoqqpet.optimizer.AutoGoal.GOLD,
            autoHireFriend = true,
            workRefreshOn = true,
            workRefreshTicketOn = true,
            pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )
        val logs = mutableListOf<String>()
        val runner = AutoRunner(
            svc, DailyStore(ctx), null, fPolicy, sched, cfg, { logs += it },
            io.github.juwanhwang.autoqqpet.optimizer.Alerts(),
            RunnerView().apply { v2701Enabled = true },
        )

        val res = runner.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, "美术课助教", "最优调度", sub = 6411002L),
            snap,
        )
        assertEquals("好友不可随行时不得卡死 v2701-blocked，应自动退回独自开工", "started:work:美术课助教", res)
        assertEquals("绝不应对不可执行的好友板面烧刷新包", 0, refreshPackets)
        assertEquals("paint-45-gold", startedEventId)
        assertEquals("退回独自开工时 0x975e_1 不得再携带不可用的球球 petId", "", startedHiredPetId)
        assertTrue("应先查球球再退回独自查单: $queriedHireIds", queriedHireIds.contains("pet_qiuqiu") && queriedHireIds.contains(""))
        assertNull("不可随行的已复用雇佣应被清理，避免下轮反复撞墙", fPolicy.activeHire())
        assertTrue("日志应清晰记录跳过球球并改为独自开工: $logs", logs.any { it.contains("雇佣好友宠物需先照顾") } && logs.any { it.contains("自己直接开工") })
    }

    @Test
    fun startMainOwnerNeedCareAboveLowFloorFeedsPastServerThresholdAndStartsWork() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "30002"
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
            override fun cancel() = Unit
        }

        var stamina = 42
        var clean = 85
        var feedCount = 0
        var started = false

        fun catalogBytes(): ByteArray = pb {
            str(1, "画师"); num(8, 1); num(9, 400)
            msg(10) {
                str(1, "美术课助教"); str(3, "paint-45-care"); num(6, 4); num(7, 2700)
                msg(10) {
                    str(13, "45分钟")
                    msg(11) { msg(2) { str(1, "体力"); num(3, -10L) }; msg(2) { str(1, "清洁"); num(3, -4L) } }
                    msg(12) { msg(2) { str(1, "gold"); str(2, "金币"); num(4, 386); num(10, 1) } }
                    if (stamina < 60) {
                        msg(30) { num(20, 1); num(22, 0); str(24, "需要照顾") } // ownerNeedCare=1
                    } else {
                        msg(30) { num(22, 1); str(24, "去打工") }
                    }
                }
            }
        }

        fun f32(field: Int, v: Float): ByteArray {
            val bits = v.toRawBits()
            return byteArrayOf(
                ((field shl 3) or 5).toByte(),
                bits.toByte(),
                (bits shr 8).toByte(),
                (bits shr 16).toByte(),
                (bits shr 24).toByte(),
            )
        }

        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, _, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "30002"); str(8, "pet_care") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name ->
                    cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0); num(30, 4) }; msg(101) { num(1, 4) } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.DISPLAY.name ->
                    cb.onResult(0, pb {
                        msg(1) {
                            msg(1) { raw(f32(3, 90f)) }
                            msg(2) { raw(f32(3, stamina.toFloat())) }
                            msg(3) { raw(f32(3, clean.toFloat())) }
                            msg(4) { raw(f32(3, 90f)) }
                            msg(5) { raw(f32(3, 5000f)) }
                        }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.FEED_TIMES.name ->
                    cb.onResult(0, pb {
                        msg(4) { num(1, 20L); str(3, "饼干"); str(4, io.github.juwanhwang.autoqqpet.net.Proto.BISCUIT_FOOD_ID) }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.BATH_INVENTORY.name ->
                    cb.onResult(0, pb {
                        msg(1) { msg(1) { str(1, io.github.juwanhwang.autoqqpet.net.Proto.SOAP_ITEM_ID); num(2, 20L) } }
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.FEED.name -> {
                    feedCount++
                    stamina = (stamina + 10).coerceAtMost(100)
                    cb.onResult(0, pb { num(1, 0) }, null)
                }
                io.github.juwanhwang.autoqqpet.net.Commands.WORK_V2701_CATALOG.name ->
                    cb.onResult(0, catalogBytes(), null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    started = true
                    cb.onResult(0, pb {
                        str(1, "6400_10_after_care")
                        msg(4) { num(1, 51); num(2, 2700); num(3, 2700); num(4, System.currentTimeMillis() / 1000L) }
                    }, null)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }

        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val rawJob = io.github.juwanhwang.autoqqpet.pet.SceneOption("美术课助教", 6411002L, true, duration = "45分钟")
        val jobInfo = io.github.juwanhwang.autoqqpet.pet.JobInfo(
            name = "美术课助教", subEventType = 6411002L, careerType = 1L,
            income = 386, incomeKnown = true, points = 54, staminaCost = 10, cleanCost = 4,
            durationMin = 45, durationSec = 2700L, credit = 54, canDo = true,
        )
        // stamina=42 >= floor(30)+cost(10)=40，旧代码会直接跳过照顾并陷入 60s 无限「稍作休息」
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 5000, stamina = 42, clean = 85, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(jobInfo), biscuits = 20, soap = 20,
            rawJobs = listOf(rawJob),
        )
        val cfg = RunnerConfig(
            staminaFloor = 30, cleanFloor = 30, feedFullOn = false, autoBuySupplies = true,
            autoHireFriend = false, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )
        val runner = AutoRunner(
            svc, DailyStore(ctx), null, null, sched, cfg, {},
            io.github.juwanhwang.autoqqpet.optimizer.Alerts(),
            RunnerView().apply { v2701Enabled = true },
        )
        val res = runner.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, "美术课助教", "test", sub = 6411002L),
            snap,
        )
        assertEquals("应按服务端 ownerNeedCare 强制补给后成功开工，绝不卡稍作休息", "started:work:美术课助教", res)
        assertTrue("应实际执行喂食补给，feedCount=$feedCount", feedCount >= 2)
        assertTrue("应成功发出开工包", started)
    }

    @Test
    fun startMainRejectedWith135054ImmediatelyTakesOverRunningStoryInsteadOfSleeping() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "30003"
        val sched = object : io.github.juwanhwang.autoqqpet.optimizer.Scheduler {
            override fun scheduleAt(wallMillis: Long, tag: String) = Unit
            override fun scheduleAfter(delayMillis: Long, tag: String) = Unit
            override fun cancel() = Unit
        }

        var statusCalls = 0
        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, _, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "30003"); str(8, "pet_busy") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_STATUS.name -> {
                    statusCalls++
                    if (statusCalls == 1) {
                        // 写前探活瞬间为空闲
                        cb.onResult(0, pb { msg(1) { num(1, 0); num(2, 0) } }, null)
                    } else {
                        // 被 135054 拒后复查发现宠物已被抢先开跑
                        cb.onResult(0, pb {
                            msg(1) {
                                num(1, 51L); num(2, 1800L); num(3, 2700L)
                                num(4, System.currentTimeMillis() / 1000L - 900L); num(5, 1L)
                            }
                            str(2, "6400_10_hired_now")
                        }, null)
                    }
                }
                io.github.juwanhwang.autoqqpet.net.Commands.STORY_START.name -> {
                    val b = android.os.Bundle().apply { putString("data_error_msg", "宠物正在外出中") }
                    cb.onResult(135054, ByteArray(0), b)
                }
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }

        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val rawJob = io.github.juwanhwang.autoqqpet.pet.SceneOption("普通打工", 101L, true, duration = "45分钟")
        val jobInfo = io.github.juwanhwang.autoqqpet.pet.JobInfo(
            name = "普通打工", subEventType = 101L, careerType = 1L,
            income = 200, incomeKnown = true, points = 40, staminaCost = 5, cleanCost = 5,
            durationMin = 45, durationSec = 2700L, credit = 40, canDo = true,
        )
        val snap = io.github.juwanhwang.autoqqpet.optimizer.Snapshot(
            gold = 5000, stamina = 90, clean = 90, fatigueMin = 0,
            courses = emptyList(), jobs = listOf(jobInfo), biscuits = 10, soap = 10,
            rawJobs = listOf(rawJob),
        )
        val cfg = RunnerConfig(
            autoHireFriend = false, pkOn = false, sparkOn = false, sparkTonightOn = false,
            coinBagOn = false, encourageTimes = 0, workItemOn = false, hourglassOn = false,
        )
        val runner = AutoRunner(
            svc, DailyStore(ctx), null, null, sched, cfg, {},
            io.github.juwanhwang.autoqqpet.optimizer.Alerts(),
            RunnerView(),
        )
        val res = runner.startMain(
            io.github.juwanhwang.autoqqpet.optimizer.Decision(io.github.juwanhwang.autoqqpet.optimizer.Kind.WORK, "普通打工", "test", sub = 101L),
            snap,
        )
        assertTrue("135054 拒后复查到在跑任务应立刻接管，而非返回 start-failed 卡稍作休息，实际=$res", res.startsWith("busy:6400_10_hired_now"))
    }

    @Test
    fun hirePolicyRankedHireableSkipsV2701UnplayableHireeAndSelectsPlayableFriend() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean) = when (name) {
                "com.tencent.mobileqq.qqpet.delegate.m" -> StrictLinkedWorkHireTest.FakeDelegate::class.java
                "mqq.app.MobileQQ" -> StrictLinkedWorkHireTest.FakeAccount::class.java
                else -> super.loadClass(name, resolve)
            }
        }
        StrictLinkedWorkHireTest.FakeAccount.sMobileQQ.uin = "30004"

        StrictLinkedWorkHireTest.FakeDelegate.reply = { name, body, cb ->
            when (name) {
                io.github.juwanhwang.autoqqpet.net.Commands.OWN_PROFILE.name ->
                    cb.onResult(0, pb { msg(1) { str(1, "团子"); str(5, "30004"); str(8, "pet_rank") } }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.PK_FRIEND_LIST.name ->
                    cb.onResult(0, pb {
                        msg(1) {
                            msg(1) { str(1, "球球"); str(5, "80001"); str(8, "pet_bad_hire") }
                            msg(2) { num(1, 80001); str(2, "球球") }
                        }
                        msg(1) {
                            msg(1) { str(1, "小圆"); str(5, "80002"); str(8, "pet_good_hire") }
                            msg(2) { num(1, 80002); str(2, "小圆") }
                        }
                        num(3, 0)
                    }, null)
                io.github.juwanhwang.autoqqpet.net.Commands.WORK_V2701_CATALOG.name -> {
                    val req = ProtoBuf.parseMessage(body)
                    val partnerPetId = ProtoBuf.firstString(req, 3)
                    if (partnerPetId == "pet_bad_hire") {
                        // 高加成但 hireeNeedCare=1（全部 canDo=0）
                        cb.onResult(0, pb {
                            str(1, "画师"); num(8, 1); num(9, 400)
                            msg(10) {
                                str(1, "美术课助教"); str(3, "bad-45"); num(6, 4); num(7, 2700)
                                msg(10) {
                                    str(13, "45分钟")
                                    msg(12) { msg(2) { str(1, "gold"); str(2, "金币"); num(4, 386); num(10, 1); num(12, 999) } }
                                    msg(30) { num(21, 1); num(22, 0); str(24, "需要照顾") }
                                }
                            }
                        }, null)
                    } else {
                        cb.onResult(0, pb {
                            str(1, "画师"); num(8, 1); num(9, 400)
                            msg(10) {
                                str(1, "美术课助教"); str(3, "good-45"); num(6, 4); num(7, 2700)
                                msg(10) {
                                    str(13, "45分钟")
                                    msg(12) { msg(2) { str(1, "gold"); str(2, "金币"); num(4, 386); num(10, 1); num(12, 120) } }
                                    msg(30) { num(22, 1); str(24, "去打工") }
                                }
                            }
                        }, null)
                    }
                }
                io.github.juwanhwang.autoqqpet.net.Commands.FRIEND_STATUS.name ->
                    cb.onResult(0, pb { num(2, 1); num(5, 10) }, null)
                else -> cb.onResult(0, ByteArray(0), null)
            }
        }

        val svc = io.github.juwanhwang.autoqqpet.pet.QQPetService(io.github.juwanhwang.autoqqpet.pet.QQPetBridge(loader))
        svc.ensurePetId()
        val ranked = io.github.juwanhwang.autoqqpet.pet.HirePolicy.rankedHireable(
            service = svc,
            policy = null,
            selfUin = "30004",
            targetCareer = 1L,
            targetDurationMin = 45,
        )
        assertEquals("排位阶段必须剔除 v2701 不可随行好友，仅保留可随行好友", listOf("80002"), ranked.map { it.uin })
    }
}

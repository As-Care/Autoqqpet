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
        ds.setPending("6400_10_sid", "work", 1_798_002_700_000L, 45, durationSec = 2700L, name = "造梦师")
        assertEquals(0L, ds.pendingDeductedSec())
        assertEquals(0, ds.pendingHourglassUsed())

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
            SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key,
            SettingKeys.HOURGLASS_RESERVE.key,
            SettingKeys.HOURGLASS_MAX_PER_TASK.key,
        )
        assertEquals(15, v2701Keys.size)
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

        // 开启沙漏并切换策略 → min_remain 专属项按策略显隐
        stateBools[SettingKeys.HOURGLASS_ON.key] = true
        assertTrue(setting(SettingKeys.HOURGLASS_SCOPE.key).visible(env))
        assertTrue(setting(SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key).visible(env))
        stateStrings[SettingKeys.HOURGLASS_STRATEGY.key] = "burn_all"
        assertFalse(setting(SettingKeys.HOURGLASS_MIN_REMAIN_MIN.key).visible(env))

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
}

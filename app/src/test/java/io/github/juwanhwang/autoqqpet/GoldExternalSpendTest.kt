package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.DailyReport
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.screens.EarningsCard
import io.github.juwanhwang.autoqqpet.ui.screens.EarningsHero
import io.github.juwanhwang.autoqqpet.ui.screens.YesterdayCard
import io.github.juwanhwang.autoqqpet.ui.theme.AevumTheme
import io.github.juwanhwang.autoqqpet.ui.theme.LocalReducedMotion
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 大额活动/抽奖金币统计优化专项回归测试：
 * 覆盖三本独立账（真实起步 / 场外支出无上限累加 / 求解器底线）、等效平滑曲线、
 * 连续多发大额抽奖、模块自家与职业解锁花费免误判、昨日归档与 30 天趋势、
 * 跨天清零、中途升级迁移、同日备份合并与主页卡片展示。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2400dp")
class GoldExternalSpendTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences(DailyStore.LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun singleLargeLotteryPreservesNetDeltaRawStartAndSmoothCurve() {
        val daily = DailyStore(ctx)
        val t0 = 1_735_000_000_000L

        assertEquals(0, daily.noteGold(12_000, now = t0))
        assertEquals(0, daily.noteGold(18_000, now = t0 + 600_000L))
        // 抽 16666 大额圣诞活动，余额从 18000 掉到 1334
        assertEquals(16_666, daily.noteGold(1_334, now = t0 + 1_200_000L))

        assertEquals(12_000, daily.goldRawStart())
        assertEquals(16_666, daily.goldExternalOut())
        assertEquals(6_000, daily.goldNetDelta(1_334))
        assertEquals(0, daily.goldStart()) // 求解器底线：max(0, 12000 - 16666) = 0
        assertEquals(listOf(12_000, 18_000, 18_000), daily.goldCurve().map { it.second })

        // 今日实时报告口径一致
        val rep = JSONObject(daily.todayReport(1_334))
        assertEquals(12_000, rep.getInt("gold_start"))
        assertEquals(1_334, rep.getInt("gold_end"))
        assertEquals(16_666, rep.getInt("gold_external_out"))
        assertEquals(6_000, rep.getInt("gold_delta"))
        assertTrue(DailyReport.oneLine(rep.toString()).contains("金币+6000 场外-16666"))
    }

    @Test
    fun consecutiveTwoLargeLotteriesKeepExactDailyProfit() {
        val daily = DailyStore(ctx)
        val t0 = 1_735_000_000_000L

        // 今早 30000 起步 -> 挂机赚 8000 到 38000 -> 第一发抽 16666 剩 21334
        // -> 再挂机赚 2000 到 23334 -> 第二发再抽 16666 剩 6668
        // 真实挂机总净赚应为 +10000，累计场外支出 33332，求解器底线 = max(0, 30000 - 33332) = 0
        assertEquals(0, daily.noteGold(30_000, now = t0))
        assertEquals(0, daily.noteGold(38_000, now = t0 + 600_000L))
        assertEquals(16_666, daily.noteGold(21_334, now = t0 + 1_200_000L))
        assertEquals(0, daily.noteGold(23_334, now = t0 + 1_800_000L))
        assertEquals(16_666, daily.noteGold(6_668, now = t0 + 2_400_000L))

        assertEquals(30_000, daily.goldRawStart())
        assertEquals(33_332, daily.goldExternalOut())
        assertEquals(10_000, daily.goldNetDelta(6_668))
        assertEquals(0, daily.goldStart())
        assertEquals(listOf(30_000, 38_000, 38_000, 40_000, 40_000), daily.goldCurve().map { it.second })
    }

    @Test
    fun moduleSpendAndJobAutoUnlockAreNotCountedAsExternalSpend() {
        val daily = DailyStore(ctx, unlockOwner = { "100:A" })
        val t0 = 1_735_000_000_000L

        assertEquals(0, daily.noteGold(20_000, now = t0))

        // 1) 模块自家消费（买补给/学费）500
        daily.noteModuleGoldSpend(500)
        assertEquals(0, daily.noteGold(19_500, now = t0 + 600_000L))
        assertEquals(0, daily.goldExternalOut())
        assertEquals(20_000, daily.goldRawStart())
        assertEquals(20_000, daily.goldStart())
        assertEquals(-500, daily.goldNetDelta(19_500))

        // 2) 职业自动解锁花费 2000
        daily.addJobUnlockSpend(2_000L)
        assertEquals(0, daily.noteGold(17_500, now = t0 + 1_200_000L))
        assertEquals(0, daily.goldExternalOut())
        assertEquals(20_000, daily.goldStart())
        assertEquals(-2_500, daily.goldNetDelta(17_500))

        // 3) 混合：模块花 300 + 场外抽活动 16666（总跌 16966，到 534）
        daily.noteModuleGoldSpend(300)
        assertEquals(16_666, daily.noteGold(534, now = t0 + 1_800_000L))
        assertEquals(16_666, daily.goldExternalOut())
        assertEquals(20_000, daily.goldRawStart())
        assertEquals(3_334, daily.goldStart()) // 20000 - 16666 = 3334
        // 净变化 = (534 - 20000) + 16666 = -2800（恰好是模块自家花掉的 500 + 2000 + 300）
        assertEquals(-2_800, daily.goldNetDelta(534))
    }

    @Test
    fun archiveReportAnd30DayHistoryKeepAccurateGoldDeltaAndRollDayClearsKeys() {
        val sp = ctx.getSharedPreferences(DailyStore.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val daily = DailyStore(ctx)
        val t0 = 1_735_000_000_000L

        daily.noteGold(12_000, now = t0)
        daily.noteGold(18_000, now = t0 + 600_000L)
        daily.noteGold(1_334, now = t0 + 1_200_000L)

        // 把存量 day 拨回昨天以触发 rollDayIfNeeded() 归档与清零
        val yesterday = Day.today() - 1
        sp.edit().putInt("day", yesterday).commit()

        // 触发跨天：先归档昨日报告与 30 天历史，再清零今日三本账
        assertEquals(-1, daily.goldRawStart())
        assertEquals(0, daily.goldExternalOut())
        assertEquals(-1, daily.goldStart())
        assertFalse(sp.contains("gold.raw_start"))
        assertFalse(sp.contains("gold.ext_out"))
        assertFalse(sp.contains("gold.start"))
        assertFalse(sp.contains("gold.last"))

        val archived = JSONObject(daily.lastReport())
        assertEquals(12_000, archived.getInt("gold_start"))
        assertEquals(1_334, archived.getInt("gold_end"))
        assertEquals(16_666, archived.getInt("gold_external_out"))
        assertEquals(6_000, archived.getInt("gold_delta"))

        val history = JSONArray(daily.reportHistory())
        assertEquals(1, history.length())
        val histItem = history.getJSONObject(0)
        assertEquals(6_000, histItem.getInt("gold_delta"))
        assertEquals(16_666, histItem.getInt("gold_external_out"))

        // 验证 FullSnapshot 正确解析归档历史与昨日报告
        val snap = FullSnapshot.parse(
            JSONObject()
                .put("v", 2)
                .put("at", t0)
                .put("report_last", archived)
                .put("report_history", history)
                .toString(),
        )
        assertNotNull(snap)
        assertEquals(6_000L, snap!!.yesterday!!.goldDelta)
        assertEquals(16_666L, snap.yesterday!!.goldExternalOut)
        assertEquals(6_000L, snap.reportHistory.first().goldDelta)
        assertEquals(16_666L, snap.reportHistory.first().goldExternalOut)
    }

    @Test
    fun midDayUpgradeMigrationFromLegacyGoldStartWorksSeamlessly() {
        val sp = ctx.getSharedPreferences(DailyStore.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        // 模拟旧版 v2.2.27 当天已运行：只有 gold.start / gold.last，没有 gold.raw_start / gold.ext_out
        sp.edit()
            .putInt("day", Day.today())
            .putInt("gold.start", 12_000)
            .putInt("gold.last", 18_000)
            .putString("gold_curve", "1735000000:12000;1735000600:18000")
            .commit()

        val daily = DailyStore(ctx)
        // 升级后首次读（还没跑 noteGold）：goldRawStart 自动回退到 gold.start，净变化逻辑自洽
        assertEquals(12_000, daily.goldRawStart())
        assertEquals(0, daily.goldExternalOut())
        assertEquals(6_000, daily.goldNetDelta(18_000))

        // 随后用户抽 16666 剩 1334：自动迁移 gold.raw_start=12000，累计 gold.ext_out=16666
        assertEquals(16_666, daily.noteGold(1_334, now = 1_735_001_200_000L))
        assertEquals(12_000, sp.getInt("gold.raw_start", -1))
        assertEquals(16_666, sp.getInt("gold.ext_out", -1))
        assertEquals(0, daily.goldStart())
        assertEquals(12_000, daily.goldRawStart())
        assertEquals(6_000, daily.goldNetDelta(1_334))
        assertEquals(listOf(12_000, 18_000, 18_000), daily.goldCurve().map { it.second })
    }

    @Test
    fun adoptDailyMergesExternalOutAndEarlierRawStartWithoutDoubleCounting() {
        val daily = DailyStore(ctx)
        val t0 = 1_735_000_000_000L

        // 本地已观测到今早 12000 -> 18000 -> 抽 16666 剩 1334
        daily.noteGold(12_000, now = t0)
        daily.noteGold(18_000, now = t0 + 600_000L)
        daily.noteGold(1_334, now = t0 + 1_200_000L)
        daily.increment("pk")

        // 同日较旧主存备份到达（抽奖前，ext_out=0, gold.last=18000）
        val olderBackup = JSONObject()
            .put("day", Day.today())
            .put("counts", "pk:1")
            .put("gold.raw_start", 12_000)
            .put("gold.start", 12_000)
            .put("gold.start.at", t0)
            .put("gold.ext_out", 0)
            .put("gold.last", 18_000)
        daily.adoptDaily(olderBackup)

        // 必须保留较大 gold.ext_out=16666、求解器底线=0，且后续再读 1334 不重复扣减
        assertEquals(12_000, daily.goldRawStart())
        assertEquals(16_666, daily.goldExternalOut())
        assertEquals(0, daily.goldStart())
        assertEquals(0, daily.noteGold(1_334, now = t0 + 1_800_000L))
        assertEquals(16_666, daily.goldExternalOut())
        assertEquals(6_000, daily.goldNetDelta(1_334))
    }

    @Test
    fun homeCardsDisplayExternalSpendNoteAndRawStart() {
        val earnings = FullSnapshot.Earnings(
            day = "2026-12-24",
            counts = mapOf("study" to 2, "work" to 4),
            studyWorkMin = 270,
            adventureMin = 30,
            goldStart = 12_000L,
            goldNow = 1_334L,
            goldDelta = 6_000L,
            hireSpent = 0,
            rewards = listOf("金币" to 6_000L),
            curve = listOf(1_735_000_000_000L to 12_000L, 1_735_000_600_000L to 18_000L, 1_735_001_200_000L to 18_000L),
            goldExternalOut = 16_666L,
        )
        val yesterday = FullSnapshot.DayReport(
            day = "2026-12-23",
            study = 3,
            work = 5,
            adventure = 10,
            pk = 2,
            pkWin = 2,
            hire = 0,
            hireSpent = 0,
            friendCare = 0,
            coinbag = 0,
            studyWorkMin = 360,
            adventureMin = 20,
            goldDelta = 6_000L,
            goldEnd = 1_334L,
            rewards = listOf("工分" to 200L),
            goldExternalOut = 16_666L,
        )

        compose.setContent {
            AevumTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Column {
                        EarningsCard(earnings, hero = EarningsHero.GOLD)
                        YesterdayCard(yesterday)
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("今早 12000 起步 · 场外/活动支出 16666（已剔除）").assertExists()
        compose.onNodeWithText("PK 2 场赢 2 · 场外/活动支出 16666（已剔除）").assertExists()
    }
}

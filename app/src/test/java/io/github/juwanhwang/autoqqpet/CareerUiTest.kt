package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.keepalive.KeepAliveService
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.AlertActions
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import io.github.juwanhwang.autoqqpet.ui.data.CareerSnap
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.PetSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.Phase
import io.github.juwanhwang.autoqqpet.ui.screens.EarningsHero
import io.github.juwanhwang.autoqqpet.ui.screens.careerAlertTitle
import io.github.juwanhwang.autoqqpet.ui.screens.earningsHero
import io.github.juwanhwang.autoqqpet.ui.screens.idleStageLookSpec
import io.github.juwanhwang.autoqqpet.ui.screens.stagePhase
import io.github.juwanhwang.autoqqpet.ui.settings.Choice
import io.github.juwanhwang.autoqqpet.ui.settings.Group
import io.github.juwanhwang.autoqqpet.ui.settings.NumberSetting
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CareerUiTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).clearBroadcastIntents()
    }

    @Test
    fun fullSnapshotParsesCompleteCareerPayloadRoundTrip() {
        val plannerSnap = CareerPlanner.CareerProgressSnapshot(
            at = 1_700_000_000_123L,
            target = "all_in_one",
            phase = "hidden",
            activeAttr = "力量",
            activeName = "武术家",
            reason = "冲刺武术家（力量 1280）→ 力量觉醒课",
            hidden = listOf(
                CareerPlanner.HiddenProgress(
                    type = 5, name = "武术家", attr = "力量", cur = 1280L,
                    unlocked = false, active = true, canUnlock = false, price = 1000L,
                ),
                CareerPlanner.HiddenProgress(
                    type = 6, name = "梦境旅人", attr = "智力", cur = 900L,
                    unlocked = true, active = false, canUnlock = false, price = 1000L,
                ),
                CareerPlanner.HiddenProgress(
                    type = 7, name = "大明星", attr = "魅力", cur = 650L,
                    unlocked = false, active = false, canUnlock = true, price = 2000L,
                ),
            ),
            master = CareerPlanner.MasterProgress(
                name = "万象宗师",
                unlocked = false,
                canUnlock = false,
                price = 80_000L,
                strength = 1280L,
                intel = 900L,
                charm = 650L,
                goal = 2500L,
            ),
            unlock = CareerPlanner.UnlockSummary(
                enabled = true,
                scope = "all",
                todaySpent = 3000L,
                todayCount = 2,
                pendingCount = 1,
                lastText = "已解锁 梦境旅人（1000 金币）",
                lastAt = 1_700_000_000_000L,
            ),
        )
        val raw = JSONObject()
            .put("v", 2)
            .put("at", 1_700_000_000_999L)
            .put("career", plannerSnap.toJson())
            .toString()

        val full = FullSnapshot.parse(raw)
        assertNotNull(full)
        val c = full!!.career
        assertNotNull(c)
        assertEquals(1_700_000_000_123L, c!!.at)
        assertEquals("all_in_one", c.target)
        assertEquals("hidden", c.phase)
        assertEquals("力量", c.activeAttr)
        assertEquals("武术家", c.activeName)
        assertEquals("冲刺武术家（力量 1280）→ 力量觉醒课", c.reason)

        assertEquals(3, c.hidden.size)
        assertEquals(5, c.hidden[0].type)
        assertEquals("武术家", c.hidden[0].name)
        assertEquals("力量", c.hidden[0].attr)
        assertEquals(1280L, c.hidden[0].cur)
        assertFalse(c.hidden[0].unlocked)
        assertTrue(c.hidden[0].active)
        assertFalse(c.hidden[0].canUnlock)
        assertEquals(1000L, c.hidden[0].price)

        assertTrue(c.hidden[1].unlocked)
        assertTrue(c.hidden[2].canUnlock)
        assertEquals(2000L, c.hidden[2].price)

        val m = c.master
        assertNotNull(m)
        assertEquals("万象宗师", m!!.name)
        assertFalse(m.unlocked)
        assertFalse(m.canUnlock)
        assertEquals(80_000L, m.price)
        assertEquals(1280L, m.strength)
        assertEquals(900L, m.intel)
        assertEquals(650L, m.charm)
        assertEquals(2500L, m.goal)

        assertTrue(c.unlock.enabled)
        assertEquals("all", c.unlock.scope)
        assertEquals(3000L, c.unlock.todaySpent)
        assertEquals(2, c.unlock.todayCount)
        assertEquals(1, c.unlock.pendingCount)
        assertEquals("已解锁 梦境旅人（1000 金币）", c.unlock.lastText)
        assertEquals(1_700_000_000_000L, c.unlock.lastAt)
    }

    @Test
    fun legacyCareerFormattingCannotReachProgressAlertsOrNotifications() {
        val style = "[](mqqapi://markdown/html?tag=font&state=start&color=3C3C45C2&size=14)"
        val oldText = "三属性已满 2500，万象宗师暂未开放解锁（${style}力量>?），等待就绪或手动解锁"
        val raw = """{
            "career":{"at":123,"phase":"waiting_unlock","target":"master","reason":"$oldText",
              "master":{"name":"${style}万象宗师","points_text":"小乞丐 2 星 · 工分 3801/4400（目标为估算值）"},
              "unlock":{"last_text":"已解锁 [武术家](mqqapi://x)"}},
            "alerts":[{"id":"career_done","at":123,"text":"$oldText"}]
        }"""
        val full = FullSnapshot.parse(raw)!!
        val career = full.career!!
        assertTrue(career.reason.contains("小乞丐"))
        assertEquals("万象宗师", career.master!!.name)
        assertTrue(career.master.pointsText.contains("3801/4400"))
        assertEquals("已解锁 武术家", career.unlock.lastText)
        assertEquals(career.reason, full.alerts.single().text)
        assertEquals(career.reason, KeepAliveService.extractCareerAlert(raw)!!.second)
        assertFalse(full.toString().contains("mqqapi"))
        assertFalse(career.reason.contains("?"))
        val truncated = FullSnapshot.parse(raw.replace(oldText, "解锁被拒 [](mqqapi://markdown/html?tag=fo"))!!
        assertFalse(truncated.toString().contains("mqqapi"))
        assertTrue(truncated.career!!.reason.isNotBlank())
    }

    @Test
    fun switchedTargetNeverInheritsPreviousBadgeReasonActiveAttributeOrAlert() {
        val old = FullSnapshot.parse("""{
            "career":{"at":123,"target":"hidden","phase":"done","reason":"三隐藏已全部解锁",
                "active_attr":"力量","unlock":{"today_count":2}},
            "alerts":[{"id":"career_done","text":"三隐藏已全部解锁"},{"id":"spark","text":"火花"}]
        }""")!!
        assertEquals("done", old.forCareerTarget("hidden").career!!.phase)
        for (target in listOf("master", "all_in_one")) {
            val filtered = old.forCareerTarget(target)
            val progress = filtered.career!!
            assertEquals("syncing", progress.phase)
            assertEquals("", progress.activeAttr)
            assertEquals(0L, progress.at)
            assertEquals(2, progress.unlock.todayCount)
            assertEquals("spark", filtered.alerts.single().id)
            val snap = PetSnapshot.EMPTY.copy(mode = "career", careerTarget = target, career = progress)
            assertEquals("同步职业进度", idleStageLookSpec(snap, 124).first)
            assertFalse(progress.reason.contains("已全部解锁"))
        }
        val fresh = old.copy(career = old.career!!.copy(target = "master", phase = "work"))
        assertEquals("work", fresh.forCareerTarget("master").career!!.phase)
        assertEquals("syncing", fresh.forCareerTarget("hidden").career!!.phase)
    }

    @Test
    fun fullSnapshotHandlesMissingNullAndMalformedCareerGracefully() {
        val missing = FullSnapshot.parse("""{"v":2,"at":100}""")
        assertNotNull(missing)
        assertNull(missing!!.career)

        val nullCareer = FullSnapshot.parse("""{"v":2,"at":100,"career":null}""")
        assertNotNull(nullCareer)
        assertNull(nullCareer!!.career)

        val stringCareer = FullSnapshot.parse("""{"v":2,"at":100,"career":"broken"}""")
        assertNotNull(stringCareer)
        assertNull(stringCareer!!.career)

        val arrayCareer = FullSnapshot.parse("""{"v":2,"at":100,"career":[1,2,3]}""")
        assertNotNull(arrayCareer)
        assertNull(arrayCareer!!.career)

        val emptyObjCareer = FullSnapshot.parse("""{"v":2,"at":100,"career":{}}""")
        assertNotNull(emptyObjCareer)
        assertNull(emptyObjCareer!!.career)

        val partialMalformedInner = FullSnapshot.parse(
            """{"v":2,"at":100,"career":{"at":99,"target":"hidden","phase":"hidden","hidden":["bad",{"type":5,"name":"武术家","attr":"力量","cur":10}],"master":"bad","unlock":123}}""",
        )
        assertNotNull(partialMalformedInner)
        val c = partialMalformedInner!!.career
        assertNotNull(c)
        assertEquals(1, c!!.hidden.size)
        assertEquals("武术家", c.hidden.single().name)
        assertNull(c.master)
        assertFalse(c.unlock.enabled)
        assertEquals("target", c.unlock.scope)
    }

    @Test
    fun copyExposesCareerModeAndLabels() {
        assertEquals(
            listOf("preset", "auto", "career", "rank", "only", "custom", "card"),
            Copy.homeModes.map { it.key },
        )
        val careerMode = Copy.homeModes.first { it.key == "career" }
        assertEquals("开职业", careerMode.label)
        assertTrue(careerMode.detail.isNotBlank())
        assertEquals("开职业", Copy.modeLabel("career"))

        assertEquals(listOf("hidden", "master", "all_in_one"), Copy.careerTargets.map { it.key })
        assertEquals(listOf("三隐藏", "万象宗师", "一条龙"), Copy.careerTargets.map { it.label })
        assertEquals(listOf("prev", "preset", "auto", "only", "custom", "notify"), Copy.careerAfterDoneOptions.map { it.key })
        assertEquals("切回原模式（最优排班）", Copy.careerAfterDoneLabel("prev", "preset"))
        assertEquals("切回原模式", Copy.careerAfterDoneLabel("prev", "career"))
        assertEquals(listOf("target", "all"), Copy.careerUnlockScopes.map { it.key })
        assertEquals(listOf("仅冲刺目标", "全部1~4层"), Copy.careerUnlockScopes.map { it.label })
        assertEquals(EarningsHero.ATTR, earningsHero("career", "gold"))
    }

    @Test
    fun settingsRegistryExposesAutoUnlockUnderPlanAndHidesPrevMode() {
        val planSettings = SettingsRegistry.all.filter { it.group == Group.PLAN }

        val unlockToggle = planSettings.filterIsInstance<Toggle>()
            .firstOrNull { it.key == SettingKeys.JOB_AUTO_UNLOCK_ON.key }
        assertNotNull("JOB_AUTO_UNLOCK_ON 必须在 Group.PLAN 下", unlockToggle)
        assertNotNull("JOB_AUTO_UNLOCK_ON 必须带开启确认弹窗 confirmOn", unlockToggle!!.confirmOn)
        assertFalse(unlockToggle.default)

        val scopeChoice = planSettings.filterIsInstance<Choice>()
            .firstOrNull { it.key == SettingKeys.JOB_AUTO_UNLOCK_SCOPE.key }
        assertNotNull("JOB_AUTO_UNLOCK_SCOPE 必须在 Group.PLAN 下", scopeChoice)
        assertEquals(listOf("target", "all"), scopeChoice!!.options.map { it.value })

        val maxSingle = planSettings.filterIsInstance<NumberSetting>()
            .firstOrNull { it.key == SettingKeys.JOB_UNLOCK_MAX_SINGLE.key }
        assertNotNull("JOB_UNLOCK_MAX_SINGLE 必须在 Group.PLAN 下", maxSingle)
        assertEquals(0, maxSingle!!.unlimitedValue)
        assertEquals("不限", maxSingle.summaryOf(0))

        val maxDaily = planSettings.filterIsInstance<NumberSetting>()
            .firstOrNull { it.key == SettingKeys.JOB_UNLOCK_MAX_DAILY.key }
        assertNotNull("JOB_UNLOCK_MAX_DAILY 必须在 Group.PLAN 下", maxDaily)
        assertEquals(0, maxDaily!!.unlimitedValue)
        assertEquals("不限", maxDaily.summaryOf(0))

        val modeChoice = planSettings.filterIsInstance<Choice>()
            .firstOrNull { it.key == SettingKeys.ADV_MODE.key }
        assertNotNull(modeChoice)
        assertTrue(modeChoice!!.options.any { it.value == "career" && it.label == "开职业" })

        assertTrue(
            "CAREER_PREV_MODE 为内部键，不应暴露在 SettingsRegistry.all",
            SettingsRegistry.all.none { it.id == SettingKeys.CAREER_PREV_MODE.key },
        )
    }

    @Test
    fun alertActionsHandlesCareerDoneSafely() {
        val btns = AlertActions.forId("career_done")
        assertEquals(listOf(AlertActions.Act.OPEN_QQ, AlertActions.Act.DISMISS), btns.map { it.act })
        assertTrue(btns.all { it.label.isNotBlank() })
        assertTrue(AlertActions.hasDismiss(btns))

        assertEquals("开职业完成 · 已自动切换", careerAlertTitle("三隐藏职业已达成，已自动切换为最优排班"))
        assertEquals("开职业等待手动解锁", careerAlertTitle("武术家解锁条件已满足，等待手动解锁"))
        assertEquals("职业自动解锁受上限暂停", careerAlertTitle("万象宗师费用超出单次上限，已暂停自动解锁"))
        assertEquals("职业自动解锁受阻", careerAlertTitle("大明星解锁被服务端拒绝（ret=-1）"))
        assertEquals("开职业目标已达成", careerAlertTitle("三隐藏职业已全部解锁，仅提醒"))
        assertEquals("开职业进度提醒", careerAlertTitle("职业树状态更新"))
    }

    @Test
    fun backendRecordsPrevModeWhenSwitchingToCareerAndSyncsOptions() {
        val backend = Backend(app)
        backend.setMode("preset")
        assertEquals("preset", backend.mode)

        backend.setMode("career")
        assertEquals("career", backend.mode)
        assertEquals("preset", backend.careerPrevMode)

        // 已在 career 模式下再次 setMode("career") 不得覆盖 prevMode
        backend.setMode("career")
        assertEquals("preset", backend.careerPrevMode)

        backend.setCareerTarget("master")
        backend.setCareerAfterDone("notify")
        backend.setCareerHiddenPushTired(true)
        backend.setJobAutoUnlockOn(true)
        backend.setJobAutoUnlockScope("all")
        backend.setJobUnlockMaxSingle(20_000)
        backend.setJobUnlockMaxDaily(50_000)

        assertEquals("master", backend.careerTarget)
        assertEquals("notify", backend.careerAfterDone)
        assertTrue(backend.careerHiddenPushTired)
        assertTrue(backend.jobAutoUnlockOn)
        assertEquals("all", backend.jobAutoUnlockScope)
        assertEquals(20_000, backend.jobUnlockMaxSingle)
        assertEquals(50_000, backend.jobUnlockMaxDaily)

        val setopts = shadowOf(app).broadcastIntents
            .filter { it.getStringExtra("action") == Backend.SETOPT }
            .associate { it.getStringExtra("key") to it.getStringExtra("value") }
        assertEquals("preset", setopts[SettingKeys.CAREER_PREV_MODE.key])
        assertEquals("master", setopts[SettingKeys.CAREER_TARGET.key])
        assertEquals("notify", setopts[SettingKeys.CAREER_AFTER_DONE.key])
        assertEquals("true", setopts[SettingKeys.CAREER_HIDDEN_PUSH_TIRED.key])
        assertEquals("true", setopts[SettingKeys.JOB_AUTO_UNLOCK_ON.key])
        assertEquals("all", setopts[SettingKeys.JOB_AUTO_UNLOCK_SCOPE.key])
        assertEquals("20000", setopts[SettingKeys.JOB_UNLOCK_MAX_SINGLE.key])
        assertEquals("50000", setopts[SettingKeys.JOB_UNLOCK_MAX_DAILY.key])
    }

    @Test
    fun careerIdleShowsSupplyFailuresAndUnrecognizedReasons() {
        fun stage(reason: String, phase: String = "hidden") = idleStageLookSpec(
            PetSnapshot.EMPTY.copy(
                mode = "career",
                phase = Phase.IDLE,
                career = CareerSnap(
                    at = 123L, target = "hidden", phase = phase, activeAttr = "", activeName = "", reason = reason,
                ),
            ),
            now = 123L,
        )
        val message = "无香皂或清洁未上涨（32→32），60秒后复查"
        assertEquals(Triple("等待补给", message, "warning"), stage(message, "master"))
        assertEquals("等待补给", stage("课前补给受限，60秒后复查", "error").first)
        assertEquals("课程目录暂不可用", stage("课程目录暂不可用").second)
        val retry = PetSnapshot.EMPTY.copy(
            mode = "career", phase = Phase.CARE,
            career = CareerSnap(
                at = 123L, target = "hidden", phase = "hidden", activeAttr = "", activeName = "",
                reason = "喂食未生效，60秒后复查",
            ),
        )
        assertEquals(Phase.IDLE, stagePhase(retry))
        assertEquals("等待补给", idleStageLookSpec(retry, 123L).first)
        assertEquals(Phase.CARE, stagePhase(retry.copy(mode = "auto")))
    }

    @Test
    fun homeIdleStageDisplaysRealCareerReasonForWaitingErrorDoneAndMidnightIdle() {
        val now = 1_700_000_000_000L
        val nextWake = now + 5 * 60_000L

        val waitingSnap = PetSnapshot.EMPTY.copy(
            mode = "career",
            phase = Phase.IDLE,
            nextWakeAt = nextWake,
            career = CareerSnap(
                at = now,
                target = "master",
                phase = "waiting_unlock",
                activeAttr = "",
                activeName = "万象宗师",
                reason = "条件已满足，等待手动解锁：万象宗师",
            ),
        )
        val (waitTitle, waitSub, waitTone) = idleStageLookSpec(waitingSnap, now)
        assertEquals("等待解锁职业", waitTitle)
        assertEquals("条件已满足，等待手动解锁：万象宗师", waitSub)
        assertEquals("warning", waitTone)

        val errSnap = waitingSnap.copy(
            career = CareerSnap(
                at = now, target = "master", phase = "error",
                activeAttr = "", activeName = "万象宗师",
                reason = "职业树读取失败或缺少三属性，60秒后重读",
            ),
        )
        val (errTitle, errSub, errTone) = idleStageLookSpec(errSnap, now)
        assertEquals("等待重读职业树", errTitle)
        assertEquals("职业树读取失败或缺少三属性，60秒后重读", errSub)
        assertEquals("warning", errTone)

        val doneSnap = waitingSnap.copy(
            career = CareerSnap(
                at = now, target = "master", phase = "done",
                activeAttr = "", activeName = "万象宗师",
                reason = "万象宗师已解锁（仅提醒未切模式）",
            ),
        )
        val (doneTitle, doneSub, doneTone) = idleStageLookSpec(doneSnap, now)
        assertEquals("开职业已达成", doneTitle)
        assertEquals("万象宗师已解锁（仅提醒未切模式）", doneSub)
        assertEquals("success", doneTone)

        val midnightSnap = waitingSnap.copy(
            career = CareerSnap(
                at = now, target = "master", phase = "master",
                activeAttr = "力量", activeName = "万象宗师",
                reason = "临近零点（距跨天不足 5 分钟），暂停赚钱并等待跨天刷新",
            ),
        )
        val (midTitle, midSub, _) = idleStageLookSpec(midnightSnap, now)
        assertEquals("稍作休息", midTitle)
        assertEquals("临近零点（距跨天不足 5 分钟），暂停赚钱并等待跨天刷新", midSub)

        // 非开职业模式保持原「稍作休息 · 下一次 HH:mm 醒来」文案
        val presetSnap = waitingSnap.copy(mode = "preset")
        val (pTitle, pSub, pTone) = idleStageLookSpec(presetSnap, now)
        assertEquals("稍作休息", pTitle)
        assertTrue(pSub.startsWith("下一次 "))
        assertEquals("accent", pTone)
    }
}

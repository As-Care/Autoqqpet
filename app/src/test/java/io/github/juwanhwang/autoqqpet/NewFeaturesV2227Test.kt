package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.diag.LogFilter
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.pet.DailyReport
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.store.ConfigBackup
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.Copy
import io.github.juwanhwang.autoqqpet.ui.UpdateChecker
import io.github.juwanhwang.autoqqpet.ui.data.CurrentTask
import io.github.juwanhwang.autoqqpet.ui.data.FullSnapshot
import io.github.juwanhwang.autoqqpet.ui.data.TaskKind
import io.github.juwanhwang.autoqqpet.ui.data.employedSubtitle
import io.github.juwanhwang.autoqqpet.ui.screens.computeModeReturnAt
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewFeaturesV2227Test {

    @Test
    fun configBackupRoundTripAndValidation() {
        val settings = JSONObject()
            .put(SettingKeys.ADV_MODE.key, "preset")
            .put(SettingKeys.GOLD_RESERVE.key, 800)
            .put(SettingKeys.RECALL_ON.key, true)
            .put("unknown_future_key", "ignored")
        val friends = JSONObject()
            .put("hire_list", "10001,10002")
            .put("hire_list_mode", "wl")
            .put("roster", "should_not_export")
        val ui = mapOf(
            UiPrefs.KEY_THEME to "dark",
            UiPrefs.KEY_ACCENT to "ocean",
            UiPrefs.KEY_REDUCE_MOTION to true,
        )
        val raw = ConfigBackup.exportJsonFromRaw(settings, friends, ui, appVersion = "2.2.26", nowMs = 1_700_000_000_000L)
        assertFalse("transient roster must not be exported", raw.contains("should_not_export"))
        assertFalse("unknown key must not be exported", raw.contains("unknown_future_key"))

        val parsed = ConfigBackup.parse(raw).getOrThrow()
        assertEquals("preset", parsed.settings[SettingKeys.ADV_MODE.key])
        assertEquals(800, parsed.settings[SettingKeys.GOLD_RESERVE.key])
        assertEquals(true, parsed.settings[SettingKeys.RECALL_ON.key])
        assertEquals("10001,10002", parsed.friends["hire_list"])
        assertEquals("wl", parsed.friends["hire_list_mode"])
        assertEquals(1, parsed.friendListGroups)
        assertEquals("dark", parsed.uiPrefs[UiPrefs.KEY_THEME])
        assertEquals(true, parsed.uiPrefs[UiPrefs.KEY_REDUCE_MOTION])

        assertTrue(ConfigBackup.parse("not json").isFailure)
        assertTrue(ConfigBackup.parse("{}").isFailure)
    }

    @Test
    fun dailyReportHistoryDeduplicatesSortsAndCaps30Days() {
        var arr = "[]"
        for (d in 1..35) {
            val dayEpoch = 20_000 + d
            val rep = DailyReport.build(
                day = dayEpoch,
                counts = mapOf("study" to d, "work" to 2),
                studyWorkMin = d * 10,
                adventureMin = 30,
                goldStart = 1000,
                goldEnd = 1000 + d * 100,
                rewards = mapOf("魅力" to d * 50),
                decisions = mapOf("study" to d),
            )
            arr = DailyReport.appendHistory(arr, rep, maxDays = 30)
        }
        val parsedArr = JSONArray(arr)
        assertEquals(30, parsedArr.length())
        // Newest day first, decisions stripped to keep snapshot compact
        val first = parsedArr.getJSONObject(0)
        val last = parsedArr.getJSONObject(29)
        assertTrue(first.getString("day") > last.getString("day"))
        assertFalse(first.has("decisions"))

        // FullSnapshot parses report_history
        val snapJson = JSONObject()
            .put("v", 2)
            .put("at", 1_700_000_000_000L)
            .put("report_last", first)
            .put("report_history", parsedArr)
            .toString()
        val full = FullSnapshot.parse(snapJson)
        assertNotNull(full)
        assertEquals(30, full!!.reportHistory.size)
        assertEquals(first.getString("day"), full.reportHistory.first().day)
    }

    @Test
    fun employedSubtitleShowsJobNameAndExactRecallClock() {
        val now = 1_700_000_000_000L
        val recallAt = now + 3_600_000L
        val task = CurrentTask(
            kind = TaskKind.WORK,
            name = "宗门特训营驻场",
            startAt = now - 1_800_000L,
            endAt = now + 7_200_000L,
            mine = false,
            hiredBy = "小明",
            recallAt = recallAt,
        )
        val cfg = FullSnapshot.SnapConfig(recallOn = true, recallMode = "split", hireAlertOn = true)
        val sub = employedSubtitle(cfg, task, now)
        assertTrue(sub.contains("打工「宗门特训营驻场」"))
        assertTrue(sub.contains("预计 ${Copy.clock(recallAt)}（71%）自动召回"))

        val immCfg = FullSnapshot.SnapConfig(recallOn = true, recallMode = "immediate", hireAlertOn = true)
        assertTrue(employedSubtitle(immCfg, task, now).contains("立即召回"))
    }

    @Test
    fun updateCheckerParsesApkAssetAndSha256() {
        val sha = "c1720e7410818f204265cc17ed2c2ea5940ecd6f6dc6cf4c1bd4d06937c9b390"
        val json = """
            {
              "tag_name": "v2.2.27",
              "html_url": "https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.27",
              "body": "修复若干问题\nSHA-256: $sha",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "Autoqqpet-v2.2.27-signed.apk",
                  "browser_download_url": "https://github.com/As-Care/Autoqqpet/releases/download/v2.2.27/Autoqqpet-v2.2.27-signed.apk",
                  "size": 2060000,
                  "digest": "sha256:$sha"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseApiJson(json)
        assertNotNull(info)
        assertEquals("v2.2.27", info!!.tag)
        assertEquals("Autoqqpet-v2.2.27-signed.apk", info.apkName)
        assertEquals(2060000L, info.apkSize)
        assertEquals(sha, info.apkSha256)
        assertTrue(info.notes.contains("修复若干问题"))
    }

    @Test
    fun logFilterCategorizesAndSearches() {
        val sample = listOf(
            "08:36:52 ⏳ 被雇打工 6400_e4927a33 进度=0%",
            "08:37:25 ⚔️ PK「大获全胜」赢 好友 金币+49",
            "09:04:08 🔄 被雇打工 召回 6400_e4927a33 → 到账 528 金币",
            "10:00:00 ⚠️ 读通知失败：超时",
            "11:00:00 🎓 开始学习「巨星自我修养」45min",
        ).joinToString("\n")

        val warn = LogFilter.filter(sample, LogFilter.Category.WARN_ERR, "")
        assertEquals(1, warn.matchedLines)
        assertTrue(warn.text.contains("读通知失败"))

        val hire = LogFilter.filter(sample, LogFilter.Category.HIRE, "528")
        assertEquals(1, hire.matchedLines)
        assertTrue(hire.text.contains("到账 528 金币"))

        val social = LogFilter.filter(sample, LogFilter.Category.SOCIAL, "")
        assertEquals(1, social.matchedLines)
        assertTrue(social.text.contains("PK"))

        val all = LogFilter.filter(sample, LogFilter.Category.ALL, "")
        assertFalse(all.filtered)
        assertEquals(5, all.matchedLines)
    }

    @Test
    fun timedModeReturnEvaluatesDueAndWakeHint() {
        val now = 1_700_000_000_000L
        val future = now + 3_600_000L
        val cfg = RunnerConfig(
            rankMode = true,
            modeReturnAt = future,
            modeReturnTo = "preset",
            modeReturnFrom = "rank",
        )
        assertNull(cfg.timedModeReturnDue(now))
        assertEquals(future, cfg.pendingTimedReturnAt(now))
        assertEquals("preset", cfg.timedModeReturnDue(future))
        assertEquals(0L, cfg.pendingTimedReturnAt(future))

        // If user switched to another mode manually, timer bound to "rank" no longer fires
        val switched = cfg.copy(rankMode = false, solverMode = true)
        assertNull(switched.timedModeReturnDue(future))
        assertEquals(0L, switched.pendingTimedReturnAt(now))
    }

    @Test
    fun configBackupExcludesTransientKeysAndPreservesClearedFriendList() {
        val settings = JSONObject()
            .put(SettingKeys.ADV_MODE.key, "preset")
            .put(SettingKeys.MODE_RETURN_AT.key, 1_700_000_000_000L)
            .put(SettingKeys.MODE_RETURN_TO.key, "auto")
            .put(SettingKeys.MODE_RETURN_FROM.key, "rank")
            .put(SettingKeys.RANK_TARGET_WEEK.key, 20_500)
        val friends = JSONObject()
            .put("hire_list", "10001")
            .put("pk_list", "")
        val raw = ConfigBackup.exportJsonFromRaw(settings, friends)
        assertFalse(raw.contains(SettingKeys.MODE_RETURN_AT.key))
        assertFalse(raw.contains(SettingKeys.RANK_TARGET_WEEK.key))

        // Even if a hand-edited JSON injects mode_return_at, parse must ignore it
        val tampered = JSONObject(raw).apply {
            getJSONObject("settings").put(SettingKeys.MODE_RETURN_AT.key, 123456L)
        }.toString()
        val parsed = ConfigBackup.parse(tampered).getOrThrow()
        assertFalse(parsed.settings.containsKey(SettingKeys.MODE_RETURN_AT.key))
        assertEquals("", parsed.friends["pk_list"])
        assertEquals(1, parsed.friendListGroups)
    }

    @Test
    fun mergeHistoriesAndStoreMergeDailyBackupPreserveUnion() {
        val rep1 = DailyReport.build(20_100, mapOf("study" to 3), 120, 0, 100, 300, mapOf("魅力" to 100))
        val rep2 = DailyReport.build(20_101, mapOf("work" to 4), 180, 0, 300, 800, mapOf("工分" to 200))
        val rep3 = DailyReport.build(20_102, mapOf("work" to 5), 200, 0, 800, 1500, mapOf("工分" to 300))

        val histA = DailyReport.appendHistory("[]", rep1)
        val histB = DailyReport.appendHistory(DailyReport.appendHistory("[]", rep2), rep3)
        val merged = DailyReport.mergeHistories(histA, histB)
        assertEquals(3, JSONArray(merged).length())

        val localDaily = JSONObject()
            .put("__uin", "12345")
            .put("day", 20_103)
            .put("counts", "work:2")
            .put("report_history", histA)
            .toString()
        val incDaily = JSONObject()
            .put("__uin", "12345")
            .put("day", 20_103)
            .put("counts", "")
            .put("report_history", histB)
            .toString()
        val mergedBackup = JSONObject(Store.mergeDailyBackup(incDaily, localDaily))
        // Empty incoming counts must not overwrite local counts, yet report_history must be unioned
        assertEquals("work:2", mergedBackup.getString("counts"))
        assertEquals(3, JSONArray(mergedBackup.getString("report_history")).length())
    }

    @Test
    fun computeModeReturnAtProducesFutureTimestamps() {
        val now = 1_700_000_000_000L
        assertEquals(now + 2L * 3600_000L, computeModeReturnAt("2h", now))
        assertEquals(now + 6L * 3600_000L, computeModeReturnAt("6h", now))
        assertTrue(computeModeReturnAt("22:00", now) > now)
        assertTrue(computeModeReturnAt("00:00", now) > now)
        assertEquals(0L, computeModeReturnAt("off", now))
    }
}

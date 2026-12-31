package io.github.juwanhwang.autoqqpet.hook

import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.optimizer.AutoRunner
import io.github.juwanhwang.autoqqpet.optimizer.CareerPlanner
import io.github.juwanhwang.autoqqpet.optimizer.JobAutoUnlocker
import io.github.juwanhwang.autoqqpet.optimizer.RunnerConfig
import io.github.juwanhwang.autoqqpet.optimizer.RunnerView
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.DailyStore
import io.github.juwanhwang.autoqqpet.pet.Day
import org.json.JSONArray
import org.json.JSONObject

/**
 * 心跳快照（STATUS 广播的 `snapshot` extra，JSON 串）。字段表见 docs/CONTRACT.md §2，**改字段必须同步改契约并升 [VERSION]**。
 * 只读内存视图与 DailyStore（本地 prefs），不发网络请求：QQ 连不上时心跳照样能发。
 */
object StatusSnapshot {
    const val VERSION = 2

    fun build(rt: HostRuntime, nextWakeAt: Long, netBadAt: Long): String {
        val now = System.currentTimeMillis()
        val v = rt.view
        val d = rt.daily
        val cfg = rt.runner?.config
        val owner = rt.currentCareerOwner()
        val sameOwner = owner == v.jobTreeOwner
        val o = JSONObject()
        o.put("v", VERSION)
        o.put("at", now)
        o.put("auto_on", rt.autoEnabled)
        o.put("state", rt.lastState)
        o.put("activity", JSONObject().put("kind", v.activity).put("text", v.activityText).put("decision", v.lastDecision))

        val pet = JSONObject()
        pet.put("name", rt.service?.session?.petName.orEmpty())
        v.values?.let {
            pet.put("feel", round1(it.feel)).put("hunger", round1(it.hunger)).put("clean", round1(it.clean))
                .put("total", round1(it.total)).put("gold", it.gold.toLong()).put("at", v.valuesAt)
        }
        pet.put("stage", v.stage)
        v.attrs?.takeIf { sameOwner }?.let { a ->
            pet.put("attrs", JSONObject().put("strength", a.strength).put("intel", a.intel).put("charm", a.charm)
                .put("power", a.power).put("at", v.attrsAt))
        }
        v.exp?.let { e ->
            pet.put("exp", JSONObject().put("today", e.today).put("cap", e.cap).put("mult", Math.round(e.multiplier * 100) / 100.0)
                .put("self_care_full", e.selfCareFull).put("at", v.expAt)
                .put("tasks", JSONArray().apply {
                    e.tasks.forEach { t -> put(JSONObject().put("name", t.name).put("done", t.done).put("cap", t.cap).put("exp", t.gotExp).put("full", t.full)) }
                }))
        }
        o.put("pet", pet)

        val st = v.story
        // v2.1.1 修“开工后主页显示稍作休息”：view.story 只在每轮开头读一次（开工前那次 = 空闲），
        // 开工后到期前不再有新的一轮，快照就一直报 task=null，而快照新鲜时界面以它为准 → 显示空闲。
        // 现在：服务器读数没有在跑的任务且尚未明确确认空闲（storyConfirmedIdle）时，用开工时登记的 pending 补上；
        // 严禁对 remainingSeconds <= 0 的已结束/已召回故事继续按 startedAt + duration 复活倒计时。
        val serverDeducted = if (st != null) {
            maxOf(st.deductedSeconds, if (d != null && d.pendingId() == st.storyId) d.pendingDeductedSec() else 0L)
        } else 0L
        val serverEndsAt = if (st != null && st.remainingSeconds > 0) {
            io.github.juwanhwang.autoqqpet.optimizer.TaskClock.endAt(
                st.startedAt, st.durationSeconds, v.storyAt, st.remainingSeconds, deductedSec = serverDeducted,
            )
        } else 0L
        val serverHasActive = st != null && st.remainingSeconds > 0 && serverEndsAt > now
        val serverLive = st != null && serverHasActive && st.storyId.length >= 4
        val pend = if (!serverLive && !v.storyConfirmedIdle && d != null) {
            pendingTask(d.pendingId(), d.pendingKind(), d.pendingEnd(), d.pendingDurationSec(), d.pendingName(), now, d.pendingDeductedSec())
        } else null
        if (pend != null) {
            o.put(
                "task",
                pend.put("mine", d?.isMine(d.pendingId()) ?: JSONObject.NULL)
                    .put("hired", v.hiredNow)
                    .put("hired_by", if (v.hiredNow) v.hiredEmployer else "")
                    .put("recall_at", if (v.hiredNow) v.hiredRecallAt else 0L)
                    .put("narrative", v.narrative),
            )
        } else if (st != null && serverHasActive) {
            val elapsed = ((now - v.storyAt) / 1000).coerceAtLeast(0)
            val total = st.durationSeconds
            // 以服务器开始时间戳与加速扣减秒数为准（B7 + v2701）：endsAt = 开始秒 + (总时长 - deductedSec)
            val endsAt = serverEndsAt
            val remaining = if (st.startedAt > 1_000_000_000L && total > 0) ((endsAt - now) / 1000).coerceAtLeast(0) else (st.remainingSeconds - elapsed).coerceAtLeast(0)
            if (remaining > 0) {
                o.put("task", JSONObject()
                    .put("story_id", st.storyId)
                    .put("kind", kindOf(st.kindPrefix).let { k -> if (k == "unknown" && st.workingState) "work" else k })
                    .put("name", (if (d != null && d.pendingId() == st.storyId) d.pendingName() else "").ifEmpty { v.externalName })
                    .put("state", st.stateCode)
                    .put("total_sec", total)
                    .put("remaining_sec", remaining)
                    .put("deducted_sec", serverDeducted)
                    .put("progress", if (total > 0) round3(((total - remaining).toDouble() / total).coerceIn(0.0, 1.0)) else -1.0)
                    .put("started_at", st.startedAt * 1000)
                    .put("ends_at", endsAt)
                    .put("mine", v.storyMine ?: JSONObject.NULL)
                    .put("recallable", st.recallable)
                    .put("hired", v.hiredNow)
                    .put("hired_by", if (v.hiredNow) v.hiredEmployer else "")
                    .put("recall_at", if (v.hiredNow) v.hiredRecallAt else 0L)
                    .put("narrative", v.narrative))
            } else {
                o.put("task", JSONObject.NULL)
            }
        } else o.put("task", JSONObject.NULL)

        if (d != null) {
            val counts = d.counts()
            val done = d.doneTally()   // 「今天」唯一口径（台账去重、只算已完成），与界面时间线同源
            val goldNow = v.values?.gold?.toLong() ?: -1L
            val goldStart = d.goldRawStart().toLong()
            val goldExternalOut = d.goldExternalOut().toLong()
            val goldDelta = d.goldNetDelta(goldNow.toInt()).toLong()
            o.put("today", JSONObject()
                .put("day", Day.todayDate().toString())
                // “今天”只算已完成（study/work/adventure 次数与时长同源：完成时记）；开工计数放 started，规划用分钟放 planning_study_work_min
                .put("counts", JSONObject().apply { done.into(counts).filterKeys { !it.contains('-') }.forEach { (k, c) -> put(k, c) } })
                .put("started", JSONObject().put("study", counts["study"] ?: 0).put("work", counts["work"] ?: 0).put("adventure", counts["adventure"] ?: 0))
                .put("study_work_min", done.studyWorkMin)
                .put("adventure_min", done.adventureMin)
                .put("study_work_sec", done.studyWorkSec)
                .put("adventure_sec", done.adventureSec)
                .put("planning_study_work_min", d.fatigueMinutes())
                .put("hired_work", done.hiredOutWork)
                .put("hired_sec", done.hiredOutSec)
                .put("hired_planning_min", d.hiredOutMinutes())
                .put("gold_start", goldStart)
                .put("gold_now", goldNow)
                .put("gold_external_out", goldExternalOut)
                .put("gold_delta", goldDelta)
                .put("hire", counts["hire"] ?: 0)
                .put("hire_spent", counts["hire_spent"] ?: 0)
                .put("rewards", JSONObject().apply { d.rewards().forEach { (k, c) -> put(k, c) } })
                .put("gold_curve", JSONArray().apply { d.goldCurve().forEach { (t, g) -> put(JSONArray().put(t * 1000).put(g)) } })
                .put("decisions", JSONObject().apply { d.decisionStats().entries.sortedByDescending { it.value }.take(6).forEach { put(it.key, it.value) } }))
            o.put("report_last", d.lastReport().takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject.NULL)
            o.put("report_history", runCatching { JSONArray(d.reportHistory()) }.getOrNull() ?: JSONArray())
        }

        o.put("next_wake_at", nextWakeAt)
        o.put("health", JSONObject()
            .put("last_tick_at", v.lastTickAt)
            .put("alarm_kind", (rt.scheduler as? AlarmScheduler)?.lastAlarmKind ?: "")
            .put("exact_alarm_ok", runCatching { (rt.scheduler as? AlarmScheduler)?.canExact() }.getOrNull() ?: JSONObject.NULL)
            .put("net_bad_at", netBadAt)
            .put("last_error", v.lastError)
            .put("last_error_at", v.lastErrorAt)
            .put("feed_blocked", (d?.count("feed-fail") ?: 0) >= 3 || (d?.banUntilMs("feed-fail") ?: 0) > now)
            .put("bath_blocked", (d?.count("bath-fail") ?: 0) >= 3 || (d?.banUntilMs("bath-fail") ?: 0) > now)
            .put("pay_tired", (d?.count(AutoRunner.KEY_PAY_TIRED_NOW) ?: 0) > 0)
            .put("penalized", v.penalizedCount)
            .put("mail_claimable", v.mailClaimable)
            .put("decision_packets", v.decisionPackets)
            .put("catalog_packets", v.catalogPackets)
            .put("spark_poked", v.sparkProgress.first)
            .put("spark_target", v.sparkProgress.second)
            .put("process", rt.processName)
            .put("pid", android.os.Process.myPid())
            .put("cfg_check", rt.cfgCheck?.let { c ->
                JSONObject().put("ok", c.ok).put("at", c.at).put("text", c.line())
                    .put("disk_vs_memory", JSONArray(c.diskVsMemory)).put("runner_vs_disk", JSONArray(c.runnerVsDisk))
            } ?: JSONObject.NULL)
            .put("entry", rt.service?.entryName.orEmpty())
            .put("pet_ready", rt.service?.petId?.isNotEmpty() == true)
            .put("loader", rt.loaderMode)
            .put("mod_ver", io.github.juwanhwang.autoqqpet.BuildConfig.VERSION_NAME)
            .put("mod_code", io.github.juwanhwang.autoqqpet.BuildConfig.VERSION_CODE))
        o.put("alerts", JSONArray().apply {
            rt.alerts.all().forEach { a ->
                if (a.id == Alerts.CAREER_DONE &&
                    (!sameOwner || (cfg?.careerMode == false && !a.incident.startsWith("switched_")))
                ) return@forEach
                if (a.id == Alerts.RANK_DONE &&
                    (!sameOwner || (cfg?.rankMode == false && !a.incident.startsWith("switched_")))
                ) return@forEach
                if (a.id == Alerts.CARD_DONE &&
                    (!sameOwner || (cfg?.cardMode == false && !a.incident.startsWith("switched_")))
                ) return@forEach
                put(JSONObject().put("id", a.id).put("level", a.level.name.lowercase()).put("text", a.text).put("at", a.at)
                    .put("incident", a.incident).put("src", a.src))
            }
        })
        if (cfg != null) o.put("config", JSONObject()
            .put("mode", cfg.mode).put("attr", if (cfg.balancedStudy) "均衡" else cfg.targetAttr.name).put("work_career", cfg.workCareerType)
            .put("recall_on", cfg.effectiveRecallEnabled)
            .put("recall_mode", cfg.effectiveRecallMode)
            .put("hire_alert_on", cfg.hireReminder)
            .put("summary", cfg.summary())
            .put("settings_at", rt.settings()?.getLong(io.github.juwanhwang.autoqqpet.store.SettingsStamp.KEY, 0L) ?: 0L))
        buildCareerJson(cfg, v, d, now, currentOwner = owner)?.let { o.put("career", it) }
        buildRankJson(cfg, v, d, now)?.let { o.put("rank", it) }
        buildCardJson(cfg, v, d, now)?.let { o.put("card", it) }
        buildLinkJson(cfg, d, rt.selfUin)?.let { o.put("link", it) }
        buildV2701Json(cfg, v, d)?.let { o.put("v2701", it) }
        return o.toString()
    }

    /** 拼装可选顶层 `"v2701"` JSON（仅在检测到 v2701 或启用相关功能/有当日统计时输出，旧 UI 自动忽略）。 */
    internal fun buildV2701Json(
        cfg: RunnerConfig?,
        v: RunnerView,
        d: DailyStore?,
    ): JSONObject? {
        val enabled = v.v2701Enabled || v.story?.isV2701 == true
        val todayFree = d?.count(DailyStore.COUNT_WORK_REFRESH_FREE) ?: 0
        val todayTicket = d?.count(DailyStore.COUNT_WORK_REFRESH_TICKET) ?: 0
        val todayHgUsed = d?.count(DailyStore.COUNT_HOURGLASS_USED) ?: 0
        val todayHgSaved = d?.count(DailyStore.COUNT_HOURGLASS_SAVED_SEC) ?: 0
        val anyConfig = cfg?.workRefreshOn == true || cfg?.hourglassOn == true || cfg?.adStudyOn == true
        val anyData = enabled || v.v2701FreeRefreshLeft >= 0 || v.v2701RefreshTickets >= 0L ||
            v.v2701HourglassCount >= 0L || todayFree > 0 || todayTicket > 0 || todayHgUsed > 0
        if (!anyData && !anyConfig) return null
        return JSONObject()
            .put("enabled", enabled)
            .put("free_refresh_left", v.v2701FreeRefreshLeft)
            .put("refresh_tickets", v.v2701RefreshTickets)
            .put("hourglass_count", v.v2701HourglassCount)
            .put("hourglass_speedup_sec", v.v2701HourglassSpeedupSec)
            .put("hourglass_recover_at", v.v2701HourglassRecoverAt)
            .put("today_refresh_free", todayFree)
            .put("today_refresh_ticket", todayTicket)
            .put("today_hourglass_used", todayHgUsed)
            .put("today_hourglass_saved_sec", todayHgSaved)
    }

    /** 拼装可选顶层 `"link"` JSON（仅在开启大小号联动时输出，向后兼容旧 UI）。 */
    internal fun buildLinkJson(
        cfg: RunnerConfig?,
        d: DailyStore?,
        selfUin: String? = null,
    ): JSONObject? {
        if (cfg?.linkOn != true) return null
        val lc = cfg.linkConfig
        val selfRef = lc.isSelfReferencing(selfUin)
        return JSONObject()
            .put("enabled", true)
            .put("role", lc.normalizedRole)
            .put("main_uin", if (lc.isMainRole) "" else lc.cleanMainUin)
            .put("main_name", if (lc.isMainRole) "" else lc.displayMainName)
            .put("self_ref", selfRef)
            .put("pk_hire_on", !lc.isMainRole && lc.pkHireOn)
            .put("pk_hire_done", d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_PK_HIRE_DONE) ?: 0)
            .put("pk_hire_target", lc.pkHireTarget)
            .put("pk_hire_capped", (d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_PK_HIRE_CAPPED) ?: 0) > 0)
            .put("work_hire_on", cfg.effectiveLinkWorkHireOn && !selfRef)
            .put("work_hire_suspended_by_rank", !lc.isMainRole && cfg.rankMode && lc.workHireOn && lc.cleanMainUin.isNotEmpty())
            .put("work_wait_policy", lc.workWaitPolicy)
            .put("work_hire_done", d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_HIRE_DONE) ?: 0)
            .put(
                "work_main_capped",
                !lc.isMainRole && io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.isMainCappedToday(
                    mainUin = lc.cleanMainUin,
                    cappedMainUin = d?.workMainCappedUin(),
                    legacyCappedFlag = (d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_WORK_MAIN_CAPPED) ?: 0) > 0,
                ),
            )
            .put("pk_lose_on", !lc.isMainRole && lc.pkLoseOn)
            .put("pk_lose_losses", d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_PK_LOSE_LOSSES) ?: 0)
            .put("pk_lose_target", lc.pkLoseTarget)
            .put("pk_lose_attempts", d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_PK_LOSE_ATTEMPTS) ?: 0)
            .put("pk_lose_win_streak", d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_PK_LOSE_WIN_STREAK) ?: 0)
            .put("pk_lose_capped", (d?.count(io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.KEY_PK_LOSE_CAPPED) ?: 0) > 0)
            .put("partner_count", lc.partnerUinSet().size)
            .put("partner_recall_mode", lc.partnerRecallMode)
    }

    /** 汇总当前职业自动解锁统计（零网络请求，只读 DailyStore 与配置）。 */
    internal fun buildUnlockSummary(
        cfg: RunnerConfig?,
        d: DailyStore?,
        fallback: CareerPlanner.UnlockSummary? = null,
    ): CareerPlanner.UnlockSummary {
        val enabled = cfg?.jobAutoUnlockOn ?: fallback?.enabled ?: false
        val scope = cfg?.jobAutoUnlockScope ?: fallback?.scope ?: JobAutoUnlocker.SCOPE_TARGET
        return if (d != null) {
            CareerPlanner.UnlockSummary(
                enabled = enabled,
                scope = scope,
                todaySpent = d.jobUnlockSpentToday(),
                todayCount = d.jobUnlockCountToday(),
                pendingCount = d.jobUnlockPending().size,
                lastText = d.lastJobUnlockText(),
                lastAt = d.lastJobUnlockAt(),
            )
        } else {
            (fallback ?: CareerPlanner.UnlockSummary()).copy(enabled = enabled, scope = scope)
        }
    }

    /**
     * 拼装可选顶层 `"career"` JSON（向后兼容，旧 UI 忽略未知顶层字段）：
     * 仅在 `mode == "career"`、开启了职业自动解锁、或已有近期解锁活动时输出。
     */
    internal fun buildCareerJson(
        cfg: RunnerConfig?,
        v: RunnerView,
        d: DailyStore?,
        now: Long = System.currentTimeMillis(),
        currentOwner: String = v.jobTreeOwner,
    ): JSONObject? {
        val ownerMismatch = v.jobTreeOwner != currentOwner
        val store = d?.takeUnless { ownerMismatch && it.jobUnlockOwner() != currentOwner }
        val unlock = buildUnlockSummary(cfg, store, v.unlockSummary.takeUnless { ownerMismatch })
        val hasUnlockActivity = unlock.todayCount > 0 || unlock.pendingCount > 0 || unlock.lastAt > 0L
        val inCareerMode = cfg?.careerMode == true
        val unlockOn = cfg?.jobAutoUnlockOn == true
        if (!inCareerMode && !unlockOn && !hasUnlockActivity) return null

        val target = cfg?.careerTarget ?: CareerPlanner.CareerTarget.ALL_IN_ONE
        val cachedSnap = if (ownerMismatch) null else v.careerSnapshot
        val cachedTree = if (ownerMismatch) null else v.jobTree
        val cachedAttrs = if (ownerMismatch) null else v.attrs
        val snap = when {
            cachedSnap != null && (!inCareerMode || cachedSnap.target == target.key) -> cachedSnap
            inCareerMode && cachedTree != null -> CareerPlanner.buildProgressSnapshot(
                tree = cachedTree,
                target = target,
                unlock = unlock,
                nowMs = v.jobTreeAt.takeIf { it > 0L } ?: now,
                courses = v.cachedCourses,
                studyBrake = cfg.studyBrake,
                hiddenPushTired = cfg.careerHiddenPushTired,
            )
            else -> CareerPlanner.CareerProgressSnapshot(
                at = 0L,
                target = target.key,
                phase = if (inCareerMode) CareerPlanner.defaultPhaseForTarget(target) else "",
                activeAttr = "",
                activeName = "",
                reason = if (inCareerMode) "等待读取职业树" else "",
                hidden = emptyList(),
                master = cachedAttrs?.let { a ->
                    CareerPlanner.MasterProgress(
                        name = CareerNode.defaultCareerName(CareerNode.MASTER_TYPE),
                        unlocked = false,
                        canUnlock = false,
                        price = 0L,
                        strength = a.strength,
                        intel = a.intel,
                        charm = a.charm,
                        goal = CareerPlanner.MASTER_ATTR_GOAL,
                    )
                },
                unlock = unlock,
            )
        }
        return snap.toJson(unlockOverride = unlock)
    }

    /** 拼装可选顶层 `"rank"` JSON（仅在 `mode == "rank"` 时输出；无缓存时按当前时间实时合成预览，永不空白）。 */
    internal fun buildRankJson(
        cfg: RunnerConfig?,
        v: RunnerView,
        d: DailyStore?,
        now: Long = System.currentTimeMillis(),
    ): JSONObject? {
        if (cfg?.rankMode != true) return null
        val track = cfg.rankTrack
        val rounds = if (track == io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.Track.WORK) {
            d?.count("work") ?: 0
        } else {
            d?.count("study") ?: 0
        }
        val cached = v.rankSnapshot?.takeIf { it.track == track.key }
        val snap = cached?.copy(
            currentGold = v.values?.gold?.toInt() ?: cached.currentGold,
            goldWarning = (v.values?.gold?.toInt() ?: cached.currentGold) in 0 until io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.RECOMMENDED_GOLD,
            todayRounds = maxOf(cached.todayRounds, rounds),
        ) ?: io.github.juwanhwang.autoqqpet.optimizer.RankPlanner.buildPreviewSnapshot(
            track = track,
            nowMs = now,
            targetWeekMonday = cfg.rankTargetWeekMonday,
            gold = v.values?.gold?.toInt() ?: 0,
            todayRounds = rounds,
        )
        return JSONObject()
            .put("at", snap.at)
            .put("track", snap.track)
            .put("phase", snap.phase)
            .put("target_week", snap.targetWeekMonday)
            .put("day_index", snap.dayIndex)
            .put("next_milestone_text", snap.nextMilestoneText)
            .put("next_milestone_at", snap.nextMilestoneAt)
            .put("reason", snap.reason)
            .put("gold_warning", snap.goldWarning)
            .put("current_gold", snap.currentGold)
            .put("today_rounds", snap.todayRounds)
    }

    /** 拼装可选顶层 `"card"` JSON（仅在纪念册模式、疲劳后刷纪念册或有纪念册快照/当日掉落时输出，向后兼容旧 UI）。 */
    internal fun buildCardJson(
        cfg: RunnerConfig?,
        v: RunnerView,
        d: DailyStore?,
        now: Long = System.currentTimeMillis(),
    ): JSONObject? {
        val todayDrops = d?.count(DailyStore.COUNT_CARD_DROP) ?: 0
        val lastDrop = v.lastCardDropText.ifBlank { d?.lastCardDropText().orEmpty() }
        val active = cfg?.cardMode == true || cfg?.fatigueCollectCardsOn == true
        val cached = v.cardSnapshot
        val albumList = v.cardAlbumList
        val studyAlbumList = v.studyAlbumList
        if (!active && cached == null && todayDrops <= 0) return null

        val allFallback = io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.aggregateAllCareers(
            albumList = albumList,
            albumDetails = v.cardAlbumDetails.mapValues { it.value.detail },
        )
        val studySchoolsFallback = io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.aggregateStudySchools(
            albumList = studyAlbumList,
            albumDetails = v.studyAlbumDetails.mapValues { it.value.detail },
        )
        val studyTotalsFallback = io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.aggregateStudyAll(studySchoolsFallback)
        val snap = cached?.copy(
            todayDrops = maxOf(cached.todayDrops, todayDrops),
            lastDropText = lastDrop.ifBlank { cached.lastDropText },
        ) ?: io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.CardProgressSnapshot(
            at = maxOf(v.cardAlbumListAt, v.studyAlbumListAt).takeIf { it > 0L } ?: 0L,
            targetCareerType = cfg?.cardCareer ?: 0L,
            activeCareerType = cfg?.cardCareer ?: 0L,
            activeCareerName = "",
            activeAlbumName = "",
            phase = if (active) "syncing" else "",
            reason = if (active) "等待读取成长纪念册…" else "",
            albumCollected = -1,
            albumTotal = -1,
            totalCollected = allFallback.collected,
            totalCards = allFallback.total,
            todayDrops = todayDrops,
            lastDropText = lastDrop,
            totalGroups = allFallback.totalGroups,
            track = cfg?.cardTrack ?: io.github.juwanhwang.autoqqpet.optimizer.CardCollectPolicy.Track.WORK.key,
            targetSchoolStage = cfg?.cardSchoolStage ?: 0,
            targetSchoolGrade = if ((cfg?.cardSchoolStage ?: 0) > 0) (cfg?.cardSchoolGrade ?: 0).coerceAtLeast(0) else 0,
            studyTotalCollected = studyTotalsFallback.collected,
            studyTotalCards = studyTotalsFallback.total,
            studyDiplomasCollected = studyTotalsFallback.diplomasCollected,
            studyDiplomasTotal = studyTotalsFallback.diplomasTotal,
            studySchools = studySchoolsFallback,
        )
        return JSONObject()
            .put("at", snap.at)
            .put("track", snap.track)
            .put("target_career", snap.targetCareerType)
            .put("active_career", snap.activeCareerType)
            .put("active_career_name", snap.activeCareerName)
            .put("active_album_name", snap.activeAlbumName)
            .put("target_school", snap.targetSchoolStage)
            .put("target_school_grade", snap.targetSchoolGrade)
            .put("active_school", snap.activeSchoolStage)
            .put("active_school_grade", snap.activeSchoolGrade)
            .put("active_school_name", snap.activeSchoolName)
            .put("active_grade_name", snap.activeGradeName)
            .put("phase", snap.phase)
            .put("reason", snap.reason)
            .put("album_collected", snap.albumCollected)
            .put("album_total", snap.albumTotal)
            .put("total_collected", snap.totalCollected)
            .put("total_cards", snap.totalCards)
            .put("total_groups", snap.totalGroups)
            .put("study_album_collected", snap.studyAlbumCollected)
            .put("study_album_total", snap.studyAlbumTotal)
            .put("study_total_collected", snap.studyTotalCollected)
            .put("study_total_cards", snap.studyTotalCards)
            .put("study_diplomas_collected", snap.studyDiplomasCollected)
            .put("study_diplomas_total", snap.studyDiplomasTotal)
            .put("today_drops", snap.todayDrops)
            .put("last_drop", snap.lastDropText)
            .put(
                "offers",
                JSONArray().apply {
                    snap.offers.forEach { of ->
                        put(
                            JSONObject()
                                .put("name", of.name)
                                .put("dur", of.durationMin)
                                .put("collected", of.collected)
                                .put("max", of.maxCount)
                                .put("done", of.isCollected),
                        )
                    }
                },
            )
            .put(
                "careers",
                JSONArray().apply {
                    snap.careers.forEach { c ->
                        put(
                            JSONObject()
                                .put("type", c.careerType)
                                .put("name", c.careerName)
                                .put("album_id", c.albumId)
                                .put("album_name", c.albumName)
                                .put("collected", c.collected)
                                .put("total", c.total)
                                .put("offer_uncollected", c.offerUncollected)
                                .put("offer_total", c.offerTotal),
                        )
                    }
                },
            )
            .put(
                "study_offers",
                JSONArray().apply {
                    snap.studyOffers.forEach { of ->
                        put(
                            JSONObject()
                                .put("name", of.name)
                                .put("dur", of.durationMin)
                                .put("collected", of.collected)
                                .put("max", of.maxCount)
                                .put("done", of.isCollected),
                        )
                    }
                },
            )
            .put(
                "study_schools",
                JSONArray().apply {
                    snap.studySchools.forEach { sc ->
                        put(
                            JSONObject()
                                .put("stage", sc.stage)
                                .put("name", sc.schoolName)
                                .put("collected", sc.collected)
                                .put("total", sc.total)
                                .put("diploma", sc.diplomaUnlocked)
                                .put("has_diploma", sc.hasDiploma)
                                .put("unlocked", sc.unlocked)
                                .put("exact", sc.exact)
                                .put("total_groups", sc.totalGroups)
                                .put(
                                    "grades",
                                    JSONArray().apply {
                                        sc.grades.forEach { g ->
                                            put(
                                                JSONObject()
                                                    .put("grade", g.grade)
                                                    .put("name", g.gradeName)
                                                    .put("album_id", g.albumId)
                                                    .put("collected", g.collected)
                                                    .put("total", g.total)
                                                    .put("total_groups", g.totalGroups)
                                                    .put("exact", g.exact)
                                                    .put("unlocked", g.unlocked),
                                            )
                                        }
                                    },
                                ),
                        )
                    }
                },
            )
    }

    /**
     * 开工登记（pending）→ 快照 task。到期了/没登记/种类认不出返回 null。纯函数（单测）。
     * 到期时刻 [end] 开工时已按服务器开始时间戳算好（TaskClock.endAt）。
     */
    fun pendingTask(
        id: String,
        kind: String,
        end: Long,
        durSec: Long,
        name: String,
        now: Long,
        deductedSec: Long = 0L,
    ): JSONObject? {
        if (id.isEmpty() || end <= now) return null
        val main = setOf("study", "work", "adventure")
        val k = kind.takeIf { it in main } ?: kindOf(id.take(4)).takeIf { kind.isEmpty() && it in main } ?: return null
        val remaining = ((end - now) / 1000).coerceAtLeast(0)
        val deducted = deductedSec.coerceAtLeast(0L)
        val total = durSec.coerceAtLeast(remaining + deducted)
        return JSONObject()
            .put("story_id", id)
            .put("kind", k)
            .put("name", name)
            .put("state", 0)
            .put("total_sec", total)
            .put("remaining_sec", remaining)
            .put("deducted_sec", deducted)
            .put("progress", if (total > 0) round3(((total - remaining).toDouble() / total).coerceIn(0.0, 1.0)) else -1.0)
            .put("started_at", if (total > 0) end - (total - deducted).coerceAtLeast(0L) * 1000L else 0L)
            .put("ends_at", end)
            .put("recallable", true)
            .put("source", "pending")
    }

    private fun kindOf(prefix: String) = when (prefix) { "6100" -> "study"; "6400", "6500" -> "work"; "6700" -> "adventure"; "6900" -> "pk"; else -> "unknown" }
    private fun round1(x: Double) = Math.round(x * 10) / 10.0
    private fun round3(x: Double) = Math.round(x * 1000) / 1000.0
}

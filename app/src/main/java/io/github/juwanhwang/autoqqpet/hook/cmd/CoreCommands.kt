package io.github.juwanhwang.autoqqpet.hook.cmd

import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.hook.AlarmScheduler
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.hook.StatusSnapshot
import io.github.juwanhwang.autoqqpet.hook.TickDriver
import io.github.juwanhwang.autoqqpet.optimizer.Alerts
import io.github.juwanhwang.autoqqpet.pet.DailyReport
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.SideStore
import io.github.juwanhwang.autoqqpet.pet.service.JobTreeGateway
import io.github.juwanhwang.autoqqpet.store.SettingKeys

/** 托管控制与设置类命令（UI 主要用这一组；字段契约见 docs/CONTRACT.md §3）。 */
object CoreCommands {

    @Volatile private var lastScheduleStamp: Long = 0L

    /** 普通快照完全离线。仅界面主动请求开职业预览时，在首帧发出后补读缺失或过期的树。 */
    internal fun handleSnapshot(
        c: CmdContext,
        syncPreview: Boolean = false,
        gatewayOverride: JobTreeGateway? = null,
    ) {
        runCatching { SideStore.refreshSettingsIfDue() }
        HostRuntime.sendStatus(HostRuntime.lastState)
        if (c.op == "career_preview" && HostRuntime.careerPreviewStale()) {
            HostRuntime.refreshCareerPreview(sync = syncPreview, pushStatus = true, gatewayOverride = gatewayOverride)
        } else if (c.op == "card_preview") {
            val force = c.intent.getBooleanExtra("force", false)
            HostRuntime.refreshCardPreview(forceFetch = force, sync = syncPreview, pushStatus = true)
        }
    }

    internal fun handleRefresh(
        c: CmdContext,
        gatewayOverride: JobTreeGateway? = null,
        triggerTick: Boolean = true,
    ) {
        val s = c.service()
        val d = HostRuntime.daily
        var confirmedIdle = false
        if (s != null) {
            PetResult.read { s.readValues() }.getOrNull()?.let { HostRuntime.view.noteValues(it); d?.noteGold(it.gold.toInt()) }
            val statusRes = PetResult.read { s.story.status() }
            if (statusRes is PetResult.Ok) {
                val st = statusRes.value
                val live = st.takeIf { it.storyId.isNotEmpty() || it.remainingSeconds > 0 }
                    ?.let { io.github.juwanhwang.autoqqpet.pet.StoryStatus.fillStoryId(it, d?.pendingId().orEmpty(), d?.pendingKind().orEmpty()) }
                if (live != null && live.remainingSeconds > 0) {
                    HostRuntime.view.noteStory(live, d?.isMine(live.storyId))
                } else {
                    // 服务器明确返回无进行中任务：立刻标记确认空闲，阻断快照用旧 pending 复活假倒计时
                    confirmedIdle = true
                    HostRuntime.view.noteStoryIdleConfirmed()
                    HostRuntime.view.noteActivity("idle", "待命")
                    if (!HostRuntime.autoEnabled && d != null && d.pendingId().isNotEmpty()) {
                        val nowMs = System.currentTimeMillis()
                        val pendId = d.pendingId()
                        val dur = io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.resolveSettleDuration(
                            nominalSec = d.pendingDurationSec(),
                            pendEndMs = d.pendingEnd(),
                            startMs = d.pendingDispatchedAt(),
                            nowMs = nowMs,
                            isPending = true,
                        )
                        if (dur.earlyEnd) {
                            d.markEarlyRecalled(pendId, dur.actualSec, markAborted = dur.abortedEarly)
                            // 标记已结算，防止用户稍后恢复自动托管时 settlePhase 把 0x975a 残余 storyId 按标称时长覆写回台账
                            d.markSettled(pendId)
                        }
                        d.clearPending()
                        d.syncUpNow()
                    }
                }
            }
        }
        // 开职业模式下同步只读拉一次 0x9b62_1（即使托管关闭或宠物 BUSY 也能立即展示真实三隐藏/宗师进度）
        HostRuntime.refreshCareerPreview(forceFetch = true, sync = true, pushStatus = false, gatewayOverride = gatewayOverride)
        if (HostRuntime.runner?.config?.let { it.cardMode || it.fatigueCollectCardsOn } == true) {
            HostRuntime.refreshCardPreview(forceFetch = true, sync = true, pushStatus = false)
        }
        val stateToSend = if (confirmedIdle) (if (HostRuntime.autoEnabled) "待命" else "已暂停") else HostRuntime.lastState
        HostRuntime.sendStatus(stateToSend)
        if (triggerTick && HostRuntime.autoEnabled) {
            TickDriver.request("refresh", force = true)
        }
    }

    internal fun handleAdv(c: CmdContext, syncPreview: Boolean = false, gatewayOverride: JobTreeGateway? = null) {
        when (c.op) {
            // 九挡逐一登记：else 绝不能猜（2026-10-17 踩过：auto 没登记、落进 else 被写成 mix，
            // 界面显示最优调度、实际跑学习优先，还连带后面切只冒险/排班滑回）
            "preset", "auto", "career", "rank", "card", "mix", "only", "work", "custom" -> {
                if (!HostRuntime.setManualAdvMode(c.op, c.long("stamp"), c.str("previous_mode"))) return
            }
            "limit" -> HostRuntime.setOption(SettingKeys.ADV_MAX.key, c.n.coerceAtLeast(0).toString())
            else -> { c.log("⚠️ 未知任务模式：${c.op}"); return }
        }
        HostRuntime.rebuildRunner()
        if (c.op == "career") {
            HostRuntime.rebuildCareerPreviewFromCache()
        }
        if (c.op == "rank") {
            HostRuntime.rebuildRankPreview()
        }
        HostRuntime.rearmSoon("任务模式")
        HostRuntime.sendStatus(HostRuntime.lastState)
        if (c.op == "career") {
            HostRuntime.refreshCareerPreview(forceFetch = false, sync = syncPreview, pushStatus = true, gatewayOverride = gatewayOverride)
        } else if (c.op == "card") {
            HostRuntime.refreshCardPreview(forceFetch = false, sync = syncPreview, pushStatus = true)
        }
    }

    internal fun refreshCareerPreviewAfterSetOpt(key: String): Boolean {
        if (key !in HostRuntime.careerPreviewKeys) return false
        HostRuntime.view.ensureJobTreeOwner(HostRuntime.currentCareerOwner())
        HostRuntime.view.unlockSummary = StatusSnapshot.buildUnlockSummary(
            HostRuntime.runner?.config,
            HostRuntime.daily,
            HostRuntime.view.unlockSummary,
        )
        return HostRuntime.rebuildCareerPreviewFromCache()
    }

    internal fun maybeFetchCareerPreviewAfterSetOpt(
        key: String,
        rebuiltFromCache: Boolean,
        syncPreview: Boolean = false,
        gatewayOverride: JobTreeGateway? = null,
    ) {
        if (key in HostRuntime.careerPreviewKeys && (!rebuiltFromCache || HostRuntime.careerPreviewStale())) {
            HostRuntime.refreshCareerPreview(forceFetch = false, sync = syncPreview, pushStatus = true, gatewayOverride = gatewayOverride)
        }
    }

    internal fun resetScheduleStampForTest() {
        synchronized(HostRuntime.settingsLock) { lastScheduleStamp = 0L }
    }

    /**
     * 校验并解析 `CMD("schedule")` 携带的排班 JSON：
     * 区分「合法空排班」（`{"v":1,"steps":[],...}`）与「损坏/非法 JSON」，
     * 允许合法空排班落盘，仅拒绝解析失败、版本超限、缺 `steps` 数组或所有步骤均损坏的输入。
     */
    internal fun parseValidScheduleJson(json: String): Schedule? {
        val obj = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return null
        if (obj.optInt("v", -1) > Schedule.SCHEMA_V) return null
        val stepsArr = obj.optJSONArray("steps") ?: return null
        val parsed = Schedule.parse(json)
        if (stepsArr.length() > 0 && parsed.steps.isEmpty()) return null
        return parsed
    }

    internal fun handleAuto(c: CmdContext) {
        val attr = c.str("attr").ifBlank { null }
        val wasOn = HostRuntime.autoEnabled
        var attrChanged = false
        synchronized(HostRuntime.settingsLock) {
            val sp = HostRuntime.settings()
            val storedAutoOn = sp?.let { it.contains(SettingKeys.AUTO_ON.key) && it.getBoolean(SettingKeys.AUTO_ON.key, false) } ?: false
            val autoChanged = !storedAutoOn
            val validAttr = attr?.takeIf { SettingKeys.coerce(SettingKeys.ATTR, it) != null }
            attrChanged = validAttr != null && sp?.getString(SettingKeys.ATTR.key, null) != validAttr
            val changedKeys = buildSet {
                if (autoChanged) add(SettingKeys.AUTO_ON.key)
                if (attrChanged) add(SettingKeys.ATTR.key)
            }
            if (changedKeys.isNotEmpty()) {
                HostRuntime.persist(changedKeys) { ed ->
                    if (autoChanged) ed.putBoolean(SettingKeys.AUTO_ON.key, true)
                    if (attrChanged && validAttr != null) ed.putString(SettingKeys.ATTR.key, validAttr)
                }
            }
        }
        HostRuntime.offlineStopped = false
        HostRuntime.autoEnabled = true
        if (c.str("src") == "watchdog") {
            runCatching { SideStore.refreshSettingsIfDue() }
        }
        // 已经开着且设置没变（看门狗补发的 auto 多半是这种）就不重建 runner：重建会丢掉进程内节流状态
        if (!wasOn || attrChanged || HostRuntime.runner == null) {
            HostRuntime.rebuildRunner(preserveNetHealth = wasOn && c.str("src") == "watchdog")
        } else if (c.str("src") != "watchdog") {
            HostRuntime.runner?.resetNetworkHealth()
        }
        c.log("▶️ 自动模式开启${if (wasOn) "（本来就开着）" else ""}")
        // 本来就开着且没改设置（看门狗/界面重复补发）→ 当“补一轮”处理：状态机已排好唤醒就不另起（D2）
        TickDriver.request(if (wasOn && !attrChanged) "auto-resend" else "auto")
    }

    internal fun handleSchedule(c: CmdContext) {
        val sp = HostRuntime.settings() ?: return
        val json = c.str("json")
        val stamp = c.long("stamp", 0L)
        if (json.isNotBlank()) {
            val lib = io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary.parseValidOrNull(json)
            if (lib == null) { c.log("📋 排班 JSON 格式不合法（${json.length} 字节），不写入"); return }
            val hasMulti = runCatching { org.json.JSONObject(json).has("plans") }.getOrDefault(false)
            val encoded = if (hasMulti) io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary.encode(lib) else Schedule.encode(lib.startPlan.schedule)
            val parsed = lib.startPlan.schedule
            val written = synchronized(HostRuntime.settingsLock) {
                if (stamp > 0L && stamp < lastScheduleStamp) {
                    false
                } else {
                    if (stamp > 0L) lastScheduleStamp = stamp
                    HostRuntime.persist(setOf(Schedule.PREF_KEY)) { it.putString(Schedule.PREF_KEY, encoded) }
                    true
                }
            }
            if (!written) {
                c.log("📋 忽略乱序旧排班（stamp=$stamp < $lastScheduleStamp）")
                return
            }
            // 步 id 与指纹一并留档：步进度按 id 记在台账上，哪天进度归零要能对出是哪一步的 id 变了（2026-11-10 Hey 实报后加）
            val multiTag = if (lib.plans.size > 1) "（共 ${lib.plans.size} 套，起始「${lib.startPlan.name}」）" else ""
            c.log("📋 排班已写入$multiTag：${parsed.summary()}｜步id=${parsed.steps.joinToString(",") { it.id }}｜指纹=${Integer.toHexString(encoded.hashCode())}")
            HostRuntime.rebuildRunner(); HostRuntime.rearmSoon("排班")
            return
        }
        when (c.op) {
            "reset" -> { HostRuntime.daily?.setSchedule(0, 0, planId = "", hops = 0); c.log("📋 排班游标回到起始排班第 1 步，轮次归零") }
            "clear" -> {
                val encoded = Schedule.encode(Schedule.OFF)
                val written = synchronized(HostRuntime.settingsLock) {
                    if (stamp > 0L && stamp < lastScheduleStamp) {
                        false
                    } else {
                        if (stamp > 0L) lastScheduleStamp = stamp
                        HostRuntime.persist(setOf(Schedule.PREF_KEY)) { it.putString(Schedule.PREF_KEY, encoded) }
                        true
                    }
                }
                if (!written) {
                    c.log("📋 忽略乱序清空排班（stamp=$stamp < $lastScheduleStamp）")
                    return
                }
                HostRuntime.rebuildRunner(); HostRuntime.rearmSoon("排班")
                c.log("📋 已清空排班")
            }
            else -> {
                val cur = Schedule.parse(sp.getString(Schedule.PREF_KEY, ""))
                c.log("📋 ${cur.summary()}（模式=${HostRuntime.advModeCn(SettingKeys.string(sp, SettingKeys.ADV_MODE))}）")
                c.log("   ${HostRuntime.runner?.scheduleStatus().orEmpty().ifBlank { "未接管决策" }}")
            }
        }
    }

    fun register(r: CommandRouter) = r.register(
        CommandSpec(io.github.juwanhwang.autoqqpet.keepalive.StatusReceiver.CMD_OPEN_APP_NOW, Lane.IMMEDIATE, "接收模块端回传的 PendingIntent 并在 QQ 前台立即打开 Autoqqpet") { c ->
            @Suppress("DEPRECATION")
            val pi = c.intent.getParcelableExtra<android.app.PendingIntent>(
                io.github.juwanhwang.autoqqpet.keepalive.StatusReceiver.EXTRA_OPEN_APP_PI,
            ) ?: HostRuntime.openAppPendingIntent
            if (pi != null) {
                HostRuntime.openAppPendingIntent = pi
                io.github.juwanhwang.autoqqpet.hook.QQQuickEntry.fireOpenAppPendingIntent(pi)
            }
        },
        CommandSpec("auto", Lane.CMD, "开启自动托管（--es attr 力量|智力|魅力 可选）并请求跑一轮（经闸门：已在跑/刚跑过就不重复跑）") { c ->
            handleAuto(c)
        },
        CommandSpec("autooff", Lane.CMD, "关闭自动托管") { c ->
            synchronized(HostRuntime.settingsLock) {
                val sp = HostRuntime.settings()
                val storedAutoOn = sp?.getBoolean(SettingKeys.AUTO_ON.key, false) ?: false
                if (storedAutoOn || sp?.contains(SettingKeys.AUTO_ON.key) == false) {
                    HostRuntime.persist(setOf(SettingKeys.AUTO_ON.key)) { it.putBoolean(SettingKeys.AUTO_ON.key, false) }
                }
            }
            HostRuntime.offlineStopped = false
            HostRuntime.autoEnabled = false
            HostRuntime.runner?.resetNetworkHealth()
            runCatching { HostRuntime.scheduler?.cancel() }
            c.log("⏹ 自动模式关闭"); HostRuntime.sendStatus("已暂停")
        },
        CommandSpec("tick", Lane.CMD, "闹钟驱动的一轮（auto 关着时忽略；带 src=alarm 与代号的才是状态机自己排的）") { c ->
            TickDriver.request(c.str(AlarmScheduler.EXTRA_SRC, "tick").ifBlank { "tick" }, c.int(AlarmScheduler.EXTRA_GEN, -1))
        },
        CommandSpec(io.github.juwanhwang.autoqqpet.hook.DailyShareScheduler.ACTION_DAILY_SHARE_TICK, Lane.CMD, "每日分享定时闹钟触发（独立于主托管开关）") { c ->
            io.github.juwanhwang.autoqqpet.hook.DailyShareScheduler.onTick(c.int(AlarmScheduler.EXTRA_GEN, -1))
        },
        CommandSpec(io.github.juwanhwang.autoqqpet.hook.ProfileLikeScheduler.ACTION_PROFILE_LIKE_TICK, Lane.CMD, "好友名片赞定时闹钟触发（独立于主托管开关）") { c ->
            HostRuntime.appContext()?.let { io.github.juwanhwang.autoqqpet.hook.ProfileLikeScheduler.onTickBroadcast(it, c.intent) }
        },
        CommandSpec(io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.ACTION_DAILY_SPARK_TICK, Lane.CMD, "每日定时自动踩一踩闹钟触发（独立于主托管开关）") { c ->
            HostRuntime.appContext()?.let { io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.onTickBroadcast(it, c.intent) }
        },
        CommandSpec("profile_like_friends", Lane.CMD, "读取当前登录 QQ 号、SVIP 状态与好友名单（通过 reply Messenger 回传）") { c ->
            @Suppress("DEPRECATION")
            val receiver = c.intent.getParcelableExtra<android.os.Messenger>("reply")
            fun reply(ok: Boolean, text: String, payload: String = "") {
                runCatching {
                    receiver?.send(android.os.Message.obtain().apply {
                        arg1 = if (ok) 1 else 0
                        data = android.os.Bundle().apply {
                            putString("text", text)
                            if (payload.isNotEmpty()) putString("payload", payload)
                        }
                    })
                }
            }
            val snap = HostRuntime.fetchProfileLikeFriendSnapshot()
            if (snap == null) {
                reply(false, "QQ 当前未登录或好友服务未就绪，请先登录 QQ")
            } else {
                val vipTag = if (snap.svip) "SVIP · 20赞/人" else "普通 · 10赞/人"
                reply(true, "已加载账号 ${snap.selfUin}（$vipTag）好友 ${snap.friends.size} 人", snap.encode())
            }
        },
        CommandSpec("red_packet_contacts", Lane.CMD, "读取当前登录 QQ 的群聊与全量好友名单供抢红包勾选（通过 reply Messenger 回传）") { c ->
            @Suppress("DEPRECATION")
            val receiver = c.intent.getParcelableExtra<android.os.Messenger>("reply")
            fun reply(ok: Boolean, text: String, payload: String = "") {
                runCatching {
                    receiver?.send(android.os.Message.obtain().apply {
                        arg1 = if (ok) 1 else 0
                        data = android.os.Bundle().apply {
                            putString("text", text)
                            if (payload.isNotEmpty()) putString("payload", payload)
                        }
                    })
                }
            }
            val snap = io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.fetchContacts()
            if (snap == null) {
                reply(false, "QQ 当前未登录或群聊/好友服务未就绪，请先登录 QQ")
            } else {
                reply(true, "已加载账号 ${snap.selfUin}：群聊 ${snap.groups.size} 个、好友 ${snap.friends.size} 人", snap.encode())
            }
        },
        CommandSpec("red_packet_records_sync", Lane.CMD, "回传 QQ 本地缓冲的最近抢红包记录（补偿模块曾被冻结时漏收的记录）") { c ->
            @Suppress("DEPRECATION")
            val receiver = c.intent.getParcelableExtra<android.os.Messenger>("reply")
            val payload = io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.readLocalRecordsJson()
            runCatching {
                receiver?.send(android.os.Message.obtain().apply {
                    arg1 = 1
                    data = android.os.Bundle().apply { putString("payload", payload) }
                })
            }
        },
        CommandSpec("red_packet_records_clear", Lane.CMD, "清空 QQ 本地抢红包记录缓冲") { _ ->
            io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.clearLocalRecords()
        },
        CommandSpec("red_packet_logs_sync", Lane.CMD, "回传 QQ 本地缓冲的独立抢红包滚动运行日志") { c ->
            @Suppress("DEPRECATION")
            val receiver = c.intent.getParcelableExtra<android.os.Messenger>("reply")
            val payload = io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.readLocalLogsJson()
            runCatching {
                receiver?.send(android.os.Message.obtain().apply {
                    arg1 = 1
                    data = android.os.Bundle().apply { putString("payload", payload) }
                })
            }
        },
        CommandSpec("red_packet_logs_clear", Lane.CMD, "清空 QQ 本地独立抢红包运行日志缓冲") { _ ->
            io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.clearLocalLogs()
        },
        CommandSpec("red_packet_keepalive", Lane.IMMEDIATE, "息屏长连接保活探测（仅在开启息屏保活时维护 QQNT 监听与 MSF 绑定）") { c ->
            io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.onKeepAlivePing(source = c.str("src", "app"))
        },
        CommandSpec("red_packet_push_wake", Lane.IMMEDIATE, "通知栏收到 [QQ红包] 推送后静默唤醒 QQ 并精准同步未领红包") { c ->
            io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.onPushWakeSync(
                peerHint = c.str("peer_hint"),
                bodyHint = c.str("body_hint"),
            )
        },
        CommandSpec("red_packet_sweep", Lane.CMD, "手动一键补领 24 小时内历史未领红包（op=start|cancel，通过 reply Messenger 回传进度）") { c ->
            @Suppress("DEPRECATION")
            val receiver = c.intent.getParcelableExtra<android.os.Messenger>("reply")
            fun push(p: io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.SweepProgress) {
                runCatching {
                    receiver?.send(android.os.Message.obtain().apply {
                        arg1 = if (p.running) 1 else 0
                        data = android.os.Bundle().apply {
                            putString("text", p.text)
                            putInt("scanned", p.scannedChats)
                            putInt("total", p.totalChats)
                            putInt("found", p.foundCount)
                            putInt("grabbed", p.grabbedCount)
                            putLong("fen", p.grabbedFen)
                            putInt("missed", p.missedCount)
                        }
                    })
                }
            }
            if (c.op == "cancel") {
                io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.cancelHistoricalSweep()
            } else {
                io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.startHistoricalSweep(::push)
            }
        },
        CommandSpec("refresh", Lane.TICK, "立即同步状态：先从 QQ 现读数值/任务并立刻推快照，托管开着时跳过冷却补跑一轮") { c ->
            handleRefresh(c)
        },
        CommandSpec("snapshot", Lane.CMD, "立刻推一帧离线快照，op=career_preview 可异步补读职业树") { c ->
            handleSnapshot(c)
        },
        CommandSpec("align_fatigue", Lane.TICK, "对齐当日学工疲劳值：--ei minutes <目标分钟，-1=按今日实际台账自动对齐>") { c ->
            @Suppress("DEPRECATION")
            val receiver = c.intent.getParcelableExtra<android.os.Messenger>("reply")
            fun reply(text: String) {
                runCatching {
                    receiver?.send(android.os.Message.obtain().apply {
                        arg1 = 1
                        data = android.os.Bundle().apply { putString("text", text) }
                    })
                }
            }
            val daily = HostRuntime.daily
            if (daily == null) {
                reply("托管记录还未就绪，请稍后再试")
                return@CommandSpec
            }
            val targetMin = c.intent.getIntExtra("minutes", -1)
            val (before, after) = daily.alignFatigue(targetMin)
            val tired = after >= io.github.juwanhwang.autoqqpet.optimizer.FATIGUE_CAP_MIN
            daily.setCount(io.github.juwanhwang.autoqqpet.optimizer.AutoRunner.KEY_PAY_TIRED_NOW, if (tired) 1 else 0)
            daily.setSchedule(0, 0)
            daily.syncUpNow()
            val hiredMin = daily.hiredOutMinutes()
            fun fmtMin(m: Int): String = if (m >= 60) "${m / 60}小时${if (m % 60 > 0) "${m % 60}分" else ""}" else "${m}分"
            val modeText = if (targetMin < 0) "按今日实际自动对齐" else "手动校准"
            val hiredNote = if (hiredMin > 0) " · 被雇 ${fmtMin(hiredMin)}/4h 已独立剔除" else ""
            val msg = "已$modeText：${fmtMin(before)} → ${fmtMin(after)}" + (if (tired) "（已达 8h 疲劳线）" else "（未疲劳）") + hiredNote
            c.log("🧭 当日疲劳值$msg")
            HostRuntime.sendStatus(HostRuntime.lastState)
            HostRuntime.rearmSoon("对齐疲劳")
            reply(msg)
        },
        CommandSpec("setattr", Lane.CMD, "只改目标属性 --es attr") { c ->
            val v = c.str("attr", "力量")
            if (!HostRuntime.setOption(SettingKeys.ATTR.key, v)) { c.log("⚠️ 属性值不合法：$v"); return@CommandSpec }
            HostRuntime.rebuildRunner(); c.log("🎯 目标属性已改为 $v"); HostRuntime.rearmSoon("目标属性")
        },
        CommandSpec("adv", Lane.CMD, "任务模式 op=preset|auto|career|rank|card|mix|work|only|custom；op=limit --ei n 改每日冒险上限") { c ->
            handleAdv(c)
        },
        CommandSpec("setwork", Lane.CMD, "打工方向 --el career <type>（0=自动）") { c ->
            val career = c.long("career").coerceAtLeast(0L)
            HostRuntime.setOption(SettingKeys.WORK_CAREER.key, career.toString())
            HostRuntime.rebuildRunner(); c.log("💼 打工方向=${if (career > 0) "type=$career" else "自动"}"); HostRuntime.rearmSoon("打工方向")
        },
        CommandSpec("setopt", Lane.CMD, "通用设置：--es key <键> --es value <值>（按 SettingKeys 登记表校验类型与范围）") { c ->
            val key = c.str("key"); val value = c.str("value")
            if (key == SettingKeys.AUTO_ON.key) { c.log("⚠️ auto_on 请用 auto/autooff 命令"); return@CommandSpec }
            val prevVal = HostRuntime.settings()?.all?.get(key)
            if (!HostRuntime.setOption(key, value)) { c.log("⚠️ setopt 拒绝：键 '$key' 未登记或值 '$value' 不合法"); return@CommandSpec }
            val curVal = HostRuntime.settings()?.all?.get(key)
            val valueChanged = prevVal == null || curVal == null || !io.github.juwanhwang.autoqqpet.store.Store.sameValue(prevVal, curVal)
            if (key == SettingKeys.HIRE_ALERT_ON.key && value.lowercase() in setOf("false", "0", "off")) HostRuntime.alerts.clear(Alerts.RECALL)
            if (key == SettingKeys.LINK_ON.key && value.lowercase() in setOf("false", "0", "off")) {
                HostRuntime.alerts.clear(Alerts.LINK_WAIT)
                HostRuntime.alerts.clear(Alerts.LINK_WARN)
            }
            if (key == SettingKeys.LINK_ROLE.key && value.trim().lowercase() == io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN) {
                HostRuntime.alerts.clear(Alerts.LINK_WAIT)
                HostRuntime.alerts.clear(Alerts.LINK_WARN)
            }
            if (key == SettingKeys.PRESET_SCHEDULE.key) HostRuntime.daily?.setSchedule(0, 0)
            if (key == SettingKeys.PK_MARGIN.key) HostRuntime.friends?.clearPkCooldown()
            HostRuntime.rebuildRunner()
            val previewRebuilt = refreshCareerPreviewAfterSetOpt(key)
            if (key in HostRuntime.rankPreviewKeys) HostRuntime.rebuildRankPreview()
            c.log("⚙️ $key=$value 已生效"); HostRuntime.rearmSoon(key)
            if (key == SettingKeys.DAILY_SHARE_ON.key || key == SettingKeys.DAILY_SHARE_TARGET_UIN.key || key == SettingKeys.ALARM_CLOCK_ON.key) {
                io.github.juwanhwang.autoqqpet.hook.DailyShareScheduler.sync()
            }
            if (key == SettingKeys.PROFILE_LIKE_ON.key || key == SettingKeys.PROFILE_LIKE_AT_MIN.key || key == SettingKeys.PROFILE_LIKE_TARGETS.key || key == SettingKeys.ALARM_CLOCK_ON.key) {
                io.github.juwanhwang.autoqqpet.hook.ProfileLikeScheduler.sync()
            }
            if (key == SettingKeys.DAILY_SPARK_ON.key || key == SettingKeys.DAILY_SPARK_AT_MIN.key || key == SettingKeys.QUICK_SPARK_TARGETS.key || key == SettingKeys.ALARM_CLOCK_ON.key) {
                io.github.juwanhwang.autoqqpet.hook.DailySparkScheduler.onSettingChanged(key, valueChanged)
            }
            if (key == SettingKeys.QQ_QUICK_ENTRY_ON.key) {
                io.github.juwanhwang.autoqqpet.hook.QQQuickEntry.refreshAll()
            }
            if (key.startsWith("red_packet_") || key == SettingKeys.ALARM_CLOCK_ON.key) {
                io.github.juwanhwang.autoqqpet.hook.RedPacketRuntime.sync()
            }
            HostRuntime.sendStatus(HostRuntime.lastState)
            maybeFetchCareerPreviewAfterSetOpt(key, previewRebuilt)
            if (key in HostRuntime.cardPreviewKeys && HostRuntime.runner?.config?.let { it.cardMode || it.fatigueCollectCardsOn } == true) {
                HostRuntime.refreshCardPreview(forceFetch = false, sync = false, pushStatus = true)
            }
        },
        CommandSpec("getopts", Lane.CMD, "打印全部登记设置的当前值") { c ->
            val sp = HostRuntime.settings() ?: return@CommandSpec
            SettingKeys.ALL.forEach { d -> c.log("  ${d.key}=${sp.all[d.key] ?: "${d.default}(默认)"}  // ${d.title}${if (d.experimental) "（实验）" else ""}") }
        },
        // —— 兼容 v1 的专用开关命令（新前端可统一用 setopt）——
        CommandSpec("hirealert", Lane.CMD, "疑似被雇佣提醒 op=on|off（默认 off，会误报）") { c ->
            HostRuntime.setOption(SettingKeys.HIRE_ALERT_ON.key, (c.op == "on").toString())
            HostRuntime.rebuildRunner(); if (c.op != "on") HostRuntime.alerts.clear(Alerts.RECALL)
            HostRuntime.sendStatus(HostRuntime.lastState)
        },
        CommandSpec("setrecall", Lane.CMD, "自动召回 op=on|off，--es mode best_split|immediate") { c ->
            if (c.op == "on" || c.op == "off") HostRuntime.setOption(SettingKeys.RECALL_ON.key, (c.op == "on").toString())
            c.intent.getStringExtra("mode")?.let { HostRuntime.setOption(SettingKeys.RECALL_MODE.key, if (it == "immediate") "immediate" else "best_split") }
            HostRuntime.rebuildRunner(); HostRuntime.rearmSoon("召回")
        },
        CommandSpec("sethire", Lane.CMD, "开工自动雇佣好友 op=on|off") { c ->
            HostRuntime.setOption(SettingKeys.HIRE_ON.key, (c.op == "on").toString())
            HostRuntime.rebuildRunner(); HostRuntime.rearmSoon("自动雇佣")
        },
        CommandSpec("schedule", Lane.CMD, "自定义排班：--es json <整份> 写入；op=show|reset|clear") { c ->
            handleSchedule(c)
        },
        CommandSpec("settings", Lane.CMD, "打印当前生效设置与今日累计") { c ->
            c.log("⚙️ 自动=${if (HostRuntime.autoEnabled) "运行中" else "已暂停"} ${HostRuntime.runner?.config?.summary() ?: "（runner 未建）"}")
            HostRuntime.daily?.let { d ->
                c.log("   今日累计：${d.snapshot()}")
                c.log("   任务台账：${d.ledgerSummary()}")
                c.log("   今日实收：${d.rewards()} 起始金币=${d.goldStart()}")
            }
            HostRuntime.runner?.scheduleStatus()?.takeIf { it.isNotEmpty() }?.let { c.log("   $it") }
            c.log("   配置主存：" + when {
                SideStore.restored -> "已用模块自有目录的主存"
                SideStore.channelInstalled -> "可达，但本次没回备份"
                else -> "模块 App 不可达 → 只用 QQ 目录里的本地副本"
            })
        },
        CommandSpec("report", Lane.CMD, "打印今日报告（op=last 打印昨日归档）") { c ->
            val d = HostRuntime.daily ?: return@CommandSpec
            val json = if (c.op == "last") d.lastReport() else d.todayReport(HostRuntime.view.values?.gold?.toInt() ?: -1)
            c.log("📊 ${if (c.op == "last") "昨日" else "今日"}报告：${DailyReport.oneLine(json).ifBlank { "暂无" }}")
            c.log("   $json")
        },
        CommandSpec("diag", Lane.CMD, "诊断快照交模块 App（设置页“反馈问题”附带）") { c ->
            val s = HostRuntime.service
            val ctx = HostRuntime.appContext()
            val qqVer = runCatching {
                @Suppress("DEPRECATION")
                ctx?.packageManager?.getPackageInfo("com.tencent.mobileqq", 0)?.versionName ?: "?"
            }.getOrDefault("?")
            val head = buildString {
                appendLine("【版本与环境】")
                appendLine("  模块 ${BuildConfig.VERSION_NAME}（code ${BuildConfig.VERSION_CODE}）")
                appendLine("  QQ $qqVer ⋅ ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} ⋅ Android ${android.os.Build.VERSION.RELEASE}（sdk ${android.os.Build.VERSION.SDK_INT}）")
                appendLine("  抓取于 ${java.time.LocalDateTime.now().withNano(0)}")
                appendLine("  宠物=${s?.petId?.ifBlank { "（未读到）" } ?: "（桥未建）"} 自动化=${if (HostRuntime.autoEnabled) "开" else "关"} 入口=${s?.entryName ?: "?"}")
                appendLine("  主存通道=${if (SideStore.channelInstalled) "可达" else "不可达"}")
            }
            val text = head + (HostRuntime.runner?.diagnose() ?: "（runner 还没建起来）\n")
            SideStore.sendDiag(text)
            c.log("🧾 诊断快照已交模块 App（${text.length} 字符）")
        },
        CommandSpec("recent", Lane.CMD, "打印当日最近 n 行日志（--ei n）") { c ->
            val list = HostRuntime.daily?.recent(if (c.n > 0) c.n.coerceAtMost(150) else 40).orEmpty()
            if (list.isEmpty()) c.log("🔙 暂无事件记录")
            list.chunked(5).forEachIndexed { i, part -> c.log("🔙[$i] " + part.joinToString(" ⋅")) }
        },
        CommandSpec("ledger", Lane.CMD, "打印任务台账（--ei n）") { c ->
            val list = HostRuntime.daily?.ledger().orEmpty()
            if (list.isEmpty()) { c.log("📒 台账为空"); return@CommandSpec }
            c.log("📒 台账共 ${list.size} 条：${HostRuntime.daily?.ledgerSummary()}")
            list.takeLast((if (c.n > 0) c.n else 20).coerceAtMost(60)).chunked(4).forEachIndexed { i, p -> c.log("   📒[$i] " + p.joinToString(" ⋅")) }
        },
        CommandSpec("alert", Lane.CMD, "提醒：op=dismiss --es id <id> [--es incident <事件键>] 划掉（持久，同一事件不再出现）；op=list 打印") { c ->
            when (c.op) {
                "dismiss" -> {
                    val id = c.str("id")
                    if (id.isBlank()) { c.log("需要 --es id"); return@CommandSpec }
                    val hit = HostRuntime.alerts.dismiss(id, c.str("incident"))
                    c.log("🔕 提醒 $id 已划掉${if (hit) "" else "（当前没挂着，记下事件键防再出现）"}")
                    HostRuntime.sendStatus(HostRuntime.lastState)
                }
                else -> {
                    HostRuntime.alerts.all().forEach { a -> c.log("🔔 ${a.id}[${a.level}] 事件=${a.incident} ${a.text}") }
                    c.log("🔕 已划掉：${HostRuntime.alerts.dismissedKeys().joinToString(", ").ifBlank { "无" }}")
                }
            }
        },
        CommandSpec("cfgcheck", Lane.CMD, "配置自检（R10）：磁盘 prefs vs 进程缓存 vs runner 配置；op=heal 时 runner 落后就重建") { c ->
            val r = HostRuntime.runCfgCheck(heal = c.op == "heal")
            if (r == null) c.log("🩺 配置自检：拿不到 context/设置") else {
                c.log("🩺 配置自检（进程 ${HostRuntime.processName} pid=${android.os.Process.myPid()} 锁=${io.github.juwanhwang.autoqqpet.hook.RunnerLock.held}）：${r.line()}")
                c.log("   运行中：${HostRuntime.runner?.config?.summary() ?: "（runner 未建）"}")
                c.log("   主存回信拒收（比本地旧）：${SideStore.staleRejected} 次")
            }
            HostRuntime.sendStatus(HostRuntime.lastState)
        },
        CommandSpec("remind", Lane.CMD, "调试：手动挂/撕一条提醒（--es text …；op=off 撕掉）") { c ->
            if (c.op == "off") HostRuntime.alerts.clear(Alerts.MANUAL)
            else HostRuntime.alerts.set(Alerts.MANUAL, c.str("text").ifEmpty { "测试提醒：这是一条手动下发的提醒" })
            HostRuntime.sendStatus(HostRuntime.lastState)
        },
    )
}

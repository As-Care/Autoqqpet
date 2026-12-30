package io.github.juwanhwang.autoqqpet.optimizer

import io.github.juwanhwang.autoqqpet.pet.Attributes
import io.github.juwanhwang.autoqqpet.pet.DailyExp
import io.github.juwanhwang.autoqqpet.pet.HiredNotice
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.PetValues
import io.github.juwanhwang.autoqqpet.pet.StoryStatus

/**
 * 循环最近一次看到的世界（只由 tick 线程写，心跳线程读；字段各自 volatile，读到的是“某一刻”的一致近似即可）。
 * 心跳快照（hook/StatusSnapshot）只读这里与 DailyStore，**不发任何网络请求**——心跳必须在 QQ 连不上时也照常发。
 */
class RunnerView(private val onCareerOwnerChanged: () -> Unit = {}) {
    companion object {
        private val blockedNode = Regex("""(?:manual_unlock|cap|reject)_(\d+_\d+)(?:_.*)?""")

        /** 只撤掉新树已确认拥有的节点提醒，保留其它节点的阻断和正常的完成通知。 */
        fun clearResolvedCareerAlert(alerts: Alerts, tree: JobTree) {
            val alert = alerts.get(Alerts.CAREER_DONE) ?: return
            val key = blockedNode.matchEntire(alert.incident)?.groupValues?.get(1) ?: return
            if (tree.findNodeByKey(key)?.isOwned == true && alerts.get(Alerts.CAREER_DONE) === alert) {
                alerts.clear(Alerts.CAREER_DONE)
            }
        }
    }

    @Volatile var values: PetValues? = null
    @Volatile var valuesAt: Long = 0
    @Volatile var story: StoryStatus? = null
    @Volatile var storyAt: Long = 0
    /** 当前任务是不是本模块开的（null=不知道/没任务）。 */
    @Volatile var storyMine: Boolean? = null
    /** 服务器已明确确认当前无进行中任务（阻止 StatusSnapshot 回退复用尚未清理的旧 pending 倒计时）。 */
    @Volatile var storyConfirmedIdle: Boolean = false
    /** 不是本模块开的任务的真名（0x9874 详情里读的；读不到为空）。 */
    @Volatile var externalName: String = ""
    /** 0x975f 最新一行叙事（“宠物正在…”）。 */
    @Volatile var narrative: String = ""
    /** 当前在做什么：study/work/adventure/pk/care/idle/busy/not_ready/error。 */
    @Volatile var activity: String = "idle"
    @Volatile var activityText: String = "待命"
    @Volatile var lastDecision: String = ""
    @Volatile var lastError: String = ""
    @Volatile var lastErrorAt: Long = 0
    @Volatile var lastTickAt: Long = 0
    @Volatile var payTired: Boolean = false
    @Volatile var penalizedCount: Int = 0
    @Volatile var mailClaimable: Long = -1
    /** 火花今日已踩 x / 应踩 y（y = 好友名册 − 黑名单）。 */
    @Volatile var sparkProgress: Pair<Int, Int> = 0 to 0
    /** 最近一轮决策读了几个包（目录部分 / 整轮快照）。 */
    @Volatile var catalogPackets: Int = 0
    @Volatile var decisionPackets: Int = 0
    @Volatile var stage: Long = -1
    /** 0x9b62 三属性总量（每小时读一次）。 */
    @Volatile var attrs: Attributes? = null
    @Volatile var attrsAt: Long = 0
    /** 0x9b62_1 最近一次完整职业树快照（供开职业预览与切目标即时重算，零课程目录依赖）。 */
    @Volatile var jobTree: JobTree? = null
    @Volatile var jobTreeAt: Long = 0L
    /** 最近一次职业树与三属性所属账号/宠物标识（多号切换隔离，防跨号残留旧职业树）。 */
    @Volatile var jobTreeOwner: String = ""
    /** 0x9abe 今日经验。 */
    @Volatile var exp: DailyExp? = null
    @Volatile var expAt: Long = 0
    /** 0x994a 最近一次拉到的“雇佣了”通知（RecallGuard 用来确认被雇）。 */
    @Volatile var hiredNotices: List<HiredNotice> = emptyList()
    @Volatile var hiredNoticesAt: Long = 0

    /**
     * 合并新拉到的 0x994a “雇佣了”通知（按通知身份去重并保留近 24 小时内的记录）：
     * 用户在 QQ 打开互动/消息页触发 0x994c 已读上报后，0x994a 会返回空列表；
     * 合并保留可避免一次空回包把早先已拉到的有效雇佣通知直接抹掉。
     */
    @Synchronized
    fun noteHiredNotices(incoming: List<HiredNotice>, nowMs: Long = System.currentTimeMillis()) {
        hiredNoticesAt = nowMs
        val cutoff = nowMs - 24L * 3600_000L
        val merged = LinkedHashMap<String, HiredNotice>()
        (incoming + hiredNotices).forEach { n ->
            if (n.atMillis > 0L && n.atMillis < cutoff) return@forEach
            val key = io.github.juwanhwang.autoqqpet.pet.HireDetect.noticeKey(n)
            if (!merged.containsKey(key)) merged[key] = n
        }
        hiredNotices = merged.values.sortedByDescending { it.atMillis }.take(50)
    }
    /** 当前任务已确认是被好友雇走的。 */
    @Volatile var hiredNow: Boolean = false
    /** 当前被雇打工的雇主昵称（读不到为空）。 */
    @Volatile var hiredEmployer: String = ""
    /** 当前被雇打工预计 71% 自动召回的墙钟时刻（毫秒；0=无定时召回）。 */
    @Volatile var hiredRecallAt: Long = 0L
    /** 开职业实时进度快照（career 模式决策或自动解锁后刷新）。 */
    @Volatile var careerSnapshot: CareerPlanner.CareerProgressSnapshot? = null
    /** 一键冲榜实时进度快照（rank 模式决策或预览时刷新）。 */
    @Volatile var rankSnapshot: RankPlanner.RankProgressSnapshot? = null
    /** 纪念卡实时进度快照（card 模式或疲劳后刷纪念卡决策/预览时刷新）。 */
    @Volatile var cardSnapshot: CardCollectPolicy.CardProgressSnapshot? = null
    /** 单册 `0x9fc0_0` 精确单卡明细缓存条目。 */
    data class CachedAlbumDetail(
        val detail: io.github.juwanhwang.autoqqpet.pet.V2701AlbumDetail,
        val atMs: Long,
        val summaryCollected: Int,
    )

    /** `0x9fbf_0(tab=2)` 职业成长图鉴总览缓存（切号清空；结算掉卡或手动刷新后重拉）。 */
    @Volatile var cardAlbumList: io.github.juwanhwang.autoqqpet.pet.V2701AlbumList? = null
    @Volatile var cardAlbumListAt: Long = 0L
    /** `0x9fbf_0(tab=1)` 学习成长纪念册总览缓存（切号清空；课程结课/毕业/手动刷新后重拉）。 */
    @Volatile var studyAlbumList: io.github.juwanhwang.autoqqpet.pet.V2701AlbumList? = null
    @Volatile var studyAlbumListAt: Long = 0L
    /** `0x9fc0_0` 单册精确单卡明细缓存（按 `albumId` 缓存 10 分钟；掉卡或总览数变化时局部失效重拉）。 */
    val cardAlbumDetails: MutableMap<String, CachedAlbumDetail> = java.util.concurrent.ConcurrentHashMap()
    /** `0x9fc0_0` 学习单册明细缓存（按需使用）。 */
    val studyAlbumDetails: MutableMap<String, CachedAlbumDetail> = java.util.concurrent.ConcurrentHashMap()
    /** 已观测到的 `careerType -> albumId` 精确映射（来自 `0x9fc2_0` `WorkEventCollect.jumpUrl`）。 */
    val cardAlbumIds: MutableMap<Long, String> = java.util.concurrent.ConcurrentHashMap()
    /** 最近一次结算掉落的纪念卡展示文案（切号清空）。 */
    @Volatile var lastCardDropText: String = ""
    @Volatile var lastCardDropAt: Long = 0L
    /** 本账号上一次为小乞丐成功开工前的进度。结算后没有上涨就先停下来复查。 */
    @Volatile var lastBeggarWork: CareerPlanner.BeggarPoints? = null
    /** 最近一次职业树自动解锁汇总（供全模式快照上报）。 */
    @Volatile var unlockSummary: CareerPlanner.UnlockSummary? = null
    /** 最近一次学园课程目录缓存（保留满额单课属性收益，供开职业预览计算每日产能与预计解锁天数，切号/升学自动清空）。 */
    @Volatile var cachedCourses: List<io.github.juwanhwang.autoqqpet.pet.CourseInfo> = emptyList()
    @Volatile var cachedCourseStage: Long = -1L
    @Volatile var cachedCoursesFullRate: Boolean = false
    // —— v2701 运行时库存与状态观测（仅供快照与诊断展示，切号自动清空）——
    @Volatile var v2701Enabled: Boolean = false
    @Volatile var v2701FreeRefreshLeft: Int = -1
    @Volatile var v2701RefreshTickets: Long = -1L
    @Volatile var v2701HourglassCount: Long = -1L
    @Volatile var v2701HourglassSpeedupSec: Int = 0
    @Volatile var v2701HourglassRecoverAt: Long = 0L
    @Volatile var v2701HourglassName: String = ""

    fun noteV2701Catalog(freeRefreshLeft: Int, refreshTicketCount: Long) {
        v2701Enabled = true
        v2701FreeRefreshLeft = freeRefreshLeft.coerceAtLeast(0)
        v2701RefreshTickets = refreshTicketCount.coerceAtLeast(0L)
    }

    fun noteV2701Hourglasses(stocks: List<io.github.juwanhwang.autoqqpet.pet.V2701HourglassStock>) {
        if (stocks.isEmpty()) return
        v2701Enabled = true
        val primary = stocks.firstOrNull { it.canUseNow } ?: stocks.first()
        v2701HourglassCount = stocks.sumOf { it.count.coerceAtLeast(0L) }
        v2701HourglassSpeedupSec = primary.speedupSec
        v2701HourglassRecoverAt = primary.recoverEndTsSec
        v2701HourglassName = primary.name
    }

    fun noteCardDrop(card: io.github.juwanhwang.autoqqpet.pet.V2701DroppedCard, nowMs: Long = System.currentTimeMillis()) {
        lastCardDropText = card.displayText
        lastCardDropAt = nowMs
        // 掉卡/获证后令图鉴总览及对应子册单卡详情缓存失效，下一轮刷新立即拉取最新张数
        cardAlbumListAt = 0L
        studyAlbumListAt = 0L
        if (card.albumId.isNotBlank()) {
            cardAlbumDetails.remove(card.albumId)
            studyAlbumDetails.remove(card.albumId)
        } else {
            cardAlbumDetails.clear()
            studyAlbumDetails.clear()
        }
    }

    fun noteValues(v: PetValues) { values = v; valuesAt = System.currentTimeMillis() }

    /**
     * 更新学园课程目录缓存（专供开职业日均属性产能与预计天数估算）：
     * - 满额期（`fatigueMin < 480`）直接记录精确满额读数并标记 [cachedCoursesFullRate] = true；
     * - 疲劳期（`fatigueMin >= 480`）优先沿用本次会话已记录的满额读数，绝不用五折/一折折后值覆写；
     * - 若刚重启尚未见过满额读数，则经 [CareerPlanner.restoreFullRateCourses] 按今日首读或疲劳档位还原。
     */
    @Synchronized
    fun noteCourses(
        courses: List<io.github.juwanhwang.autoqqpet.pet.CourseInfo>,
        stage: Long = -1L,
        fatigueMin: Int = 0,
        firstPerHourX100: (String) -> Int = { 0 },
    ) {
        if (courses.isEmpty()) return
        if (stage > 0L && cachedCourseStage > 0L && stage != cachedCourseStage) {
            cachedCourses = emptyList()
            cachedCoursesFullRate = false
        }
        if (stage > 0L) cachedCourseStage = stage
        fun keyOf(c: io.github.juwanhwang.autoqqpet.pet.CourseInfo): String =
            if (c.subEventType > 0L) "sub:${c.subEventType}" else "n:${c.name}:${c.durationMin}"
        val prevByKey = cachedCourses.associateBy(::keyOf)
        if (fatigueMin < 8 * 60) {
            cachedCoursesFullRate = true
            cachedCourses = courses.map { cur ->
                val prev = prevByKey[keyOf(cur)]
                if (prev != null && prev.attrGain > cur.attrGain) cur.copy(attrGain = prev.attrGain) else cur
            }
            return
        }
        val restored = CareerPlanner.restoreFullRateCourses(
            courses = courses,
            fatigueMin = fatigueMin,
            alreadyFullRate = false,
            firstPerHourX100 = firstPerHourX100,
        )
        cachedCourses = restored.map { cur ->
            val prev = prevByKey[keyOf(cur)]
            when {
                prev != null && cachedCoursesFullRate && prev.attrGain > 0 -> cur.copy(attrGain = prev.attrGain)
                prev != null && prev.attrGain > cur.attrGain -> cur.copy(attrGain = prev.attrGain)
                else -> cur
            }
        }
    }

    /** 切换账号/宠物时清理旧号残留的职业树、三属性与开职业进度快照（同号或未知不清空）。 */
    @Synchronized
    fun ensureJobTreeOwner(owner: String) {
        val clean = owner.trim()
        if (clean.isEmpty() || jobTreeOwner == clean) return
        if (jobTreeOwner.isNotEmpty()) onCareerOwnerChanged()
        jobTree = null
        jobTreeAt = 0L
        careerSnapshot = null
        rankSnapshot = null
        cardSnapshot = null
        cardAlbumList = null
        cardAlbumListAt = 0L
        studyAlbumList = null
        studyAlbumListAt = 0L
        cardAlbumDetails.clear()
        studyAlbumDetails.clear()
        cardAlbumIds.clear()
        lastCardDropText = ""
        lastCardDropAt = 0L
        lastBeggarWork = null
        unlockSummary = null
        attrs = null
        attrsAt = 0L
        cachedCourses = emptyList()
        cachedCourseStage = -1L
        cachedCoursesFullRate = false
        jobTreeOwner = clean
    }

    /** 检测到 QQ 切换账号时彻底清空旧号内存视图（数值、当前任务、疲劳标记、职业树与课程缓存）。 */
    @Synchronized
    fun resetForAccountSwitch(newOwner: String = "") {
        values = null
        valuesAt = 0L
        story = null
        storyAt = 0L
        storyMine = null
        storyConfirmedIdle = false
        externalName = ""
        narrative = ""
        activity = "idle"
        activityText = "切换账号中…"
        lastDecision = ""
        hiredNow = false
        hiredEmployer = ""
        hiredRecallAt = 0L
        lastError = ""
        lastErrorAt = 0L
        lastTickAt = 0L
        payTired = false
        penalizedCount = 0
        mailClaimable = -1L
        sparkProgress = 0 to 0
        stage = -1L
        exp = null
        expAt = 0L
        hiredNotices = emptyList()
        hiredNoticesAt = 0L
        hiredNow = false
        jobTree = null
        jobTreeAt = 0L
        careerSnapshot = null
        rankSnapshot = null
        cardSnapshot = null
        cardAlbumList = null
        cardAlbumListAt = 0L
        studyAlbumList = null
        studyAlbumListAt = 0L
        cardAlbumDetails.clear()
        studyAlbumDetails.clear()
        cardAlbumIds.clear()
        lastCardDropText = ""
        lastCardDropAt = 0L
        lastBeggarWork = null
        unlockSummary = null
        attrs = null
        attrsAt = 0L
        cachedCourses = emptyList()
        cachedCourseStage = -1L
        cachedCoursesFullRate = false
        v2701Enabled = false
        v2701FreeRefreshLeft = -1
        v2701RefreshTickets = -1L
        v2701HourglassCount = -1L
        v2701HourglassSpeedupSec = 0
        v2701HourglassRecoverAt = 0L
        v2701HourglassName = ""
        if (jobTreeOwner.isNotEmpty() && jobTreeOwner != newOwner.trim()) {
            onCareerOwnerChanged()
        }
        jobTreeOwner = newOwner.trim()
    }

    /** 统一记录最新职业树并同步刷新三属性、所属账号与时间戳。 */
    @Synchronized
    fun noteJobTree(tree: JobTree, atMs: Long = System.currentTimeMillis(), owner: String = "") {
        ensureJobTreeOwner(owner)
        jobTree = tree
        jobTreeAt = atMs
        tree.attrs?.let { a ->
            attrs = a
            attrsAt = atMs
        }
    }

    fun noteStory(st: StoryStatus?, mine: Boolean?) {
        val active = st?.takeIf { it.remainingSeconds > 0 }
        story = active
        storyMine = if (active != null) mine else null
        storyAt = System.currentTimeMillis()
        if (active != null) {
            storyConfirmedIdle = false
        } else {
            narrative = ""
            externalName = ""
            hiredNow = false
            hiredEmployer = ""
            hiredRecallAt = 0L
        }
    }

    /** 服务器已明确返回当前无进行中任务（如手动召回后）：清空视图并阻断旧 pending 复活倒计时。 */
    fun noteStoryIdleConfirmed() {
        story = null
        storyMine = null
        storyAt = System.currentTimeMillis()
        storyConfirmedIdle = true
        narrative = ""
        externalName = ""
        hiredNow = false
        hiredEmployer = ""
        hiredRecallAt = 0L
    }

    /**
     * 一趟任务被召回结案：当场把展示切走。[story] 只在每轮 tick 开头重读，结案那一笔不清它，
     * 主页就会继续拿旧趟的开始时间+总时长推倒计时，直到下一轮才被覆盖（code 34 真机实测）。
     * 不默默清：[text] 写明是召回（如「🌦 天色不对，已召回，重新出发」），保留到下一趟派出被正常覆盖为止。
     */
    fun noteRecalled(text: String) {
        story = null; storyMine = null; storyAt = System.currentTimeMillis()
        storyConfirmedIdle = true
        narrative = ""; externalName = ""
        hiredNow = false; hiredEmployer = ""; hiredRecallAt = 0L
        noteActivity("idle", text)
    }

    fun noteActivity(kind: String, text: String) { activity = kind; activityText = text }

    fun noteError(msg: String) { lastError = msg.take(160); lastErrorAt = System.currentTimeMillis() }
}

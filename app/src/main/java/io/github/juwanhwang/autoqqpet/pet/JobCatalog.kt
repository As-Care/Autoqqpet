package io.github.juwanhwang.autoqqpet.pet

import org.json.JSONArray
import org.json.JSONObject

/**
 * 打工目录的跨进程搬运与用户选择口径。
 *
 * 【为什么要搬运】职业×档位这份目录只有在 **QQ 进程**里才读得到（要在它的进程内发 OIDB），
 * 而下拉框跑在模块自己的 UI 进程；两边连数据目录都不共用（同 auto_on 那个坑）。
 * 所以约定：QQ 进程读到了就编成一行串，用 [ACTION] 广播回来，UI 进程存进 prefs 再渲染下拉框。
 *
 * 【编码格式】最朴素的 `字段|字段|…` ，记录之间用 `,`。岗位/职业名都是中文短语，正常不含分隔符，
 * 但一律洗掉这三个字符，免得将来 QQ 改名字把整行结构打断（宁可名字少个符号，也不要界面读不出东西）。
 */
object JobCatalog {

    /** QQ 进程 → UI 进程：打工目录回传。 */
    const val ACTION = "io.github.juwanhwang.autoqqpet.JOBS"

    // UI 进程 prefs（ModulePrefs.NAME）里的键
    const val KEY_CATALOG = "work_catalog"
    const val KEY_CATALOG_AT = "work_catalog_at"
    const val KEY_CATALOG_OWNER = "work_catalog_owner"
    const val KEY_CAREER = "work_career"   // 0 = 自动（哪里划算去哪里）
    // 打工时长档与具体课程不存全局键：要钉哪一档是排班步骤自己的事（见 pet/Schedule.kt）
    /** 课程目录（排班要能选到具体哪门课，所以与岗位一样得跨过进程送一份） */
    const val KEY_COURSES = "course_catalog"
    const val KEY_COURSES_AT = "course_catalog_at"
    /** 冒险目录：排班里“冒险”那一步也要能选具体哪个档（附近走走 / 远足 …），不能只给“自动” */
    const val KEY_ADVENTURES = "adventure_catalog"
    const val KEY_ADVENTURES_AT = "adventure_catalog_at"
    // 时间档位不入库也不入界面：每轮拿服务器的实时读数现算（见 Tier.pointsPerHour 的注释）。

    /** 一个可选项 = 某职业下的某个时间档位（或 v2701 动态委托）。 */
    data class Tier(
        val careerType: Long,
        val careerName: String,
        val subEventType: Long,
        val jobName: String,
        /** 服务器给的时长原文，如“45分钟”，用于显示。 */
        val duration: String,
        val minutes: Int,
        /** 目录里唯一可比的收益量（f15“+N点”工分）；旧版金币目录不回，v2701 见 [goldBase]。 */
        val points: Int,
        val stamina: Int,
        val clean: Int,
        val canDo: Boolean,
        /** v2701 委托基础金币收益（旧版为 0）。 */
        val goldBase: Int = 0,
        /** v2701 委托品质（2蓝/3紫/4金/5红；0=旧版）。 */
        val quality: Int = 0,
        /** v2701 委托 eventId（非空表示来自新版 `0x9fc2_0` 动态委托）。 */
        val eventId: String = "",
    ) {
        val isV2701: Boolean get() = eventId.isNotBlank()

        /** 工分/小时：横比四个档位的口径。【只用本次读数算】——宠物疲劳时服务端下发的数字会整体偏低，
         * 不能拿某一天的结果当固定结论（真机实测：同样四档的相对性价比会随疲劳/体力变化）。 */
        val pointsPerHour: Double get() = if (minutes <= 0) 0.0 else points * 60.0 / minutes

        val pphText: String get() = "%.1f".format(pointsPerHour)

        val qualityLabel: String get() = if (quality > 0) V2701Proto.qualityLabel(quality) else ""

        /** 下拉框里的一行。数字全部来自本次服务器读数，带“当前”字样提醒它不是定数。 */
        val label: String
            get() = if (isV2701) {
                val qTag = if (qualityLabel.isNotEmpty()) "[$qualityLabel]" else ""
                val goldPart = if (goldBase > 0) " +${goldBase}金" else ""
                "$careerName · $qTag$jobName（$duration，当前$goldPart +${points}工分 ≈ $pphText 点/小时" +
                    (if (canDo) "" else "，当前不可做") + "）"
            } else {
                "$careerName · $jobName（$duration，当前 +${points}点 ≈ $pphText 点/小时" +
                    (if (canDo) "" else "，当前不可做") + "）"
            }
    }
    
    /**
     * 一门课的可选项（排班编辑器用）。
     * 与 [Tier] 同构：字段都是【本次读数】，只用来让人认出来“是哪门课、多长、大概多少收益”，不参与决策。
     */
    data class CourseTier(
        val subEventType: Long,
        val name: String,
        val duration: String,
        val minutes: Int,
        /** 属性类别与单课加成（中文，仅显示）。 */
        val attrLabel: String,
        val attrGain: Int,
        val fee: Int,
        val stamina: Int,
        val clean: Int,
        val canDo: Boolean,
        /** 所属学园阶段（0~4）：课程目录按阶段读，跨阶段选课必须记住它来自哪个阶段。 */
        val stage: Long = -1L,
        /** v2701 新版课程唯一事件 ID（如 `middle-g5-07`）；旧版课程为空串。 */
        val eventId: String = "",
        /** v2701 单课学分收益；旧版课程为 0。 */
        val studyCredit: Int = 0,
        /** v2701 当前学园/年级展示名（如 `中级学园 5年级`）；旧版课程为空串。 */
        val gradeName: String = "",
        /** v2701 所属学园年级号（1..16；旧版或未知为 0）。 */
        val grade: Int = 0,
        /** v2701 已完成课时数。 */
        val completedLessons: Int = 0,
        /** v2701 结课所需总课时数。 */
        val totalLessons: Int = 0,
        /** v2701 是否已结课（`true` = 无首次结课属性奖励，按钮常为「进阶学习」）。 */
        val isCompleted: Boolean = false,
        /** v2701 课时进度原文（如 `已完成课时 0/5`）。 */
        val progressText: String = "",
        /** v2701 按钮原文（`去学习` / `进阶学习` / `未解锁`）。 */
        val buttonText: String = "",
        /** v2701 前置课程名（未解锁时用于界面展示）。 */
        val prereqName: String = "",
    ) {
        val isV2701: Boolean get() = eventId.isNotBlank()

        val effectiveCompleted: Boolean
            get() = isCompleted ||
                buttonText == "进阶学习" ||
                buttonText.contains("重修") ||
                progressText.contains("已结课") ||
                (totalLessons > 0 && completedLessons >= totalLessons)

        val remainingLessons: Int
            get() = if (effectiveCompleted || totalLessons <= 0) 0 else (totalLessons - completedLessons).coerceAtLeast(0)

        /** 尚未结课且有结课奖励轨道（或非 v2701 无轨道数据时保守返回 `!effectiveCompleted`）。 */
        val isUnfinishedCourse: Boolean get() = !effectiveCompleted

        /** 一行：`巨星自我修养（45分钟，+30魅力 学费141）`；不可做的标出来，别让人选了才发现做不了。 */
        val label: String
            get() = "$name（$duration，+$attrGain$attrLabel" +
                (if (studyCredit > 0) " +${studyCredit}学分" else "") +
                " 学费$fee" +
                (if (canDo) "" else if (isV2701) "，未解锁" else "，当前不可做") + "）"
    }

    /** v2701 实盘四大学园与年级元数据（覆盖全部 487 门课：初级/中级/高级 1~5 年级，进修学院 1~16 年级）。 */
    object V2701Schools {
        data class SchoolSpec(val stage: Int, val name: String, val maxGrade: Int)

        val ALL: List<SchoolSpec> = listOf(
            SchoolSpec(1, "初级学园", 5),
            SchoolSpec(2, "中级学园", 5),
            SchoolSpec(3, "高级学园", 5),
            SchoolSpec(4, "进修学院", 16),
        )

        fun nameOf(stage: Int): String = ALL.firstOrNull { it.stage == stage }?.name
            ?: if (stage > 0) "学园$stage" else ""

        fun maxGradeOf(stage: Int): Int = ALL.firstOrNull { it.stage == stage }?.maxGrade ?: 5

        fun defaultGradeName(stage: Int, grade: Int): String = when {
            grade <= 0 -> ""
            else -> "${grade}年级"
        }

        /** 官方纪念册风格中文年级名（1→一年级、2→二年级…16→十六年级）。 */
        fun chineseGradeName(grade: Int): String {
            if (grade <= 0) return ""
            val digits = arrayOf("", "一", "二", "三", "四", "五", "六", "七", "八", "九")
            val cn = when {
                grade in 1..9 -> digits[grade]
                grade == 10 -> "十"
                grade in 11..19 -> "十${digits[grade - 10]}"
                grade == 20 -> "二十"
                else -> grade.toString()
            }
            return "${cn}年级"
        }

        fun formatStageGrade(stage: Int, grade: Int, gradeName: String = ""): String {
            val s = nameOf(stage)
            val g = gradeName.trim().ifBlank { defaultGradeName(stage, grade) }
            return listOf(s, g).filter { it.isNotEmpty() }.joinToString(" ")
        }
    }

    /** v2701 指定学园/年级现读快照（用于排班选学院→年级→属性→钉课程与本地缓存）。 */
    data class GradeSummary(
        val grade: Int,
        val name: String,
        val locked: Boolean = false,
        val graduated: Boolean = false,
    )

    data class SchoolGradeCatalog(
        val stage: Int,
        val schoolName: String,
        val grade: Int,
        val gradeName: String,
        val grades: List<GradeSummary> = emptyList(),
        val courses: List<CourseTier> = emptyList(),
        val fetchedAtMs: Long = 0L,
    ) {
        fun encodeJson(): String = JSONObject().apply {
            put("stage", stage)
            put("school_name", schoolName)
            put("grade", grade)
            put("grade_name", gradeName)
            put("at", fetchedAtMs)
            put("grades", JSONArray().apply {
                grades.forEach { g ->
                    put(
                        JSONObject()
                            .put("g", g.grade)
                            .put("n", g.name)
                            .put("l", g.locked)
                            .put("d", g.graduated),
                    )
                }
            })
            put("courses", encodeCourses(courses))
        }.toString()

        companion object {
            fun fromV2701(cat: V2701StudyCatalog, nowMs: Long = System.currentTimeMillis()): SchoolGradeCatalog {
                val st = cat.stage
                val gr = cat.currentGrade?.grade ?: 0
                val sName = cat.schoolName.ifBlank { V2701Schools.nameOf(st) }
                val gName = cat.currentGrade?.name.orEmpty().ifBlank { V2701Schools.defaultGradeName(st, gr) }
                return SchoolGradeCatalog(
                    stage = st,
                    schoolName = sName,
                    grade = gr,
                    gradeName = gName,
                    grades = cat.grades.filter { it.grade > 0 }.map { g ->
                        GradeSummary(
                            grade = g.grade,
                            name = g.name.ifBlank { V2701Schools.defaultGradeName(st, g.grade) },
                            locked = g.locked,
                            graduated = g.graduated,
                        )
                    },
                    courses = ofV2701Catalog(cat),
                    fetchedAtMs = nowMs,
                )
            }

            fun parseJson(raw: String?): SchoolGradeCatalog? {
                if (raw.isNullOrBlank()) return null
                val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
                val st = o.optInt("stage", 0)
                if (st <= 0) return null
                val gradeList = ArrayList<GradeSummary>()
                o.optJSONArray("grades")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val g = arr.optJSONObject(i) ?: continue
                        val num = g.optInt("g", 0)
                        if (num <= 0) continue
                        gradeList += GradeSummary(
                            grade = num,
                            name = g.optString("n", "").ifBlank { V2701Schools.defaultGradeName(st, num) },
                            locked = g.optBoolean("l", false),
                            graduated = g.optBoolean("d", false),
                        )
                    }
                }
                return SchoolGradeCatalog(
                    stage = st,
                    schoolName = o.optString("school_name", "").ifBlank { V2701Schools.nameOf(st) },
                    grade = o.optInt("grade", 0),
                    gradeName = o.optString("grade_name", ""),
                    grades = gradeList,
                    courses = decodeCourses(o.optString("courses", "")),
                    fetchedAtMs = o.optLong("at", 0L),
                )
            }
        }
    }

    /** 课程 → 一行串（与 encode 同一套分隔符清洗；尾部扩展字段向后兼容旧解码器）。 */
    fun encodeCourses(items: List<CourseTier>): String =
        items.joinToString(",") {
            listOf(
                it.subEventType, clean(it.name), clean(it.duration), it.minutes, clean(it.attrLabel),
                it.attrGain, it.fee, it.stamina, it.clean, if (it.canDo) 1 else 0, it.stage,
                clean(it.eventId), it.studyCredit, clean(it.gradeName),
                it.grade, it.completedLessons, it.totalLessons, if (it.isCompleted) 1 else 0,
                clean(it.progressText), clean(it.buttonText), clean(it.prereqName),
            ).joinToString("|")
        }

    /** UI 侧读回课程；格式不对的记录直接丢，兼容 10/11/14/21 字段历史格式。 */
    fun decodeCourses(text: String): List<CourseTier> {
        if (text.isBlank()) return emptyList()
        return text.split(',').mapNotNull { rec ->
            val f = rec.split('|')
            if (f.size < 10) return@mapNotNull null
            CourseTier(
                subEventType = f[0].toLongOrNull() ?: return@mapNotNull null,
                name = f[1], duration = f[2], minutes = f[3].toIntOrNull() ?: 0,
                attrLabel = f[4], attrGain = f[5].toIntOrNull() ?: 0, fee = f[6].toIntOrNull() ?: 0,
                stamina = f[7].toIntOrNull() ?: 0, clean = f[8].toIntOrNull() ?: 0, canDo = f[9] == "1",
                stage = f.getOrNull(10)?.toLongOrNull() ?: -1L,
                eventId = f.getOrNull(11).orEmpty(),
                studyCredit = f.getOrNull(12)?.toIntOrNull() ?: 0,
                gradeName = f.getOrNull(13).orEmpty(),
                grade = f.getOrNull(14)?.toIntOrNull() ?: 0,
                completedLessons = f.getOrNull(15)?.toIntOrNull() ?: 0,
                totalLessons = f.getOrNull(16)?.toIntOrNull() ?: 0,
                isCompleted = f.getOrNull(17) == "1",
                progressText = f.getOrNull(18).orEmpty(),
                buttonText = f.getOrNull(19).orEmpty(),
                prereqName = f.getOrNull(20).orEmpty(),
            )
        }
    }

    /** 从服务器课程条目拼一条课程记录（数字与决策同一口径，都是本次读数）。 */
    fun ofCourse(c: CourseInfo, durationText: String, stage: Long = -1L): CourseTier = CourseTier(
        subEventType = c.subEventType,
        name = c.name,
        duration = durationText.ifEmpty { "${c.durationMin}分钟" },
        minutes = c.durationMin,
        attrLabel = when (c.attr) {
            Attr.STRENGTH -> "力量"; Attr.INTEL -> "智力"; Attr.CHARM -> "魅力"; Attr.RANDOM -> "随机"; else -> "属性"
        },
        attrGain = c.attrGain,
        fee = c.fee, stamina = c.staminaCost, clean = c.cleanCost, canDo = c.canDo, stage = stage,
    )

    /**
     * 将 v2701 `0x9fc1_0` 学习课程目录转为排班/UI 展示列表：
     * - `canDo` 以「未锁定且按钮非未解锁」为准，避免刷新瞬间体力不足把整页标成不可做；
     * - 已解锁课程排在前面，按时长升序排列，保留原目录下各课相对顺序。
     */
    fun ofV2701Catalog(catalog: V2701StudyCatalog): List<CourseTier> {
        if (catalog.offers.isEmpty()) return emptyList()
        val gradeLabel = listOf(catalog.schoolName.trim(), catalog.currentGrade?.name?.trim().orEmpty())
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        val gradeNum = catalog.currentGrade?.grade ?: 0
        return catalog.offers.mapIndexedNotNull { idx, offer ->
            if (offer.name.isBlank() || offer.eventId.isBlank()) return@mapIndexedNotNull null
            val attr = offer.primaryAttrLabel ?: "属性"
            val gain = offer.attrGain(if (attr == "属性") "" else attr).toInt()
            val unlocked = !offer.locked && offer.buttonText != "未解锁"
            val mins = offer.durationMin
            idx to CourseTier(
                subEventType = 0L,
                name = offer.name,
                duration = offer.durationText.ifBlank { if (mins > 0) "${mins}分钟" else "" },
                minutes = mins,
                attrLabel = attr,
                attrGain = gain,
                fee = offer.goldCost.toInt(),
                stamina = offer.staminaCost.toInt(),
                clean = offer.cleanCost.toInt(),
                canDo = unlocked,
                stage = catalog.stage.toLong(),
                eventId = offer.eventId,
                studyCredit = offer.studyCredit.toInt(),
                gradeName = gradeLabel,
                grade = gradeNum,
                completedLessons = offer.effectiveCompletedLessons,
                totalLessons = offer.effectiveTotalLessons,
                isCompleted = offer.effectiveIsCompleted,
                progressText = offer.progressText,
                buttonText = offer.buttonText,
                prereqName = offer.prereq?.name.orEmpty(),
            )
        }.sortedWith(
            compareByDescending<Pair<Int, CourseTier>> { it.second.canDo }
                .thenBy { it.second.effectiveCompleted }
                .thenBy { it.second.minutes }
                .thenBy { it.first },
        ).map { it.second }
    }

    /**
     * 合并新旧持久化课程目录：同阶段同版本保留更高的单课满额属性/学分收益（避免夜间疲劳期推送的折后读数覆盖白天满额值）；
     * 学园阶段变化、新旧版目录切换或 v2701 年级变化时直接以新目录为准。
     */
    fun mergeCourseTiersKeepingPeak(existing: List<CourseTier>, incoming: List<CourseTier>): List<CourseTier> {
        if (existing.isEmpty()) return incoming
        if (incoming.isEmpty()) return existing
        val oldV27 = existing.any { it.isV2701 }
        val newV27 = incoming.any { it.isV2701 }
        if (oldV27 != newV27) return incoming
        val oldStage = existing.firstOrNull { it.stage >= 0L }?.stage ?: -1L
        val newStage = incoming.firstOrNull { it.stage >= 0L }?.stage ?: -1L
        if (oldStage >= 0L && newStage >= 0L && oldStage != newStage) return incoming
        val oldGrade = existing.firstOrNull { it.gradeName.isNotBlank() }?.gradeName.orEmpty()
        val newGrade = incoming.firstOrNull { it.gradeName.isNotBlank() }?.gradeName.orEmpty()
        if (oldGrade.isNotEmpty() && newGrade.isNotEmpty() && oldGrade != newGrade) return incoming
        fun keyOf(t: CourseTier): String = when {
            t.eventId.isNotBlank() -> "ev:${t.eventId}"
            t.subEventType > 0L -> "sub:${t.subEventType}"
            else -> "n:${t.name}:${t.minutes}"
        }
        val oldByKey = existing.associateBy(::keyOf)
        return incoming.map { cur ->
            val prev = oldByKey[keyOf(cur)] ?: return@map cur
            val bestGain = maxOf(cur.attrGain, prev.attrGain)
            val bestCredit = maxOf(cur.studyCredit, prev.studyCredit)
            if (bestGain != cur.attrGain || bestCredit != cur.studyCredit) {
                cur.copy(attrGain = bestGain, studyCredit = bestCredit)
            } else cur
        }
    }

    /** 一个冒险选项（只到界面用来“按名字选人”，数字仍是本次读数）。 */
    data class AdventureTier(
        val subEventType: Long,
        val name: String,
        val duration: String,
        val minutes: Int,
        val canDo: Boolean,
    ) {
        val label: String
            get() = "$name（${duration.ifBlank { "${minutes}分钟" }}" + (if (canDo) "" else "，当前不可做") + "）"
    }

    fun encodeAdventures(items: List<AdventureTier>): String =
        items.joinToString(",") {
            listOf(it.subEventType, clean(it.name), clean(it.duration), it.minutes, if (it.canDo) 1 else 0).joinToString("|")
        }

    fun decodeAdventures(text: String): List<AdventureTier> {
        if (text.isBlank()) return emptyList()
        return text.split(',').mapNotNull { rec ->
            val f = rec.split('|')
            if (f.size < 5) return@mapNotNull null
            AdventureTier(
                subEventType = f[0].toLongOrNull() ?: return@mapNotNull null,
                name = f[1], duration = f[2], minutes = f[3].toIntOrNull() ?: 0, canDo = f[4] == "1",
            )
        }
    }

    /** 从服务器冒险条目拼一条记录。 */
    fun ofAdventure(a: AdventureInfo, durationText: String): AdventureTier = AdventureTier(
        subEventType = a.subEventType,
        name = a.name,
        duration = durationText.ifEmpty { "${a.durationMin}分钟" },
        minutes = a.durationMin,
        canDo = a.canDo,
    )

    /** 下拉框内容：目录里出现过的职业（按服务器给的顺序，只包含该账号当前解得开的）。 */
    fun careers(tiers: List<Tier>): List<Pair<Long, String>> {
        val seen = LinkedHashMap<Long, String>()
        tiers.forEach { if (it.careerType > 0 && !seen.containsKey(it.careerType)) seen[it.careerType] = it.careerName }
        return seen.entries.map { it.key to it.value }
    }

    /** 本次读数下性价比最高的【一组】档位。
     * 之所以是一组而不是一个：真机实测 8 个职业的四个档位数字完全相同（拿任何一个算出来都一样），
     * 这种情况给个“最佳职业/最佳档”是误导，所以并列时只说“并列”。 */
    data class Best(val tied: List<Tier>) {
        val unique: Boolean get() = tied.size == 1
        val perHour: String get() = tied.first().pphText
    }

    /** 本次读数下【某一职业】性价比最高的那些档（自动档的口径就是它；不可做的不参与）。 */
    fun best(tiers: List<Tier>, careerType: Long = 0): Best? {
        val pool = tiers.filter { it.canDo && (careerType <= 0 || it.careerType == careerType) }
        if (pool.isEmpty()) return null
        val top = pool.maxOf { roundRate(it.pointsPerHour) }
        // 先化成 0.1 精度的整数再比，避开浮点尾数把“完全相等”误判成“略高一点”
        return Best(pool.filter { roundRate(it.pointsPerHour) >= top })
    }

    /** 给日志与界面用的一句话结论（数字均来自本次读数）；并列时不报唯一选项。 */
    fun verdict(tiers: List<Tier>, careerType: Long = 0): String? {
        val b = best(tiers, careerType) ?: return null
        return if (b.unique) {
            val t = b.tied.first()
            "「${t.jobName}」（${t.duration}）≈ ${b.perHour} 点/小时"
        } else {
            "本次读数共 ${b.tied.size} 项并列第一（≈ ${b.perHour} 点/小时，各职业/档位无差别）"
        }
    }

    private fun roundRate(x: Double): Long = Math.round(x * 10)

    /**
     * 当场现算的版本：给一组 (显示名, 分钟, 工分) 就回“唯一最优”或“几项并列”。
     * 给 QQ 进程用：那边的数字就在手上，没必要绕一圈去读界面的缓存。
     */
    fun verdictOf(pairs: List<Triple<String, Int, Int>>): String? {
        val pool = pairs.filter { it.second > 0 }
        if (pool.isEmpty()) return null
        val rates = pool.map { Math.round(it.third * 10.0 / it.second) }
        val top = rates.max()
        val tied = pool.filterIndexed { i, _ -> rates[i] >= top }
        val perHour = "%.1f".format(tied.first().third * 60.0 / tied.first().second)
        return if (tied.size == 1) "「${tied.first().first}」${tied.first().second}min ≈ $perHour 点/小时"
        else "${tied.size} 项并列 ≈ $perHour 点/小时（本次读数无差别）"
    }

    /** QQ 进程侧：把刚读到的目录编成一行串发回 UI 进程（尾部 3 字段为 v2701 可选扩展，向后兼容旧解码器）。 */
    fun encode(tiers: List<Tier>): String =
        tiers.joinToString(",") {
            val base = listOf(
                it.careerType, clean(it.careerName), it.subEventType, clean(it.jobName),
                clean(it.duration), it.minutes, it.points, it.stamina, it.clean, if (it.canDo) 1 else 0,
            )
            if (it.isV2701 || it.goldBase > 0 || it.quality > 0) {
                (base + listOf(it.goldBase, it.quality, clean(it.eventId))).joinToString("|")
            } else {
                base.joinToString("|")
            }
        }

    /** UI 侧：读回目录（兼容 10 字段旧格式与 13 字段 v2701 格式）。 */
    fun decode(text: String): List<Tier> {
        if (text.isBlank()) return emptyList()
        return text.split(',').mapNotNull { rec ->
            val f = rec.split('|')
            if (f.size < 10) return@mapNotNull null
            Tier(
                careerType = f[0].toLongOrNull() ?: return@mapNotNull null,
                careerName = f[1],
                subEventType = f[2].toLongOrNull() ?: return@mapNotNull null,
                jobName = f[3],
                duration = f[4],
                minutes = f[5].toIntOrNull() ?: 0,
                points = f[6].toIntOrNull() ?: 0,
                stamina = f[7].toIntOrNull() ?: 0,
                clean = f[8].toIntOrNull() ?: 0,
                canDo = f[9] == "1",
                goldBase = f.getOrNull(10)?.toIntOrNull() ?: 0,
                quality = f.getOrNull(11)?.toIntOrNull() ?: 0,
                eventId = f.getOrNull(12).orEmpty(),
            )
        }
    }

    /** 从服务器条目拼一条目录记录（收益/消耗数字走 SceneEconomics，与决策同一口径）。 */
    fun of(job: JobInfo, careerName: String, durationText: String): Tier = Tier(
        careerType = job.careerType,
        careerName = careerName,
        subEventType = job.subEventType,
        jobName = job.name,
        duration = durationText.ifEmpty { "${job.durationMin}分钟" },
        minutes = job.durationMin,
        points = job.points,
        stamina = job.staminaCost,
        clean = job.cleanCost,
        canDo = job.canDo,
        goldBase = if (job.incomeKnown) job.income else 0,
        quality = job.quality,
        eventId = job.v2701EventId,
    )

    /** 将 v2701 `0x9fc2_0` 打工委托目录转为 UI 展示列表。 */
    fun ofV2701WorkCatalog(catalog: V2701WorkCatalog, fallbackCareerName: String = ""): List<Tier> {
        if (catalog.offers.isEmpty()) return emptyList()
        val cName = catalog.careerName.ifBlank { fallbackCareerName }.ifBlank { "type=${catalog.careerType}" }
        return catalog.offers.mapNotNull { o ->
            if (o.eventId.isBlank() || o.name.isBlank()) return@mapNotNull null
            val job = o.toJobInfo(catalog.careerType)
            of(job, cName, o.durationText.ifBlank { if (o.durationMin > 0) "${o.durationMin}分钟" else "" })
        }
    }

    /** 目录读数已过期（超过 10 分钟）：疲劳/体力一变，服务器给的数字就变，旧读数只能当参考。 */
    fun isStale(at: Long, now: Long = System.currentTimeMillis()): Boolean = at <= 0L || now - at > 10 * 60_000L

    private fun clean(s: String): String = s.replace('|', ' ').replace(',', ' ').replace('，', ' ')
}

package io.github.juwanhwang.autoqqpet.pet

/** v2701 职业晋升属性门槛条目（`0x9b62_1` `detail.f8.f11.f2[]` = `l5/h`）。 */
data class CareerRequiredAttr(
    val name: String = "",
    val current: Long = 0L,
    val target: Long = 0L,
    val text: String = "",
    val satisfied: Boolean = false,
) {
    val attr: Attr?
        get() = when {
            name.contains("力量") || text.contains("力量") -> Attr.STRENGTH
            name.contains("智力") || text.contains("智力") -> Attr.INTEL
            name.contains("魅力") || text.contains("魅力") -> Attr.CHARM
            else -> null
        }
}

/** v2701 职业晋升工分门槛（`0x9b62_1` `detail.f8.f12` = `l5/m`）。 */
data class CareerRequiredCredit(
    val name: String = "",
    val current: Long = 0L,
    val target: Long = 0L,
    val text: String = "",
    val satisfied: Boolean = false,
)

/** v2701 职业晋升付费门槛（`0x9b62_1` `detail.f8.f13` = `l5/n`）。 */
data class CareerRequiredPayment(
    val needPay: Boolean = false,
    val label: String = "",
    val cost: Long = 0L,
    val text: String = "",
    val satisfied: Boolean = false,
)

/**
 * v2701 职业晋升前置必修课程条目（`0x9b62_1` `detail.f8.f14.f10[]` = `l5/i`）。
 *
 * QQ 9.3.95 `pet_job_tree.apk` `r5/c2.smali:241-250` 字节码实锤：
 * - `f10`（[finished]）为正向布尔：`true` = 已达成（绿勾），`false` = 未达成（灰未勾，需继续在学园学习直至达标，如刷出鎏金）；
 * - `f5`（[jumpUrl]）携带 `school_stage` / `school_grade` / `event_id`；缺失时由 `f2`（[source]，如「初级学园 3年级」「初三」）兜底解析。
 */
data class CareerRequiredCourse(
    val name: String = "",
    val source: String = "",
    val cover: String = "",
    val courseId: String = "",
    val jumpUrl: String = "",
    val finished: Boolean = false,
) {
    val schoolStage: Int
        get() = queryInt(jumpUrl, "school_stage")
            ?: queryInt(jumpUrl, "stage")
            ?: parseSourceStageGrade(source)?.first
            ?: 0

    val schoolGrade: Int
        get() = queryInt(jumpUrl, "school_grade")
            ?: queryInt(jumpUrl, "grade")
            ?: parseSourceStageGrade(source)?.second
            ?: 0

    val eventId: String
        get() = queryString(jumpUrl, "event_id")
            ?.takeIf { it.isNotBlank() }
            ?: courseId.trim()

    val sourceTag: String
        get() = source.trim().ifBlank {
            val st = schoolStage
            val gr = schoolGrade
            if (st > 0) JobCatalog.V2701Schools.formatStageGrade(st, gr) else ""
        }

    val displayLabel: String
        get() = buildString {
            val nm = name.trim().ifBlank { eventId.ifBlank { "必修课" } }
            append(nm)
            val src = sourceTag
            if (src.isNotEmpty()) append("（$src）")
        }

    companion object {
        private fun queryString(url: String, key: String): String? {
            if (url.isBlank()) return null
            val re = Regex("""(?:[?&]|^)${Regex.escape(key)}=([^&#]+)""")
            return re.find(url)?.groupValues?.getOrNull(1)?.trim()
        }

        private fun queryInt(url: String, key: String): Int? =
            queryString(url, key)?.toIntOrNull()?.takeIf { it > 0 }

        /**
         * 解析中文课程来源文案为 `(stage, grade)`（对齐 `JobCatalog.V2701Schools`：`1=初级/2=中级/3=高级/4=进修`）：
         * 支持「初级学园 3年级」「初三」「中级学园 2年级」「中二」「高级学园 1年级」「高一」「进修学院 研修生Ⅱ / 12年级」等。
         */
        internal fun parseSourceStageGrade(raw: String): Pair<Int, Int>? {
            val s = raw.trim()
            if (s.isEmpty()) return null
            val stage = when {
                s.contains("初级") || s.startsWith("初") -> 1
                s.contains("中级") || s.startsWith("中") -> 2
                s.contains("高级") || s.startsWith("高") -> 3
                s.contains("进修") || s.contains("研修") -> 4
                else -> 0
            }
            if (stage <= 0) return null
            val numGrade = Regex("""(\d+)\s*年级?""").find(s)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""(?:学园|学院|研修生|初级|中级|高级|进修)\s*(\d+)""").find(s)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (numGrade != null && numGrade > 0) return stage to numGrade
            val parsed = parseCnOrRomanGrade(s)
            return stage to parsed
        }

        private fun parseCnOrRomanGrade(s: String): Int {
            val roman = Regex("""([ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ]+|IV|III|II|I|V)(?:$|[^A-Za-z])""").find(s)?.groupValues?.getOrNull(1)
            when (roman) {
                "Ⅰ", "I" -> return 1
                "Ⅱ", "II" -> return 2
                "Ⅲ", "III" -> return 3
                "Ⅳ", "IV" -> return 4
                "Ⅴ", "V" -> return 5
                "Ⅵ" -> return 6
                "Ⅶ" -> return 7
                "Ⅷ" -> return 8
                "Ⅸ" -> return 9
                "Ⅹ" -> return 10
            }
            val cn = Regex("""(?:[初中高]|学园\s*|学院\s*|研修生\s*)([一二三四五六七八九十]{1,3})""").find(s)?.groupValues?.getOrNull(1)
                ?: Regex("""([一二三四五六七八九十]{1,3})\s*年级""").find(s)?.groupValues?.getOrNull(1)
                ?: return 0
            return when (cn) {
                "一" -> 1
                "二" -> 2
                "三" -> 3
                "四" -> 4
                "五" -> 5
                "六" -> 6
                "七" -> 7
                "八" -> 8
                "九" -> 9
                "十" -> 10
                "十一" -> 11
                "十二" -> 12
                "十三" -> 13
                "十四" -> 14
                "十五" -> 15
                "十六" -> 16
                else -> 0
            }
        }
    }
}

/**
 * 职业树节点详情（0x9b62_1 `l5/d` `CareerItemDetail` + v2701 `f8` = `l5/j` `CareerUpDetail`）。
 * 服务端已把基础资格预计算到节点的 `canUnlock`/`canGoStudy`/`canGoWork`，v2701 `f100=4` 额外下发结构化属性/工分/金币/必修课前置条件。
 */
data class CareerNodeDetail(
    val conditionText: String = "",
    val introText: String = "",
    val upgradeText: String = "",
    val rewardTitle: String = "",
    val upTitle: String = "",
    val requiredAttrs: List<CareerRequiredAttr> = emptyList(),
    val requiredCredit: CareerRequiredCredit? = null,
    val requiredPayment: CareerRequiredPayment? = null,
    val requiredCourseTitle: String = "",
    val requiredCourseSubtitle: String = "",
    val requiredCourses: List<CareerRequiredCourse> = emptyList(),
) {
    /** 尚未达成的必修课程列表（`finished == false`）。 */
    val unfinishedRequiredCourses: List<CareerRequiredCourse>
        get() = requiredCourses.filter { !it.finished && (it.name.isNotBlank() || it.eventId.isNotBlank()) }

    val hasUnfinishedRequiredCourse: Boolean
        get() = unfinishedRequiredCourses.isNotEmpty()
}

/**
 * 职业树单个层级节点（0x9b62_1 `Lf5/c` `CareerItem`）。
 *
 * 层级枚举：`100`=见习、`200`=初级、`300`=中级、`400`=高级、`500`=大师（未上线，必须忽略）。
 * 判定口径与 QQ 9.3.95 `pet_job_tree.apk` 客户端保持一致：
 * - [isValidTier]：非空占位且层级在 `100..400`；
 * - [isOwned]：有效层级且 `unlocked && promoted`（`f4 && f6`）；
 * - [isUnlockable]：有效层级且未拥有且 `canUnlock && !canGoStudy && !canGoWork`（`f12 && !f14 && !f15`）。
 */
data class CareerNode(
    val careerType: Int,
    val careerName: String,
    val name: String,
    val level: Int,
    val unlocked: Boolean,
    val isEquipped: Boolean = false,
    val promoted: Boolean = false,
    val detail: CareerNodeDetail = CareerNodeDetail(),
    val isBlank: Boolean = false,
    val icon: String = "",
    val lockedIcon: String = "",
    val maxStars: Int = 0,
    val curStars: Int = 0,
    val canUnlock: Boolean = false,
    val unlockCost: Long = 0L,
    val canGoStudy: Boolean = false,
    val canGoWork: Boolean = false,
) {
    /** 节点唯一键（用于 `0x9c1d_0` 与待确认去重跟踪）：`${careerType}_${level}`。 */
    val nodeKey: String get() = "${careerType}_${level}"

    /** 有效可操作层级：非空占位，且排除尚未上线的 `500`（大师）及其他未知层级。 */
    val isValidTier: Boolean get() = !isBlank && level in VALID_LEVELS

    /** 已拥有且可展示（对应 QQ 客户端 `f4 && f6`）。 */
    val isOwned: Boolean get() = isValidTier && unlocked && promoted

    /** 服务端判定已满足前置条件且可直接花费金币解锁（对应 QQ 客户端按钮逻辑 `f12 && !f14 && !f15`）。 */
    val isUnlockable: Boolean get() = isValidTier && !isOwned && canUnlock && !canGoStudy && !canGoWork

    /** 优先展示真实职业名，未解锁或占位时回退列标题或默认名。 */
    val displayName: String
        get() = when {
            name.isNotBlank() && name.none { it == '?' || it == '？' } -> name
            careerType == MASTER_TYPE && level == MASTER_LEVEL -> defaultCareerName(MASTER_TYPE)
            careerName.isNotBlank() && careerName.none { it == '?' || it == '？' } -> careerName
            else -> defaultCareerName(careerType)
        }

    /** 中文层级名。 */
    val tierLabel: String
        get() = when (level) {
            LEVEL_APPRENTICE -> "见习"
            LEVEL_JUNIOR -> "初级"
            LEVEL_MID -> "中级"
            LEVEL_SENIOR -> "高级"
            LEVEL_MASTER_FUTURE -> "大师"
            else -> "L$level"
        }

    companion object {
        const val LEVEL_APPRENTICE = 100
        const val LEVEL_JUNIOR = 200
        const val LEVEL_MID = 300
        const val LEVEL_SENIOR = 400
        const val LEVEL_MASTER_FUTURE = 500

        /** 当前已上线可操作的 1~4 层层级集合（显式忽略 500）。 */
        val VALID_LEVELS: Set<Int> = setOf(LEVEL_APPRENTICE, LEVEL_JUNIOR, LEVEL_MID, LEVEL_SENIOR)

        /** 三个隐藏职业分组类型：5=武术家（力量）、6=梦境旅人（智力）、7=大明星（魅力）。 */
        val HIDDEN_TYPES: List<Int> = listOf(5, 6, 7)

        /**
         * v2701 新版三隐藏职业的内置鎏金必修课兜底规格：
         * QQ 9.3.95 `pet_job_tree.apk`（`s5/b.java` / `s5/h.java`）实锤：隐藏职业未显现（`???`）时，
         * 服务端 `0x9b62_1` 不会提前下发 `detail.f8.f14` 必修课列表；仅在 `0x9b62_1` 未下发必修课且
         * 目标隐藏职业仍未拥有/不可直接解锁时，由学习纪念册（`0x9fbf_0(tab=1)` + `0x9fc0_0`）核实是否已出鎏金。
         */
        data class HiddenCareerCourseSpec(
            val careerType: Int,
            val courseName: String,
            val preferredStage: Int = 1,
        )

        val HIDDEN_GILDED_COURSE_SPECS: List<HiddenCareerCourseSpec> = listOf(
            HiddenCareerCourseSpec(careerType = 5, courseName = "武术站桩入门", preferredStage = 1), // 武术家（力量）
            HiddenCareerCourseSpec(careerType = 6, courseName = "梦境沙盘搭建", preferredStage = 1), // 梦境旅人（智力）
            HiddenCareerCourseSpec(careerType = 7, courseName = "节奏节拍入门", preferredStage = 1), // 大明星（魅力）
        )

        /** 在学习纪念册中检索某门必修课鎏金状态的纯逻辑结果。 */
        data class StudyCourseGildedCheck(
            val found: Boolean,
            val hasGilded: Boolean,
            val courseName: String = "",
            val stage: Int = 0,
            val grade: Int = 0,
            val jumpUrl: String = "",
        )

        /**
         * 在学习纪念册总览（`0x9fbf_0(tab=1)`）与单册明细（`0x9fc0_0`）中检索指定课程是否已获得鎏金及以上单卡：
         * - 同时兼容「一课多卡（纪念/珍藏/鎏金）」和「单张结课证升品（`quality >= 3/1103` 或 `f7=true`）」；
         * - 同时从 `o5/d.f10` 跳转链接、单册标题与学园分区中提取 `(stage, grade)`，供跨年级精准定位课程。
         */
        fun findStudyCourseGildedStatus(
            courseName: String,
            studyAlbumList: V2701AlbumList?,
            studyAlbumDetails: Map<String, V2701AlbumDetail>,
        ): StudyCourseGildedCheck {
            val target = courseName.trim()
            if (target.isEmpty() || studyAlbumDetails.isEmpty()) {
                return StudyCourseGildedCheck(found = false, hasGilded = false)
            }
            val metaByAlbumId = LinkedHashMap<String, Pair<Int, V2701AlbumSummary>>()
            if (studyAlbumList != null) {
                studyAlbumList.sections.forEachIndexed { idx, sec ->
                    val st = sec.resolveSchoolStage(fallbackIndex = idx + 1)
                    sec.albums.forEach { alb ->
                        if (alb.albumId.isNotBlank()) metaByAlbumId[alb.albumId] = st to alb
                    }
                }
                studyAlbumList.albums.forEach { alb ->
                    if (alb.albumId.isNotBlank() && alb.albumId !in metaByAlbumId) {
                        val st = V2701AlbumSection.resolveSchoolStage(alb.sectionName, alb.sectionId)
                        metaByAlbumId[alb.albumId] = st to alb
                    }
                }
            }
            val orderedAlbumIds = buildList {
                metaByAlbumId.keys.forEach { if (it in studyAlbumDetails) add(it) }
                studyAlbumDetails.keys.forEach { if (it !in metaByAlbumId) add(it) }
            }
            for (albId in orderedAlbumIds) {
                val detail = studyAlbumDetails[albId] ?: continue
                val group = detail.cardGroups.firstOrNull { it.matchesCourseName(target) } ?: continue
                val jumpUrl = group.firstJumpUrl
                val meta = metaByAlbumId[albId]
                val secStage = meta?.first ?: 0
                val albName = meta?.second?.name.orEmpty()
                val secName = meta?.second?.sectionName.orEmpty()
                val resolved = resolveStageGradeFromAlbum(
                    jumpUrl = jumpUrl,
                    sectionStage = secStage,
                    sectionName = secName,
                    albumName = albName,
                    detailTitle = detail.title,
                    detailSubtitle = detail.subtitle,
                )
                return StudyCourseGildedCheck(
                    found = true,
                    hasGilded = group.hasUnlockedGilded,
                    courseName = group.title.trim().ifBlank { target },
                    stage = resolved.first,
                    grade = resolved.second,
                    jumpUrl = jumpUrl,
                )
            }
            return StudyCourseGildedCheck(found = false, hasGilded = false)
        }

        private fun resolveStageGradeFromAlbum(
            jumpUrl: String,
            sectionStage: Int,
            sectionName: String,
            albumName: String,
            detailTitle: String,
            detailSubtitle: String,
        ): Pair<Int, Int> {
            val fromUrl = CareerRequiredCourse(jumpUrl = jumpUrl)
            var stage = fromUrl.schoolStage
            var grade = fromUrl.schoolGrade
            val candidates = listOf(
                detailTitle,
                albumName,
                listOf(sectionName, albumName).filter { it.isNotBlank() }.joinToString(" "),
                detailSubtitle,
                sectionName,
            )
            for (text in candidates) {
                if (stage > 0 && grade > 0) break
                val parsed = CareerRequiredCourse.parseSourceStageGrade(text) ?: continue
                if (stage <= 0 && parsed.first > 0) stage = parsed.first
                if (grade <= 0 && parsed.second > 0) grade = parsed.second
            }
            if (stage <= 0 && sectionStage > 0) stage = sectionStage
            if (grade <= 0) {
                val joined = listOf(albumName, detailTitle, detailSubtitle).joinToString(" ")
                grade = Regex("""(\d+)\s*年级?""").find(joined)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.takeIf { it > 0 }
                    ?: when {
                        joined.contains("一年级") -> 1
                        joined.contains("二年级") -> 2
                        joined.contains("三年级") -> 3
                        joined.contains("四年级") -> 4
                        else -> 0
                    }
            }
            return stage to grade
        }

        /** 万象宗师所在列与层级（`careerType=8, careerLevel=400`）。 */
        const val MASTER_TYPE = 8
        const val MASTER_LEVEL = LEVEL_SENIOR

        fun defaultCareerName(careerType: Int): String = when (careerType) {
            5 -> "武术家"
            6 -> "梦境旅人"
            7 -> "大明星"
            8 -> "万象宗师"
            else -> "职业$careerType"
        }

        /** 大类职业标准名（实机 `0x9fbf_0` / `0x9b62_1` 核验：`1=画师, 2=侦探, 3=魔法师, 4=大厨, 5=武术家, 6=梦境旅人, 7=大明星, 8=万象宗师`）。 */
        fun majorCareerName(careerType: Int): String = when (careerType) {
            1 -> "画师"
            2 -> "侦探"
            3 -> "魔法师"
            4 -> "大厨"
            5 -> "武术家"
            6 -> "梦境旅人"
            7 -> "大明星"
            8 -> "万象宗师"
            else -> "职业$careerType"
        }

        fun defaultHiddenAttr(careerType: Int): Attr? = when (careerType) {
            5 -> Attr.STRENGTH
            6 -> Attr.INTEL
            7 -> Attr.CHARM
            else -> null
        }
    }
}

/** 职业树单列（0x9b62_1 `Lf5/f` `CareerLevelItems`）。 */
data class CareerColumn(
    val careerType: Int,
    val icon: String = "",
    val careerName: String = "",
    val nodes: List<CareerNode> = emptyList(),
)

/** 职业树完整快照（0x9b62_1 `Lf5/j` `GetCareerLevelTreeRsp`）。 */
data class JobTree(
    val title: String = "",
    val attrs: Attributes? = null,
    val columns: List<CareerColumn> = emptyList(),
) {
    val allNodes: List<CareerNode> get() = columns.flatMap { it.nodes }

    val validNodes: List<CareerNode> get() = allNodes.filter { it.isValidTier }

    fun column(careerType: Int): CareerColumn? = columns.firstOrNull { it.careerType == careerType }

    fun findNode(careerType: Int, level: Int): CareerNode? =
        column(careerType)?.nodes?.firstOrNull { !it.isBlank && it.level == level }

    /**
     * 为尚未显现（`???`）且服务端 `0x9b62_1` 未下发 `requiredCourses` 的三隐藏职业注入学习纪念册核实出的鎏金必修课兜底：
     * - 仅当对应隐藏职业 `!isOwned && !isUnlockable && detail.requiredCourses.isEmpty()`，且在学习纪念册单册中
     *   **确实找到对应课程且尚未获得鎏金及以上单卡**时才注入；
     * - 已拥有、可直接解锁、服务端已下发必修课、已出鎏金卡或学习纪念册中查无该课时原样返回，零误判、绝不死循环。
     */
    fun withHiddenGildedFallbacksFromAlbums(
        studyAlbumList: V2701AlbumList?,
        studyAlbumDetails: Map<String, V2701AlbumDetail>,
    ): JobTree {
        if (studyAlbumDetails.isEmpty() || columns.isEmpty()) return this
        val injections = LinkedHashMap<Int, CareerRequiredCourse>()
        for (spec in CareerNode.HIDDEN_GILDED_COURSE_SPECS) {
            val node = hiddenTier1(spec.careerType) ?: continue
            if (node.isOwned || node.isUnlockable || node.detail.requiredCourses.isNotEmpty()) continue
            val chk = CareerNode.findStudyCourseGildedStatus(spec.courseName, studyAlbumList, studyAlbumDetails)
            if (!chk.found || chk.hasGilded) continue
            val effectiveStage = chk.stage.takeIf { it > 0 } ?: spec.preferredStage
            val srcLabel = if (effectiveStage > 0) {
                JobCatalog.V2701Schools.formatStageGrade(effectiveStage, chk.grade)
            } else ""
            injections[spec.careerType] = CareerRequiredCourse(
                name = chk.courseName.ifBlank { spec.courseName },
                source = srcLabel,
                jumpUrl = chk.jumpUrl,
                finished = false,
            )
        }
        if (injections.isEmpty()) return this
        val newCols = columns.map { col ->
            val req = injections[col.careerType] ?: return@map col
            val targetNode = hiddenTier1(col.careerType) ?: return@map col
            col.copy(
                nodes = col.nodes.map { n ->
                    if (n.level == targetNode.level && !n.isBlank && n.detail.requiredCourses.isEmpty()) {
                        n.copy(detail = n.detail.copy(requiredCourses = listOf(req)))
                    } else {
                        n
                    }
                },
            )
        }
        return copy(columns = newCols)
    }

    fun findNodeByKey(nodeKey: String): CareerNode? {
        val parts = nodeKey.split('_')
        if (parts.size != 2) return null
        val t = parts[0].toIntOrNull() ?: return null
        val l = parts[1].toIntOrNull() ?: return null
        return findNode(t, l)
    }

    /**
     * 隐藏职业（`careerType` 5/6/7）的一层节点：取该列中非空占位且属于有效层级（100..400）的最低 `level`。
     */
    fun hiddenTier1(careerType: Int): CareerNode? {
        if (careerType !in CareerNode.HIDDEN_TYPES) return null
        return column(careerType)?.nodes
            ?.filter { it.isValidTier }
            ?.minByOrNull { it.level }
    }

    /**
     * 万象宗师节点：优先取 `careerType == 8 && level == 400 && !isBlank`，
     * 若服务端后续调整层级，仅回退到明确标明宗师的节点，避免把同列的小乞丐当成已解锁的宗师。
     */
    fun masterNode(): CareerNode? {
        val col = column(CareerNode.MASTER_TYPE) ?: return null
        return col.nodes.firstOrNull { !it.isBlank && it.level == CareerNode.MASTER_LEVEL }
            ?: col.nodes.filter { it.isValidTier && "宗师" in it.name }.minByOrNull { it.level }
    }

    /** 按实际职业名找见习节点，不能把图上的列序号用作打工职业编号。 */
    fun beggarNode(): CareerNode? = validNodes.singleOrNull {
        it.level == CareerNode.LEVEL_APPRENTICE && it.name == "小乞丐"
    }

    /** 全树当前所有满足服务端解锁资格的有效节点（自动忽略 `isBlank` 与 `level=500`）。 */
    fun unlockableNodes(): List<CareerNode> = validNodes.filter { it.isUnlockable }
}

/** 职业解锁响应体（0x9c1d_0 `Lf5/m` `UnlockCareerRsp`）。 */
data class UnlockOutcome(
    val retCode: Int = 0,
    val retMsg: String = "",
) {
    val ok: Boolean get() = retCode == 0
}

/** 待服务端职业树确认的解锁写请求记录（跨零点保留，防重复扣费）。 */
data class PendingUnlock(
    val atMs: Long,
    val cost: Long,
    val name: String,
)

/** 老版本没有记录所属账号。仅用于升级当天限额及短期防重，不作为任何账号的对账依据。 */
data class UnassignedUnlocks(
    val spent: Long = 0L,
    val attempts: Map<String, Int> = emptyMap(),
    val pending: Map<String, PendingUnlock> = emptyMap(),
)

/** 职业自动解锁状态持久化接口（生产由 [DailyStore] 实现，单测可直连或内存替换）。 */
interface JobUnlockStore {
    /** 生产环境必须绑定当前 QQ 与宠物。空值表示尚未识别，不能提交写请求。 */
    fun jobUnlockOwner(): String = "local"
    fun unassignedUnlocks(): UnassignedUnlocks = UnassignedUnlocks()

    /** 发包前登记，及按原请求核销。生产实现把各步骤的变更分别放入同一次落盘。 */
    fun beginJobUnlock(owner: String, nodeKey: String, request: PendingUnlock): Boolean {
        if (owner != jobUnlockOwner() || nodeKey in jobUnlockPending()) return false
        incJobUnlockAttempt(nodeKey)
        putJobUnlockPending(nodeKey, request.atMs, request.cost, request.name)
        return true
    }

    /** text 为空表示拒绝或过期，仅清除待确认，不扣账。 */
    fun finishJobUnlock(owner: String, nodeKey: String, request: PendingUnlock, text: String?, atMs: Long): Boolean {
        if (owner != jobUnlockOwner() || jobUnlockPending()[nodeKey] != request) return false
        removeJobUnlockPending(nodeKey)
        if (text != null) {
            addJobUnlockSpend(request.cost)
            if (request.cost > 0L) noteModuleGoldSpend(request.cost.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            noteLastJobUnlock(text, atMs)
        }
        return true
    }

    fun jobUnlockPending(): Map<String, PendingUnlock>
    fun putJobUnlockPending(nodeKey: String, atMs: Long, cost: Long, name: String)
    fun removeJobUnlockPending(nodeKey: String)
    fun jobUnlockSpentToday(): Long
    fun jobUnlockCountToday(): Int
    fun addJobUnlockSpend(cost: Long)
    fun jobUnlockAttemptsToday(nodeKey: String): Int
    fun incJobUnlockAttempt(nodeKey: String): Int
    fun lastJobUnlockText(): String
    fun lastJobUnlockAt(): Long
    fun noteLastJobUnlock(text: String, atMs: Long = System.currentTimeMillis())
    fun noteModuleGoldSpend(amount: Int)
}

package io.github.juwanhwang.autoqqpet.pet

/**
 * 职业树节点详情（0x9b62_1 `Lf5/d` `CareerItemDetail`）。
 * 服务端已把资格预计算到节点的 `canUnlock`/`canGoStudy`/`canGoWork`，此处保留展示与条件文案。
 */
data class CareerNodeDetail(
    val conditionText: String = "",
    val introText: String = "",
    val upgradeText: String = "",
    val rewardTitle: String = "",
)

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

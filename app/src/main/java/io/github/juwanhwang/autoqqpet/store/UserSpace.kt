package io.github.juwanhwang.autoqqpet.store

/**
 * Android 多用户 / 系统应用分身工具（ColorOS / MIUI / HyperOS `user 999`、工作资料 `user 10` 等）。
 *
 * 原则：
 *  - 主空间（`userId == 0`）行为 100% 保持原样，不改变主 QQ 的任何既有逻辑；
 *  - 按当前进程所属 `userId`（`Process.myUid() / 100_000`）精准隔离 Root 强停/拉起命令，
 *    避免主空间重启 QQ 误杀分身 QQ，也避免分身空间重启 QQ 误杀主 QQ；
 *  - 主空间可一键将当前已安装的 Autoqqpet 通过 `pm install-existing --user <id>` 装入分身 QQ 所在空间，
 *    让主 QQ ↔ 主 Autoqqpet、分身 QQ ↔ 分身 Autoqqpet 各自独立运行、互不串号。
 */
object UserSpace {
    const val QQ_PKG = "com.tencent.mobileqq"
    const val QQ_SPLASH_ACTIVITY = "com.tencent.mobileqq/.activity.SplashActivity"
    const val MAIN_ACTIVITY = "io.github.juwanhwang.autoqqpet.ui.MainActivity"
    private const val PER_USER_RANGE = 100_000

    /** 系统分身/多用户条目。 */
    data class UserProfile(
        val userId: Int,
        val name: String,
        val running: Boolean = true,
    )

    /** 探测到的非主空间状态（含是否装有 QQ 及 Autoqqpet）。 */
    data class CloneSpace(
        val userId: Int,
        val name: String,
        val hasQQ: Boolean,
        val hasAutoqqpet: Boolean,
    ) {
        val displayLabel: String
            get() {
                val clean = name.trim()
                return when {
                    clean.isEmpty() || clean.equals("MultiApp", ignoreCase = true) -> "应用分身（用户 $userId）"
                    else -> "$clean（用户 $userId）"
                }
            }
    }

    /** 当前进程所属 Android 用户 ID（0 = 主空间；999 / 10 等 = 分身/工作资料空间）。 */
    fun currentUserId(uid: Int = android.os.Process.myUid()): Int =
        if (uid >= 0) uid / PER_USER_RANGE else 0

    /** 是否运行在系统分身 / 工作资料空间。 */
    fun isCloneUser(userId: Int = currentUserId()): Boolean = userId > 0

    /** 精准强停当前用户空间内的 QQ（绝不跨用户误杀另一个空间的 QQ）。 */
    fun forceStopQQCommand(userId: Int = currentUserId()): String =
        "am force-stop --user ${userId.coerceAtLeast(0)} $QQ_PKG"

    /** Root 兜底拉起当前用户空间内的 QQ：主空间沿用 monkey，分身空间用 `am start --user`。 */
    fun launchQQFallbackCommand(userId: Int = currentUserId()): String =
        if (userId > 0) "am start --user $userId -n $QQ_SPLASH_ACTIVITY"
        else "monkey -p $QQ_PKG -c android.intent.category.LAUNCHER 1"

    /** 将本机已安装的 Autoqqpet 复用安装到指定分身空间（不额外复制 APK）。 */
    fun installCloneCommand(userId: Int, pkg: String): String =
        "pm install-existing --user ${userId.coerceAtLeast(1)} $pkg"

    /** 卸载指定分身空间内的 Autoqqpet（不影响主空间安装与数据）。 */
    fun uninstallCloneCommand(userId: Int, pkg: String): String =
        "pm uninstall --user ${userId.coerceAtLeast(1)} $pkg"

    /** 拉起指定分身空间内的 Autoqqpet 主界面。 */
    fun launchCloneAppCommand(userId: Int, pkg: String): String =
        "am start --user ${userId.coerceAtLeast(1)} -n $pkg/$MAIN_ACTIVITY"

    private val USER_LINE_RE = Regex("""UserInfo\{(\d+):([^:}]*):[^}]*\}(.*)""")

    /** 解析 `pm list users` 输出，返回全部非主空间（`userId > 0`）列表。 */
    fun parseUsersOutput(output: String): List<UserProfile> {
        if (output.isBlank()) return emptyList()
        val seen = LinkedHashSet<Int>()
        val result = ArrayList<UserProfile>()
        for (line in output.lineSequence()) {
            val m = USER_LINE_RE.find(line) ?: continue
            val id = m.groupValues[1].toIntOrNull() ?: continue
            if (id <= 0 || !seen.add(id)) continue
            val name = m.groupValues[2].trim()
            val tail = m.groupValues[3]
            val running = tail.contains("running", ignoreCase = true)
            result += UserProfile(userId = id, name = name, running = running)
        }
        return result.sortedWith(compareByDescending<UserProfile> { it.userId == 999 }.thenBy { it.userId })
    }

    /** 检查 `pm list packages --user <id> <pkg>` 输出是否精确包含目标包名。 */
    fun hasPackageInOutput(output: String, pkg: String): Boolean =
        output.lineSequence().any { it.trim() == "package:$pkg" }

    /**
     * 通过 Root 探测当前设备所有系统分身空间，并检测每个空间内是否安装了 QQ 与 Autoqqpet。
     * @return `null` 表示 Root 不可用或命令失败；空列表表示当前设备未创建任何系统分身空间。
     */
    fun detectCloneSpaces(
        modulePkg: String,
        runRootOutput: (cmd: String, timeoutMs: Long) -> String?,
    ): List<CloneSpace>? {
        val usersOut = runRootOutput("pm list users", 6_000L) ?: return null
        if (!usersOut.contains("UserInfo{")) return null
        val profiles = parseUsersOutput(usersOut)
        if (profiles.isEmpty()) return emptyList()
        return profiles.map { u ->
            val qqOut = runRootOutput("pm list packages --user ${u.userId} $QQ_PKG", 5_000L).orEmpty()
            val modOut = runRootOutput("pm list packages --user ${u.userId} $modulePkg", 5_000L).orEmpty()
            CloneSpace(
                userId = u.userId,
                name = u.name,
                hasQQ = hasPackageInOutput(qqOut, QQ_PKG),
                hasAutoqqpet = hasPackageInOutput(modOut, modulePkg),
            )
        }.sortedWith(compareByDescending<CloneSpace> { it.hasQQ }.thenByDescending { it.userId == 999 }.thenBy { it.userId })
    }
}

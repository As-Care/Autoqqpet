package io.github.juwanhwang.autoqqpet.store

import android.content.Context
import android.net.Uri
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.pet.Schedule
import io.github.juwanhwang.autoqqpet.pet.ScheduleLibrary
import io.github.juwanhwang.autoqqpet.ui.theme.UiPrefs
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 配置一键导出 / 导入（JSON 备份与跨分身迁移）：
 * - 导出当前主存 + 界面偏好中的全部可同步设置（含多套排班、单人分享目标、名片赞/快速踩踩目标等）、
 *   用户独立好友名单（雇佣/照顾/PK/火花/旧版互动名单）与界面外观偏好；
 * - 不包含 QQ 运行态会话、每日账本统计与好友名册快照，跨分身/换机恢复干净无污染；
 * - 导入时所有设置键均经 [SettingKeys.coerce] 强校验，未知键静默忽略，支持向前/向后兼容。
 */
object ConfigBackup {

    const val SCHEMA_VERSION = 1

    /** 属于一次性运行态/过期会误触发的内部键，不进导出与导入。 */
    val TRANSIENT_SETTING_KEYS: Set<String> = setOf(
        SettingKeys.MODE_RETURN_AT.key,
        SettingKeys.MODE_RETURN_TO.key,
        SettingKeys.MODE_RETURN_FROM.key,
        SettingKeys.RANK_TARGET_WEEK.key,
    )

    /** 允许导出与导入的用户好友名单键（排除临时名册、最近 PK 对手与当日计数）。 */
    val FRIEND_KEYS: List<String> = listOf(
        "friend_list", "friend_list_mode",
        "pk_list", "pk_list_mode",
        "care_list", "care_list_mode",
        "coinbag_list", "coinbag_list_mode",
        "hire_list", "hire_list_mode",
        "spark_bl", "spark_list_mode",
        "blacklist", "whitelist",
    )

    val UI_KEYS: List<String> = listOf(
        UiPrefs.KEY_THEME,
        UiPrefs.KEY_ACCENT,
        UiPrefs.KEY_REDUCE_MOTION,
    )

    data class ParsedBackup(
        val schema: Int,
        val appVersion: String,
        val exportedAt: Long,
        val settings: Map<String, Any>,
        val friends: Map<String, String>,
        val uiPrefs: Map<String, Any>,
        val scheduleCount: Int,
        val friendListGroups: Int,
    )

    data class ApplyResult(
        val settingsCount: Int,
        val friendsCount: Int,
        val uiPrefsCount: Int,
        /** 导入配置里的联动目标大号与当前登录账号相同，已自动清空防自指。 */
        val clearedSelfLinkMain: Boolean = false,
    )

    /**
     * 导入前自指防呆清洗（纯函数，可单测）：
     * 若导入配置里的 `link_main_uin` 与当前账号 [selfUin] 一致（例如误把小号备份导入大号），
     * 自动清空 `link_main_uin` 与 `link_main_name`（且若未配其他联动伙伴则同步关闭 `link_on`），
     * 并从 `link_partner_uins` 中剔除自己，防止导入后误触发自指联动。
     */
    fun sanitizeForSelf(backup: ParsedBackup, selfUin: String?): Pair<ParsedBackup, Boolean> {
        val self = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(selfUin)
        if (self.isEmpty() || backup.settings.isEmpty()) return backup to false
        val out = LinkedHashMap(backup.settings)
        var clearedSelfMain = false
        val rawMain = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(
            out[SettingKeys.LINK_MAIN_UIN.key] as? String,
        )
        val rawPartners = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.parseUinCsv(
            out[SettingKeys.LINK_PARTNER_UINS.key] as? String,
        )
        val cleanedPartners = rawPartners - self
        if (rawPartners != cleanedPartners) {
            out[SettingKeys.LINK_PARTNER_UINS.key] = cleanedPartners.joinToString(",")
        }
        if (rawMain.isNotEmpty() && rawMain == self) {
            out[SettingKeys.LINK_MAIN_UIN.key] = ""
            out[SettingKeys.LINK_MAIN_NAME.key] = ""
            val curRole = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeRole(
                out[SettingKeys.LINK_ROLE.key] as? String,
            )
            if (cleanedPartners.isEmpty()) {
                out[SettingKeys.LINK_ON.key] = false
                if (curRole == io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_ALT) {
                    out[SettingKeys.LINK_ROLE.key] = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_AUTO
                }
            } else if (curRole != io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN) {
                out[SettingKeys.LINK_ROLE.key] = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.ROLE_MAIN
            }
            clearedSelfMain = true
        }
        return if (clearedSelfMain || rawPartners != cleanedPartners) {
            backup.copy(settings = out) to clearedSelfMain
        } else {
            backup to false
        }
    }

    private fun detectLocalSelfUin(context: Context): String {
        val friendsJson = runCatching {
            JSONObject(Store.read(context, Store.EXTRACT_FRIENDS) ?: "{}")
        }.getOrNull()
        val fromFriends = friendsJson?.optString(io.github.juwanhwang.autoqqpet.pet.FriendPolicy.KEY_SPARK_SELF_UIN, "").orEmpty()
            .ifBlank { friendsJson?.optString("self_uin", "").orEmpty() }
        val cleanFriends = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(fromFriends)
        if (cleanFriends.isNotEmpty()) return cleanFriends
        val uiSp = context.applicationContext.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        return io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(
            uiSp.getString("profile_like_last_uin", ""),
        )
    }

    fun exportFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(Date(nowMs))
        return "autoqqpet-config-$stamp.json"
    }

    /** 从当前模块 App 收集配置并序列化为格式化 JSON。 */
    fun exportJson(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val storeSettings = Store.settingsJson(context)
        val uiSp = context.applicationContext.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        val mergedSettings = JSONObject()
        val uiAll = uiSp.all
        SettingKeys.ALL.forEach { def ->
            val raw = when {
                storeSettings.has(def.key) && !storeSettings.isNull(def.key) -> storeSettings.opt(def.key)
                uiAll.containsKey(def.key) -> uiAll[def.key]
                else -> null
            }
            val coerced = SettingKeys.coerce(def, raw)
            if (coerced != null) mergedSettings.put(def.key, coerced)
        }
        val rawFriends = runCatching {
            JSONObject(Store.read(context, Store.EXTRACT_FRIENDS) ?: "{}")
        }.getOrDefault(JSONObject())
        val uiPrefs = mapOf(
            UiPrefs.KEY_THEME to uiSp.getString(UiPrefs.KEY_THEME, "system"),
            UiPrefs.KEY_ACCENT to uiSp.getString(UiPrefs.KEY_ACCENT, null),
            UiPrefs.KEY_REDUCE_MOTION to uiSp.getBoolean(UiPrefs.KEY_REDUCE_MOTION, false),
        )
        return exportJsonFromRaw(
            settingsJson = mergedSettings,
            friendsJson = rawFriends,
            uiPrefs = uiPrefs,
            appVersion = BuildConfig.VERSION_NAME,
            nowMs = nowMs,
        )
    }

    /** 纯函数构造导出 JSON（便于单元测试）。 */
    fun exportJsonFromRaw(
        settingsJson: JSONObject,
        friendsJson: JSONObject = JSONObject(),
        uiPrefs: Map<String, Any?> = emptyMap(),
        appVersion: String = BuildConfig.VERSION_NAME,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val root = JSONObject()
        root.put("app", "Autoqqpet")
        root.put("schema", SCHEMA_VERSION)
        root.put("app_version", appVersion)
        root.put("exported_at", nowMs)

        val outSettings = JSONObject()
        SettingKeys.ALL.forEach { def ->
            if (def.key in TRANSIENT_SETTING_KEYS) return@forEach
            if (settingsJson.has(def.key) && !settingsJson.isNull(def.key)) {
                val coerced = SettingKeys.coerce(def, settingsJson.opt(def.key))
                if (coerced != null) outSettings.put(def.key, coerced)
            }
        }
        root.put("settings", outSettings)

        val outFriends = JSONObject()
        FRIEND_KEYS.forEach { k ->
            if (friendsJson.has(k) && !friendsJson.isNull(k)) {
                outFriends.put(k, friendsJson.optString(k, "").trim())
            }
        }
        root.put("friends", outFriends)

        val outUi = JSONObject()
        UI_KEYS.forEach { k ->
            val v = uiPrefs[k]
            if (v != null && (v !is String || v.isNotBlank())) outUi.put(k, v)
        }
        root.put("ui_prefs", outUi)
        return root.toString(2)
    }

    /** 纯函数解析并校验导入 JSON；不合法返回失败原因（中文）。 */
    fun parse(raw: String): Result<ParsedBackup> {
        val text = raw.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return Result.failure(IllegalArgumentException("导入内容为空"))
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return Result.failure(IllegalArgumentException("不是有效的 JSON 格式"))
        val settingsObj = root.optJSONObject("settings")
            ?: return Result.failure(IllegalArgumentException("缺少 settings 字段，请确认是 Autoqqpet 导出的配置文件"))
        val schema = root.optInt("schema", SCHEMA_VERSION)
        if (schema <= 0) return Result.failure(IllegalArgumentException("不支持的备份格式版本：$schema"))

        val settings = LinkedHashMap<String, Any>()
        settingsObj.keys().forEach { k ->
            if (k in TRANSIENT_SETTING_KEYS) return@forEach
            val def = SettingKeys.def(k) ?: return@forEach
            val v = SettingKeys.coerce(def, settingsObj.opt(k)) ?: return@forEach
            settings[k] = v
        }

        val friends = LinkedHashMap<String, String>()
        val friendsObj = root.optJSONObject("friends")
        if (friendsObj != null) {
            FRIEND_KEYS.forEach { k ->
                if (friendsObj.has(k) && !friendsObj.isNull(k)) {
                    friends[k] = friendsObj.optString(k, "").trim()
                }
            }
        }

        val uiPrefs = LinkedHashMap<String, Any>()
        val uiObj = root.optJSONObject("ui_prefs")
        if (uiObj != null) {
            uiObj.optString(UiPrefs.KEY_THEME, "").trim()
                .takeIf { it in setOf("system", "light", "dark") }
                ?.let { uiPrefs[UiPrefs.KEY_THEME] = it }
            uiObj.optString(UiPrefs.KEY_ACCENT, "").trim()
                .takeIf { it.isNotEmpty() }
                ?.let { uiPrefs[UiPrefs.KEY_ACCENT] = it }
            if (uiObj.has(UiPrefs.KEY_REDUCE_MOTION) && !uiObj.isNull(UiPrefs.KEY_REDUCE_MOTION)) {
                uiPrefs[UiPrefs.KEY_REDUCE_MOTION] = uiObj.optBoolean(UiPrefs.KEY_REDUCE_MOTION, false)
            }
        }

        if (settings.isEmpty() && friends.isEmpty() && uiPrefs.isEmpty()) {
            return Result.failure(IllegalArgumentException("备份里没有可恢复的配置项"))
        }

        val scheduleCount = (settings[Schedule.PREF_KEY] as? String)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { ScheduleLibrary.parse(it).plans.size }.getOrDefault(0) }
            ?: 0

        val friendListGroups = listOf("hire_list", "pk_list", "care_list", "coinbag_list", "spark_bl", "friend_list")
            .count { !friends[it].isNullOrBlank() }

        return Result.success(
            ParsedBackup(
                schema = schema,
                appVersion = root.optString("app_version", "").trim(),
                exportedAt = root.optLong("exported_at", 0L),
                settings = settings,
                friends = friends,
                uiPrefs = uiPrefs,
                scheduleCount = scheduleCount,
                friendListGroups = friendListGroups,
            ),
        )
    }

    /** 将已校验的配置写入模块主存、界面偏好并立即推送给 QQ 进程。 */
    fun apply(
        context: Context,
        backup: ParsedBackup,
        includeFriends: Boolean = true,
        includeUiPrefs: Boolean = true,
        currentSelfUin: String = "",
    ): ApplyResult {
        val effectiveSelf = io.github.juwanhwang.autoqqpet.optimizer.AccountLinkPolicy.normalizeUin(currentSelfUin)
            .ifEmpty { detectLocalSelfUin(context) }
        val (safeBackup, clearedSelfMain) = sanitizeForSelf(backup, effectiveSelf)
        val now = System.currentTimeMillis()
        if (safeBackup.settings.isNotEmpty()) {
            Store.mergeSettingsLocal(context, safeBackup.settings, forceTouch = true, now = now)
            Store.applyStoreToUi(context)
        }

        var appliedFriends = 0
        var friendsPayload: String? = null
        if (includeFriends && safeBackup.friends.isNotEmpty()) {
            Store.mergeFriendsLocal(context, safeBackup.friends)
            appliedFriends = safeBackup.friends.size
            val out = JSONObject()
            safeBackup.friends.forEach { (k, v) -> out.put(k, v) }
            out.put("__at", now)
            friendsPayload = out.toString()
        }

        var appliedUi = 0
        if (includeUiPrefs && safeBackup.uiPrefs.isNotEmpty()) {
            val sp = context.applicationContext.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
            val ed = sp.edit()
            safeBackup.uiPrefs.forEach { (k, v) ->
                when (v) {
                    is String -> { ed.putString(k, v); appliedUi++ }
                    is Boolean -> { ed.putBoolean(k, v); appliedUi++ }
                }
            }
            Store.runApplyingFromHost { ed.commit() }
        }

        val settingsPayload = if (safeBackup.settings.isNotEmpty()) Store.settingsJson(context).toString() else null
        if (settingsPayload != null || friendsPayload != null) {
            Store.sendToHost(context, settingsJson = settingsPayload, dailyJson = null, friendsJson = friendsPayload)
        }
        return ApplyResult(
            settingsCount = safeBackup.settings.size,
            friendsCount = appliedFriends,
            uiPrefsCount = appliedUi,
            clearedSelfLinkMain = clearedSelfMain,
        )
    }

    fun writeToUri(context: Context, uri: Uri, text: String): Boolean = runCatching {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            true
        } ?: false
    }.getOrDefault(false)

    fun readFromUri(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            input.bufferedReader(Charsets.UTF_8).readText()
        }
    }.getOrNull()
}

package io.github.juwanhwang.autoqqpet.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.juwanhwang.autoqqpet.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 独立模块 App 专用的轻量版本更新检查器（仅在模块 App 进程调用，QQ 进程绝不触碰）：
 *  - 请求 GitHub Releases 最新版本（优先 API，限流/失败自动回退 `releases/latest` 302 Location 解析）；
 *  - 本地 SharedPreferences 缓存 6 小时，避免重复请求；网络异常静默忽略，绝不打扰用户；
 *  - 语义化数字版本比较（如 `v2.2.19 > 2.2.18`、`v2.2.10 > 2.2.9`），点击直接跳转到对应 Release 标签页。
 */
object UpdateChecker {

    const val REPO = "As-Care/Autoqqpet"
    const val API_LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    const val WEB_LATEST_URL = "https://github.com/$REPO/releases/latest"
    const val RELEASES_URL = "https://github.com/$REPO/releases"
    const val CACHE_TTL_MS = 6 * 60 * 60_000L

    private const val PREFS = "autoqqpet_update"
    private const val KEY_TAG = "latest_tag"
    private const val KEY_URL = "latest_url"
    private const val KEY_CHECKED_AT = "checked_at"
    private const val TIMEOUT_MS = 6_000

    private val inFlight = AtomicBoolean(false)

    data class ReleaseInfo(
        val tag: String,
        val url: String,
        val checkedAt: Long = System.currentTimeMillis(),
    )

    fun tagUrl(tag: String): String = "https://github.com/$REPO/releases/tag/${tag.trim()}"

    /** 解析版本号中的数字段（自动去除前导 `v`/`V` 与 `-beta`/`+build` 后缀），非法串返回空列表。 */
    fun parseVersion(raw: String): List<Int> {
        val core = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (core.isEmpty()) return emptyList()
        val parts = core.split('.')
        val out = ArrayList<Int>(parts.size)
        for (p in parts) {
            val n = p.trim().toIntOrNull() ?: return emptyList()
            if (n < 0) return emptyList()
            out += n
        }
        return out
    }

    /** 远程版本是否严格高于当前已安装版本。 */
    fun isNewer(remoteTag: String, currentVersion: String): Boolean {
        val r = parseVersion(remoteTag)
        val c = parseVersion(currentVersion)
        if (r.isEmpty() || c.isEmpty()) return false
        val len = maxOf(r.size, c.size)
        for (i in 0 until len) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    /** 解析 GitHub Releases API JSON（自动忽略草稿与预发布版本）。 */
    fun parseApiJson(json: String, nowMs: Long = System.currentTimeMillis()): ReleaseInfo? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (o.optBoolean("draft", false) || o.optBoolean("prerelease", false)) return null
        val tag = o.optString("tag_name", "").trim()
        if (parseVersion(tag).isEmpty()) return null
        val rawUrl = o.optString("html_url", "").trim()
        val url = if (rawUrl.startsWith("https://github.com/$REPO/releases/tag/")) rawUrl else tagUrl(tag)
        return ReleaseInfo(tag = tag, url = url, checkedAt = nowMs)
    }

    /** 解析 `releases/latest` 的 302 Redirect `Location` 响应头（不消耗 GitHub API 限额）。 */
    fun parseRedirectLocation(location: String?, nowMs: Long = System.currentTimeMillis()): ReleaseInfo? {
        val loc = location?.trim()?.substringBefore('?')?.substringBefore('#')?.trimEnd('/') ?: return null
        val marker = "/releases/tag/"
        val idx = loc.indexOf(marker)
        if (idx < 0) return null
        val tag = loc.substring(idx + marker.length).trim()
        if (parseVersion(tag).isEmpty()) return null
        return ReleaseInfo(tag = tag, url = tagUrl(tag), checkedAt = nowMs)
    }

    /** 读取本地缓存中尚未安装的新版本（若已升级到该版本或更高则自动返回 null）。 */
    fun cachedUpdate(ctx: Context, currentVersion: String = BuildConfig.VERSION_NAME): ReleaseInfo? {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tag = sp.getString(KEY_TAG, "").orEmpty().trim()
        if (tag.isEmpty() || !isNewer(tag, currentVersion)) return null
        val url = sp.getString(KEY_URL, "").orEmpty().ifBlank { tagUrl(tag) }
        val at = sp.getLong(KEY_CHECKED_AT, 0L)
        return ReleaseInfo(tag = tag, url = url, checkedAt = at)
    }

    /**
     * 异步检查 GitHub 新版本；回调始终在主线程触发。
     * @param force true 表示手动点击“检查更新”，跳过 6 小时缓存。
     * @param onResult `info` 非空表示存在更高版本；`error` 为 true 表示本次联网检查失败。
     */
    fun checkAsync(
        ctx: Context,
        currentVersion: String = BuildConfig.VERSION_NAME,
        force: Boolean = false,
        onResult: (info: ReleaseInfo?, error: Boolean) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        val sp = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastAt = sp.getLong(KEY_CHECKED_AT, 0L)
        if (!force && lastAt > 0L && now - lastAt < CACHE_TTL_MS) {
            main.post { onResult(cachedUpdate(appCtx, currentVersion), false) }
            return
        }
        // 单测 Robolectric 环境下不发真实外网请求，直接回缓存结果
        if ("robolectric".equals(android.os.Build.FINGERPRINT, ignoreCase = true)) {
            main.post { onResult(cachedUpdate(appCtx, currentVersion), false) }
            return
        }
        if (!inFlight.compareAndSet(false, true)) return
        Thread({
            try {
                val fetched = fetchLatest(currentVersion)
                if (fetched != null) {
                    sp.edit()
                        .putString(KEY_TAG, fetched.tag)
                        .putString(KEY_URL, fetched.url)
                        .putLong(KEY_CHECKED_AT, fetched.checkedAt)
                        .apply()
                    val newer = if (isNewer(fetched.tag, currentVersion)) fetched else null
                    main.post { onResult(newer, false) }
                } else {
                    val cached = cachedUpdate(appCtx, currentVersion)
                    main.post { onResult(cached, true) }
                }
            } catch (_: Throwable) {
                val cached = cachedUpdate(appCtx, currentVersion)
                main.post { onResult(cached, true) }
            } finally {
                inFlight.set(false)
            }
        }, "Autoqqpet-UpdateCheck").apply { isDaemon = true }.start()
    }

    private fun fetchLatest(currentVersion: String): ReleaseInfo? {
        fetchViaApi(currentVersion)?.let { return it }
        return fetchViaRedirect(currentVersion)
    }

    private fun fetchViaApi(currentVersion: String): ReleaseInfo? = runCatching {
        val conn = (URL(API_LATEST_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Autoqqpet/$currentVersion")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            parseApiJson(body)
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun fetchViaRedirect(currentVersion: String): ReleaseInfo? = runCatching {
        val conn = (URL(WEB_LATEST_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            instanceFollowRedirects = false
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", "Autoqqpet/$currentVersion")
        }
        try {
            if (conn.responseCode !in 300..399) return null
            parseRedirectLocation(conn.getHeaderField("Location"))
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

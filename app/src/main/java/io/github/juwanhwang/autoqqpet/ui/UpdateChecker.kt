package io.github.juwanhwang.autoqqpet.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import io.github.juwanhwang.autoqqpet.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 独立模块 App 专用的轻量版本更新检查与应用内下载安装器（仅在模块 App 进程调用，QQ 进程绝不触碰）：
 *  - 请求 GitHub Releases 最新版本（优先 API，限流/失败自动回退 `releases/latest` 302 Location 解析）；
 *  - 本地 SharedPreferences 缓存 6 小时，避免重复请求；网络异常静默忽略，绝不打扰用户；
 *  - 语义化数字版本比较（如 `v2.2.19 > 2.2.18`、`v2.2.10 > 2.2.9`）；
 *  - 支持应用内流式下载 APK（校验文件头、体积、可选 SHA-256 与包名一致性）并唤起系统安装器或 Root 静默覆盖安装；
 *  - 全程不发送任何额外系统通知，进度只在应用内弹窗展示。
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
    private const val KEY_APK_URL = "latest_apk_url"
    private const val KEY_APK_NAME = "latest_apk_name"
    private const val KEY_APK_SIZE = "latest_apk_size"
    private const val KEY_APK_SHA256 = "latest_apk_sha256"
    private const val KEY_NOTES = "latest_notes"
    private const val KEY_CHECKED_AT = "checked_at"
    private const val TIMEOUT_MS = 8_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 25_000
    private val SHA256_REGEX = Regex("""(?i)\b([0-9a-f]{64})\b""")

    private val inFlight = AtomicBoolean(false)

    data class ReleaseInfo(
        val tag: String,
        val url: String,
        val checkedAt: Long = System.currentTimeMillis(),
        val apkUrl: String = "",
        val apkName: String = "",
        val apkSize: Long = 0L,
        val apkSha256: String = "",
        val notes: String = "",
    ) {
        fun resolvedApkUrl(): String = apkUrl.ifBlank { defaultApkUrl(tag) }
        fun resolvedApkName(): String = apkName.ifBlank { "Autoqqpet-${tag.trim()}-signed.apk" }
    }

    fun tagUrl(tag: String): String = "https://github.com/$REPO/releases/tag/${tag.trim()}"

    fun defaultApkUrl(tag: String): String {
        val clean = tag.trim()
        return "https://github.com/$REPO/releases/download/$clean/Autoqqpet-$clean-signed.apk"
    }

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

    /** 解析 GitHub Releases API JSON（自动忽略草稿与预发布版本，并提取 APK 资产地址与 SHA-256）。 */
    fun parseApiJson(json: String, nowMs: Long = System.currentTimeMillis()): ReleaseInfo? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (o.optBoolean("draft", false) || o.optBoolean("prerelease", false)) return null
        val tag = o.optString("tag_name", "").trim()
        if (parseVersion(tag).isEmpty()) return null
        val rawUrl = o.optString("html_url", "").trim()
        val url = if (rawUrl.startsWith("https://github.com/$REPO/releases/tag/")) rawUrl else tagUrl(tag)
        val notes = o.optString("body", "").trim().take(2000)

        var apkUrl = ""
        var apkName = ""
        var apkSize = 0L
        var apkSha256 = ""
        val assets = o.optJSONArray("assets")
        if (assets != null) {
            var bestScore = -1
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "").trim()
                val dl = a.optString("browser_download_url", "").trim()
                if (!name.endsWith(".apk", ignoreCase = true) || dl.isEmpty()) continue
                val score = (if (name.contains("signed", ignoreCase = true)) 4 else 0) +
                    (if (name.contains(tag, ignoreCase = true)) 2 else 0) + 1
                if (score > bestScore) {
                    bestScore = score
                    apkUrl = dl
                    apkName = name
                    apkSize = a.optLong("size", 0L).coerceAtLeast(0L)
                    val digest = a.optString("digest", "").trim()
                    apkSha256 = digest.removePrefix("sha256:").takeIf { it.length == 64 && SHA256_REGEX.matches(it) }.orEmpty()
                }
            }
        }
        if (apkSha256.isEmpty() && notes.isNotEmpty()) {
            apkSha256 = SHA256_REGEX.find(notes)?.groupValues?.get(1)?.lowercase().orEmpty()
        }
        return ReleaseInfo(
            tag = tag,
            url = url,
            checkedAt = nowMs,
            apkUrl = apkUrl.ifBlank { defaultApkUrl(tag) },
            apkName = apkName.ifBlank { "Autoqqpet-$tag-signed.apk" },
            apkSize = apkSize,
            apkSha256 = apkSha256,
            notes = notes,
        )
    }

    /** 解析 `releases/latest` 的 302 Redirect `Location` 响应头（不消耗 GitHub API 限额）。 */
    fun parseRedirectLocation(location: String?, nowMs: Long = System.currentTimeMillis()): ReleaseInfo? {
        val loc = location?.trim()?.substringBefore('?')?.substringBefore('#')?.trimEnd('/') ?: return null
        val marker = "/releases/tag/"
        val idx = loc.indexOf(marker)
        if (idx < 0) return null
        val tag = loc.substring(idx + marker.length).trim()
        if (parseVersion(tag).isEmpty()) return null
        return ReleaseInfo(
            tag = tag,
            url = tagUrl(tag),
            checkedAt = nowMs,
            apkUrl = defaultApkUrl(tag),
            apkName = "Autoqqpet-$tag-signed.apk",
        )
    }

    /** 读取本地缓存中尚未安装的新版本（若已升级到该版本或更高则自动返回 null）。 */
    fun cachedUpdate(ctx: Context, currentVersion: String = BuildConfig.VERSION_NAME): ReleaseInfo? {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tag = sp.getString(KEY_TAG, "").orEmpty().trim()
        if (tag.isEmpty() || !isNewer(tag, currentVersion)) return null
        val url = sp.getString(KEY_URL, "").orEmpty().ifBlank { tagUrl(tag) }
        val at = sp.getLong(KEY_CHECKED_AT, 0L)
        return ReleaseInfo(
            tag = tag,
            url = url,
            checkedAt = at,
            apkUrl = sp.getString(KEY_APK_URL, "").orEmpty().ifBlank { defaultApkUrl(tag) },
            apkName = sp.getString(KEY_APK_NAME, "").orEmpty().ifBlank { "Autoqqpet-$tag-signed.apk" },
            apkSize = sp.getLong(KEY_APK_SIZE, 0L),
            apkSha256 = sp.getString(KEY_APK_SHA256, "").orEmpty(),
            notes = sp.getString(KEY_NOTES, "").orEmpty(),
        )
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
        if ("robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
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
                        .putString(KEY_APK_URL, fetched.apkUrl)
                        .putString(KEY_APK_NAME, fetched.apkName)
                        .putLong(KEY_APK_SIZE, fetched.apkSize)
                        .putString(KEY_APK_SHA256, fetched.apkSha256)
                        .putString(KEY_NOTES, fetched.notes)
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

    /** 目标更新包在缓存目录中的固定路径。 */
    fun cachedApkFile(ctx: Context, info: ReleaseInfo): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val safeName = info.resolvedApkName().replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(dir, safeName)
    }

    /** 校验已下载文件是否有效（ZIP 头 + 体积 + 可选 SHA-256 + 包名一致）；通过返回 null，失败返回中文原因。 */
    fun verifyApkFile(ctx: Context, file: File, info: ReleaseInfo): String? {
        if (!file.isFile || file.length() < 64 * 1024L) return "安装包文件不完整"
        val header = ByteArray(4)
        val n = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (n < 4 || header[0] != 0x50.toByte() || header[1] != 0x4B.toByte() || header[2] != 0x03.toByte() || header[3] != 0x04.toByte()) {
            return "下载到的文件不是有效的 APK 安装包"
        }
        if (info.apkSize > 0L && file.length() != info.apkSize) {
            return "安装包大小不匹配（预期 ${info.apkSize} B，实际 ${file.length()} B）"
        }
        if (info.apkSha256.length == 64) {
            val actual = sha256Hex(file)
            if (!actual.equals(info.apkSha256, ignoreCase = true)) {
                return "安装包 SHA-256 校验失败，请重新下载"
            }
        }
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            }
        }.getOrNull()
        if (pkgInfo != null && pkgInfo.packageName != ctx.packageName) {
            return "安装包包名不匹配（${pkgInfo.packageName}），已阻止安装"
        }
        return null
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 应用内流式下载 APK（不发任何系统通知），通过主线程回调实时回报进度与结果。
     */
    fun downloadApkAsync(
        ctx: Context,
        info: ReleaseInfo,
        cancelFlag: AtomicBoolean,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        onComplete: (file: File?, error: String?) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread({
            val target = cachedApkFile(appCtx, info)
            val part = File(target.parentFile, "${target.name}.part")
            try {
                // 若本地已有完整且校验通过的同版本包，直接复用
                if (target.isFile && verifyApkFile(appCtx, target, info) == null) {
                    val len = target.length()
                    main.post {
                        onProgress(len, len)
                        onComplete(target, null)
                    }
                    return@Thread
                }
                // 清理旧版本残余缓存包
                target.parentFile?.listFiles()?.forEach { old ->
                    if (old.name != target.name && old.name != part.name) old.delete()
                }
                val conn = openFollowingRedirects(info.resolvedApkUrl(), BuildConfig.VERSION_NAME)
                    ?: throw IllegalStateException("无法连接 GitHub 下载地址，请检查网络或改用浏览器下载")
                try {
                    val total = conn.contentLengthLong.takeIf { it > 0L } ?: info.apkSize
                    var downloaded = 0L
                    var lastEmit = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(part).use { out ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (cancelFlag.get()) {
                                    part.delete()
                                    main.post { onComplete(null, "已取消下载") }
                                    return@Thread
                                }
                                val r = input.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                downloaded += r
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 120L || (total > 0L && downloaded >= total)) {
                                    lastEmit = now
                                    val d = downloaded
                                    main.post { onProgress(d, total) }
                                }
                            }
                            out.flush()
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (cancelFlag.get()) {
                    part.delete()
                    main.post { onComplete(null, "已取消下载") }
                    return@Thread
                }
                val verifyErr = verifyApkFile(appCtx, part, info)
                if (verifyErr != null) {
                    part.delete()
                    main.post { onComplete(null, verifyErr) }
                    return@Thread
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                val finalLen = target.length()
                main.post {
                    onProgress(finalLen, finalLen)
                    onComplete(target, null)
                }
            } catch (t: Throwable) {
                part.delete()
                main.post { onComplete(null, "下载失败：${t.message?.take(80) ?: "请检查网络或改用浏览器打开"}") }
            }
        }, "Autoqqpet-UpdateDownload").apply { isDaemon = true }.start()
    }

    /** 唤起系统安装器安装已下载的 APK。 */
    fun installViaSystem(ctx: Context, apkFile: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(intent)
        true
    }.getOrDefault(false)

    /** 可选：通过 Root 静默流式覆盖安装（不依赖临时目录权限，失败自动回告给界面）。 */
    fun installViaRootAsync(apkFile: File, onResult: (ok: Boolean, message: String) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        Thread({
            try {
                val size = apkFile.length()
                val proc = ProcessBuilder("su", "-c", "pm install -r -S $size").redirectErrorStream(true).start()
                apkFile.inputStream().use { input ->
                    proc.outputStream.use { out ->
                        input.copyTo(out, 16 * 1024)
                        out.flush()
                    }
                }
                val output = proc.inputStream.bufferedReader().use { it.readText() }.trim()
                val code = proc.waitFor()
                val ok = code == 0 && output.contains("Success", ignoreCase = true)
                main.post {
                    onResult(ok, if (ok) "Root 静默安装成功" else "Root 安装失败：${output.take(100).ifBlank { "未获授权或被拒绝" }}")
                }
            } catch (t: Throwable) {
                main.post { onResult(false, "Root 安装不可用：${t.message?.take(60) ?: "未获取 Root 权限"}") }
            }
        }, "Autoqqpet-RootInstall").apply { isDaemon = true }.start()
    }

    private fun openFollowingRedirects(startUrl: String, currentVersion: String, maxHops: Int = 5): HttpURLConnection? {
        var current = startUrl
        repeat(maxHops + 1) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "Autoqqpet/$currentVersion")
                setRequestProperty("Accept", "application/octet-stream,*/*")
            }
            val code = conn.responseCode
            if (code in 200..299) return conn
            val loc = conn.getHeaderField("Location")
            conn.disconnect()
            if (code in 300..399 && !loc.isNullOrBlank()) {
                current = URL(URL(current), loc).toString()
            } else {
                return null
            }
        }
        return null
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

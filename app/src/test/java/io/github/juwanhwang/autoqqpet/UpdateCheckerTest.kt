package io.github.juwanhwang.autoqqpet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.ui.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateCheckerTest {

    @Test fun versionComparisonHandlesNumericSegmentsAndPrefixes() {
        assertEquals(listOf(2, 2, 19), UpdateChecker.parseVersion("v2.2.19"))
        assertEquals(listOf(2, 2, 18), UpdateChecker.parseVersion("2.2.18"))
        assertEquals(listOf(2, 3, 0), UpdateChecker.parseVersion("V2.3.0-rc1"))
        assertTrue(UpdateChecker.parseVersion("invalid").isEmpty())

        assertTrue(UpdateChecker.isNewer("v2.2.19", "2.2.18"))
        assertTrue(UpdateChecker.isNewer("v2.2.10", "2.2.9"))
        assertTrue(UpdateChecker.isNewer("v2.3.0", "2.2.18"))
        assertTrue(UpdateChecker.isNewer("v3.0", "2.9.9"))

        assertFalse(UpdateChecker.isNewer("v2.2.18", "2.2.18"))
        assertFalse(UpdateChecker.isNewer("v2.2.17", "2.2.18"))
        assertFalse(UpdateChecker.isNewer("invalid", "2.2.18"))
    }

    @Test fun parseApiJsonExtractsTagAndIgnoresDraftOrPrerelease() {
        val okJson = """
            {
              "tag_name": "v2.2.19",
              "html_url": "https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.19",
              "draft": false,
              "prerelease": false
            }
        """.trimIndent()
        val info = UpdateChecker.parseApiJson(okJson, nowMs = 12345L)
        assertNotNull(info)
        assertEquals("v2.2.19", info!!.tag)
        assertEquals("https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.19", info.url)

        val draftJson = """{"tag_name":"v2.2.20","draft":true,"prerelease":false}"""
        assertNull(UpdateChecker.parseApiJson(draftJson))

        val preJson = """{"tag_name":"v2.2.20-beta1","draft":false,"prerelease":true}"""
        assertNull(UpdateChecker.parseApiJson(preJson))

        // 异常 html_url 自动兜底回标准仓库 tag 链接
        val weirdUrlJson = """{"tag_name":"v2.2.19","html_url":"https://evil.example/x"}"""
        assertEquals(
            "https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.19",
            UpdateChecker.parseApiJson(weirdUrlJson)?.url,
        )
    }

    @Test fun parseRedirectLocationExtractsTagCleanly() {
        val info = UpdateChecker.parseRedirectLocation("https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.19?foo=bar")
        assertNotNull(info)
        assertEquals("v2.2.19", info!!.tag)
        assertEquals("https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.19", info.url)

        assertNull(UpdateChecker.parseRedirectLocation("https://github.com/As-Care/Autoqqpet/releases"))
        assertNull(UpdateChecker.parseRedirectLocation(null))
    }

    @Test fun cachedUpdateClearsAutomaticallyOnceInstalledVersionCatchesUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("autoqqpet_update", Context.MODE_PRIVATE).edit()
            .putString("latest_tag", "v2.2.19")
            .putString("latest_url", "https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.19")
            .putLong("checked_at", System.currentTimeMillis())
            .commit()

        val found = UpdateChecker.cachedUpdate(ctx, currentVersion = "2.2.18")
        assertNotNull(found)
        assertEquals("v2.2.19", found!!.tag)
        assertEquals("https://github.com/As-Care/Autoqqpet/releases/tag/v2.2.19", found.url)

        // 用户升级到 2.2.19 后胶囊自动消失
        assertNull(UpdateChecker.cachedUpdate(ctx, currentVersion = "2.2.19"))
        assertNull(UpdateChecker.cachedUpdate(ctx, currentVersion = "2.2.20"))
    }
}

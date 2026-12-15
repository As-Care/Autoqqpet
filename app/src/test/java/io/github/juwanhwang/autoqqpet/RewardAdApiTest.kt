package io.github.juwanhwang.autoqqpet

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import io.github.juwanhwang.autoqqpet.pet.service.RewardAdApi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RewardAdApiTest {

    /** 模拟 KuiklyRenderContext 接口（与 QQ 宿主 com.tencent.kuikly.core.render.android.a 同构）。 */
    interface FakeRenderContext {
        fun getContext(): Context?
        fun pageName(): String
    }

    /** 模拟宿主 Function1 接口（测试跨接口动态代理而非强转 Kotlin lambda）。 */
    interface FakeHostCallback {
        fun invoke(arg: Any?): Any?
    }

    /** 模拟 KuiklyRenderBaseModule（与 QQ 9.3.95 的 sn1.e 同构：getContext 会拆一层 ContextWrapper）。 */
    open class FakeBaseModule {
        private var _kuiklyRenderContext: FakeRenderContext? = null

        fun setKuiklyRenderContext(ctx: FakeRenderContext?) {
            _kuiklyRenderContext = ctx
        }

        fun getContext(): Context? {
            val ctx = _kuiklyRenderContext?.getContext()
            return if (ctx is ContextWrapper) ctx.baseContext else ctx
        }

        fun getActivity(): Activity? {
            var ctx = getContext()
            if (ctx is Activity) return ctx
            while (ctx is ContextWrapper) {
                val base = ctx.baseContext
                if (base is Activity) return base
                ctx = base
            }
            return null
        }
    }

    /** 模拟未拆层的 Kuikly 基类，验证外包一层 ContextWrapper(activity) 在两种实现下都能拿到 Activity。 */
    open class FakeDirectBaseModule {
        private var ctxHolder: FakeRenderContext? = null

        fun getActivity(): Activity? {
            var ctx = ctxHolder?.getContext()
            if (ctx is Activity) return ctx
            while (ctx is ContextWrapper) {
                val base = ctx.baseContext
                if (base is Activity) return base
                ctx = base
            }
            return null
        }
    }

    companion object {
        var handler: ((String, JSONObject, FakeHostCallback, FakeBaseModule) -> Unit)? = null
        var directSeenActivity: Activity? = null
    }

    class FakeRewardVideoModule : FakeBaseModule() {
        fun call(method: String, params: String, cb: FakeHostCallback): Any? {
            handler?.invoke(method, JSONObject(params), cb, this)
            return Unit
        }
    }

    class FakeDirectRewardVideoModule : FakeDirectBaseModule() {
        fun call(method: String, params: String, cb: FakeHostCallback): Any? {
            when (method) {
                "loadRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("adSequence", 42L))
                "showRewardVideoAd" -> {
                    directSeenActivity = getActivity()
                    val code = if (directSeenActivity != null) 0 else 12
                    cb.invoke(JSONObject().put("code", code).put("isEnd", true).put("elapsedTime", 30).put("totalTime", 30))
                }
                "reportRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("remoteCode", 0))
            }
            return Unit
        }
    }

    private lateinit var activity: Activity

    @Before fun setUp() {
        handler = null
        directSeenActivity = null
        activity = Robolectric.buildActivity(Activity::class.java).create().get()
    }

    private fun newApi(
        className: String = FakeRewardVideoModule::class.java.name,
        act: () -> Activity? = { activity },
        bgDelayMs: () -> Long = { 0L },
        bgActionVal: () -> Int = { 22 },
    ): RewardAdApi = RewardAdApi(
        loader = javaClass.classLoader!!,
        moduleClassName = className,
        activityProvider = act,
        mainThreadRunner = { it() },
        backgroundDelayMs = bgDelayMs,
        backgroundActionValue = bgActionVal,
        retryDelayMs = 0L,
        coldStartWaitMs = 0L,
    )

    @Test fun fullShowAndReportFlowPassesElapsedActionValueAndReleasesActivity() {
        var seenActivity: Activity? = null
        var lastModule: FakeBaseModule? = null
        var reportedActionValue = -1
        val methods = mutableListOf<String>()
        handler = { method, params, cb, mod ->
            lastModule = mod
            methods += method
            when (method) {
                "loadRewardVideoAd" -> {
                    assertEquals(RewardAdApi.TYPE_STORY_COIN, params.getInt("rewardType"))
                    cb.invoke(JSONObject().put("code", 0).put("adSequence", 10001L))
                }
                "showRewardVideoAd" -> {
                    assertEquals(10001L, params.getLong("adSequence"))
                    seenActivity = mod.getActivity()
                    cb.invoke(JSONObject().put("code", 0).put("isEnd", true).put("elapsedTime", 28).put("totalTime", 30))
                }
                "reportRewardVideoAd" -> {
                    assertEquals(10001L, params.getLong("adSequence"))
                    assertTrue(params.getBoolean("isFinished"))
                    reportedActionValue = params.getInt("actionValue")
                    cb.invoke(
                        JSONObject()
                            .put("code", 0)
                            .put("remoteCode", 0)
                            .put("remoteErrMsg", "")
                            .put("remoteBusiBuffer", "{}"),
                    )
                }
            }
        }

        val api = newApi()
        val res = api.watchStoryCoin("pet1", "story1", background = false)
        assertTrue(res.ok)
        assertEquals(0, res.code)
        assertTrue(res.isEnd)
        assertEquals(28, reportedActionValue)
        assertEquals(listOf("loadRewardVideoAd", "showRewardVideoAd", "reportRewardVideoAd"), methods)
        assertSame(activity, seenActivity)
        // show 结束后必须清空 activeActivity，防止内存泄漏
        assertNull(lastModule?.getActivity())
    }

    @Test fun fallbackFieldInjectionWorksWhenBaseDoesNotUnwrapContextWrapper() {
        val api = newApi(className = FakeDirectRewardVideoModule::class.java.name)
        val res = api.watchDailyGift("pet1", background = false)
        assertTrue(res.ok)
        assertSame(activity, directSeenActivity)
    }

    @Test fun backgroundClaimSucceedsWithoutShowAndPassesPositiveActionValue() {
        val methods = mutableListOf<String>()
        var reportedActionValue = -1
        handler = { method, params, cb, _ ->
            methods += method
            when (method) {
                "loadRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("adSequence", 10002L))
                "reportRewardVideoAd" -> {
                    reportedActionValue = params.getInt("actionValue")
                    cb.invoke(JSONObject().put("code", 0).put("remoteCode", 0))
                }
            }
        }

        val res = newApi(bgActionVal = { 24 }).watchDailyGift("pet1", background = true)
        assertTrue(res.ok)
        assertEquals("已领取", res.message)
        assertEquals(24, reportedActionValue)
        assertEquals(listOf("loadRewardVideoAd", "reportRewardVideoAd"), methods)
    }

    @Test fun backgroundClaimNeverFallsBackToForegroundShowOnHostRetCode() {
        val methods = mutableListOf<String>()
        handler = { method, _, cb, _ ->
            methods += method
            when (method) {
                "loadRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("adSequence", 101L))
                "reportRewardVideoAd" -> {
                    // 模拟 QQ 宿主 f$a.b 对服务端非 0 ret_code 走的 code=13 + "report rsp ret code:999"
                    cb.invoke(
                        JSONObject()
                            .put("code", 13)
                            .put("remoteCode", -1)
                            .put("remoteErrMsg", "report rsp ret code:999")
                            .put("remoteBusiBuffer", ""),
                    )
                }
            }
        }

        val res = newApi().watchStoryCoin("pet1", "s1", background = true)
        assertFalse(res.ok)
        assertEquals(-2, res.code)
        assertTrue(res.message.contains("999"))
        assertEquals(999, JSONObject(res.remote).getInt("remoteCode"))
        assertEquals(listOf("loadRewardVideoAd", "reportRewardVideoAd"), methods)
    }

    @Test fun parseHostRetCodeExtractsServerBusinessCode() {
        assertEquals(999, RewardAdApi.parseHostRetCode("report rsp ret code:999"))
        assertEquals(1000360, RewardAdApi.parseHostRetCode("report rsp ret code: 1000360"))
        assertEquals(-4020, RewardAdApi.parseHostRetCode("report rsp ret code:-4020"))
        assertNull(RewardAdApi.parseHostRetCode("network timeout"))
    }

    @Test fun cancelAbortsPendingShowImmediately() {
        val cancelled = AtomicBoolean(false)
        handler = { method, _, cb, _ ->
            when (method) {
                "loadRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("adSequence", 88L))
                "showRewardVideoAd" -> {
                    // 不回调，模拟正在播放 30s 广告途中用户点了取消
                    Thread {
                        Thread.sleep(80L)
                        cancelled.set(true)
                    }.start()
                }
            }
        }

        val t0 = System.currentTimeMillis()
        val res = newApi().watchStoryCoin("pet1", "s1", background = false, cancelled = { cancelled.get() })
        val elapsed = System.currentTimeMillis() - t0
        assertFalse(res.ok)
        assertEquals(RewardAdApi.CODE_CANCELLED, res.code)
        assertEquals("已取消", res.message)
        assertTrue("取消应在 2s 内立即生效，实际=${elapsed}ms", elapsed < 2_000L)
    }

    @Test fun cancelledSweepCanLeaveWhileAnotherAdStillOwnsTheComponent() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        handler = { _, _, cb, _ ->
            entered.countDown()
            release.await(4, TimeUnit.SECONDS)
            cb.invoke(JSONObject().put("code", 10))
        }
        val api = newApi()
        val first = Thread { api.watchDailyGift("pet") }.apply { start() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val result = api.watchStoryCoin("pet", "s1", cancelled = { true })
            assertEquals(RewardAdApi.CODE_CANCELLED, result.code)
            assertTrue("等待组件的补领应该可取消", first.isAlive)
        } finally {
            release.countDown()
            first.join(3000)
        }
    }

    @Test fun cancellationBeforeMainThreadDispatchDoesNotOpenQueuedVideo() {
        var cancelled = false
        val methods = mutableListOf<String>()
        handler = { method, _, cb, _ ->
            methods += method
            cb.invoke(JSONObject().put("code", 0).put("adSequence", 88L))
        }
        val api = RewardAdApi(javaClass.classLoader!!, FakeRewardVideoModule::class.java.name, { activity },
            { block -> cancelled = true; block() }, { 0L }, { 0 }, 0L, 0L)
        assertEquals(RewardAdApi.CODE_CANCELLED, api.watchStoryCoin("pet", "s1", cancelled = { cancelled }).code)
        assertEquals(listOf("loadRewardVideoAd"), methods)
    }

    @Test fun coldStartCode13RetriesLoadBeforeFailing() {
        var loadCalls = 0
        handler = { method, _, cb, _ ->
            when (method) {
                "loadRewardVideoAd" -> {
                    loadCalls++
                    if (loadCalls == 1) {
                        cb.invoke(JSONObject().put("code", 13))
                    } else {
                        cb.invoke(JSONObject().put("code", 0).put("adSequence", 77L))
                    }
                }
                "reportRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("remoteCode", 0))
            }
        }

        val res = newApi().watchDailyGift("pet1", background = true)
        assertTrue(res.ok)
        assertEquals(2, loadCalls)
    }

    @Test fun incompleteShowReportsNotFinishedAndDoesNotMarkRemoteRefused() {
        var reportedFinished: Boolean? = null
        handler = { method, params, cb, _ ->
            when (method) {
                "loadRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("adSequence", 55L))
                "showRewardVideoAd" -> cb.invoke(JSONObject().put("code", 0).put("isEnd", false).put("elapsedTime", 5).put("totalTime", 30))
                "reportRewardVideoAd" -> {
                    reportedFinished = params.getBoolean("isFinished")
                    cb.invoke(JSONObject().put("code", 10))
                }
            }
        }

        val res = newApi().watchStoryCoin("pet1", "s1", background = false)
        assertFalse(res.ok)
        assertEquals(1, res.code)
        assertFalse(res.isEnd)
        assertEquals("", res.remote)
        assertEquals(false, reportedFinished)
    }

    @Test fun missingModuleDegradesGracefully() {
        val res = newApi(className = "com.example.NonExistentRewardModule").watchDailyGift("pet1")
        assertFalse(res.ok)
        assertTrue(res.message.contains("广告组件不可用"))
    }
}

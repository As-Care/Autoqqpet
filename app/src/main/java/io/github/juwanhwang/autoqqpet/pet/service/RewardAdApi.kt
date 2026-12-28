package io.github.juwanhwang.autoqqpet.pet.service

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import io.github.juwanhwang.autoqqpet.hook.ActivityTracker
import io.github.juwanhwang.autoqqpet.hook.HostRuntime
import io.github.juwanhwang.autoqqpet.log.PLog
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.random.Random

/**
 * 激励视频奖励（QQ 宠物的「看视频」奖励）。
 *
 * 直接通过 QQ 未混淆的 Kuikly 原生模块入口
 * `com.tencent.mobileqq.vas.adv.kuikly.reward.QQKuiklyRewardVideoModule.call(method, params, callback)`
 * 调用 `loadRewardVideoAd` / `showRewardVideoAd` / `reportRewardVideoAd`，不再依赖易随 QQ 版本
 * 变化的短混淆类名（如 9.3.80 的 `au2.i` / 9.3.95 的 `rz2.i`）。
 *
 * - 构造 `QQKuiklyRewardVideoModule` 时会自动触发宿主初始化广告设备信息（GdtDeviceInfo）。
 * - `showRewardVideoAd` 通过给父类的 `setKuiklyRenderContext` 注入动态代理，按需提供当前前台 Activity。
 * - `rewardType=60`：结算页「看视频 +金币」，`rewardItem={petId, storyId}`
 * - `rewardType=61`：每日广告免费福利，`rewardItem={scene:"gift_bundle", gift_bundle:{gift_id:"10002", pet_id}}`
 */
class RewardAdApi internal constructor(
    private val loader: ClassLoader,
    private val moduleClassName: String,
    private val activityProvider: () -> Activity?,
    private val mainThreadRunner: (() -> Unit) -> Unit,
    private val backgroundDelayMs: () -> Long,
    private val backgroundActionValue: () -> Int,
    private val retryDelayMs: Long,
    private val coldStartWaitMs: Long,
) {
    constructor(loader: ClassLoader) : this(
        loader = loader,
        moduleClassName = MODULE_CLASS,
        activityProvider = { defaultActivity() },
        mainThreadRunner = { defaultRunOnMain(it) },
        backgroundDelayMs = { 900L + Random.nextLong(1_200L) },
        backgroundActionValue = { 16 + Random.nextInt(15) },
        retryDelayMs = 1_500L,
        coldStartWaitMs = 1_200L,
    )

    companion object {
        const val TYPE_STORY_COIN = 60
        const val TYPE_GIFT_BUNDLE = 61
        /** v2701 新版学习（`6100_10_*`）结算激励广告（`pet_outdoor_study_settle.apk` `o6/v.java:520-620` 实锤）。 */
        const val TYPE_STUDY_V2701 = 63
        const val DAILY_GIFT_ID = "10002"
        const val CODE_CANCELLED = -3

        /**
         * 按 `storyId` 前缀分流结算激励广告 `rewardType`：
         * 仅 v2701 新版学习（`6100_10_`）返回 `63`（`TYPE_STUDY_V2701`），
         * 打工（旧版 `6400_` 与 v2701 `6400_10_`）及其他兜底返回 `60`（`TYPE_STORY_COIN`），绝不误伤旧版 `6100_<uuid>`。
         */
        fun storyRewardType(storyId: String): Int =
            if (storyId.startsWith("6100_10_")) TYPE_STUDY_V2701 else TYPE_STORY_COIN

        private const val TAG = "RewardAd"
        private const val MODULE_CLASS = "com.tencent.mobileqq.vas.adv.kuikly.reward.QQKuiklyRewardVideoModule"
        private const val CUSTOM_REWARD_TEXT = "已获得奖励"

        private const val METHOD_LOAD = "loadRewardVideoAd"
        private const val METHOD_SHOW = "showRewardVideoAd"
        private const val METHOD_REPORT = "reportRewardVideoAd"

        private const val CODE_OK = 0
        private const val CODE_INVALID_ARGS = 10
        private const val CODE_NO_AD_OR_REMOTE_ERR = 11
        private const val CODE_NO_ACTIVITY = 12
        private const val CODE_REQUEST_FAIL = 13

        private val HOST_RET_CODE_REGEX = Regex("""report rsp ret code:\s*(-?\d+)""")

        /** 每日广告免费福利的 rewardItem（gift_bundle + 固定礼包 10002）。纯函数，可单测。 */
        fun dailyGiftItem(petId: String): String =
            JSONObject()
                .put("scene", "gift_bundle")
                .put("gift_bundle", JSONObject().put("gift_id", DAILY_GIFT_ID).put("pet_id", petId))
                .toString()

        /** 结算页看视频加金币的 rewardItem。纯函数，可单测。 */
        fun storyCoinItem(petId: String, storyId: String): String =
            JSONObject().put("petId", petId).put("storyId", storyId).toString()

        internal fun buildLoadParamsJson(rewardType: Int, rewardItem: String): String =
            JSONObject()
                .put("rewardType", rewardType)
                .put("rewardItem", rewardItem)
                .put("sourceFrom", 0)
                .put("attachInfo", "")
                .toString()

        internal fun buildShowParamsJson(seq: Long, customRewardText: String = CUSTOM_REWARD_TEXT): String =
            JSONObject()
                .put("adSequence", seq)
                .put("customRewardText", customRewardText)
                .toString()

        internal fun buildReportParamsJson(
            seq: Long,
            isFinished: Boolean,
            rewardType: Int,
            rewardItem: String,
            actionValue: Int = 0,
        ): String =
            JSONObject()
                .put("adSequence", seq)
                .put("isFinished", isFinished)
                .put("rewardType", rewardType)
                .put("rewardItem", rewardItem)
                .put("actionValue", actionValue)
                .toString()

        /**
         * QQ 宿主 `com.tencent.mobileqq.vas.adv.base.service.f$a.b` 在服务端 `MobileAdvReportRsp.ret_code != 0` 时，
         * 会走 error 回调并拼成 `"report rsp ret code:<retCode>"`（经模块再转成 `code=13, remoteCode=-1`）。
         * 这里把它还原成真实服务端业务码，避免被误判为网络失败或反复重试。
         */
        internal fun parseHostRetCode(errMsg: String): Int? =
            HOST_RET_CODE_REGEX.find(errMsg)?.groupValues?.getOrNull(1)?.toIntOrNull()

        private fun defaultActivity(): Activity? {
            ActivityTracker.current()?.let { return it }
            val ctx = HostRuntime.appContext() ?: return null
            runCatching {
                ctx.startActivity(
                    Intent()
                        .setClassName("com.tencent.mobileqq", "com.tencent.mobileqq.activity.SplashActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            repeat(40) {
                Thread.sleep(200L)
                ActivityTracker.current()?.let { return it }
            }
            return ActivityTracker.current()
        }

        private fun defaultRunOnMain(block: () -> Unit) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                block()
                return
            }
            val latch = CountDownLatch(1)
            var thrown: Throwable? = null
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    block()
                } catch (t: Throwable) {
                    thrown = t
                } finally {
                    latch.countDown()
                }
            }
            if (!latch.await(10, TimeUnit.SECONDS)) throw AdError("启动广告页超时")
            thrown?.let { throw it }
        }

        private fun defaultReturnValue(type: Class<*>): Any? = when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> '\u0000'
            else -> null
        }
    }

    data class AdResult(
        val ok: Boolean,
        val code: Int,
        val message: String,
        val remote: String = "",
        val isEnd: Boolean = false,
    )

    data class ShowResult(val isEnd: Boolean, val elapsed: Int, val total: Int)

    private class AdError(message: String) : Exception(message)
    private class CancelledError : Exception("已取消")

    /**
     * 反射元数据：仅依赖未混淆的 `QQKuiklyRewardVideoModule` 及其 `call(String, String, Function1)` 契约。
     * 宿主版本不匹配时由 [meta] 捕获并静默降级。
     */
    private class Meta(loader: ClassLoader, moduleClassName: String) {
        val moduleClass: Class<*> = loader.loadClass(moduleClassName)
        val module: Any = moduleClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val call: Method = moduleClass.methods.firstOrNull { m ->
            m.name == "call" && m.parameterTypes.size == 3 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == String::class.java &&
                m.parameterTypes[2].isInterface
        } ?: error("找不到 QQKuiklyRewardVideoModule.call(String, String, Function1)")

        /** 宿主 ClassLoader 下的 kotlin.jvm.functions.Function1，跨 ClassLoader 必须用它生成动态代理。 */
        val callbackInterface: Class<*> = call.parameterTypes[2]
        val getActivity: Method? = moduleClass.methods.firstOrNull { m ->
            m.name == "getActivity" && m.parameterTypes.isEmpty()
        }

        @Volatile var activeActivity: Activity? = null
        val renderContextBound: Boolean
        val createdAtMs: Long = System.currentTimeMillis()

        init {
            renderContextBound = bindRenderContext(loader)
            PLog.i(TAG, "广告模块初始化成功（renderContextBound=$renderContextBound）")
        }

        private fun bindRenderContext(loader: ClassLoader): Boolean {
            val setter = moduleClass.methods.firstOrNull { m ->
                m.name == "setKuiklyRenderContext" && m.parameterTypes.size == 1 && m.parameterTypes[0].isInterface
            }
            if (setter != null) {
                val iface = setter.parameterTypes[0]
                val proxy = createRenderContextProxy(iface, loader)
                setter.invoke(module, proxy)
                return true
            }
            // 兜底：若未来 Kuikly 基类 setter 改名，顺着父类找类型为接口且含 Context 无参方法的字段注入
            var cur: Class<*>? = moduleClass
            while (cur != null && cur != Any::class.java) {
                val field = cur.declaredFields.firstOrNull { f ->
                    f.type.isInterface && f.type.methods.any { m ->
                        m.parameterTypes.isEmpty() && m.returnType == Context::class.java
                    }
                }
                if (field != null) {
                    field.isAccessible = true
                    field.set(module, createRenderContextProxy(field.type, loader))
                    return true
                }
                cur = cur.superclass
            }
            PLog.w(TAG, "未找到 KuiklyRenderContext 绑定入口（后台领取不受影响，前台播放可能不可用）")
            return false
        }

        private fun createRenderContextProxy(iface: Class<*>, loader: ClassLoader): Any =
            Proxy.newProxyInstance(iface.classLoader ?: loader, arrayOf(iface)) { proxy, method, args ->
                when {
                    method.name == "equals" && method.parameterTypes.size == 1 -> proxy === args?.firstOrNull()
                    method.name == "hashCode" && method.parameterTypes.isEmpty() -> System.identityHashCode(proxy)
                    method.name == "toString" && method.parameterTypes.isEmpty() -> "RewardAdRenderContextProxy"
                    method.parameterTypes.isEmpty() && method.returnType == Context::class.java -> {
                        // KuiklyRenderBaseModule.getContext() 在 QQ 中会对 ContextWrapper 拆一层 baseContext，
                        // 再由 getActivity() 判断或循环解包 ContextWrapper；外包一层 ContextWrapper(activity)
                        // 无论宿主 getContext() 拆不拆层，getActivity() 都能稳定拿到原始 Activity。
                        activeActivity?.let { ContextWrapper(it) }
                    }
                    else -> defaultReturnValue(method.returnType)
                }
            }
    }

    private val meta: Meta? by lazy {
        runCatching { Meta(loader, moduleClassName) }
            .onFailure { PLog.w(TAG, "广告组件不可用（QQ 版本可能已变）：${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
    }
    private val watchLock = ReentrantLock(true)

    /**
     * 领取一次广告奖励。成功 = 服务器 remoteCode=0。任何失败都收成 [AdResult]，不抛给自动流程。
     *
     * [background]=true 时严格在后台完成上报领取，绝不拉起 QQ 前台播放广告；
     * [cancelled] 返回 true（或工作线程被 interrupt）时会立即中止当前等待与重试。
     */
    fun watch(
        rewardType: Int,
        rewardItem: String,
        timeoutMs: Long = 180_000L,
        background: Boolean = false,
        cancelled: () -> Boolean = { false },
    ): AdResult {
        // 日常广告也使用这一个组件。等待前一条释放时同样必须可取消。
        try {
            while (!watchLock.tryLock(200, TimeUnit.MILLISECONDS)) {
                if (cancelled()) return AdResult(false, CODE_CANCELLED, "已取消")
            }
        } catch (_: InterruptedException) {
            return AdResult(false, CODE_CANCELLED, "已取消")
        }
        return try {
            watchLocked(rewardType, rewardItem, timeoutMs, background, cancelled)
        } finally {
            watchLock.unlock()
        }
    }

    private fun watchLocked(
        rewardType: Int,
        rewardItem: String,
        timeoutMs: Long,
        background: Boolean,
        cancelled: () -> Boolean,
    ): AdResult {
        if (cancelled()) return AdResult(false, CODE_CANCELLED, "已取消")
        val m = meta ?: return AdResult(false, -1, "广告组件不可用（QQ 版本可能已变）")
        var last = ""
        for (attempt in 0 until 2) {
            if (cancelled()) return AdResult(false, CODE_CANCELLED, "已取消")
            try {
                val seq = load(m, rewardType, rewardItem, cancelled)
                if (background) {
                    sleepCancellable(backgroundDelayMs(), cancelled)
                    val actionVal = backgroundActionValue().coerceAtLeast(1)
                    PLog.i(TAG, "后台领取 type=$rewardType seq=$seq actionValue=$actionVal")
                    val remote = report(m, seq, true, rewardType, rewardItem, actionVal, cancelled)
                    val remoteCode = runCatching { JSONObject(remote).optInt("remoteCode", 0) }.getOrDefault(0)
                    return if (remoteCode == 0) {
                        AdResult(true, 0, "已领取", remote, true)
                    } else {
                        PLog.w(TAG, "后台领取未通过（remoteCode=$remoteCode）：$remote")
                        AdResult(false, -2, "后台领取未通过（remoteCode=$remoteCode）", remote, true)
                    }
                }
                if (cancelled()) return AdResult(false, CODE_CANCELLED, "已取消")
                PLog.i(TAG, "广告已加载 type=$rewardType seq=$seq，开始播放")
                val shown = show(m, seq, timeoutMs, cancelled)
                if (!shown.isEnd) {
                    runCatching { report(m, seq, false, rewardType, rewardItem, shown.elapsed.coerceAtLeast(0), cancelled) }
                    if (cancelled()) return AdResult(false, CODE_CANCELLED, "已取消")
                    return AdResult(false, 1, "广告没有看完", isEnd = false)
                }
                val actionVal = shown.elapsed.takeIf { it > 0 } ?: shown.total.coerceAtLeast(15)
                val remote = report(m, seq, true, rewardType, rewardItem, actionVal, cancelled)
                val remoteCode = runCatching { JSONObject(remote).optInt("remoteCode", 0) }.getOrDefault(0)
                return if (remoteCode == 0) {
                    AdResult(true, 0, "已看完", remote, true)
                } else {
                    AdResult(false, -2, "服务器未发奖（remoteCode=$remoteCode）", remote, true)
                }
            } catch (_: CancelledError) {
                PLog.i(TAG, "广告任务已取消")
                return AdResult(false, CODE_CANCELLED, "已取消")
            } catch (t: Throwable) {
                if (cancelled() || t is InterruptedException) {
                    PLog.i(TAG, "广告任务已取消")
                    return AdResult(false, CODE_CANCELLED, "已取消")
                }
                last = t.message ?: t.javaClass.simpleName
                PLog.w(TAG, "广告第 ${attempt + 1} 次失败：$last")
                if (last.contains("前台页面")) break
                try {
                    sleepCancellable(retryDelayMs, cancelled)
                } catch (_: CancelledError) {
                    PLog.i(TAG, "广告任务已取消")
                    return AdResult(false, CODE_CANCELLED, "已取消")
                }
            }
        }
        return AdResult(false, -1, last.ifEmpty { "广告失败" })
    }

    /** 每日广告免费福利（rewardType 61）。 */
    fun watchDailyGift(petId: String, background: Boolean = false, cancelled: () -> Boolean = { false }): AdResult =
        watch(TYPE_GIFT_BUNDLE, dailyGiftItem(petId), background = background, cancelled = cancelled)

    /** 结算页看视频加金币（rewardType 60，保留兼容旧调用方）。 */
    fun watchStoryCoin(petId: String, storyId: String, background: Boolean = false, cancelled: () -> Boolean = { false }): AdResult =
        watch(TYPE_STORY_COIN, storyCoinItem(petId, storyId), background = background, cancelled = cancelled)

    /** 结算页看视频领奖励：自动按 `storyId` 分流（v2701 学习 `6100_10_*` → 63；打工 `6400_*` → 60）。 */
    fun watchStoryReward(petId: String, storyId: String, background: Boolean = false, cancelled: () -> Boolean = { false }): AdResult =
        watch(storyRewardType(storyId), storyCoinItem(petId, storyId), background = background, cancelled = cancelled)

    private fun load(m: Meta, rewardType: Int, rewardItem: String, cancelled: () -> Boolean): Long {
        val params = buildLoadParamsJson(rewardType, rewardItem)
        var coldRetried = false
        while (true) {
            if (cancelled()) throw CancelledError()
            val json = invokeModule(m, METHOD_LOAD, params, timeoutMs = 25_000L, onMain = false, label = "广告加载", cancelled = cancelled)
            val code = json.optInt("code", -1)
            if (code == CODE_OK && json.has("adSequence")) {
                return json.optLong("adSequence")
            }
            // QQ 首次构造 QQKuiklyRewardVideoModule 时会异步初始化 GdtDeviceInfo；
            // 未就绪期间 load 会立刻回 code=13，稍等片刻再试一次以免白白消耗外层重试。
            if (code == CODE_REQUEST_FAIL && !coldRetried && System.currentTimeMillis() - m.createdAtMs < 5_000L) {
                coldRetried = true
                PLog.i(TAG, "广告设备信息初始化中（code=13），等待后重试加载")
                sleepCancellable(coldStartWaitMs, cancelled)
                continue
            }
            val reason = when (code) {
                CODE_INVALID_ARGS -> "参数无效（code=10）"
                CODE_NO_AD_OR_REMOTE_ERR -> "暂无可用广告（code=11）"
                else -> "code=$code"
            }
            throw AdError("广告加载失败：$reason")
        }
    }

    private fun show(m: Meta, seq: Long, timeoutMs: Long, cancelled: () -> Boolean): ShowResult {
        if (cancelled()) throw CancelledError()
        val activity = activityProvider() ?: throw AdError("QQ 没有前台页面，无法播放广告")
        if (cancelled()) throw CancelledError()
        m.activeActivity = activity
        try {
            if (m.getActivity != null) {
                val resolved = runCatching { m.getActivity.invoke(m.module) }.getOrNull()
                if (resolved == null) {
                    PLog.w(TAG, "代理渲染上下文未返回有效 Activity（renderContextBound=${m.renderContextBound}）")
                }
            }
            val params = buildShowParamsJson(seq, CUSTOM_REWARD_TEXT)
            val json = invokeModule(m, METHOD_SHOW, params, timeoutMs = timeoutMs, onMain = true, label = "广告播放", cancelled = cancelled)
            val code = json.optInt("code", -1)
            when (code) {
                CODE_OK -> {
                    val isEnd = json.optBoolean("isEnd", false)
                    val elapsed = json.optInt("elapsedTime", 0)
                    val total = json.optInt("totalTime", 0)
                    PLog.i(TAG, "广告播放结束 isEnd=$isEnd elapsed=$elapsed total=$total")
                    return ShowResult(isEnd, elapsed, total)
                }
                CODE_NO_AD_OR_REMOTE_ERR -> throw AdError("广告已过期（没有加载结果）")
                CODE_NO_ACTIVITY -> throw AdError("QQ 没有前台页面，无法播放广告")
                else -> throw AdError("广告播放失败（code=$code）")
            }
        } finally {
            m.activeActivity = null
        }
    }

    private fun report(
        m: Meta,
        seq: Long,
        isFinished: Boolean,
        rewardType: Int,
        rewardItem: String,
        actionValue: Int,
        cancelled: () -> Boolean,
    ): String {
        val params = buildReportParamsJson(seq, isFinished, rewardType, rewardItem, actionValue)
        val timeout = if (isFinished) 25_000L else 10_000L
        val json = invokeModule(m, METHOD_REPORT, params, timeoutMs = timeout, onMain = false, label = "奖励上报", cancelled = cancelled)
        if (!isFinished) return json.toString()

        val code = json.optInt("code", -1)
        return when (code) {
            CODE_OK, CODE_NO_AD_OR_REMOTE_ERR -> json.toString()
            CODE_INVALID_ARGS -> throw AdError("广告加载结果已失效")
            else -> {
                val err = json.optString("remoteErrMsg")
                val hostRet = parseHostRetCode(err)
                if (hostRet != null) {
                    // 服务端已明确回包且 ret_code != 0（如已领过 1000360、业务拒绝 999），还原真实 remoteCode 返回给上层
                    JSONObject()
                        .put("code", CODE_NO_AD_OR_REMOTE_ERR)
                        .put("remoteCode", hostRet)
                        .put("remoteErrMsg", err)
                        .put("remoteBusiBuffer", json.optString("remoteBusiBuffer"))
                        .toString()
                } else {
                    throw AdError("奖励上报失败：${err.ifEmpty { "code=$code" }}")
                }
            }
        }
    }

    private fun sleepCancellable(ms: Long, cancelled: () -> Boolean) {
        if (cancelled()) throw CancelledError()
        if (ms <= 0L) return
        val deadline = System.currentTimeMillis() + ms
        while (true) {
            if (cancelled()) throw CancelledError()
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0L) return
            try {
                Thread.sleep(rem.coerceAtMost(200L))
            } catch (_: InterruptedException) {
                throw CancelledError()
            }
        }
    }

    private fun invokeModule(
        m: Meta,
        methodName: String,
        paramsJson: String,
        timeoutMs: Long,
        onMain: Boolean,
        label: String,
        cancelled: () -> Boolean,
    ): JSONObject {
        if (cancelled()) throw CancelledError()
        val latch = CountDownLatch(1)
        val reply = AtomicReference<JSONObject?>()
        val cb = Proxy.newProxyInstance(
            m.callbackInterface.classLoader ?: loader,
            arrayOf(m.callbackInterface),
            InvocationHandler { proxy, method, args ->
                when {
                    method.name == "equals" && method.parameterTypes.size == 1 -> proxy === args?.firstOrNull()
                    method.name == "hashCode" && method.parameterTypes.isEmpty() -> System.identityHashCode(proxy)
                    method.name == "toString" && method.parameterTypes.isEmpty() -> "RewardAdCallback($methodName)"
                    else -> {
                        val arg = args?.getOrNull(0)
                        reply.set(
                            when (arg) {
                                is JSONObject -> arg
                                is String -> runCatching { JSONObject(arg) }.getOrNull()
                                else -> null
                            },
                        )
                        latch.countDown()
                        null
                    }
                }
            },
        )
        val dispatch = {
            // 切换到主线程期间可能已经取消，排队的播放回调也要作废。
            if (cancelled()) throw CancelledError()
            try {
                m.call.invoke(m.module, methodName, paramsJson, cb)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException ?: e
            }
        }
        if (onMain) mainThreadRunner { dispatch() } else dispatch()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (cancelled()) throw CancelledError()
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0L) throw AdError("${label}超时")
            val done = try {
                latch.await(rem.coerceAtMost(250L), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                throw CancelledError()
            }
            if (done) break
        }
        return reply.get() ?: throw AdError("${label}回调为空")
    }
}

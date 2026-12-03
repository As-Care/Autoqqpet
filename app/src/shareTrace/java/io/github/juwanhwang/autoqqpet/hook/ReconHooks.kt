package io.github.juwanhwang.autoqqpet.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.juwanhwang.autoqqpet.hook.cmd.CommandRouter
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/** 分享流程诊断包。每次调用用进程内序号配对；不保存参数、消息、收件人或返回值。 */
object ReconHooks {
    const val PRESENT = true
    private const val TAG = "AQPShareTrace"
    private val installed = mutableSetOf<Method>()
    private val sequence = AtomicLong()
    private val layers = mutableSetOf<String>()
    private const val CONTROL = "io.github.ascare.autoqqpet.SHARE_TRACE"
    private val window = ShareTraceWindow(SystemClock::elapsedRealtime)
    private var listening = false // 仅主线程访问

    @Suppress("UNUSED_PARAMETER")
    fun registerDebugCommands(router: CommandRouter) = Unit

    fun installCaptureOnly(module: XposedModule, loader: ClassLoader) = installPacketLogger(module, loader)

    fun installPacketLogger(module: XposedModule, loader: ClassLoader) {
        Handler(Looper.getMainLooper()).post { listen(20) }
        // 宠物页面的业务桥在不同 QQ 版本有不同类名。
        for (name in listOf("com.tencent.mobileqq.qqpet.kuikly.module.QQPetModule",
                "com.tencent.mobileqq.qqpet.kuikly.module.aa")) {
            val cls = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
            for (method in cls.declaredMethods) {
                if (method.name == "call" && method.parameterCount == 3 &&
                    method.parameterTypes[0] == String::class.java) {
                    observe(module, method, page = true)
                }
            }
        }
    }

    fun installDelegatePacketLogger(module: XposedModule, methods: List<Method>) {
        methods.forEach { observe(module, it, page = false) }
    }

    private fun listen(attempts: Int) {
        if (listening) return
        val ctx = HostRuntime.appContext()
        if (ctx == null) {
            if (attempts > 0) Handler(Looper.getMainLooper()).postDelayed({ listen(attempts - 1) }, 500)
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != CONTROL) return
                when (intent.getStringExtra("op")) {
                    "start" -> {
                        window.start()
                        val active = synchronized(this@ReconHooks) { layers.sorted().joinToString(",") }
                        Log.i(TAG, "armed session=${intent.getIntExtra("session", 0)} layers=$active durationSec=180")
                    }
                    "stop" -> { window.stop(); Log.i(TAG, "stopped") }
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(ctx, receiver, IntentFilter(CONTROL),
                android.Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED)
            listening = true
        }.onFailure { Log.w(TAG, "control unavailable") }
    }

    @Synchronized
    private fun observe(module: XposedModule, method: Method, page: Boolean) {
        if (method in installed) return
        val layer = if (page) "pet-page" else "pet-request"
        runCatching {
            module.hook(method)
                .setId("autoqqpet_share_trace_" + System.identityHashCode(method))
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .intercept { chain ->
                    if (!window.active()) return@intercept chain.proceed()
                    val id = sequence.incrementAndGet()
                    val started = SystemClock.elapsedRealtime()
                    // 这两个入口的操作名位置固定；不要遍历或序列化其余参数。
                    val name = chain.args.getOrNull(if (page) 0 else 1) as? String
                    val category = if (page) category(name) else "dispatch"
                    val operation = window.operation(layer, name)
                    Log.i(TAG, "begin id=$id layer=$layer category=$category op=$operation")
                    try {
                        chain.proceed().also {
                            Log.i(TAG, "return id=$id ms=${SystemClock.elapsedRealtime() - started}")
                        }
                    } catch (t: Throwable) {
                        Log.i(TAG, "throw id=$id ms=${SystemClock.elapsedRealtime() - started}")
                        throw t
                    }
                }
            installed.add(method)
            layers.add(layer)
            Log.i(TAG, "ready layer=$layer")
        }.onFailure { Log.w(TAG, "unavailable layer=$layer") }
    }

    private fun category(name: String?): String {
        val s = name.orEmpty().lowercase()
        return when {
            "claim" in s || "receive" in s -> "claim"
            "share" in s || "forward" in s -> "share"
            "reward" in s -> "reward"
            else -> "other"
        }
    }
}

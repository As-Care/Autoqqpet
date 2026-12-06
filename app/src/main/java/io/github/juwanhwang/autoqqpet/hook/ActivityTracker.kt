package io.github.juwanhwang.autoqqpet.hook

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import io.github.juwanhwang.autoqqpet.log.PLog
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 记录 QQ 进程里最近一个 onResume 的 Activity。
 *
 * 反检测设计（v2.2.15）：
 * 此前通过 `XposedModule.hook(android.app.Activity.onResume)` 记录前台 Activity，是 Release 包中
 * 唯一一个 Xposed 方法钩子，会修改系统类 `Activity.onResume` 的 `ArtMethod` 入口，容易被 QQ `QSec/FEKit`
 * 完整性扫描命中。现改为 100% 纯 Android 官方 API `Application.registerActivityLifecycleCallbacks`，
 * 使 Release 包对 QQ 进程实现 **零 Xposed 方法 Hook**。
 */
object ActivityTracker {

    private const val TAG = "ActivityTracker"

    @Volatile private var ref: WeakReference<Activity>? = null
    private val installed = AtomicBoolean(false)
    private val earlyAttaching = AtomicBoolean(false)

    /** 尽早（冷启动阶段）挂载 `ActivityLifecycleCallbacks`，纯原生 API、零 Xposed Hook。 */
    fun installEarly() {
        if (installed.get() || !earlyAttaching.compareAndSet(false, true)) return
        Thread {
            try {
                repeat(20) {
                    if (installed.get()) return@Thread
                    val ctx = HostRuntime.appContext()
                    if (ctx != null && install(ctx)) return@Thread
                    try { Thread.sleep(250L) } catch (_: InterruptedException) { return@Thread }
                }
            } finally {
                earlyAttaching.set(false)
            }
        }.apply { name = "Autoqqpet-LifecycleAttach"; isDaemon = true; start() }
    }

    fun install(ctx: Context): Boolean {
        val app = ctx.applicationContext as? Application ?: return false
        if (!installed.compareAndSet(false, true)) return true
        return runCatching {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: Activity, s: Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityResumed(a: Activity) {
                    ref = WeakReference(a)
                    runCatching { QQQuickEntry.onActivityResumed(a) }
                }
                override fun onActivityPaused(a: Activity) {}
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {
                    if (ref?.get() === a) ref = null
                }
            })
            PLog.i(TAG, "前台 Activity 跟踪已装（原生 LifecycleCallbacks，零 Xposed Hook）")
            true
        }.onFailure {
            installed.set(false)
            PLog.w(TAG, "前台 Activity 跟踪装不上：${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    fun current(): Activity? = ref?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
}

package io.github.juwanhwang.autoqqpet.hook

import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * libxposed 模块入口（QQ 进程内，META-INF/xposed/java_init.list 声明）。
 * 公共运行时已抽至 [HostEntry]，以便与零 Hook Zygisk 注入（[ZygiskEntry]）共用同一套后端。
 */
class ApplicationHook : XposedModule() {

    companion object {
        const val TAG = HostEntry.TAG
        const val ACTION_CMD = HostEntry.ACTION_CMD
        const val ACTION_TICK = HostEntry.ACTION_TICK
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        PLog.i(TAG, "module loaded api=$apiVersion framework=$frameworkName")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != LoaderProbes.TARGET) return
        val process = LoaderProbes.currentProcessName()
        if (LoaderProbes.isMainProcess(process) == false) {
            // debug：子进程也装抓包（抓包目标可能在 :tool 等子进程）；release 的 ReconHooks 是空实现
            if (ReconHooks.PRESENT) runCatching { ReconHooks.installCaptureOnly(this, param.classLoader) }
            PLog.i(TAG, "跳过子进程 $process")
            return
        }
        HostEntry.bootstrap(
            loaderMode = HostRuntime.LOADER_XPOSED,
            fallbackLoader = param.classLoader,
            onLoaderReady = { loader ->
                if (ReconHooks.PRESENT) ReconHooks.installPacketLogger(this, loader)
            },
            onBridgeReady = { bridge ->
                if (ReconHooks.PRESENT) ReconHooks.installDelegatePacketLogger(this, bridge.sendMethodsForHook())
            },
        )
    }
}

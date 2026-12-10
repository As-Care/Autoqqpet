package io.github.juwanhwang.autoqqpet.hook

/**
 * Zygisk 纯内存 DEX 注入入口（完全不依赖 libxposed / Xposed / LSPlant）。
 *
 * 由 Zygisk Native 模块在 QQ 主进程 `postAppSpecialize` 中通过 `InMemoryDexClassLoader`
 * 加载并反射调用 [start]；调用返回后 Native `.so` 立即通过 `DLCLOSE_MODULE_LIBRARY` 卸载，
 * 进程内不留 `.so`、不留 APK 路径映射、不修改任何 `ArtMethod`。
 */
object ZygiskEntry {
    @JvmStatic
    fun start() {
        HostEntry.bootstrap(loaderMode = HostRuntime.LOADER_ZYGISK, fallbackLoader = null)
    }
}

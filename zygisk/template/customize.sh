#!/system/bin/sh
# Autoqqpet Zygisk 模块安装脚本（兼容 KernelSU / Magisk / APatch）

SKIPUNZIP=0

if [ "$API" -lt 26 ]; then
    abort "! 需要 Android 8.0 (API 26) 及以上版本"
fi

ui_print "========================================"
ui_print "  Autoqqpet Zygisk 零 Hook 注入模块"
ui_print "========================================"
ui_print "- 注入方式: Zygisk 纯内存 DEX + 加载后自动卸载 .so"
ui_print "- 作用域: 仅注入手机 QQ 主进程 (com.tencent.mobileqq)"
ui_print ""

if pm path io.github.ascare.autoqqpet >/dev/null 2>&1; then
    ui_print "- 已检测到 Autoqqpet 主程序"
else
    ui_print "! 提示: 尚未检测到 Autoqqpet 主程序，请别忘了安装 Autoqqpet APK"
fi

ui_print ""
ui_print "! 重要提醒："
ui_print "  1. 请确保已在 LSPosed 中【停用】或【取消勾选 QQ】，切勿双重注入！"
ui_print "  2. 重启手机后打开一次 QQ，即可自动连接 Autoqqpet。"
ui_print "  3. 后续更新 Autoqqpet 只需直接覆盖安装 APK，无需重刷本模块。"
ui_print "========================================"

package io.github.juwanhwang.autoqqpet.hook

/** 相同操作在一次采集内使用同一个编号，日志只保存编号。 */
internal class ShareTraceWindow(private val clock: () -> Long) {
    private val operations = mutableMapOf<String, Int>()
    @Volatile private var until = 0L

    @Synchronized fun start() {
        operations.clear()
        until = clock() + 180_000L
    }

    @Synchronized fun stop() {
        until = 0
        operations.clear()
    }

    fun active() = clock() < until

    @Synchronized fun operation(layer: String, name: String?): Int {
        if (!active() || name.isNullOrEmpty() || name.length > 128) return 0
        val key = "$layer/$name"
        operations[key]?.let { return it }
        if (operations.size >= 256) return 0
        val next = operations.size + 1
        operations[key] = next
        return next
    }
}

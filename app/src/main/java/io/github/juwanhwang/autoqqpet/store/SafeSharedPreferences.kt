package io.github.juwanhwang.autoqqpet.store

import android.content.Context
import android.content.SharedPreferences

/**
 * 免疫宿主 `SharedPreferencesProxy` 跨类型强转崩溃的安全包装层。
 *
 * 背景（QQ 9.5.0 真机实证）：QQ 进程内的 `com.tencent.mqq.shared_file_accessor.SharedPreferencesProxy`
 * 会把落在 `Int` 范围内的 `putLong`（如 `pend.sec = 1800L`、`work_career = 5L`、`pend.sub`、`pend.career`）
 * 序列化为 `<int>`，而调用 `getLong` 时直接做 `(Long)` 强转抛出 `ClassCastException: Integer cannot be cast to Long`，
 * 导致 `StatusSnapshot.build` / `HostRuntime.sendStatus` / `AutoRunner` 反复崩溃、界面卡死在「稍作休息」。
 *
 * 本包装在正常路径直接委托底层零开销；仅在底层抛出 `ClassCastException` 时从 `all[key]` 安全转换为目标基本类型。
 */
class SafeSharedPreferences private constructor(
    private val delegate: SharedPreferences,
) : SharedPreferences by delegate {

    override fun getLong(key: String?, defValue: Long): Long =
        try {
            delegate.getLong(key, defValue)
        } catch (_: ClassCastException) {
            readLongFallback(delegate, key, defValue)
        }

    override fun getInt(key: String?, defValue: Int): Int =
        try {
            delegate.getInt(key, defValue)
        } catch (_: ClassCastException) {
            readIntFallback(delegate, key, defValue)
        }

    override fun getFloat(key: String?, defValue: Float): Float =
        try {
            delegate.getFloat(key, defValue)
        } catch (_: ClassCastException) {
            readFloatFallback(delegate, key, defValue)
        }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        try {
            delegate.getBoolean(key, defValue)
        } catch (_: ClassCastException) {
            readBooleanFallback(delegate, key, defValue)
        }

    override fun getString(key: String?, defValue: String?): String? =
        try {
            delegate.getString(key, defValue)
        } catch (_: ClassCastException) {
            readStringFallback(delegate, key, defValue)
        }

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        try {
            delegate.getStringSet(key, defValues)
        } catch (_: ClassCastException) {
            defValues
        }

    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other is SafeSharedPreferences -> delegate == other.delegate
        else -> false
    }

    override fun hashCode(): Int = delegate.hashCode()

    companion object {
        fun wrap(sp: SharedPreferences): SharedPreferences =
            if (sp is SafeSharedPreferences) sp else SafeSharedPreferences(sp)

        fun open(context: Context, name: String, mode: Int = Context.MODE_PRIVATE): SharedPreferences =
            wrap(context.applicationContext.getSharedPreferences(name, mode))

        internal fun readLongFallback(sp: SharedPreferences, key: String?, defValue: Long): Long {
            if (key == null) return defValue
            return when (val v = runCatching { sp.all[key] }.getOrNull()) {
                is Number -> v.toLong()
                is String -> v.trim().toLongOrNull() ?: defValue
                else -> defValue
            }
        }

        internal fun readIntFallback(sp: SharedPreferences, key: String?, defValue: Int): Int {
            if (key == null) return defValue
            return when (val v = runCatching { sp.all[key] }.getOrNull()) {
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull() ?: defValue
                else -> defValue
            }
        }

        internal fun readFloatFallback(sp: SharedPreferences, key: String?, defValue: Float): Float {
            if (key == null) return defValue
            return when (val v = runCatching { sp.all[key] }.getOrNull()) {
                is Number -> v.toFloat()
                is String -> v.trim().toFloatOrNull() ?: defValue
                else -> defValue
            }
        }

        internal fun readBooleanFallback(sp: SharedPreferences, key: String?, defValue: Boolean): Boolean {
            if (key == null) return defValue
            return when (val v = runCatching { sp.all[key] }.getOrNull()) {
                is Boolean -> v
                is Number -> v.toLong() != 0L
                is String -> when (v.trim().lowercase()) {
                    "1", "true", "on", "yes" -> true
                    "0", "false", "off", "no" -> false
                    else -> defValue
                }
                else -> defValue
            }
        }

        internal fun readStringFallback(sp: SharedPreferences, key: String?, defValue: String?): String? {
            if (key == null) return defValue
            return runCatching { sp.all[key]?.toString() }.getOrNull() ?: defValue
        }
    }
}

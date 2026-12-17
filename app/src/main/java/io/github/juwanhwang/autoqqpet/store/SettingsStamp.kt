package io.github.juwanhwang.autoqqpet.store

/**
 * 设置的“最后修改时刻”戳（R10）：三份设置（界面 `autoqqpet_ui` → 主存 `settings_json` → QQ `autoqqpet_settings`）
 * 来回同步时，**旧的一份不能覆盖新的一份**。
 *
 * 真机现象：QQ 侧 `recall_on=true` 刚写下，每 5 分钟的主存补拉回信里带着更早的 `recall_on=false`，
 * 旧逻辑“只要不同就灌回”，于是新值被旧值顶掉（或反过来，界面看到的与生效的不一致）。
 * 现在每份都带 `__at`（毫秒，同一台设备同一时钟）：
 *  - 界面合并进主存时盖 now；QQ 侧 `persist`（命令/迁移）盖 now；
 *  - QQ 收主存回信：回信的戳 < 本地戳 → 整份拒收（并把本地这份上交，主存自愈）；
 *  - 主存收 QQ 上交：上交的戳 < 主存戳 → 拒收（并把主存这份回送 QQ）。
 * 没有戳（旧版本写的）记 0：本地也没戳时照旧灌回（升级第一次），本地有戳时拒收没戳的旧数据。
 */
object SettingsStamp {
    const val KEY = "__at"
    /** 干活方式按用户点击顺序同步，不能用 QQ 执行命令、打包整份设置的时刻代替。 */
    const val MODE = "__mode_at"

    /** 同一次点击允许开职业完成或冲榜定榜后切出，迟到的进入回执不能撤销自动切换。 */
    fun staleMode(incoming: Long, local: Long, from: String, to: String, targetWeek: Int): Boolean {
        if (local <= 0 || incoming > local) return false
        if (incoming < local) return true
        if (from == to || from == "career") return false
        return !(from == "rank" && targetWeek == 0 && to in SettingKeys.RANK_PREV_MODE.choices)
    }

    /** 冲榜目标周和干活模式一起生效，旧回执也不能单独改写目标周。 */
    fun isModeKey(key: String): Boolean =
        key == SettingKeys.ADV_MODE.key || key == SettingKeys.RANK_TARGET_WEEK.key

    /** incoming 是否可以覆盖 local。 */
    fun accept(incomingAt: Long, localAt: Long): Boolean = when {
        localAt <= 0L -> true
        incomingAt <= 0L -> false
        else -> incomingAt >= localAt
    }
}

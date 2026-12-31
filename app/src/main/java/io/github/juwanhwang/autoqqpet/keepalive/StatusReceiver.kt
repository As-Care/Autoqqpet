package io.github.juwanhwang.autoqqpet.keepalive

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.TickStatus
import io.github.juwanhwang.autoqqpet.pet.parse.RichText
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.MainActivity
import io.github.juwanhwang.autoqqpet.ui.data.Backend

/**
 * 接收 QQ 进程发来的心跳/状态广播，更新 StatusStore 并确保前台服务在跑。
 *
 * 【为什么要回填一份 auto_on 到本地偏好】真值 `autoqqpet_settings/auto_on` 写在 QQ 进程的数据目录里，
 * 模块 App 进程读同名文件只会拿到默认 false；2026-10-09 的停摆就是因为看门狗与开机自启都读不到它，
 * 于是"心跳超时→拉起 QQ 救活循环"这条兜底链一步都没走。这里每帧把 auto_on 镜像进本进程可读的
 * [ModulePrefs.NAME]，进程重启后（看门狗、BootReceiver）也还能知道"上次是开着的"。
 */
class StatusReceiver : BroadcastReceiver() {
    companion object {
        private const val REQ_OPEN_APP = 0xA077
        const val EXTRA_OPEN_APP_PI = "open_app_pi"
        const val CMD_OPEN_APP_NOW = "open_app_now"

        /**
         * 由模块 App 自身 UID 创建的 MainActivity PendingIntent。
         * 交给前台的 QQ 进程调用 `PendingIntent.send()`，既绕过 HMA 对 QQ 隐藏包名导致的 `-92`，
         * 又符合 Android 14+ 前台应用委托拉起（BAL）规则。
         */
        fun createOpenAppPendingIntent(context: Context): PendingIntent {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                appCtx,
                REQ_OPEN_APP,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "io.github.juwanhwang.autoqqpet.STATUS") return
        if (intent.getBooleanExtra("open_app", false)) {
            val pi = createOpenAppPendingIntent(context)
            runCatching {
                context.sendBroadcast(
                    Intent(Backend.ACTION_CMD)
                        .setPackage(Backend.QQ)
                        .putExtra("action", CMD_OPEN_APP_NOW)
                        .putExtra(EXTRA_OPEN_APP_PI, pi),
                )
            }
            return
        }
        val snap = intent.getStringExtra("snapshot")
        val rawState = intent.getStringExtra("state") ?: "运行中"
        val state = when {
            rawState.startsWith("career-") -> {
                val reason = runCatching { org.json.JSONObject(snap.orEmpty()).optJSONObject("career")?.optString("reason") }
                    .getOrNull().orEmpty()
                RichText.careerMessage(reason).ifBlank { "正在更新职业进度" }
            }
            rawState.contains("mqqapi", ignoreCase = true) -> RichText.careerMessage(rawState)
            else -> rawState
        }
        val auto = intent.getBooleanExtra("auto_on", StatusStore.autoOn)
        val offlineStopped = intent.getBooleanExtra("offline_stopped", TickStatus.isOfflineStopped(state))
        StatusStore.autoOn = auto
        StatusStore.offlineStopped = offlineStopped
        StatusStore.nextWakeAt = intent.getLongExtra("next_wake_at", StatusStore.nextWakeAt)
        StatusStore.alertText = intent.getStringExtra("alert").orEmpty()
        // “连续请求回不来”的标记也每帧带上来：进程活着时光看心跳看不出来它连不上
        StatusStore.netBadAt = intent.getLongExtra("net_bad_at", 0L)
        StatusStore.update(state)
        Store.runApplyingFromHost {
            val ed = context.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(ModulePrefs.KEY_AUTO_ON, auto)
                .putBoolean(ModulePrefs.KEY_OFFLINE_STOPPED, offlineStopped)
            // 新版快照落盘：界面进程重启后也能立刻画出上一帧（旧版 QQ 侧不带这个 extra 时保持原样）
            if (!snap.isNullOrEmpty()) {
                StatusStore.snapshotJson = snap
                ed.putString(ModulePrefs.KEY_STATUS_SNAPSHOT, snap).putLong(ModulePrefs.KEY_STATUS_SNAPSHOT_AT, System.currentTimeMillis())
            }
            ed.apply()
        }
        if (!intent.getBooleanExtra("heartbeat", false))
            PLog.d("StatusReceiver", "心跳到达 state=${state.take(40)} auto=$auto 距下次唤醒=${StatusStore.untilWakeSec()}s")
        // “需用户动手”的提醒没文本了就直接撤掉，**不能只靠服务里的 syncReminder**：
        // 服务没在跑时那条路径不会执行（真机 2026-10-11 实测：关掉提醒后 1003 仍挂在通知栏）。
        // 仅当通知栏里确实挂着 1003 时才 cancel，避免每分钟心跳重复 cancel 触发系统通知限流告警。
        if (StatusStore.alertText.isEmpty()) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                if (nm.activeNotifications.any { it.id == KeepAliveService.REMINDER_NOTIF_ID }) {
                    nm.cancel(KeepAliveService.REMINDER_NOTIF_ID)
                }
            }
        }
        if (auto || KeepAliveService.shouldKeepAliveForRedPacket(context)) KeepAliveService.start(context)
        KeepAliveService.refresh(context)
    }
}

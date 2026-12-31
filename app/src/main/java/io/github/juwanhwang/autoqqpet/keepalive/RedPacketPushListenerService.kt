package io.github.juwanhwang.autoqqpet.keepalive

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import io.github.juwanhwang.autoqqpet.ModulePrefs
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketLogEntry
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import java.util.Collections
import java.util.concurrent.Executors

/**
 * 可选的 QQ 红包系统通知唤醒监听器（标准 Android [NotificationListenerService]，零 Hook、零新增危险权限）：
 *  - 仅在用户主动打开「自动抢红包 → 通知栏 [QQ红包] 推送唤醒同步」并在系统设置授予「通知使用权」后生效；
 *  - 严格只过滤包名 `com.tencent.mobileqq` 且含 `[QQ红包]`/`[红包]` 等标记的通知，绝不读取、保存或上传其他应用通知；
 *  - 严格排除本模块发出的结果/语音提醒渠道，绝不自触发回环；
 *  - 命中后持短期 `PARTIAL_WAKE_LOCK`，静默唤醒 QQ 进程（查 OpenApiProvider，不拉前台）并下发 `red_packet_push_wake` 指令，
 *    让 QQ 侧立即拉取对应群/好友的未领红包并按现有规则拆包。
 */
class RedPacketPushListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "RedPacketPush"
        private const val QQ_PKG = "com.tencent.mobileqq"
        private const val ACTION_CMD = "io.github.juwanhwang.autoqqpet.CMD"
        private const val WAKE_TAG = "autoqqpet:redpacket_push"
        private const val WAKE_LOCK_MS = 18_000L
        private const val GLOBAL_MIN_GAP_MS = 800L
        private const val SAME_HINT_COOLDOWN_MS = 2_500L
        private const val DEDUP_CAP = 64

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "Autoqqpet-PushWake").apply { isDaemon = true }
        }
        private val seenEvents: MutableSet<String> = Collections.synchronizedSet(
            Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>(DEDUP_CAP, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > DEDUP_CAP
            }),
        )
        @Volatile private var lastWakeAtMs = 0L
        @Volatile private var lastHintKey = ""
        @Volatile private var lastHintAtMs = 0L
        @Volatile private var lastHiddenContentLogAtMs = 0L
        @Volatile private var lastHiddenWakeAtMs = 0L
        @Volatile private var listenerConnected = false
        @Volatile private var lastRebindAttemptAtMs = 0L
        private const val HIDDEN_CONTENT_LOG_GAP_MS = 10L * 60_000L
        private const val HIDDEN_WAKE_COOLDOWN_MS = 15_000L
        private const val REBIND_COOLDOWN_MS = 5L * 60_000L

        /** 若已获系统通知使用权但服务被国产 ROM 回收断连，节流调用标准 `requestRebind` 尝试自愈重连（API 24+）。 */
        fun ensureBound(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
            if (listenerConnected) return
            if (!isPermissionGranted(context)) return
            val now = System.currentTimeMillis()
            if (now - lastRebindAttemptAtMs < REBIND_COOLDOWN_MS) return
            lastRebindAttemptAtMs = now
            runCatching {
                requestRebind(ComponentName(context.applicationContext, RedPacketPushListenerService::class.java))
                PLog.i(TAG, "🔔 检测到通知栏监听未连接，已请求系统重绑 RedPacketPushListenerService")
            }.onFailure {
                PLog.d(TAG, "请求重绑通知栏监听失败：${it.message}")
            }
        }

        /** 检查当前是否已在系统设置授予「通知使用权」。 */
        fun isPermissionGranted(context: Context): Boolean = runCatching {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            isComponentEnabledInListenerString(
                flat = flat,
                pkg = context.packageName,
                className = RedPacketPushListenerService::class.java.name,
            )
        }.getOrDefault(false)

        /** 纯函数解析 `enabled_notification_listeners` 列表（支持完整类名与缩写 `.ClassName`，零 Android 依赖）。 */
        internal fun isComponentEnabledInListenerString(flat: String?, pkg: String, className: String): Boolean {
            if (flat.isNullOrBlank() || pkg.isBlank() || className.isBlank()) return false
            val fullForm = "$pkg/$className"
            val shortForm = if (className.startsWith("$pkg.")) "$pkg/${className.removePrefix(pkg)}" else fullForm
            return flat.split(':').any { raw ->
                val item = raw.trim()
                if (item.isEmpty()) return@any false
                if (item == fullForm || item == shortForm) return@any true
                val slash = item.indexOf('/')
                if (slash <= 0 || slash >= item.lastIndex) return@any false
                val itemPkg = item.substring(0, slash)
                val itemClsRaw = item.substring(slash + 1)
                val itemCls = if (itemClsRaw.startsWith(".")) "$itemPkg$itemClsRaw" else itemClsRaw
                itemPkg == pkg && itemCls == className
            }
        }

        /** 跳转系统「通知使用权」授权页。 */
        fun openPermissionSettings(context: Context): Boolean = runCatching {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
                true
            }.getOrDefault(false)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerConnected = true
        val sp = getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        if (!sp.getBoolean(SettingKeys.RED_PACKET_ON.key, false) ||
            !sp.getBoolean(SettingKeys.RED_PACKET_PUSH_WAKE_ON.key, false)
        ) return
        PLog.i(TAG, "🔔 系统通知栏监听服务已连接（推送唤醒就绪）")
        runCatching {
            Store.appendRedPacketLog(
                applicationContext,
                RedPacketLogEntry.CAT_WAKE,
                "🔔 通知栏推送监听服务已连接就绪（息屏收到 [QQ红包] 通知将即时静默唤醒 QQ）",
                RedPacketLogEntry.SRC_APP,
            )
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        listenerConnected = false
        val sp = getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        if (!sp.getBoolean(SettingKeys.RED_PACKET_ON.key, false) ||
            !sp.getBoolean(SettingKeys.RED_PACKET_PUSH_WAKE_ON.key, false)
        ) return
        PLog.w(TAG, "⚠️ 系统通知栏监听服务已断开（息屏推送唤醒将暂失效，请在系统通知使用权中复查）")
        runCatching {
            Store.appendRedPacketLog(
                applicationContext,
                RedPacketLogEntry.CAT_WAKE,
                "⚠️ 通知栏推送监听服务已断开（可能是系统回收或权限被撤，请复查系统「通知使用权」）",
                RedPacketLogEntry.SRC_APP,
            )
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != QQ_PKG) return
        val sp = getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        if (!sp.getBoolean(SettingKeys.RED_PACKET_ON.key, false)) return
        if (!sp.getBoolean(SettingKeys.RED_PACKET_PUSH_WAKE_ON.key, false)) return

        val n = sbn.notification ?: return
        val extras = n.extras
        val channelId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) n.channelId else null
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val ticker = n.tickerText?.toString()
        val extraLines = buildList {
            extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { cs ->
                cs?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            @Suppress("DEPRECATION")
            extras?.getParcelableArray(Notification.EXTRA_MESSAGES)?.forEach { item ->
                val b = item as? Bundle ?: return@forEach
                val sender = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                val msgText = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                if (msgText.isNotEmpty()) {
                    add(if (sender.isNotEmpty()) "$sender: $msgText" else msgText)
                }
            }
        }

        val hint = RedPacketPolicy.matchPushNotification(
            packageName = sbn.packageName,
            channelId = channelId,
            notificationId = sbn.id,
            title = title,
            text = text,
            bigText = bigText,
            subText = subText,
            tickerText = ticker,
            extraLines = extraLines,
        )
        if (hint == null) {
            // 若 QQ 通知被锁屏隐私/系统折叠成「你收到了一条新消息」「内容已隐藏」或纯标题无正文，节流记一条提示便于用户定位
            val bodyJoined = listOfNotNull(text, bigText, subText).joinToString(" ").trim()
            val joined = listOfNotNull(title, bodyJoined.takeIf { it.isNotEmpty() }).joinToString(" ").trim()
            val isSelfNotif = channelId == RedPacketPolicy.SELF_RESULT_CHANNEL_ID ||
                sbn.id in RedPacketPolicy.SELF_RESULT_NOTIF_ID_MIN until RedPacketPolicy.SELF_RESULT_NOTIF_ID_MAX
            val looksFoldedOrHidden = joined.contains("新消息") ||
                joined.contains("条消息") ||
                joined.contains("隐藏") ||
                joined.contains("锁屏") ||
                (bodyJoined.isEmpty() && joined.isNotEmpty())
            if (!isSelfNotif && looksFoldedOrHidden) {
                val nowLog = System.currentTimeMillis()
                if (nowLog - lastHiddenContentLogAtMs >= HIDDEN_CONTENT_LOG_GAP_MS) {
                    lastHiddenContentLogAtMs = nowLog
                    runCatching {
                        Store.appendRedPacketLog(
                            applicationContext,
                            RedPacketLogEntry.CAT_WAKE,
                            "🔔 收到折叠/隐藏详情 QQ 通知（${joined.take(48)}），已触发轻量静默同步（建议在系统设置允许 QQ 锁屏显示通知详情以获得更精准唤醒）",
                            RedPacketLogEntry.SRC_APP,
                        )
                    }
                }
                if (nowLog - lastHiddenWakeAtMs >= HIDDEN_WAKE_COOLDOWN_MS) {
                    lastHiddenWakeAtMs = nowLog
                    triggerLightweightSyncWake(applicationContext)
                }
            }
            return
        }

        val eventKey = "${sbn.key}|${sbn.postTime}|${hint.bodyHint}"
        if (!seenEvents.add(eventKey)) return

        val now = System.currentTimeMillis()
        val hintKey = "${hint.peerHint}|${hint.bodyHint}"
        if (now - lastWakeAtMs < GLOBAL_MIN_GAP_MS) return
        if (hintKey == lastHintKey && now - lastHintAtMs < SAME_HINT_COOLDOWN_MS) return
        lastWakeAtMs = now
        lastHintKey = hintKey
        lastHintAtMs = now

        val appCtx = applicationContext
        val wl = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MS)
            }
        }.getOrNull()

        PLog.i(TAG, "🔔 捕获通知栏 QQ 红包推送（会话提示=${hint.peerHint.ifBlank { "未命名" }}），立即静默唤醒 QQ 同步")
        runCatching {
            Store.appendRedPacketLog(
                appCtx,
                RedPacketLogEntry.CAT_WAKE,
                "🔔 捕获通知栏红包推送（会话=${hint.peerHint.ifBlank { "未命名" }}，文案=${hint.bodyHint.take(44)}），正在静默唤醒 QQ",
                RedPacketLogEntry.SRC_APP,
            )
        }
        worker.execute {
            try {
                // 1) 静默查询 QQ OpenApiProvider 解除 ColorOS/MIUI 后台冻结（绝不拉前台）
                runCatching {
                    appCtx.contentResolver.query(
                        Uri.parse("content://$QQ_PKG.openapi.provider"),
                        null, null, null,
                    )?.close()
                }
                // 2) 下发签名级命令广播，触发 QQ 侧立即拉取目标会话未领红包
                appCtx.sendBroadcast(
                    Intent(ACTION_CMD)
                        .setPackage(QQ_PKG)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra("action", "red_packet_push_wake")
                        .putExtra("peer_hint", hint.peerHint)
                        .putExtra("body_hint", hint.bodyHint),
                )
            } catch (t: Throwable) {
                PLog.w(TAG, "推送唤醒 QQ 同步失败：${t.message}")
            } finally {
                runCatching { if (wl != null && wl.isHeld) wl.release() }
            }
        }
    }

    /** 收到锁屏隐藏详情/折叠通知时只做轻量解冻 + MSF 心跳与 QQNT 增量同步（零钱包查询包），由 `onRecvMsg` 自行筛选红包。 */
    private fun triggerLightweightSyncWake(appCtx: Context) {
        val wl = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)?.apply {
                setReferenceCounted(false)
                acquire(12_000L)
            }
        }.getOrNull()
        worker.execute {
            try {
                runCatching {
                    appCtx.contentResolver.query(
                        Uri.parse("content://$QQ_PKG.openapi.provider"),
                        null, null, null,
                    )?.close()
                }
                appCtx.sendBroadcast(
                    Intent(ACTION_CMD)
                        .setPackage(QQ_PKG)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra("action", "red_packet_keepalive")
                        .putExtra("src", "push_hidden"),
                )
            } catch (t: Throwable) {
                PLog.d(TAG, "折叠通知轻量静默同步失败：${t.message}")
            } finally {
                runCatching { if (wl != null && wl.isHeld) wl.release() }
            }
        }
    }
}

package io.github.juwanhwang.autoqqpet.pet.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketContactSnapshot
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy
import io.github.juwanhwang.autoqqpet.optimizer.RedPacketTarget
import org.json.JSONObject
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * 特殊功能（非 QQ 宠物）：QQ 9.x 零 Hook 红包与消息/群聊桥接（Zygisk 与 LSPosed 双模式共用）。
 *
 * 全链路均调用 QQ 宿主内部未混淆公开/原生接口与动态反查 Servlet，无需任何 Xposed 方法 Hook：
 *  1. 群聊列表：`QRoute.api(ITroopListRepoApi).getSortedJoinedTroopInfoFromCache()`
 *  2. 好友列表：复用 `ProfileLikeApi.fetchAllFriends()`（`IFriendsInfoService.getAllFriend`）
 *  3. 消息监听：`IKernelService → IKernelMsgService.addKernelMsgListener(Proxy(IKernelMsgListener))`
 *  4. 拆红包协议：双步财付通 SSO（`trpc.qqhb.qqhb_proxy.Handler.sso_handle`：`hb_pre_grap` → `qpay_hb_na_grap`），
 *     动态从 `HbProxyNetClient$sendRequest$ssoCallback$1` / `GrabHbViewModel$b$b` 反查当前 QQ 版本的 `QWalletPbServlet`，
 *     无需硬编码随 QQ 升级变化的混淆类名；并使用 `EncryptProcessor.processDecrypt` 解密真实验收金额。
 *  5. 口令/感谢发送：复用 `IMsgService.sendMsg(Contact, ArrayList<MsgElement(TextElement)>, IOperateCallback)`。
 */
class RedPacketApi(
    private val context: Context,
    private val loader: ClassLoader,
) {
    companion object {
        private const val TAG = "RedPacketApi"
        private const val MOBILEQQ_CLASS = "mqq.app.MobileQQ"
        private const val QROUTE_CLASS = "com.tencent.mobileqq.qroute.QRoute"
        private const val TROOP_REPO_API = "com.tencent.qqnt.troop.ITroopListRepoApi"
        private const val KERNEL_SERVICE_CLASS = "com.tencent.qqnt.kernel.api.IKernelService"
        private const val KERNEL_MSG_LISTENER_CLASS = "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener"
        private const val MSG_SERVICE_CLASS = "com.tencent.qqnt.msg.api.IMsgService"
        private const val UID_API_CLASS = "com.tencent.relation.common.api.IRelationNTUinAndUidApi"
        private const val CONTACT_CLASS = "com.tencent.qqnt.kernelpublic.nativeinterface.Contact"
        private const val MSG_ELEM_CLASS = "com.tencent.qqnt.kernel.nativeinterface.MsgElement"
        private const val TEXT_ELEM_CLASS = "com.tencent.qqnt.kernel.nativeinterface.TextElement"
        private const val MSG_CONSTANT_CLASS = "com.tencent.qqnt.kernel.nativeinterface.MsgConstant"
        private const val OPERATE_CB_CLASS = "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback"

        private const val PSKEY_MANAGER_CLASS = "com.tencent.mobileqq.pskey.api.IPskeyManager"
        private const val NEW_QWALLET_API_CLASS = "com.tencent.mobileqq.qwallet.api.INewQWalletApi"
        private const val NEW_QWALLET_API_IMPL_CLASS = "com.tencent.mobileqq.qwallet.api.impl.NewQWalletApiImpl"
        private const val QWALLET_NICK_API_CLASS = "com.tencent.mobileqq.qwallet.api.IQWalletNickNameApi"
        private const val ENCRYPT_REQUEST_CLASS = "com.tenpay.sdk.basebl.EncryptRequest"
        private const val PSKEY_PROCESSOR_CLASS = "com.tenpay.sdk.net.core.processor.PsKeyProcessor"
        private const val SESSION_KEY_CLASS = "com.tenpay.sdk.net.core.comm.SessionKey"
        private const val ENCRYPT_PROCESSOR_CLASS = "com.tenpay.sdk.net.core.processor.EncryptProcessor"
        private const val QQHB_REQUEST_CLASS = "tencent.im.qqwallet.QWalletHbPreGrab\$QQHBRequest"
        private const val QQHB_REPLY_CLASS = "tencent.im.qqwallet.QWalletHbPreGrab\$QQHBReply"
        private const val BYTE_STRING_MICRO_CLASS = "com.tencent.mobileqq.pb.ByteStringMicro"
        private const val NEW_INTENT_CLASS = "mqq.app.NewIntent"
        private const val MSF_SERVLET_CLASS = "mqq.app.MSFServlet"
        private const val BUSINESS_OBSERVER_CLASS = "mqq.observer.BusinessObserver"

        private const val SSO_CMD_HB_PROXY = "trpc.qqhb.qqhb_proxy.Handler.sso_handle"
        private const val CGI_PRE_GRAB = "hb_pre_grap"
        private const val CGI_DO_GRAB = "qpay_hb_na_grap"
        private const val URL_PRE_GRAB = "https://mqq.tenpay.com/cgi-bin/hongbao/hb_pre_grap.cgi?"
        private const val URL_DO_GRAB = "https://mqq.tenpay.com/cgi-bin/hongbao/qpay_hb_na_grap.cgi?"

        private const val NET_SENDER_CLASS = "com.tenpay.sdk.net.cgi.NetSender"
        private const val NET_LISTENER_CLASS = "com.tenpay.sdk.paynet.Net\$NetListener"
        private const val TENPAY_UTIL_CLASS = "com.tenpay.sdk.util.TenpayUtil"
        private const val GATEWAY_SERVLET_CLASS = "com.tenpay.sdk.net.gateway.QWalletGatewayServlet"
        private const val HB_PRE_GRAB_REQ_CLASS = "com.tencent.trpcprotocol.qqhb.access.mobile_hb_cgi.MobileHbCgiPB\$HBPreGrabReq"
        private const val HB_PRE_GRAB_RSP_CLASS = "com.tencent.trpcprotocol.qqhb.access.mobile_hb_cgi.MobileHbCgiPB\$HBPreGrabRsp"
        private const val GATEWAY_SSO_SECURE_CMD = "trpc.qpay.gateway.Gateway.SsoSecure"
        private const val GATEWAY_SSO_HANDLE_CMD = "trpc.qpay.gateway.Gateway.SsoHandle"
        private const val TRPC_HB_SERVICE = "trpc.qqhb.access.MqqHbTrpc"
        private const val TRPC_HB_PRE_GRAB_METHOD = "HBPreGrab"
        private const val TRPC_UNCLAIMED_SERVICE = "trpc.qqhb.records.UpForGrabs"
        private const val TRPC_UNCLAIMED_METHOD = "GetUpForGrabs"
        private const val UNCLAIMED_REQ_CLASS = "com.qwallet.protocol.Wallet.hb.UnclaimedHbPB\$GetUpForGrabsReq"
        private const val UNCLAIMED_RSP_CLASS = "com.qwallet.protocol.Wallet.hb.UnclaimedHbPB\$GetUpForGrabsRsp"
        private const val RECENT_GET_CB_CLASS = "com.tencent.qqnt.kernel.nativeinterface.IKernelRecentGetContactCallback"
        private const val MSG_OPERATE_CB_CLASS = "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback"
        private const val DIRECT_QWALLET_PB_SERVLET = "com.tencent.mobileqq.qwallet.servlet.QWalletPbServlet"
        private const val QWALLET_DB_MANAGER_CLASS = "com.tencent.qqnt.qwallet.db.QWalletDBManager"
        private const val HONGBAO_STATE_HELPER_CLASS = "com.tenpay.sdk.util.HongBaoStateHelper"
        private const val SPLASH_ACTIVITY_CLASS = "com.tencent.mobileqq.activity.SplashActivity"
        private const val ACTION_QQ_MAIN_ACTIVITY = "com.tencent.mobileqq.action.MAINACTIVITY"
        private const val NOTIF_CHANNEL_ID = "autoqqpet_red_packet_result"
        private const val NOTIF_CHANNEL_NAME = "红包领取结果"
        private const val NOTIF_ID_BASE = 24_000
        private const val NOTIF_ID_SPAN = 4_000
        private const val MAX_GRAB_RETRY_ON_BUSY = 2

        private const val SSO_TIMEOUT_MS = 20_000L
        private const val SEND_TIMEOUT_MS = 15_000L
        private const val MAX_GROUPS = 1000
        private val fallbackNotifSeq = AtomicInteger(0)
    }

    @Volatile private var cachedServletClass: Class<*>? = null
    @Volatile private var servletLookupFailed = false
    /** 近期本账号发出的纯文本消息回执缓存（`chatType|peerKey|text` → `SentTextReceipt`），供口令红包实时拿到真实 `msgRandom`/`clientSeq`。 */
    private val recentSentReceipts = java.util.concurrent.ConcurrentHashMap<String, SentTextReceipt>()

    /** 发送口令文本消息后的真实 QQNT 消息回执（对齐 QQ `CommandHbGrabber`：`msg_id=msgRandom, msg_seq=clientSeq`）。 */
    data class SentTextReceipt(
        val ok: Boolean,
        val msgId: Long = 0L,
        val msgRandom: Long = 0L,
        val clientSeq: Long = 0L,
        val msgSeq: Long = 0L,
        val atMs: Long = System.currentTimeMillis(),
    ) {
        val hasCommandFields: Boolean get() = msgRandom != 0L && clientSeq > 0L
    }

    private fun appRuntime(): Any? = runCatching {
        val mobileqq = loader.loadClass(MOBILEQQ_CLASS)
        val inst = mobileqq.getField("sMobileQQ").get(null) ?: return null
        inst.javaClass.getMethod("peekAppRuntime").invoke(inst)
    }.getOrNull()

    fun currentAccountUin(): String? {
        val rt = appRuntime() ?: return null
        val uin = runCatching { rt.javaClass.getMethod("getCurrentAccountUin").invoke(rt) }
            .getOrNull()?.toString()?.trim().orEmpty()
        return RedPacketPolicy.normalizeId(uin).takeIf { it.isNotEmpty() }
    }

    fun isLoggedIn(): Boolean {
        val rt = appRuntime() ?: return false
        val m = runCatching { rt.javaClass.getMethod("isLogin") }.getOrNull()
        return if (m != null) runCatching { (m.invoke(rt) as? Boolean) == true }.getOrDefault(false)
        else currentAccountUin() != null
    }

    private fun qRouteApi(clsName: String): Any? = runCatching {
        val qRoute = loader.loadClass(QROUTE_CLASS)
        val apiMethod = qRoute.getMethod("api", Class::class.java)
        apiMethod.invoke(null, loader.loadClass(clsName))
    }.getOrNull()

    private fun runtimeService(rt: Any, clsName: String): Any? = runCatching {
        val cls = loader.loadClass(clsName)
        val m = findMethod(rt.javaClass, "getRuntimeService", Class::class.java, String::class.java) ?: return null
        m.invoke(rt, cls, "")
    }.getOrNull()

    /** 拉取当前账号已加入的全部 QQ 群聊（零 Hook：`ITroopListRepoApi`）。 */
    fun fetchAllGroups(): List<RedPacketTarget> {
        val out = LinkedHashMap<String, RedPacketTarget>()
        runCatching {
            val repo = qRouteApi(TROOP_REPO_API) ?: return@runCatching
            val method = runCatching { repo.javaClass.getMethod("getSortedJoinedTroopInfoFromCache") }.getOrNull()
                ?: runCatching { repo.javaClass.getMethod("getJoinedTroopInfoFromCache") }.getOrNull()
                ?: return@runCatching
            val list = method.invoke(repo) as? Iterable<*> ?: return@runCatching
            for (item in list) {
                if (item == null) continue
                val uin = readStrFieldOrGetter(item, "troopuin", "getTroopUin", "getTroopuin").trim()
                val cleanId = RedPacketPolicy.normalizeId(uin)
                if (cleanId.isEmpty()) continue
                val name = readStrFieldOrGetter(
                    item, "troopNameFromNT", "troopname", "troopRemark",
                    "getTroopNameFromNT", "getTroopName", "getTroopRemark",
                ).trim().ifBlank { cleanId }
                out[cleanId] = RedPacketTarget(cleanId, name)
                if (out.size >= MAX_GROUPS) break
            }
        }.onFailure {
            PLog.w(TAG, "读取 QQ 群聊列表失败：${it.javaClass.simpleName}: ${it.message}")
        }
        return out.values.sortedBy { it.name.lowercase() }
    }

    /** 拉取当前账号的群聊 + 全量 QQ 好友快照，供设置页勾选黑白名单。 */
    fun fetchContactSnapshot(): RedPacketContactSnapshot? {
        val self = currentAccountUin() ?: return null
        if (!isLoggedIn()) return null
        val groups = fetchAllGroups()
        val friends = ProfileLikeApi(loader).fetchAllFriends()
            .map { RedPacketTarget(it.uin, it.name) }
        return RedPacketContactSnapshot(selfUin = self, groups = groups, friends = friends)
    }

    /** 最近活跃会话条目（用于历史未领红包补领定位 24h 内活跃群聊与私聊好友）。 */
    data class RecentChatPeer(
        val chatType: Int,
        val peerUin: String,
        val peerUid: String,
        val peerName: String,
        val msgTimeSec: Long,
    )

    /** 读取最近 [withinSec] 秒内有消息往来的群聊与好友私聊会话（零 Hook：`IKernelRecentContactService`）。 */
    fun fetchRecentChats(withinSec: Long = RedPacketPolicy.HISTORICAL_WINDOW_SEC): List<RecentChatPeer> {
        val out = ArrayList<RecentChatPeer>()
        runCatching {
            val rt = appRuntime() ?: return@runCatching
            val ks = runtimeService(rt, KERNEL_SERVICE_CLASS) ?: return@runCatching
            val rcSvc = runCatching { ks.javaClass.getMethod("getRecentContactService").invoke(ks) }.getOrNull() ?: return@runCatching
            val cbCls = loader.loadClass(RECENT_GET_CB_CLASS)
            val m = rcSvc.javaClass.methods.firstOrNull {
                it.name == "getRecentContactInfos" && it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(cbCls)
            } ?: return@runCatching

            val latch = CountDownLatch(1)
            val listRef = AtomicReference<List<*>>(emptyList<Any>())
            val cb = Proxy.newProxyInstance(loader, arrayOf(cbCls), InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onResult" -> {
                        val list = args?.getOrNull(2) as? List<*>
                        if (list != null) listRef.set(list)
                        latch.countDown()
                        null
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "AutoqqpetRecentContactsCb"
                    else -> defaultReturnValue(method.returnType)
                }
            })
            m.invoke(rcSvc, cb)
            if (!latch.await(8_000L, TimeUnit.MILLISECONDS)) return@runCatching

            val cutoffSec = System.currentTimeMillis() / 1000L - withinSec
            for (info in listRef.get()) {
                if (info == null) continue
                val ct = readIntFieldOrGetter(info, "chatType", "getChatType")
                if (ct != RedPacketPolicy.CHAT_TYPE_C2C && ct != RedPacketPolicy.CHAT_TYPE_GROUP) continue
                val msgTime = readLongFieldOrGetter(info, "msgTime", "getMsgTime")
                if (msgTime > 0L && msgTime < cutoffSec) continue
                val peerUid = readStrFieldOrGetter(info, "peerUid", "getPeerUid").trim()
                val peerUinLong = readLongFieldOrGetter(info, "peerUin", "getPeerUin")
                val peerUin = when {
                    peerUinLong > 0L -> peerUinLong.toString()
                    peerUid.all(Char::isDigit) && peerUid.isNotEmpty() -> peerUid
                    ct == RedPacketPolicy.CHAT_TYPE_C2C -> resolveUinFromUid(peerUid)
                    else -> ""
                }
                val cleanUin = RedPacketPolicy.normalizeId(peerUin)
                if (cleanUin.isEmpty()) continue
                val name = readStrFieldOrGetter(info, "remark", "peerName", "sendRemarkName", "sendNickName").trim()
                out += RecentChatPeer(
                    chatType = ct,
                    peerUin = cleanUin,
                    peerUid = peerUid.ifBlank { cleanUin },
                    peerName = name.ifBlank { cleanUin },
                    msgTimeSec = msgTime,
                )
            }
        }.onFailure {
            PLog.d(TAG, "读取最近会话列表失败：${it.message}")
        }
        return out.sortedByDescending { it.msgTimeSec }
    }

    /**
     * 调用 QQ 9.3.95 官方群未领红包接口 `trpc.qqhb.records.UpForGrabs / GetUpForGrabs`，
     * 直接向服务器查询指定群内**尚未领完且未过期**的红包列表（避免盲扫大量已领完旧消息）。
     */
    fun fetchGroupUnclaimedPackets(groupUin: String, groupName: String = ""): List<RedPacketPolicy.IncomingPacket> {
        val cleanGroup = RedPacketPolicy.normalizeId(groupUin)
        if (cleanGroup.isEmpty()) return emptyList()
        val selfUin = currentAccountUin().orEmpty()
        val gwCls = runCatching { loader.loadClass(GATEWAY_SERVLET_CLASS) }.getOrNull() ?: return emptyList()
        val reqCls = runCatching { loader.loadClass(UNCLAIMED_REQ_CLASS) }.getOrNull() ?: return emptyList()
        val rspCls = runCatching { loader.loadClass(UNCLAIMED_RSP_CLASS) }.getOrNull() ?: return emptyList()
        val sendMethod = gwCls.methods.firstOrNull { m ->
            m.name == "sendRequest" &&
                m.parameterTypes.size == 6 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == String::class.java
        } ?: return emptyList()

        return try {
            val gwInst = gwCls.getField("INSTANCE").get(null) ?: return emptyList()
            val configCls = sendMethod.parameterTypes[4]
            val callbackCls = sendMethod.parameterTypes[5]

            val req = reqCls.getConstructor().newInstance()
            setPbString(req, "group_id", cleanGroup)

            val configCtor = configCls.constructors.firstOrNull { c ->
                val p = c.parameterTypes
                p.size == 10 &&
                    p[0] == String::class.java &&
                    p[1] == Boolean::class.javaPrimitiveType &&
                    p[3] == Boolean::class.javaPrimitiveType &&
                    p[4] == Boolean::class.javaPrimitiveType
            } ?: return emptyList()
            val config = configCtor.newInstance(
                GATEWAY_SSO_HANDLE_CMD,
                false,  // needEncrypt=false（对齐 UnclaimedDialogFragment:513）
                null,
                true,   // silentMode=true（后台静默）
                false,  // needLoading=false
                false,  // enableReport=false
                false,  // callbackOnMainThread=false
                null,
                null,
                null,
            )

            val latch = CountDownLatch(1)
            val rspRef = AtomicReference<Any?>(null)
            val callback = Proxy.newProxyInstance(loader, arrayOf(callbackCls), InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onSuccess" -> {
                        rspRef.compareAndSet(null, args?.firstOrNull())
                        latch.countDown()
                        null
                    }
                    "onFail" -> {
                        latch.countDown()
                        null
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "AutoqqpetUnclaimedHbCb"
                    else -> defaultReturnValue(method.returnType)
                }
            })

            val targetRsp = rspCls.getConstructor().newInstance()
            sendMethod.invoke(gwInst, TRPC_UNCLAIMED_SERVICE, TRPC_UNCLAIMED_METHOD, req, targetRsp, config, callback)
            if (!latch.await(10_000L, TimeUnit.MILLISECONDS)) return emptyList()

            val rsp = rspRef.get() ?: return emptyList()
            val infosField = rsp.javaClass.getField("hb_aio_infos").get(rsp) ?: return emptyList()
            val infos = infosField.javaClass.getMethod("get").invoke(infosField) as? Iterable<*> ?: return emptyList()

            val out = ArrayList<RedPacketPolicy.IncomingPacket>()
            for (info in infos) {
                if (info == null) continue
                val billNo = getPbString(info, "bill_no").trim()
                val authkey = getPbString(info, "auth_key").trim()
                if (billNo.isEmpty() || authkey.isEmpty()) continue
                val senderLong = getPbLong(info, "uin", 0L)
                val title = getPbString(info, "title").trim()
                val redChannel = getPbInt(info, "red_channel", 0)
                val createTime = getPbLong(info, "create_time", 0L)
                val grabUinList = runCatching {
                    val f = info.javaClass.getField("grab_uin").get(info)
                    (f?.javaClass?.getMethod("get")?.invoke(f) as? Iterable<*>)?.mapNotNull { (it as? Number)?.toLong() }.orEmpty()
                }.getOrDefault(emptyList())
                val bodyResvBytes = getPbBytesRaw(info, "aio_body_reserve")
                val elemResvBytes = getPbBytesRaw(info, "aio_elem_reserve")
                val (payFlag, subChannel) = parseBodyReserve(bodyResvBytes)
                val hbFrom = parseElemReserveHbFrom(elemResvBytes)
                out += RedPacketPolicy.IncomingPacket(
                    billNo = billNo,
                    authkey = authkey,
                    chatType = RedPacketPolicy.CHAT_TYPE_GROUP,
                    peerUin = cleanGroup,
                    peerUid = cleanGroup,
                    peerName = groupName,
                    senderUin = if (senderLong > 0L) senderLong.toString() else "",
                    senderName = "",
                    selfUin = selfUin,
                    redChannel = redChannel,
                    title = title,
                    grapUin = grabUinList,
                    msgTimeSec = createTime,
                    grabState = 0,
                    payFlag = payFlag,
                    hbFrom = hbFrom,
                    subChannel = subChannel,
                )
            }
            out
        } catch (t: Throwable) {
            PLog.d(TAG, "查询群 $cleanGroup 未领红包失败：${t.cause?.message ?: t.message}")
            emptyList()
        }
    }

    /**
     * 扫描指定好友私聊（或群聊兜底）最近 [limit] 条本地消息里的未拆红包（`grabState == 0` 且在 24h 内）。
     */
    fun fetchRecentChatMessagesAsPackets(
        chatType: Int,
        peerUin: String,
        peerUid: String,
        peerName: String = "",
        limit: Int = 25,
    ): List<RedPacketPolicy.IncomingPacket> {
        val out = ArrayList<RedPacketPolicy.IncomingPacket>()
        runCatching {
            val effectiveUid = when (chatType) {
                RedPacketPolicy.CHAT_TYPE_GROUP -> peerUin.ifBlank { peerUid }
                RedPacketPolicy.CHAT_TYPE_C2C -> if (peerUid.startsWith("u_")) peerUid else resolveUidFromUin(peerUin).ifBlank { peerUid }
                else -> peerUid
            }
            if (effectiveUid.isBlank()) return@runCatching
            val msgSvc = kernelMsgService() ?: return@runCatching
            val contactCls = loader.loadClass(CONTACT_CLASS)
            val contact = contactCls.getConstructor(Int::class.javaPrimitiveType, String::class.java, String::class.java)
                .newInstance(chatType, effectiveUid, "")
            val cbCls = loader.loadClass(MSG_OPERATE_CB_CLASS)
            val getMsgsMethod = msgSvc.javaClass.methods.firstOrNull { m ->
                m.name == "getMsgs" &&
                    m.parameterTypes.size == 5 &&
                    m.parameterTypes[0].isAssignableFrom(contactCls) &&
                    (m.parameterTypes[1] == Long::class.javaPrimitiveType || m.parameterTypes[1] == Long::class.javaObjectType) &&
                    (m.parameterTypes[2] == Int::class.javaPrimitiveType || m.parameterTypes[2] == Int::class.javaObjectType) &&
                    (m.parameterTypes[3] == Boolean::class.javaPrimitiveType || m.parameterTypes[3] == Boolean::class.javaObjectType) &&
                    m.parameterTypes[4].isAssignableFrom(cbCls)
            } ?: return@runCatching

            val latch = CountDownLatch(1)
            val recordsRef = AtomicReference<List<*>>(emptyList<Any>())
            val cb = Proxy.newProxyInstance(loader, arrayOf(cbCls), InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onResult" -> {
                        val list = args?.getOrNull(2) as? List<*>
                        if (list != null) recordsRef.set(list)
                        latch.countDown()
                        null
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "AutoqqpetGetMsgsCb"
                    else -> defaultReturnValue(method.returnType)
                }
            })
            getMsgsMethod.invoke(msgSvc, contact, 0L, limit, true, cb)
            if (!latch.await(6_000L, TimeUnit.MILLISECONDS)) return@runCatching

            for (rec in recordsRef.get()) {
                if (rec == null) continue
                val pkt = extractPacketFromRecord(rec) ?: continue
                out += pkt.copy(
                    peerName = pkt.peerName.ifBlank { peerName },
                )
            }
        }.onFailure {
            PLog.d(TAG, "读取会话($chatType/$peerUin)近期消息失败：${it.message}")
        }
        return out
    }

    // ———————————————— 零 Hook 实时消息监听 ————————————————

    data class ListenerHandle(
        val msgService: Any,
        val listenerId: Long,
        val proxy: Any,
    )

    /** 返回当前 QQNT `IKernelMsgService` 实例（供运行时检测重连/切号后的服务重建）。 */
    fun currentKernelMsgService(): Any? = kernelMsgService()

    /** MSF 进程探测与保活结果（纯数据，便于单测与诊断日志展示）。 */
    data class MsfProbeResult(
        val ok: Boolean,
        val pingOk: Boolean,
        val bindInvoked: String = "",
        val detail: String = "",
    )

    /**
     * 轻量级零 Hook 连接保活与同步探针（不发任何 QWallet 红包查询包）：
     *  1. 校验登录态与 `IKernelMsgService` 可用性；
     *  2. 沿 `MsfServiceSdk` 继承链与内部 proxy 反射获取远程 `IBinder` 执行 `pingBinder()`（跨进程同步 IPC 解冻 `com.tencent.mobileqq:MSF`），
     *     若未连接或 ping 失败则沿父类链（含 `protected` 方法）调用 `bindMsfService` / `bindBaseService` / `startBaseService` 重绑；
     *  3. 通过 `MsfServiceSdk.sendMsg` 发送 QQ 原生网络心跳 `Heartbeat.Alive`（`_msf_HeartbeatAlive`），真正探测并维持 `:MSF` TCP 长连接，
     *     避免「本地 `pingBinder=true` 但后台 TCP 已假死/切入厂商推送休眠」的假健康现象；
     *  4. 主动调用 QQNT `IKernelMsgService.startMsgSync()` 拉取后台休眠期间积压的新消息，使其直接进入 `IKernelMsgListener.onRecvMsg`；
     *  5. 轻量触碰 `IKernelRecentContactService` 维持 QQNT C++ 内核消息管线唤醒。
     */
    fun keepAliveKernelAndMsf(): String {
        if (!isLoggedIn()) return "not_logged_in"
        val msgOk = kernelMsgService() != null
        val uin = currentAccountUin().orEmpty().ifBlank { "0" }
        var sdkObj: Any? = null
        val msfRes = runCatching {
            val sdkCls = loader.loadClass("com.tencent.mobileqq.msf.sdk.MsfServiceSdk")
            val sdk = sdkCls.getMethod("get").invoke(null)
                ?: return@runCatching MsfProbeResult(ok = false, pingOk = false, detail = "sdk=null")
            sdkObj = sdk
            probeMsfSdk(sdk, context)
        }.getOrElse { t ->
            MsfProbeResult(ok = false, pingOk = false, detail = "err=${t.javaClass.simpleName}")
        }
        val hbRes = sdkObj?.let { sendMsfHeartbeat(it, uin) } ?: "no_sdk"
        val syncRes = triggerKernelMsgSync()
        val recentCount = runCatching { fetchRecentChats(withinSec = 3600L).size }.getOrDefault(-1)
        val msfDesc = if (msfRes.detail.isNotEmpty()) "${msfRes.ok}(${msfRes.detail})" else "${msfRes.ok}"
        return "msgOk=$msgOk msfBind=$msfDesc hb=$hbRes sync=$syncRes recent=$recentCount"
    }

    /**
     * 通过 `MsfServiceSdk.sendMsg` 发送 QQ 原生 `Heartbeat.Alive`（`MsfCommand._msf_HeartbeatAlive`）：
     * - 仅发送标准连接层 4 字节空 WUP 心跳包，不涉及任何业务/钱包协议；
     * - 设置 `needCallback=false` 防回调表泄漏，促使 `:MSF` 真实检测/刷新 TCP 连接并在半开断连时自行重连。
     */
    internal fun sendMsfHeartbeat(
        sdk: Any,
        uin: String = "0",
        classLoader: ClassLoader = loader,
    ): String {
        return runCatching {
            val toMsgCls = classLoader.loadClass("com.tencent.qphone.base.remote.ToServiceMsg")
            val msfCmdCls = classLoader.loadClass("com.tencent.mobileqq.msf.sdk.MsfCommand")
            val aliveCmd = runCatching { msfCmdCls.getField("_msf_HeartbeatAlive").get(null) }.getOrNull()
                ?: runCatching {
                    msfCmdCls.enumConstants?.firstOrNull { it?.toString() == "_msf_HeartbeatAlive" }
                }.getOrNull()
                ?: return@runCatching "no_cmd"

            val targets = collectMsfTargets(sdk)
            val sendTargetAndMethod = findMethodOnTargets(targets, "sendMsg", toMsgCls)
                ?: return@runCatching "no_send"

            val svcName = targets.firstNotNullOfOrNull { t ->
                (invokeDeclaredNoArg(t, "getMsfServiceName") as? String)?.takeIf { it.isNotBlank() }
            }.orEmpty()
            val ctor = toMsgCls.getConstructor(String::class.java, String::class.java, String::class.java)
            val msg = ctor.newInstance(svcName, uin.ifBlank { "0" }, "Heartbeat.Alive")

            findMethod(toMsgCls, "setMsfCommand", msfCmdCls)?.invoke(msg, aliveCmd)
            findMethod(toMsgCls, "setNeedCallback", java.lang.Boolean.TYPE)?.invoke(msg, false)
            findMethod(toMsgCls, "setTimeout", java.lang.Long.TYPE)?.invoke(msg, 10_000L)
            findMethod(toMsgCls, "putWupBuffer", ByteArray::class.java)?.invoke(msg, byteArrayOf(0, 0, 0, 4))
            val appId = targets.firstNotNullOfOrNull { t ->
                (invokeDeclaredNoArg(t, "getMsfAppid") as? Number)?.toInt()?.takeIf { it > 0 }
                    ?: (invokeDeclaredNoArg(t, "getAppId") as? Number)?.toInt()?.takeIf { it > 0 }
            }
            if (appId != null) {
                findMethod(toMsgCls, "setAppId", java.lang.Integer.TYPE)?.invoke(msg, appId)
            }

            val (target, sendMethod) = sendTargetAndMethod
            val seq = (sendMethod.invoke(target, msg) as? Number)?.toInt()
            if (seq == null || seq >= 0) "ok" else "ret:$seq"
        }.getOrElse { t ->
            val cause = t.cause ?: t
            "err:${cause.javaClass.simpleName}"
        }
    }

    /**
     * 触发 QQNT `IKernelMsgService.startMsgSync()` 增量消息同步：
     * 兼容无参 `startMsgSync()` 与单参 `startMsgSync(IOperateCallback)`，若后台期间漏收推送可即时拉回 `onRecvMsg`。
     */
    internal fun triggerKernelMsgSync(
        targets: List<Any> = kernelMsgServiceCandidates(),
        classLoader: ClassLoader = loader,
    ): String {
        if (targets.isEmpty()) return "no_svc"
        val cbCls = runCatching { classLoader.loadClass(OPERATE_CB_CLASS) }.getOrNull()
        for (target in targets) {
            val noArg = findMethod(target.javaClass, "startMsgSync")
            if (noArg != null) {
                return runCatching {
                    noArg.invoke(target)
                    "ok"
                }.getOrElse { t ->
                    "err:${(t.cause ?: t).javaClass.simpleName}"
                }
            }
            if (cbCls != null) {
                val withCb = findMethod(target.javaClass, "startMsgSync", cbCls)
                    ?: target.javaClass.methods.firstOrNull { m ->
                        m.name == "startMsgSync" && m.parameterTypes.size == 1 && m.parameterTypes[0].isAssignableFrom(cbCls)
                    }
                if (withCb != null) {
                    return runCatching {
                        val cb = Proxy.newProxyInstance(classLoader, arrayOf(cbCls), InvocationHandler { proxy, method, args ->
                            when (method.name) {
                                "equals" -> proxy === args?.firstOrNull()
                                "hashCode" -> System.identityHashCode(proxy)
                                "toString" -> "AutoqqpetMsgSyncCb"
                                else -> defaultReturnValue(method.returnType)
                            }
                        })
                        withCb.invoke(target, cb)
                        "ok(cb)"
                    }.getOrElse { t ->
                        "err:${(t.cause ?: t).javaClass.simpleName}"
                    }
                }
            }
        }
        return "no_api"
    }

    private fun findMethodOnTargets(targets: List<Any>, methodName: String, paramType: Class<*>): Pair<Any, Method>? {
        for (target in targets) {
            val m = findMethod(target.javaClass, methodName, paramType)
                ?: target.javaClass.methods.firstOrNull {
                    it.name == methodName && it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(paramType)
                }
            if (m != null) return target to m
        }
        return null
    }

    private fun kernelMsgServiceCandidates(): List<Any> {
        val out = ArrayList<Any>(2)
        val rt = appRuntime() ?: return out
        val ks = runtimeService(rt, KERNEL_SERVICE_CLASS) ?: return out
        val wrapper = runCatching { ks.javaClass.getMethod("getMsgService").invoke(ks) }.getOrNull() ?: return out
        val inner = runCatching { wrapper.javaClass.getMethod("getService").invoke(wrapper) }.getOrNull()
        if (inner != null) out += inner
        if (out.none { it === wrapper }) out += wrapper
        return out
    }

    /**
     * 跨 QQ 9.x 版本的 `:MSF` 进程解冻与绑定探针（支持 `protected` 父类方法与内部 `proxy` 字段）：
     *  1. 收集 `sdk` 自身及其 `proxy` / `mProxy` / `msfServiceProxy` 候选对象；
     *  2. 先提取底层 `IBinder`（`IBinder` / `IInterface.asBinder()`）调 `pingBinder()`：只要 `:MSF` 存活，该同步 Binder IPC 会立即将其从系统墓碑解冻；
     *  3. 若尚未绑定或 `pingBinder()` 返回 `false`，再沿父类继承链查找 `bindMsfService` / `bindBaseService` / `startBaseService`（含无参及 `(Context)` 签名）触发重绑，
     *     并在重绑后短等复查 `pingBinder()`。
     */
    internal fun probeMsfSdk(sdk: Any, ctx: Context? = null): MsfProbeResult {
        val targets = collectMsfTargets(sdk)
        var pingOk = pingMsfBinder(targets)
        if (pingOk) {
            return MsfProbeResult(ok = true, pingOk = true, detail = "ping")
        }
        val bindMethodNames = listOf("bindMsfService", "bindBaseService", "startBaseService", "initMsfService")
        var invokedName = ""
        for (target in targets) {
            val invoked = invokeDeclaredNoArgOrContext(target, bindMethodNames, ctx)
            if (invoked != null) {
                invokedName = invoked
                break
            }
        }
        if (invokedName.isNotEmpty()) {
            runCatching { Thread.sleep(150L) }
            pingOk = pingMsfBinder(collectMsfTargets(sdk))
            val detail = if (pingOk) "$invokedName+ping" else invokedName
            return MsfProbeResult(ok = true, pingOk = pingOk, bindInvoked = invokedName, detail = detail)
        }
        // 兜底：若已连接但未暴露标准 IBinder 字段，检查 isConnected() / isServiceConnected()
        for (target in targets) {
            val connected = invokeDeclaredBoolean(target, listOf("isConnected", "isServiceConnected"))
            if (connected == true) {
                return MsfProbeResult(ok = true, pingOk = false, detail = "connected")
            }
        }
        val clsNames = targets.joinToString(",") { it.javaClass.simpleName }.take(48)
        return MsfProbeResult(ok = false, pingOk = false, detail = "no_api:$clsNames")
    }

    private fun collectMsfTargets(sdk: Any): List<Any> {
        val list = ArrayList<Any>(4)
        fun addUnique(obj: Any?) {
            if (obj != null && list.none { it === obj }) list += obj
        }
        addUnique(sdk)
        val proxyGetterNames = listOf("getMsfServiceProxy", "getProxy", "getServiceProxy")
        for (name in proxyGetterNames) {
            val v = invokeDeclaredNoArg(sdk, name)
            addUnique(v)
        }
        val proxyFieldNames = listOf("proxy", "mProxy", "msfServiceProxy", "serviceProxy")
        for (name in proxyFieldNames) {
            addUnique(readDeclaredField(sdk, name))
        }
        return list
    }

    private fun pingMsfBinder(targets: List<Any>): Boolean {
        val svcMethodNames = listOf("getService", "getBaseService", "getMsfService")
        val svcFieldNames = listOf("baseService", "mService", "service", "iBaseService", "msfService")
        for (target in targets) {
            for (m in svcMethodNames) {
                val binder = extractBinder(invokeDeclaredNoArg(target, m))
                if (binder != null && runCatching { binder.pingBinder() }.getOrDefault(false)) return true
            }
            for (f in svcFieldNames) {
                val binder = extractBinder(readDeclaredField(target, f))
                if (binder != null && runCatching { binder.pingBinder() }.getOrDefault(false)) return true
            }
            // 扫描字段类型为 IInterface / IBinder 的首个非空成员（兼容混淆字段名）
            var c: Class<*>? = target.javaClass
            while (c != null && c != Any::class.java) {
                for (field in runCatching { c.declaredFields }.getOrDefault(emptyArray())) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                    val ft = field.type
                    if (android.os.IBinder::class.java.isAssignableFrom(ft) ||
                        android.os.IInterface::class.java.isAssignableFrom(ft)
                    ) {
                        val v = runCatching {
                            field.isAccessible = true
                            field.get(target)
                        }.getOrNull()
                        val binder = extractBinder(v)
                        if (binder != null && runCatching { binder.pingBinder() }.getOrDefault(false)) return true
                    }
                }
                c = c.superclass
            }
        }
        return false
    }

    private fun extractBinder(obj: Any?): android.os.IBinder? = when (obj) {
        null -> null
        is android.os.IBinder -> obj
        is android.os.IInterface -> runCatching { obj.asBinder() }.getOrNull()
        else -> runCatching {
            val m = obj.javaClass.methods.firstOrNull { it.name == "asBinder" && it.parameterTypes.isEmpty() }
            m?.invoke(obj) as? android.os.IBinder
        }.getOrNull()
    }

    private fun invokeDeclaredNoArg(target: Any, methodName: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            val m = runCatching { c.getDeclaredMethod(methodName) }.getOrNull()
            if (m != null) {
                return runCatching {
                    m.isAccessible = true
                    m.invoke(target)
                }.getOrNull()
            }
            c = c.superclass
        }
        return null
    }

    private fun invokeDeclaredBoolean(target: Any, names: List<String>): Boolean? {
        for (n in names) {
            val v = invokeDeclaredNoArg(target, n)
            if (v is Boolean) return v
        }
        return null
    }

    private fun invokeDeclaredNoArgOrContext(target: Any, names: List<String>, ctx: Context?): String? {
        for (name in names) {
            var c: Class<*>? = target.javaClass
            while (c != null && c != Any::class.java) {
                val noArg = runCatching { c.getDeclaredMethod(name) }.getOrNull()
                if (noArg != null) {
                    val ok = runCatching {
                        noArg.isAccessible = true
                        noArg.invoke(target)
                        true
                    }.getOrDefault(false)
                    if (ok) return name
                }
                if (ctx != null) {
                    val withCtx = runCatching {
                        c.declaredMethods.firstOrNull { m ->
                            m.name == name && m.parameterTypes.size == 1 && m.parameterTypes[0].isAssignableFrom(ctx.javaClass)
                        }
                    }.getOrNull()
                    if (withCtx != null) {
                        val ok = runCatching {
                            withCtx.isAccessible = true
                            withCtx.invoke(target, ctx)
                            true
                        }.getOrDefault(false)
                        if (ok) return name
                    }
                }
                c = c.superclass
            }
        }
        return null
    }

    private fun readDeclaredField(target: Any, fieldName: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            val f = runCatching { c.getDeclaredField(fieldName) }.getOrNull()
            if (f != null) {
                return runCatching {
                    f.isAccessible = true
                    f.get(target)
                }.getOrNull()
            }
            c = c.superclass
        }
        return null
    }

    private fun kernelMsgService(): Any? {
        val rt = appRuntime() ?: return null
        val ks = runtimeService(rt, KERNEL_SERVICE_CLASS) ?: return null
        val wrapper = runCatching { ks.javaClass.getMethod("getMsgService").invoke(ks) }.getOrNull() ?: return null
        return runCatching { wrapper.javaClass.getMethod("getService").invoke(wrapper) }.getOrNull() ?: wrapper
    }

    /**
     * 通过 `IKernelMsgService.addKernelMsgListener` 注册动态代理监听，实时捕获红包消息（无需 Xposed Hook）。
     */
    fun registerMsgListener(onPacket: (RedPacketPolicy.IncomingPacket) -> Unit): ListenerHandle? =
        registerMsgListenerWithSource { pkt, _ -> onPacket(pkt) }

    /** 带回调来源标签（`实时推送` / `消息更新` / `发送回调`）的零 Hook 消息监听注册，供独立运行日志精确定位触发通道。 */
    fun registerMsgListenerWithSource(
        onPacket: (RedPacketPolicy.IncomingPacket, String) -> Unit,
    ): ListenerHandle? {
        return try {
            val svc = kernelMsgService() ?: run {
                PLog.w(TAG, "注册红包消息监听失败：未获取到 IKernelMsgService")
                return null
            }
            val listenerCls = loader.loadClass(KERNEL_MSG_LISTENER_CLASS)
            val addMethod = svc.javaClass.methods.firstOrNull { m ->
                m.name == "addKernelMsgListener" && m.parameterTypes.size == 1 && m.parameterTypes[0].isAssignableFrom(listenerCls)
            } ?: run {
                PLog.w(TAG, "注册红包消息监听失败：未找到 addKernelMsgListener 方法")
                return null
            }
            val proxy = Proxy.newProxyInstance(loader, arrayOf(listenerCls), InvocationHandler { proxy, method, args ->
                try {
                    when (method.name) {
                        "onRecvMsg" -> {
                            val list = args?.firstOrNull() as? Iterable<*>
                            if (list != null) {
                                for (record in list) {
                                    if (record != null) extractPacketFromRecord(record)?.let { onPacket(it, "实时推送") }
                                }
                            }
                        }
                        "onAddSendMsg" -> {
                            val record = args?.firstOrNull()
                            if (record != null) {
                                captureSelfSentText(record)
                                extractPacketFromRecord(record)?.let { onPacket(it, "发送回调") }
                            }
                        }
                        "onMsgInfoListUpdate" -> {
                            val list = args?.firstOrNull() as? Iterable<*>
                            if (list != null) {
                                for (record in list) {
                                    if (record != null) {
                                        captureSelfSentText(record)
                                        val pkt = extractPacketFromRecord(record)
                                        if (pkt != null && pkt.grabState == 0) onPacket(pkt, "消息更新")
                                    }
                                }
                            }
                        }
                        "hashCode" -> return@InvocationHandler System.identityHashCode(proxy)
                        "equals" -> return@InvocationHandler (proxy === args?.firstOrNull())
                        "toString" -> return@InvocationHandler "AutoqqpetRedPacketListener"
                    }
                } catch (t: Throwable) {
                    PLog.w(TAG, "处理消息回调异常：${t.message}")
                }
                defaultReturnValue(method.returnType)
            })
            val id = (addMethod.invoke(svc, proxy) as? Number)?.toLong() ?: -1L
            PLog.i(TAG, "🧧 已零 Hook 注册 QQNT 消息监听（listenerId=$id）")
            ListenerHandle(svc, id, proxy)
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "注册 QQNT 消息监听异常：${cause.javaClass.simpleName}: ${cause.message}")
            null
        }
    }

    fun unregisterMsgListener(handle: ListenerHandle?) {
        if (handle == null) return
        runCatching {
            val rmById = handle.msgService.javaClass.methods.firstOrNull { m ->
                m.name == "removeKernelMsgListener" && m.parameterTypes.size == 1 &&
                    (m.parameterTypes[0] == Long::class.javaPrimitiveType || m.parameterTypes[0] == Long::class.javaObjectType)
            }
            if (rmById != null && handle.listenerId >= 0L) {
                rmById.invoke(handle.msgService, handle.listenerId)
            } else {
                val rmByObj = handle.msgService.javaClass.methods.firstOrNull { m ->
                    m.name == "removeKernelMsgListener" && m.parameterTypes.size == 1 && !m.parameterTypes[0].isPrimitive
                }
                rmByObj?.invoke(handle.msgService, handle.proxy)
            }
            PLog.i(TAG, "🧧 已注销 QQNT 消息监听（listenerId=${handle.listenerId}）")
        }
    }

    private fun extractPacketFromRecord(record: Any): RedPacketPolicy.IncomingPacket? {
        val elements = readAnyFieldOrGetter(record, "elements", "getElements") as? Iterable<*> ?: return null
        var walletEl: Any? = null
        for (el in elements) {
            if (el == null) continue
            val w = readAnyFieldOrGetter(el, "walletElement", "getWalletElement")
            if (w != null) {
                walletEl = w
                break
            }
        }
        val w = walletEl ?: return null
        val billNo = readStrFieldOrGetter(w, "billNo", "getBillNo").trim()
        val authkey = readStrFieldOrGetter(w, "authkey", "getAuthkey").trim()
        if (billNo.isEmpty() || authkey.isEmpty()) return null

        val chatType = readIntFieldOrGetter(record, "chatType", "getChatType")
        val peerUinLong = readLongFieldOrGetter(record, "peerUin", "getPeerUin")
        val peerUid = readStrFieldOrGetter(record, "peerUid", "getPeerUid").trim()
        val peerName = readStrFieldOrGetter(record, "peerName", "getPeerName").trim()
        val senderUinLong = readLongFieldOrGetter(record, "senderUin", "getSenderUin")
        val senderName = readStrFieldOrGetter(
            record, "sendRemarkName", "sendMemberName", "sendNickName",
            "getSendRemarkName", "getSendMemberName", "getSendNickName",
        ).trim()
        val msgTimeRaw = readLongFieldOrGetter(record, "msgTime", "getMsgTime")
        val msgTime = if (msgTimeRaw > 10_000_000_000L) msgTimeRaw / 1000L else msgTimeRaw
        val msgSeq = readLongFieldOrGetter(record, "msgSeq", "getMsgSeq")
        val msgId = readLongFieldOrGetter(record, "msgId", "getMsgId")
        val sendType = readIntFieldOrGetter(record, "sendType", "getSendType")

        val peerUin = when {
            peerUinLong > 0L -> peerUinLong.toString()
            peerUid.all(Char::isDigit) && peerUid.isNotEmpty() -> peerUid
            chatType == RedPacketPolicy.CHAT_TYPE_C2C -> resolveUinFromUid(peerUid).ifBlank {
                if (senderUinLong > 0L) senderUinLong.toString() else ""
            }
            else -> ""
        }
        val senderUin = when {
            senderUinLong > 0L -> senderUinLong.toString()
            else -> readLongFieldOrGetter(w, "sendUin", "getSendUin").takeIf { it > 0L }?.toString().orEmpty()
        }
        val receiverAio = readAnyFieldOrGetter(w, "receiver", "getReceiver")
        val title = receiverAio?.let { readStrFieldOrGetter(it, "title", "getTitle") }.orEmpty().trim()
        val redChannel = readIntFieldOrGetter(w, "redChannel", "getRedChannel")
        val channelId = readIntFieldOrGetter(w, "channelId", "getChannelId")
        val grabState = readIntFieldOrGetter(w, "grabState", "getGrabState")
        val grapUinRaw = readAnyFieldOrGetter(w, "grapUin", "getGrapUin") as? Iterable<*>
        val grapUin = grapUinRaw?.mapNotNull { (it as? Number)?.toLong() }.orEmpty()
        val bodyResvBytes = readAnyFieldOrGetter(w, "pbReserve", "getPbReserve") as? ByteArray
        val elemResvBytes = receiverAio?.let { readAnyFieldOrGetter(it, "pbReserve", "getPbReserve") as? ByteArray }
        val (payFlag, subChannel) = parseBodyReserve(bodyResvBytes)
        val hbFrom = parseElemReserveHbFrom(elemResvBytes)

        return RedPacketPolicy.IncomingPacket(
            billNo = billNo,
            authkey = authkey,
            chatType = chatType,
            peerUin = peerUin,
            peerUid = peerUid.ifBlank { peerUin },
            peerName = peerName,
            senderUin = senderUin,
            senderName = senderName,
            selfUin = currentAccountUin().orEmpty(),
            redChannel = redChannel,
            channelId = channelId,
            title = title,
            grapUin = grapUin,
            msgTimeSec = msgTime,
            msgSeq = msgSeq,
            msgId = msgId,
            grabState = grabState,
            sendType = sendType,
            payFlag = payFlag,
            hbFrom = hbFrom,
            subChannel = subChannel,
        )
    }

    // ———————————————— 核心：零 Hook 双步财付通拆红包 ————————————————

    /**
     * 执行双步拆红包（优先走 QQ 9.3.x 原生未混淆 `com.tenpay.sdk.net.cgi.NetSender` 全自动加密/SSO/解密链，
     * 旧版 QQ 9.2.x 自动回退到 `QWalletPbServlet` + `EncryptProcessor` 直发链）。
     */
    fun grabRedPacket(
        pkt: RedPacketPolicy.IncomingPacket,
        channel: Int,
        passwordAnswer: String? = null,
        commandMsgReceipt: SentTextReceipt? = null,
    ): RedPacketPolicy.GrabOutcome {
        val uin = currentAccountUin() ?: return RedPacketPolicy.GrabOutcome.Failed(-10, "QQ 未登录")
        val rt = appRuntime() ?: return RedPacketPolicy.GrabOutcome.Failed(-11, "AppRuntime 未就绪")

        val nick = currentNickname(rt, uin)
        val groupType = RedPacketPolicy.groupTypeForChat(pkt.chatType).toString()
        val groupId = RedPacketPolicy.groupIdForChat(pkt.chatType, uin, pkt.senderUin, pkt.peerUin)
        val groupUin = pkt.senderUin.ifBlank { pkt.peerUin }
        val senderUin = pkt.senderUin.ifBlank { groupUin }
        val chStr = channel.toString()
        val isCommand = RedPacketPolicy.isCommandChannel(channel)

        // 引擎 1（首选，适配 QQ 9.3.x 如 9.3.95）：直调 QQ 原生未混淆 NetSender 管线
        if (hasNetSender()) {
            return grabViaNetSender(
                uin = uin,
                nick = nick,
                pkt = pkt,
                channel = chStr,
                isCommand = isCommand,
                groupId = groupId,
                groupType = groupType,
                groupUin = groupUin,
                senderUin = senderUin,
                passwordAnswer = passwordAnswer,
                commandMsgReceipt = commandMsgReceipt,
            )
        }

        // 引擎 2（兼容旧版 QQ 9.2.x）：直连 QWalletPbServlet + EncryptProcessor
        val servletCls = resolveQWalletPbServlet()
            ?: return RedPacketPolicy.GrabOutcome.Failed(-12, "未定位到当前 QQ 版本的 QWalletPbServlet")

        // Step 1: 普通/专属红包才走 hb_pre_grap 预抢拿 pre_grap_token；口令红包按 QQ 官方协议直接跳过预抢
        val preToken = if (isCommand) {
            ""
        } else {
            when (
                val preTokenResult = preGrab(
                    rt = rt,
                    servletCls = servletCls,
                    uin = uin,
                    nick = nick,
                    listId = pkt.billNo,
                    authkey = pkt.authkey,
                    channel = chStr,
                    groupId = groupId,
                    groupType = groupType,
                    groupUin = groupUin,
                )
            ) {
                is PreGrabResult.Ok -> preTokenResult.token
                is PreGrabResult.Stop -> return preTokenResult.outcome
            }
        }

        // Step 2: qpay_hb_na_grap 正式拆包并解密结果
        return doGrab(
            rt = rt,
            servletCls = servletCls,
            uin = uin,
            nick = nick,
            listId = pkt.billNo,
            authkey = pkt.authkey,
            channel = chStr,
            isCommand = isCommand,
            groupId = groupId,
            groupType = groupType,
            groupUin = groupUin,
            senderUin = senderUin,
            preGrabToken = preToken,
            answer = passwordAnswer,
            commandMsgReceipt = commandMsgReceipt,
        )
    }

    private fun hasNetSender(): Boolean =
        runCatching {
            loader.loadClass(NET_SENDER_CLASS)
            loader.loadClass(NET_LISTENER_CLASS)
            true
        }.getOrDefault(false)

    private fun grabViaNetSender(
        uin: String,
        nick: String,
        pkt: RedPacketPolicy.IncomingPacket,
        channel: String,
        isCommand: Boolean,
        groupId: String,
        groupType: String,
        groupUin: String,
        senderUin: String,
        passwordAnswer: String?,
        commandMsgReceipt: SentTextReceipt?,
    ): RedPacketPolicy.GrabOutcome {
        try {
            // Step 1: 对齐 QQ 9.3.95 官方分流：
            // - 普通/拼手气/专属红包（AbstractHbView）先走 QWalletGatewayServlet TRPC HBPreGrab 拿 pre_grap_token；
            // - 口令红包（CommandHbView -> CommandHbGrabber）**不走 HBPreGrab**，发完口令后直接带 msg_md5/msgRandom/clientSeq 请求 qpay_hb_na_grap！
            var preGrabToken = ""
            if (!isCommand) {
                val gwPre = preGrabViaGateway(
                    listId = pkt.billNo,
                    groupType = RedPacketPolicy.groupTypeForChat(pkt.chatType),
                    groupId = groupId,
                    senderUin = senderUin,
                    authkey = pkt.authkey,
                )
                when (gwPre) {
                    is PreGrabResult.Ok -> preGrabToken = gwPre.token
                    is PreGrabResult.Stop -> return gwPre.outcome
                    null -> {
                        val preMap = LinkedHashMap<String, String>().apply {
                            put("listid", pkt.billNo)
                            put("channel", channel)
                            put("groupid", groupId)
                            put("grouptype", groupType)
                            put("groupuin", groupUin)
                            put("name", nick)
                            put("pay_flag", pkt.payFlag.toString())
                            put("authkey", pkt.authkey)
                            put("uin", uin)
                            put("senderuin", senderUin)
                            put("hb_from", pkt.hbFrom.toString())
                        }
                        val preRes = sendViaNetSender(URL_PRE_GRAB, preMap, uin)
                        if (preRes != null) {
                            val (cbName, preJson) = preRes
                            val preRetCode = preJson.optString("retcode", preJson.optInt("retcode", -1).toString()).toIntOrNull() ?: -1
                            val preState = preJson.optInt("state", -1)
                            preGrabToken = preJson.optString("pre_grap_token", "").trim()
                            if (cbName == "onSuccess" && preRetCode == 0) {
                                val preRecv = preJson.optJSONObject("recv_object")
                                val preFen = preRecv?.optString("amount", "")?.toLongOrNull()
                                    ?: preRecv?.optLong("amount", 0L)
                                    ?: 0L
                                if (preState == 0 && preFen > 0L) {
                                    return RedPacketPolicy.GrabOutcome.Grabbed(preFen, preJson.optString("retmsg", ""))
                                }
                                if (preState in setOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 17)) {
                                    return RedPacketPolicy.parseGrabReplyJson(preJson.toString())
                                }
                            } else if (cbName == "onBlError") {
                                val parsedPre = RedPacketPolicy.parseGrabReplyJson(preJson.toString())
                                if (parsedPre is RedPacketPolicy.GrabOutcome.EmptyOrAlready ||
                                    parsedPre is RedPacketPolicy.GrabOutcome.RiskBlocked
                                ) {
                                    return parsedPre
                                }
                            }
                        }
                    }
                }
            }

            // Step 2: 正式拆包 qpay_hb_na_grap（参数与 QQ 9.3.95 GrapHbActivity.sendGrapHbRequest + CommandHbGrabber 完全一致）
            val cleanAnswer = passwordAnswer?.trim().orEmpty()
            val grabMap = LinkedHashMap<String, String>().apply {
                put("listid", pkt.billNo)
                put("groupid", groupId)
                put("grouptype", groupType)
                put("groupuin", groupUin)
                put("pay_flag", pkt.payFlag.toString())
                put("name", nick)
                if (pkt.subChannel > 0) put("subchannel", pkt.subChannel.toString())
                put("authkey", pkt.authkey)
                put("uin", uin)
                put("senderuin", senderUin)
                put("channel", channel)
                put("agreement", readWalletAgreement(uin))
                put("hb_from", pkt.hbFrom.toString())
                if (preGrabToken.isNotEmpty()) put("pre_grap_token", preGrabToken)
                if (isCommand && cleanAnswer.isNotEmpty()) {
                    put("answer", cleanAnswer)
                    put("msg_md5", RedPacketPolicy.md5HexLower(cleanAnswer))
                    val r = commandMsgReceipt
                    if (r != null && r.msgRandom != 0L) put("msg_id", r.msgRandom.toString())
                    if (r != null && r.clientSeq > 0L) put("msg_seq", r.clientSeq.toString())
                }
            }
            var attempt = 0
            while (true) {
                val grabRes = sendViaNetSender(URL_DO_GRAB, grabMap, uin)
                    ?: return RedPacketPolicy.GrabOutcome.Failed(-34, "拆包请求无响应或超时")
                val (cbName, grabJson) = grabRes
                val retCodeStr = grabJson.optString("retcode", grabJson.optInt("retcode", -1).toString()).trim()
                if (retCodeStr == RedPacketPolicy.ERR_GRAB_RETRY.toString() && attempt < MAX_GRAB_RETRY_ON_BUSY) {
                    attempt++
                    val refuseMs = grabJson.optInt("refuse_time", 500).coerceIn(200, 1_500).toLong()
                    PLog.i(TAG, "⏳ 拆包遇大群并发限流(${RedPacketPolicy.ERR_GRAB_RETRY})，${refuseMs}ms 后第 $attempt 次重试")
                    Thread.sleep(refuseMs)
                    continue
                }
                val outcome = RedPacketPolicy.parseGrabReplyJson(grabJson.toString())
                if (outcome is RedPacketPolicy.GrabOutcome.Grabbed ||
                    outcome is RedPacketPolicy.GrabOutcome.AlreadyGrabbedByMe ||
                    outcome is RedPacketPolicy.GrabOutcome.EmptyOrAlready
                ) {
                    syncBubbleStateInQQ(pkt.billNo, grabJson)
                }
                if (outcome !is RedPacketPolicy.GrabOutcome.Grabbed) {
                    PLog.d(
                        TAG,
                        "NetSender 拆包回调=$cbName retcode=$retCodeStr state=${grabJson.optInt("state", -1)} retmsg=${grabJson.optString("retmsg")}",
                    )
                }
                return outcome
            }
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "NetSender 拆包异常：${cause.javaClass.simpleName}: ${cause.message}")
            return RedPacketPolicy.GrabOutcome.Failed(-39, "拆包异常：${cause.message ?: cause.javaClass.simpleName}")
        }
    }

    /**
     * QQ 9.3.95 原生预抢（对齐 `GrabHbViewModel` / `QWalletGatewayServlet.sendRequest`）：
     * `trpc.qqhb.access.MqqHbTrpc` / `HBPreGrab`，走 `trpc.qpay.gateway.Gateway.SsoSecure` 加密通道拿到 `pre_grap_token`。
     * 返回 null 表示当前 QQ 版本无此 Gateway 类，可回退 `hb_pre_grap.cgi`。
     */
    private fun preGrabViaGateway(
        listId: String,
        groupType: Int,
        groupId: String,
        senderUin: String,
        authkey: String,
    ): PreGrabResult? {
        val gwCls = runCatching { loader.loadClass(GATEWAY_SERVLET_CLASS) }.getOrNull() ?: return null
        val reqCls = runCatching { loader.loadClass(HB_PRE_GRAB_REQ_CLASS) }.getOrNull() ?: return null
        val rspCls = runCatching { loader.loadClass(HB_PRE_GRAB_RSP_CLASS) }.getOrNull() ?: return null
        val sendMethod = gwCls.methods.firstOrNull { m ->
            m.name == "sendRequest" &&
                m.parameterTypes.size == 6 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == String::class.java
        } ?: return null

        return try {
            val gwInst = gwCls.getField("INSTANCE").get(null) ?: return null
            val configCls = sendMethod.parameterTypes[4]
            val callbackCls = sendMethod.parameterTypes[5]

            // 构造 MobileHbCgiPB$HBPreGrabReq（与 GrabHbViewModel.w2 字节级对齐）
            val req = reqCls.getConstructor().newInstance()
            setPbString(req, "listid", listId)
            setPbInt(req, "group_type", groupType)
            setPbString(req, "groupid", groupId)
            setPbString(req, "send_uin", senderUin)
            val authField = reqCls.getField("auth").get(req)
            if (authField != null) {
                val authNew = authField.javaClass.getConstructor().newInstance()
                setPbString(authNew, "authkey", authkey)
                authField.javaClass.methods.firstOrNull { it.name == "set" && it.parameterTypes.size == 1 }
                    ?.invoke(authField, authNew)
            }

            // 构造 GatewayRequestConfig（10 参构造器：SsoSecure + needEncrypt=true + silentMode=true + needLoading=false）
            val configCtor = configCls.constructors.firstOrNull { c ->
                val p = c.parameterTypes
                p.size == 10 &&
                    p[0] == String::class.java &&
                    p[1] == Boolean::class.javaPrimitiveType &&
                    p[3] == Boolean::class.javaPrimitiveType &&
                    p[4] == Boolean::class.javaPrimitiveType
            } ?: return null
            val config = configCtor.newInstance(
                GATEWAY_SSO_SECURE_CMD,
                true,   // needEncrypt
                null,   // supportEncryptList
                true,   // silentMode（后台静默，不弹任何 UI/Toast）
                false,  // needLoading
                true,   // enableReport
                false,  // callbackOnMainThread
                null,   // transInfo
                null,   // bizHandleErrCodeList
                null,   // bizHandleErrUriList
            )

            val latch = CountDownLatch(1)
            val rspRef = AtomicReference<Any?>(null)
            val failRef = AtomicReference<Pair<Int, String>?>(null)
            val callback = Proxy.newProxyInstance(loader, arrayOf(callbackCls), InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onSuccess" -> {
                        rspRef.compareAndSet(null, args?.firstOrNull())
                        latch.countDown()
                        null
                    }
                    "onFail" -> {
                        val code = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                        val msg = args?.getOrNull(1)?.toString().orEmpty()
                        failRef.compareAndSet(null, code to msg)
                        latch.countDown()
                        null
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "AutoqqpetRedPacketPreGrabCb"
                    else -> defaultReturnValue(method.returnType)
                }
            })

            val targetRsp = rspCls.getConstructor().newInstance()
            sendMethod.invoke(gwInst, TRPC_HB_SERVICE, TRPC_HB_PRE_GRAB_METHOD, req, targetRsp, config, callback)
            if (!latch.await(SSO_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-24, "HBPreGrab 预抢超时"))
            }
            failRef.get()?.let { (code, msg) ->
                PLog.w(TAG, "HBPreGrab 失败：code=$code msg=$msg")
                val outcome = RedPacketPolicy.parseGrabReplyJson(
                    JSONObject().put("retcode", code).put("retmsg", msg).toString(),
                )
                return PreGrabResult.Stop(outcome)
            }
            val rsp = rspRef.get()
                ?: return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-25, "HBPreGrab 回包为空"))
            val state = getPbInt(rsp, "state", -1)
            val token = getPbString(rsp, "pre_grap_token").trim()
            PLog.i(TAG, "🧧 HBPreGrab 完成：state=$state tokenLen=${token.length}")
            when {
                state == 1 || state == 10 -> {
                    syncBubbleStateFromTerminalState(listId, state)
                    PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.AlreadyGrabbedByMe(state, "本人已领过该红包"))
                }
                state == 2 -> {
                    syncBubbleStateFromTerminalState(listId, state)
                    PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.EmptyOrAlready(state, "来晚一步，红包已被领完"))
                }
                state in setOf(3, 4, 6, 8, 9, 11, 12, 13, 14, 15, 17) -> {
                    if (state in setOf(3, 4, 9, 14)) syncBubbleStateFromTerminalState(listId, state)
                    PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.EmptyOrAlready(state, "红包已过期、已领完或不可领取"))
                }
                state == 5 -> PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.RiskBlocked(state, "领取达到限制"))
                state == 7 -> PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.RiskBlocked(state, "需要先在 QQ 钱包同意红包协议"))
                token.isNotEmpty() -> PreGrabResult.Ok(token)
                else -> PreGrabResult.Ok("")
            }
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "HBPreGrab 异常：${cause.javaClass.simpleName}: ${cause.message}")
            PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-29, "HBPreGrab 异常：${cause.message ?: cause.javaClass.simpleName}"))
        }
    }

    private fun sendViaNetSender(url: String, params: Map<String, String>, uin: String): Pair<String, JSONObject>? {
        val netSenderCls = loader.loadClass(NET_SENDER_CLASS)
        val listenerCls = loader.loadClass(NET_LISTENER_CLASS)
        val withMethod = netSenderCls.getMethod("with", Context::class.java, String::class.java, Map::class.java, String::class.java)
        val api = withMethod.invoke(null, context, url, params, uin) ?: return null
        val apiCls = api.javaClass
        runCatching { apiCls.getMethod("comeFrom", String::class.java).invoke(api, "2") }
        runCatching { apiCls.getMethod("encrypt", Boolean::class.javaPrimitiveType).invoke(api, true) }
        runCatching { apiCls.getMethod("tokenID", String::class.java).invoke(api, "") }

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Pair<String, JSONObject>?>(null)
        val listener = Proxy.newProxyInstance(loader, arrayOf(listenerCls), InvocationHandler { proxy, method, args ->
            when (method.name) {
                "onSuccess", "onBlError", "onError" -> {
                    val json = args?.getOrNull(1) as? JSONObject ?: JSONObject()
                    resultRef.compareAndSet(null, method.name to json)
                    latch.countDown()
                    null
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "AutoqqpetRedPacketNetListener"
                else -> null
            }
        })
        apiCls.getMethod("request", listenerCls).invoke(api, listener)
        if (!latch.await(SSO_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null
        return resultRef.get()
    }

    private fun readWalletAgreement(uin: String): String {
        val agreed = runCatching {
            val utilCls = loader.loadClass(TENPAY_UTIL_CLASS)
            val m = utilCls.getMethod("getShareBoolean", Context::class.java, String::class.java, String::class.java)
            (m.invoke(null, context, "qb_tenpay_hb_$uin", "agree_wallet_contrace") as? Boolean) == true
        }.getOrElse {
            runCatching {
                context.getSharedPreferences("qb_tenpay_hb_$uin", Context.MODE_PRIVATE)
                    .getBoolean("agree_wallet_contrace", false)
            }.getOrDefault(false)
        }
        return if (agreed) "1" else "0"
    }

    /**
     * 查询 QQ 9.3.95 本地 `QWalletDBManager`（`hb_state_table`），判断该红包是否已被本人在 QQ 内手动处理/领过。
     * 对齐 `UnclaimedDialogFragment.java:187-194`，防止一键补领重复请求自己早领过的群包或污染「未抢到」统计。
     */
    fun isLocallyHandledInQQ(billNo: String, selfUin: String = currentAccountUin().orEmpty()): Boolean {
        if (billNo.isBlank() || selfUin.isBlank()) return false
        return runCatching {
            val dbCls = loader.loadClass(QWALLET_DB_MANAGER_CLASS)
            val inst = dbCls.getField("a").get(null) ?: return false
            val queryMethod = runCatching {
                dbCls.getMethod("n", String::class.java, String::class.java)
            }.getOrNull() ?: dbCls.methods.firstOrNull { m ->
                m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[1] == String::class.java &&
                    m.returnType != Void.TYPE &&
                    m.returnType != String::class.java &&
                    m.returnType.name.startsWith("com.tencent.qqnt.qwallet.db.")
            } ?: return false
            val entity = queryMethod.invoke(inst, billNo, selfUin) ?: return false
            val text = runCatching {
                entity.javaClass.getMethod("e").invoke(entity)?.toString().orEmpty()
            }.getOrElse {
                entity.javaClass.methods.firstOrNull { m ->
                    m.parameterTypes.isEmpty() && m.returnType == String::class.java && m.name != "toString" &&
                        runCatching {
                            val v = m.invoke(entity)?.toString().orEmpty()
                            v.isNotBlank() && v != billNo && v != selfUin
                        }.getOrDefault(false)
                }?.invoke(entity)?.toString().orEmpty()
            }
            text.isNotBlank()
        }.getOrDefault(false)
    }

    /**
     * 拆包完成或预抢命中终态后，调用 QQ 9.3.95 原生 `HongBaoStateHelper.extractFromHbData(grabJson)`
     * 写入本地 `QWalletDBManager` 并通知聊天页气泡实时变灰（零 Hook、完全非致命）。
     */
    private fun syncBubbleStateInQQ(listId: String, grabJson: JSONObject) {
        if (listId.isBlank()) return
        runCatching {
            val helperCls = loader.loadClass(HONGBAO_STATE_HELPER_CLASS)
            val m = helperCls.getMethod("extractFromHbData", JSONObject::class.java)
            val payload = JSONObject(grabJson.toString())
            val sendObj = payload.optJSONObject("send_object") ?: JSONObject().also { payload.put("send_object", it) }
            if (sendObj.optString("listid").isBlank() && sendObj.optString("send_listid").isBlank()) {
                sendObj.put("listid", listId)
            }
            m.invoke(null, payload)
        }.onFailure {
            PLog.d(TAG, "同步 QQ 本地气泡状态跳过：${it.cause?.message ?: it.message}")
        }
    }

    private fun syncBubbleStateFromTerminalState(listId: String, state: Int) {
        val fakeJson = JSONObject()
            .put("state", state)
            .put("send_object", JSONObject().put("listid", listId))
        syncBubbleStateInQQ(listId, fakeJson)
    }

    /** 解析 `qqwalletaio_body_resv`（field 3 = uint32_subchannel, field 7 = uint32_pay_flag）。 */
    private fun parseBodyReserve(bytes: ByteArray?): Pair<Int, Int> {
        if (bytes == null || bytes.isEmpty()) return 0 to 0
        return runCatching {
            val msg = ProtoBuf.parseMessage(bytes)
            val payFlag = ProtoBuf.firstVarint(msg, 7, 0L).toInt().coerceAtLeast(0)
            val subChannel = ProtoBuf.firstVarint(msg, 3, 0L).toInt().coerceAtLeast(0)
            payFlag to subChannel
        }.getOrDefault(0 to 0)
    }

    /** 解析 `qqwalletaio_elem_resv`（field 10 = uint32_hb_from）。 */
    private fun parseElemReserveHbFrom(bytes: ByteArray?): Int {
        if (bytes == null || bytes.isEmpty()) return 0
        return runCatching {
            val msg = ProtoBuf.parseMessage(bytes)
            ProtoBuf.firstVarint(msg, 10, 0L).toInt().coerceAtLeast(0)
        }.getOrDefault(0)
    }

    private fun getPbBytesRaw(target: Any, field: String): ByteArray? = runCatching {
        val f = target.javaClass.getField(field).get(target) ?: return null
        val bs = f.javaClass.getMethod("get").invoke(f) ?: return null
        bs.javaClass.getMethod("toByteArray").invoke(bs) as? ByteArray
    }.getOrNull()

    private sealed interface PreGrabResult {
        data class Ok(val token: String) : PreGrabResult
        data class Stop(val outcome: RedPacketPolicy.GrabOutcome) : PreGrabResult
    }

    private fun preGrab(
        rt: Any,
        servletCls: Class<*>,
        uin: String,
        nick: String,
        listId: String,
        authkey: String,
        channel: String,
        groupId: String,
        groupType: String,
        groupUin: String,
    ): PreGrabResult {
        return try {
            val randomInt = Random.nextInt(0, 16)
            val params = LinkedHashMap<String, String>().apply {
                put("listid", listId)
                put("channel", channel)
                put("groupid", groupId)
                put("grouptype", groupType)
                put("groupuin", groupUin)
                put("name", nick)
                put("pay_flag", "0")
                put("authkey", authkey)
                put("uin", uin)
                put("trans_seq", randomInt.toString())
                put("hb_from", "0")
            }
            val psKey = fetchPskey(rt, "tenpay.com")
                ?: return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-20, "获取 tenpay.com pskey 失败"))
            val hexGuid = fetchHexGuid()
                ?: return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-21, "获取 QWallet hexGuid 失败"))

            val encryptReqCls = loader.loadClass(ENCRYPT_REQUEST_CLASS)
            val encryptReq = encryptReqCls.getConstructor(Context::class.java).newInstance(context)
            val encMethod = encryptReqCls.methods.firstOrNull { it.name == "encypt" && it.parameterTypes.size == 6 }
                ?: return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-22, "未找到 EncryptRequest.encypt"))
            val encBean = encMethod.invoke(
                encryptReq,
                uin,
                "hb_pre_grapver=2.0&chv=3",
                randomInt,
                encodeFormMap(params),
                psKey,
                hexGuid,
            ) ?: return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-23, "预抢加密返回空"))
            val encText = readStrFieldOrGetter(encBean, "encText", "getEncText")

            val reqCls = loader.loadClass(QQHB_REQUEST_CLASS)
            val req = reqCls.getConstructor().newInstance()
            setPbString(req, "cgiName", CGI_PRE_GRAB)
            setPbString(req, "reqText", encText)
            setPbString(req, "random", randomInt.toString())
            setPbInt(req, "enType", 0)
            val payload = prependLength4(reqCls.getMethod("toByteArray").invoke(req) as ByteArray)

            val rspBytes = sendSsoPacket(rt, servletCls, payload)
                ?: return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-24, "预抢 SSO 无响应或超时"))

            val replyCls = loader.loadClass(QQHB_REPLY_CLASS)
            val reply = replyCls.getConstructor().newInstance()
            replyCls.getMethod("mergeFrom", ByteArray::class.java).invoke(reply, rspBytes)
            val rspText = getPbString(reply, "rspText")
            if (rspText.isEmpty()) {
                val outerCode = getPbString(reply, "retCode").toIntOrNull() ?: -25
                val outerMsg = getPbString(reply, "retMsg")
                return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(outerCode, outerMsg.ifBlank { "预抢返回空内容" }))
            }
            val decMethod = encryptReqCls.methods.firstOrNull { it.name == "decypt" && it.parameterTypes.size == 4 }
                ?: return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-26, "未找到 EncryptRequest.decypt"))
            val decBean = decMethod.invoke(encryptReq, uin, CGI_PRE_GRAB, randomInt, rspText)
            val decrypted = decBean?.let { readStrFieldOrGetter(it, "decryptStr", "getDecryptStr") }.orEmpty()
            if (decrypted.isEmpty()) {
                return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-27, "预抢解密为空"))
            }
            val json = JSONObject(decrypted)
            val retCode = json.optString("retcode", json.optInt("retcode", -1).toString()).toIntOrNull() ?: -1
            val retMsg = json.optString("retmsg", "").trim()
            if (retCode != 0) {
                return PreGrabResult.Stop(RedPacketPolicy.parseGrabReplyJson(decrypted))
            }
            val token = json.optString("pre_grap_token", "").trim()
            if (token.isEmpty()) {
                return PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.EmptyOrAlready(retCode, retMsg.ifBlank { "预抢未返回 token（可能已被领完）" }))
            }
            PreGrabResult.Ok(token)
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "预抢异常：${cause.javaClass.simpleName}: ${cause.message}")
            PreGrabResult.Stop(RedPacketPolicy.GrabOutcome.Failed(-29, "预抢异常：${cause.message ?: cause.javaClass.simpleName}"))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun doGrab(
        rt: Any,
        servletCls: Class<*>,
        uin: String,
        nick: String,
        listId: String,
        authkey: String,
        channel: String,
        isCommand: Boolean,
        groupId: String,
        groupType: String,
        groupUin: String,
        senderUin: String,
        preGrabToken: String,
        answer: String?,
        commandMsgReceipt: SentTextReceipt? = null,
    ): RedPacketPolicy.GrabOutcome {
        return try {
            val cleanAnswer = answer?.trim().orEmpty()
            val reqMap = LinkedHashMap<String, String?>().apply {
                put("subchannel", null)
                put("authkey", authkey)
                put("hb_from", "0")
                put("agreement", readWalletAgreement(uin))
                put("pay_flag", "0")
                put("groupid", groupId)
                put("channel", channel)
                put("pre_grap_token", preGrabToken.takeIf { it.isNotEmpty() })
                put("senderuin", senderUin)
                put("listid", listId)
                put("grouptype", groupType)
                put("sub_guild_id", null)
                put("answer", if (isCommand && cleanAnswer.isNotEmpty()) cleanAnswer else null)
                put("groupuin", groupUin)
                put("tinyid", null)
                put("guild_id", null)
                put("name", nick)
                put("uin", uin)
                put("msg_md5", if (isCommand && cleanAnswer.isNotEmpty()) RedPacketPolicy.md5HexLower(cleanAnswer) else null)
                put("msg_seq", if (isCommand) commandMsgReceipt?.clientSeq?.takeIf { it > 0L }?.toString() else null)
                put("msg_id", if (isCommand) commandMsgReceipt?.msgRandom?.takeIf { it != 0L }?.toString() else null)
            }

            val psKeyProcCls = loader.loadClass(PSKEY_PROCESSOR_CLASS)
            val sessionKeyCls = loader.loadClass(SESSION_KEY_CLASS)
            val encProcCls = loader.loadClass(ENCRYPT_PROCESSOR_CLASS)

            val psKeyProc = psKeyProcCls.getConstructor().newInstance()
            val psKeyVal = psKeyProcCls.methods.firstOrNull { it.name == "getPsKey" && it.parameterTypes.size == 1 }
                ?.invoke(psKeyProc, URL_DO_GRAB)
            val sessionKeyCtor = sessionKeyCls.constructors.firstOrNull { it.parameterTypes.size == 3 }
                ?: return RedPacketPolicy.GrabOutcome.Failed(-30, "未找到 SessionKey 构造器")
            val sessionKey = sessionKeyCtor.newInstance(CGI_DO_GRAB, psKeyVal, uin)

            val encProc = encProcCls.getConstructor().newInstance()
            val procEncMethod = encProcCls.methods.firstOrNull { it.name == "processEncrypt" && it.parameterTypes.size == 6 }
                ?: return RedPacketPolicy.GrabOutcome.Failed(-31, "未找到 EncryptProcessor.processEncrypt")
            val procEncResult = procEncMethod.invoke(encProc, URL_DO_GRAB, sessionKey, reqMap, true, true, null)
                ?: return RedPacketPolicy.GrabOutcome.Failed(-32, "拆包加密结果为空")
            val bodyData = readAnyFieldOrGetter(procEncResult, "bodyData", "getBodyData") as? Map<*, *>
                ?: return RedPacketPolicy.GrabOutcome.Failed(-33, "拆包加密 bodyData 为空")

            val formBytes = encodeFormMap(bodyData).toByteArray(Charsets.UTF_8)
            val bsCls = loader.loadClass(BYTE_STRING_MICRO_CLASS)
            val byteString = runCatching { bsCls.getMethod("copyFrom", ByteArray::class.java).invoke(null, formBytes) }.getOrNull()
                ?: bsCls.getConstructor(ByteArray::class.java).newInstance(formBytes)

            val reqCls = loader.loadClass(QQHB_REQUEST_CLASS)
            val req = reqCls.getConstructor().newInstance()
            setPbString(req, "cgiName", CGI_DO_GRAB)
            val reqBodyField = reqCls.getField("reqBody").get(req)
            reqBodyField.javaClass.getMethod("set", bsCls).invoke(reqBodyField, byteString)
            val payload = prependLength4(reqCls.getMethod("toByteArray").invoke(req) as ByteArray)

            val rspBytes = sendSsoPacket(rt, servletCls, payload)
                ?: return RedPacketPolicy.GrabOutcome.Failed(-34, "拆包 SSO 无响应或超时")

            val replyCls = loader.loadClass(QQHB_REPLY_CLASS)
            val reply = replyCls.getConstructor().newInstance()
            replyCls.getMethod("mergeFrom", ByteArray::class.java).invoke(reply, rspBytes)

            val outerRetCode = getPbString(reply, "retCode")
            val outerRetMsg = getPbString(reply, "retMsg")
            val rspBodyStr = getPbBytesUtf8(reply, "rspBody")

            // 优先使用 QQ 原生 EncryptProcessor.processDecrypt 解密真实 JSON 验收金额
            val decryptedJson = if (rspBodyStr.isNotEmpty()) {
                runCatching {
                    val encResultObj = readAnyFieldOrGetter(procEncResult, "encryptResult", "getEncryptResult")
                    val procDecMethod = encProcCls.methods.firstOrNull { it.name == "processDecrypt" && it.parameterTypes.size == 6 }
                    val decRes = procDecMethod?.invoke(encProc, true, true, sessionKey, encResultObj, null, rspBodyStr)
                    decRes?.let { readStrFieldOrGetter(it, "decodedPlain", "getDecodedPlain") }.orEmpty()
                }.getOrDefault("")
            } else ""

            if (decryptedJson.isNotEmpty()) {
                RedPacketPolicy.parseGrabReplyJson(decryptedJson)
            } else if (outerRetCode == "0") {
                // 仅当解密不可用但外层返回 0 时作为保守失败，避免在已被领完时误发感谢文案
                RedPacketPolicy.GrabOutcome.Failed(0, outerRetMsg.ifBlank { "拆包已回包但未解密出金额明细" })
            } else {
                RedPacketPolicy.GrabOutcome.Failed(outerRetCode.toIntOrNull() ?: -35, outerRetMsg.ifBlank { "retCode=$outerRetCode" })
            }
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "正式拆包异常：${cause.javaClass.simpleName}: ${cause.message}")
            RedPacketPolicy.GrabOutcome.Failed(-39, "拆包异常：${cause.message ?: cause.javaClass.simpleName}")
        }
    }

    private fun sendSsoPacket(rt: Any, servletCls: Class<*>, data: ByteArray): ByteArray? {
        val newIntentCls = loader.loadClass(NEW_INTENT_CLASS)
        val observerCls = loader.loadClass(BUSINESS_OBSERVER_CLASS)
        val intent = newIntentCls.getConstructor(Context::class.java, Class::class.java)
            .newInstance(context, servletCls) as Intent
        intent.putExtra("cmd", SSO_CMD_HB_PROXY)
        intent.putExtra("data", data)
        intent.putExtra("timeout", SSO_TIMEOUT_MS)

        val latch = CountDownLatch(1)
        val rspRef = AtomicReference<ByteArray?>()
        val observer = Proxy.newProxyInstance(loader, arrayOf(observerCls), InvocationHandler { _, method, args ->
            if (method.name == "onReceive") {
                val bundle = args?.getOrNull(2) as? Bundle
                val bytes = bundle?.getByteArray("rsp_bytes")
                    ?: bundle?.getByteArray("data")
                rspRef.compareAndSet(null, bytes)
                latch.countDown()
            }
            null
        })
        newIntentCls.getMethod("setObserver", observerCls).invoke(intent, observer)
        val startServlet = findMethod(rt.javaClass, "startServlet", newIntentCls)
            ?: rt.javaClass.methods.firstOrNull { it.name == "startServlet" && it.parameterTypes.size == 1 }
            ?: return null
        startServlet.invoke(rt, intent)
        if (!latch.await(SSO_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null
        return rspRef.get()
    }

    /**
     * 跨 QQ 版本动态反查 `QWalletPbServlet`（继承 `mqq.app.MSFServlet`）：
     * 从未混淆的 `HbProxyNetClient$sendRequest$ssoCallback$1` / `GrabHbViewModel$b$b` 所实现的回调接口取出同包名，
     * 在该包内扫描 `MSFServlet` 子类，彻底摆脱硬编码 `pl2.p`/`nt2.q`/`fy2.q` 导致的升级失效问题。
     */
    internal fun resolveQWalletPbServlet(): Class<*>? {
        cachedServletClass?.let { return it }
        if (servletLookupFailed) return null
        val msfServletCls = runCatching { loader.loadClass(MSF_SERVLET_CLASS) }.getOrNull() ?: return null

        // QQ 9.3.x 起 QWalletPbServlet 未混淆，优先直连命中
        runCatching { loader.loadClass(DIRECT_QWALLET_PB_SERVLET) }.getOrNull()?.let { direct ->
            if (msfServletCls.isAssignableFrom(direct) && direct != msfServletCls) {
                cachedServletClass = direct
                PLog.i(TAG, "🧧 直连命中 QWalletPbServlet：${direct.name}")
                return direct
            }
        }

        val candidatePackages = LinkedHashSet<String>()
        for (anchor in listOf(
            "com.tenpay.sdk.net.cgi.sso.client.HbProxyNetClient\$doSend\$ssoCallback\$1",
            "com.tenpay.sdk.net.sso.HbProxyNetClient\$sendRequest\$ssoCallback\$1",
            "com.tencent.qqnt.qwallet.aio.hb.GrabHbViewModel\$b\$b",
            "com.tencent.mobileqq.qwallet.hb.aio.impl.pregrab.QWalletPreGrabControllerV2\$preGrabHb\$1",
        )) {
            runCatching {
                val cls = loader.loadClass(anchor)
                cls.interfaces.forEach { iface ->
                    val pkg = iface.name.substringBeforeLast('.', "")
                    if (pkg.isNotEmpty() && !pkg.startsWith("kotlin.") && !pkg.startsWith("java.")) {
                        candidatePackages += pkg
                    }
                }
            }
        }
        candidatePackages += "com.tencent.mobileqq.qwallet.servlet"
        candidatePackages += "com.tencent.mobileqq.qwallet.e"

        val suffixes = listOf("q", "p", "r", "s", "o", "n", "t", "u", "m", "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "v", "w", "x", "y", "z")
        for (pkg in candidatePackages) {
            for (s in suffixes) {
                val cls = runCatching { loader.loadClass("$pkg.$s") }.getOrNull() ?: continue
                if (msfServletCls.isAssignableFrom(cls) && cls != msfServletCls) {
                    cachedServletClass = cls
                    PLog.i(TAG, "🧧 动态定位 QWalletPbServlet 成功：${cls.name}")
                    return cls
                }
            }
        }
        servletLookupFailed = true
        PLog.w(TAG, "🧧 未能动态定位 QWalletPbServlet（扫描包：$candidatePackages）")
        return null
    }

    // ———————————————— 零 Hook 文本消息发送（口令 + 感谢文案） ————————————————

    /** 向群聊或好友私聊发送一条纯文本消息（用于感谢文案等无需消息回执的场景）。 */
    fun sendText(chatType: Int, peerUid: String, peerUin: String, text: String): Boolean =
        sendTextInternal(chatType, peerUid, peerUin, text, captureReceipt = false).ok

    /**
     * 发送文字口令并返回真实 QQNT 消息回执（`msgRandom` / `clientSeq`），供口令红包拆包与 QQ 官方 `CommandHbGrabber` 对齐。
     * 先监听实时 `onAddSendMsg`/`onMsgInfoListUpdate` 内存捕获，未命中时再调用 `getMsgs` 回查本会话刚发出的同文本消息。
     */
    fun sendTextWithReceipt(chatType: Int, peerUid: String, peerUin: String, text: String): SentTextReceipt =
        sendTextInternal(chatType, peerUid, peerUin, text, captureReceipt = true)

    private fun receiptKey(chatType: Int, peerKey: String, body: String): String =
        "$chatType|${peerKey.trim()}|${body.trim()}"

    private fun captureSelfSentText(record: Any) {
        runCatching {
            val sendType = readIntFieldOrGetter(record, "sendType", "getSendType")
            val selfUin = currentAccountUin().orEmpty()
            val senderUinLong = readLongFieldOrGetter(record, "senderUin", "getSenderUin")
            val isSelf = sendType == 1 || sendType == 2 || sendType == 4 ||
                (selfUin.isNotEmpty() && senderUinLong > 0L && senderUinLong.toString() == selfUin)
            if (!isSelf) return
            val body = extractPlainTextFromRecord(record)
            if (body.isEmpty()) return
            val chatType = readIntFieldOrGetter(record, "chatType", "getChatType")
            val peerUid = readStrFieldOrGetter(record, "peerUid", "getPeerUid").trim()
            val peerUinLong = readLongFieldOrGetter(record, "peerUin", "getPeerUin")
            val peerUin = if (peerUinLong > 0L) peerUinLong.toString() else ""
            val receipt = SentTextReceipt(
                ok = true,
                msgId = readLongFieldOrGetter(record, "msgId", "getMsgId"),
                msgRandom = readLongFieldOrGetter(record, "msgRandom", "getMsgRandom"),
                clientSeq = readLongFieldOrGetter(record, "clientSeq", "getClientSeq"),
                msgSeq = readLongFieldOrGetter(record, "msgSeq", "getMsgSeq"),
                atMs = System.currentTimeMillis(),
            )
            if (receipt.msgRandom == 0L && receipt.clientSeq <= 0L && receipt.msgId <= 0L) return
            if (recentSentReceipts.size > 64) {
                val cutoff = System.currentTimeMillis() - 60_000L
                recentSentReceipts.entries.removeIf { it.value.atMs < cutoff }
            }
            if (peerUid.isNotEmpty()) recentSentReceipts[receiptKey(chatType, peerUid, body)] = receipt
            if (peerUin.isNotEmpty()) recentSentReceipts[receiptKey(chatType, peerUin, body)] = receipt
        }
    }

    private fun extractPlainTextFromRecord(record: Any): String {
        val elements = readAnyFieldOrGetter(record, "elements", "getElements") as? Iterable<*> ?: return ""
        val sb = StringBuilder()
        for (el in elements) {
            if (el == null) continue
            val textEl = readAnyFieldOrGetter(el, "textElement", "getTextElement") ?: continue
            val part = readStrFieldOrGetter(textEl, "content", "getContent")
            if (part.isNotEmpty()) sb.append(part)
        }
        return sb.toString().trim()
    }

    private fun sendTextInternal(
        chatType: Int,
        peerUid: String,
        peerUin: String,
        text: String,
        captureReceipt: Boolean,
    ): SentTextReceipt {
        val body = text.trim()
        if (body.isEmpty()) return SentTextReceipt(ok = false)
        return try {
            val cleanPeerUin = RedPacketPolicy.normalizeId(peerUin)
            val effectivePeerUid = when (chatType) {
                RedPacketPolicy.CHAT_TYPE_GROUP -> cleanPeerUin.ifBlank { peerUid }
                RedPacketPolicy.CHAT_TYPE_C2C -> if (peerUid.startsWith("u_")) peerUid else resolveUidFromUin(cleanPeerUin).ifBlank { peerUid }
                else -> peerUid
            }
            if (effectivePeerUid.isBlank()) return SentTextReceipt(ok = false)

            val beforeMs = System.currentTimeMillis()
            val beforeSec = beforeMs / 1000L - 5L
            val kUid = receiptKey(chatType, effectivePeerUid, body)
            val kUin = cleanPeerUin.takeIf { it.isNotEmpty() }?.let { receiptKey(chatType, it, body) }
            if (captureReceipt) {
                recentSentReceipts.remove(kUid)
                if (kUin != null) recentSentReceipts.remove(kUin)
            }

            val msgService = qRouteApi(MSG_SERVICE_CLASS) ?: return SentTextReceipt(ok = false)
            val contactCls = loader.loadClass(CONTACT_CLASS)
            val contact = contactCls.getConstructor(Int::class.javaPrimitiveType, String::class.java, String::class.java)
                .newInstance(chatType, effectivePeerUid, "")

            val textElemCls = loader.loadClass(TEXT_ELEM_CLASS)
            val textElem = textElemCls.getConstructor().newInstance()
            runCatching { textElemCls.getField("content").set(textElem, body) }
                .onFailure {
                    textElemCls.methods.firstOrNull { it.name == "setContent" && it.parameterTypes.size == 1 }
                        ?.invoke(textElem, body)
                }

            val msgElemCls = loader.loadClass(MSG_ELEM_CLASS)
            val msgConstCls = runCatching { loader.loadClass(MSG_CONSTANT_CLASS) }.getOrNull()
            val elemTypeText = runCatching { msgConstCls?.getField("KELEMTYPETEXT")?.getInt(null) ?: 1 }.getOrDefault(1)
            val msgElem = msgElemCls.getConstructor().newInstance()
            msgElemCls.getField("elementType").setInt(msgElem, elemTypeText)
            msgElemCls.getField("textElement").set(msgElem, textElem)

            val elements = ArrayList<Any>(1).apply { add(msgElem) }
            val cbCls = loader.loadClass(OPERATE_CB_CLASS)
            val latch = CountDownLatch(1)
            val codeRef = AtomicInteger(Int.MIN_VALUE)
            val cb = Proxy.newProxyInstance(loader, arrayOf(cbCls), InvocationHandler { _, method, args ->
                if (method.name == "onResult") {
                    val code = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                    codeRef.compareAndSet(Int.MIN_VALUE, code)
                    latch.countDown()
                }
                null
            })
            val sendMethod = msgService.javaClass.getMethod("sendMsg", contactCls, ArrayList::class.java, cbCls)
            sendMethod.invoke(msgService, contact, elements, cb)
            if (!latch.await(SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS) || codeRef.get() != 0) {
                return SentTextReceipt(ok = false)
            }
            if (!captureReceipt) return SentTextReceipt(ok = true)

            // 捕获口令消息真实 msgRandom / clientSeq：优先从实时监听缓存等待至多 420ms，未命中则用 getMsgs 补查
            var found: SentTextReceipt? = null
            val deadline = System.currentTimeMillis() + 420L
            while (System.currentTimeMillis() < deadline) {
                val cand = recentSentReceipts[kUid] ?: kUin?.let { recentSentReceipts[it] }
                if (cand != null && cand.atMs >= beforeMs - 500L && cand.hasCommandFields) {
                    found = cand
                    break
                }
                Thread.sleep(60L)
            }
            if (found == null || !found.hasCommandFields) {
                found = queryRecentSentTextReceipt(contact, body, beforeSec)
                    ?: run {
                        Thread.sleep(260L)
                        queryRecentSentTextReceipt(contact, body, beforeSec)
                    }
                    ?: recentSentReceipts[kUid]
                    ?: kUin?.let { recentSentReceipts[it] }
            }
            if (found != null) {
                PLog.i(TAG, "🧧 捕获口令消息回执：msgRandom=${found.msgRandom} clientSeq=${found.clientSeq}")
                found.copy(ok = true)
            } else {
                PLog.w(TAG, "🧧 口令已发送但未捕获到 msgRandom/clientSeq，将仍尝试拆包")
                SentTextReceipt(ok = true)
            }
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "发送文本消息异常（chatType=$chatType peer=$peerUin）：${cause.javaClass.simpleName}: ${cause.message}")
            SentTextReceipt(ok = false)
        }
    }

    private fun queryRecentSentTextReceipt(contact: Any, body: String, minMsgTimeSec: Long): SentTextReceipt? = runCatching {
        val msgSvc = kernelMsgService() ?: return null
        val cbCls = loader.loadClass(MSG_OPERATE_CB_CLASS)
        val getMsgsMethod = msgSvc.javaClass.methods.firstOrNull { m ->
            m.name == "getMsgs" &&
                m.parameterTypes.size == 5 &&
                m.parameterTypes[0].isAssignableFrom(contact.javaClass) &&
                (m.parameterTypes[1] == Long::class.javaPrimitiveType || m.parameterTypes[1] == Long::class.javaObjectType) &&
                (m.parameterTypes[2] == Int::class.javaPrimitiveType || m.parameterTypes[2] == Int::class.javaObjectType) &&
                (m.parameterTypes[3] == Boolean::class.javaPrimitiveType || m.parameterTypes[3] == Boolean::class.javaObjectType) &&
                m.parameterTypes[4].isAssignableFrom(cbCls)
        } ?: return null

        val latch = CountDownLatch(1)
        val recordsRef = AtomicReference<List<*>>(emptyList<Any>())
        val cb = Proxy.newProxyInstance(loader, arrayOf(cbCls), InvocationHandler { proxy, method, args ->
            when (method.name) {
                "onResult" -> {
                    val list = args?.getOrNull(2) as? List<*>
                    if (list != null) recordsRef.set(list)
                    latch.countDown()
                    null
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "AutoqqpetSentTextQueryCb"
                else -> defaultReturnValue(method.returnType)
            }
        })
        getMsgsMethod.invoke(msgSvc, contact, 0L, 10, true, cb)
        if (!latch.await(4_000L, TimeUnit.MILLISECONDS)) return null

        val selfUin = currentAccountUin().orEmpty()
        var best: SentTextReceipt? = null
        var bestTime = -1L
        for (rec in recordsRef.get()) {
            if (rec == null) continue
            val sendType = readIntFieldOrGetter(rec, "sendType", "getSendType")
            val senderUinLong = readLongFieldOrGetter(rec, "senderUin", "getSenderUin")
            val isSelf = sendType == 1 || sendType == 2 || sendType == 4 ||
                (selfUin.isNotEmpty() && senderUinLong > 0L && senderUinLong.toString() == selfUin)
            if (!isSelf) continue
            if (extractPlainTextFromRecord(rec) != body) continue
            val msgTime = readLongFieldOrGetter(rec, "msgTime", "getMsgTime")
            if (msgTime > 0L && msgTime < minMsgTimeSec) continue
            val cand = SentTextReceipt(
                ok = true,
                msgId = readLongFieldOrGetter(rec, "msgId", "getMsgId"),
                msgRandom = readLongFieldOrGetter(rec, "msgRandom", "getMsgRandom"),
                clientSeq = readLongFieldOrGetter(rec, "clientSeq", "getClientSeq"),
                msgSeq = readLongFieldOrGetter(rec, "msgSeq", "getMsgSeq"),
            )
            if (msgTime >= bestTime && (best == null || cand.hasCommandFields || !best.hasCommandFields)) {
                bestTime = msgTime
                best = cand
            }
        }
        best
    }.getOrNull()

    // ———————————————— 系统通知（显示领取结果，点击定位原消息） ————————————————

    /**
     * 构造 QQ 9.3.95 原生聊天与原消息定位 Intent（对齐 `BaseUinTypeProcessor.j()`、`NotificationInitTask$qIntentProcessor$1`、
     * `AIOConvertApiImpl.handleAIOIntent` 与 `FirstScreenHelperImpl` 的 `key_navigate_*` 参数）：
     * - 优先通过 `SplashActivity.getAliasIntent(context)` 获取入口（兼容用户自定义 QQ 桌面图标别名）；
     * - 群聊定位使用 `key_navigate_msgseq` + `searched_timeorseq`；
     * - 私聊定位使用 `key_navigate_msgid` + `key_navigate_time` + `searched_timeorseq`。
     */
    fun buildLocateMessageIntent(
        pkt: RedPacketPolicy.IncomingPacket,
        resolvedPeerName: String = pkt.peerName,
    ): Intent? = runCatching {
        val intent = runCatching {
            val splashCls = loader.loadClass(SPLASH_ACTIVITY_CLASS)
            splashCls.getMethod("getAliasIntent", Context::class.java).invoke(null, context) as? Intent
        }.getOrNull()
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent().setClassName(context, SPLASH_ACTIVITY_CLASS)

        val cleanPeerUin = RedPacketPolicy.normalizeId(pkt.peerUin)
        val effectiveUid = when (pkt.chatType) {
            RedPacketPolicy.CHAT_TYPE_GROUP -> cleanPeerUin.ifBlank { pkt.peerUid }
            RedPacketPolicy.CHAT_TYPE_C2C -> {
                val resolved = if (pkt.peerUid.startsWith("u_")) pkt.peerUid else resolveUidFromUin(cleanPeerUin).ifBlank { pkt.peerUid }
                if (cleanPeerUin.isNotEmpty() && resolved.startsWith("u_")) {
                    saveUidByUin(cleanPeerUin, resolved)
                }
                resolved
            }
            else -> pkt.peerUid
        }
        val chatName = resolvedPeerName.trim().ifBlank { cleanPeerUin.ifBlank { effectiveUid } }

        intent.action = ACTION_QQ_MAIN_ACTIVITY
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        intent.putExtra("open_chatfragment", true)
        intent.putExtra("open_chatfragment_withanim", true)
        intent.putExtra("key_notification_click_action", true)
        intent.putExtra("entrance", 6)
        intent.putExtra("key_chat_type", pkt.chatType)
        if (effectiveUid.isNotEmpty()) intent.putExtra("key_peerId", effectiveUid)
        cleanPeerUin.toLongOrNull()?.takeIf { it > 0L }?.let { intent.putExtra("key_peerUin", it) }
        intent.putExtra("key_chat_name", chatName)
        if (cleanPeerUin.isNotEmpty()) intent.putExtra("uin", cleanPeerUin)
        intent.putExtra("uintype", if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) 1 else 0)
        intent.putExtra("uinname", chatName)

        if (pkt.chatType == RedPacketPolicy.CHAT_TYPE_GROUP) {
            if (pkt.msgSeq > 0L) {
                intent.putExtra("key_navigate_msgseq", pkt.msgSeq)
                intent.putExtra("key_msg_seq", pkt.msgSeq)
                intent.putExtra("searched_timeorseq", pkt.msgSeq)
            }
            if (pkt.msgId > 0L) {
                intent.putExtra("key_msg_id", pkt.msgId)
                if (pkt.msgSeq <= 0L) intent.putExtra("key_navigate_msgid", pkt.msgId)
            }
            if (pkt.msgTimeSec > 0L) {
                intent.putExtra("key_msg_time", pkt.msgTimeSec)
            }
        } else {
            if (pkt.msgId > 0L) {
                intent.putExtra("key_navigate_msgid", pkt.msgId)
                intent.putExtra("key_msg_id", pkt.msgId)
            }
            if (pkt.msgTimeSec > 0L) {
                intent.putExtra("key_navigate_time", pkt.msgTimeSec)
                intent.putExtra("key_msg_time", pkt.msgTimeSec)
                intent.putExtra("searched_timeorseq", pkt.msgTimeSec)
            }
            if (pkt.msgSeq > 0L) {
                intent.putExtra("key_msg_seq", pkt.msgSeq)
                if (pkt.msgId <= 0L) intent.putExtra("key_navigate_msgseq", pkt.msgSeq)
            }
        }
        intent
    }.onFailure {
        PLog.w(TAG, "构造红包原消息定位 Intent 失败：${it.message}")
    }.getOrNull()

    /**
     * 在 QQ 宿主进程直接弹出领取成功系统通知，点击后直接打开对应会话并定位到原红包消息。
     * 全程仅使用 Android 框架原生 `Notification.Builder` 与系统图标，避免跨 ClassLoader / 跨包资源冲突，完全非致命。
     */
    fun showGrabResultNotification(
        pkt: RedPacketPolicy.IncomingPacket,
        kind: RedPacketPolicy.PacketKind,
        amountFen: Long,
        resolvedPeerName: String = pkt.peerName,
        resolvedSenderName: String = pkt.senderName,
    ): Boolean = showPacketNotification(
        pkt = pkt,
        copy = RedPacketPolicy.formatGrabNotification(
            pkt = pkt,
            kind = kind,
            amountFen = amountFen,
            resolvedPeerName = resolvedPeerName,
            resolvedSenderName = resolvedSenderName,
        ),
        resolvedPeerName = resolvedPeerName,
    )

    /** 语音红包直达通知（因服务端强校验真人语音 ASR 不可后台直拆，点击直达原消息手动按住抢）。 */
    fun showVoicePacketAlertNotification(
        pkt: RedPacketPolicy.IncomingPacket,
        resolvedPeerName: String = pkt.peerName,
        resolvedSenderName: String = pkt.senderName,
    ): Boolean = showPacketNotification(
        pkt = pkt,
        copy = RedPacketPolicy.formatVoiceAlertNotification(
            pkt = pkt,
            resolvedPeerName = resolvedPeerName,
            resolvedSenderName = resolvedSenderName,
        ),
        resolvedPeerName = resolvedPeerName,
    )

    private fun showPacketNotification(
        pkt: RedPacketPolicy.IncomingPacket,
        copy: RedPacketPolicy.GrabNotificationCopy,
        resolvedPeerName: String,
    ): Boolean = runCatching {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
                val ch = NotificationChannel(NOTIF_CHANNEL_ID, NOTIF_CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "自动领取红包成功及语音红包直达提醒，点击定位原消息"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
        val notifId = if (pkt.billNo.isNotBlank()) {
            NOTIF_ID_BASE + ((pkt.billNo.hashCode() and 0x7FFF) % NOTIF_ID_SPAN)
        } else {
            NOTIF_ID_BASE + (fallbackNotifSeq.incrementAndGet() and 0x7FFF) % NOTIF_ID_SPAN
        }
        val locateIntent = buildLocateMessageIntent(pkt, resolvedPeerName)
        val immutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val contentPi = locateIntent?.let {
            PendingIntent.getActivity(context, notifId, it, PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, NOTIF_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        builder
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(copy.title)
            .setContentText(copy.content)
            .setStyle(Notification.BigTextStyle().bigText(copy.bigText))
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
        if (contentPi != null) builder.setContentIntent(contentPi)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_HIGH)
        }
        nm.notify(notifId, builder.build())
        true
    }.onFailure {
        PLog.w(TAG, "发送红包系统通知失败：${it.message}")
    }.getOrDefault(false)

    // ———————————————— 辅助反射工具 ————————————————

    private fun currentNickname(rt: Any, uin: String): String {
        runCatching {
            val nickApi = qRouteApi(QWALLET_NICK_API_CLASS) ?: return@runCatching null
            nickApi.javaClass.methods.firstOrNull { it.name == "getNickNameSync" && it.parameterTypes.size == 2 }
                ?.invoke(nickApi, null, uin)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()?.let { return it }
        return runCatching {
            rt.javaClass.getMethod("getCurrentNickname").invoke(rt)?.toString()?.trim()
        }.getOrNull().orEmpty().ifBlank { uin }
    }

    @Suppress("UNCHECKED_CAST")
    private fun fetchPskey(rt: Any, domain: String): String? = runCatching {
        val mgr = runtimeService(rt, PSKEY_MANAGER_CLASS) ?: return@runCatching null
        val m = mgr.javaClass.methods.firstOrNull { it.name == "getPskeySync" && it.parameterTypes.size == 1 }
            ?: return@runCatching null
        val map = m.invoke(mgr, arrayOf(domain)) as? Map<*, *> ?: return@runCatching null
        map[domain]?.toString()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun fetchHexGuid(): String? {
        runCatching {
            val api = qRouteApi(NEW_QWALLET_API_CLASS) ?: return@runCatching null
            api.javaClass.getMethod("hexGuid").invoke(api)?.toString()?.takeIf { it.isNotBlank() }
        }.getOrNull()?.let { return it }
        return runCatching {
            val cls = loader.loadClass(NEW_QWALLET_API_IMPL_CLASS)
            val inst = cls.getConstructor().newInstance()
            cls.getMethod("hexGuid").invoke(inst)?.toString()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun resolveUidFromUin(uin: String): String = runCatching {
        val clean = RedPacketPolicy.normalizeId(uin)
        if (clean.isEmpty()) return ""
        val api = qRouteApi(UID_API_CLASS) ?: return ""
        for (name in listOf("getFriendUidFromUin", "getUidFromUin")) {
            val m = runCatching { api.javaClass.getMethod(name, String::class.java) }.getOrNull() ?: continue
            val v = m.invoke(api, clean)?.toString()?.trim().orEmpty()
            if (v.isNotEmpty()) return v
        }
        ""
    }.getOrDefault("")

    private fun saveUidByUin(uin: String, uid: String) {
        if (uin.isBlank() || uid.isBlank()) return
        runCatching {
            val api = qRouteApi(UID_API_CLASS) ?: return@runCatching
            api.javaClass.getMethod("saveUidByUin", String::class.java, String::class.java)
                .invoke(api, uin, uid)
        }
    }

    private fun resolveUinFromUid(uid: String): String = runCatching {
        if (uid.isBlank()) return ""
        val api = qRouteApi(UID_API_CLASS) ?: return ""
        val m = runCatching { api.javaClass.getMethod("getUinFromUid", String::class.java) }.getOrNull() ?: return ""
        RedPacketPolicy.normalizeId(m.invoke(api, uid)?.toString())
    }.getOrDefault("")

    private fun encodeFormMap(map: Map<*, *>): String = map.entries
        .filter { it.key != null && it.value != null }
        .joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k.toString(), "UTF-8")}=${URLEncoder.encode(v.toString(), "UTF-8")}"
        }

    private fun prependLength4(raw: ByteArray): ByteArray =
        ByteBuffer.allocate(raw.size + 4).putInt(raw.size + 4).put(raw).array()

    private fun setPbString(target: Any, fieldName: String, value: String) {
        val fieldObj = target.javaClass.getField(fieldName).get(target)
        fieldObj.javaClass.getMethod("set", String::class.java).invoke(fieldObj, value)
    }

    private fun setPbInt(target: Any, fieldName: String, value: Int) {
        val fieldObj = target.javaClass.getField(fieldName).get(target)
        fieldObj.javaClass.getMethod("set", Int::class.javaPrimitiveType).invoke(fieldObj, value)
    }

    private fun getPbString(target: Any, fieldName: String): String = runCatching {
        val fieldObj = target.javaClass.getField(fieldName).get(target)
        fieldObj.javaClass.getMethod("get").invoke(fieldObj)?.toString().orEmpty()
    }.getOrDefault("")

    private fun getPbInt(target: Any, fieldName: String, default: Int = 0): Int = runCatching {
        val fieldObj = target.javaClass.getField(fieldName).get(target)
        (fieldObj.javaClass.getMethod("get").invoke(fieldObj) as? Number)?.toInt() ?: default
    }.getOrDefault(default)

    private fun getPbLong(target: Any, fieldName: String, default: Long = 0L): Long = runCatching {
        val fieldObj = target.javaClass.getField(fieldName).get(target)
        (fieldObj.javaClass.getMethod("get").invoke(fieldObj) as? Number)?.toLong() ?: default
    }.getOrDefault(default)

    private fun getPbBytesUtf8(target: Any, fieldName: String): String = runCatching {
        val fieldObj = target.javaClass.getField(fieldName).get(target)
        val bs = fieldObj.javaClass.getMethod("get").invoke(fieldObj) ?: return ""
        bs.javaClass.getMethod("toStringUtf8").invoke(bs)?.toString().orEmpty()
    }.getOrDefault("")

    private fun readAnyFieldOrGetter(obj: Any, vararg names: String): Any? {
        for (name in names) {
            runCatching { obj.javaClass.getField(name).get(obj) }.getOrNull()?.let { return it }
            runCatching { obj.javaClass.getMethod(name).invoke(obj) }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun readStrFieldOrGetter(obj: Any, vararg names: String): String =
        readAnyFieldOrGetter(obj, *names)?.toString().orEmpty()

    private fun readIntFieldOrGetter(obj: Any, vararg names: String): Int =
        (readAnyFieldOrGetter(obj, *names) as? Number)?.toInt() ?: 0

    private fun readLongFieldOrGetter(obj: Any, vararg names: String): Long =
        (readAnyFieldOrGetter(obj, *names) as? Number)?.toLong() ?: 0L

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var cur: Class<*>? = cls
        while (cur != null) {
            runCatching { cur.getDeclaredMethod(name, *params).apply { isAccessible = true } }
                .getOrNull()?.let { return it }
            cur = cur.superclass
        }
        return null
    }

    private fun defaultReturnValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        else -> null
    }
}

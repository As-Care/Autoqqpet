package io.github.juwanhwang.autoqqpet.pet.service

import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.DailyShareArk
import io.github.juwanhwang.autoqqpet.pet.DailyShareClaim
import io.github.juwanhwang.autoqqpet.pet.DailySharePanel
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 后台向好友发送 Ark 分享卡片的结果。 */
sealed class DailyShareSendResult {
    data object Sent : DailyShareSendResult()
    data class Failed(val reason: String) : DailyShareSendResult()
    /** 发送回调超时等无法确认是否已发出的情况：绝不盲目重发，留给下一轮先查面板状态。 */
    data class Uncertain(val reason: String) : DailyShareSendResult()
}

/**
 * 每日分享协议与 QQNT 后台 Ark 发送：
 *  - `0x9f34_1`：查询每日分享面板与状态（0=待分享 / 1=可领取 / 2=已领取）
 *  - `0x9ef4_1`：按 shareKey 拉取带签名的 Ark JSON 与 shareToken
 *  - QQNT `IMsgService.sendMsg`：在后台直接向目标好友 C2C 发送 Ark 卡片（无需打开宠物页/前台 Activity）
 *  - `0x9ef5_1`：上报分享成功（shareToken + friendUin），返回更新后的面板状态
 *  - `0x9ef6_1`：领取每日分享奖励，返回更新后的面板状态与奖励描述
 */
class DailyShareApi(
    private val s: PetSession,
    private val loader: ClassLoader,
) {
    companion object {
        private const val TAG = "DailyShareApi"
        private const val DEFAULT_CHAT_TYPE_C2C = 1
        private const val DEFAULT_ELEM_TYPE_ARK = 10
        private const val SEND_TIMEOUT_MS = 20_000L
        private const val UID_FETCH_TIMEOUT_MS = 6_000L
    }

    /** 0x9f34_1：查询每日分享面板状态（只读，可安全重试）。 */
    fun fetchPanel(): DailySharePanel? =
        Parsers.dailySharePanel(s.read(Commands.DAILY_SHARE_PANEL, ByteArray(0)))

    /** 0x9ef4_1：拉取带签名 Ark 卡片与 shareToken。 */
    fun fetchArk(shareKey: String): DailyShareArk? =
        Parsers.dailyShareArk(s.write(Commands.DAILY_SHARE_ARK) { pb { str(1, shareKey) } })

    /** 0x9ef5_1：上报分享成功 `{1:shareToken, 2:friendUin}`，返回服务端更新后的面板。 */
    fun reportShare(shareToken: String, friendUin: String): DailySharePanel? =
        Parsers.dailySharePanel(s.write(Commands.DAILY_SHARE_REPORT) { pb { str(1, shareToken); str(2, friendUin) } })

    /** 0x9ef6_1：领取今日分享奖励（空 body）。 */
    fun claimAward(): DailyShareClaim =
        Parsers.dailyShareAward(s.write(Commands.DAILY_SHARE_AWARD) { ByteArray(0) })

    /**
     * QQNT 反射元数据：全部引用未混淆的公开/原生接口与数据结构
     * （QRoute / IRelationNTUinAndUidApi / IMsgService / Contact / MsgElement / ArkElement / IOperateCallback）。
     */
    private class NtMeta(loader: ClassLoader) {
        val qRouteClass: Class<*> = loader.loadClass("com.tencent.mobileqq.qroute.QRoute")
        val qRouteApi: Method = qRouteClass.getMethod("api", Class::class.java)

        val uidApiClass: Class<*> = loader.loadClass("com.tencent.relation.common.api.IRelationNTUinAndUidApi")
        val getFriendUid: Method? = runCatching { uidApiClass.getMethod("getFriendUidFromUin", String::class.java) }.getOrNull()
        val getUid: Method? = runCatching { uidApiClass.getMethod("getUidFromUin", String::class.java) }.getOrNull()
        val getUidAsync: Method? = uidApiClass.methods.firstOrNull { m ->
            m.name == "getUidFromUin" &&
                m.parameterTypes.size == 4 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                m.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                m.parameterTypes[3].isInterface
        }

        val msgServiceClass: Class<*> = loader.loadClass("com.tencent.qqnt.msg.api.IMsgService")
        val contactClass: Class<*> = loader.loadClass("com.tencent.qqnt.kernelpublic.nativeinterface.Contact")
        val contactCtor: Constructor<*> = contactClass.getConstructor(
            Int::class.javaPrimitiveType, String::class.java, String::class.java,
        )
        val operateCbClass: Class<*> = loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.IOperateCallback")
        val sendMsg: Method = msgServiceClass.getMethod("sendMsg", contactClass, ArrayList::class.java, operateCbClass)

        val msgElemClass: Class<*> = loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.MsgElement")
        val arkElemClass: Class<*> = loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.ArkElement")
        val msgElemTypeField = msgElemClass.getField("elementType")
        val msgElemArkField = msgElemClass.getField("arkElement")
        val arkBytesDataField = arkElemClass.getField("bytesData")

        val msgConstantClass: Class<*>? = runCatching {
            loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.MsgConstant")
        }.getOrNull()
        val chatTypeC2C: Int = runCatching {
            msgConstantClass?.getField("KCHATTYPEC2C")?.getInt(null) ?: DEFAULT_CHAT_TYPE_C2C
        }.getOrDefault(DEFAULT_CHAT_TYPE_C2C)
        val elemTypeArk: Int = runCatching {
            msgConstantClass?.getField("KELEMTYPEARKSTRUCT")?.getInt(null) ?: DEFAULT_ELEM_TYPE_ARK
        }.getOrDefault(DEFAULT_ELEM_TYPE_ARK)

        val arkElem3Ctor: Constructor<*>? = arkElemClass.constructors.firstOrNull { c ->
            c.parameterTypes.size == 3 && c.parameterTypes[0] == String::class.java
        }
    }

    private val ntMeta: NtMeta? by lazy {
        runCatching { NtMeta(loader) }
            .onFailure { PLog.w(TAG, "QQNT 后台发消息接口不可用：${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
    }

    /** 后台直接向好友 C2C 发送签名 Ark 卡片，不依赖前台 Activity 或宠物页面。 */
    fun sendArkToFriend(friendUin: String, arkJson: String, timeoutMs: Long = SEND_TIMEOUT_MS): DailyShareSendResult {
        val uin = friendUin.trim()
        if (uin.isEmpty() || !uin.all(Char::isDigit)) {
            return DailyShareSendResult.Failed("目标好友 QQ 号无效")
        }
        if (arkJson.isBlank()) {
            return DailyShareSendResult.Failed("分享卡片内容为空")
        }
        val m = ntMeta ?: return DailyShareSendResult.Failed("当前 QQ 版本不支持后台发送 Ark 卡片")
        val uid = resolveFriendUid(m, uin)
            ?: return DailyShareSendResult.Failed("未找到好友 $uin 的 NT UID（请确认仍是好友且好友资料已同步）")

        return try {
            val contact = m.contactCtor.newInstance(m.chatTypeC2C, uid, "")
            val arkElem = if (m.arkElem3Ctor != null) {
                m.arkElem3Ctor.newInstance(arkJson, null, null)
            } else {
                m.arkElemClass.getConstructor().newInstance().also { m.arkBytesDataField.set(it, arkJson) }
            }
            val msgElem = m.msgElemClass.getConstructor().newInstance().also {
                m.msgElemTypeField.setInt(it, m.elemTypeArk)
                m.msgElemArkField.set(it, arkElem)
            }
            val elements = ArrayList<Any>(1).apply { add(msgElem) }

            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<Pair<Int, String>?>()
            val cb = Proxy.newProxyInstance(loader, arrayOf(m.operateCbClass), InvocationHandler { _, method, args ->
                if (method.name == "onResult") {
                    val code = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                    val errMsg = args?.getOrNull(1)?.toString().orEmpty()
                    resultRef.compareAndSet(null, code to errMsg)
                    latch.countDown()
                }
                null
            })

            val msgService = m.qRouteApi.invoke(null, m.msgServiceClass)
                ?: return DailyShareSendResult.Failed("无法获取 QQ 消息服务")
            m.sendMsg.invoke(msgService, contact, elements, cb)

            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                PLog.w(TAG, "发送 Ark 分享卡片回调超时（uin=$uin）")
                return DailyShareSendResult.Uncertain("等待 QQ 发送回调超时")
            }
            val (code, errMsg) = resultRef.get()
                ?: return DailyShareSendResult.Uncertain("未拿到 QQ 发送回调结果")
            if (code == 0) {
                PLog.i(TAG, "Ark 分享卡片发送成功（uin=$uin）")
                DailyShareSendResult.Sent
            } else {
                val detail = if (errMsg.isNotBlank()) "code=$code, $errMsg" else "code=$code"
                PLog.w(TAG, "Ark 分享卡片发送失败（uin=$uin, $detail）")
                DailyShareSendResult.Failed("QQ 发送失败（$detail）")
            }
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "发送 Ark 分享卡片异常（uin=$uin）：${cause.javaClass.simpleName}: ${cause.message}")
            DailyShareSendResult.Failed("发送异常（${cause.message ?: cause.javaClass.simpleName}）")
        }
    }

    private fun resolveFriendUid(m: NtMeta, friendUin: String): String? {
        val uidApi = runCatching { m.qRouteApi.invoke(null, m.uidApiClass) }.getOrNull() ?: return null
        // 先查好友缓存映射，再查通用映射
        runCatching { m.getFriendUid?.invoke(uidApi, friendUin) as? String }
            .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        runCatching { m.getUid?.invoke(uidApi, friendUin) as? String }
            .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        // 同步缓存未命中时，走异步拉取一次
        val asyncMethod = m.getUidAsync ?: return null
        val cbClass = asyncMethod.parameterTypes[3]
        val latch = CountDownLatch(1)
        val uidRef = AtomicReference<String?>()
        val cb = Proxy.newProxyInstance(loader, arrayOf(cbClass), InvocationHandler { _, method, args ->
            if (method.declaringClass != Any::class.java) {
                val got = args?.firstOrNull { it is String } as? String
                uidRef.compareAndSet(null, got?.trim()?.takeIf { it.isNotEmpty() })
                latch.countDown()
            }
            null
        })
        runCatching { asyncMethod.invoke(uidApi, friendUin, true, true, cb) }
            .onFailure { return null }
        latch.await(UID_FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return uidRef.get()
    }
}

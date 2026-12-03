package io.github.juwanhwang.autoqqpet.pet.service

import android.os.Bundle
import io.github.juwanhwang.autoqqpet.log.PLog
import java.lang.reflect.Method

/** 好友名片赞候选好友。 */
data class ProfileFriend(
    val uin: String,
    val name: String,
)

/** 向单个好友发送名片赞的结果。 */
sealed class ProfileLikeSendResult {
    data class Sent(val count: Int) : ProfileLikeSendResult()
    data class Failed(val reason: String) : ProfileLikeSendResult()
}

/**
 * QQ 好友名片赞与好友列表/SVIP 读取（全部基于 QQ 9.3.90 实测公开/未混淆接口）：
 *  - 当前账号与登录态：`mqq.app.MobileQQ.sMobileQQ.peekAppRuntime()` → `getCurrentAccountUin()` / `isLogin()`
 *  - SVIP 检测：`IVasSingedApi.getVipStatus().isSVip()`，回退 `ISVIPHandler.getCurrentUserVipType() == 3`
 *  - 全部好友列表：`QRoute.api(IFriendsInfoService::class.java).getAllFriend(...)`
 *  - 名片赞发包：构造 `ToServiceMsg("mobileqq.service", selfUin, "VisitorSvc.ReqFavorite")`
 *    写入 `selfUin / targetUin / vCookies / favoriteSource / iCount / from`，
 *    经 `CardHandler`（`BaseBusinessHandler.send`）或 `AppInterface.sendToService` 发出。
 */
class ProfileLikeApi(private val loader: ClassLoader) {

    companion object {
        private const val TAG = "ProfileLikeApi"
        private const val MOBILEQQ_CLASS = "mqq.app.MobileQQ"
        private const val CARD_HANDLER_CLASS = "com.tencent.mobileqq.app.CardHandler"
        private const val TO_SERVICE_MSG_CLASS = "com.tencent.qphone.base.remote.ToServiceMsg"
        private const val QROUTE_CLASS = "com.tencent.mobileqq.qroute.QRoute"
        private const val FRIENDS_INFO_SERVICE_CLASS = "com.tencent.qqnt.ntrelation.friendsinfo.api.IFriendsInfoService"
        private const val VAS_SIGNED_API_CLASS = "com.tencent.mobileqq.vas.api.IVasSingedApi"
        private const val SVIP_HANDLER_CLASS = "com.tencent.mobileqq.vas.svip.api.ISVIPHandler"
        private const val SVIP_HANDLER_IMPL_CLASS = "com.tencent.mobileqq.app.SVIPHandler"
        private const val CMD_REQ_FAVORITE = "VisitorSvc.ReqFavorite"
        private const val SERVICE_MOBILEQQ = "mobileqq.service"
        /** 标准 QQ 手机端名片赞 vCookies 载荷（与 VisitorSvc.ReqFavorite 协议一致）。 */
        private val FAVORITE_COOKIE = byteArrayOf(0x0c, 0x18, 0x00, 0x01, 0x06, 0x01, 0x31, 0x16, 0x01, 0x31)
        const val LIKES_NORMAL = 10
        const val LIKES_SVIP = 20
        private const val MAX_FRIENDS = 2000
    }

    private fun appRuntime(): Any? = runCatching {
        val mobileqq = loader.loadClass(MOBILEQQ_CLASS)
        val inst = mobileqq.getField("sMobileQQ").get(null) ?: return null
        inst.javaClass.getMethod("peekAppRuntime").invoke(inst)
    }.onFailure { PLog.w(TAG, "获取 AppRuntime 失败：${it.message}") }.getOrNull()

    fun currentAccountUin(): String? {
        val rt = appRuntime() ?: return null
        val uin = runCatching { rt.javaClass.getMethod("getCurrentAccountUin").invoke(rt) }
            .getOrNull()?.toString()?.trim().orEmpty()
        return if (uin.isNotEmpty() && uin.all(Char::isDigit) && uin != "0") uin else null
    }

    fun isLoggedIn(): Boolean {
        val rt = appRuntime() ?: return false
        val loginMethod = runCatching { rt.javaClass.getMethod("isLogin") }.getOrNull()
        return if (loginMethod != null) {
            runCatching { (loginMethod.invoke(rt) as? Boolean) == true }.getOrDefault(false)
        } else {
            currentAccountUin() != null
        }
    }

    /** 检查当前登录 QQ 是否为超级会员（SVIP 每天 20 赞/人，普通号 10 赞/人）。 */
    fun isSvip(): Boolean {
        val rt = appRuntime() ?: return false
        // 1) IVasSingedApi.getVipStatus().isSVip()
        runCatching {
            val apiCls = loader.loadClass(VAS_SIGNED_API_CLASS)
            val getSvc = findMethod(rt.javaClass, "getRuntimeService", Class::class.java, String::class.java)
                ?: return@runCatching null
            val svc = getSvc.invoke(rt, apiCls, "") ?: return@runCatching null
            val status = svc.javaClass.getMethod("getVipStatus").invoke(svc) ?: return@runCatching null
            val m = runCatching { status.javaClass.getMethod("isSVip") }.getOrNull()
                ?: runCatching { status.javaClass.getMethod("isSvip") }.getOrNull()
            if (m != null) (m.invoke(status) as? Boolean) else null
        }.getOrNull()?.let { return it }

        // 2) 回退 ISVIPHandler / SVIPHandler.getCurrentUserVipType() == 3
        for (name in listOf(SVIP_HANDLER_CLASS, SVIP_HANDLER_IMPL_CLASS)) {
            val vipType = runCatching {
                val getBh = findMethod(rt.javaClass, "getBusinessHandler", String::class.java) ?: return@runCatching null
                val h = getBh.invoke(rt, name) ?: return@runCatching null
                (h.javaClass.getMethod("getCurrentUserVipType").invoke(h) as? Number)?.toInt()
            }.getOrNull()
            if (vipType != null) return vipType == 3
        }
        return false
    }

    /** 读取当前登录 QQ 的全部好友列表（优先走 QQNT IFriendsInfoService.getAllFriend）。 */
    fun fetchAllFriends(): List<ProfileFriend> {
        val self = currentAccountUin().orEmpty()
        val out = LinkedHashMap<String, ProfileFriend>()
        runCatching {
            val qRoute = loader.loadClass(QROUTE_CLASS)
            val apiMethod = qRoute.getMethod("api", Class::class.java)
            val serviceCls = loader.loadClass(FRIENDS_INFO_SERVICE_CLASS)
            val svc = apiMethod.invoke(null, serviceCls) ?: return@runCatching
            val getAll = svc.javaClass.getMethod("getAllFriend", String::class.java)
            val list = getAll.invoke(svc, TAG) as? Iterable<*> ?: return@runCatching
            for (item in list) {
                if (item == null) continue
                val uin = callStr(item, "getUin").trim()
                if (uin.isEmpty() || !uin.all(Char::isDigit) || uin == "0" || uin == self) continue
                val remark = callStr(item, "getRemark").trim()
                val nick = callStr(item, "getNick").trim()
                val name = remark.ifBlank { nick }.ifBlank { uin }
                out[uin] = ProfileFriend(uin = uin, name = name)
                if (out.size >= MAX_FRIENDS) break
            }
        }.onFailure {
            PLog.w(TAG, "读取 QQNT 好友列表失败：${it.javaClass.simpleName}: ${it.message}")
        }
        return out.values.sortedBy { it.name.lowercase() }
    }

    /**
     * 给指定好友发送单批名片赞（每次最多 10 次；SVIP 20 次由调用方拆成 10 + 10 发两批，更稳妥）。
     */
    fun sendFavoriteBatch(targetUin: String, count: Int): ProfileLikeSendResult {
        val selfStr = currentAccountUin()
            ?: return ProfileLikeSendResult.Failed("QQ 当前未登录")
        if (!isLoggedIn()) return ProfileLikeSendResult.Failed("QQ 已掉线或未登录")
        val selfLong = selfStr.toLongOrNull()
            ?: return ProfileLikeSendResult.Failed("当前 QQ 号无效")
        val targetLong = targetUin.trim().toLongOrNull()
            ?: return ProfileLikeSendResult.Failed("目标好友 QQ 号无效：$targetUin")
        if (targetLong == selfLong) return ProfileLikeSendResult.Failed("不能给自己点赞")
        val sendCount = count.coerceIn(1, 20)
        val rt = appRuntime() ?: return ProfileLikeSendResult.Failed("无法获取 QQ 运行时")

        return try {
            val toMsgCls = loader.loadClass(TO_SERVICE_MSG_CLASS)
            val ctor = toMsgCls.getConstructor(String::class.java, String::class.java, String::class.java)
            val toMsg = ctor.newInstance(SERVICE_MOBILEQQ, selfStr, CMD_REQ_FAVORITE)
            val extra = toMsgCls.getField("extraData").get(toMsg) as Bundle
            extra.putLong("selfUin", selfLong)
            extra.putLong("targetUin", targetLong)
            extra.putByteArray("vCookies", FAVORITE_COOKIE.copyOf())
            extra.putInt("favoriteSource", 1)
            extra.putInt("iCount", sendCount)
            extra.putInt("from", 0)

            val sentViaCard = runCatching {
                val getBh = findMethod(rt.javaClass, "getBusinessHandler", String::class.java) ?: return@runCatching false
                val cardHandler = getBh.invoke(rt, CARD_HANDLER_CLASS) ?: return@runCatching false
                val sendMethod = findMethod(cardHandler.javaClass, "send", toMsgCls) ?: return@runCatching false
                sendMethod.invoke(cardHandler, toMsg)
                true
            }.getOrDefault(false)

            if (!sentViaCard) {
                val sendToSvc = findMethod(rt.javaClass, "sendToService", toMsgCls)
                    ?: return ProfileLikeSendResult.Failed("未找到 CardHandler.send / sendToService 发包入口")
                sendToSvc.invoke(rt, toMsg)
            }
            ProfileLikeSendResult.Sent(sendCount)
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            PLog.w(TAG, "发送名片赞异常（target=$targetUin）：${cause.javaClass.simpleName}: ${cause.message}")
            ProfileLikeSendResult.Failed("发包异常：${cause.message ?: cause.javaClass.simpleName}")
        }
    }

    private fun callStr(obj: Any, methodName: String): String =
        runCatching { obj.javaClass.getMethod(methodName).invoke(obj)?.toString().orEmpty() }.getOrDefault("")

    private fun findMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching { c.getDeclaredMethod(name, *paramTypes) }.getOrNull()?.let {
                it.isAccessible = true
                return it
            }
            c = c.superclass
        }
        return null
    }
}

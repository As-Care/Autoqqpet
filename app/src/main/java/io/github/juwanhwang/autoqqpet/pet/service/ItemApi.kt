package io.github.juwanhwang.autoqqpet.pet.service

import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.ProtoBuf
import io.github.juwanhwang.autoqqpet.net.WebSsoDirect
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.DailyGift
import io.github.juwanhwang.autoqqpet.pet.ItemStack
import io.github.juwanhwang.autoqqpet.pet.TianXuanClaimResult
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * 任务道具族（2026-11-11 抓包）：使用命令只传**族 id**，服务端按该号背包里的 SKU 扣，
 * 所以不同账号持有什么 SKU 都能自动用。
 */
object ItemFamily {
    /** 学习加成（高钙奶/咕噜酸奶…），每杯 +1 属性、提高 A+ 概率；每趟学习限 1 杯（135109）。 */
    const val STUDY = 356L
    /** 打工加成（元气美式/波波奶茶…），每杯 +金币、提高打工表现。 */
    const val WORK = 357L
    /** 场景号：1=打工、2=学习。 */
    fun scene(family: Long): Long = if (family == STUDY) 2L else 1L
}

class ItemApi(private val s: PetSession) {

    /** 0x9bd5：按族查背包 `{1:族id, 2:petId}`。 */
    fun inventory(family: Long): List<ItemStack> = Parsers.itemInventory(
        s.read(Commands.ITEM_INVENTORY, pb { num(1, family); str(2, s.ensurePetId()) }),
    )

    /**
     * 0x9d9e_0：使用加成道具 / 加速沙漏（反编译 `pet_play.apk` `Li6/f;` + `pet_outdoor.apk` `i6/i0.java:247` 定案）：
     * `{1:petId, 2:storyId, 3:族id, 4:{1:族id, 2:真实itemId(SKU), 3:count}, 5:trace}`。
     * 注意 `f4.2` 必须是背包里实际持有的 SKU `itemId`（例如波波奶茶=1、元气美式=2 或动态沙漏 itemId），而非场景号；
     * `count` 默认 1，加速沙漏可传批量个数；回包是效果描述（如「金币 +500」）；普通学习加成同趟重复使用会拒 135109。
     */
    fun use(family: Long, storyId: String, itemId: Long = ItemFamily.scene(family), count: Int = 1): String = Parsers.describe(
        s.write(Commands.ITEM_USE) {
            useBody(
                petId = s.ensurePetId(),
                storyId = storyId,
                family = family,
                itemId = itemId,
                traceId = "${System.currentTimeMillis()}_${Random.nextInt(100_000, 10_000_000)}",
                count = count,
            )
        },
    )

    /** 0x9e9c_1：读取道具商店每日福利列表 `{1:petId}`（含免费每日福利的 `ruleId` 与 `claimStatus`）。 */
    fun dailyGifts(): List<DailyGift> = Parsers.dailyGifts(
        s.read(Commands.DAILY_ITEM, pb { str(1, s.ensurePetId()) }),
    )

    /**
     * 通过天璇 ExecAct（WebSSO `0x9377_0`）同步领取每日免费学习道具。
     * pet_home.apk `GiftClaimMgr` (`Lt8/a;.c` → `Lx/p;.b`) 实锤：领取请求只需 `SubActId = ruleId` + `ActReqData = "{}"`。
     */
    fun claimDailyGift(ruleId: String, timeoutMs: Long = 8_000L): TianXuanClaimResult {
        if (ruleId.isBlank()) return TianXuanClaimResult.Failed(-1, "缺少 ruleId")
        val data = JSONObject().apply {
            put("SubActId", ruleId)
            put("ActReqData", "{}")
            put("ExtInfo", JSONObject().apply { put("0", "1"); put("2", "1") })
            put("ClientPlat", 1)
        }
        val params = JSONObject().apply {
            put("cmd", "MQUpdateSvc_com_qq_vip.web.OidbSvcTrpcJsapiTcp.0x9377_0")
            put("data", data)
            put("withoutLogin", 0)
            put("timeout", (timeoutMs / 1000L).coerceAtLeast(6L).toInt())
        }
        val latch = CountDownLatch(1)
        val replyJson = AtomicReference<String?>(null)
        val sendRet = WebSsoDirect.send(params.toString()) { args ->
            replyJson.set(extractWebSsoJson(args))
            latch.countDown()
        }
        if (sendRet.startsWith("失败") || sendRet.startsWith("拿不到")) {
            return TianXuanClaimResult.Transport(sendRet)
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            return TianXuanClaimResult.Transport("天璇领取超时")
        }
        return parseTianXuanClaim(replyJson.get().orEmpty())
    }

    /** 兼容调试入口：先读 0x9e9c_1 拿到免费福利，再走天璇领取。 */
    fun claimDaily(): String {
        val gifts = dailyGifts()
        val free = gifts.firstOrNull { it.isFree && it.claimable }
            ?: gifts.firstOrNull { it.isFree }
            ?: return "未找到免费每日福利（列表共 ${gifts.size} 条）"
        if (free.alreadyClaimed) return "${free.name.ifEmpty { "每日福利" }}今日已领取"
        if (!free.claimable) return "${free.name.ifEmpty { "每日福利" }}暂不可领（status=${free.claimStatus}）"
        return when (val r = claimDailyGift(free.ruleId)) {
            is TianXuanClaimResult.Claimed -> "领取成功：${free.name.ifEmpty { "每日福利" }}"
            is TianXuanClaimResult.AlreadyClaimed -> "${free.name.ifEmpty { "每日福利" }}今日已领取（${r.code}）"
            is TianXuanClaimResult.CaptchaRequired -> "需要验证码（${r.code}）"
            is TianXuanClaimResult.Failed -> "领取被拒：code=${r.code} ${r.msg}".trim()
            is TianXuanClaimResult.Transport -> "发送异常：${r.reason}"
        }
    }

    companion object {
        /** 构造 `0x9d9e_0`（`Lv5/z0`）使用道具请求体（纯函数，单测直验 `f4.2 = itemId` 与 `f4.3 = count`）。 */
        internal fun useBody(
            petId: String,
            storyId: String,
            family: Long,
            itemId: Long,
            traceId: String,
            count: Int = 1,
        ): ByteArray {
            val targetId = if (itemId > 0L) itemId else ItemFamily.scene(family)
            return pb {
                str(1, petId)
                str(2, storyId)
                num(3, family)
                msg(4) {
                    num(1, family)
                    num(2, targetId)
                    num(3, count.coerceAtLeast(1).toLong())
                }
                str(5, traceId)
            }
        }

        private fun extractWebSsoJson(args: Array<Any?>?): String {
            val bytes = args?.filterIsInstance<ByteArray>()?.maxByOrNull { it.size } ?: return ""
            return runCatching { ProtoBuf.firstString(ProtoBuf.parseMessage(bytes), 4) }.getOrDefault("")
        }

        internal fun parseTianXuanClaim(json: String): TianXuanClaimResult {
            if (json.isBlank()) return TianXuanClaimResult.Transport("回包为空")
            val obj = runCatching { JSONObject(json) }.getOrNull()
                ?: return TianXuanClaimResult.Transport("回包非 JSON")
            val code = when {
                obj.has("Code") -> obj.optInt("Code", Int.MIN_VALUE)
                obj.has("code") -> obj.optInt("code", Int.MIN_VALUE)
                else -> Int.MIN_VALUE
            }
            val msg = obj.optString("Msg").ifEmpty { obj.optString("message") }.trim()
            return when {
                code == 0 -> TianXuanClaimResult.Claimed(json)
                code == -4020 || msg.contains("日限制") || msg.contains("已领") ->
                    TianXuanClaimResult.AlreadyClaimed(code, msg)
                code == -1018 -> TianXuanClaimResult.CaptchaRequired(code, msg)
                code == Int.MIN_VALUE -> TianXuanClaimResult.Transport("回包缺少 Code")
                else -> TianXuanClaimResult.Failed(code, msg)
            }
        }
    }
}

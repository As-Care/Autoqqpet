package io.github.juwanhwang.autoqqpet.pet.service

import io.github.juwanhwang.autoqqpet.net.Commands
import io.github.juwanhwang.autoqqpet.net.Proto
import io.github.juwanhwang.autoqqpet.pet.CareerNode
import io.github.juwanhwang.autoqqpet.pet.JobTree
import io.github.juwanhwang.autoqqpet.pet.PetResult
import io.github.juwanhwang.autoqqpet.pet.UnlockOutcome
import io.github.juwanhwang.autoqqpet.pet.parse.JobTreeParser

/**
 * 职业树读写网关接口：供 [io.github.juwanhwang.autoqqpet.optimizer.JobAutoUnlocker] 与单测注入，
 * 与真实 QQ 宿主传输解耦。
 */
interface JobTreeGateway {
    /** 读取当前宠物最新职业树（`0x9b62_1`）；失败绝不返回伪造空树。 */
    fun fetchTree(): PetResult<JobTree>

    /**
     * 执行一次职业解锁/晋升（`0x9c1d_0`）：
     * - 仅允许有效层级 `100/200/300/400`；
     * - 写命令严格 one-shot，传输/未知异常归类为 [PetResult.Unverified] 且绝不重发；
     * - 同时校验外层 OIDB 错误码与内层 `UnlockCareerRsp.retCode == 0`。
     */
    fun unlockCareer(careerType: Int, careerLevel: Int): PetResult<UnlockOutcome>

    /** 由解锁账本传入读树时的账号和宠物；内存网关没有登录态，沿用普通接口。 */
    fun unlockCareerForOwner(expectedOwner: String, careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> =
        unlockCareer(careerType, careerLevel)
}

/** 职业树命令族：`0x9b62_1`（读职业树）与 `0x9c1d_0`（职业晋升/解锁）。 */
class JobTreeApi(private val s: PetSession) : JobTreeGateway {

    override fun fetchTree(): PetResult<JobTree> = fetchTreeFor(null)

    /** 读取指定 petId 的职业树。 */
    fun fetchTree(petId: String): PetResult<JobTree> = fetchTreeFor(petId)

    private fun fetchTreeFor(petId: String?): PetResult<JobTree> = PetResult.read {
        val owner = s.careerOwner()
        val id = petId?.takeIf { it.isNotBlank() } ?: s.ensurePetId()
        val rawV2701 = runCatching {
            s.read(Commands.JOB_TREE, JobTreeParser.encodeTreeReq(id, Proto.OUTDOOR_V2701))
        }.getOrElse { e ->
            if (e is InterruptedException) throw e
            null
        }
        val parsedV2701 = rawV2701?.let { JobTreeParser.parseTree(it) }
        if (parsedV2701 != null) {
            if (petId.isNullOrBlank()) check(s.matchesCareerOwner(owner) && s.petId == id) {
                "读取职业树期间账号或宠物已切换"
            }
            return@read parsedV2701
        }
        val raw = s.read(Commands.JOB_TREE, JobTreeParser.encodeTreeReq(id, Proto.OUTDOOR_V))
        if (petId.isNullOrBlank()) check(s.matchesCareerOwner(owner) && s.petId == id) {
            "读取职业树期间账号或宠物已切换"
        }
        JobTreeParser.parseTree(raw) ?: throw IllegalStateException("职业树回包为空或解析失败")
    }

    override fun unlockCareer(careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> =
        unlockCareerFor(null, careerType, careerLevel)

    override fun unlockCareerForOwner(expectedOwner: String, careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> {
        if (expectedOwner.isBlank() || s.boundCareerOwner() != expectedOwner) {
            return PetResult.Skipped("职业解锁前账号或宠物已切换")
        }
        return unlockCareerFor(expectedOwner.substringAfter(':'), careerType, careerLevel, expectedOwner)
    }

    /** 解锁指定 petId 的职业节点（one-shot 写请求）。 */
    fun unlockCareer(petId: String, careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> =
        unlockCareerFor(petId, careerType, careerLevel)

    private fun unlockCareerFor(
        petId: String?, careerType: Int, careerLevel: Int, owner: String = s.careerOwner(),
    ): PetResult<UnlockOutcome> {
        if (careerType <= 0 || careerLevel !in CareerNode.VALID_LEVELS) {
            return PetResult.Skipped("无效职业节点 ${careerType}_${careerLevel}")
        }
        val writeRes = PetResult.write {
            // 锁定读树时的宠物。135075 刷新出其他宠物也不能把这次扣费重试到新账号。
            val id = petId?.takeIf { it.isNotBlank() } ?: s.ensurePetId()
            s.write(Commands.JOB_UNLOCK) {
                check(s.matchesCareerOwner(owner) && s.petId == id) { "职业解锁期间账号或宠物已切换" }
                JobTreeParser.encodeUnlockReq(id, careerType, careerLevel)
            }
        }
        return when (writeRes) {
            is PetResult.Ok -> decodeUnlockResult(writeRes.value)
            is PetResult.Rejected -> writeRes
            is PetResult.Unverified -> writeRes
            is PetResult.Transport -> writeRes
            is PetResult.Skipped -> writeRes
        }
    }

    companion object {
        internal fun decodeUnlockResult(body: ByteArray): PetResult<UnlockOutcome> {
            val outcome = JobTreeParser.parseUnlockRsp(body)
            return when {
                outcome.ok -> PetResult.Ok(outcome)
                outcome.retCode < 0 -> PetResult.Unverified(outcome.retMsg.ifBlank { "晋升回包未确认" })
                else -> PetResult.Rejected(outcome.retCode, outcome.retMsg.ifBlank { "晋升失败" })
            }
        }
    }
}

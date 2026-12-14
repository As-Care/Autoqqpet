package io.github.juwanhwang.autoqqpet.pet.service

import io.github.juwanhwang.autoqqpet.net.Commands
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
}

/** 职业树命令族：`0x9b62_1`（读职业树）与 `0x9c1d_0`（职业晋升/解锁）。 */
class JobTreeApi(private val s: PetSession) : JobTreeGateway {

    override fun fetchTree(): PetResult<JobTree> = fetchTreeFor(null)

    /** 读取指定 petId 的职业树。 */
    fun fetchTree(petId: String): PetResult<JobTree> = fetchTreeFor(petId)

    private fun fetchTreeFor(petId: String?): PetResult<JobTree> = PetResult.read {
        val id = petId?.takeIf { it.isNotBlank() } ?: s.ensurePetId()
        val raw = s.read(Commands.JOB_TREE, JobTreeParser.encodeTreeReq(id))
        JobTreeParser.parseTree(raw) ?: throw IllegalStateException("职业树回包为空或解析失败")
    }

    override fun unlockCareer(careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> =
        unlockCareerFor(null, careerType, careerLevel)

    /** 解锁指定 petId 的职业节点（one-shot 写请求）。 */
    fun unlockCareer(petId: String, careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> =
        unlockCareerFor(petId, careerType, careerLevel)

    private fun unlockCareerFor(petId: String?, careerType: Int, careerLevel: Int): PetResult<UnlockOutcome> {
        if (careerType <= 0 || careerLevel !in CareerNode.VALID_LEVELS) {
            return PetResult.Skipped("无效职业节点 ${careerType}_${careerLevel}")
        }
        val writeRes = PetResult.write {
            s.write(Commands.JOB_UNLOCK) {
                val id = petId?.takeIf { it.isNotBlank() } ?: s.ensurePetId()
                JobTreeParser.encodeUnlockReq(id, careerType, careerLevel)
            }
        }
        return when (writeRes) {
            is PetResult.Ok -> {
                val outcome = JobTreeParser.parseUnlockRsp(writeRes.value)
                if (outcome.ok) PetResult.Ok(outcome)
                else PetResult.Rejected(outcome.retCode, outcome.retMsg.ifBlank { "晋升失败" })
            }
            is PetResult.Rejected -> writeRes
            is PetResult.Unverified -> writeRes
            is PetResult.Transport -> writeRes
            is PetResult.Skipped -> writeRes
        }
    }
}

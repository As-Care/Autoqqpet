package io.github.juwanhwang.autoqqpet.pet

enum class ManualAction(val title: String, val hint: String) {
    SPARK("手动踩踩", "刷新全部好友，按火花名单和每日上限踩一遍，跳过今天已踩的好友。"),
    FOOD("签到领食物", "领取今天的签到饼干。"),
    ITEM("领取学习道具", "领取今天的免费学习道具，并核对背包。"),
    DAILY_SHARE("手动分享并领取", "向已选好友发送每日分享并领取今日奖励，自动开关关闭时也可用。"),
    PROFILE_LIKE("一键好友名片赞", "给当前登录 QQ 已勾选的好友逐个点满名片赞（普通 10 次 / SVIP 20 次），独立于宠物托管开关。");

    companion object {
        const val COMMAND = "manual_action"
    }
}

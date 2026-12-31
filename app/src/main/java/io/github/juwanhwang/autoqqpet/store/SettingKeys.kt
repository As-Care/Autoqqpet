package io.github.juwanhwang.autoqqpet.store

import android.content.SharedPreferences

/**
 * 设置键的**单一登记表**（名称/类型/默认值/含义）。docs/CONTRACT.md §1 与这里逐条对应。
 *
 * 存储与流向（三处同名同型，前端只需要认这一张表）：
 *  1. 模块 App 进程 `autoqqpet_ui`（ModulePrefs.NAME）：界面写；`AutoqqpetApplication` 监听后合并进主存；
 *  2. 主存 `autoqqpet_store/settings_json`（模块自有目录）：QQ 进程启动/每 5 分钟拉一次；
 *  3. QQ 进程 `autoqqpet_settings`：QQ 侧唯一真正生效的那份，由 `setopt` 等广播或主存回灌写入。
 *
 * 新增键只要登记在这里：同步通道（[Store.SETTINGS_KEYS]）、类型强制（JSON 不分 Int/Long 的坑）、
 * `setopt` 校验、诊断打印都自动覆盖。
 */
object SettingKeys {

    enum class Type { BOOL, INT, LONG, STRING }

    data class Def(
        val key: String,
        val type: Type,
        val default: Any,
        /** 界面可直接用的短标题（中文）。 */
        val title: String,
        /** 含义与取值说明（写进 CONTRACT）。 */
        val desc: String,
        /** 数值的合法范围（仅 INT/LONG）。 */
        val range: LongRange? = null,
        /** 合法取值（仅 STRING 枚举）。 */
        val choices: List<String> = emptyList(),
        /** 能力是否基于未完全抓到字段的推断（界面应标“实验”）。 */
        val experimental: Boolean = false,
    )

    private fun b(k: String, d: Boolean, t: String, desc: String, exp: Boolean = false) = Def(k, Type.BOOL, d, t, desc, experimental = exp)
    private fun i(k: String, d: Int, t: String, desc: String, r: LongRange) = Def(k, Type.INT, d, t, desc, range = r)

    // —— 基础（v1 已有，键名与默认值不变）——
    val AUTO_ON = b("auto_on", false, "自动托管", "自动托管总开关，从主页开关。")
    val ATTR = Def("attr", Type.STRING, "力量", "目标属性", "属性优先时要练的属性，最优调度和旧学习优先都用它；选「均衡」时学习在力量、智力、魅力之间轮着来", choices = listOf("力量", "智力", "魅力", "均衡"))
    val ADV_MODE = Def(
        "adv_mode", Type.STRING, "auto", "怎么干活",
        "preset=最优排班，内置低风控高收益预设排班；auto=最优调度，按自动目标算今天的最优安排，每趟重算；career=开职业，自动冲刺三隐藏与万象宗师；rank=一键冲榜，全自动周日卡分+周一至周六24小时45分连轴+周日尾盘定榜；mix=学习优先，旧逻辑，疲惫后转冒险；work=打工优先，旧逻辑，疲惫后转冒险；only=只重复冒险；custom=自定义排班；card=纪念册，自动收集职业纪念卡或学习成长纪念册（结课/毕业证书）",
        choices = listOf("preset", "auto", "career", "rank", "mix", "work", "only", "custom", "card"),
    )
    val PRESET_SCHEDULE = Def(
        "preset_schedule", Type.STRING, "gold_safe", "最优排班方案",
        "最优排班选用的低风控预设方案：gold_safe=金币优先·低风控；points_safe=工分优先·低风控；attr_fast=属性优先·速冲版；attr_self=属性优先·自给版；work_4h=极简低频·4小时档",
        choices = listOf("gold_safe", "points_safe", "attr_fast", "attr_self", "work_4h"),
    )
    val AUTO_GOAL = Def(
        "auto_goal", Type.STRING, "attr", "自动目标",
        "最优调度的目标：gold=金币优先，先派冒险把当天金币池跑到见底（连续 30 趟没金币才算见底），再去打工；points=工分优先，按所处疲劳档折算后收入盖不住补给耗费的工不排，收入未知的工不拦；attr=属性优先。后两挡默认要求最终金币不能比早上少，不够就先安排赚钱；属性优先填了「今日可亏金币」后，底线按填的数放宽",
        choices = listOf("gold", "points", "attr"),
    )
    val STUDY_BRAKE = Def(
        "study_brake", Type.STRING, "no10", "学习停课线",
        "最优调度属性优先时，学费不打折、收益按疲劳打折：none=不设线，打折也上；full=只在全额时段上课；no10=学工累计满 12 小时进一折时段就停课，是默认",
        choices = listOf("none", "full", "no10"),
    )
    val BISCUIT_PRICE = i("biscuit_price", 5, "饼干单价", "最优调度算账用的饼干单价；游戏改价了就改这里", 0L..1_000_000L)
    val SOAP_PRICE = i("soap_price", 2, "香皂片单价", "最优调度算账用的香皂片单价；游戏改价了就改这里", 0L..1_000_000L)
    val ADV_MAX = i("adv_max", 0, "每日冒险上限", "0=不限，正数是每天最多冒险次数", 0L..1_000_000L)
    val ADV_ONLY_NAME = Def(
        "adv_only_name", Type.STRING, "", "只冒险刷哪个",
        "只冒险模式固定刷哪一个冒险，按名字存，与排班里选冒险是同一份目录，比如「附近走走」45 秒、「诗和远方」2 小时。空着就是自动，每轮选当时最划算的一条；选的那个一时做不了就回退自动。主页选了「只冒险」时可直接切换",
    )
    val AUTO_ADV_NAME = Def(
        "auto_adv_name", Type.STRING, "", "最优调度冒险选哪个",
        "最优调度需要冒险时固定派哪个冒险（空=自动按每分钟净金币选）；比如选「诗和远方」让学工满 12 小时后稳稳跑 2 小时冒险，低心情自动恢复仍走短冒险",
    )
    val ADV_WEATHER_RECALL_ON = b("adv_weather_recall_on", true, "天色不对自动召回", "冒险刚出发就发现天色不对时，立刻召回重新出发")
    val WORK_CAREER = Def("work_career", Type.LONG, 0L, "打工方向", "打工的职业方向，1 到 8，0=自动；时长档位每轮按实时读数选", range = 0L..99L)
    val HIRE_ALERT_ON = b("hire_alert_on", false, "被雇佣提醒", "确认被好友雇走且进度到 71% 时提醒；开了「增强识别」后，亲手开的打工也会提醒。自动召回开着时不提醒")
    val RECALL_ON = b("recall_on", true, "被雇走时自动召回", "确认是被好友雇走、不是自己开的打工，且进度到 71% 时自动召回")
    val RECALL_MODE = Def("recall_mode", Type.STRING, "best_split", "召回时机", "best_split=进度到 71% 再召回；immediate=一发现立刻召回", choices = listOf("best_split", "immediate"))
    val RECALL_EXTERNAL_ON = b("recall_external_on", false, "增强识别", "被雇佣时模块偶尔认不出来、就不会召回。打开后模块不再核对通知：只要宠物在打工、这趟工又不是模块开的，就按上面选的时机召回。注意：你自己在 QQ 里亲手开的工也会被召回")
    val HIRE_ON = b("hire_on", false, "开工雇佣好友", "开工时雇佣一个好友，优先挑加成最高的，不能雇就换下一个")
    val HIRE_FEED_MODE = Def(
        "hire_feed_mode", Type.STRING, "off", "雇佣后自动喂食",
        "每次雇佣成功后用自己的饼干喂好友，不占照顾好友次数。off=关闭，fixed=固定数量，target=按饱食度",
        choices = listOf("off", "fixed", "target"),
    )
    val HIRE_FEED_COUNT = i("hire_feed_count", 1, "每次喂几块饼干", "固定数量模式下每次雇佣最多喂几块，喂饱即停", 1L..10L)
    val HIRE_FEED_TARGET = i("hire_feed_target", 80, "目标饱食度", "按饱食度喂食时，达到这个百分比就停", 1L..100L)
    val SCHEDULE_JSON = Def("schedule_json", Type.STRING, "", "自定义排班", "整份排班的数据，干活方式选排班时生效")

    // —— v2 新增 ——
    val GOLD_RESERVE = i("gold_reserve", 300, "金币预留", "交学费后金币仍要至少剩这个数", 0L..100_000L)
    val ATTR_LOSS_BUDGET = i("attr_loss_budget", 0, "今日可亏金币", "只对最优调度的属性优先有用：今天为了上课最多可以净花掉多少金币，期末金币底线改成早上金币减这个数，但不会低于金币预留；0=一分不亏，是默认", 0L..100_000L)
    val STAMINA_FLOOR = i("stamina_floor", 30, "体力地板", "低于此值先喂食", 0L..100L)
    val CLEAN_FLOOR = i("clean_floor", 30, "清洁地板", "低于此值先洗澡", 0L..100L)
    val MOOD_ADV_FLOOR = i("mood_adv_floor", 30, "低心情自动冒险恢复", "宠物心情低于此值时，在下一趟学习/打工前自动穿插一趟短冒险恢复心情（0=关闭，30分钟内最多触发一次）", 0L..90L)
    val FEED_FULL_ON = b("feed_full_on", false, "饱食不足马上喂", "照顾检查时只要饱食没满就喂到满，不等低于体力地板；食物不够或喂食被临时禁止时照旧跳过")
    val AUTO_BUY = b("auto_buy_supplies", true, "自动补货", "饼干/香皂用完自动用金币买 10 个")
    val HIRE_MAX = i("hire_max", -1, "每日雇佣次数", "雇佣开工每天最多多少次", -1L..1_000_000L)
    val PK_ON = b("pk_on", true, "任务中顺带 PK", "主任务进行中随机顺带打 PK，只挑比自己弱的；输了拉不拉黑看「PK 输了拉黑对方」")
    val PK_BLACKLIST_ON_LOSS = b("pk_blacklist_on_loss", true, "PK 输了拉黑对方", "PK 输了就把对方排除出互动：黑名单模式下加进互动名单，白名单模式下从互动名单移除，之后不再和他 PK；关掉后输了也不处理")
    val PK_MAX = i("pk_max", 10, "每日 PK 上限", "-1=不限", -1L..1_000_000L)
    val SETTLE_VIEW_ON = b("settle_view_on", true, "读结算明细", "任务到期后读奖励明细，计入今日收益并用于判疲劳")
    val LEARN_REWARDS_ON = b("learn_rewards_on", true, "用实收校准收益", "目录不报金币时，按职业和时长用过去真实拿到的金币参与择优（按满档还原，雇佣工单独记账），有一次实收就能用")
    val PROGRESS_ON = b("progress_on", true, "读任务叙事", "任务进行中读一次进度，主页显示宠物正在做什么")
    val ENCOURAGE_TIMES = i("encourage_times", 1, "自动鼓励次数", "每次学习或打工开始后自动鼓励几次，冒险不支持；0=不鼓励", 0L..10L)
    val MAIL_CHECK_ON = b("mail_check_on", false, "信箱可领提醒", "信箱列表没有已领标志，看不出能不能领，所以不再按附件数提醒；能不能领以信箱一键领取的结果为准")
    val CHECKIN_FOOD_ON = b("checkin_food_on", true, "每日签到领食物", "每天领一次签到送的食物，今天领过就不再领")
    val MAIL_CLAIM_ON = b("mail_claim_on", true, "信箱一键领取", "信箱有附件时一键全部领取，没有可领的就跳过", exp = true)
    val COINBAG_ON = b("coinbag_on", true, "自动领福袋", "自己名下的、好友头像上的福袋都自动领")
    val COINBAG_MAX = i("coinbag_max", -1, "每日领福袋上限", "-1=不限，是默认；正数是每天最多领几个", -1L..1_000_000L)
    val COINBAG_EVERY_MIN = i("coinbag_every_min", 5, "福袋扫描间隔", "每隔多少分钟扫一次有没有新福袋；到点准时扫，不等手头的任务结束；默认 5 分钟", 1L..60L)
    val COINBAG_SHARE_DOUBLE_ON = b("coinbag_share_double_on", false, "福袋分享金币翻倍", "领完支持翻倍的福袋时，自动静默向指定好友发送分享卡片并领取额外翻倍金币（默认关闭）")
    val COINBAG_SHARE_TARGET_UIN = Def("coinbag_share_target_uin", Type.STRING, "", "福袋分享好友 QQ", "福袋分享翻倍发送卡片的目标好友 QQ 号")
    val COINBAG_SHARE_TARGET_NAME = Def("coinbag_share_target_name", Type.STRING, "", "福袋分享好友昵称", "福袋分享翻倍目标好友的保存昵称")
    val SVIP_GIFT_ON = b("svip_gift_on", false, "每日领 SVIP 礼包", "每天自动领取 QQ SVIP 每日礼包（点券、饼干等）；不是 SVIP 或今天已领过会跳过")
    val DIARY_LIKE_ON = b("diary_like_on", false, "日记点赞", "每天给最近几篇日记点赞；已经点过的服务器不会理会，不会重复计")
    val DAILY_ITEM_ON = b("daily_item_on", false, "每日领学习道具", "每天领一次免费学习道具（高钙奶×1，出门学习可用）；已经领过会跳过")
    val DAILY_SHARE_ON = b("daily_share_on", false, "自动每日分享", "按手机本地时间每天 00:10 起，每小时第 10 分钟后台检查一次每日分享并自动领取；当天领完即停，次日 00:10 自动恢复")
    val DAILY_SHARE_TARGET_UIN = Def("daily_share_target_uin", Type.STRING, "", "每日分享好友 QQ", "每日分享发送卡片的目标好友 QQ 号")
    val DAILY_SHARE_TARGET_NAME = Def("daily_share_target_name", Type.STRING, "", "每日分享好友昵称", "每日分享目标好友的保存昵称")
    // —— 好友名片赞（独立于宠物托管主开关，支持同 QQ 切号按账号独立名单）——
    val PROFILE_LIKE_ON = b("profile_like_on", false, "自动名片赞", "每天按设定时间自动给当前登录 QQ 已勾选的好友点满名片赞（普通 10 次 / SVIP 20 次），独立于宠物托管主开关")
    val PROFILE_LIKE_AT_MIN = i("profile_like_at_min", 8 * 60 + 30, "自动点赞时间", "每天自动名片赞的触发时间（当天第几分钟，默认 08:30，底层自动附加 30~240 秒随机抖动）", 0L..1439L)
    val PROFILE_LIKE_TARGETS = Def("profile_like_targets", Type.STRING, "", "名片赞好友名单", "按 QQ 号隔离的已勾选点赞好友名单（JSON 映射：账号UIN → 好友UIN列表）")
    val QUICK_SPARK_TARGETS = Def("quick_spark_targets", Type.STRING, "", "快捷踩踩多号名单", "按 QQ 号隔离的一键踩踩专属好友名单（JSON 映射：账号UIN → 好友UIN列表）；某账号留空时回退沿用宠物好友列表与火花名单")
    val DAILY_SPARK_ON = b("daily_spark_on", false, "定时自动踩一踩", "每天按设定时间自动执行一轮踩一踩（独立于宠物托管主开关；已配专属多号名单的账号优先按专属名单踩，未配账号沿用宠物好友列表）")
    val DAILY_SPARK_AT_MIN = i("daily_spark_at_min", 8 * 60 + 20, "定时踩踩时间", "每天定时自动踩一踩的触发时间（当天第几分钟，默认 08:20，底层自动附加随机抖动并与名片赞/每日分享错峰）", 0L..1439L)
    val QQ_QUICK_ENTRY_ON = b("qq_quick_entry_on", true, "QQ 首页快捷入口", "在 QQ 消息页顶部加号左侧显示快捷入口图标，点开即可一键执行名片赞、踩踩、分享好友、签到领食物与领取学习道具")
    val AD_GIFT_ON = b("ad_gift_on", false, "每日广告福利", "每天领取一次每日广告福利")
    val AD_COIN_ON = b("ad_coin_on", false, "结算广告金币", "打工结算后自动领取结算页的广告金币")
    val AD_BACKGROUND_CLAIM_ON = b("ad_background_claim_on", false, "后台领取广告奖励", "跳过广告播放直接上报完成领取；属于伪造广告曝光，可能触发账号风控或封禁，默认关（正常播放后领取）")
    val AD_SWEEP_MAX = i("ad_sweep_max", 500, "历史广告补领每次扫描条数", "每次补领最多扫描多少条出门记录，0=不限（一直扫到最早一条），默认 500", 0L..2000L)
    val AD_SWEEP_KIND = Def(
        "ad_sweep_kind",
        Type.STRING,
        "all",
        "历史广告补领范围",
        "选择补领哪些已完成的出门记录结算广告：all=打工+学习（默认）、work=仅打工、study=仅新版学习",
        choices = listOf("all", "work", "study"),
    )
    val WORK_ITEM_ON = b("work_item_on", false, "打工自动用加成道具", "每趟打工开始后自动用一瓶打工加成道具（元气美式/波波奶茶等，每杯+500金币）；背包里没有就跳过")
    val STUDY_ITEM_ON = b("study_item_on", false, "学习自动用加成道具", "每趟学习开始后自动用一瓶学习加成道具（高钙奶/咕噜酸奶等，每杯+1属性）；每趟限 1 杯，背包里没有就跳过")
    val FRIEND_CARE_ON = b("friend_care_on", false, "替好友喂食洗澡", "好友体力或清洁低于阈值时，用自己的饼干、香皂帮他喂食洗澡")
    val FRIEND_CARE_MAX = i("friend_care_max", 10, "每天最多帮几次", "喂食和洗澡合计次数；-1=不限", -1L..1_000_000L)
    val FRIEND_CARE_FLOOR = i("friend_care_floor", 60, "好友低于多少才帮", "好友体力/清洁低于此值才动手", 0L..100L)
    val FRIEND_ONECLICK_ON = b("friend_oneclick_on", false, "好友一键照顾", "对需要照顾的好友用一键照顾，道具不够时服务器自动花金币补")
    val FRIEND_ONECLICK_MAX = i("friend_oneclick_max", 3, "每日一键照顾上限", "每次可能花金币；-1=不限", -1L..1_000_000L)
    val DAILY_REPORT_ON = b("daily_report_on", true, "每日报告", "每天零点生成昨日报告，含次数、时长、金币净变化和奖励")

    // —— 2026-10-15 协议实测后新增 ——
    val SETTLE_CLAIM_ON = b("settle_claim_on", true, "到期发领奖包", "任务到期时像人在页面一样点一下领奖")
    val ATTR_READ_ON = b("attr_read_on", true, "读属性与战力", "每小时读一次力量、智力、魅力，主页显示，PK 挑对手也用它")
    val EXP_READ_ON = b("exp_read_on", true, "读每日经验", "每小时读一次今日经验、上限和子任务进度，主页显示")
    val PK_MARGIN = i("pk_margin", 83, "PK 战力余量", "只挑战力不超过我方百分之 N 的对手（PK 白名单指定的好友不受此限）", 50L..10_000L)
    val SPARK_ON = b("spark_on", false, "每天自动踩好友", "每天把好友列表里的宠物好友各踩一次，陌生人不踩，火花名单排除的人除外（白名单模式只踩名单里的人）；每轮最多踩几人见下一项")
    val SPARK_MAX = i("spark_max", -1, "每日踩踩上限", "踩好友加回踩合计的每日总上限；-1=不限，是默认", -1L..1_000_000L)
    val SPARK_PER_ROUND = i("spark_per_round", 6, "每轮最多踩几人", "每 5 分钟一轮，一轮最多踩几人；默认 6 人", 1L..30L)
    val SPARK_REMIND_ON = b("spark_remind_on", false, "火花快清零提醒", "不在火花名单排除范围内的好友，火花待重燃且已断 5 天时提醒，连续 7 天不互踩就会清零", exp = true)
    val SPARK_TONIGHT_ON = b("spark_tonight_on", false, "火花今晚熄灭提醒", "到设定时刻，还在燃但今天还没双向互踩的好友会收到一条提醒，过 24 点火花熄灭进入待重燃。一天最多一次，互踩完自动撤，读不到数据不提醒。与快清零提醒互相独立", exp = true)
    val SPARK_TONIGHT_AT = i("spark_tonight_at", 21 * 60, "火花提醒时间", "提醒时刻，按手机本地时间，默认 21:00", 0L..1439L)
    val SPARK_RETURN_ON = b("spark_return_on", false, "回踩访客", "今天踩了你的人当天回踩一次，每人每天一次，火花名单排除的人除外。自动踩开着时只管非好友访客，好友已在每日自动踩里；自动踩关着时好友访客也算")
    val PAT_ON = b("pat_on", false, "自动摸好友", "每天把好友的宠物各摸一次，好友心情 +2；火花名单排除的人不摸（白名单模式只摸名单里的人）")
    val PAT_SPARK_ONLY = b("pat_spark_only", false, "只摸有火花的好友", "只摸火花列表里的好友，普通好友不摸")
    val HIRED_POLL_ON = b("hired_poll_on", true, "检查是否被雇佣", "每 10 分钟看一次通知找“雇佣了”，用来提醒被雇佣；关掉后不再定时看，但自动召回需要确认被雇佣时仍会现拉一次通知")
    val FEED_PUSH_ON = b("feed_push_on", false, "喂完通知好友", "替好友喂食成功后给对方发一条通知，在页面里亲手喂会自动发，替人喂不会")
    // —— 2026-10-16 v2.1：后台保活与节奏 ——
    val ALARM_CLOCK_ON = b("alarm_clock_on", false, "强力唤醒", "长间隔唤醒改用系统闹钟级别，息屏省电下也准点；状态栏会出现闹钟图标，锁屏会显示下一个闹钟")
    val SCREEN_PAUSE_ON = b("screen_pause_on", false, "息屏时暂停", "屏幕熄灭期间不发任何请求：不派新活、不照顾、不轮询，到期的任务也先不结算")
    val NOTIFY_OPEN = Def("notify_open", Type.STRING, "qq", "点通知打开", "点开模块发的通知（常驻、提醒）时打开哪个应用：qq=QQ（默认，与一直以来的行为相同）；app=模块主界面", choices = listOf("qq", "app"))
    val NIGHT_PAUSE_ON = b("night_pause_on", true, "夜间暂停", "在设定的夜间时段不发任何请求：不派新活、不照顾、不轮询，到期的任务也先不结算（默认开启 01:30–06:30，降低 24 小时连续发包风控）")
    val NIGHT_PAUSE_START = i("night_pause_start", 90, "夜间暂停开始", "夜间暂停从几点开始，按手机本地时间，默认 01:30；开始晚于结束就是跨过零点，比如 23:00 到 02:00", 0L..1439L)
    val NIGHT_PAUSE_END = i("night_pause_end", 390, "夜间暂停结束", "夜间暂停到几点结束，按手机本地时间，默认 06:30", 0L..1439L)
    // 键名沿用 short_adv_gap_s（已存的值不丢）：2026-10-16 起语义推广为所有主任务的间隔，默认 10 秒
    val SHORT_ADV_GAP_S = i("short_adv_gap_s", 10, "任务间隔", "一件任务做完后，隔多少秒再开始下一件；默认 10 秒，0 表示一件接一件不停", 0L..3600L)
    val SETTLE_BUFFER_S = i("settle_buffer_s", 5, "结算等待", "任务时间到了之后，等多少秒再去结算；设得太小，服务器可能还没结清而拒绝", 0L..300L)
    val LOG_KEEP_DAYS = i("log_keep_days", 3, "日志保留天数", "按天的日志文件保留几天，含今天，1 到 14", 1L..14L)

    // —— 开职业与职业树自动解锁 ——
    val CAREER_TARGET = Def(
        "career_target", Type.STRING, "all_in_one", "开职业目标",
        "开职业模式的冲刺目标：hidden=三隐藏（武术家/梦境旅人/大明星）；master=万象宗师（三属性各满 2500）；all_in_one=一条龙（先开齐三隐藏，再自动续冲万象宗师）",
        choices = listOf("hidden", "master", "all_in_one"),
    )
    val CAREER_AFTER_DONE = Def(
        "career_after_done", Type.STRING, "prev", "开完职业后",
        "开职业目标达成后的动作：prev=切回进入前的模式；preset=切到最优排班；auto=切到最优调度；only=切到只冒险；custom=切到自定义排班；notify=仅通知并保持待机",
        choices = listOf("prev", "preset", "auto", "only", "custom", "notify"),
    )
    val CAREER_PREV_MODE = Def(
        "career_prev_mode", Type.STRING, "auto", "进入开职业前的模式",
        "内部记录：切入「开职业」前所使用的干活模式，供开完职业后「切回原模式」使用",
        choices = listOf("preset", "auto", "only", "custom", "mix", "work"),
    )
    val CAREER_HIDDEN_PUSH_TIRED = b(
        "career_hidden_push_tired", false, "三隐藏疲惫仍继续学",
        "仅对三隐藏一层开职业生效：开启后即使过了学习停课线，只要金币高于预留，仍选最短目标属性课继续刷点亮；默认关（遵守停课线并转去赚钱）",
    )
    val JOB_AUTO_UNLOCK_ON = b(
        "job_auto_unlock_on", false, "职业树自动解锁",
        "满足职业树晋升条件且金币安全时自动消耗金币解锁职业（单次可能消耗 1,000～80,000+ 金币，默认关；首次开启需确认）",
    )
    val JOB_AUTO_UNLOCK_SCOPE = Def(
        "job_auto_unlock_scope", Type.STRING, "target", "自动解锁范围",
        "target=仅解锁当前「开职业」冲刺目标（最小权限，默认）；all=全模式自动解锁职业树 1~4 层与万象宗师",
        choices = listOf("target", "all"),
    )
    val JOB_UNLOCK_MAX_SINGLE = i("job_unlock_max_single", 0, "单次解锁金币上限", "单次自动解锁允许消耗的最高金币数（0=不限，仍受金币预留保护）", 0L..1_000_000L)
    val JOB_UNLOCK_MAX_DAILY = i("job_unlock_max_daily", 0, "每日解锁金币上限", "每天自动解锁累计允许消耗的最高金币数（0=不限，跨天清零）", 0L..5_000_000L)

    // —— 一键冲榜（周榜工分/学分冲刺）——
    val RANK_TRACK = Def(
        "rank_track", Type.STRING, "work", "冲榜赛道",
        "work=工分榜，study=学分榜。周日新开启默认冲下周，周一至周六优先 45 分钟档，冲榜周周日按剩余时间补短工或短课，预留 2 分钟结算。",
        choices = listOf("work", "study"),
    )
    val RANK_AFTER_DONE = Def(
        "rank_after_done", Type.STRING, "prev", "定榜后自动切换",
        "周日 22:00 定榜，22:01 执行所选操作。prev=切回进入冲榜前的模式，preset=最优排班，auto=最优调度，only=只冒险，custom=自定义排班，notify=仅通知并保持待机",
        choices = listOf("prev", "preset", "auto", "only", "custom", "notify"),
    )
    val RANK_PREV_MODE = Def(
        "rank_prev_mode", Type.STRING, "auto", "进入冲榜前的模式",
        "内部记录：切入「冲榜」前所使用的干活模式，供周日定榜后「切回原模式」使用",
        choices = listOf("preset", "auto", "only", "custom", "mix", "work"),
    )
    val RANK_PK_ON = b(
        "rank_pk_on", false, "冲榜期间顺便打 PK",
        "默认关闭（冲榜周专注刷分不干扰节奏）；开启后冲榜期间按常规 PK 设置照常顺带打 PK",
    )
    val RANK_TURBO_ON = b(
        "rank_turbo_on", false, "极致冲榜",
        "冲榜模式下启用极致衔接提速（1.2s 结算缓冲、强力闹钟唤醒、90s 静默禁区、杂事与历史后置、合并照顾与精简读包、跳过结算广告，每轮衔接压缩至 3~5s）；默认关闭，开启风险由用户自行判断",
    )
    val RANK_TARGET_WEEK = i(
        "rank_target_week", 0, "冲榜目标周周一",
        "内部记录：本次冲榜锁定的目标周周一本地日号（0=按当前日期自动判定：周日切入自动卡分冲下周，周一至周六切入立即冲本周）",
        0L..100_000L,
    )

    // —— 定时自动切回模式（冲榜 / 自定义排班等到点自动切回目标模式）——
    val MODE_RETURN_AT = Def(
        "mode_return_at", Type.LONG, 0L, "到点自动切回时刻",
        "到达该毫秒时间戳后自动把干活模式切换为 mode_return_to（0=关闭）",
        range = 0L..Long.MAX_VALUE,
    )
    val MODE_RETURN_TO = Def(
        "mode_return_to", Type.STRING, "", "到点自动切回目标模式",
        "定时切回触发后切换到的模式键（空串=未设置）",
        choices = listOf("", "preset", "auto", "only", "custom", "career", "card", "mix", "work"),
    )
    val MODE_RETURN_FROM = Def(
        "mode_return_from", Type.STRING, "", "定时切回绑定原模式",
        "内部记录：该定时切回绑定的当前模式，用户提前手动切换其它模式时自动失效",
        choices = listOf("", "rank", "custom", "preset", "auto", "career", "card", "only", "mix", "work"),
    )

    // —— 大小号联动（区分大号配置与小号配置）——
    val LINK_ON = b("link_on", false, "大小号联动", "开启后按所选大号与小号配置执行联动")
    val LINK_ROLE = Def(
        "link_role", Type.STRING, "", "当前账号配置",
        "选择当前账号在联动中的身份：main=大号配置（仅生效信任小号与召回保护）；alt=小号配置（仅生效目标大号与雇佣/送败）；空=兼容旧配置自动推断",
        choices = listOf("", "main", "alt"),
    )
    val LINK_MAIN_UIN = Def("link_main_uin", Type.STRING, "", "目标大号 QQ", "指定雇佣 PK 保镖、强约束雇佣打工与送败的目标大号 QQ 号（自动拦截自指）")
    val LINK_MAIN_NAME = Def("link_main_name", Type.STRING, "", "目标大号昵称", "目标大号的保存昵称")
    val LINK_PK_HIRE_ON = b("link_pk_hire_on", true, "每天雇大号 PK", "联动开启后每天优先雇佣指定大号当保镖打 PK（不依赖普通顺带 PK 开关，同步计入每日 PK 次数）")
    val LINK_PK_HIRE_TARGET = i("link_pk_hire_target", 5, "每天雇大号 PK 次数", "每天最多雇佣大号当保镖打多少场 PK（默认 5 次）", 1L..20L)
    val LINK_PK_CYCLE_REHIRE_ON = b(
        "link_pk_cycle_rehire_on", false, "每次打完自动解雇重雇（刷佣金）",
        "开启后前 N-1 次雇大号 PK 每打 1 场立刻取消雇佣，下轮重新付费雇佣刷满佣金；关闭则沿用原有合约免费复用逻辑",
    )
    val LINK_PK_FILL_TEN_ON = b(
        "link_pk_fill_ten_on", true, "末次雇佣打满 10 场收益 PK",
        "循环解雇重雇开启时，最后一次付费雇佣暂不解雇，免费复用连打到今日满 10 场收益 PK 后再取消雇佣并进入送败",
    )
    val LINK_WORK_HIRE_ON = b("link_work_hire_on", true, "雇大号打工（强约束）", "打工强制雇佣指定大号：雇佣不成功绝不独自开工、绝不换其他好友；冲榜模式自动挂起防卡死")
    val LINK_WORK_WAIT_POLICY = Def(
        "link_work_wait_policy", Type.STRING, "wait", "大号不可雇时策略",
        "wait=严格等待大号空闲（阶梯退避 2→3→5 分钟）；other_task=等待期间改做学习或冒险，绝不独自打工",
        choices = listOf("wait", "other_task"),
    )
    val LINK_WORK_CAP_FALLBACK = b(
        "link_work_cap_fallback", true, "大号达上限后按原计划跑",
        "仅当大号达到今日被雇时间或次数上限时，当天放行小号按原本计划正常打工，次日零点自动恢复强约束；大号仅暂忙时仍严格等待",
    )
    val LINK_PK_LOSE_ON = b("link_pk_lose_on", true, "每天输给大号 PK", "每天主动向指定大号发起 PK 送败，绕过战力/名单/次数限制且双层防拉黑保护")
    val LINK_PK_LOSE_TARGET = i("link_pk_lose_target", 3, "每天输给大号次数", "每天确认输给大号的 PK 场次（默认 3 次；连赢 3 场自动熔断）", 1L..10L)
    val LINK_PK_LOSE_TIMING = Def(
        "link_pk_lose_timing", Type.STRING, "after_reward", "送败时机",
        "after_reward=打完每日收益 PK 后再送败（未开普通 PK 时自动下调门槛防死锁）；anytime=雇大号 PK 完成后即可送败",
        choices = listOf("after_reward", "anytime"),
    )
    val LINK_PARTNER_UINS = Def("link_partner_uins", Type.STRING, "", "信任的联动伙伴", "大号侧/互雇保护名单（逗号分隔 QQ 号）：被名单里的联动小号及目标大号雇佣打工时按下方策略召回")
    val LINK_PARTNER_RECALL_MODE = Def(
        "link_partner_recall_mode", Type.STRING, "best_split", "被联动伙伴雇佣时召回",
        "best_split=进度到 71% 再召回（默认，防止秒召回作废小号打工）；none=不召回让伙伴干完；follow=跟随全局召回设置",
        choices = listOf("best_split", "none", "follow"),
    )

    // —— v2701 新版出门：打工委托自动刷新 / 加速沙漏自动使用 / 学习结算广告 ——
    val WORK_REFRESH_ON = b(
        "work_refresh_on", false, "打工委托自动刷新",
        "v2701 打工开工前按策略自动刷新委托；关闭时仍可在当前 4 张委托中择优，不消耗任何刷新",
    )
    val WORK_REFRESH_FREE_ON = b(
        "work_refresh_free_on", true, "优先用免费刷新",
        "允许优先使用每日免费刷新次数",
    )
    val WORK_REFRESH_TICKET_ON = b(
        "work_refresh_ticket_on", false, "允许用刷新券",
        "免费次数用完后允许使用背包中的委托刷新券（疲劳期除工分策略外自动停用，绝不自动购买）",
    )
    val WORK_OFFER_STRATEGY = Def(
        "work_offer_strategy", Type.STRING, "net_gold_hr", "委托选单策略",
        "net_gold_hr=净时薪金币（扣体力饼干与清洁香皂成本）；max_gold=单次总金币最高；points_hr=时薪工分最高；balanced=品质与净时薪均衡",
        choices = listOf("net_gold_hr", "max_gold", "points_hr", "balanced"),
    )
    val WORK_REFRESH_MIN_QUALITY = Def(
        "work_refresh_min_quality", Type.STRING, "gold", "达标停刷品质",
        "any=不限；blue=蓝；purple=紫；gold=金；red=红；命中任一达标可做委托立即停刷",
        choices = listOf("any", "blue", "purple", "gold", "red"),
    )
    val WORK_REFRESH_MAX_TICKETS = i(
        "work_refresh_max_tickets", 3, "单轮最多用券",
        "单次开工最多使用几张刷新券（0=本轮不用券）",
        0L..20L,
    )
    val WORK_REFRESH_TICKET_RESERVE = i(
        "work_refresh_ticket_reserve", 5, "刷新券保留底线",
        "刷新券持有量不高于此底线时停止用券",
        0L..999L,
    )
    val WORK_ALLOW_MOOD_COST = b(
        "work_allow_mood_cost", false, "允许耗心情长单",
        "允许选择扣减心情的 240 分钟长单；关闭时默认过滤，4 张全扣心情时优先刷新，无刷新再兜底",
    )
    val AD_STUDY_ON = b(
        "ad_study_on", false, "学习结算广告奖励",
        "v2701 新版学习（6100_10_*）结算后自动领取激励广告奖励（rewardType=63）",
    )
    val HOURGLASS_ON = b(
        "hourglass_on", false, "自动使用加速沙漏",
        "任务进行中自动使用背包里的加速沙漏缩短剩余时长（仅自家非被雇学工，不增加额外疲劳）",
    )
    val HOURGLASS_SCOPE = Def(
        "hourglass_scope", Type.STRING, "work", "沙漏适用范围",
        "work=仅打工；study=仅学习；both=打工与学习（冒险无加速入口，不生效）",
        choices = listOf("work", "study", "both"),
    )
    val HOURGLASS_STRATEGY = Def(
        "hourglass_strategy", Type.STRING, "min_remain", "沙漏使用策略",
        "anti_overflow=防恢复溢出（满仓暂停恢复时用 1 颗重启倒计时）；min_remain=剩余达指定时长时用；rank_only=仅冲榜模式用；burn_all=有库存就用（防尾部浪费）；fill_task=能堆满才秒结（可用沙漏能直接把当前项目一口气堆满秒结才用，堆不满则不用）",
        choices = listOf("anti_overflow", "min_remain", "rank_only", "burn_all", "fill_task"),
    )
    val HOURGLASS_FATIGUE_MODE = Def(
        "hourglass_fatigue_mode", Type.STRING, "anti_overflow", "疲劳期沙漏策略",
        "anti_overflow=仅防满仓溢出（默认，未疲劳满档期全力加速，疲劳期停用批量消耗、仅满仓暂停恢复时用 1 颗防溢出，冲榜豁免）；pause=疲劳期完全停用（冲榜豁免）；allow=疲劳期照常使用",
        choices = listOf("anti_overflow", "pause", "allow"),
    )
    val HOURGLASS_MIN_REMAIN_MIN = i(
        "hourglass_min_remain_min", 30, "触发最短剩余时长",
        "按剩余时长策略下，任务剩余不少于此分钟数时才触发使用沙漏",
        5L..240L,
    )
    val HOURGLASS_RESERVE = i(
        "hourglass_reserve", 0, "沙漏保留底线",
        "沙漏可用数量不高于此底线时停止使用",
        0L..999L,
    )
    val HOURGLASS_MAX_PER_TASK = i(
        "hourglass_max_per_task", 10, "单趟最多用沙漏",
        "单趟任务最多使用多少颗沙漏（0=不限，仍受服务端单趟上限约束）",
        0L..50L,
    )

    // —— 疲劳后动作（支持 8h 疲劳线与 12h 重度疲劳线双档接管，优先级仅低于冲榜与手动纪念册模式） ——
    val FATIGUE_ACTION = Def(
        "fatigue_action", Type.STRING, "none", "8h 疲劳线后动作",
        "none=跟随原模式；study_unfinished=满 8 小时疲劳后自动扫描并补修各学园未结课课程拿结课属性奖励；collect_cards=满 8 小时疲劳后自动转刷成长纪念册；adventure=满 8 小时疲劳后自动转去冒险",
        choices = listOf("none", "study_unfinished", "collect_cards", "adventure"),
    )
    val HEAVY_FATIGUE_ACTION = Def(
        "heavy_fatigue_action", Type.STRING, "none", "12h 重度疲劳线后动作",
        "none=延续当前（8h 有设则沿用，否则跟随原模式）；study_unfinished=满 12 小时重度疲劳（一折）后自动补修未结课课程；collect_cards=满 12 小时重度疲劳后自动转刷成长纪念册；adventure=满 12 小时重度疲劳后自动转去冒险",
        choices = listOf("none", "study_unfinished", "collect_cards", "adventure"),
    )
    val FATIGUE_STUDY_ATTR = Def(
        "fatigue_study_attr", Type.STRING, "auto", "疲劳补修课程属性",
        "auto=自动（只要未结课有结课奖励的课程都自动学）；力量/智力/魅力=仅补修对应属性的未结课课程",
        choices = listOf("auto", "力量", "智力", "魅力"),
    )

    // —— 纪念册收集模式（支持打工职业纪念卡 / 学习成长纪念册 / 全部双轨切换） ——
    val CARD_TRACK = Def(
        "card_track", Type.STRING, "work", "纪念册收集类型",
        "work=打工职业纪念卡；study=学习成长纪念册（每门课纪念/珍藏/鎏金三档 0/3 与毕业证书）；both=全部双轨（先清学习纪念册，再刷职业纪念卡）",
        choices = listOf("work", "study", "both"),
    )
    val CARD_CAREER = Def(
        "card_career", Type.LONG, 0L, "纪念册目标职业",
        "0=不指定职业（自动巡检全部未集齐的已解锁职业）；1..8=仅收集指定职业线的纪念卡",
        range = 0L..99L,
    )
    val CARD_SCHOOL_STAGE = i(
        "card_school_stage", 0, "学习纪念册目标学园",
        "0=不指定学园（自动巡检全部已解锁学园）；1=初级学园、2=中级学园、3=高级学园、4=进修学院",
        0L..10L,
    )
    val CARD_SCHOOL_GRADE = i(
        "card_school_grade", 0, "学习纪念册目标年级",
        "0=不指定年级（自动巡检所选学园全部已解锁年级）；1..16=仅收集指定年级（如一年级、二年级）",
        0L..16L,
    )
    val CARD_STUDY_ATTR = Def(
        "card_study_attr", Type.STRING, "auto", "学习纪念册属性筛选",
        "auto=全部属性自动收集；力量/智力/魅力=仅收集对应属性课程的三档纪念卡（纪念/珍藏/鎏金）",
        choices = listOf("auto", "力量", "智力", "魅力"),
    )
    val CARD_STUDY_GRADUATE_ON = b(
        "card_study_graduate_on", true, "未毕业继续修学分冲毕业证",
        "当学园年级课程三档纪念卡均已集齐但尚未毕业时，自动修最高学分课拿毕业证书并解锁下一年级/学园；关闭则只收集课程纪念卡",
    )
    val CARD_STRATEGY = Def(
        "card_strategy", Type.STRING, "shortest", "职业纪念卡选单策略",
        "shortest=最短耗时优先（10分钟最快抽卡）；most_missing=缺卡最多优先（0/3 先做）；net_gold=兼顾净时薪金币",
        choices = listOf("shortest", "most_missing", "net_gold"),
    )
    val CARD_FREE_REFRESH = b(
        "card_free_refresh", true, "全集齐时用免费刷新",
        "当前职业 4 张委托均已集齐且图鉴未满时，自动消耗每日免费刷新换池",
    )
    val CARD_TICKET_REFRESH = b(
        "card_ticket_refresh", false, "全集齐时用刷新券",
        "当前职业 4 张委托均已集齐且图鉴未满时，允许消耗委托刷新券换池（复用保留底线与单轮上限）",
    )
    val CARD_AFTER_DONE = Def(
        "card_after_done", Type.STRING, "prev", "纪念册集齐后动作",
        "prev=切回原模式；preset=最优排班；auto=最优调度；only=只冒险；custom=排班；notify=仅提醒保持待机",
        choices = listOf("prev", "preset", "auto", "only", "custom", "notify"),
    )
    val CARD_PREV_MODE = Def(
        "card_prev_mode", Type.STRING, "auto", "纪念册前原模式",
        "切入「纪念册」模式前正在使用的模式，用于集齐后自动切回",
        choices = listOf("preset", "auto", "only", "custom", "mix", "work"),
    )

    // —— 特殊功能（非 QQ 宠物）：自动抢红包 ——
    val RED_PACKET_ON = b(
        "red_packet_on", false, "自动抢红包",
        "特殊功能（非QQ宠物）：开启后后台监听群聊与好友私聊红包，按名单与延迟规则自动拆包",
    )
    val RED_PACKET_LIST_MODE = Def(
        "red_packet_list_mode", Type.STRING, "wl", "抢红包名单模式",
        "wl=白名单（只抢勾选的群聊和好友，空=全不抢）；bl=黑名单（不抢勾选的群聊和好友，空=全抢）",
        choices = listOf("wl", "bl"),
    )
    val RED_PACKET_GROUPS = Def(
        "red_packet_groups", Type.STRING, "", "抢红包群聊名单",
        "已勾选的群聊群号列表（逗号分隔）",
    )
    val RED_PACKET_FRIENDS = Def(
        "red_packet_friends", Type.STRING, "", "抢红包好友名单",
        "已勾选的好友 QQ 号列表（逗号分隔）",
    )
    val RED_PACKET_SKIP_SELF = b(
        "red_packet_skip_self", true, "不抢自己发的红包",
        "默认跳过自己发出的红包，避免自抢",
    )
    val RED_PACKET_NORMAL_ON = b(
        "red_packet_normal_on", true, "普通及拼手气红包",
        "自动领取普通红包、拼手气红包及给自己的专属红包（他人专属自动跳过）",
    )
    val RED_PACKET_PASSWORD_ON = b(
        "red_packet_password_on", true, "口令红包",
        "收到文字口令红包时先发送口令文本再拆包；若被禁言发口令失败则自动取消拆包",
    )
    val RED_PACKET_VOICE_ON = b(
        "red_packet_voice_on", false, "语音红包提醒",
        "语音红包需真人录音通过腾讯语音识别，无法后台免录音直拆；开启后收到语音红包立刻弹系统通知，点击直达原消息手动按住抢",
    )
    val RED_PACKET_KEYWORD_FILTER_ON = b(
        "red_packet_keyword_filter_on", true, "开启关键词过滤",
        "识别到红包标题/祝福语或口令命中过滤关键词时自动跳过不抢",
    )
    val RED_PACKET_FILTER_KEYWORDS = Def(
        "red_packet_filter_keywords", Type.STRING,
        io.github.juwanhwang.autoqqpet.optimizer.RedPacketPolicy.DEFAULT_FILTER_KEYWORDS,
        "抢红包过滤关键词",
        "命中任意关键词时不抢（逗号分隔）",
    )
    val RED_PACKET_NOTIFY_ON = b(
        "red_packet_notify_on", true, "领取成功系统通知",
        "抢到红包后在系统通知栏显示领取结果，点击直接打开 QQ 并定位到原红包消息",
    )
    val RED_PACKET_DELAY_MODE = Def(
        "red_packet_delay_mode", Type.STRING, "range", "抢红包延迟模式",
        "fixed=固定延迟毫秒；range=在最小与最大毫秒之间随机延迟",
        choices = listOf("fixed", "range"),
    )
    val RED_PACKET_DELAY_FIXED_MS = i(
        "red_packet_delay_fixed_ms", 1500, "固定抢包延迟",
        "固定延迟多少毫秒后再拆包（0..60000 毫秒）",
        0L..60_000L,
    )
    val RED_PACKET_DELAY_MIN_MS = i(
        "red_packet_delay_min_ms", 1000, "随机延迟下限",
        "范围随机延迟的最小毫秒数（0..60000 毫秒）",
        0L..60_000L,
    )
    val RED_PACKET_DELAY_MAX_MS = i(
        "red_packet_delay_max_ms", 2500, "随机延迟上限",
        "范围随机延迟的最大毫秒数（0..60000 毫秒）",
        0L..60_000L,
    )
    val RED_PACKET_THANKS_ON = b(
        "red_packet_thanks_on", false, "自动发送感谢文案",
        "仅在确认拆包领到金额且非自己发出时，延迟设定秒数后自动发送感谢文案",
    )
    val RED_PACKET_THANKS_DELAY_SEC = i(
        "red_packet_thanks_delay_sec", 3, "感谢文案延迟",
        "抢到红包后延迟多少秒发送感谢文案（0..60 秒）",
        0L..60L,
    )
    val RED_PACKET_THANKS_TEXT = Def(
        "red_packet_thanks_text", Type.STRING, "谢谢老板", "感谢文案内容",
        "抢到红包后自动发送的感谢文字（默认「谢谢老板」）",
    )
    val RED_PACKET_KEEPALIVE_ON = b(
        "red_packet_keepalive_on", false, "后台与息屏长连接保活",
        "退后台及息屏期间按设定间隔静默唤醒 QQ 并维护消息监听连接，降低系统休眠/墓碑导致的消息延迟（会略微增加后台耗电）",
    )
    val RED_PACKET_KEEPALIVE_INTERVAL_MIN = i(
        "red_packet_keepalive_interval_min", 3, "后台/息屏保活间隔",
        "退后台及息屏状态下每隔多少分钟静默唤醒并探测一次 QQ 长连接（1..15 分钟，默认 3 分钟）",
        1L..15L,
    )
    val RED_PACKET_PUSH_WAKE_ON = b(
        "red_packet_push_wake_on", false, "通知栏红包推送唤醒同步",
        "依赖系统「通知使用权」：退后台或息屏收到 QQ/厂商推送的 [QQ红包] 通知时，立即静默唤醒 QQ 并精准同步对应会话的未领红包",
    )

    val ALL: List<Def> = listOf(
        AUTO_ON, ATTR, ADV_MODE, PRESET_SCHEDULE, AUTO_GOAL, STUDY_BRAKE, ADV_MAX, ADV_ONLY_NAME, AUTO_ADV_NAME, ADV_WEATHER_RECALL_ON, WORK_CAREER, HIRE_ALERT_ON, RECALL_ON, RECALL_MODE, RECALL_EXTERNAL_ON, HIRE_ON, SCHEDULE_JSON,
        HIRE_FEED_MODE, HIRE_FEED_COUNT, HIRE_FEED_TARGET,
        GOLD_RESERVE, ATTR_LOSS_BUDGET, STAMINA_FLOOR, CLEAN_FLOOR, MOOD_ADV_FLOOR, FEED_FULL_ON, AUTO_BUY, BISCUIT_PRICE, SOAP_PRICE, HIRE_MAX, PK_ON, PK_BLACKLIST_ON_LOSS, PK_MAX,
        SETTLE_VIEW_ON, LEARN_REWARDS_ON, PROGRESS_ON, ENCOURAGE_TIMES, MAIL_CHECK_ON, CHECKIN_FOOD_ON, COINBAG_ON, COINBAG_MAX, COINBAG_EVERY_MIN, COINBAG_SHARE_DOUBLE_ON, COINBAG_SHARE_TARGET_UIN, COINBAG_SHARE_TARGET_NAME, SVIP_GIFT_ON, DIARY_LIKE_ON, DAILY_ITEM_ON, DAILY_SHARE_ON, DAILY_SHARE_TARGET_UIN, DAILY_SHARE_TARGET_NAME, PROFILE_LIKE_ON, PROFILE_LIKE_AT_MIN, PROFILE_LIKE_TARGETS, QUICK_SPARK_TARGETS, DAILY_SPARK_ON, DAILY_SPARK_AT_MIN, QQ_QUICK_ENTRY_ON, AD_GIFT_ON, AD_COIN_ON, AD_BACKGROUND_CLAIM_ON, AD_SWEEP_MAX, AD_SWEEP_KIND,
        WORK_ITEM_ON, STUDY_ITEM_ON,
        FRIEND_CARE_ON, FRIEND_CARE_MAX, FRIEND_CARE_FLOOR, FRIEND_ONECLICK_ON, FRIEND_ONECLICK_MAX, DAILY_REPORT_ON,
        MAIL_CLAIM_ON, SETTLE_CLAIM_ON, ATTR_READ_ON, EXP_READ_ON, PK_MARGIN, SPARK_ON, SPARK_MAX, SPARK_PER_ROUND, SPARK_REMIND_ON,
        SPARK_TONIGHT_ON, SPARK_TONIGHT_AT, SPARK_RETURN_ON, PAT_ON, PAT_SPARK_ONLY, HIRED_POLL_ON, FEED_PUSH_ON,
        ALARM_CLOCK_ON, SCREEN_PAUSE_ON, NOTIFY_OPEN, NIGHT_PAUSE_ON, NIGHT_PAUSE_START, NIGHT_PAUSE_END, SHORT_ADV_GAP_S, SETTLE_BUFFER_S, LOG_KEEP_DAYS,
        CAREER_TARGET, CAREER_AFTER_DONE, CAREER_PREV_MODE, CAREER_HIDDEN_PUSH_TIRED,
        JOB_AUTO_UNLOCK_ON, JOB_AUTO_UNLOCK_SCOPE, JOB_UNLOCK_MAX_SINGLE, JOB_UNLOCK_MAX_DAILY,
        RANK_TRACK, RANK_AFTER_DONE, RANK_PREV_MODE, RANK_PK_ON, RANK_TURBO_ON, RANK_TARGET_WEEK,
        MODE_RETURN_AT, MODE_RETURN_TO, MODE_RETURN_FROM,
        LINK_ON, LINK_ROLE, LINK_MAIN_UIN, LINK_MAIN_NAME, LINK_PK_HIRE_ON, LINK_PK_HIRE_TARGET,
        LINK_PK_CYCLE_REHIRE_ON, LINK_PK_FILL_TEN_ON,
        LINK_WORK_HIRE_ON, LINK_WORK_WAIT_POLICY, LINK_WORK_CAP_FALLBACK, LINK_PK_LOSE_ON, LINK_PK_LOSE_TARGET,
        LINK_PK_LOSE_TIMING, LINK_PARTNER_UINS, LINK_PARTNER_RECALL_MODE,
        WORK_REFRESH_ON, WORK_REFRESH_FREE_ON, WORK_REFRESH_TICKET_ON, WORK_OFFER_STRATEGY,
        WORK_REFRESH_MIN_QUALITY, WORK_REFRESH_MAX_TICKETS, WORK_REFRESH_TICKET_RESERVE, WORK_ALLOW_MOOD_COST,
        AD_STUDY_ON,
        HOURGLASS_ON, HOURGLASS_SCOPE, HOURGLASS_STRATEGY, HOURGLASS_FATIGUE_MODE,
        HOURGLASS_MIN_REMAIN_MIN, HOURGLASS_RESERVE, HOURGLASS_MAX_PER_TASK,
        FATIGUE_ACTION, HEAVY_FATIGUE_ACTION, FATIGUE_STUDY_ATTR,
        CARD_TRACK, CARD_CAREER, CARD_SCHOOL_STAGE, CARD_SCHOOL_GRADE, CARD_STUDY_ATTR, CARD_STUDY_GRADUATE_ON,
        CARD_STRATEGY, CARD_FREE_REFRESH, CARD_TICKET_REFRESH, CARD_AFTER_DONE, CARD_PREV_MODE,
        RED_PACKET_ON, RED_PACKET_LIST_MODE, RED_PACKET_GROUPS, RED_PACKET_FRIENDS,
        RED_PACKET_SKIP_SELF, RED_PACKET_NORMAL_ON, RED_PACKET_PASSWORD_ON, RED_PACKET_VOICE_ON,
        RED_PACKET_KEYWORD_FILTER_ON, RED_PACKET_FILTER_KEYWORDS, RED_PACKET_NOTIFY_ON,
        RED_PACKET_DELAY_MODE,
        RED_PACKET_DELAY_FIXED_MS, RED_PACKET_DELAY_MIN_MS, RED_PACKET_DELAY_MAX_MS,
        RED_PACKET_THANKS_ON, RED_PACKET_THANKS_DELAY_SEC, RED_PACKET_THANKS_TEXT,
        RED_PACKET_KEEPALIVE_ON, RED_PACKET_KEEPALIVE_INTERVAL_MIN, RED_PACKET_PUSH_WAKE_ON,
    )

    private val BY_KEY = ALL.associateBy { it.key }

    fun def(key: String): Def? = BY_KEY[key]

    /** 设置存储的结构版本（迁移用）。 */
    const val SCHEMA_KEY = "settings_schema"
    const val SCHEMA = 4

    // —— 读：统一带默认值与 ClassCastException 容错（防 QQ 9.5.0 SharedPreferencesProxy 把小 Long 存成 Int） ——
    fun bool(sp: SharedPreferences, d: Def): Boolean = SafeSharedPreferences.wrap(sp).getBoolean(d.key, d.default as Boolean)
    fun int(sp: SharedPreferences, d: Def): Int = SafeSharedPreferences.wrap(sp).getInt(d.key, d.default as Int)
    fun long(sp: SharedPreferences, d: Def): Long = SafeSharedPreferences.wrap(sp).getLong(d.key, d.default as Long)
    fun string(sp: SharedPreferences, d: Def): String = SafeSharedPreferences.wrap(sp).getString(d.key, d.default as String) ?: (d.default as String)

    /**
     * 文本 → 规范化的值（`setopt` 与主存回灌共用）。不合法返回 null 并且**不写**：
     * 宁可不改也不能写进一个类型错的值（读的时候 ClassCastException 会把整轮 tick 打断）。
     */
    fun coerce(d: Def, raw: Any?): Any? = when (d.type) {
        Type.BOOL -> when (raw) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> when (raw.trim().lowercase()) { "1", "true", "on", "yes" -> true; "0", "false", "off", "no" -> false; else -> null }
            else -> null
        }
        Type.INT, Type.LONG -> {
            val v = when (raw) { is Number -> raw.toLong(); is String -> raw.trim().toLongOrNull(); else -> null }
            v?.takeIf { d.range == null || it in d.range }?.let { if (d.type == Type.INT) it.toInt() else it }
        }
        Type.STRING -> {
            val rawStr = raw as? String ?: raw?.toString()
            val normalized = if (d === HOURGLASS_STRATEGY && rawStr == "full_45") "fill_task" else rawStr
            normalized?.takeIf { d.choices.isEmpty() || it in d.choices }
        }
    }

    /** 按登记类型写入；返回是否真的写了。 */
    fun put(ed: SharedPreferences.Editor, d: Def, value: Any?): Boolean {
        val v = coerce(d, value) ?: return false
        when (d.type) {
            Type.BOOL -> ed.putBoolean(d.key, v as Boolean)
            Type.INT -> ed.putInt(d.key, v as Int)
            Type.LONG -> ed.putLong(d.key, v as Long)
            Type.STRING -> ed.putString(d.key, v as String)
        }
        return true
    }

    /**
     * 迁移：把旧版遗留值改成现行口径。幂等，每次 QQ 启动都跑一遍也无害。
     *  - `adv_on`（v0.x 的布尔开关）→ `adv_mode`；
     *  - `adv_mode=off`（“不冒险”挡已撤下）→ `mix`；
     *  - 类型不对的键（例如主存回灌把 Long 写成了 Int）按登记类型重写，写不回就删掉回到默认。
     * @return 改动的键数
     */
    fun migrate(sp: SharedPreferences): Int {
        var n = 0
        val ed = sp.edit()
        val all = sp.all
        if (!all.containsKey(ADV_MODE.key) && all.containsKey("adv_on")) {
            ed.putString(ADV_MODE.key, "mix"); n++   // 旧 adv_on=false 即“不冒险”，该挡已并入 mix
        }
        if (all.containsKey("adv_on")) { ed.remove("adv_on"); n++ }
        if (all[ADV_MODE.key] == "off") { ed.putString(ADV_MODE.key, "mix"); n++ }
        if (all[HOURGLASS_STRATEGY.key] == "full_45") { ed.putString(HOURGLASS_STRATEGY.key, "fill_task"); n++ }
        for (d in ALL) {
            val v = all[d.key] ?: continue
            val okType = when (d.type) {
                Type.BOOL -> v is Boolean
                Type.INT -> v is Int
                Type.LONG -> v is Long
                Type.STRING -> v is String
            }
            if (okType) continue
            if (!put(ed, d, v)) ed.remove(d.key)
            n++
        }
        // schema 4（2026-10-15）：每日上限统一为 -1=不限；旧 0（=一次都不做）→ 关掉对应开关；默认变成“不限”的键旧默认值迁过去
        if ((all[SCHEMA_KEY] as? Int ?: 0) < 4) {
            listOf(
                Triple(SPARK_MAX, SPARK_ON, 20), Triple(COINBAG_MAX, COINBAG_ON, 10), Triple(PK_MAX, PK_ON, null),
                Triple(HIRE_MAX, HIRE_ON, null), Triple(FRIEND_CARE_MAX, FRIEND_CARE_ON, null), Triple(FRIEND_ONECLICK_MAX, FRIEND_ONECLICK_ON, null),
            ).forEach { (cap, toggle, legacy) ->
                val m = io.github.juwanhwang.autoqqpet.pet.Caps.migrate(all[cap.key] as? Int, cap.default as Int, legacy) ?: return@forEach
                ed.putInt(cap.key, m.first); n++
                if (m.second) { ed.putBoolean(toggle.key, false); n++ }
            }
        }
        if ((all[SCHEMA_KEY] as? Int ?: 0) < SCHEMA) { ed.putInt(SCHEMA_KEY, SCHEMA); n++ }
        if (n > 0) ed.apply()
        return n
    }
}

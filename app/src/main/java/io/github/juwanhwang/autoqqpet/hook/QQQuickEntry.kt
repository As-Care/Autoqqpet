package io.github.juwanhwang.autoqqpet.hook

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.hook.cmd.ManualCommands
import io.github.juwanhwang.autoqqpet.log.PLog
import io.github.juwanhwang.autoqqpet.optimizer.ProfileLikeTargets
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.ManualAction
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QQ 首页顶部「+」按钮左侧的模块快捷入口。
 *
 * 布局实测（QQ 9.3.90 `r/i/cny.xml` / `r/i/cgy.xml`）：
 *  - 容器：`com.tencent.mobileqq.activity.home.view.TitleAreaRightLayout` 或 `statustitle.widget.TitleAreaRightLayout`（均为 `RelativeLayout`）；
 *  - 右侧加号：`ImageView`，`contentDescription = "快捷入口"`，`layout_alignParentRight = true`。
 * 我们在其左侧插入一个同尺寸、跟随深浅色主题的爪印图标按钮；点击弹出分组菜单：
 *  - 一级菜单：其他 → 一键好友点赞（名片）
 *  - 一级菜单：宠物 → 一键踩踩 / 分享好友 / 签到领食物 / 领取学习道具
 * 所有操作都直接复用 [ManualCommands.runAsync]，严格遵循各功能已配置的好友名单与上限。
 */
internal object QQQuickEntry {

    private const val TAG = "QQQuickEntry"
    private const val BUTTON_TAG = "autoqqpet_quick_entry_btn"
    private const val PLUS_DESC = "快捷入口"

    private val main = Handler(Looper.getMainLooper())
    private val installed = AtomicBoolean(false)
    private val trackedActivities = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Activity, Boolean>()))
    private val layoutHooked = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<View, Boolean>()))
    @Volatile private var activeDialog: WeakReference<Dialog>? = null

    fun install(ctx: Context) {
        if (!installed.compareAndSet(false, true)) {
            refreshAll()
            return
        }
        val app = ctx.applicationContext as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) {
                if (isHostHome(a)) trackedActivities.add(a)
            }
            override fun onActivityStarted(a: Activity) {
                if (isHostHome(a)) scheduleAttach(a)
            }
            override fun onActivityResumed(a: Activity) {
                if (isHostHome(a)) {
                    trackedActivities.add(a)
                    scheduleAttach(a)
                }
            }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                trackedActivities.remove(a)
            }
        })
        ActivityTracker.current()?.takeIf(::isHostHome)?.let {
            trackedActivities.add(it)
            scheduleAttach(it)
        }
        PLog.i(TAG, "QQ 首页快捷入口监听已安装")
    }

    /** 由 ActivityTracker 在 Activity.onResume 时直接回调，冷启动也能在首页首次展示时挂上。 */
    fun onActivityResumed(a: Activity) {
        if (!isHostHome(a)) return
        trackedActivities.add(a)
        if (installed.get()) scheduleAttach(a)
    }

    /** 设置项变化（例如开关 `qq_quick_entry_on`）时即时刷新所有首页 Activity 的图标可见性。 */
    fun refreshAll() {
        main.post {
            val snapshot = synchronized(trackedActivities) { trackedActivities.toList() }
            for (a in snapshot) {
                if (!a.isFinishing && !a.isDestroyed) runCatching { syncInActivity(a) }
            }
            ActivityTracker.current()?.takeIf { isHostHome(it) && !it.isFinishing && !it.isDestroyed }?.let {
                runCatching { syncInActivity(it) }
            }
        }
    }

    private fun isHostHome(a: Activity): Boolean = a.javaClass.name.contains("SplashActivity")

    private fun isEnabled(): Boolean =
        HostRuntime.settings()?.let { SettingKeys.bool(it, SettingKeys.QQ_QUICK_ENTRY_ON) } ?: true

    private fun scheduleAttach(activity: Activity) {
        val ref = WeakReference(activity)
        val delays = longArrayOf(0L, 300L, 1000L, 2500L)
        for (delay in delays) {
            main.postDelayed({
                val a = ref.get() ?: return@postDelayed
                if (a.isFinishing || a.isDestroyed) return@postDelayed
                runCatching { syncInActivity(a) }
            }, delay)
        }
    }

    private fun syncInActivity(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        ensureLayoutWatcher(activity, decor)
        val plusViews = ArrayList<ImageView>()
        collectPlusButtons(decor, plusViews)
        if (plusViews.isEmpty()) return

        val enabled = isEnabled()
        val dark = isNight(activity)
        for (plusView in plusViews) {
            val (container, anchor) = resolveAnchor(plusView) ?: continue
            val existing = container.findViewWithTag<ImageView>(BUTTON_TAG)
            val shouldShow = enabled && plusView.visibility == View.VISIBLE && anchor.visibility == View.VISIBLE
            if (existing != null) {
                existing.visibility = if (shouldShow) View.VISIBLE else View.GONE
                val color = resolveIconColor(plusView, dark)
                (existing.drawable as? PawIconDrawable)?.setColor(color)
                continue
            }
            if (!enabled) continue
            attachBesidePlus(activity, container, anchor, plusView, dark, shouldShow)
        }
    }

    /**
     * QQ 的 `Conversation.initUI` 会用 `RedTouch`（`FrameLayout`）把 `+` 按钮包一层再塞回 `TitleAreaRightLayout`。
     * 因此需要沿父链向上跳过 `RedTouch` / `FrameLayout` 包装层，拿到真正的横向排布容器（`RelativeLayout` / `LinearLayout`）
     * 以及在该容器里的直接子 View 作为锚点（`LEFT_OF` / 插入到其前一位）。
     */
    private fun resolveAnchor(plusView: ImageView): Pair<ViewGroup, View>? {
        var anchor: View = plusView
        repeat(4) {
            val p = anchor.parent as? ViewGroup ?: return null
            if (p.javaClass.simpleName == "TitleAreaRightLayout" || p is RelativeLayout || p is LinearLayout) {
                return p to anchor
            }
            anchor = p
        }
        return null
    }

    private fun ensureLayoutWatcher(activity: Activity, decor: View) {
        if (!layoutHooked.add(decor)) return
        val actRef = WeakReference(activity)
        var lastCheck = 0L
        decor.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val a = actRef.get()
                if (a == null || a.isFinishing || a.isDestroyed) {
                    runCatching { decor.viewTreeObserver.removeOnGlobalLayoutListener(this) }
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastCheck < 500L) return
                lastCheck = now
                runCatching { syncInActivity(a) }
            }
        })
    }

    /** 定位 QQ 消息页顶部栏的「+」按钮：匹配 `contentDescription == "快捷入口"`（或在 `TitleAreaRightLayout` 子树内包含 `"快捷入口"`）。 */
    private fun collectPlusButtons(root: View, out: MutableList<ImageView>, inRightBar: Boolean = false) {
        if (root !is ViewGroup) return
        val rightBar = inRightBar || root.javaClass.simpleName == "TitleAreaRightLayout"
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) ?: continue
            if (child is ImageView && child.tag != BUTTON_TAG) {
                val desc = child.contentDescription?.toString().orEmpty()
                if (desc == PLUS_DESC || (rightBar && desc.contains(PLUS_DESC))) {
                    out.add(child)
                    continue
                }
            }
            if (child is ViewGroup) collectPlusButtons(child, out, rightBar)
        }
    }

    @Volatile private var loggedAttach = false

    private fun attachBesidePlus(
        activity: Activity,
        parent: ViewGroup,
        anchor: View,
        plusView: ImageView,
        dark: Boolean,
        visible: Boolean,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density + 0.5f).toInt()

        val iconColor = resolveIconColor(plusView, dark)
        val btn = ImageView(activity).apply {
            tag = BUTTON_TAG
            contentDescription = "Autoqqpet 快捷入口"
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(7f), dp(6f), dp(7f), dp(6f))
            setImageDrawable(PawIconDrawable(iconColor, density))
            visibility = if (visible) View.VISIBLE else View.GONE
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.alpha = 0.5f
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.alpha = 1.0f
                }
                false
            }
            setOnClickListener {
                runCatching { showMenu(activity) }
                    .onFailure { PLog.e(TAG, "弹出快捷菜单失败", it) }
            }
        }

        val added = when (parent) {
            is RelativeLayout -> {
                if (anchor.id == View.NO_ID) anchor.id = View.generateViewId()
                val lp = RelativeLayout.LayoutParams(dp(36f), dp(38f)).apply {
                    addRule(RelativeLayout.LEFT_OF, anchor.id)
                    addRule(RelativeLayout.CENTER_VERTICAL)
                    rightMargin = dp(4f)
                }
                parent.addView(btn, lp)
                true
            }
            is LinearLayout -> {
                val idx = parent.indexOfChild(anchor).coerceAtLeast(0)
                val lp = LinearLayout.LayoutParams(dp(36f), dp(38f)).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    rightMargin = dp(4f)
                }
                parent.addView(btn, idx, lp)
                true
            }
            else -> false
        }
        if (added) {
            PLog.i(TAG, "🐾 已挂载 QQ 首页快捷入口图标（容器=${parent.javaClass.simpleName}，锚点=${anchor.javaClass.simpleName}，visible=$visible）")
            if (!loggedAttach) {
                loggedAttach = true
                HostRuntime.logLine("🐾 QQ 首页快捷入口已挂载（${parent.javaClass.simpleName} / ${anchor.javaClass.simpleName}）")
            }
        }
    }

    private fun resolveIconColor(plusView: ImageView, dark: Boolean): Int {
        plusView.imageTintList?.defaultColor?.takeIf { Color.alpha(it) > 64 }?.let { return it }
        return if (dark) Color.parseColor("#E8EAED") else Color.parseColor("#191B20")
    }

    private fun isNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    // ──────────────────────── 快捷菜单弹窗 ────────────────────────

    private fun showMenu(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        activeDialog?.get()?.let { if (it.isShowing) runCatching { it.dismiss() } }

        val dark = isNight(activity)
        val dm = activity.resources.displayMetrics
        val density = dm.density
        fun dp(v: Float): Int = (v * density + 0.5f).toInt()

        val cCardBg = if (dark) Color.parseColor("#1E2028") else Color.parseColor("#FFFFFF")
        val cSectionBg = if (dark) Color.parseColor("#272A35") else Color.parseColor("#F5F6FA")
        val cItemPress = if (dark) Color.parseColor("#323645") else Color.parseColor("#E9EDF5")
        val cDivider = if (dark) Color.parseColor("#343847") else Color.parseColor("#E6E8F0")
        val cTitle = if (dark) Color.parseColor("#F2F4F8") else Color.parseColor("#181B22")
        val cSub = if (dark) Color.parseColor("#9DA3B4") else Color.parseColor("#6E7485")
        val cAccent = if (dark) Color.parseColor("#6CA8FF") else Color.parseColor("#1A73E8")
        val cAccentSoft = if (dark) Color.parseColor("#1E2F4A") else Color.parseColor("#EBF3FE")
        val cStatusBg = if (dark) Color.parseColor("#232B3A") else Color.parseColor("#F0F5FF")

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cCardBg)
                cornerRadius = dp(20f).toFloat()
            }
            setPadding(dp(18f), dp(18f), dp(18f), dp(14f))
        }

        // 顶部标题栏
        val selfUin = resolveCurrentUin()
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "Autoqqpet 快捷入口"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cTitle)
        })
        titleCol.addView(TextView(activity).apply {
            text = buildString {
                if (selfUin.isNotEmpty()) append("当前 QQ：$selfUin · ")
                append("仅对已配置好友生效")
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(cSub)
            setPadding(0, dp(2f), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(cSub)
            gravity = Gravity.CENTER
            setPadding(dp(10f), dp(6f), dp(4f), dp(6f))
            setOnClickListener { runCatching { dialog.dismiss() } }
        })
        root.addView(header)

        // 实时状态提示条（点击任一动作后展开）
        val statusBox = TextView(activity).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(cAccent)
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            background = GradientDrawable().apply {
                setColor(cStatusBg)
                cornerRadius = dp(10f).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12f)
            }
        }
        root.addView(statusBox)

        fun trigger(label: String, action: ManualAction) {
            statusBox.visibility = View.VISIBLE
            statusBox.text = "⏳ 正在执行：$label…"
            ManualCommands.runAsync(action) { text, finished ->
                main.post {
                    val prefix = if (finished) "✓ " else "⏳ "
                    if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                        statusBox.visibility = View.VISIBLE
                        statusBox.text = "$prefix$label：$text"
                    } else if (finished) {
                        runCatching {
                            Toast.makeText(activity.applicationContext, "$label：$text", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12f)
            }
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun addSectionTitle(name: String, topSpaceDp: Float) {
            body.addView(TextView(activity).apply {
                text = name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(cAccent)
                setPadding(dp(4f), dp(topSpaceDp), dp(4f), dp(6f))
            })
        }

        fun buildGroupCard(items: List<Triple<String, String, () -> Unit>>): LinearLayout {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(cSectionBg)
                    cornerRadius = dp(14f).toFloat()
                }
            }
            items.forEachIndexed { idx, (title, sub, onClick) ->
                if (idx > 0) {
                    card.addView(View(activity).apply {
                        setBackgroundColor(cDivider)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            maxOf(1, dp(0.6f)),
                        ).apply {
                            leftMargin = dp(14f)
                            rightMargin = dp(14f)
                        }
                    })
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14f), dp(12f), dp(12f), dp(12f))
                    isClickable = true
                    isFocusable = true
                    val normalBg = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = dp(12f).toFloat()
                    }
                    val pressedBg = GradientDrawable().apply {
                        setColor(cItemPress)
                        cornerRadius = dp(12f).toFloat()
                    }
                    background = normalBg
                    setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> v.background = pressedBg
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.background = normalBg
                        }
                        false
                    }
                    setOnClickListener { onClick() }
                }
                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(activity).apply {
                    text = title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(cTitle)
                })
                textCol.addView(TextView(activity).apply {
                    text = sub
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(cSub)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2f), 0, 0)
                })
                row.addView(textCol)
                row.addView(TextView(activity).apply {
                    text = "执行"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(cAccent)
                    setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                    background = GradientDrawable().apply {
                        setColor(cAccentSoft)
                        cornerRadius = dp(999f).toFloat()
                    }
                })
                card.addView(row)
            }
            return card
        }

        // 一级菜单：其他
        addSectionTitle("其他", 2f)
        body.addView(buildGroupCard(listOf(
            Triple(
                "一键好友点赞（名片）",
                profileLikeSummary(selfUin),
            ) { trigger("一键好友点赞（名片）", ManualAction.PROFILE_LIKE) },
        )))

        // 一级菜单：宠物
        addSectionTitle("宠物", 14f)
        body.addView(buildGroupCard(listOf(
            Triple("一键踩踩", sparkSummary(selfUin)) { trigger("一键踩踩", ManualAction.SPARK) },
            Triple("分享好友", dailyShareSummary()) { trigger("分享好友", ManualAction.DAILY_SHARE) },
            Triple("签到领食物", "领取今日签到饼干") { trigger("签到领食物", ManualAction.FOOD) },
            Triple("领取学习道具", "领取今日免费高钙奶 ×1") { trigger("领取学习道具", ManualAction.ITEM) },
        )))

        scroll.addView(body)
        root.addView(scroll)

        // 底部按钮行
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14f), 0, 0)
        }
        footer.addView(TextView(activity).apply {
            text = "打开 Autoqqpet"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cAccent)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            setOnClickListener {
                if (launchAutoqqpetApp(activity)) {
                    runCatching { dialog.dismiss() }
                } else {
                    Toast.makeText(activity, "未找到 Autoqqpet 主程序", Toast.LENGTH_SHORT).show()
                }
            }
        })
        footer.addView(TextView(activity).apply {
            text = "关闭"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(cSub)
            setPadding(dp(14f), dp(8f), dp(8f), dp(8f))
            setOnClickListener { runCatching { dialog.dismiss() } }
        })
        root.addView(footer)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            val targetWidth = (dm.widthPixels * 0.88f).toInt().coerceAtMost(dp(380f))
            setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
        }
        activeDialog = WeakReference(dialog)
        dialog.show()
    }

    /**
     * 打开 Autoqqpet 独立 App。
     *
     * QQ 进程在 Android 11+ 受包可见性及 HMA-OSS 隐藏应用列表限制：
     * 直接 `startActivity(cmp=io.github.ascare.autoqqpet/...)` 会被 system_server 拦成 `-92 (START_CLASS_NOT_FOUND)`；
     * 而后台 BroadcastReceiver 直接 `startActivity` 又会被 Android 14+ BAL 拦截。
     *
     * 正确做法：使用模块 App 自身 UID 创建的 [android.app.PendingIntent]，由处于前台的 QQ 调用 `send()`：
     * 1. 优先复用已缓存的 [HostRuntime.openAppPendingIntent]（0ms 秒开）；
     * 2. 次选显式 `ComponentName` / `getLaunchIntentForPackage`（未开 HMA 时 0ms 秒开）；
     * 3. 若均失败（如 QQ 刚重启尚未缓存 PendingIntent 且开了 HMA），发广播向模块 `StatusReceiver` 现取
     *    PendingIntent，约 15ms 后回传到 `open_app_now` 并由前台 QQ 立刻拉起。
     */
    private fun launchAutoqqpetApp(activity: Activity): Boolean {
        HostRuntime.openAppPendingIntent?.let { pi ->
            if (fireOpenAppPendingIntent(pi, activity)) return true
        }

        val explicit = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setClassName(BuildConfig.APPLICATION_ID, "io.github.juwanhwang.autoqqpet.ui.MainActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (runCatching { activity.startActivity(explicit) }.isSuccess) return true

        val queried = runCatching {
            activity.packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }.getOrNull()
        if (queried != null && runCatching { activity.startActivity(queried) }.isSuccess) return true

        return runCatching {
            activity.sendBroadcast(
                Intent("io.github.juwanhwang.autoqqpet.STATUS")
                    .setPackage(BuildConfig.APPLICATION_ID)
                    .putExtra("open_app", true),
            )
            true
        }.getOrDefault(false)
    }

    /**
     * 通过前台 QQ 触发模块 App 创建的 PendingIntent 打开主界面。
     * Android 14+ 显式声明 `MODE_BACKGROUND_ACTIVITY_START_ALLOWED (1)` 委托前台拉起权限。
     */
    fun fireOpenAppPendingIntent(
        pi: android.app.PendingIntent,
        activity: Activity? = ActivityTracker.current(),
    ): Boolean {
        val ctx: Context = activity ?: HostRuntime.appContext() ?: return false
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                val opts = android.app.ActivityOptions.makeBasic()
                @Suppress("DEPRECATION")
                opts.setPendingIntentBackgroundActivityStartMode(1)
                pi.send(ctx, 0, null, null, null, null, opts.toBundle())
            } else {
                pi.send()
            }
            main.post { runCatching { activeDialog?.get()?.dismiss() } }
            true
        }.onFailure {
            PLog.w(TAG, "PendingIntent 打开 Autoqqpet 失败：${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    private fun resolveCurrentUin(): String {
        val live = runCatching { HostRuntime.profileLikeApi?.currentAccountUin().orEmpty() }.getOrDefault("")
        return live.ifEmpty { HostRuntime.selfUin.orEmpty() }
    }

    private fun profileLikeSummary(selfUin: String): String {
        val sp = HostRuntime.settings() ?: return "按当前账号勾选名单点满名片赞"
        val json = SettingKeys.string(sp, SettingKeys.PROFILE_LIKE_TARGETS)
        val count = if (selfUin.isNotEmpty()) ProfileLikeTargets.targetsFor(json, selfUin).size else 0
        return if (count > 0) "当前账号已选 $count 位好友 · 自动点满赞" else "当前账号尚未勾选好友（请先在模块内勾选）"
    }

    private fun sparkSummary(selfUin: String): String {
        val sp = HostRuntime.settings()
        if (sp != null && selfUin.isNotEmpty()) {
            val quickJson = SettingKeys.string(sp, SettingKeys.QUICK_SPARK_TARGETS)
            val customCount = ProfileLikeTargets.targetsFor(quickJson, selfUin).size
            if (customCount > 0) return "当前账号已配 $customCount 位专属好友 · 精准直踩"
        }
        val policy = HostRuntime.policy ?: return "按已设置的火花名单与上限执行"
        val list = policy.sparkBlacklist()
        val mode = policy.sparkListMode()
        return when {
            list.isEmpty() -> "按火花列表踩全部宠物好友"
            mode == FriendPolicy.MODE_WL -> "白名单模式 · 仅踩已选 ${list.size} 位好友"
            else -> "黑名单模式 · 排除 ${list.size} 人，踩其余好友"
        }
    }

    private fun dailyShareSummary(): String {
        val sp = HostRuntime.settings() ?: return "分享给已设置的好友并领奖"
        val uin = SettingKeys.string(sp, SettingKeys.DAILY_SHARE_TARGET_UIN).trim()
        val name = SettingKeys.string(sp, SettingKeys.DAILY_SHARE_TARGET_NAME).trim()
        if (uin.isEmpty()) return "尚未设置目标好友（请先在模块内选择）"
        val label = if (name.isNotEmpty()) "$name ($uin)" else uin
        return "目标好友：$label"
    }

    // ──────────────────────── 极简爪印矢量图标 ────────────────────────

    private class PawIconDrawable(
        private var color: Int,
        private val density: Float,
    ) : Drawable() {

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.85f * density
            color = this@PawIconDrawable.color
        }

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = this@PawIconDrawable.color
        }

        fun setColor(newColor: Int) {
            if (color == newColor) return
            color = newColor
            strokePaint.color = newColor
            fillPaint.color = newColor
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val size = minOf(b.width(), b.height()).toFloat()
            if (size <= 0f) return
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val u = size / 24f

            // 外圆角方框（轻描边，与 QQ 顶部「+」线条风格统一）
            strokePaint.strokeWidth = (1.75f * u).coerceAtLeast(1.4f * density)
            val box = RectF(cx - 10.2f * u, cy - 10.2f * u, cx + 10.2f * u, cy + 10.2f * u)
            canvas.drawRoundRect(box, 5.5f * u, 5.5f * u, strokePaint)

            // 中央三趾 + 掌心（小爪印）
            canvas.drawCircle(cx - 4.2f * u, cy - 2.3f * u, 1.55f * u, fillPaint)
            canvas.drawCircle(cx, cy - 4.3f * u, 1.65f * u, fillPaint)
            canvas.drawCircle(cx + 4.2f * u, cy - 2.3f * u, 1.55f * u, fillPaint)

            val pad = RectF(cx - 4.2f * u, cy + 0.2f * u, cx + 4.2f * u, cy + 5.8f * u)
            canvas.drawOval(pad, fillPaint)
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

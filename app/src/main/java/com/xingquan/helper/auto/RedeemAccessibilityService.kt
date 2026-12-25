package com.xingquan.helper.auto

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.TypedValue
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.xingquan.helper.data.CodeResult
import com.xingquan.helper.data.Prefs
import com.xingquan.helper.data.RedeemResult
import com.xingquan.helper.data.Status
import com.xingquan.helper.floating.FloatingBallService
import com.xingquan.helper.util.Logs
import com.xingquan.helper.util.Notifier
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 核心自动化（在整个流程里都是“每步动作前 checkActive() → 可暂停/停止/误触保护”）：
 *  1. 点亮屏幕 / 解除滑动锁
 *  2. 用 AppID 的 URL Scheme 直接拉起「极赏星球」小程序；失败则退回支付宝内搜索
 *     （搜索页文字节点拿不到时，按 Tab 行下方的全宽可点区块位置点击小程序卡片）
 *  3. 依次对每个兑换码：点“兑换码”入口 → 填码 → 点兑换 → 等弹窗提示并原样记录
 *
 * 关键约束（实测 OPPO / Android 17 踩过的坑）：
 *  - 小程序右上角胶囊的“关闭”按钮 contentDescription 也叫“关闭”，所以只在极赏星球页面里点“关闭”，
 *    且顶部 160dp 以内（胶囊区）一律不点；
 *  - 支付宝首页的搜索框也是 EditText，所以要求当前页面带“兑换”语境才算兑换码输入框；
 *  - 只读支付宝自己窗口的文本（状态栏/悬浮球/别的应用不算）；
 *  - 只有在确认是支付宝深层页面时才按系统返回，绝不盲按（否则会把支付宝退出到桌面）；
 *  - 任务进行中前台切到别的应用/桌面 → 自动暂停并保留进度；所有超时用暂停感知时钟 tNow()。
 */
class RedeemAccessibilityService : AccessibilityService() {

    companion object {
        const val ALIPAY_PKG = "com.eg.android.AlipayGphone"

        @Volatile
        var instance: RedeemAccessibilityService? = null
            private set

        private const val PLANET = "极赏星球"

        /** 通用弹窗按钮：只会在“极赏星球页面”语境里点 */
        private val POPUP_TEXTS = listOf(
            "我知道了", "知道了", "跳过", "暂不", "以后再说", "下次再说", "残忍拒绝", "好的",
            "同意并继续", "同意", "仅在使用中允许", "使用时允许", "始终允许", "允许"
        )

        /** “关闭”单独处理：小程序右上角胶囊也叫“关闭”，点它=退出小程序 */
        private val POPUP_CLOSE_TEXTS = listOf("关闭")
        private const val CLOSE_MIN_Y_DP = 160

        private val ENTRY_KEYWORDS = listOf("兑换码")
        private val ENTRY_EXCLUDES = listOf("兑换记录", "兑换说明", "兑换成功", "兑换规则", "兑换须知")
        private val INPUT_HINTS = listOf("点击输入", "请输入兑换码", "输入兑换码", "填写兑换码")
        private val RE_ENTRY_TEXTS = listOf("再次兑换", "继续兑换", "再兑一次")
        private val SUBMIT_PRIMARY = listOf("立即兑换", "确认兑换", "马上兑换", "立即领取", "立即兑换领取")
        private val SUBMIT_SECONDARY = listOf("兑换", "领取", "提交")

        /** 出现这些文字，说明当前页面大概率是「兑换码」相关页面（用来区分支付宝首页的搜索框） */
        private val CODE_PAGE_WORDS = listOf(
            "兑换码", "立即兑换", "确认兑换", "马上兑换", "请输入兑换码", "点击输入",
            "再次兑换", "兑换记录", "兑换说明", "兑换规则", "兑换成功", "我的卡包"
        )

        /** 支付宝搜索结果页的 Tab 文字（截图里那排：全部 视频 服务 生活号 理财 保险 …） */
        private val RESULT_TAB_WORDS = listOf("全部", "视频", "服务", "生活号", "理财", "保险", "市民服务", "商品", "闪购", "综合")

        /** 支付宝首页底部导航的特征文字 */
        private val HOME_TAB_WORDS = listOf("理财", "生活", "消息", "视频", "口碑", "朋友")

        private val SUCCESS_WORDS = listOf("兑换成功", "领取成功", "已存入", "恭喜获得", "恭喜领取", "已放入")

        /** 只有这些才需要中断后续兑换（安全验证/风控），其余提示一律原样记录 */
        private val RISK_WORDS = listOf("安全验证", "验证码", "身份验证", "操作频繁", "访问受限", "请完成验证")

        /** 反馈弹窗 / Toast 里常见的按钮和静态文字（不是提示正文），读取时忽略 */
        private val FEEDBACK_STATIC_WORDS = setOf(
            "关闭", "返回", "确定", "知道了", "好的", "取消", "完成", "收起", "重试", "再试一次"
        )

        private const val SESSION_TIMEOUT_MS = 5 * 60 * 1000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var running = false

    @Volatile
    private var token = 0L

    /** 每次从暂停中恢复 +1：checkActive() 发现它变过，就说明当前这段等待已被暂停打断，需要重新识别页面 */
    @Volatile
    private var resumeSignal = 0L

    /** 最近一次已点击「兑换」提交的兑换码：若提交后被暂停打断，不再重复提交，直接记为“没有提示” */
    @Volatile
    private var submittedCode: String? = null

    /** 点「兑换」提交后临时挂上的“兑换反馈窗口采集器”（只在等待结果期间非空） */
    @Volatile
    private var outcomeCollector: OutcomeCollector? = null

    private val pauseLock = Object()

    @Volatile
    private var paused = false

    @Volatile
    private var stopByUser = false

    /** 暂停开始时刻 / 累计暂停时长：用来实现“暂停感知时钟” tNow()，暂停期间超时顺延 */
    @Volatile
    private var pausedAt = 0L

    @Volatile
    private var pausedAccum = 0L

    /** 本次会话是否已经到过支付宝（没到过之前不启用“离开支付宝”误触检测，避免启动过渡误判） */
    @Volatile
    private var reachedAlipay = false

    /** 忽略“前台不是支付宝”的截止时刻（点继续把支付宝拉回前台后的过渡期） */
    @Volatile
    private var ignoreForeignUntil = 0L

    /** 当前进度描述，用于暂停日志 */
    @Volatile
    private var progressText = ""

    private var foreignStreak = 0

    // 仅会话线程访问的缓存
    private val foreignAppCache = HashMap<String, Boolean>()
    private var homePkgCache: String? = null
    private var imePkgsCache: Set<String>? = null

    fun isBusy(): Boolean = running

    fun isPaused(): Boolean = paused

    /** 暂停感知时钟：真实时间减去累计暂停时长 */
    private fun tNow(): Long = SystemClock.uptimeMillis() - pausedAccum

    // ------------------------------------------------------------------ 暂停 / 继续 / 停止（悬浮按钮调用）

    fun pauseSession() {
        if (!running) {
            Logs.i(this, "当前没有运行中的任务，无法暂停")
            return
        }
        if (!paused) {
            paused = true
            pausedAt = SystemClock.uptimeMillis()
            Logs.i(this, "⏸ 已暂停（悬浮按钮）")
            syncFloating()
        }
    }

    fun resumeSession() {
        if (!running || !paused) return
        // 若当前不在支付宝（用户切到了别的应用/桌面），先把支付宝切回前台再续跑
        try {
            val pkg = safeRoot()?.packageName?.toString() ?: ""
            if (pkg != ALIPAY_PKG) {
                ignoreForeignUntil = SystemClock.uptimeMillis() + 5000
                packageManager.getLaunchIntentForPackage(ALIPAY_PKG)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(it)
                    Logs.i(this, "已把支付宝切回前台，继续当前进度…")
                }
            }
        } catch (_: Throwable) {
        }
        pausedAccum += SystemClock.uptimeMillis() - pausedAt
        paused = false
        resumeSignal++
        synchronized(pauseLock) {
            try {
                pauseLock.notifyAll()
            } catch (_: Throwable) {
            }
        }
        Logs.i(this, "▶ 继续执行${if (progressText.isNotBlank()) "（$progressText）" else ""}")
        syncFloating()
    }

    fun stopSession() {
        if (!running) return
        stopByUser = true
        paused = false
        synchronized(pauseLock) {
            try {
                pauseLock.notifyAll()
            } catch (_: Throwable) {
            }
        }
        worker?.interrupt()
        Logs.i(this, "⏹ 收到停止指令，正在结束任务")
        syncFloating()
    }

    private fun syncFloating() {
        try {
            FloatingBallService.instance?.syncState()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 误触 / 离开支付宝检测

    /** 是不是“别的用户可见应用”：桌面，或任何有启动入口的第三方 App；系统弹窗/权限框/输入法不算 */
    private fun isForeignApp(pkg: String): Boolean {
        if (pkg.isEmpty() || pkg == ALIPAY_PKG || pkg == packageName) return false
        if (pkg == "com.android.systemui") return false
        foreignAppCache[pkg]?.let { return it }
        var result = false
        try {
            if (imePkgsCache == null) {
                val imm = getSystemService(InputMethodManager::class.java)
                imePkgsCache = imm?.enabledInputMethodList?.map { it.packageName }?.toHashSet() ?: emptySet()
            }
            if (imePkgsCache?.contains(pkg) == true) {
                foreignAppCache[pkg] = false
                return false
            }
            if (homePkgCache == null) {
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                homePkgCache = packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName ?: ""
            }
            result = pkg == homePkgCache || packageManager.getLaunchIntentForPackage(pkg) != null
        } catch (_: Throwable) {
        }
        foreignAppCache[pkg] = result
        return result
    }

    private fun appLabel(pkg: String): String = try {
        val ai = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(ai).toString()
    } catch (_: Throwable) {
        pkg
    }

    /** 每一步动作前调用：处理暂停等待 + 检测用户是否切到了别的应用（误触保护） */
    private fun checkInterference() {
        if (!running || paused) return
        val pkg = try {
            safeRoot()?.packageName?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
        if (pkg == ALIPAY_PKG) {
            reachedAlipay = true
            foreignStreak = 0
            return
        }
        if (!reachedAlipay) return
        if (pkg.isEmpty() || pkg == packageName) {
            foreignStreak = 0
            return
        }
        if (SystemClock.uptimeMillis() < ignoreForeignUntil) {
            foreignStreak = 0
            return
        }
        if (!isForeignApp(pkg)) {
            foreignStreak = 0
            return
        }
        foreignStreak++
        if (foreignStreak >= 3) {
            foreignStreak = 0
            Logs.i(
                this,
                "检测到已切到其他应用（${appLabel(pkg)}），已自动暂停并保留进度" +
                    (if (progressText.isNotBlank()) "：$progressText" else "") +
                    "；回到支付宝后点悬浮球「继续」可接着跑"
            )
            pauseSession()
        }
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // 把系统实际下发给本服务的事件订阅位图写进日志：用来确认新配置（关注 0x40 通知 / 0x400 播报两位）是否真的生效
        val ev = try { serviceInfo.eventTypes } catch (_: Throwable) { 0 }
        val fl = try { serviceInfo.flags } catch (_: Throwable) { 0 }
        Logs.i(this, "无障碍服务已连接（事件订阅=0x${ev.toString(16)}，flags=0x${fl.toString(16)}）")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * 只在“等兑换结果”期间干活：采集「兑换反馈」。
     *  - TYPE_NOTIFICATION_STATE_CHANGED / TYPE_ANNOUNCEMENT：等待期间出现的通知 / 播报类事件，原文直接收
     *    （Toast 就是系统用 TYPE_NOTIFICATION_STATE_CHANGED 发出的，event.text 是提示原文；不再限定 className）
     *  - TYPE_WINDOW_STATE_CHANGED：新弹出的独立窗口（windowId 不在提交前的窗口集合里），或非支付宝包名的窗口
     *    → 收 event.text，以及该窗口（按 source 或按 windowId 找 root）子树里的可见文字
     *  - TYPE_WINDOW_CONTENT_CHANGED / TYPE_VIEW_TEXT_CHANGED：只收“新出现窗口”里的文本
     * 另外：等待期间收到的每一条事件都记进采集器的诊断环（类型|包|类|窗口|文字，最多 40 条），超时时写进日志——方便排查
     * “Toast 到底走没走无障碍事件、走的哪一条”。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val c = outcomeCollector ?: return
        if (event == null) return
        try {
            val type = event.eventType
            val pkg = event.packageName?.toString().orEmpty()
            val cls = event.className?.toString().orEmpty()
            val texts = ArrayList<String>()
            try {
                event.text.forEach { t ->
                    val s = t?.toString()?.trim().orEmpty()
                    if (s.isNotEmpty() && s !in texts) texts.add(s)
                }
            } catch (_: Throwable) {
            }
            try {
                val d = event.contentDescription?.toString()?.trim().orEmpty()
                if (d.isNotEmpty() && d !in texts) texts.add(d)
            } catch (_: Throwable) {
            }
            // 诊断记录（只在“等兑换结果”的几秒内记）
            c.note("${eventTypeName(type)}|${pkg.substringAfterLast('.')}|${cls.substringAfterLast('.')}|w${event.windowId}|${texts.joinToString("/").take(30)}")

            when (type) {
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
                AccessibilityEvent.TYPE_ANNOUNCEMENT -> {
                    for (t in texts) c.add(t)
                }
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    val wid = event.windowId
                    val isNewWindow = wid != c.windowId && wid !in c.beforeWindowIds
                    if (!isNewWindow && pkg == ALIPAY_PKG) return
                    val got = ArrayList<String>()
                    for (t in texts) if (t.length >= 2 && !isFeedbackStatic(t)) got.add(t)
                    val roots = ArrayList<AccessibilityNodeInfo>()
                    try {
                        val src = event.source
                        if (src != null && src.packageName?.toString() != packageName) roots.add(src)
                    } catch (_: Throwable) {
                    }
                    if (roots.isEmpty() && isNewWindow) {
                        try {
                            windows?.forEach { w ->
                                try {
                                    if (w != null && w.id == wid) {
                                        val r = w.root
                                        if (r != null && r.packageName?.toString() != packageName) roots.add(r)
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    for (root in roots) {
                        val nodes = ArrayList<AccessibilityNodeInfo>()
                        collectTree(root, nodes)
                        for (n in nodes) {
                            try {
                                if (!isVisible(n)) continue
                                val t = nodeText(n)
                                if (t.length >= 2 && !isFeedbackStatic(t) && t !in got) got.add(t)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    // 反馈弹窗 / Toast 只有寥寥几条文字；几十条的那是整页，不算
                    if (got.isNotEmpty() && got.size <= 8) c.addAll(got)
                }
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    val wid = event.windowId
                    if (wid == c.windowId || wid in c.beforeWindowIds) return
                    for (t in texts) c.add(t)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun eventTypeName(t: Int): String = when (t) {
        AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> "通知"
        AccessibilityEvent.TYPE_ANNOUNCEMENT -> "播报"
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "窗口"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "内容"
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "文本"
        AccessibilityEvent.TYPE_VIEW_CLICKED -> "点击"
        AccessibilityEvent.TYPE_VIEW_FOCUSED -> "焦点"
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> "滚动"
        AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "窗变"
        else -> "t$t"
    }

    override fun onInterrupt() = Unit

    // ------------------------------------------------------------------ 会话

    fun startSession(trigger: String) {
        if (running) {
            Logs.i(this, "任务进行中，忽略触发：$trigger")
            return
        }
        paused = false
        stopByUser = false
        pausedAccum = 0L
        pausedAt = 0L
        reachedAlipay = false
        ignoreForeignUntil = 0L
        progressText = ""
        foreignStreak = 0
        submittedCode = null
        running = true
        val myToken = SystemClock.uptimeMillis()
        token = myToken
        val t = Thread({ runSession(trigger) }, "xq-redeem")
        worker = t
        t.start()
        syncFloating()
        val deadlineAt = SystemClock.uptimeMillis() + SESSION_TIMEOUT_MS
        val timeoutTask = object : Runnable {
            override fun run() {
                if (!running || token != myToken) return
                if (paused) {
                    // 暂停期间不计时
                    mainHandler.postDelayed(this, 5000)
                    return
                }
                val left = deadlineAt - SystemClock.uptimeMillis() - pausedAccum
                if (left <= 0) {
                    Logs.i(this@RedeemAccessibilityService, "任务超时，强制结束")
                    t.interrupt()
                } else {
                    mainHandler.postDelayed(this, left + 50)
                }
            }
        }
        mainHandler.postDelayed(timeoutTask, SESSION_TIMEOUT_MS)
    }

    /**
     * 会话主循环。每一轮开始前都可以“重新锚定”页面（needEnter = true）：
     * 首次进入、以及每次「暂停 → 继续」恢复后，都会先识别当前在哪个 App / 哪个页面，
     * 再自动回到「极赏星球」兑换码输入页继续当前兑换码——不管暂停期间用户停在了
     * 支付宝首页、极赏星球的其他页面、别的 App 还是系统桌面。
     */
    private fun runSession(trigger: String) {
        val results = ArrayList<RedeemResult>()
        var fatal: String? = null
        try {
            Logs.i(this, "===== 开始自动领取（$trigger）=====")
            val codes = Prefs.getCodes(this)
            if (codes.isEmpty()) {
                fatal = "还没有配置兑换码"
                return
            }
            var awake = false
            var needEnter = true
            var idx = 0
            while (idx < codes.size) {
                val code = codes[idx]
                try {
                    if (needEnter) {
                        if (!awake) {
                            ensureAwakeAndUnlocked()
                            awake = true
                        }
                        submittedCode = null
                        progressText = "进入「极赏星球」兑换码页"
                        Logs.i(this, "当前界面：${describeForeground()}，正在进入「极赏星球」兑换码页…")
                        if (!ensureRedeemPage()) {
                            fatal = "未能进入「极赏星球」页面"
                            break
                        }
                        needEnter = false
                        progressText = "第 ${idx + 1}/${codes.size} 个兑换码 ${Prefs.maskCode(code)}"
                        Logs.i(this, "— 第 ${idx + 1}/${codes.size} 个兑换码：${Prefs.maskCode(code)}")
                    }
                    val r: RedeemResult = try {
                        redeemOne(code)
                    } catch (e: CancelledException) {
                        throw e
                    } catch (e: ResumedException) {
                        throw e
                    } catch (e: Throwable) {
                        RedeemResult(code, Status.ERROR, e.message ?: e.javaClass.simpleName)
                    }
                    results.add(r)
                    // 逐条落盘：App 的兑换码列表右侧会实时显示每个码的结果（成功/失败弹窗原文/优惠信息）
                    try {
                        Prefs.setCodeResult(this, CodeResult(r.code, r.status, r.detail, System.currentTimeMillis()))
                    } catch (_: Throwable) {
                    }
                    Logs.i(this, "  → ${r.status.label}${if (r.detail.isNotBlank()) "（${r.detail}）" else ""}")
                    if (r.status == Status.RISK) {
                        Logs.i(this, "触发安全验证/风控，停止后续尝试")
                        if (fatal == null) fatal = "触发安全验证，已停止"
                        break
                    }
                    // 反馈是“该身份证今日兑换次数已达上限”这类硬上限提示：后面的码也兑不了，直接停
                    if (r.status == Status.FAIL && isHardLimit(r.detail)) {
                        Logs.i(this, "今日兑换次数已达上限，停止后续尝试")
                        if (fatal == null) fatal = "兑换次数已达上限，已停止"
                        break
                    }
                    // 页面明显异常（没到兑换页 / 选不到按钮）：不再把剩下的码一个个空跑，直接停下并抓页面
                    if (r.status == Status.ERROR && (r.detail.startsWith("找不到兑换") || r.detail.startsWith("无法回到兑换码输入页"))) {
                        Logs.i(this, "页面状态异常，停止后续尝试")
                        if (fatal == null) fatal = r.detail
                        break
                    }
                    submittedCode = null
                    idx++
                    pause(300)
                } catch (e: ResumedException) {
                    // 暂停后恢复：之前那段等待的页面上下文已经失效（旧页面可能早被切走），先识别当前在哪，再重新进入兑换码页
                    val where = describeForeground()
                    if (submittedCode == code) {
                        // 已经点过「兑换」但没等到结果：不再重复提交（避免重复兑换），直接记为「没有提示」
                        val r = RedeemResult(code, Status.UNKNOWN, "提交后被暂停，没有等到结果")
                        Logs.i(this, "↻ 已恢复执行（当前：$where）。本码已点过「兑换」被暂停打断，记为：${r.status.label}（${r.detail}）")
                        results.add(r)
                        try {
                            Prefs.setCodeResult(this, CodeResult(r.code, r.status, r.detail, System.currentTimeMillis()))
                        } catch (_: Throwable) {
                        }
                        if (r.status == Status.RISK) {
                            Logs.i(this, "触发安全验证/风控，停止后续尝试")
                            if (fatal == null) fatal = "触发安全验证，已停止"
                            break
                        }
                        if (r.status == Status.FAIL && isHardLimit(r.detail)) {
                            Logs.i(this, "今日兑换次数已达上限，停止后续尝试")
                            if (fatal == null) fatal = "兑换次数已达上限，已停止"
                            break
                        }
                        submittedCode = null
                        idx++
                    } else {
                        Logs.i(this, "↻ 已恢复执行（当前：$where），重新进入兑换码页后继续当前兑换码")
                    }
                    needEnter = true
                }
            }
        } catch (e: CancelledException) {
            fatal = if (stopByUser) "已手动停止" else "任务被中断（超时）"
            Logs.i(this, fatal)
        } catch (e: Throwable) {
            fatal = e.message ?: e.javaClass.simpleName
            Logs.i(this, "任务出错：${e.javaClass.simpleName}: ${e.message}")
        } finally {
            // 只有“全部兑换码正常跑完”才回桌面；
        // 手动停止 / 出错中断时都留在当前页面（方便看停在哪、接着手动操作），不再强行弹回桌面
            val goHome = !stopByUser && fatal == null && results.isNotEmpty()
            if (goHome) {
                try {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                } catch (_: Throwable) {
                }
            }
            try {
                wakeLock?.release()
            } catch (_: Throwable) {
            }
            wakeLock = null
            paused = false
            running = false
            worker = null
            try {
                val summary = buildSummary(results, fatal)
                Prefs.setLastResult(this, summary)
                Logs.i(this, "===== 结束：$summary =====")
                Notifier.notify(this, "星券助手 · 领取结果", summary)
            } catch (_: Throwable) {
            }
            syncFloating()
        }
    }

    /** “今日兑换次数已达上限 / 达到上限 / 次数已用完”这类硬上限提示：再试后面的码也没用 */
    private fun isHardLimit(detail: String): Boolean {
        if (detail.isEmpty()) return false
        return detail.contains("已达上限") || detail.contains("达到上限") || detail.contains("次数已用完") ||
            detail.contains("次数用完") || detail.contains("次数上限")
    }

    private fun buildSummary(results: List<RedeemResult>, fatal: String?): String {
        if (results.isEmpty()) return "未完成：${fatal ?: "没有执行任何兑换"}"
        val ok = results.count { it.status == Status.SUCCESS }
        val parts = ArrayList<String>()
        parts.add("成功 $ok/${results.size}")
        results.groupBy { it.status }.forEach { (st, list) ->
            if (st != Status.SUCCESS) parts.add("${st.label} ${list.size}")
        }
        val detail = results.joinToString("；") { "${Prefs.maskCode(it.code)}→${it.status.label}${if (it.detail.isNotBlank()) "(${it.detail})" else ""}" }
        val head = parts.joinToString(" · ")
        return if (fatal != null) "$head；中断：$fatal；$detail" else "$head；$detail"
    }

    private class CancelledException : RuntimeException()

    /** 暂停后恢复：当前这段等待/导航的页面上下文已经失效，抛回会话主循环重新识别页面并回到兑换码页 */
    private class ResumedException : RuntimeException()

    /**
     * 兑换反馈窗口采集器：点「兑换」前挂上、拿到结果后摘掉。
     * 只收“提交后新出现的窗口（Toast / 弹窗）”里的事件文本，页面自己窗口（windowId）的文本变化不收；
     * 用 inner class 是为了复用外层的 isFeedbackStatic() 过滤按钮文字。
     */
    private inner class OutcomeCollector(val windowId: Int, val beforeWindowIds: Set<Int>) {
        private val texts = LinkedHashSet<String>()
        private val debug = ArrayList<String>()

        @Synchronized
        fun add(raw: CharSequence?) {
            val t = raw?.toString()?.trim() ?: return
            if (isFeedbackStatic(t)) return
            texts.add(t)
        }

        @Synchronized
        fun addAll(list: Collection<String>) {
            for (t in list) add(t)
        }

        @Synchronized
        fun snapshot(): List<String> = ArrayList(texts)

        /** 诊断：等待结果期间收到的事件 / 页面新增文字（最多 40 条，连续相同的只留一条），超时时写进日志 */
        @Synchronized
        fun note(s: String) {
            if (s.isEmpty()) return
            if (debug.isNotEmpty() && debug[debug.size - 1] == s) return
            if (debug.size < 40) debug.add(s)
        }

        @Synchronized
        fun debugSnapshot(): List<String> = ArrayList(debug)
    }

    private fun checkActive() {
        val sig0 = resumeSignal
        while (paused && !stopByUser) {
            try {
                synchronized(pauseLock) { pauseLock.wait(300) }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancelledException()
            }
        }
        if (stopByUser || Thread.currentThread().isInterrupted) throw CancelledException()
        // 这一轮等待/检查期间发生过“暂停 → 继续”：不能再用旧页面的上下文往下走
        if (resumeSignal != sig0) throw ResumedException()
        checkInterference()
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancelledException()
        }
    }

    // ------------------------------------------------------------------ 亮屏 / 解锁

    private fun ensureAwakeAndUnlocked() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null) {
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "xingquan:redeem"
            )
            try {
                wl.acquire(SESSION_TIMEOUT_MS)
                wakeLock = wl
            } catch (_: Throwable) {
            }
        }
        pause(600)
        val km = getSystemService(KeyguardManager::class.java) ?: return
        if (!km.isKeyguardLocked) return

        Logs.i(this, "屏幕已锁定，尝试点亮并解除滑动锁…")
        try {
            val i = Intent(this, UnlockActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
            startActivity(i)
        } catch (e: Throwable) {
            Logs.i(this, "拉起解锁界面失败：${e.message}")
        }
        val deadline = tNow() + 10_000L
        while (km.isKeyguardLocked && SystemClock.uptimeMillis() < deadline) {
            checkActive()
            pause(300)
        }
        if (km.isKeyguardLocked) {
            throw IllegalStateException("设备处于密码锁屏，无法自动解锁（请改为滑动锁屏或不锁屏）")
        }
        pause(500)
    }

    // ------------------------------------------------------------------ 进入极赏星球

    /**
     * 进入「极赏星球」：
     *  - 配置了 AppID → 先用 URL Scheme 直接拉起；没成功 → 支付宝搜索；搜索还不行且不是默认 AppID → 用默认 AppID 再兜底一次
     *  - 输入框留空（搜索模式）→ 先支付宝搜索；搜索没成功 → 自动用默认 AppID 兜底拉起
     */
    private fun openPlanet(appId: String): Boolean {
        if (appId.isNotBlank()) {
            if (openByScheme(appId)) return true
            Logs.i(this, "未直接进入极赏星球，改用支付宝搜索…")
            if (searchPlanet()) return true
            if (appId != Prefs.DEFAULT_APP_ID) {
                Logs.i(this, "搜索也没成功，改用极赏星球默认 AppID 兜底…")
                if (openByScheme(Prefs.DEFAULT_APP_ID)) return true
            }
            return false
        }
        if (searchPlanet()) return true
        Logs.i(this, "搜索方式没成功，改用极赏星球默认 AppID 兜底…")
        return openByScheme(Prefs.DEFAULT_APP_ID)
    }

    /** 用 alipays://platformapi/startapp?appId=xxx 直接拉起小程序，并等进入兑换码输入页 */
    private fun openByScheme(appId: String): Boolean {
        val uri = Uri.parse("alipays://platformapi/startapp?appId=$appId")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            Logs.i(this, "通过 AppID 拉起极赏星球：$appId")
            waitForAlipay(12_000) && waitForEntryAndClick(25_000)
        } catch (e: Throwable) {
            Logs.i(this, "拉起小程序失败（${e.message}）")
            false
        }
    }

    /** 备用方案：打开支付宝 → 回首页 → 点搜索框 → 输入“极赏星球” → 等结果 → 点小程序卡片 */
    private fun searchPlanet(): Boolean {
        val launch = packageManager.getLaunchIntentForPackage(ALIPAY_PKG)
        if (launch == null) {
            Logs.i(this, "没有找到支付宝")
            return false
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            startActivity(launch)
        } catch (e: Throwable) {
            Logs.i(this, "打开支付宝失败：${e.message}")
            return false
        }
        if (!waitForAlipay(12_000)) {
            Logs.i(this, "等待支付宝启动超时")
            return false
        }
        Logs.i(this, "在支付宝内搜索「$PLANET」…")
        pause(600)

        // 0) 支付宝不一定在首页（可能是冷启动的开屏广告 / 上次停留的页面 / 被切到了桌面）
        //    注意：只有“确认是支付宝的深层页面”才按返回；加载中/开屏/认不出的页面一律等，
        //    绝不能盲按返回（在首页按返回会直接把支付宝退回桌面，进而触发误触暂停）
        if (!settleToAlipayHome(9000)) {
            Logs.i(this, "未能确认回到支付宝首页，仍尝试寻找搜索框")
        }
        pause(300)

        // 1) 首页搜索框
        var box: AccessibilityNodeInfo? = null
        val boxDeadline = tNow() + 8000
        while (tNow() < boxDeadline && box == null) {
            checkActive()
            box = findHomeSearchBox()
            if (box == null) {
                val pkg = currentTopPkg()
                if (pkg.isNotEmpty() && pkg != ALIPAY_PKG && pkg != packageName) {
                    // 前台不是支付宝：重新拉回前台，而不是按返回
                    bringAlipayToFront()
                    pause(1200)
                    continue
                }
                pause(300)
            }
        }
        if (box == null) {
            Logs.i(this, "找不到支付宝首页的搜索框")
            autoDump("search:no-search-box")
            return false
        }
        clickNode(box)
        pause(1200)

        // 2) 搜索输入框
        var edit = waitForNode(5000) { n -> isEditable(n) && isVisible(n) }
        if (edit == null) {
            Logs.i(this, "点了搜索框但没出现输入页，再点一次")
            clickNode(box)
            pause(1000)
            edit = waitForNode(4000) { n -> isEditable(n) && isVisible(n) }
        }
        if (edit == null) {
            Logs.i(this, "找不到搜索输入框")
            autoDump("search:no-edit")
            return false
        }
        if (!setNodeText(edit, PLANET)) {
            Logs.i(this, "搜索词输入失败")
            autoDump("search:set-text-fail")
            return false
        }
        Logs.i(this, "已输入「$PLANET」，提交搜索…")
        pause(700)

        // 3) 提交搜索（最多 2 次：首次点「搜索」按钮，4 秒后还停在输入页才换回车重试一次）
        var lastSubmitAt = 0L
        var resultsSince = 0L
        var attempts = 0
        val deadline = tNow() + 16_000
        while (tNow() < deadline) {
            checkActive()
            val now = tNow()
            if (looksLikeResultsPage()) {
                if (resultsSince == 0L) {
                    resultsSince = now
                    Logs.i(this, "搜索结果页已加载，查找「$PLANET」入口…")
                }
                val card = findPlanetSearchResult()
                if (card != null) {
                    Logs.i(this, "点击「$PLANET」小程序卡片")
                    clickNode(card)
                    pause(1500)
                    if (waitForEntryAndClick(25_000)) return true
                    Logs.i(this, "点了小程序卡片，但没能进入兑换码页")
                    return false
                }
                val shortcut = findSearchShortcut()
                if (shortcut != null) {
                    Logs.i(this, "点击搜索页的「兑换码」直达入口")
                    clickNode(shortcut)
                    pause(1500)
                    if (waitForEntryAndClick(20_000)) return true
                    return false
                }
                // 实测（OPPO / Android 17）：搜索结果页的文字没有暴露给无障碍，只能看到几个可点击的空白区块。
                // 等 1.2 秒确认文字节点确实没有后，改为“点 Tab 行下方第一个全宽可点区块”的位置点击。
                if (now - resultsSince > 1200) {
                    val tapped = tapSearchResultBlock()
                    if (tapped) {
                        Logs.i(this, "按位置点击了搜索结果卡片，等待进入…")
                        pause(1600)
                        if (waitForEntryAndClick(20_000)) return true
                        Logs.i(this, "按位置点击后没有进入兑换码页")
                        return false
                    }
                }
                if (now - resultsSince > 8000) {
                    Logs.i(this, "结果页里没找到可点的「$PLANET」卡片")
                    break
                }
            } else if (attempts == 0 || (attempts == 1 && now - lastSubmitAt > 4000)) {
                // 还停在搜索输入页：提交一次；4 秒后仍在输入页才换一种方式重试一次（不会反复点）
                attempts++
                val btn = findSubmitNode(listOf("搜索"))
                if (attempts == 1) {
                    if (btn != null) {
                        Logs.i(this, "点击「搜索」按钮提交")
                        clickNode(btn)
                        lastSubmitAt = now
                    } else {
                        Logs.i(this, "没有找到搜索按钮，用回车键提交")
                        imeEnter(edit)
                        lastSubmitAt = now
                    }
                } else {
                    lastSubmitAt = now
                    if (btn != null) {
                        Logs.i(this, "仍停留在搜索输入页，再点一次「搜索」按钮")
                        clickNode(btn)
                    } else {
                        Logs.i(this, "仍停留在搜索输入页，改用回车键提交")
                        imeEnter(findFirstVisibleEdit() ?: edit)
                    }
                }
            }
            pause(400)
        }
        Logs.i(this, "搜索流程超时：没有点进「$PLANET」")
        autoDump("search:no-result")
        return false
    }

    /**
     * 搜索结果页没有可用的文字节点时的兜底：
     * 找出“分类 Tab 行下方、横向铺满屏幕的可点击区块”，按从上到下排序，
     * 点第一个（实测就是「极赏星球 支付宝 小程序」卡片那一行；最上面的营销 Banner 区块 top=0 会被排除）。
     */
    private fun tapSearchResultBlock(): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        if (w <= 0 || h <= 0) return false
        val nodes = alipayNodes()
        var tabsBottom = 0
        for (n in nodes) {
            if (!isVisible(n)) continue
            val t = nodeText(n).trim()
            if (t == "全部" || t == "综合" || t == "视频" || t == "生活号" || t == "服务") {
                val r = Rect()
                try {
                    n.getBoundsInScreen(r)
                } catch (_: Throwable) {
                    continue
                }
                if (r.width() > 0 && r.top < (h * 0.25).toInt()) tabsBottom = maxOf(tabsBottom, r.bottom)
            }
        }
        if (tabsBottom <= 0) tabsBottom = (h * 0.14).toInt()

        val blocks = ArrayList<Rect>()
        for (n in nodes) {
            if (!isVisible(n) || !n.isClickable) continue
            val r = Rect()
            try {
                n.getBoundsInScreen(r)
            } catch (_: Throwable) {
                continue
            }
            if (r.left > w * 0.05) continue
            if (r.right < w * 0.95) continue
            val hh = r.height()
            if (r.top < tabsBottom - 8) continue
            if (hh < (h * 0.045).toInt() || hh > (h * 0.30).toInt()) continue
            blocks.add(r)
        }
        if (blocks.isEmpty()) return false
        blocks.sortBy { it.top }
        val chosen = ArrayList<Rect>()
        for (r in blocks) {
            if (chosen.any { Math.abs(it.top - r.top) < 14 && Math.abs(it.bottom - r.bottom) < 14 }) continue
            chosen.add(r)
        }
        val first = chosen.firstOrNull() ?: return false
        val desc = chosen.joinToString("、") { "[${it.left},${it.top},${it.right},${it.bottom}]" }
        Logs.i(this, "结果页可点区块（按从上到下）：$desc；点击第一个区块中心 (${first.centerX()},${first.centerY()})")
        return tapPoint(first.centerX().toFloat(), first.centerY().toFloat())
    }

    private fun tapPoint(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return try {
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    private val marketingWords =
        listOf("红包", "瓜分", "好运", "最高", "即日起", "秒杀", "开抢", "盲盒", "官方店", "视频", "生活号")

    /**
     * 在支付宝搜索结果页里找“极赏星球”小程序卡片。
     * 页面上方常有「极赏星球 瓜分88888个好运红包」的营销 Banner，必须排除：
     *  - 文本里带营销词的候选直接过滤
     *  - 向上找祖先：先遇到“小程序”角标 → 是卡片（加分）；先遇到营销词且没有“小程序” → 是 Banner（大幅减分）
     */
    private fun findPlanetSearchResult(): AccessibilityNodeInfo? {
        val nodes = alipayNodes().filter { isVisible(it) && !isInsideEditable(it) }
        if (nodes.isEmpty()) return null
        val cands = nodes.filter { n ->
            val t = nodeText(n).trim()
            (t == PLANET || (t.contains(PLANET) && t.length <= 16)) &&
                marketingWords.none { t.contains(it) }
        }
        if (cands.isEmpty()) return null
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        for (c in cands) {
            var score = 0
            val t = nodeText(c).trim()
            if (t == PLANET) score += 6
            if (t.length <= 8) score += 2
            if (isClickableSelfOrAncestor(c)) score += 3
            var cur: AccessibilityNodeInfo? = c
            var depth = 0
            var hasMini = false
            var hasMarketing = false
            while (cur != null && depth < 6) {
                val sub = collectSubtreeTexts(cur)
                if (sub.any { it.contains("小程序") }) {
                    hasMini = true
                    break
                }
                if (sub.any { s -> marketingWords.any { s.contains(it) } }) hasMarketing = true
                cur = try {
                    cur.parent
                } catch (_: Throwable) {
                    null
                }
                depth++
            }
            if (hasMini) score += 12
            if (hasMarketing && !hasMini) score -= 30
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    private fun collectSubtreeTexts(root: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var count = 0
        while (queue.isNotEmpty() && count < 260) {
            val n = queue.removeFirst()
            count++
            val t = nodeText(n)
            if (t.isNotEmpty()) out.add(t)
            val cc = try {
                n.childCount
            } catch (_: Throwable) {
                0
            }
            for (i in 0 until cc) {
                try {
                    n.getChild(i)?.let { queue.add(it) }
                } catch (_: Throwable) {
                }
            }
        }
        return out
    }

    /** 搜索结果页里「兑换码 · 输入兑换码领专属优惠」的直达卡片 */
    private fun findSearchShortcut(): AccessibilityNodeInfo? {
        val nodes = alipayNodes().filter { isVisible(it) && !isEditable(it) }
        return nodes.firstOrNull {
            nodeText(it).trim() == "兑换码" && ENTRY_EXCLUDES.none { ex -> nodeText(it).contains(ex) }
        } ?: nodes.firstOrNull { nodeText(it).contains("输入兑换码") }
    }

    /**
     * 等待并进入“兑换码”输入页：
     * 关闭常见弹窗 → 点击“兑换码”入口 → 点击“点击输入”提示 → 出现可用的兑换码输入框即返回 true。
     */
    private fun waitForEntryAndClick(timeoutMs: Long): Boolean {
        val deadline = tNow() + timeoutMs
        var clicks = 0
        var lastEntryClickAt = 0L
        var planetSeenAt = 0L
        while (tNow() < deadline) {
            checkActive()
            dismissPopups()
            val texts = collectTexts()
            val now = tNow()
            val home = looksLikeAlipayHome(texts)
            val planetText = texts.any { it.contains(PLANET) } ||
                texts.any { t -> ENTRY_KEYWORDS.any { t.contains(it) } } ||
                texts.any { t -> CODE_PAGE_WORDS.any { t.contains(it) } }
            if (!home && planetText) {
                if (planetSeenAt == 0L) planetSeenAt = now
            } else if (home) {
                if (planetSeenAt > 0L && now - planetSeenAt > 1500) {
                    Logs.i(this, "已离开极赏星球页面（回到了支付宝首页）")
                    return false
                }
            }
            if (planetSeenAt > 0L) {
                if (findCodeInput() != null) return true
                val hint = findTextNode(INPUT_HINTS)
                if (hint != null) {
                    clickNode(hint)
                    pause(600)
                    if (findCodeInput() != null) return true
                }
                if (clicks < 6 && now - lastEntryClickAt > 5000) {
                    val entry = findTextNode(ENTRY_KEYWORDS, excludes = ENTRY_EXCLUDES)
                    if (entry != null && !isEditable(entry)) {
                        Logs.i(this, "点击“${nodeText(entry).take(12)}”入口")
                        clickNode(entry)
                        clicks++
                        lastEntryClickAt = tNow()
                        pause(1200)
                    }
                }
            }
            pause(350)
        }
        Logs.i(this, "等待进入兑换码输入页超时（${timeoutMs / 1000} 秒）")
        autoDump("entry-timeout")
        return false
    }

    // ------------------------------------------------------------------ 单个兑换码

    private fun redeemOne(code: String): RedeemResult {
        submittedCode = null
        if (findCodeInput() == null && !ensureRedeemPage()) {
            autoDump("redeem:no-input-page")
            throw IllegalStateException("无法回到兑换码输入页")
        }

        // 1) 找到兑换码输入框
        var edit = waitCodeInput(3000)
        if (edit == null) {
            val hint = findTextNode(INPUT_HINTS)
            if (hint != null) {
                clickNode(hint)
                pause(700)
            }
            edit = waitCodeInput(4000)
        }
        if (edit == null) {
            autoDump("redeem:no-input")
            return RedeemResult(code, Status.ERROR, "找不到兑换码输入框")
        }

        // 2) 填入兑换码
        if (!setNodeText(edit, code)) {
            clickNode(edit)
            pause(500)
            val edit2 = waitCodeInput(2000)
            if (edit2 == null || !setNodeText(edit2, code)) {
                autoDump("redeem:set-text-fail")
                return RedeemResult(code, Status.ERROR, "兑换码填入失败")
            }
        }
        pause(350)

        // 3) 点击兑换按钮（按钮可能晚一点点出现/变可用，最多等 3 秒）
        val submit = waitForSubmit(3000)
        if (submit == null) {
            autoDump("redeem:no-submit")
            return RedeemResult(code, Status.ERROR, "找不到兑换按钮")
        }
        // 提交前挂上“反馈窗口采集器”：记下兑换页所在窗口（输入框所在窗口）与提交前屏幕上已有的全部窗口
        val redeemWinId = try {
            (findCodeInput() ?: edit).windowId
        } catch (_: Throwable) {
            -1
        }
        val beforeWindowIds = allWindowIds()
        // 提交前页面上已有的可见文字（用于识别“提交后同一窗口里新冒出来的文字”——有的提示是页面内浮层而不是系统 Toast）
        val beforeTexts = try {
            HashSet(collectTexts())
        } catch (_: Throwable) {
            HashSet<String>()
        }
        val collector = OutcomeCollector(redeemWinId, beforeWindowIds)
        outcomeCollector = collector
        Logs.i(this, "  点击「${nodeText(submit).take(8)}」提交")
        try {
            val clicked = clickNode(submit)
            collector.note("提交点击=${if (clicked) "ok" else "失败"}；提交前窗口 ${beforeWindowIds.size} 个、文字 ${beforeTexts.size} 条")
            submittedCode = code
            // 4) 等“提交后新出现的窗口”（Toast / 弹窗）里的提示（命中关键词立刻返回；其它新提示稳定 1 秒后也会当结果返回）
            return waitOutcome(code, 5_000, collector, beforeWindowIds, beforeTexts)
        } finally {
            outcomeCollector = null
        }
    }

    private fun waitCodeInput(timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = tNow() + timeoutMs
        while (tNow() < deadline) {
            checkActive()
            val e = findCodeInput()
            if (e != null) return e
            pause(300)
        }
        return null
    }

    private fun waitForSubmit(timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = tNow() + timeoutMs
        while (tNow() < deadline) {
            checkActive()
            val s = findSubmitNode(SUBMIT_PRIMARY) ?: findSubmitNode(SUBMIT_SECONDARY)
            if (s != null) return s
            pause(300)
        }
        return null
    }

    /** 描述当前前台是什么应用 / 什么页面（日志 + 恢复判断用；只在工作线程调用） */
    private fun describeForeground(): String {
        return try {
            val pkg = currentTopPkg()
            when {
                pkg == ALIPAY_PKG -> {
                    val texts = collectTexts()
                    when {
                        findCodeInput() != null -> "支付宝·极赏星球兑换码页"
                        looksLikeAlipayHome(texts) -> "支付宝·首页"
                        looksLikeResultsPage() -> "支付宝·搜索结果页"
                        texts.any { it.contains(PLANET) } ||
                            texts.any { t -> CODE_PAGE_WORDS.any { t.contains(it) } } -> "支付宝·极赏星球页面"
                        else -> "支付宝·其他页面"
                    }
                }
                pkg.isEmpty() -> "未知页面"
                pkg == packageName -> "星券助手"
                isForeignApp(pkg) -> "其他应用（${appLabel(pkg)}）"
                else -> "系统界面（$pkg）"
            }
        } catch (_: Throwable) {
            "未知页面"
        }
    }

    /**
     * 确保已经进入「极赏星球」的兑换码输入页——无论此刻停在哪：
     *  - 已在兑换码输入页 → 直接 true
     *  - 在极赏星球自己的页面（首页 / 弹窗 / 兑换结果页…）→ 先点“再次兑换 / 兑换码入口 / 点击输入”，不行再按一次返回（仅限确认的深层页面）
     *  - 在支付宝首页 / 搜索结果页 / 别的 App / 桌面 → 用 AppID 的 URL Scheme 直接重新拉起（openPlanet 内含支付宝搜索兜底）
     * 绝不盲按返回：支付宝首页按返回会退到桌面（上一版“暂停后继续会退回桌面”的根因之一）。
     */
    private fun ensureRedeemPage(): Boolean {
        if (findCodeInput() != null) return true
        val pkg = currentTopPkg()
        if (pkg == ALIPAY_PKG) {
            dismissPopups()
            if (findCodeInput() != null) return true
            val texts = collectTexts()
            val atHomeOrResults = looksLikeAlipayHome(texts) || looksLikeResultsPage()
            if (!atHomeOrResults) {
                // 极赏星球自己的页面，或支付宝里的其他深层页面：先试着直接点回兑换码页
                if (tryReachCodeInput(3000)) return true
                if (looksLikeDeepAlipayPage()) {
                    Logs.i(this, "尝试返回上一级页面…")
                    try {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    } catch (_: Throwable) {
                    }
                    pause(900)
                    if (tryReachCodeInput(2500)) return true
                }
            }
        }
        Logs.i(this, "重新进入「极赏星球」…")
        return openPlanet(Prefs.getAppId(this)) && waitCodeInput(3000) != null
    }

    /** 在“极赏星球”相关页面里尝试点回兑换码输入页：再次兑换 → 兑换码入口 → 点击输入 */
    private fun tryReachCodeInput(timeoutMs: Long): Boolean {
        val deadline = tNow() + timeoutMs
        while (tNow() < deadline) {
            checkActive()
            dismissPopups()
            if (findCodeInput() != null) return true
            val again = findTextNode(RE_ENTRY_TEXTS)
            if (again != null && !isEditable(again)) {
                Logs.i(this, "点击“${nodeText(again).take(10)}”")
                clickNode(again)
                pause(800)
                if (waitCodeInput(1500) != null) return true
            }
            if (findCodeInput() != null) return true
            val entry = findTextNode(ENTRY_KEYWORDS, excludes = ENTRY_EXCLUDES)
            if (entry != null && !isEditable(entry)) {
                Logs.i(this, "点击“${nodeText(entry).take(12)}”入口")
                clickNode(entry)
                pause(900)
                if (waitCodeInput(1500) != null) return true
            }
            val hint = findTextNode(INPUT_HINTS)
            if (hint != null) {
                clickNode(hint)
                pause(600)
                if (waitCodeInput(1500) != null) return true
            }
            pause(300)
        }
        return false
    }

    private fun findSubmitNode(words: List<String>): AccessibilityNodeInfo? {
        val hits = alipayNodes().filter { n ->
            isVisible(n) && n.isEnabled && !isEditable(n) && nodeText(n).trim() in words
        }
        if (hits.isEmpty()) return null
        return hits.firstOrNull { isClickableSelfOrAncestor(it) } ?: hits.first()
    }

    private fun setNodeText(node: AccessibilityNodeInfo, value: String): Boolean {
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            pause(300)
            val cur = findCodeInput()
            if (cur != null && cur.text?.toString() == value) return true
            // 有些自定义输入框拿不到 text 回读，ACTION_SET_TEXT 返回成功就先继续
            if (ok) return true
        } catch (_: Throwable) {
        }
        return false
    }

    private fun imeEnter(node: AccessibilityNodeInfo) {
        try {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } catch (_: Throwable) {
        }
    }

    /**
     * 提交后只读「兑换反馈窗口」——提交后新出现的窗口（Toast 窗口 / 对话框窗口，任何包名、任何窗口类型都算）：
     *  - 采集器收到的事件文本：Toast 的 TYPE_NOTIFICATION_STATE_CHANGED（event.text 就是提示原文）、
     *    新窗口的 TYPE_WINDOW_STATE_CHANGED / 内容变化事件；
     *  - 轮询 windows 列表里新出现的窗口，直接把它的可见文字读出来（不再靠整页文本对比去猜）。
     * 判定：
     *  - 出现“兑换成功 / 已存入…” → 成功（detail = 弹窗原文；稍等 0.35 秒再收一次，把晚渲染的券信息带上）
     *  - 出现安全验证类文字 → 触发验证（停止后续兑换）
     *  - 其它新文案稳定 1 秒没变 → 作为“未成功”的提示原文直接返回
     *  - 一直没有任何新窗口 / 新文案 → 等到 timeoutMs 返回“没有提示”
     */
    private fun waitOutcome(
        code: String,
        timeoutMs: Long,
        collector: OutcomeCollector,
        beforeWindowIds: Set<Int>,
        beforeTexts: Set<String>
    ): RedeemResult {
        val start = tNow()
        var firstSeenAt = 0L
        var lastTexts = ""
        val seenDescs = LinkedHashSet<String>()
        while (tNow() - start < timeoutMs) {
            checkActive()

            val winTexts = ArrayList<String>()
            for (t in collector.snapshot()) if (t !in winTexts) winTexts.add(t)
            val scan = scanNewWindows(beforeWindowIds)
            if (scan.descs.isNotEmpty()) seenDescs.addAll(scan.descs)
            if (scan.texts.isNotEmpty()) {
                collector.addAll(scan.texts)
                for (t in scan.texts) if (t !in winTexts) winTexts.add(t)
            }
            // 同一窗口里“提交后新冒出来的文字”：有的提示不是系统 Toast，而是页面内浮层（同一窗口里新增的提示文字）
            val fresh = freshPageTexts(beforeTexts)
            if (fresh.isNotEmpty()) {
                collector.note("页内新增|${fresh.joinToString("/").take(48)}")
                for (t in fresh) {
                    collector.add(t)
                    if (t !in winTexts) winTexts.add(t)
                }
            }
            // 一次收到太多条（不是 Toast / 弹窗该有的量）就不当反馈
            if (winTexts.size > 8) winTexts.clear()

            if (winTexts.isNotEmpty()) {
                val joined = winTexts.joinToString(" | ")
                if (joined != lastTexts) {
                    lastTexts = joined
                    firstSeenAt = tNow()
                }
                if (SUCCESS_WORDS.any { joined.contains(it) }) {
                    pause(350)
                    val extra = ArrayList<String>()
                    for (t in collector.snapshot()) if (t !in extra) extra.add(t)
                    for (t in scanNewWindows(beforeWindowIds).texts) if (t !in extra) extra.add(t)
                    val after = if (extra.size in 1..8) extra else winTexts
                    val detail = shortDetail(after.joinToString(" | "))
                    Logs.i(this, "    页面提示：$detail")
                    return RedeemResult(code, Status.SUCCESS, detail)
                }
                if (RISK_WORDS.any { joined.contains(it) }) {
                    val detail = shortDetail(joined)
                    Logs.i(this, "    页面提示：$detail")
                    return RedeemResult(code, Status.RISK, detail)
                }
                if (tNow() - firstSeenAt >= 1000) {
                    val detail = shortDetail(joined)
                    Logs.i(this, "    页面提示：$detail")
                    return RedeemResult(code, Status.FAIL, detail)
                }
            } else if (lastTexts.isNotEmpty()) {
                lastTexts = ""
                firstSeenAt = 0L
            }
            pause(200)
        }
        val extraDesc = if (seenDescs.isEmpty()) "" else "（期间出现过新窗口：${seenDescs.joinToString("；")}）"
        val dbg = collector.debugSnapshot()
        val dbgText = if (dbg.isEmpty()) {
            "期间没有收到任何无障碍事件，页面上也没有新增文字"
        } else {
            "期间事件/变化共 ${dbg.size} 条：" + dbg.takeLast(14).joinToString("；")
        }
        Logs.i(this, "    等了 ${timeoutMs / 1000} 秒，没有出现兑换反馈弹窗$extraDesc；$dbgText")
        try {
            autoDump("outcome:none")
        } catch (_: Throwable) {
        }
        return RedeemResult(code, Status.UNKNOWN, "等了 ${timeoutMs / 1000} 秒，没有出现反馈提示")
    }

    /**
     * 支付宝页面窗口里“提交后新冒出来的文字”（提交前已有的页面文字不算）：
     * 有的兑换提示不是系统 Toast，而是页面内浮层。只取 3~40 个字、至少含一个汉字、不是“关闭/确定”这类按钮字的。
     */
    private fun freshPageTexts(before: Set<String>): List<String> {
        if (before.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        try {
            for (t in collectTexts()) {
                if (t in before) continue
                if (t.length < 3 || t.length > 40) continue
                if (isFeedbackStatic(t)) continue
                if (t.none { ch -> ch in '\u4e00'..'\u9fff' }) continue
                if (t !in out) out.add(t)
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /** 提交前屏幕上已有的全部窗口 id（不分包名/类型；提交后出现“新 id 的窗口”就是反馈窗口） */
    private fun allWindowIds(): Set<Int> {
        val out = HashSet<Int>()
        try {
            windows?.forEach { w -> if (w != null) out.add(w.id) }
        } catch (_: Throwable) {
        }
        return out
    }

    private class WindowScan(val texts: List<String>, val descs: List<String>)

    /**
     * 扫描提交后“新出现”的窗口（Toast / 对话框窗口，不限包名与窗口类型）：
     *  - window id 不在提交前的集合里、不是输入法键盘、不是星券助手自己的悬浮窗 → 反馈窗口候选；
     *  - 读出其中的可见文字（已去重）；同时返回窗口描述（超时时写进日志，方便排查）。
     * 不再按包名/窗口类型过滤状态栏或别的 App：提交前就存在的窗口 id 本来就不在“新窗口”里。
     */
    private fun scanNewWindows(beforeWindowIds: Set<Int>): WindowScan {
        val out = LinkedHashSet<String>()
        val descs = ArrayList<String>()
        try {
            windows?.forEach { w ->
                try {
                    if (w == null) return@forEach
                    if (w.id in beforeWindowIds) return@forEach
                    if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@forEach
                    val r = w.root
                    val pkg = try {
                        r?.packageName?.toString().orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    if (pkg == packageName) return@forEach
                    descs.add("pkg=$pkg type=${w.type} root=${if (r == null) "null" else "ok"}")
                    if (r == null) return@forEach
                    val nodes = ArrayList<AccessibilityNodeInfo>()
                    collectTree(r, nodes)
                    for (n in nodes) {
                        if (!isVisible(n)) continue
                        val t = nodeText(n)
                        if (t.length >= 2 && !isFeedbackStatic(t)) out.add(t)
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        return WindowScan(ArrayList(out), descs)
    }

    /** 反馈弹窗 / Toast 里常见的按钮和静态文字（不是提示正文） */
    private fun isFeedbackStatic(t: String): Boolean {
        val s = t.trim()
        if (s.length <= 1) return true
        return s in FEEDBACK_STATIC_WORDS
    }

    private fun shortDetail(joined: String): String {
        val s = joined.replace(" | ", " · ").trim()
        return if (s.length > 60) s.take(60) + "…" else s
    }

    // ------------------------------------------------------------------ 弹窗

    /**
     * 只在“极赏星球页面”语境里关闭弹窗。
     * “关闭”特别处理：屏幕顶部 160dp 以内的是支付宝小程序的胶囊关闭按钮，点了会直接退出小程序回到首页！
     */
    private fun dismissPopups() {
        // 已经在兑换码输入页（弹层里有输入框 + “兑换”按钮）时不再去点任何“关闭”，免得把兑换弹层关掉
        if (findCodeInput() != null) return
        val nodes = alipayNodes()
        val visibleTexts = ArrayList<String>()
        for (n in nodes) {
            if (isVisible(n)) {
                val t = nodeText(n)
                if (t.isNotEmpty()) visibleTexts.add(t)
            }
        }
        val inPlanet = visibleTexts.any { it.contains(PLANET) } ||
            visibleTexts.any { t -> CODE_PAGE_WORDS.any { t.contains(it) } }
        if (!inPlanet) return

        val minCloseY = dp(CLOSE_MIN_Y_DP)
        for (n in nodes) {
            if (!isVisible(n)) continue
            val t = nodeText(n).trim()
            if (t.isEmpty() || t.length > 6) continue
            val isClose = POPUP_CLOSE_TEXTS.any { t == it }
            val isPopup = POPUP_TEXTS.any { t == it }
            if (!isClose && !isPopup) continue
            if (!isClickableSelfOrAncestor(n)) continue
            if (isClose) {
                val r = Rect()
                try {
                    n.getBoundsInScreen(r)
                } catch (_: Throwable) {
                    continue
                }
                if (r.centerY() < minCloseY) continue // 顶部胶囊「关闭」= 退出小程序，绝不点
                Logs.i(this, "关闭弹窗：$t（y=${r.centerY()}px）")
            } else {
                Logs.i(this, "关闭弹窗：$t")
            }
            clickNode(n)
            pause(300)
            return
        }
    }

    // ------------------------------------------------------------------ 页面结构抓取（排查用）

    /** 把当前屏幕（所有可见窗口）的无障碍节点结构保存下来，返回字符数；供悬浮球「抓页面」和失败时自动调用 */
    fun capturePage(tag: String): Int {
        val sb = StringBuilder()
        val now = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        sb.append("### 页面结构 [").append(tag).append("] ").append(now).append('\n')
        val dm = resources.displayMetrics
        sb.append("屏幕 ").append(dm.widthPixels).append('x').append(dm.heightPixels)
            .append(" density=").append(dm.density).append('\n')

        val roots = ArrayList<Pair<AccessibilityWindowInfo?, AccessibilityNodeInfo>>()
        val seenWindowIds = HashSet<Int>()
        try {
            val active = rootInActiveWindow
            if (active != null) {
                roots.add(Pair(null, active))
                seenWindowIds.add(active.windowId)
            }
        } catch (_: Throwable) {
        }
        try {
            val ws = windows
            if (ws != null) {
                for (w in ws) {
                    if (w == null) continue
                    if (!seenWindowIds.add(w.id)) continue
                    val r = try {
                        w.root
                    } catch (_: Throwable) {
                        null
                    }
                    if (r != null) roots.add(Pair(w, r))
                }
            }
        } catch (_: Throwable) {
        }

        for ((w, root) in roots) {
            val pkg = try {
                root.packageName?.toString().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            if (pkg == packageName) continue // 跳过自己的悬浮球
            val title = try {
                w?.title?.toString().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            sb.append("# 窗口 pkg=").append(pkg)
            if (w != null) sb.append(" id=").append(w.id).append(" type=").append(w.type)
            if (title.isNotEmpty()) sb.append(" title=").append(title)
            sb.append('\n')
            dumpTree(root, sb, 600)
            if (sb.length > 22000) break
        }
        val out = sb.toString().take(24000)
        try {
            Prefs.setUiDump(this, out)
        } catch (_: Throwable) {
        }
        Logs.i(this, "已保存页面结构（$tag，${out.length} 字符）；可在星券助手右上角「⋮」→「复制诊断」")
        return out.length
    }

    private fun dumpTree(root: AccessibilityNodeInfo, sb: StringBuilder, budget: Int) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var count = 0
        while (queue.isNotEmpty() && count < budget && sb.length < 21000) {
            val n = queue.removeFirst()
            count++
            try {
                if (isVisible(n)) {
                    val cls = n.className?.toString()?.substringAfterLast('.').orEmpty()
                    val t = n.text?.toString()?.trim()?.replace('\n', ' ').orEmpty()
                    val d = n.contentDescription?.toString()?.trim()?.replace('\n', ' ').orEmpty()
                    val h = try {
                        n.hintText?.toString()?.trim()?.replace('\n', ' ').orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    val clickable = n.isClickable
                    val editable = n.isEditable
                    if (t.isNotEmpty() || d.isNotEmpty() || h.isNotEmpty() || clickable || editable) {
                        val r = Rect()
                        try {
                            n.getBoundsInScreen(r)
                        } catch (_: Throwable) {
                        }
                        sb.append("  ").append(cls)
                        sb.append(" [").append(r.left).append(',').append(r.top).append(',')
                            .append(r.right).append(',').append(r.bottom).append(']')
                        if (t.isNotEmpty()) sb.append(" text=\"").append(t.take(60)).append('"')
                        if (h.isNotEmpty() && h != t) sb.append(" hint=\"").append(h.take(60)).append('"')
                        if (d.isNotEmpty() && d != t) sb.append(" desc=\"").append(d.take(60)).append('"')
                        if (editable) sb.append(" EDIT")
                        if (clickable) sb.append(" CLK")
                        if (!n.isEnabled) sb.append(" OFF")
                        sb.append('\n')
                    }
                }
                val cc = try {
                    n.childCount
                } catch (_: Throwable) {
                    0
                }
                for (i in 0 until cc) {
                    try {
                        n.getChild(i)?.let { queue.add(it) }
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun autoDump(tag: String) {
        try {
            capturePage(tag)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 页面识别辅助

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    /** 支付宝首页：底部有 首页 / 我的 等 Tab */
    private fun looksLikeAlipayHome(texts: List<String>): Boolean {
        val home = texts.any { it == "首页" || it.startsWith("首页") }
        val mine = texts.any { it == "我的" || it.startsWith("我的") }
        if (!home || !mine) return false
        val tab = HOME_TAB_WORDS.count { w -> texts.any { it == w || it.startsWith(w) } }
        return tab >= 1
    }

    /**
     * 支付宝搜索结果页：顶部有 全部 / 综合 + 那排分类 Tab（至少命中 3 个）。
     * 注意：支付宝首页也常出现「全部 / 视频 / 理财」这类字样，必须先排除首页
     * （否则首页会被当成搜索结果页 → 被当成“深层页面”按返回 → 支付宝直接退到桌面）。
     */
    private fun looksLikeResultsPage(): Boolean {
        val texts = collectTexts()
        if (looksLikeAlipayHome(texts)) return false
        if (texts.any { it == "首页" || it.startsWith("首页") } && texts.any { it == "我的" || it.startsWith("我的") }) return false
        if (!texts.any { it == "全部" || it == "综合" }) return false
        val score = RESULT_TAB_WORDS.count { w -> texts.any { it == w } }
        return score >= 3
    }

    private fun isAtAlipayHomeNow(): Boolean {
        val pkg = try {
            safeRoot()?.packageName?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
        if (!pkg.contains("alipay", ignoreCase = true)) return false
        val texts = collectTexts()
        if (looksLikeAlipayHome(texts)) return true
        val hasSearchBox = findHomeSearchBox() != null
        val miniContent = texts.any { it.contains(PLANET) || CODE_PAGE_WORDS.any { w -> it.contains(w) } }
        return hasSearchBox && !miniContent
    }

    /** 当前前台窗口的包名 */
    private fun currentTopPkg(): String = try {
        safeRoot()?.packageName?.toString() ?: ""
    } catch (_: Throwable) {
        ""
    }

    /** 把支付宝拉回前台（不会退回桌面） */
    private fun bringAlipayToFront(): Boolean {
        return try {
            val i = packageManager.getLaunchIntentForPackage(ALIPAY_PKG) ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(i)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 能不能确认支付宝此刻在“非首页的深层页面”（搜索结果 / 小程序 / 兑换页 / 搜索输入页） */
    private fun looksLikeDeepAlipayPage(): Boolean {
        val texts = collectTexts()
        if (texts.isEmpty()) return false
        // 首页永远不算深层页面（首页上也可能出现“兑换码/搜索”等字样）
        if (looksLikeAlipayHome(texts)) return false
        if (looksLikeResultsPage()) return true
        if (texts.any { it.contains(PLANET) }) return true
        if (texts.any { t -> CODE_PAGE_WORDS.any { t.contains(it) } }) return true
        for (n in alipayNodes()) {
            try {
                if (isVisible(n) && isEditable(n) && nodeText(n).contains("搜索")) return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    /** 支付宝冷启动开屏广告的「跳过」（只在支付宝窗口里找） */
    private fun tryClickSkipAd() {
        for (n in alipayNodes()) {
            if (!isVisible(n)) continue
            val t = nodeText(n).trim()
            if (t == "跳过" || t == "跳过广告") {
                if (clickNode(n)) {
                    Logs.i(this, "点了开屏广告的「$t」")
                    pause(700)
                }
                return
            }
        }
    }

    /**
     * 确保支付宝停在首页（或首页搜索框可见）。
     * 关键：只有在“确认当前是支付宝的深层页面”时才按返回（最多 3 次）；
     * 开屏/加载中/认不出的页面一律等（绝不盲按返回，否则会把支付宝直接退到桌面）；
     * 如果发现前台已经不是支付宝，就把支付宝拉回前台而不是按返回。
     */
    private fun settleToAlipayHome(timeoutMs: Long): Boolean {
        val deadline = tNow() + timeoutMs
        var backs = 0
        var relaunches = 0
        while (tNow() < deadline) {
            checkActive()
            val pkg = currentTopPkg()
            if (pkg == ALIPAY_PKG) {
                if (isAtAlipayHomeNow()) return true
                tryClickSkipAd()
                if (isAtAlipayHomeNow()) return true
                if (looksLikeDeepAlipayPage() && backs < 3) {
                    Logs.i(this, "支付宝停在深层页面，按返回回首页（第 ${backs + 1} 次）")
                    backs++
                    try {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    } catch (_: Throwable) {
                    }
                    pause(1000)
                    continue
                }
            } else if (pkg.isNotEmpty() && pkg != packageName && relaunches < 2) {
                relaunches++
                Logs.i(this, "前台不是支付宝（${appLabel(pkg)}），把支付宝拉回前台…")
                bringAlipayToFront()
                pause(1500)
                continue
            }
            pause(400)
        }
        return isAtAlipayHomeNow()
    }

    /** 支付宝首页的搜索入口（只看支付宝窗口；可点击、文本含“搜索”且不是输入框） */
    private fun findHomeSearchBox(): AccessibilityNodeInfo? {
        val nodes = alipayNodes().filter { isVisible(it) && !isEditable(it) }
        val cands = nodes.filter { nodeText(it).contains("搜索") }
        if (cands.isEmpty()) return null
        return cands.firstOrNull { nodeText(it).trim() == "搜索" && isClickableSelfOrAncestor(it) && isNearTop(it) }
            ?: cands.firstOrNull { nodeText(it).trim() == "搜索" && isClickableSelfOrAncestor(it) }
            ?: cands.firstOrNull { isClickableSelfOrAncestor(it) && nodeText(it).trim().length <= 16 && isNearTop(it) }
            ?: cands.firstOrNull { isClickableSelfOrAncestor(it) && nodeText(it).trim().length <= 16 }
            ?: cands.firstOrNull { isNearTop(it) }
    }

    /** 节点中心是否在屏幕上半部分（首页搜索框在顶部；避免误点页面下方带“搜索”字样的内容） */
    private fun isNearTop(n: AccessibilityNodeInfo): Boolean {
        return try {
            val r = Rect()
            n.getBoundsInScreen(r)
            val h = resources.displayMetrics.heightPixels
            r.centerY() in 1..(h * 0.45).toInt() + 1
        } catch (_: Throwable) {
            false
        }
    }

    private fun findFirstVisibleEdit(): AccessibilityNodeInfo? {
        return alipayNodes().firstOrNull { isEditable(it) && isVisible(it) }
    }

    // ------------------------------------------------------------------ 节点工具

    private fun safeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (_: Throwable) {
        null
    }

    private fun collectTree(root: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var count = 0
        while (queue.isNotEmpty() && count < 1600) {
            val n = queue.removeFirst()
            count++
            out.add(n)
            val cc = try {
                n.childCount
            } catch (_: Throwable) {
                0
            }
            for (i in 0 until cc) {
                try {
                    n.getChild(i)?.let { queue.add(it) }
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 节点文本：优先 text → hint（输入框的占位提示）→ contentDescription */
    private fun nodeText(n: AccessibilityNodeInfo): String {
        return try {
            val t = n.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) return t
            val h = try {
                n.hintText?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            if (h.isNotEmpty()) return h
            n.contentDescription?.toString()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun isVisible(n: AccessibilityNodeInfo): Boolean = try {
        n.isVisibleToUser
    } catch (_: Throwable) {
        false
    }

    private fun isEditable(n: AccessibilityNodeInfo): Boolean = try {
        n.isEditable || (n.className?.toString()?.contains("EditText") == true)
    } catch (_: Throwable) {
        false
    }

    /** 当前页面是否有“兑换”语境（防止把支付宝首页的搜索框当成兑换码输入框） */
    private fun hasRedeemContext(): Boolean {
        for (n in alipayNodes()) {
            if (!isVisible(n)) continue
            val t = nodeText(n)
            if (t.isNotEmpty() && CODE_PAGE_WORDS.any { t.contains(it) }) return true
        }
        return false
    }

    /** 兑换码输入框：可编辑、不是支付宝搜索框，且当前页面是兑换相关页面 */
    private fun isCodeInput(n: AccessibilityNodeInfo): Boolean {
        return try {
            if (!isVisible(n) || !isEditable(n)) return false
            val t = nodeText(n)
            !t.contains("搜索") && !t.contains(PLANET) && t.length <= 40
        } catch (_: Throwable) {
            false
        }
    }

    private fun findCodeInput(): AccessibilityNodeInfo? {
        val edit = alipayNodes().firstOrNull { isCodeInput(it) } ?: return null
        if (!hasRedeemContext()) return null
        return edit
    }

    private fun isInsideEditable(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 4) {
            if (isEditable(cur)) return true
            cur = try {
                cur.parent
            } catch (_: Throwable) {
                null
            }
            depth++
        }
        return false
    }

    private fun findTextNode(keywords: List<String>, excludes: List<String> = emptyList()): AccessibilityNodeInfo? {
        for (n in alipayNodes()) {
            if (!isVisible(n)) continue
            val t = nodeText(n)
            if (t.isEmpty()) continue
            if (excludes.any { t.contains(it) }) continue
            if (keywords.any { t.contains(it) }) return n
        }
        return null
    }

    private fun waitForNode(timeoutMs: Long, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val deadline = tNow() + timeoutMs
        while (tNow() < deadline) {
            checkActive()
            for (n in alipayNodes()) {
                val ok = try {
                    isVisible(n) && predicate(n)
                } catch (_: Throwable) {
                    false
                }
                if (ok) return n
            }
            pause(300)
        }
        return null
    }

    /** 当前可见的“支付宝自己的窗口”根节点（不含系统状态栏、悬浮球、输入法、别的应用） */
    private fun alipayRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        val seen = HashSet<Int>()
        val add: (AccessibilityNodeInfo?) -> Unit = { r ->
            try {
                if (r != null && r.packageName?.toString() == ALIPAY_PKG && seen.add(r.windowId)) {
                    roots.add(r)
                }
            } catch (_: Throwable) {
            }
        }
        try {
            add(safeRoot())
        } catch (_: Throwable) {
        }
        try {
            windows?.forEach { w ->
                try {
                    // 只取“应用窗口”：系统状态栏 / 通知（例如「秒杀订阅提醒」）、输入法、悬浮窗的文本都不算
                    if (w != null && w.type == AccessibilityWindowInfo.TYPE_APPLICATION) add(w.root)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        return roots
    }

    /** 支付宝窗口里的全部节点 */
    private fun alipayNodes(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (r in alipayRoots()) collectTree(r, out)
        return out
    }

    /**
     * 收集当前支付宝页面的可见文本。
     * 只读支付宝自己的窗口：系统状态栏的网速/通知、悬浮球、别的应用都不算，避免被当成“兑换后的新提示”。
     */
    private fun collectTexts(): List<String> {
        val out = ArrayList<String>()
        for (n in alipayNodes()) {
            if (!isVisible(n)) continue
            val t = nodeText(n)
            if (t.isNotEmpty()) out.add(t)
        }
        return out.distinct()
    }

    private fun isClickableSelfOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            try {
                if (cur.isClickable) return true
                cur = cur.parent
            } catch (_: Throwable) {
                return false
            }
            depth++
        }
        return false
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        // 1) 自身或最近的可点击祖先执行 ACTION_CLICK
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            try {
                if (cur.isClickable && cur.isEnabled && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                cur = cur.parent
            } catch (_: Throwable) {
                break
            }
            depth++
        }
        // 2) 兜底：按节点区域中心模拟一次手势点击
        val r = Rect()
        try {
            node.getBoundsInScreen(r)
        } catch (_: Throwable) {
            return false
        }
        if (r.width() <= 0 || r.height() <= 0) return false
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return try {
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    private fun waitForAlipay(timeoutMs: Long): Boolean {
        val deadline = tNow() + timeoutMs
        while (tNow() < deadline) {
            checkActive()
            val pkg = safeRoot()?.packageName?.toString() ?: ""
            if (pkg.contains("alipay", ignoreCase = true)) return true
            pause(300)
        }
        return false
    }
}
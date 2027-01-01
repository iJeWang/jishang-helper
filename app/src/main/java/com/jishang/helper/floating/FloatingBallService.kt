package com.jishang.helper.floating

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.jishang.helper.MainActivity
import com.jishang.helper.R
import com.jishang.helper.auto.RedeemAccessibilityService
import com.jishang.helper.data.Prefs

/**
 * 悬浮控制球（需要「显示在其他应用上层」权限）：
 *  - 可拖动的小圆球，点按展开面板
 *  - 面板按钮：开始 / 暂停 / 继续 / 停止 / 隐藏悬浮球
 *  - 颜色表示状态：靛蓝=空闲，绿色=运行中，橙色=已暂停
 * 以前台服务运行，保证在支付宝界面上也能点到。
 */
class FloatingBallService : Service() {

    companion object {
        @Volatile
        var instance: FloatingBallService? = null
            private set

        private const val CHANNEL_ID = "floating"
        private const val NOTIFY_ID = 3001
        private const val BALL_SIZE_DP = 48
        /** 展开面板约占高度：6 个按钮 ×(38+5) + 上下内边距 12 + 与球间距 6 ≈ 276dp，留一点余量 */
        private const val PANEL_RESERVE_DP = 286

        private const val C_PRIMARY = 0xFF4F46E5.toInt()
        private const val C_OK = 0xFF16A34A.toInt()
        private const val C_WARN = 0xFFD97706.toInt()
        private const val C_RED = 0xFFDC2626.toInt()
        private const val C_GRAY = 0xFF475569.toInt()
        private const val C_SOFT = 0xFFF1F5F9.toInt()
        private const val C_BORDER = 0xFFE5E7EB.toInt()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private lateinit var root: LinearLayout
    private lateinit var ball: TextView
    private lateinit var panel: LinearLayout
    private lateinit var btnStart: TextView
    private lateinit var btnPause: TextView
    private lateinit var btnResume: TextView
    private lateinit var btnStop: TextView
    private lateinit var btnDump: TextView

    /** 最近任务被划掉时还有兑换任务在跑：等任务结束（停止/完成）后自动收起悬浮球，不留到桌面上 */
    private var taskRemovedWhileBusy = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureChannel()
        startForeground(NOTIFY_ID, buildNotification())
        showOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        syncState()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 用户从最近任务里把助手划掉：
     *  - 当前没有在跑兑换任务 → 悬浮球一起收掉，不留在桌面上（主界面按返回退出时由 MainActivity.onDestroy 停服务）
     *  - 正在跑/已暂停的任务需要悬浮球继续控制 → 先留着，任务结束后的 syncState 里再自动收起
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (RedeemAccessibilityService.instance?.isBusy() == true) {
            taskRemovedWhileBusy = true
        } else {
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try {
            if (::root.isInitialized) wm?.removeView(root)
        } catch (_: Throwable) {
        }
        windowParams = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    /** 旋转屏幕 / 折叠屏展开或合上后，把悬浮窗重新夹回新屏幕范围内，避免跑到屏幕外点不到 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val manager = wm ?: return
        val params = windowParams ?: return
        if (!::root.isInitialized) return
        val dm = resources.displayMetrics
        params.x = params.x.coerceIn(0, (dm.widthPixels - dp(48)).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (dm.heightPixels - dp(48) - dp(PANEL_RESERVE_DP)).coerceAtLeast(0))
        try {
            manager.updateViewLayout(root, params)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 通知

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "悬浮控制按钮", NotificationManager.IMPORTANCE_LOW).apply {
            description = "保持悬浮控制按钮在后台可用的常驻通知"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("极赏助手 · 悬浮按钮已开启")
            .setContentText("点悬浮球可快速 开始 / 暂停 / 继续 / 停止")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    // ------------------------------------------------------------------ 悬浮层

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun circle(fill: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        setStroke(dp(2), 0x44FFFFFF)
    }

    private fun makePanelButton(text: String, color: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(color)
        setPadding(dp(6), 0, dp(6), 0)
        background = rounded(C_SOFT, 10)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(38)
        ).apply { topMargin = dp(5) }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        wm = windowManager

        val metrics = resources.displayMetrics
        val sw = metrics.widthPixels
        val sh = metrics.heightPixels
        val ballSize = dp(BALL_SIZE_DP)
        val panelReserve = dp(PANEL_RESERVE_DP)

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = rounded(Color.WHITE, 14, C_BORDER)
            elevation = dp(8).toFloat()
            visibility = View.GONE
        }
        btnStart = makePanelButton("▶  开始", C_PRIMARY) { onStartClick() }
        btnPause = makePanelButton("⏸  暂停", C_WARN) { onPauseClick() }
        btnResume = makePanelButton("▶  继续", C_OK) { onResumeClick() }
        btnStop = makePanelButton("⏹  停止", C_RED) { onStopClick() }
        btnDump = makePanelButton("🔍  抓页面", C_GRAY) { onDumpClick() }
        val btnHide = makePanelButton("✕  隐藏悬浮球", C_GRAY) { hideBall() }
        listOf(btnStart, btnPause, btnResume, btnStop, btnDump, btnHide).forEach { panel.addView(it) }

        ball = TextView(this).apply {
            text = "赏"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            contentDescription = "极赏助手悬浮按钮，点按展开开始 / 暂停 / 停止"
            background = circle(C_PRIMARY)
            elevation = dp(6).toFloat()
        }

        // 先球后面板：展开时面板向下生长，球的位置不动
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(ball, LinearLayout.LayoutParams(ballSize, ballSize))
        root.addView(
            panel,
            LinearLayout.LayoutParams(dp(120), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        )

        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val sx = Prefs.getFloatingX(this@FloatingBallService)
            val sy = Prefs.getFloatingY(this@FloatingBallService)
            val maxX = (sw - ballSize).coerceAtLeast(0)
            val maxY = (sh - ballSize - panelReserve).coerceAtLeast(0)
            x = if (sx in 0..maxX) sx else maxX
            y = if (sy in 0..maxY) sy else (sh * 0.35f).toInt().coerceIn(0, maxY)
        }
        windowManager.addView(root, params)
        windowParams = params

        // 拖动 + 点按
        val slop = dp(6)
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        ball.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) moved = true
                    if (moved) {
                        // 每次拖动都按当前屏幕尺寸夹取，旋转 / 折叠屏展开后仍然有效
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - ballSize).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - ballSize - panelReserve).coerceAtLeast(0)
                        params.x = (startX + dx).toInt().coerceIn(0, maxX)
                        params.y = (startY + dy).toInt().coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(root, params)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        togglePanel()
                    } else {
                        Prefs.setFloatingXY(this@FloatingBallService, params.x, params.y)
                    }
                    true
                }
                else -> false
            }
        }
        syncState()
    }

    private fun togglePanel() {
        panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (panel.visibility == View.VISIBLE) syncState()
    }

    // ------------------------------------------------------------------ 按钮动作

    private fun onStartClick() {
        val svc = RedeemAccessibilityService.instance
        if (svc == null) {
            toast("请先打开「极赏助手」并开启无障碍服务")
            return
        }
        if (Prefs.getCodes(this).isEmpty()) {
            toast("还没有配置兑换码，请先在极赏助手里填写")
            return
        }
        panel.visibility = View.GONE
        svc.startSession("悬浮按钮")
        syncState()
    }

    private fun onPauseClick() {
        panel.visibility = View.GONE
        RedeemAccessibilityService.instance?.pauseSession()
        syncState()
    }

    private fun onResumeClick() {
        panel.visibility = View.GONE
        RedeemAccessibilityService.instance?.resumeSession()
        syncState()
    }

    private fun onStopClick() {
        panel.visibility = View.GONE
        RedeemAccessibilityService.instance?.stopSession()
        syncState()
    }

    /** 抓取当前屏幕（支付宝页面）的节点结构，保存后可在极赏助手点「复制诊断」发出来 */
    private fun onDumpClick() {
        panel.visibility = View.GONE
        val svc = RedeemAccessibilityService.instance
        if (svc == null) {
            toast("无障碍服务未连接，无法抓取页面")
            return
        }
        toast("正在抓取当前页面结构…")
        Thread({
            var len = -1
            try {
                len = svc.capturePage("悬浮按钮")
            } catch (_: Throwable) {
            }
            handler.post {
                if (len > 0) {
                    toast("已抓取（$len 字符）：到极赏助手右上角「⋮」→「运行日志」→「复制诊断」")
                } else {
                    toast("抓取失败，请确认无障碍服务已开启")
                }
            }
        }, "js-dump").start()
    }

    private fun hideBall() {
        Prefs.setFloatingEnabled(this, false)
        toast("已隐藏悬浮球，可在「极赏助手」里重新开启")
        stopSelf()
    }

    // ------------------------------------------------------------------ 状态同步

    /** 由 RedeemAccessibilityService 在 开始/暂停/继续/停止/结束 时调用 */
    fun syncState() {
        handler.post {
            if (instance !== this || !::ball.isInitialized) return@post
            val svc = RedeemAccessibilityService.instance
            val running = svc?.isBusy() == true
            val paused = svc?.isPaused() == true
            val color: Int
            val label: String
            when {
                !running -> {
                    color = C_PRIMARY
                    label = "赏"
                }
                paused -> {
                    color = C_WARN
                    label = "II"
                }
                else -> {
                    color = C_OK
                    label = "★"
                }
            }
            ball.background = circle(color)
            ball.text = label
            btnStart.visibility = if (!running) View.VISIBLE else View.GONE
            btnPause.visibility = if (running && !paused) View.VISIBLE else View.GONE
            btnResume.visibility = if (running && paused) View.VISIBLE else View.GONE
            btnStop.visibility = if (running) View.VISIBLE else View.GONE
            if (taskRemovedWhileBusy && !running) {
                taskRemovedWhileBusy = false
                stopSelf()
            }
        }
    }

    private fun toast(msg: String) {
        try {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }
}

package com.jishang.helper

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.jishang.helper.auto.RedeemAccessibilityService
import com.jishang.helper.data.CodeResult
import com.jishang.helper.data.Prefs
import com.jishang.helper.data.Status
import com.jishang.helper.floating.FloatingBallService
import com.jishang.helper.schedule.CodeSyncScheduler
import com.jishang.helper.schedule.DailyScheduler
import com.jishang.helper.schedule.UpdateScheduler
import com.jishang.helper.util.AccessibilityUtil
import com.jishang.helper.util.AppUpdater
import com.jishang.helper.util.CodeSync
import com.jishang.helper.util.LinkResolver
import com.jishang.helper.util.MarkdownLite
import com.jishang.helper.util.Notifier
import com.jishang.helper.util.UpdateCenter
import com.jishang.helper.util.UpdateChecker
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 单页面板（纯 Android Framework 控件，无第三方依赖）：
 *  - 六项状态检查：无障碍服务 / 通知权限 / 精确闹钟 / 电池优化 / 悬浮按钮 / 支付宝
 *  - 每日定时开关与时间
 *  - 进入方式（极赏星球 AppID 或分享链接）
 *  - 兑换码表格：左侧输入框 / 右侧同行显示该码结果（状态徽标 + 券名 + 日期）
 *  - 保存设置 / 立即运行
 *  - 右上角「⋮」菜单：运行日志（弹窗内含复制诊断 / 清空日志）/ 检测更新 / 软件说明
 */
class MainActivity : Activity() {

    companion object {
        private const val C_PRIMARY = 0xFF4F46E5.toInt()
        private const val C_PAGE_BG = 0xFFF4F5F9.toInt()
        private const val C_TEXT = 0xFF111827.toInt()
        private const val C_TEXT_2 = 0xFF6B7280.toInt()
        private const val C_OK = 0xFF16A34A.toInt()
        private const val C_WARN = 0xFFD97706.toInt()
        private const val C_RED = 0xFFDC2626.toInt()
        private const val C_BORDER = 0xFFE5E7EB.toInt()
        private const val C_INPUT_BG = 0xFFF8FAFC.toInt()
        private const val C_SOFT_BG = 0xFFF1F5F9.toInt()
        private const val C_HINT = 0xFF9CA3AF.toInt()
        private const val C_LOG_TEXT = 0xFF334155.toInt()
        private const val REQ_NOTIFICATION = 42

        /** 「软件说明」里展示的仓库地址 */
        private const val REPO_URL = "https://github.com/iJeWang/jishang-helper"
    }

    private lateinit var etTime: EditText
    private lateinit var swEnabled: Switch
    private lateinit var etAppId: EditText
    private lateinit var tvBusyBadge: TextView
    private lateinit var tvNext: TextView
    private lateinit var swCodeSync: Switch
    private lateinit var tvSyncLinks: TextView
    private lateinit var etSyncTime: EditText
    private lateinit var tvSyncNext: TextView
    private lateinit var tvSyncStatus: TextView
    private lateinit var swUpdateTimer: Switch
    private lateinit var swUpdateOnLaunch: Switch
    private lateinit var etUpdateTime: EditText
    private lateinit var tvUpdateNext: TextView
    private lateinit var tvUpdateStatus: TextView
    private lateinit var tvUpdatePending: TextView
    private var logDialogTv: TextView? = null
    private var logDialogLast: TextView? = null
    private lateinit var codeRowsBox: LinearLayout
    private val codeRows = ArrayList<CodeRow>()
    private var lastCodeResultSig = ""
    /** 最近一次按 Prefs 渲染进兑换码表格的内容（用于发现定时检测等外部改动了兑换码） */
    private var lastRenderedCodesRaw = ""
    /** 最近一次看到的 Prefs 里保存的兑换码原文（用来判断存储是否被外部改动） */
    private var lastSeenPrefsCodesRaw = ""
    private var lastLogRaw: String? = null
    /** 程序内改控件状态（初始化 / 校验失败回退开关）时屏蔽监听，避免误触发保存 */
    private var bindingUi = false
    /** 内容列（限宽居中）：横竖屏 / 折叠屏切换时重新计算宽度 */
    private var contentColumn: LinearLayout? = null

    /** 兑换码表格的一行：左侧输入框，右侧同行显示 状态徽标 + 券名 + 兑换日期（下方仅异常时附原因） */
    private class CodeRow(
        val et: EditText,
        val tvBadge: TextView,
        val tvName: TextView,
        val tvDate: TextView,
        val tvDetail: TextView
    )

    private lateinit var rowAccessibility: StatusRow
    private lateinit var rowNotification: StatusRow
    private lateinit var rowExactAlarm: StatusRow
    private lateinit var rowBattery: StatusRow
    private lateinit var rowFloating: StatusRow
    private lateinit var rowAlipay: StatusRow

    @Volatile
    private var resolvingLink = false

    @Volatile
    private var checkingUpdate = false

    /** 当前正在进行的应用内更新下载（非空 = 正在下载） */
    @Volatile
    private var updatingDownload: AppUpdater.Handle? = null

    /** 已下载完、等用户允许「安装未知应用」后要接着安装的更新包 */
    private var pendingInstallApk: File? = null

    /** 本次「打开助手」（界面创建后）是否已经自动检查过一次更新：只在启动后第一次 onResume 触发 */
    private var autoUpdateChecked = false

    /** 正在手动检测兑换码更新 */
    @Volatile
    private var checkingCodeSync = false

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshLog()
            if (::rowFloating.isInitialized) refreshFloatingRow()
            refreshSyncInfo()
            refreshUpdateInfo()
            reloadCodeRowsIfPrefsChanged()
            handler.postDelayed(this, 800)
        }
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifier.ensureChannel(this)
        setContentView(buildUi())
        bindPrefs()
        swEnabled.setOnCheckedChangeListener { _, _ ->
            if (bindingUi) return@setOnCheckedChangeListener
            // 开关变化＝立即保存；时间格式不合法时保存会失败，此时把开关回退到已保存的状态，避免界面与实际不一致
            if (Prefs.parseTime(etTime.text.toString().trim()) == null) {
                toast("时间格式应为「时:分:秒」，例如 00:00:05")
                bindingUi = true
                swEnabled.isChecked = Prefs.isEnabled(this)
                bindingUi = false
                return@setOnCheckedChangeListener
            }
            saveFromUi()
        }
        swCodeSync.setOnCheckedChangeListener { _, _ ->
            if (bindingUi) return@setOnCheckedChangeListener
            // 与「定时领取」一致：开关变化＝立即保存；时间格式不合法时把开关回退到已保存的状态
            if (Prefs.parseTime(etSyncTime.text.toString().trim()) == null) {
                toast("检测时间格式应为「时:分:秒」，例如 23:55:00")
                bindingUi = true
                swCodeSync.isChecked = Prefs.isCodeSyncEnabled(this)
                bindingUi = false
                return@setOnCheckedChangeListener
            }
            saveFromUi()
        }
        swUpdateTimer.setOnCheckedChangeListener { _, _ ->
            if (bindingUi) return@setOnCheckedChangeListener
            // 与其它开关一致：开关变化＝立即保存；更新时间格式不合法时把开关回退到已保存的状态
            if (Prefs.parseTime(etUpdateTime.text.toString().trim()) == null) {
                toast("更新检查时间格式应为「时:分:秒」，例如 10:00:00")
                bindingUi = true
                swUpdateTimer.isChecked = Prefs.isUpdateTimerEnabled(this)
                bindingUi = false
                return@setOnCheckedChangeListener
            }
            saveFromUi()
        }
        swUpdateOnLaunch.setOnCheckedChangeListener { _, _ ->
            if (bindingUi) return@setOnCheckedChangeListener
            saveFromUi()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从「安装未知应用」设置页返回后，继续安装已下载好的更新包
        pendingInstallApk?.let { apk ->
            if (AppUpdater.canInstallPackages(this)) {
                pendingInstallApk = null
                if (apk.isFile) installUpdateApk(apk)
            }
        }
        // 从「新版本已下载」通知点进来：直接安装已下载的更新包
        val handledUpdateInstall = handleUpdateInstallIntent()
        if (Prefs.isEnabled(this)) DailyScheduler.schedule(this)
        if (Prefs.isCodeSyncEnabled(this)) CodeSyncScheduler.schedule(this)
        if (Prefs.isUpdateTimerEnabled(this)) UpdateScheduler.schedule(this)
        syncFloatingBall()
        refreshStatuses()
        refreshNext()
        refreshSyncInfo()
        refreshUpdateInfo()
        reloadCodeRowsIfPrefsChanged()
        refreshLog()
        handler.postDelayed(ticker, 800)
        // 悬浮服务是异步启动的，稍后再刷新一次状态
        handler.postDelayed({ if (!isFinishing && !isDestroyed) refreshStatuses() }, 600)
        // 启动助手时自动更新：只在本次打开后第一次 onResume 静默检查一次（刚点了安装通知时跳过）
        if (!handledUpdateInstall) maybeAutoUpdateOnLaunch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // 用户按返回键退出助手（isFinishing=true）且当前没有在跑/暂停的兑换任务：把悬浮球一起收掉，不留在桌面上。
        // 系统因内存回收销毁界面（isFinishing=false）、或「立即运行」后 moveTaskToBack 切到后台时不动它；
        // 悬浮开关仍保持开启，下次打开助手 onResume 会自动恢复悬浮球。
        if (isFinishing && RedeemAccessibilityService.instance?.isBusy() != true) {
            try {
                stopService(Intent(this, FloatingBallService::class.java))
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    /** 清单里声明了 configChanges（旋转时不重建界面），这里同步更新限宽内容列的宽度 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val root = contentColumn ?: return
        val lp = root.layoutParams as? FrameLayout.LayoutParams ?: return
        val w = minOf(resources.displayMetrics.widthPixels, dp(620))
        if (lp.width != w) {
            lp.width = w
            root.layoutParams = lp
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatuses()
    }

    // ------------------------------------------------------------------ 界面构建

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun lp(
        width: Int = ViewGroup.LayoutParams.MATCH_PARENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        top: Int = 0,
        bottom: Int = 0,
        start: Int = 0
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(width, height).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
        marginStart = dp(start)
    }

    private fun roundedRect(fill: Int, radiusDp: Int, strokeColor: Int? = null, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != null && strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = roundedRect(Color.WHITE, 18, C_BORDER, 1)
        elevation = dp(1).toFloat()
        layoutParams = lp(top = 14)
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTextColor(C_TEXT)
        typeface = Typeface.DEFAULT_BOLD
    }

    /** 带「说明」图标的标题：标题文字 + 圆形 i 图标，点图标查看该小节说明（正文不占主界面） */
    private fun sectionTitleWithInfo(title: String, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(sectionTitle(title))
        val icon = TextView(this).apply {
            text = "i"
            textSize = 12f
            setTextColor(C_PRIMARY)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedRect(0xFFE0E7FF.toInt(), 999)
        }
        val wrap = FrameLayout(this).apply {
            contentDescription = "$title 说明"
            setOnClickListener { onClick() }
            addView(icon, FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
        }
        row.addView(wrap, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(2) })
        return row
    }

    private fun makeButton(text: String, filled: Boolean): Button = Button(this).apply {
        this.text = text
        textSize = 15f
        setAllCaps(false)
        stateListAnimator = null
        minimumWidth = 0
        minimumHeight = 0
        setPadding(0, 0, 0, 0)
        setTextColor(if (filled) Color.WHITE else C_PRIMARY)
        background = if (filled) roundedRect(C_PRIMARY, 14) else roundedRect(Color.WHITE, 14, C_PRIMARY, 1)
        layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(C_PAGE_BG)
        }
        // 宽屏（平板 / 折叠屏展开 / 横屏）时内容列限宽居中，避免卡片和文字被拉得过宽；手机上仍占满屏宽
        val outer = FrameLayout(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(36))
        }
        val contentWidth = minOf(resources.displayMetrics.widthPixels, dp(620))
        outer.addView(
            root,
            FrameLayout.LayoutParams(contentWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
        )
        contentColumn = root
        scroll.addView(
            outer,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // ---- 标题 + 右上角「更多」菜单（运行日志放在菜单里，不占主界面） ----
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "极赏助手"
            textSize = 30f
            setTextColor(C_TEXT)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "每天自动去「极赏星球」输入兑换码领券"
            textSize = 14f
            setTextColor(C_TEXT_2)
        }, lp(top = 4))
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tvBusyBadge = TextView(this).apply {
            text = "● 运行中"
            textSize = 12f
            setTextColor(C_OK)
            visibility = View.GONE
        }
        headerRow.addView(tvBusyBadge)
        headerRow.addView(TextView(this).apply {
            text = "⋮"
            textSize = 28f
            setTextColor(C_TEXT)
            contentDescription = "更多"
            setPadding(dp(16), 0, dp(6), dp(10))
            setOnClickListener { showMoreMenu(it) }
        })
        root.addView(headerRow)

        // ---- 状态检查卡 ----
        val statusCard = card()
        rowAccessibility = StatusRow()
        rowNotification = StatusRow()
        rowExactAlarm = StatusRow()
        rowBattery = StatusRow()
        rowFloating = StatusRow()
        rowAlipay = StatusRow()
        listOf(rowAccessibility, rowNotification, rowExactAlarm, rowBattery, rowFloating, rowAlipay).forEach {
            statusCard.addView(it.view)
        }
        root.addView(statusCard)

        // ---- 定时卡 ----
        val timeCard = card()
        val swRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        swRow.addView(sectionTitle("定时领取"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        swEnabled = Switch(this)
        swRow.addView(swEnabled)
        timeCard.addView(swRow)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeRow.addView(TextView(this).apply {
            text = "每天"
            textSize = 14f
            setTextColor(C_TEXT_2)
        })
        etTime = EditText(this).apply {
            setText("00:00:05")
            textSize = 16f
            setTextColor(C_TEXT)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
            background = roundedRect(C_INPUT_BG, 10, C_BORDER, 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        }
        timeRow.addView(etTime)
        timeRow.addView(TextView(this).apply {
            text = " 开始（时:分:秒）"
            textSize = 13f
            setTextColor(C_TEXT_2)
        })
        timeCard.addView(timeRow, lp(top = 8))

        tvNext = TextView(this).apply {
            textSize = 12f
            setTextColor(C_TEXT_2)
        }
        timeCard.addView(tvNext, lp(top = 6))
        root.addView(timeCard)

        // ---- 兑换码更新卡（每天定时 / 手动检测网络兑换码文件的新增码） ----
        val syncCard = card()
        val syncSwRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        syncSwRow.addView(
            sectionTitleWithInfo("兑换码更新") { showCodeSyncInfoDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        swCodeSync = Switch(this)
        syncSwRow.addView(swCodeSync)
        syncCard.addView(syncSwRow)

        // 配置的兑换码链接 + 编辑链接 + 立即检测（从网络拉取兑换码统一在这里，不再单独有「从网络导入」）
        val syncLinksRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvSyncLinks = TextView(this).apply {
            textSize = 13f
            setTextColor(C_TEXT_2)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        syncLinksRow.addView(tvSyncLinks, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        syncLinksRow.addView(TextView(this).apply {
            text = "编辑链接"
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { openCodeLinksDialog() }
        })
        syncLinksRow.addView(TextView(this).apply {
            text = "立即检测"
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(dp(12), dp(6), dp(2), dp(6))
            setOnClickListener { manualCheckCodeSync() }
        })
        syncCard.addView(syncLinksRow, lp(top = 4))

        val syncTimeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        syncTimeRow.addView(TextView(this).apply {
            text = "每天"
            textSize = 14f
            setTextColor(C_TEXT_2)
        })
        etSyncTime = EditText(this).apply {
            setText("23:55:00")
            textSize = 16f
            setTextColor(C_TEXT)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
            background = roundedRect(C_INPUT_BG, 10, C_BORDER, 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        }
        syncTimeRow.addView(etSyncTime)
        syncTimeRow.addView(TextView(this).apply {
            text = " 检测"
            textSize = 13f
            setTextColor(C_TEXT_2)
        })
        syncCard.addView(syncTimeRow, lp(top = 8))

        tvSyncNext = TextView(this).apply {
            textSize = 12f
            setTextColor(C_TEXT_2)
        }
        syncCard.addView(tvSyncNext, lp(top = 6))

        tvSyncStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(C_TEXT_2)
            setLineSpacing(dp(1).toFloat(), 1f)
        }
        syncCard.addView(tvSyncStatus, lp(top = 4))
        root.addView(syncCard)

        // ---- 软件更新卡（手动检测 / 每天定时检查更新 / 启动助手时自动更新） ----
        val updateCard = card()
        val updateHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateHeader.addView(
            sectionTitleWithInfo("软件更新") { showUpdateInfoDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        updateHeader.addView(TextView(this).apply {
            text = "立即检查"
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(dp(12), dp(6), dp(2), dp(6))
            setOnClickListener { checkForUpdate() }
        })
        updateCard.addView(updateHeader)

        val updateTimerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateTimerRow.addView(TextView(this).apply {
            text = "定时检查更新"
            textSize = 14f
            setTextColor(C_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        swUpdateTimer = Switch(this)
        updateTimerRow.addView(swUpdateTimer)
        updateCard.addView(updateTimerRow, lp(top = 4))

        val updateLaunchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateLaunchRow.addView(TextView(this).apply {
            text = "启动助手时自动更新"
            textSize = 14f
            setTextColor(C_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        swUpdateOnLaunch = Switch(this)
        updateLaunchRow.addView(swUpdateOnLaunch)
        updateCard.addView(updateLaunchRow, lp(top = 2))

        val updateTimeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateTimeRow.addView(TextView(this).apply {
            text = "每天"
            textSize = 14f
            setTextColor(C_TEXT_2)
        })
        etUpdateTime = EditText(this).apply {
            setText("10:00:00")
            textSize = 16f
            setTextColor(C_TEXT)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
            background = roundedRect(C_INPUT_BG, 10, C_BORDER, 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        }
        updateTimeRow.addView(etUpdateTime)
        updateTimeRow.addView(TextView(this).apply {
            text = " 检查更新（时:分:秒）"
            textSize = 13f
            setTextColor(C_TEXT_2)
        })
        updateCard.addView(updateTimeRow, lp(top = 8))

        tvUpdateNext = TextView(this).apply {
            textSize = 12f
            setTextColor(C_TEXT_2)
        }
        updateCard.addView(tvUpdateNext, lp(top = 6))

        tvUpdateStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(C_TEXT_2)
            setLineSpacing(dp(1).toFloat(), 1f)
        }
        updateCard.addView(tvUpdateStatus, lp(top = 4))

        tvUpdatePending = TextView(this).apply {
            textSize = 13f
            setTextColor(C_PRIMARY)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(7), 0, dp(2))
            visibility = View.GONE
            setOnClickListener { installUpdateApk(AppUpdater.updateFile(this@MainActivity)) }
        }
        updateCard.addView(tvUpdatePending)
        root.addView(updateCard)

        // ---- 进入方式卡 ----
        val entryCard = card()
        entryCard.addView(sectionTitleWithInfo("进入方式") { showEntryInfoDialog() })
        entryCard.addView(TextView(this).apply {
            text = "小程序 AppID 或分享链接（选填）"
            textSize = 13f
            setTextColor(C_TEXT_2)
        }, lp(top = 8))
        etAppId = EditText(this).apply {
            hint = "粘贴「极赏星球」分享链接，或直接填 AppID"
            textSize = 14f
            setTextColor(C_TEXT)
            setHintTextColor(C_HINT)
            setSingleLine(true)
            background = roundedRect(C_INPUT_BG, 10, C_BORDER, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        entryCard.addView(etAppId, lp(top = 6))
        root.addView(entryCard)

        // ---- 兑换码卡（左：兑换码输入框 / 右：兑换结果，逐行一一对应） ----
        val codesCard = card()
        val codesHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        codesHeader.addView(
            sectionTitleWithInfo("兑换码") { showCodesInfoDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        codesHeader.addView(TextView(this).apply {
            text = "批量编辑"
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(dp(10), dp(6), 0, dp(6))
            setOnClickListener { openBatchEditDialog() }
        })
        codesHeader.addView(TextView(this).apply {
            text = "清空结果"
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(dp(14), dp(6), 0, dp(6))
            setOnClickListener {
                Prefs.clearCodeResults(this@MainActivity)
                lastCodeResultSig = ""
                refreshCodeResults()
                toast("已清空结果记录")
            }
        })
        codesCard.addView(codesHeader)

        // 表头：左列兑换码 / 右列兑换结果
        val tableHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tableHeader.addView(TextView(this).apply {
            text = "兑换码"
            textSize = 12f
            setTextColor(C_HINT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f)
        })
        tableHeader.addView(TextView(this).apply {
            text = "兑换结果"
            textSize = 12f
            setTextColor(C_HINT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f).apply {
                marginStart = dp(10)
            }
        })
        codesCard.addView(tableHeader, lp(top = 8))

        codeRowsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        codesCard.addView(codeRowsBox, lp(top = 2))

        val codeTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        codeTools.addView(TextView(this).apply {
            text = "＋ 添加兑换码"
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(0, dp(7), 0, dp(3))
            setOnClickListener {
                addCodeRow("")
                codeRows.lastOrNull()?.et?.requestFocus()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        codesCard.addView(codeTools)
        root.addView(codesCard)

        // ---- 按钮 ----
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSave = makeButton("保存设置", filled = true)
        val btnRun = makeButton("立即运行", filled = false)
        btnSave.setOnClickListener { saveFromUi() }
        btnRun.setOnClickListener { onRunClicked() }
        btnRow.addView(btnSave)
        btnRow.addView(btnRun, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginStart = dp(10) })
        root.addView(btnRow, lp(top = 18))

        return scroll
    }

    // ------------------------------------------------------------------ 小节说明弹窗

    /** 「进入方式」标题后的说明图标：使用说明 + 一键填入默认 AppID */
    private fun showEntryInfoDialog() {
        AlertDialog.Builder(this)
            .setTitle("进入方式 · 说明")
            .setMessage(
                "获取方法：支付宝打开「极赏星球」→ 右上角「…」→ 分享 → 复制链接，粘贴到这里会自动识别 AppID。\n\n" +
                    "留空 = 先走「打开支付宝 → 搜索 极赏星球」，搜索失败会自动用默认 AppID 兜底（推荐直接填默认 AppID）。"
            )
            .setPositiveButton("填入默认 AppID") { _, _ ->
                etAppId.setText(Prefs.DEFAULT_APP_ID)
                toast("已填入默认 AppID，别忘了点「保存设置」")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 「兑换码」标题后的说明图标：执行顺序、结果判定、批量编辑与注释语法 */
    private fun showCodesInfoDialog() {
        AlertDialog.Builder(this)
            .setTitle("兑换码 · 说明")
            .setMessage(
                "按从上到下的顺序依次尝试。每兑完一个，右侧立刻记下结果：检测到「兑换成功」界面即记为兑换成功（并显示券名），否则记为兑换失败；码多时点右上「批量编辑」一次粘贴多行；网络上的兑换码在「兑换码更新」卡片里点「编辑链接」配置网址后自动或手动拉取。\n\n" +
                    "同一天里已经兑换成功的码，再次运行（重启 App、定时补跑、手动「立即运行」）会自动跳过，不会重复提交；想在当天强制重兑，可先点「清空结果」再运行。\n\n" +
                    "粘贴 / 导入时支持 # 注释：整行以 # 开头或 # 后面的内容会被忽略（如 steam666  # 666 专属），保存后只保留兑换码本身。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 「兑换码更新」标题后的说明图标：检测哪些链接、怎么合并、定时/手动 */
    private fun showCodeSyncInfoDialog() {
        AlertDialog.Builder(this)
            .setTitle("兑换码更新 · 说明")
            .setMessage(
                "兑换码从网络进入本地统一走这里：点「编辑链接」配置一个或多个兑换码文件网址（每行一个 http/https 网址），「立即检测」和定时检测都只拉取你配置的链接，没用内置默认地址。\n\n" +
                    "检测流程：逐个链接拉取纯文本兑换码文件（每行一个码，支持 # 注释）→ 汇总远端所有兑换码 → 和本地列表比对 → 只把远端「新增」的码追加到下方列表末尾；本地已有、自己填的、远端已经删掉的码都保留不动，不会删除任何本地兑换码。某个链接失败不影响其它链接，全部失败时不改动本地列表，失败原因会显示在卡片上并写进运行日志。\n\n" +
                    "开启开关并「保存设置」后每天到点自动检测（默认 23:55:00，正好赶在次日 00:00:05 的定时领取之前，时间可改）；不开定时也可以随时点「立即检测」。发现新码会发系统通知，并在卡片上记下「上次检测」结果。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 「软件更新」标题后的说明图标：手动 / 定时 / 启动助手时自动更新的行为与安全校验 */
    private fun showUpdateInfoDialog() {
        AlertDialog.Builder(this)
            .setTitle("软件更新 · 说明")
            .setMessage(
                "检查来源：GitHub 仓库的正式 Release（api.github.com），只读取版本号、更新说明、APK 下载地址和 SHA-256 校验值，不上传任何数据。\n\n" +
                    "· 手动检查：点卡片上的「立即检查」或菜单「⋮ → 检测更新」。发现新版本会显示更新说明，可点「立即更新」应用内下载并调起系统安装器。\n" +
                    "· 定时检查更新：打开开关并保存后，每天到设定时间自动检查一次（默认 10:00:00，时间可改）；发现新版本会自动下载并通过 SHA-256 校验，完成后发系统通知，点通知即可进入安装（安装前系统仍会确认一次）。\n" +
                    "· 启动助手时自动更新：打开开关后，每次打开助手自动静默检查一次；有新版本直接开始下载，下完自动调起系统安装器；已是最新或检查失败不会打扰，只更新卡片上的「上次检查」。\n\n" +
                    "更新包只从源仓库 Release 下载并用 Release 自带的 SHA-256 校验，不一致会丢弃；是否允许「安装未知应用」、是否确认安装都由你决定。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    // ------------------------------------------------------------------ 状态行

    private inner class StatusRow {
        val view: LinearLayout = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        private val dot = TextView(this@MainActivity).apply {
            textSize = 11f
            width = dp(16)
        }
        private val title = TextView(this@MainActivity).apply {
            textSize = 14f
            setTextColor(C_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        private val action = TextView(this@MainActivity).apply {
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(dp(10), dp(6), 0, dp(6))
        }

        init {
            view.addView(dot)
            view.addView(title)
            view.addView(action)
        }

        fun bind(
            ok: Boolean,
            name: String,
            actionText: String,
            showWhenOk: Boolean = false,
            onClick: (() -> Unit)? = null
        ) {
            dot.setTextColor(if (ok) C_OK else C_WARN)
            dot.text = if (ok) "●" else "○"
            title.text = name
            if (onClick == null || actionText.isEmpty() || (ok && !showWhenOk)) {
                action.visibility = View.GONE
            } else {
                action.visibility = View.VISIBLE
                action.text = actionText
                action.setOnClickListener { onClick() }
            }
        }
    }

    // ------------------------------------------------------------------ 数据绑定与刷新

    private fun bindPrefs() {
        swEnabled.isChecked = Prefs.isEnabled(this)
        etTime.setText(Prefs.getTimeText(this))
        etAppId.setText(Prefs.getAppId(this))
        swCodeSync.isChecked = Prefs.isCodeSyncEnabled(this)
        etSyncTime.setText(Prefs.getCodeSyncTimeText(this))
        swUpdateTimer.isChecked = Prefs.isUpdateTimerEnabled(this)
        swUpdateOnLaunch.isChecked = Prefs.isUpdateOnLaunch(this)
        etUpdateTime.setText(Prefs.getUpdateTimeText(this))
        val codes = Prefs.parseCodes(Prefs.getCodesRaw(this))
        rebuildCodeRows(codes)
        refreshSyncInfo()
        refreshUpdateInfo()
    }

    private fun refreshStatuses() {
        val acc = AccessibilityUtil.isEnabled(this)
        val accConnected = RedeemAccessibilityService.instance != null
        rowAccessibility.bind(
            ok = acc && accConnected,
            name = when {
                !acc -> "无障碍服务 · 未开启"
                !accConnected -> "无障碍服务 · 已开启（服务未连接）"
                else -> "无障碍服务 · 已开启"
            },
            actionText = if (acc) "去设置" else "去开启"
        ) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Throwable) {
                toast("请到 系统设置 → 无障碍 中开启极赏助手")
            }
        }

        val notifOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        rowNotification.bind(
            ok = notifOk,
            name = "通知权限 · ${if (notifOk) "已授权" else "未授权"}",
            actionText = "授权"
        ) {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
            }
        }

        val am = getSystemService(AlarmManager::class.java)
        val exactOk = Build.VERSION.SDK_INT < 31 || (am != null && am.canScheduleExactAlarms())
        rowExactAlarm.bind(
            ok = exactOk,
            name = "精确闹钟 · ${if (exactOk) "已允许" else "未允许（定时可能延迟）"}",
            actionText = "去允许"
        ) {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Throwable) {
                    toast("请到 系统设置 → 应用 → 特殊权限 → 闹钟和提醒 中允许")
                }
            }
        }

        val pm = getSystemService(PowerManager::class.java)
        val batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(packageName)
        rowBattery.bind(
            ok = batteryOk,
            name = "电池优化 · ${if (batteryOk) "已忽略（推荐）" else "未忽略（可能被系统杀掉）"}",
            actionText = "去设置"
        ) {
            try {
                @SuppressLint("BatteryLife")
                val i = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                startActivity(i)
            } catch (_: Throwable) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Throwable) {
                    toast("请到 系统设置 → 电池 → 电池优化 中把极赏助手设为「不优化」")
                }
            }
        }

        val alipayOk = AccessibilityUtil.isAlipayInstalled(this)
        rowAlipay.bind(
            ok = alipayOk,
            name = "支付宝 · ${if (alipayOk) "已安装" else "未安装"}",
            actionText = "",
            onClick = null
        )

        refreshFloatingRow()
    }

    /** 悬浮控制按钮状态行：已关闭 / 缺悬浮窗权限 / 未运行 / 已开启（悬浮球里点「隐藏」时也会随 ticker 同步） */
    private fun refreshFloatingRow() {
        val floatEnabled = Prefs.isFloatingEnabled(this)
        val canOverlay = Settings.canDrawOverlays(this)
        val floatRunning = FloatingBallService.instance != null
        when {
            !floatEnabled -> rowFloating.bind(
                ok = false,
                name = "悬浮按钮 · 已关闭",
                actionText = "开启"
            ) {
                Prefs.setFloatingEnabled(this, true)
                if (!Settings.canDrawOverlays(this)) {
                    toast("请允许「显示在其他应用上层」，返回后自动开启")
                    openOverlaySettings()
                }
                syncFloatingBall()
                refreshFloatingRow()
                // 服务异步启动，稍后再刷新一次状态
                handler.postDelayed({ if (!isFinishing && !isDestroyed) refreshFloatingRow() }, 800)
            }
            !canOverlay -> rowFloating.bind(
                ok = false,
                name = "悬浮按钮 · 需要「显示在其他应用上层」权限",
                actionText = "去授权"
            ) {
                toast("请允许「显示在其他应用上层」，返回后自动开启")
                openOverlaySettings()
            }
            !floatRunning -> rowFloating.bind(
                ok = false,
                name = "悬浮按钮 · 未运行",
                actionText = "开启"
            ) {
                syncFloatingBall()
                handler.postDelayed({ if (!isFinishing && !isDestroyed) refreshFloatingRow() }, 800)
            }
            else -> rowFloating.bind(
                ok = true,
                name = "悬浮按钮 · 已开启（可拖动，点按展开 开始/暂停/停止）",
                actionText = "关闭",
                showWhenOk = true
            ) {
                Prefs.setFloatingEnabled(this, false)
                stopService(Intent(this, FloatingBallService::class.java))
                refreshFloatingRow()
            }
        }
    }

    private fun refreshNext() {
        if (!::tvNext.isInitialized) return
        if (!Prefs.isEnabled(this)) {
            // 定时关闭时不额外显示提示文字，开关状态本身已说明
            tvNext.visibility = View.GONE
            return
        }
        tvNext.visibility = View.VISIBLE
        val trigger = Prefs.getNextTrigger(this)
        if (trigger <= 0L) {
            tvNext.text = "尚未排程，请点「保存设置」"
            return
        }
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(trigger), ZoneId.systemDefault())
        val today = ZonedDateTime.now().toLocalDate()
        val dayText = when (zdt.toLocalDate()) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            else -> zdt.toLocalDate().toString()
        }
        val time = zdt.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        tvNext.text = "下次执行：$dayText $time"
    }

    /** 兑换码更新卡：配置的链接提示 + 下次检测时间（仅开启定时检测时显示）+ 上次检测时间与结果（结果来自 Prefs，定时检测也会更新它） */
    private fun refreshSyncInfo() {
        if (!::tvSyncStatus.isInitialized) return
        if (::tvSyncLinks.isInitialized) {
            val urls = Prefs.getCodeUrls(this)
            val linksText = if (urls.isEmpty()) {
                "链接：未配置"
            } else {
                val names = urls.map { linkLabel(it) }
                val shown = names.take(3).joinToString("、") + if (urls.size > 3) " 等 ${urls.size} 个" else ""
                "链接：$shown"
            }
            if (tvSyncLinks.text.toString() != linksText) tvSyncLinks.text = linksText
        }
        if (Prefs.isCodeSyncEnabled(this)) {
            val trigger = Prefs.getCodeSyncNext(this)
            val text = if (trigger <= 0L) {
                "尚未排程，请点「保存设置」"
            } else {
                val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(trigger), ZoneId.systemDefault())
                val today = ZonedDateTime.now().toLocalDate()
                val dayText = when (zdt.toLocalDate()) {
                    today -> "今天"
                    today.plusDays(1) -> "明天"
                    else -> zdt.toLocalDate().toString()
                }
                "下次检测：$dayText ${zdt.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm:ss"))}"
            }
            if (tvSyncNext.visibility != View.VISIBLE) tvSyncNext.visibility = View.VISIBLE
            if (tvSyncNext.text.toString() != text) tvSyncNext.text = text
        } else if (tvSyncNext.visibility != View.GONE) {
            tvSyncNext.visibility = View.GONE
        }

        val lastAt = Prefs.getCodeSyncLastAt(this)
        val lastStatus = Prefs.getCodeSyncLastStatus(this)
        val statusText = if (lastAt <= 0L || lastStatus.isBlank()) {
            "尚未检测过"
        } else {
            val ts = ZonedDateTime.ofInstant(Instant.ofEpochMilli(lastAt), ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            "上次检测：$ts · $lastStatus"
        }
        if (tvSyncStatus.text.toString() != statusText) tvSyncStatus.text = statusText
    }

    /** 软件更新卡：下次定时检查时间（仅开启定时更新时显示）+ 上次检查状态 + 已下载待安装的新版本入口 */
    private fun refreshUpdateInfo() {
        if (!::tvUpdateStatus.isInitialized) return
        // 下次定时检查
        if (Prefs.isUpdateTimerEnabled(this)) {
            val trigger = Prefs.getUpdateNext(this)
            val text = if (trigger <= 0L) {
                "尚未排程，请点「保存设置」"
            } else {
                val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(trigger), ZoneId.systemDefault())
                val today = ZonedDateTime.now().toLocalDate()
                val dayText = when (zdt.toLocalDate()) {
                    today -> "今天"
                    today.plusDays(1) -> "明天"
                    else -> zdt.toLocalDate().toString()
                }
                "下次检查：$dayText ${zdt.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm:ss"))}"
            }
            if (tvUpdateNext.visibility != View.VISIBLE) tvUpdateNext.visibility = View.VISIBLE
            if (tvUpdateNext.text.toString() != text) tvUpdateNext.text = text
        } else if (tvUpdateNext.visibility != View.GONE) {
            tvUpdateNext.visibility = View.GONE
        }

        // 上次检查（手动 / 定时 / 启动时自动检查都会更新它）
        val lastAt = Prefs.getUpdateLastAt(this)
        val lastStatus = Prefs.getUpdateLastStatus(this)
        val statusText = if (lastAt <= 0L || lastStatus.isBlank()) {
            "上次检查：尚未检查"
        } else {
            val ts = ZonedDateTime.ofInstant(Instant.ofEpochMilli(lastAt), ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            "上次检查：$ts · $lastStatus"
        }
        if (tvUpdateStatus.text.toString() != statusText) tvUpdateStatus.text = statusText

        // 已自动下载好、等待安装的新版本
        val pending = Prefs.getUpdatePendingVersion(this)
        if (pending.isEmpty()) {
            if (tvUpdatePending.visibility != View.GONE) tvUpdatePending.visibility = View.GONE
            return
        }
        if (!UpdateChecker.isNewer(pending, currentVersionName())) {
            // 已经装上这个版本（或更新版本）了：清掉过期的待安装记录
            Prefs.setUpdatePendingVersion(this, "")
            tvUpdatePending.visibility = View.GONE
            return
        }
        val apk = AppUpdater.updateFile(this)
        if (apk.isFile) {
            val t = "已下载新版本 v$pending，点此安装"
            if (tvUpdatePending.text.toString() != t) tvUpdatePending.text = t
            if (tvUpdatePending.visibility != View.VISIBLE) tvUpdatePending.visibility = View.VISIBLE
        } else {
            Prefs.setUpdatePendingVersion(this, "")
            tvUpdatePending.visibility = View.GONE
        }
    }

    /** 手动检测兑换码更新：按配置的链接逐个拉取兑换码文件，把远端新增的码并入本地列表并刷新表格 */
    private fun manualCheckCodeSync() {
        if (checkingCodeSync) {
            toast("正在检测兑换码更新，请稍候…")
            return
        }
        val urls = Prefs.getCodeUrls(this)
        if (urls.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("还没有配置兑换码链接")
                .setMessage("兑换码更新检测只拉取你自己配置的链接（不内置默认地址）。先添加至少一个兑换码文件网址，再点「立即检测」或开启定时检测。")
                .setPositiveButton("编辑链接") { _, _ -> openCodeLinksDialog() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        // 先把界面上刚改的兑换码写进本地，避免检测合并时把它们冲掉
        val uiCodesRaw = currentCodesRaw()
        if (uiCodesRaw != Prefs.getCodesRaw(this)) Prefs.setCodesRaw(this, uiCodesRaw)
        markCodesSynced()
        checkingCodeSync = true
        toast(if (urls.size == 1) "正在检测兑换码更新…" else "正在检测 ${urls.size} 个链接的兑换码更新…")
        Thread({
            val r = try {
                CodeSync.sync(this, urls)
            } catch (e: Throwable) {
                val at = System.currentTimeMillis()
                val status = "检测失败：${e.message ?: e.javaClass.simpleName}"
                Prefs.setCodeSyncLast(this, at, status)
                CodeSync.Result(false, emptyList(), Prefs.getCodes(this).size, status, at)
            }
            runOnUiThread {
                checkingCodeSync = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshSyncInfo()
                if (!r.ok) {
                    val reason = r.status.removePrefix("检测失败：")
                    AlertDialog.Builder(this)
                        .setTitle("检测兑换码更新失败")
                        .setMessage("$reason\n\n请检查网络后重试；也可以在「编辑链接」里确认或更换兑换码文件网址（需可直接访问的纯文本链接）。")
                        .setPositiveButton("知道了", null)
                        .setNeutralButton("编辑链接") { _, _ -> openCodeLinksDialog() }
                        .show()
                    return@runOnUiThread
                }
                if (r.added.isNotEmpty()) {
                    rebuildCodeRows(Prefs.getCodes(this))
                    val failNote = if (r.status.contains("个链接失败")) "\n\n注意：${r.status.substringAfter("；")}" else ""
                    AlertDialog.Builder(this)
                        .setTitle("发现 ${r.added.size} 个新兑换码")
                        .setMessage("已自动加入下方兑换码列表：\n${r.added.joinToString("\n")}\n\n当前共 ${r.localCount} 个兑换码。$failNote")
                        .setPositiveButton("知道了", null)
                        .show()
                } else {
                    toast(if (r.status.contains("个链接失败")) r.status else "兑换码已是最新（本地 ${r.localCount} 个）")
                }
            }
        }, "js-code-sync").start()
    }

    /** 定时检测在后台改了本地兑换码时，同步刷新表格；界面有未保存的编辑或正在输入时不覆盖 */
    private fun reloadCodeRowsIfPrefsChanged() {
        if (!::codeRowsBox.isInitialized) return
        val saved = Prefs.getCodesRaw(this)
        if (saved == lastSeenPrefsCodesRaw) return
        lastSeenPrefsCodesRaw = saved
        if (codeRows.any { it.et.hasFocus() }) return
        if (currentCodesRaw() != lastRenderedCodesRaw) return
        rebuildCodeRows(Prefs.getCodes(this))
    }

    /** 记录「当前界面行」与「本地存储」已对齐，避免 ticker 把未保存的编辑当成外部改动 */
    private fun markCodesSynced() {
        lastRenderedCodesRaw = currentCodesRaw()
        lastSeenPrefsCodesRaw = Prefs.getCodesRaw(this)
    }

    private fun refreshLog() {
        // 主界面只留一个右上角「运行中」小标记；日志正文在右上角「⋮ → 运行日志」弹窗里
        val busy = RedeemAccessibilityService.instance?.isBusy() == true
        if (::tvBusyBadge.isInitialized) {
            tvBusyBadge.visibility = if (busy) View.VISIBLE else View.GONE
        }

        val dlgTv = logDialogTv
        val dlgLast = logDialogLast
        if (dlgTv != null) {
            val log = Prefs.getLogs(this)
            if (log != lastLogRaw) {
                lastLogRaw = log
                dlgTv.text = if (log.isBlank()) "暂无日志" else log.lines().takeLast(300).joinToString("\n")
            }

            val last = Prefs.getLastResult(this)
            if (dlgLast != null) {
                if (last.isNotBlank()) {
                    dlgLast.visibility = View.VISIBLE
                    val lastText = "上次结果：$last"
                    if (dlgLast.text.toString() != lastText) dlgLast.text = lastText
                } else {
                    dlgLast.visibility = View.GONE
                }
            }
        }

        refreshCodeResults()
    }

    // ------------------------------------------------------------------ 右上角「更多」菜单

    /** 点右上角 ⋮ 弹出的菜单：运行日志（弹窗里已有复制诊断 / 清空日志）/ 检测更新 / 软件说明 */
    private fun showMoreMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "运行日志")
        pm.menu.add(0, 2, 1, "检测更新")
        pm.menu.add(0, 3, 2, "软件说明")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    showLogDialog()
                    true
                }
                2 -> {
                    checkForUpdate()
                    true
                }
                3 -> {
                    showAboutDialog()
                    true
                }
                else -> false
            }
        }
        pm.show()
    }

    /** 当前安装包的 versionName（读不到时退回 0.0.0） */
    private fun currentVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName?.takeIf { it.isNotBlank() } ?: "0.0.0"
    } catch (_: Throwable) {
        "0.0.0"
    }

    /** 手动检测更新（「立即检查」/ 菜单「检测更新」）：后台请求源仓库 GitHub Releases API，与当前版本比较 */
    private fun checkForUpdate() {
        if (checkingUpdate) {
            toast("正在检查更新，请稍候…")
            return
        }
        checkingUpdate = true
        toast("正在检查更新…")
        Thread({
            val res = UpdateCenter.check(this, "手动检测")
            runOnUiThread {
                checkingUpdate = false
                refreshUpdateInfo()
                if (isFinishing || isDestroyed) return@runOnUiThread
                val latest = res.info
                if (latest != null) {
                    if (res.hasUpdate) {
                        showUpdateAvailableDialog(latest, res.current)
                    } else {
                        toast("已是最新版本 v${res.current}")
                    }
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("检查更新失败")
                        .setMessage(
                            "无法从源仓库获取最新版本：${res.error ?: "未知错误"}\n\n" +
                                "请检查网络后重试，或前往 Releases 页面手动查看。"
                        )
                        .setPositiveButton("打开 Releases") { _, _ -> openExternalUrl(UpdateChecker.RELEASES_URL) }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }
        }, "js-update-check").start()
    }

    /**
     * 启动助手时自动更新（需在软件更新卡里打开开关）：
     *  - 每次打开助手只自动检查一次；静默检查，不弹「发现新版本」说明框
     *  - 有新版本且可应用内下载 → 直接开始下载（进度弹窗）→ 下完调起系统安装器
     *  - 已是最新 / 检查失败 → 不打扰，只更新卡片上的「上次检查」状态
     */
    private fun maybeAutoUpdateOnLaunch() {
        if (autoUpdateChecked) return
        if (!Prefs.isUpdateOnLaunch(this)) return
        if (checkingUpdate || updatingDownload != null) return
        // 正在跑兑换任务时先不打扰（下载/安装弹窗会挡住支付宝），等任务结束回到这里再自动检查
        if (RedeemAccessibilityService.instance?.isBusy() == true) return
        autoUpdateChecked = true
        checkingUpdate = true
        Thread({
            val res = UpdateCenter.check(this, "启动时自动检查")
            runOnUiThread {
                checkingUpdate = false
                refreshUpdateInfo()
                if (isFinishing || isDestroyed) return@runOnUiThread
                val latest = res.info
                if (latest != null && res.hasUpdate) {
                    val pendingVer = Prefs.getUpdatePendingVersion(this)
                    val dest = AppUpdater.updateFile(this)
                    if (pendingVer == latest.version && dest.isFile) {
                        // 上次已经自动下载并通过校验，不重复下载，直接进入安装
                        toast("新版本 ${latest.tagName} 已下载，准备安装…")
                        installUpdateApk(dest)
                    } else if (UpdateCenter.canInAppDownload(latest)) {
                        toast("发现新版本 ${latest.tagName}，开始自动更新…")
                        startUpdateDownload(latest)
                    } else {
                        showUpdateAvailableDialog(latest, res.current)
                    }
                }
            }
        }, "js-update-auto-check").start()
    }

    /** 从「新版本已下载」通知点进来：直接调起系统安装器安装已下载好的更新包；返回是否处理了该 Intent */
    private fun handleUpdateInstallIntent(): Boolean {
        val want = try {
            intent?.getBooleanExtra(UpdateCenter.EXTRA_INSTALL_DOWNLOADED, false) == true
        } catch (_: Throwable) {
            false
        }
        if (!want) return false
        try {
            intent?.removeExtra(UpdateCenter.EXTRA_INSTALL_DOWNLOADED)
        } catch (_: Throwable) {
        }
        val pendingVer = Prefs.getUpdatePendingVersion(this)
        val apk = AppUpdater.updateFile(this)
        if (pendingVer.isNotEmpty() && apk.isFile && UpdateChecker.isNewer(pendingVer, currentVersionName())) {
            installUpdateApk(apk)
        } else {
            toast("更新包已不存在或已安装，请重新检查更新")
            refreshUpdateInfo()
        }
        return true
    }

    /** 有新版本时的弹窗：版本号 + 排版后的 Release 更新说明（Markdown 轻量渲染），可应用内下载或去发布页 */
    private fun showUpdateAvailableDialog(info: UpdateChecker.ReleaseInfo, current: String) {
        val notes = info.notes.trim()
        val shownNotes = if (notes.length > 4000) notes.take(4000) + "\n…" else notes
        val msg = SpannableStringBuilder()
        msg.append("当前版本：v").append(current).append('\n')
        msg.append("最新版本：").append(info.tagName).append('\n')
        msg.append('\n')
        if (shownNotes.isNotEmpty()) msg.append(MarkdownLite.render(shownNotes))
        else msg.append("发现新版本，建议前往下载安装。")
        val canInAppDownload = UpdateCenter.canInAppDownload(info)
        val dlg = AlertDialog.Builder(this)
            .setTitle("发现新版本 ${info.tagName}")
            .setMessage(msg)
            .setPositiveButton(if (canInAppDownload) "立即更新" else "前往下载") { _, _ ->
                if (canInAppDownload) startUpdateDownload(info) else openExternalUrl(info.apkUrl)
            }
            .setNeutralButton("发布页") { _, _ -> openExternalUrl(info.pageUrl) }
            .setNegativeButton("稍后", null)
            .show()
        // 让说明里的链接可点击
        try {
            dlg.findViewById<TextView>(android.R.id.message)?.movementMethod = LinkMovementMethod.getInstance()
        } catch (_: Throwable) {
        }
    }

    /** 应用内下载更新 APK：弹窗里显示进度条，下完（SHA-256 校验通过）自动调起系统安装器 */
    private fun startUpdateDownload(info: UpdateChecker.ReleaseInfo) {
        if (updatingDownload != null) {
            toast("正在下载更新，请稍候…")
            return
        }
        if (!UpdateCenter.tryBeginDownload()) {
            toast("已有更新包正在下载，请稍候…")
            return
        }
        val dest = AppUpdater.updateFile(this)
        val handle = AppUpdater.Handle()
        updatingDownload = handle

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(4))
        }
        val tvStatus = TextView(this).apply {
            textSize = 15f
            setTextColor(C_TEXT)
            text = "正在下载更新…"
        }
        val tvDetail = TextView(this).apply {
            textSize = 13f
            setTextColor(C_TEXT_2)
            text = "0%"
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
        }
        content.addView(tvStatus)
        content.addView(tvDetail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        content.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        val dlg = AlertDialog.Builder(this)
            .setTitle("正在下载 ${info.tagName}")
            .setView(content)
            .setNegativeButton("取消") { _, _ -> handle.cancel() }
            .setOnCancelListener { handle.cancel() }
            .show()

        val mb = 1024f * 1024f
        Thread({
            var err: String? = null
            try {
                AppUpdater.download(info.apkUrl, dest, info.apkSha256, handle) { done, total ->
                    runOnUiThread {
                        if (updatingDownload !== handle) return@runOnUiThread
                        val frac = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                        bar.progress = (frac * 1000).toInt()
                        if (total > 0) {
                            tvStatus.text = "正在下载更新… ${(frac * 100).toInt()}%"
                            tvDetail.text = String.format(Locale.US, "%.2f MB / %.2f MB", done / mb, total / mb)
                        } else {
                            tvStatus.text = "正在下载更新…"
                            tvDetail.text = String.format(Locale.US, "%.2f MB", done / mb)
                        }
                    }
                }
            } catch (e: Throwable) {
                err = e.message ?: e.javaClass.simpleName
            } finally {
                UpdateCenter.endDownload()
            }
            runOnUiThread {
                if (updatingDownload !== handle) return@runOnUiThread
                updatingDownload = null
                try {
                    if (dlg.isShowing) dlg.dismiss()
                } catch (_: Throwable) {
                }
                if (handle.cancelled) {
                    if (!isFinishing && !isDestroyed) toast("已取消下载")
                    return@runOnUiThread
                }
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (err != null) {
                    showUpdateDownloadFailedDialog(info, err)
                } else {
                    UpdateCenter.noteDownloaded(this, info)
                    refreshUpdateInfo()
                    installUpdateApk(dest)
                }
            }
        }, "js-update-download").start()
    }

    /** 更新包下载失败的弹窗：可重试，或改用浏览器下载 */
    private fun showUpdateDownloadFailedDialog(info: UpdateChecker.ReleaseInfo, err: String) {
        AlertDialog.Builder(this)
            .setTitle("下载失败")
            .setMessage("更新包下载失败：$err\n\n可以重试，或改用浏览器下载。")
            .setPositiveButton("重试") { _, _ -> startUpdateDownload(info) }
            .setNeutralButton("浏览器下载") { _, _ -> openExternalUrl(info.apkUrl) }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 调起系统安装器安装已下载的更新包；没授权「安装未知应用」时先引导去设置，返回后自动继续 */
    private fun installUpdateApk(apk: File) {
        if (!apk.isFile) {
            toast("更新包不存在，请重新下载")
            return
        }
        if (!AppUpdater.canInstallPackages(this)) {
            pendingInstallApk = apk
            AlertDialog.Builder(this)
                .setTitle("需要允许安装更新")
                .setMessage("系统要求先允许极赏助手安装应用。\n\n点「去设置」打开「安装未知应用」开关，返回后会自动继续安装。")
                .setPositiveButton("去设置") { _, _ ->
                    try {
                        startActivity(AppUpdater.unknownSourcesSettingsIntent(this))
                    } catch (_: Throwable) {
                        toast("请到系统设置 → 应用 → 极赏助手 → 安装未知应用 中允许")
                    }
                }
                .setNegativeButton("取消") { _, _ -> pendingInstallApk = null }
                .setOnCancelListener { pendingInstallApk = null }
                .show()
            return
        }
        try {
            startActivity(AppUpdater.installIntent(apk))
            toast("下载完成，请在系统安装界面确认安装")
        } catch (e: Throwable) {
            AlertDialog.Builder(this)
                .setTitle("无法调起安装")
                .setMessage("更新包已下载到：\n${apk.absolutePath}\n\n请手动打开安装（${e.message ?: e.javaClass.simpleName}）。")
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    /** 用浏览器打开外部链接；没有浏览器时把地址复制到剪贴板 */
    private fun openExternalUrl(url: String) {
        if (url.isBlank()) {
            toast("下载地址为空")
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            try {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText("极赏助手更新地址", url)
                )
                toast("无法打开浏览器，下载地址已复制到剪贴板")
            } catch (_: Throwable) {
                toast("无法打开下载地址")
            }
        }
    }

    /** 软件说明：版本信息 / 数据与联网 / 支付环境提示 / 风险提示 / 版权声明 / 仓库地址（重新设计的卡片式弹窗） */
    private fun showAboutDialog() {
        var verName = ""
        var verCode = 0L
        try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            verName = pi.versionName ?: ""
            verCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
        } catch (_: Throwable) {
        }

        var dialog: AlertDialog? = null
        val headerBg = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF4F46E5.toInt(), 0xFF7C3AED.toInt()))
        val radius = dp(24).toFloat()
        headerBg.cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(Color.WHITE, 24)
            clipToOutline = true
        }

        // ---- 顶部渐变头图 ----
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = headerBg
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = "赏"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedRect(0x33FFFFFF, 15)
        }, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(12) })
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "极赏助手"
            textSize = 22f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "v${verName.ifBlank { "-" }} · versionCode $verCode"
            textSize = 12f
            setTextColor(0xFFE0E7FF.toInt())
            setPadding(0, dp(2), 0, 0)
        })
        titleRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(titleRow)
        header.addView(TextView(this).apply {
            text = "每天自动去「极赏星球」输入兑换码领券"
            textSize = 12.5f
            setTextColor(0xFFE0E7FF.toInt())
        }, lp(top = 12))
        root.addView(header)

        // ---- 正文卡片列表 ----
        val bodyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(8))
        }
        fun addSection(accent: Int, title: String, body: String, topDp: Int = 10) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(11))
                background = roundedRect(0xFFF8FAFC.toInt(), 14)
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(View(this).apply {
                background = roundedRect(accent, 99)
            }, LinearLayout.LayoutParams(dp(4), dp(14)).apply { marginEnd = dp(8) })
            head.addView(TextView(this).apply {
                text = title
                textSize = 13f
                setTextColor(C_TEXT)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            box.addView(head)
            box.addView(TextView(this).apply {
                text = body
                textSize = 12.5f
                setTextColor(C_TEXT_2)
                setLineSpacing(dp(2.5f.toInt()).toFloat(), 1f)
                setTextIsSelectable(true)
            }, lp(top = 6))
            bodyCol.addView(box, lp(top = topDp))
        }

        addSection(
            C_PRIMARY,
            "关于本工具",
            "每天定时打开支付宝「极赏星球」小程序 → 点「兑换码」→ 自动填入兑换码领取优惠券。\n" +
                "纯 Android Framework 实现，零第三方依赖、无广告、无统计。"
        )
        addSection(
            C_OK,
            "数据与联网",
            "· 配置、日志与兑换结果只保存在本机，不会上传。\n" +
                "· 仅以下操作会联网：粘贴分享链接解析 AppID、「兑换码更新检测」（定时或手动拉取你配置的兑换码链接）、「软件更新」（手动 / 定时 / 启动时自动检查并下载更新包）。\n" +
                "· 请仅用于个人账号的日常领券，若触发安全验证请停止使用。"
        )
        addSection(
            C_WARN,
            "支付环境提示",
            "若手机弹出「支付环境有风险 · 极赏助手正在通过无障碍服务控制设备」：\n" +
                "这是系统/支付保护的提示，点「去处理」→「设备受控状态检测」→ 找到「极赏助手」→「信任此应用」即可。"
        )
        addSection(
            C_RED,
            "风险提示",
            "1. 本软件通过系统「无障碍服务」模拟点击实现自动领取，是非官方工具，与支付宝、「极赏星球」官方没有任何关系。\n" +
                "2. 自动化操作可能被平台识别为异常，存在触发安全验证、活动资格被取消或账号受限等风险。请仅在自己账号上、按活动规则正常使用；一旦出现安全验证提示，请立即停止。\n" +
                "3. 兑换次数、兑换码有效期、名额等以「极赏星球」页面为准，领取失败不补。\n" +
                "4. 使用本软件产生的任何后果由使用者自行承担，继续使用即表示已知悉并接受以上风险。"
        )
        addSection(
            C_HINT,
            "版权声明",
            "本软件为个人自用工具，源码与安装包版权归作者所有；仅供个人学习与自用，未经许可请勿用于商业售卖、二次分发或任何营利用途。"
        )

        // 仓库地址：整卡可点复制
        val repoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(11))
            background = roundedRect(0xFFF8FAFC.toInt(), 14)
            isClickable = true
            setOnClickListener {
                try {
                    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                        ClipData.newPlainText("极赏助手仓库地址", REPO_URL)
                    )
                    toast("已复制仓库地址")
                } catch (_: Throwable) {
                    toast("复制失败")
                }
            }
        }
        val repoHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        repoHead.addView(View(this).apply {
            background = roundedRect(C_PRIMARY, 99)
        }, LinearLayout.LayoutParams(dp(4), dp(14)).apply { marginEnd = dp(8) })
        repoHead.addView(TextView(this).apply {
            text = "仓库地址"
            textSize = 13f
            setTextColor(C_TEXT)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        repoHead.addView(TextView(this).apply {
            text = "点击复制"
            textSize = 11f
            setTextColor(C_PRIMARY)
        })
        repoBox.addView(repoHead)
        repoBox.addView(TextView(this).apply {
            text = if (REPO_URL.isBlank()) "（暂未填写）" else REPO_URL
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(if (REPO_URL.isBlank()) C_HINT else C_PRIMARY)
        }, lp(top = 6))
        bodyCol.addView(repoBox, lp(top = 10))

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        scroll.addView(bodyCol)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // ---- 底部关闭按钮 ----
        val footer = FrameLayout(this).apply {
            setPadding(dp(16), dp(6), dp(16), dp(16))
        }
        footer.addView(TextView(this).apply {
            text = "关闭"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundedRect(C_PRIMARY, 14)
            setOnClickListener { dialog?.dismiss() }
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        root.addView(footer)

        val dlg = AlertDialog.Builder(this).setView(root).create()
        dialog = dlg
        dlg.show()
        try {
            val dm = resources.displayMetrics
            dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val w = minOf((dm.widthPixels * 0.93f).toInt(), dp(560))
            val h = minOf((dm.heightPixels * 0.86f).toInt(), dp(820))
            dlg.window?.setLayout(w, h)
        } catch (_: Throwable) {
        }
    }

    /** 运行日志弹窗：上次结果 + 最近日志 + 排查说明；打开期间照常刷新 */
    private fun showLogDialog() {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        val tvLast = TextView(this).apply {
            textSize = 12f
            setTextColor(C_TEXT_2)
            visibility = View.GONE
            setLineSpacing(dp(1).toFloat(), 1f)
        }
        col.addView(tvLast)
        val tv = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(C_LOG_TEXT)
            setLineSpacing(dp(2).toFloat(), 1f)
            background = roundedRect(C_SOFT_BG, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
            text = "暂无日志"
        }
        col.addView(tv, lp(top = 6))
        col.addView(TextView(this).apply {
            text = "排查问题：停在出错的页面 → 点悬浮球「🔍 抓页面」→ 右上角「⋮」→「运行日志」→ 点「复制诊断」，粘贴出来即可；任务失败时也会自动抓取当时的页面结构。"
            textSize = 11f
            setTextColor(C_HINT)
            setLineSpacing(dp(2).toFloat(), 1f)
        }, lp(top = 8))
        scroll.addView(col)

        logDialogTv = tv
        logDialogLast = tvLast
        lastLogRaw = null
        refreshLog()

        val dlg = AlertDialog.Builder(this)
            .setTitle("运行日志")
            .setView(scroll)
            .setPositiveButton("复制诊断") { _, _ -> copyDiagnostics() }
            .setNeutralButton("清空日志") { _, _ ->
                Prefs.clearLogs(this)
                Prefs.setLastResult(this, "")
                refreshLog()
                toast("已清空日志")
            }
            .setNegativeButton("关闭", null)
            .setOnDismissListener {
                logDialogTv = null
                logDialogLast = null
            }
            .create()
        dlg.show()
        try {
            val dm = resources.displayMetrics
            dlg.window?.setLayout(minOf((dm.widthPixels * 0.94f).toInt(), dp(620)), (dm.heightPixels * 0.78f).toInt())
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 兑换码行（左输入 / 右结果）

    /** 新建一行：左侧兑换码输入框，右侧「结果徽标 + 结果详情（券名/兑换日期等）」，逐行一一对应 */
    private fun addCodeRow(code: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val et = EditText(this).apply {
            hint = "输入兑换码"
            textSize = 14f
            setTextColor(C_TEXT)
            setHintTextColor(C_HINT)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundedRect(C_INPUT_BG, 10, C_BORDER, 1)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f)
            setText(code)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    lastCodeResultSig = ""
                    refreshCodeResults()
                }
            })
        }
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f).apply {
                marginStart = dp(10)
            }
        }
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvBadge = TextView(this).apply {
            text = "未兑换"
            textSize = 13f
            setTextColor(C_HINT)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        // 券名紧跟在徽标后面（同一行、不换行）；权重 1 用来把日期推到行尾
        val tvName = TextView(this).apply {
            textSize = 12f
            setTextColor(C_TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        }
        val tvDate = TextView(this).apply {
            textSize = 11f
            setTextColor(C_HINT)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
        }
        val btnDel = TextView(this).apply {
            text = "✕"
            textSize = 12f
            setTextColor(C_HINT)
            contentDescription = "删除该兑换码"
            setPadding(dp(8), dp(2), dp(2), dp(2))
            setOnClickListener {
                codeRowsBox.removeView(row)
                codeRows.removeAll { it.et === et }
                if (codeRows.isEmpty()) addCodeRow("")
                lastCodeResultSig = ""
                refreshCodeResults()
            }
        }
        badgeRow.addView(tvBadge)
        badgeRow.addView(tvName)
        badgeRow.addView(tvDate)
        badgeRow.addView(btnDel)
        val tvDetail = TextView(this).apply {
            textSize = 11f
            setTextColor(C_TEXT_2)
            visibility = View.GONE
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(1).toFloat(), 1f)
            setPadding(0, dp(1), 0, 0)
        }
        right.addView(badgeRow)
        right.addView(tvDetail)
        row.addView(et)
        row.addView(right)
        codeRowsBox.addView(row)
        codeRows.add(CodeRow(et, tvBadge, tvName, tvDate, tvDetail))
        lastCodeResultSig = ""
        refreshCodeResults()
    }

    /** 用给定的兑换码重建所有行（首次载入 / 批量编辑后）；列表为空时保留一个空输入框 */
    private fun rebuildCodeRows(codes: List<String>) {
        if (!::codeRowsBox.isInitialized) return
        codeRowsBox.removeAllViews()
        codeRows.clear()
        val list = codes.ifEmpty { listOf("") }
        for (c in list) addCodeRow(c)
        lastCodeResultSig = ""
        markCodesSynced()
        refreshCodeResults()
    }

    /** 当前各行里的兑换码（去掉空行与 # 注释），用于保存 */
    private fun currentCodesRaw(): String =
        codeRows.mapNotNull { Prefs.parseCodeLine(it.et.text.toString()) }
            .distinct()
            .joinToString("\n")

    /** 批量编辑：弹出多行输入框，一次粘贴/替换所有兑换码 */
    private fun openBatchEditDialog() {
        val box = EditText(this).apply {
            textSize = 14f
            setTextColor(C_TEXT)
            setHintTextColor(C_HINT)
            hint = "每行一个兑换码；# 开头是注释，也可以写在兑换码后面"
            gravity = Gravity.TOP or Gravity.START
            minLines = 6
            maxLines = 12
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = roundedRect(C_INPUT_BG, 10, C_BORDER, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(currentCodesRaw())
            setSelection(text.length)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        container.addView(box)
        AlertDialog.Builder(this)
            .setTitle("批量编辑兑换码")
            .setView(container)
            .setPositiveButton("确定") { _, _ ->
                val list = Prefs.parseCodes(box.text.toString())
                rebuildCodeRows(list)
                toast("已更新 ${list.size} 个兑换码，别忘了点「保存设置」")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------------ 兑换码链接（配置要检测/拉取的网络链接）

    /** 链接的简短名字（路径最后一段，如 codes.txt），卡片上用来提示配置了哪些链接 */
    private fun linkLabel(url: String): String {
        val name = url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        return name.ifBlank { url }
    }

    /**
     * 「兑换码链接」编辑弹窗：每行一个网址，可配置一个或多个。
     * 保存后「兑换码更新」的定时检测和「立即检测」只拉取这里配置的链接（不内置默认链接）。
     * @param initialText 校验失败时重新弹出用：保留用户刚输入的文本
     */
    private fun openCodeLinksDialog(initialText: String? = null) {
        val box = EditText(this).apply {
            textSize = 13f
            setTextColor(C_TEXT)
            setHintTextColor(C_HINT)
            hint = "每行一个兑换码文件网址（http / https）"
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedRect(C_INPUT_BG, 10, C_BORDER, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minLines = 4
            maxLines = 8
            setText(initialText ?: Prefs.getCodeUrls(this@MainActivity).joinToString("\n"))
            setSelection(text.length)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        container.addView(TextView(this).apply {
            text = "每行一个网址，可以配置多个；「兑换码更新」的定时检测和「立即检测」只会拉取这里配置的链接。\n" +
                "文件格式：纯文本，每行一个兑换码；# 开头的整行或 # 后面的内容会当作注释忽略。"
            textSize = 12f
            setTextColor(C_TEXT_2)
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        container.addView(box, lp(top = 10))
        container.addView(TextView(this).apply {
            text = "＋ 填入仓库 codes.txt 地址"
            textSize = 13f
            setTextColor(C_PRIMARY)
            setPadding(0, dp(8), 0, 0)
            setOnClickListener {
                val cur = box.text.toString().trim()
                if (cur.contains(Prefs.REPO_CODES_URL)) {
                    toast("列表里已经有仓库 codes.txt 地址了")
                    return@setOnClickListener
                }
                box.setText(if (cur.isEmpty()) Prefs.REPO_CODES_URL else "$cur\n${Prefs.REPO_CODES_URL}")
                box.setSelection(box.text.length)
            }
        })
        AlertDialog.Builder(this)
            .setTitle("兑换码链接")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val text = box.text.toString()
                val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val bad = lines.firstOrNull { !Prefs.isHttpUrl(it) }
                if (bad != null) {
                    toast("不是有效的网址（需以 http:// 或 https:// 开头）：$bad")
                    openCodeLinksDialog(text) // 标准 AlertDialog 点按钮必关，重新弹出保留刚才的输入
                    return@setPositiveButton
                }
                val urls = lines.distinct()
                Prefs.setCodeUrls(this, urls)
                if (urls.isEmpty() && Prefs.isCodeSyncEnabled(this)) {
                    // 链接全清空了，定时检测没有可拉取的地址：顺手关掉定时开关并取消闹钟
                    Prefs.setCodeSyncEnabled(this, false)
                    bindingUi = true
                    swCodeSync.isChecked = false
                    bindingUi = false
                    CodeSyncScheduler.schedule(this)
                }
                refreshSyncInfo()
                toast(if (urls.isEmpty()) "已清空兑换码链接" else "已保存 ${urls.size} 个兑换码链接")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 刷新每一行右侧的兑换结果：按该行输入框里的兑换码去查最近一次结果。
     * 只改右侧文字，不重建输入框（避免正在打字时丢焦点）。
     */
    private fun refreshCodeResults() {
        if (!::codeRowsBox.isInitialized) return
        // 先用原始字符串做签名比对：没变化就不解析、不碰界面（ticker 每 0.8 秒调用一次）
        val raw = Prefs.getCodeResultsRaw(this)
        val sig = buildString {
            for (r in codeRows) append(r.et.text.toString().trim()).append('\u0001')
            append("##").append(raw)
        }
        if (sig == lastCodeResultSig) return
        lastCodeResultSig = sig
        val results = Prefs.parseCodeResults(raw)

        for (r in codeRows) {
            val code = Prefs.parseCodeLine(r.et.text.toString()) ?: ""
            val res = if (code.isEmpty()) null else results[code]
            val badge = badgeOf(res)
            if (r.tvBadge.text.toString() != badge.first) r.tvBadge.text = badge.first
            if (r.tvBadge.currentTextColor != badge.second) r.tvBadge.setTextColor(badge.second)

            val rowView = buildRowResult(res)
            // 券名紧跟在徽标后同一行，保持可见（空文本也占位）把日期推到行尾
            val name = rowView?.name.orEmpty()
            if (r.tvName.text.toString() != name) r.tvName.text = name
            val date = rowView?.date.orEmpty()
            if (r.tvDate.text.toString() != date) r.tvDate.text = date
            val dateVis = if (date.isBlank()) View.GONE else View.VISIBLE
            if (r.tvDate.visibility != dateVis) r.tvDate.visibility = dateVis
            // 仅异常/可读原因/旧记录时在下方附带一行说明；普通的“兑换失败”不再重复
            val extra = rowView?.extra.orEmpty()
            if (extra.isNotBlank()) {
                if (r.tvDetail.text.toString() != extra) r.tvDetail.text = extra
                if (r.tvDetail.visibility != View.VISIBLE) r.tvDetail.visibility = View.VISIBLE
            } else if (r.tvDetail.visibility != View.GONE) {
                r.tvDetail.visibility = View.GONE
            }
        }
    }

    /** 一行右侧要展示的三部分：徽标后的券名、行尾的兑换日期（MM-dd）、可能附带的异常说明 */
    private class RowResultView(val name: String, val date: String, val extra: String)

    /**
     * 组织每行右侧的结果展示：
     *  - 兑换成功：`✓ 兑换成功` + 券名（同一行）…… + `12-26`（行尾）；旧格式详情退化为下方小字
     *  - 兑换失败：`✗ 兑换失败` …… + `12-26`；普通失败不再额外写“兑换失败”，可读的上限原因等另起一行
     *  - 触发验证 / 执行异常 / 没有提示：徽标 + 日期 + 具体原因
     * 实测券详情页无可读文字，因此不记录、不展示优惠信息与过期时间。
     */
    private fun buildRowResult(res: CodeResult?): RowResultView? {
        if (res == null) return null
        val date = formatResultDate(res.time)
        val detail = res.detail.trim()
        if (res.status == Status.SUCCESS) {
            val legacy = detail.contains(" · ") || detail.contains("已存入") || detail.contains("弹窗") || detail.contains("反馈")
            if (legacy) return RowResultView("", date, detail)
            val name = if (detail.isBlank() || detail == "兑换成功") "" else detail
            return RowResultView(name, date, "")
        }
        val extra = if (res.status == Status.FAIL && (detail.isBlank() || detail == "兑换失败")) "" else detail
        return RowResultView("", date, extra)
    }

    /** 兑换日期：只显示 MM-dd（如 12-26），不显示时分与多余后缀 */
    private fun formatResultDate(ts: Long): String {
        if (ts <= 0L) return ""
        return try {
            val d = ZonedDateTime.ofInstant(Instant.ofEpochMilli(ts), ZoneId.systemDefault()).toLocalDate()
            val m = if (d.monthValue < 10) "0${d.monthValue}" else d.monthValue.toString()
            val day = if (d.dayOfMonth < 10) "0${d.dayOfMonth}" else d.dayOfMonth.toString()
            "$m-$day"
        } catch (_: Throwable) {
            ""
        }
    }

    private fun badgeOf(res: CodeResult?): Pair<String, Int> = when {
        res == null -> "未兑换" to C_HINT
        res.status == Status.SUCCESS -> "✓ 兑换成功" to C_OK
        res.status == Status.FAIL -> "✗ 兑换失败" to C_RED
        res.status == Status.RISK -> "! 触发验证" to C_WARN
        res.status == Status.ERROR -> "✗ 执行异常" to C_RED
        else -> "? 没有提示" to C_TEXT_2
    }

    // ------------------------------------------------------------------ 保存 / 运行

    /** 复制“版本信息 + 上次结果 + 完整运行日志 + 最近一次页面结构”到剪贴板，方便粘贴反馈 */
    private fun copyDiagnostics() {
        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
        val sb = StringBuilder()
        sb.append("极赏助手 v").append(ver).append(" / Android ").append(Build.VERSION.RELEASE)
            .append(" / ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        val lastResult = Prefs.getLastResult(this)
        if (lastResult.isNotBlank()) {
            sb.append("===== 上次结果 =====\n").append(lastResult).append('\n')
        }
        sb.append("===== 运行日志 =====\n")
        val logs = Prefs.getLogs(this)
        sb.append(logs.ifBlank { "（暂无日志）" }).append('\n')
        val dump = Prefs.getUiDump(this)
        if (dump.isNotBlank()) {
            sb.append("===== 页面结构（最近一次抓取）=====\n").append(dump)
        } else {
            sb.append("===== 页面结构 =====\n（暂无：停在出错页面，点悬浮球「🔍 抓页面」后再复制）\n")
        }
        try {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("极赏助手诊断", sb.toString()))
            toast(if (dump.isBlank()) "已复制日志（暂无页面结构）" else "已复制日志和页面结构，可直接粘贴发送")
        } catch (_: Throwable) {
            toast("复制失败，请长按日志手动复制")
        }
    }

    private fun saveFromUi(): Boolean {
        val timeText = etTime.text.toString().trim()
        if (Prefs.parseTime(timeText) == null) {
            toast("时间格式应为「时:分:秒」，例如 00:00:05")
            return false
        }
        if (Prefs.parseTime(etSyncTime.text.toString().trim()) == null) {
            toast("兑换码更新检测时间格式应为「时:分:秒」，例如 23:55:00")
            return false
        }
        if (Prefs.parseTime(etUpdateTime.text.toString().trim()) == null) {
            toast("更新检查时间格式应为「时:分:秒」，例如 10:00:00")
            return false
        }
        // 不再内置默认链接：开着定时检测却一个链接都没配，不让保存（把开关退回已保存状态再提示去配置）
        if (swCodeSync.isChecked && Prefs.getCodeUrls(this).isEmpty()) {
            bindingUi = true
            swCodeSync.isChecked = Prefs.isCodeSyncEnabled(this)
            bindingUi = false
            refreshSyncInfo()
            AlertDialog.Builder(this)
                .setTitle("还没有配置兑换码链接")
                .setMessage("「兑换码更新」只检测你自己配置的网址，不再使用内置默认地址。先点「编辑链接」添加至少一个兑换码文件网址，再开启定时检测或点「立即检测」。")
                .setPositiveButton("编辑链接") { _, _ -> openCodeLinksDialog() }
                .setNegativeButton("取消", null)
                .show()
            return false
        }
        val rawEntry = etAppId.text.toString().trim()
        val codesRaw = currentCodesRaw()
        val enabled = swEnabled.isChecked

        // 留空 → 走“支付宝内搜索”方式
        if (rawEntry.isEmpty()) {
            persistAndSchedule(timeText, "", codesRaw, enabled)
            return true
        }
        // 本地已带 AppID（明文 / URL 编码）
        val local = Prefs.extractAppId(rawEntry)
        if (local != null) {
            etAppId.setText(local)
            persistAndSchedule(timeText, local, codesRaw, enabled)
            return true
        }
        // 只有链接（如 wmslz.com 短链、ur.alipay.com 短链）→ 联网解析
        val url = LinkResolver.extractUrl(rawEntry)
        if (url == null) {
            toast("没有识别出 AppID：请粘贴分享链接，或直接填数字 AppID")
            return false
        }
        if (resolvingLink) {
            toast("正在解析分享链接，请稍候…")
            return false
        }
        resolvingLink = true
        toast("正在解析分享链接…")
        Thread({
            val (appId, msg) = LinkResolver.resolveAppId(rawEntry)
            runOnUiThread {
                resolvingLink = false
                if (appId != null) {
                    etAppId.setText(appId)
                    persistAndSchedule(timeText, appId, codesRaw, enabled)
                    toast("已识别 AppID：$appId")
                } else {
                    toast("解析失败：$msg（也可清空此栏，改用支付宝搜索方式）")
                }
            }
        }, "js-resolve-link").start()
        return false
    }

    private fun persistAndSchedule(timeText: String, appId: String, codesRaw: String, enabled: Boolean) {
        Prefs.setTimeText(this, timeText)
        Prefs.setAppId(this, appId)
        Prefs.setCodesRaw(this, codesRaw)
        Prefs.setEnabled(this, enabled)
        markCodesSynced()
        Prefs.setCodeSyncTimeText(this, etSyncTime.text.toString().trim())
        Prefs.setCodeSyncEnabled(this, swCodeSync.isChecked)
        Prefs.setUpdateTimeText(this, etUpdateTime.text.toString().trim())
        Prefs.setUpdateTimerEnabled(this, swUpdateTimer.isChecked)
        Prefs.setUpdateOnLaunch(this, swUpdateOnLaunch.isChecked)
        DailyScheduler.schedule(this)
        CodeSyncScheduler.schedule(this)
        UpdateScheduler.schedule(this)
        refreshNext()
        refreshSyncInfo()
        refreshUpdateInfo()
        toast("已保存")
    }

    // ------------------------------------------------------------------ 悬浮按钮

    private fun syncFloatingBall() {
        val want = Prefs.isFloatingEnabled(this) && Settings.canDrawOverlays(this)
        if (want) {
            if (FloatingBallService.instance == null) startFloatingService()
        } else if (FloatingBallService.instance != null) {
            stopService(Intent(this, FloatingBallService::class.java))
        }
    }

    private fun startFloatingService() {
        try {
            startForegroundService(Intent(this, FloatingBallService::class.java))
        } catch (e: Throwable) {
            try {
                startService(Intent(this, FloatingBallService::class.java))
            } catch (t: Throwable) {
                toast("悬浮按钮启动失败：${t.message}")
            }
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Throwable) {
                toast("请到 系统设置 → 应用 → 特殊权限 → 显示在其他应用上层 中允许极赏助手")
            }
        }
    }

    private fun onRunClicked() {
        if (!saveFromUi()) return
        val accEnabled = AccessibilityUtil.isEnabled(this)
        if (!accEnabled || RedeemAccessibilityService.instance == null) {
            val disconnected = accEnabled
            AlertDialog.Builder(this)
                .setTitle(if (disconnected) "无障碍服务尚未连接" else "需要先开启无障碍服务")
                .setMessage(
                    if (disconnected) {
                        "系统里已开启极赏助手的无障碍服务，但服务当前没有连接（可能被系统回收或刚更新过）。\n\n请到 系统设置 → 无障碍 → 已下载的服务 中找到「极赏助手」，关闭后重新开启，再回到这里点「立即运行」。"
                    } else {
                        "极赏助手通过系统的「无障碍服务」模拟点击来领取。\n\n请到 系统设置 → 无障碍 → 已下载的服务 中找到「极赏助手」并开启，然后回到这里再点「立即运行」。"
                    }
                )
                .setPositiveButton(if (disconnected) "去设置" else "去开启") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    } catch (_: Throwable) {
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        if (Prefs.getCodes(this).isEmpty()) {
            toast("请先填写至少一个兑换码")
            return
        }
        RedeemAccessibilityService.instance?.startSession("手动运行")
        toast("已开始，请勿操作手机")
        handler.postDelayed({ moveTaskToBack(true) }, 500)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

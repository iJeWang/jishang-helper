package com.jishang.helper.util

import android.content.Context
import com.jishang.helper.data.Prefs

/**
 * 软件更新统一入口（手动检测 / 启动助手时自动更新 / 每天定时更新共用）：
 *  - check(): 拉取源仓库最新 Release → 与当前版本比较 → 把「上次检查」时间与状态写进 Prefs 和运行日志（不弹界面、不下载）
 *  - autoDownload(): 后台下载 APK 到应用私有目录并校验 SHA-256，成功后记下待安装版本；失败也写进上次检查状态
 *  - 定时检查（UpdateCheckReceiver）与启动时自动更新（MainActivity）都走这里
 */
object UpdateCenter {

    /** 通知点击后让 MainActivity 直接安装已下载好的更新包 */
    const val EXTRA_INSTALL_DOWNLOADED = "com.jishang.helper.extra.INSTALL_DOWNLOADED_UPDATE"

    class CheckResult(
        val info: UpdateChecker.ReleaseInfo?,
        val current: String,
        val hasUpdate: Boolean,
        val error: String?,
        val at: Long,
        val status: String
    )

    class DownloadResult(val ok: Boolean, val error: String?)

    /** 进程内是否有更新包正在下载（定时自动下载或界面内下载），避免两边同时写同一个更新包文件 */
    @Volatile
    private var downloadBusy = false

    fun tryBeginDownload(): Boolean = synchronized(this) {
        if (downloadBusy) false else {
            downloadBusy = true
            true
        }
    }

    fun endDownload() {
        synchronized(this) { downloadBusy = false }
    }

    /** 当前安装包的 versionName（读不到时退回 0.0.0） */
    fun currentVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName?.takeIf { it.isNotBlank() } ?: "0.0.0"
    } catch (_: Throwable) {
        "0.0.0"
    }

    /** 能不能应用内下载安装（有 .apk 资产地址） */
    fun canInAppDownload(info: UpdateChecker.ReleaseInfo): Boolean =
        info.apkUrl.startsWith("http", ignoreCase = true) && info.apkUrl.endsWith(".apk", ignoreCase = true)

    /** 拉取最新 Release + 与当前版本比较 + 记录上次检查状态/日志（阻塞网络调用，需在子线程执行） */
    fun check(ctx: Context, source: String): CheckResult {
        val app = ctx.applicationContext
        val at = System.currentTimeMillis()
        val cur = currentVersion(app)
        return try {
            val info = UpdateChecker.fetchLatest()
            val newer = UpdateChecker.isNewer(info.version, cur)
            val status = if (newer) "发现新版本 ${info.tagName}（当前 v$cur）" else "已是最新版本 v$cur"
            record(app, at, status)
            Logs.i(app, "🔄 检查更新（$source）：$status")
            CheckResult(info, cur, newer, null, at, status)
        } catch (e: Throwable) {
            val msg = e.message ?: e.javaClass.simpleName
            val status = "检查失败：$msg"
            record(app, at, status)
            Logs.i(app, "🔄 检查更新（$source）：$status")
            CheckResult(null, cur, false, msg, at, status)
        }
    }

    /**
     * 后台自动下载并校验更新包（阻塞，需在子线程执行）；成功后记下「已下载待安装」的版本号。
     * 下载失败也写进「上次检查」状态，方便在卡片上看到原因。
     */
    fun autoDownload(ctx: Context, info: UpdateChecker.ReleaseInfo, source: String): DownloadResult {
        val app = ctx.applicationContext
        if (!tryBeginDownload()) {
            val status = "发现新版本 ${info.tagName}，已有更新包正在下载，本次自动下载跳过"
            record(app, System.currentTimeMillis(), status)
            Logs.i(app, "⬆️ 自动更新（$source）：更新包正在下载，跳过本次")
            return DownloadResult(false, "已有更新包正在下载")
        }
        val dest = AppUpdater.updateFile(app)
        return try {
            AppUpdater.download(info.apkUrl, dest, info.apkSha256, AppUpdater.Handle()) { _, _ -> }
            noteDownloaded(app, info)
            Logs.i(app, "⬆️ 自动更新（$source）：新版本 ${info.tagName} 已下载完成（${dest.length()} 字节）")
            DownloadResult(true, null)
        } catch (e: Throwable) {
            val msg = e.message ?: e.javaClass.simpleName
            val status = "发现新版本 ${info.tagName}，自动下载失败：$msg"
            record(app, System.currentTimeMillis(), status)
            Logs.i(app, "⬆️ 自动更新（$source）：$status")
            DownloadResult(false, msg)
        } finally {
            endDownload()
        }
    }

    /** 下载成功（界面应用内下载或后台自动下载）后调用：记下待安装版本并更新上次检查状态 */
    fun noteDownloaded(ctx: Context, info: UpdateChecker.ReleaseInfo) {
        val app = ctx.applicationContext
        Prefs.setUpdatePendingVersion(app, info.version)
        record(app, System.currentTimeMillis(), "发现新版本 ${info.tagName}，安装包已下载并通过校验，等待安装")
    }

    fun record(ctx: Context, at: Long, status: String) {
        Prefs.setUpdateLast(ctx.applicationContext, at, status)
    }
}

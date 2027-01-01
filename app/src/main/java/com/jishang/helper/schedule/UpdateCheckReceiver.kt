package com.jishang.helper.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jishang.helper.data.Prefs
import com.jishang.helper.util.Logs
import com.jishang.helper.util.Notifier
import com.jishang.helper.util.UpdateCenter

/**
 * 每天定时检查软件更新：
 *  - 先把下一次闹钟排好（避免本次网络异常导致定时丢失）
 *  - 检查 GitHub 最新 Release：有新版本且可应用内下载 → 自动下载并校验 SHA-256 → 发「新版本已下载」通知（点通知直接进入安装）
 *  - 有新版本但下载失败/没有 APK 资产 → 发通知提醒打开助手重试；已是最新或检查失败 → 只记状态与日志，不打扰
 */
class UpdateCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != UpdateScheduler.ACTION_UPDATE_CHECK) return
        val app = context.applicationContext

        // 先排下一次，避免本次网络异常导致定时丢失
        UpdateScheduler.schedule(app)
        if (!Prefs.isUpdateTimerEnabled(app)) return

        Logs.i(app, "⏰ 定时检查软件更新")
        // 检查 + 下载耗时不确定：用 goAsync 放到后台线程，做完再 finish
        val pending = goAsync()
        Thread({
            try {
                val res = UpdateCenter.check(app, "定时检查")
                val info = res.info
                if (info != null && res.hasUpdate) {
                    if (UpdateCenter.canInAppDownload(info)) {
                        val dl = UpdateCenter.autoDownload(app, info, "定时检查")
                        if (dl.ok) {
                            Notifier.notifyUpdateReady(app, info.tagName)
                        } else if (dl.error != "已有更新包正在下载") {
                            Notifier.notify(
                                app,
                                "极赏助手 · 发现新版本 ${info.tagName}",
                                "新版本 ${info.tagName} 自动下载未完成：${dl.error ?: "未知错误"}。点此打开助手重试。",
                                Notifier.NOTIFY_ID_UPDATE
                            )
                        }
                    } else {
                        UpdateCenter.record(app, System.currentTimeMillis(), "发现新版本 ${info.tagName}，请打开助手更新")
                        Notifier.notify(
                            app,
                            "极赏助手 · 发现新版本 ${info.tagName}",
                            "发现新版本 ${info.tagName}，点此打开极赏助手查看更新说明并安装。",
                            Notifier.NOTIFY_ID_UPDATE
                        )
                    }
                }
            } catch (_: Throwable) {
                // 定时检查失败不影响主流程；具体原因已写日志与上次检查状态
            } finally {
                try {
                    pending.finish()
                } catch (_: Throwable) {
                }
            }
        }, "js-update-alarm").start()
    }
}

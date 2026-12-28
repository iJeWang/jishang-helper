package com.jishang.helper.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jishang.helper.data.Prefs
import com.jishang.helper.util.CodeSync
import com.jishang.helper.util.Logs
import com.jishang.helper.util.Notifier

/** 每天定时：拉取网络兑换码文件，把远端新增的兑换码并入本地列表；有新码时发通知。 */
class CodeSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CodeSyncScheduler.ACTION_CODE_SYNC) return
        val app = context.applicationContext

        // 先把下一次排好，避免本次网络异常导致定时丢失
        CodeSyncScheduler.schedule(app)
        if (!Prefs.isCodeSyncEnabled(app)) return

        Logs.i(app, "⏰ 定时检测兑换码更新")
        // 网络请求耗时不确定：用 goAsync 放到后台线程，做完再 finish
        val pending = goAsync()
        Thread({
            try {
                val urls = Prefs.getCodeUrls(app)
                if (urls.isEmpty()) {
                    Logs.i(app, "定时检测跳过：还没有配置兑换码链接")
                } else {
                    val r = CodeSync.sync(app, urls)
                    if (r.ok && r.added.isNotEmpty()) {
                        val shown = r.added.take(5).joinToString("、") + if (r.added.size > 5) " 等" else ""
                        Notifier.notify(
                            app,
                            "极赏助手 · 发现新兑换码",
                            "新增 ${r.added.size} 个兑换码：$shown。已自动加入兑换码列表，当前共 ${r.localCount} 个。",
                            Notifier.NOTIFY_ID_CODE_SYNC
                        )
                    }
                }
            } catch (_: Throwable) {
                // 定时检测失败不影响主流程；具体原因已写日志与上次检测状态
            } finally {
                try {
                    pending.finish()
                } catch (_: Throwable) {
                }
            }
        }, "js-code-sync-alarm").start()
    }
}
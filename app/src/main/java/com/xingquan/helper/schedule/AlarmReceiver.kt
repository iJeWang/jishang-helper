package com.xingquan.helper.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xingquan.helper.auto.RedeemAccessibilityService
import com.xingquan.helper.data.Prefs
import com.xingquan.helper.util.Logs
import com.xingquan.helper.util.Notifier

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DailyScheduler.ACTION_DAILY) return
        val app = context.applicationContext

        // 先把下一次排好，避免任务异常导致定时丢失
        DailyScheduler.schedule(app)
        if (!Prefs.isEnabled(app)) return

        Logs.i(app, "⏰ 每日定时触发")

        val svc = RedeemAccessibilityService.instance
        if (svc == null) {
            Logs.i(app, "无障碍服务未开启，无法自动领取")
            Notifier.notify(app, "星券助手", "无障碍服务未开启，今天的自动领取没有执行。请打开星券助手重新开启。")
            return
        }
        if (svc.isBusy()) {
            Logs.i(app, "已有任务在运行，本次定时忽略")
            return
        }
        svc.startSession("每日定时")
    }
}

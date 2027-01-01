package com.jishang.helper.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // 开机、应用更新、时间/时区变化、精确闹钟权限变化后，重新校准下一次定时
        DailyScheduler.schedule(context.applicationContext)
        CodeSyncScheduler.schedule(context.applicationContext)
        UpdateScheduler.schedule(context.applicationContext)
    }
}

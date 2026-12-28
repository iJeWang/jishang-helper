package com.jishang.helper.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.jishang.helper.data.Prefs
import java.time.ZonedDateTime

/** 每天定时检测网络兑换码更新：用 AlarmManager 触发广播，由 CodeSyncReceiver 拉取并合并新码。 */
object CodeSyncScheduler {
    const val ACTION_CODE_SYNC = "com.jishang.helper.action.CODE_SYNC"
    private const val REQUEST_CODE = 1002

    fun schedule(ctx: Context) {
        val app = ctx.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(app)
        am.cancel(pi)

        if (!Prefs.isCodeSyncEnabled(app)) {
            Prefs.setCodeSyncNext(app, 0L)
            return
        }

        val (h, m, s) = Prefs.getCodeSyncTime(app)
        val now = ZonedDateTime.now()
        var next = now.withHour(h).withMinute(m).withSecond(s).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        val trigger = next.toInstant().toEpochMilli()

        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                // 没有精确闹钟权限时退回非精确闹钟（可能延迟几分钟）
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
        }
        Prefs.setCodeSyncNext(app, trigger)
    }

    private fun pendingIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, CodeSyncReceiver::class.java).setAction(ACTION_CODE_SYNC)
        return PendingIntent.getBroadcast(
            ctx,
            REQUEST_CODE,
            i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
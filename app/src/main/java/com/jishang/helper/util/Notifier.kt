package com.jishang.helper.util

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.jishang.helper.MainActivity
import com.jishang.helper.R

object Notifier {
    const val CHANNEL_ID = "result"
    private const val NOTIFY_ID = 2001

    /** 定时检测发现新兑换码的通知（与领取结果通知分开，互不覆盖） */
    const val NOTIFY_ID_CODE_SYNC = 2002

    /** 定时检查更新发现新版本并自动下载完成的通知（点击直接进入安装） */
    const val NOTIFY_ID_UPDATE = 2003

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "领取结果",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "定时领取完成后的结果通知"
        }
        nm.createNotificationChannel(ch)
    }

    fun notify(ctx: Context, title: String, text: String, id: Int = NOTIFY_ID) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            ensureChannel(ctx)
            val pi = PendingIntent.getActivity(
                ctx,
                0,
                Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            ctx.getSystemService(NotificationManager::class.java)?.notify(id, n)
        } catch (_: Throwable) {
            // 通知失败不影响主流程
        }
    }

    /** 定时更新已自动下载好新版本：点通知打开助手并直接调起系统安装器 */
    fun notifyUpdateReady(ctx: Context, tagName: String) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            ensureChannel(ctx)
            val i = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(UpdateCenter.EXTRA_INSTALL_DOWNLOADED, true)
            }
            val pi = PendingIntent.getActivity(
                ctx,
                1,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val text = "新版本 $tagName 的安装包已下载并通过校验，点此进入安装（系统会再确认一次）。"
            val n = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("极赏助手 · 新版本 $tagName 已下载")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            ctx.getSystemService(NotificationManager::class.java)?.notify(NOTIFY_ID_UPDATE, n)
        } catch (_: Throwable) {
            // 通知失败不影响主流程
        }
    }
}

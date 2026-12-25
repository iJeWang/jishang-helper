package com.xingquan.helper.auto

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * 锁屏时由无障碍服务拉起：点亮屏幕并请求解除滑动锁。
 * 如果设备设置了密码/图案锁，系统会要求手动解锁，此时自动任务会失败并写日志。
 */
class UnlockActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        val km = getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) {
            try {
                km.requestDismissKeyguard(this, null)
            } catch (_: Throwable) {
            }
        }
        // 无论是否成功，短暂展示后自动关闭
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1200)
    }
}

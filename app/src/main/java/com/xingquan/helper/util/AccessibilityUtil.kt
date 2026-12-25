package com.xingquan.helper.util

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.view.accessibility.AccessibilityManager
import com.xingquan.helper.auto.RedeemAccessibilityService

object AccessibilityUtil {
    /** 星券助手的无障碍服务是否已在系统设置中开启 */
    fun isEnabled(ctx: Context): Boolean {
        val am = ctx.getSystemService(AccessibilityManager::class.java) ?: return false
        val expected = ComponentName(ctx, RedeemAccessibilityService::class.java)
        val infos = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return infos.any {
            val si = it.resolveInfo?.serviceInfo ?: return@any false
            si.packageName == expected.packageName && si.name == expected.className
        }
    }

    fun isAlipayInstalled(ctx: Context): Boolean {
        return try {
            ctx.packageManager.getPackageInfo(RedeemAccessibilityService.ALIPAY_PKG, 0) != null
        } catch (e: Exception) {
            false
        }
    }
}

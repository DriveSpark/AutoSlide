package com.ttxz.autoslide.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机 / 应用更新后：把常驻通知拉起来（前台服务身份是最有效的保活手段）。
 * 如果用户用 ADB 授过 WRITE_SECURE_SETTINGS，顺手把无障碍开关也恢复上。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // 用户主动彻底退出过：不自启、也不偷偷恢复无障碍开关，等他下次自己打开 App
        if (com.ttxz.autoslide.core.Prefs.exited(context)) {
            Log.i("AutoSlideBoot", "用户已主动退出，跳过自启")
            return
        }
        Log.i("AutoSlideBoot", "收到 $action，尝试恢复常驻服务")
        if (A11yController.canWriteSecureSettings(context)) {
            A11yController.trySelfEnable(context)
        }
        if (com.ttxz.autoslide.core.Prefs.statusNotification(context)) {
            StatusService.start(context)
        }
    }
}

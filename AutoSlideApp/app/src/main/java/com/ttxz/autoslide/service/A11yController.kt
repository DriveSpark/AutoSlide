package com.ttxz.autoslide.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager

/**
 * 无障碍服务的开关状态读写。
 *
 * 正常路径：跳系统设置页让用户手动打开（唯一"合规"的方式）。
 * 可选路径：如果用户用 ADB 授过 WRITE_SECURE_SETTINGS，本类可以直接改写
 * Settings.Secure 里的 enabled_accessibility_services 实现自动恢复——
 * 默认不做，只在权限已存在时顺手用一下。
 */
object A11yController {

    private const val TAG = "AutoSlideA11yCtl"

    private const val SERVICE_ID =
        "com.ttxz.autoslide/com.ttxz.autoslide.service.SlideAccessibilityService"

    fun componentName(ctx: Context): ComponentName =
        ComponentName(ctx.packageName, SlideAccessibilityService::class.java.name)

    /** 服务是否被系统"连接"上（最可靠的运行判断） */
    fun isRunning(): Boolean = SlideAccessibilityService.instance != null

    /** 用户是否在无障碍设置里勾选了本服务 */
    fun isEnabled(ctx: Context): Boolean {
        try {
            val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            if (am != null) {
                val list = am.getEnabledAccessibilityServiceList(
                    android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK,
                )
                if (list.any { it.resolveInfo?.serviceInfo?.packageName == ctx.packageName }) return true
            }
        } catch (t: Throwable) {
            Log.v(TAG, "AccessibilityManager 查询失败: ${t.message}")
        }
        return try {
            val flat = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            flat.split(':').any { it.equals(SERVICE_ID, ignoreCase = true) }
        } catch (t: Throwable) {
            false
        }
    }

    fun openSettings(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "打开无障碍设置失败: ${t.message}")
        }
    }

    /** 是否有 WRITE_SECURE_SETTINGS（一般需要 ADB 授权） */
    fun canWriteSecureSettings(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * 尝试直接把本服务写进系统无障碍开关（需要 WRITE_SECURE_SETTINGS）。
     * 成功返回 true。
     */
    fun trySelfEnable(ctx: Context): Boolean {
        if (!canWriteSecureSettings(ctx)) return false
        return try {
            val cr = ctx.contentResolver
            val current = Settings.Secure.getString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            val parts = current.split(':').filter { it.isNotBlank() }.toMutableList()
            if (parts.none { it.equals(SERVICE_ID, ignoreCase = true) }) {
                parts.add(SERVICE_ID)
                Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    parts.joinToString(":"),
                )
            }
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "自动恢复无障碍开关失败: ${t.message}")
            false
        }
    }
}

package com.ttxz.autoslide.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build

/** 一个可启动的应用（用于「生效应用」选择列表） */
data class AppEntry(
    val pkg: String,
    val label: String,
    val recommended: Boolean,
)

/**
 * 读取设备上可启动的应用列表，供「仅在选中的应用内生效」勾选。
 *
 * Android 11+ 通过 AndroidManifest 里的 `<queries>`（MAIN / LAUNCHER）即可查询全部桌面应用；
 * 这里只列有桌面图标的应用，并过滤掉本应用自身与 android 系统包。
 * 常见视频 / 短剧类应用排在前面，其余按名称排序。
 */
object AppCatalog {

    /** 常见视频、短剧、直播类应用的包名 */
    private val VIDEO_PACKAGES = setOf(
        "com.ss.android.ugc.aweme",      // 抖音
        "com.ss.android.ugc.aweme.lite", // 抖音极速版
        "com.smile.gifmaker",            // 快手
        "com.kuaishou.nebula",           // 快手极速版
        "com.phoenix.read",              // 红果免费短剧
        "com.dragon.read",               // 番茄免费小说
        "com.ss.android.ugc.ixigua",     // 西瓜视频
        "tv.danmaku.bili",               // 哔哩哔哩
        "com.tencent.qqlive",            // 腾讯视频
        "com.qiyi.video",                // 爱奇艺
        "com.youku.phone",               // 优酷
        "com.hunantv.imgo.activity",     // 芒果 TV
        "com.baidu.haokan",              // 好看视频
        "com.tencent.mm",                // 微信（视频号）
        "com.xingin.xhs",                // 小红书
    )

    /** 名称里带这些词的也优先排到前面 */
    private val VIDEO_WORDS = listOf(
        "短剧", "抖音", "快手", "红果", "西瓜", "番茄", "视频", "影视", "播放",
        "哔哩", "bilibili", "爱奇艺", "优酷", "腾讯视频", "芒果", "好看",
        "小说", "阅读", "微信", "小红书", "头条",
    )

    fun isRecommended(pkg: String, label: String): Boolean {
        if (pkg in VIDEO_PACKAGES) return true
        val low = label.lowercase()
        return VIDEO_WORDS.any { low.contains(it) }
    }

    /** 读取全部可启动应用：常见视频应用在前，其余按名称排序 */
    fun loadLauncherApps(ctx: Context): List<AppEntry> {
        val pm = ctx.applicationContext.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved: List<ResolveInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        } catch (t: Throwable) {
            emptyList()
        }
        val out = ArrayList<AppEntry>(resolved.size)
        val seen = HashSet<String>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == ctx.packageName || pkg == "android") continue
            if (!seen.add(pkg)) continue
            val label = try {
                ri.loadLabel(pm).toString().trim()
            } catch (t: Throwable) {
                ""
            }.ifEmpty { pkg }
            out.add(AppEntry(pkg, label, isRecommended(pkg, label)))
        }
        return out.sortedWith(
            compareByDescending<AppEntry> { it.recommended }
                .thenBy { it.label.lowercase() }
                .thenBy { it.pkg },
        )
    }

    /** 把包名解析成当前显示名称（应用被卸载后返回包名本身） */
    fun labelOf(ctx: Context, pkg: String): String = try {
        val pm = ctx.applicationContext.packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString().ifBlank { pkg }
    } catch (t: Throwable) {
        pkg
    }
}

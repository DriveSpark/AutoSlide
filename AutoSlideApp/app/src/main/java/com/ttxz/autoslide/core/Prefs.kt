package com.ttxz.autoslide.core

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 全局配置：使用 SharedPreferences("slide_settings") 作为唯一配置总线。
 * 任何一处修改后调用 [notifyChanged]，无障碍服务会监听并热重载。
 */
object Prefs {

    const val FILE = "slide_settings"

    // ---- 滑动 ----
    const val K_SPEED = "speed"
    const val K_PAUSE_MODE = "pauseMode"
    const val K_PAUSE_TIME = "pauseTime"
    const val K_MIN_PAUSE = "minPauseTime"
    const val K_MAX_PAUSE = "maxPauseTime"
    const val K_DIRECTION = "direction"
    const val K_AUTOPLAY = "douyinAutoPlay"

    // ---- 关键词检测 ----
    const val K_KEYWORDS = "keywords"
    const val K_KEYWORD_IGNORE_CASE = "keywordIgnoreCase"
    const val K_KEYWORD_INTERVAL = "keywordInterval"
    const val K_KEYWORD_COOLDOWN = "keywordCooldown"
    const val K_KEYWORD_MAX_TRIGGERS = "keywordMaxTriggers"
    const val K_KEYWORD_DIRECTION = "keywordDirection"

    // ---- 自动点击 ----
    const val K_SKIP_KEYWORDS = "skipKeywords"
    const val K_AUTO_TAP = "autoTapEnabled"

    // ---- 广告结束滑动（PauseMode.AD_END）----
    const val K_AD_MARKERS = "adMarkers"

    /** 严格识别：只认「跳过 / 关闭广告 / 广告剩余 / 倒计时」，忽略「广告 / 赞助 / 推广」等弱标记 */
    const val K_AD_STRICT = "adStrict"

    /** 老版本升级到「广告后」模式的一次性迁移标记 */
    const val K_AD_END_MIGRATED = "adEndMigrated"

    // ---- 应用范围（只在选中的应用里生效）----
    const val K_APP_FILTER_ENABLED = "appFilterEnabled"
    const val K_APP_WHITELIST = "appWhitelist"

    // ---- 悬浮窗 / 其他 ----
    const val K_FLOATING_DESIRED = "floatingDesired"
    const val K_FLOATING_X = "floating_x"
    const val K_FLOATING_Y = "floating_y"
    const val K_FLOATING_COLLAPSED = "floatingCollapsed"
    const val K_AUTOMATION_PAUSED = "automationPaused"
    const val K_STATUS_NOTIFICATION = "statusServiceEnabled"
    const val K_TERMS_ACCEPTED = "terms_accepted"

    /**
     * 用户是否"主动彻底退出"过。
     * 为 true 时：开机/应用更新都不再自动拉起常驻通知，也不再自动恢复无障碍开关；
     * 下次用户自己打开 App 时清掉这个标记。
     */
    const val K_EXITED = "exitedByUser"

    // ---- 检查更新（GitHub Releases）----
    /** 上次自动检查更新的时间戳（毫秒），避免频繁请求 GitHub API */
    const val K_LAST_UPDATE_CHECK_MS = "lastUpdateCheckMs"
    /** 已加入下载队列的更新任务 ID，-1 表示没有进行中的下载 */
    const val K_PENDING_UPDATE_ID = "pendingUpdateId"
    /** 上次选中的更新源（GitHub / Gitee），两边测速接近时优先沿用 */
    const val K_UPDATE_PREFERRED_SOURCE = "updatePreferredSource"
    /** 当前下载任务的备用源信息，主源失败时自动切换重试 */
    const val K_PENDING_UPDATE_FALLBACK_URL = "pendingUpdateFallbackUrl"
    const val K_PENDING_UPDATE_FALLBACK_SOURCE = "pendingUpdateFallbackSource"
    const val K_PENDING_UPDATE_FALLBACK_NAME = "pendingUpdateFallbackName"
    const val K_PENDING_UPDATE_FALLBACK_VERSION = "pendingUpdateFallbackVersion"

    // ---- 运行意愿（无障碍服务被系统重启/重连后自动恢复滑动）----
    /** 用户最后一次是「开始」（true）还是「停止」（false）；仅用户主动停止/暂停/兜底停手才清零 */
    const val K_RUN_DESIRED = "runDesired"

    // ---- 统计 ----
    const val K_STATS_SWIPES = "stats_total_swipes"
    const val K_STATS_KEYWORDS = "stats_keyword_matches"
    const val K_STATS_SKIPS = "stats_total_skips"
    const val K_STATS_DISTANCE = "stats_saved_distance"

    const val K_MACRO_PREFIX = "macro_"

    /**
     * 注意：这个键**不能**用 "macro_" 前缀。
     * [macroKeys] 是按前缀枚举宏的，一旦宏元数据也用同前缀，
     * 就会被当成一条"宏"去 getString 读取，触发 ClassCastException 崩溃。
     */
    const val K_MACRO_LAST_LOOP = "playback_last_loop"

    /** 默认值 */
    const val DEF_SPEED = 50
    // 4 = AD_END：默认“只在广告播完后滑一次”，避免无广告时按定时乱滑
    const val DEF_PAUSE_MODE = 4
    const val DEF_PAUSE_TIME = 15
    const val DEF_MIN_PAUSE = 5
    const val DEF_MAX_PAUSE = 30
    const val DEF_KEYWORDS = "上滑继续，查看详情，了解详情，点击进入，限时，抢购，购物"
    const val DEF_SKIP_KEYWORDS = "跳过,跳过广告,关闭广告,我知道了"

    /**
     * "广告结束才滑动"模式下的广告识别词。
     * 命中任意一个（或右上角出现 3s/5秒 倒计时）即视为广告播放中，暂停滑动；
     * 这些标记全部消失并稳定后，才触发一次滑动。
     */
    const val DEF_AD_MARKERS = "广告,赞助,推广,跳过广告,关闭广告,跳过此广告,广告剩余"

    const val DEF_KEYWORD_INTERVAL = 1 // 秒
    const val DEF_KEYWORD_COOLDOWN = 1 // 秒
    const val DEF_KEYWORD_MAX_TRIGGERS = 3

    const val SPEED_MIN = 1
    const val SPEED_MAX = 100
    const val PAUSE_MIN = 1
    const val PAUSE_MAX = 50
    const val KEYWORD_INTERVAL_MIN = 1
    const val KEYWORD_INTERVAL_MAX = 10
    const val KEYWORD_COOLDOWN_MIN = 1
    const val KEYWORD_COOLDOWN_MAX = 20
    const val KEYWORD_TRIGGER_MIN = 1
    const val KEYWORD_TRIGGER_MAX = 10

    /** 配置版本号：任何修改都会 +1，服务侧监听它做热重载 */
    val revision = MutableStateFlow(0L)

    fun sp(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun notifyChanged() {
        revision.value = SystemClock.elapsedRealtime()
    }

    // ------------------------------------------------------------------ 读

    fun speed(ctx: Context): Int = sp(ctx).getInt(K_SPEED, DEF_SPEED).coerceIn(SPEED_MIN, SPEED_MAX)

    fun pauseMode(ctx: Context): PauseMode = PauseMode.of(sp(ctx).getInt(K_PAUSE_MODE, DEF_PAUSE_MODE))

    fun pauseTime(ctx: Context): Int = sp(ctx).getInt(K_PAUSE_TIME, DEF_PAUSE_TIME).coerceAtLeast(1)

    fun minPause(ctx: Context): Int = sp(ctx).getInt(K_MIN_PAUSE, DEF_MIN_PAUSE).coerceAtLeast(1)

    fun maxPause(ctx: Context): Int = sp(ctx).getInt(K_MAX_PAUSE, DEF_MAX_PAUSE).coerceAtLeast(1)

    fun direction(ctx: Context): SwipeDirection = SwipeDirection.of(sp(ctx).getString(K_DIRECTION, SwipeDirection.UP.id))

    fun autoplayEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_AUTOPLAY, true)

    fun keywordsRaw(ctx: Context): String = sp(ctx).getString(K_KEYWORDS, DEF_KEYWORDS) ?: DEF_KEYWORDS

    /** 用户在输入框里清空就是"没有关键词"，不再回落到默认值 */
    fun keywords(ctx: Context): List<String> = splitKeywords(keywordsRaw(ctx))

    fun keywordIgnoreCase(ctx: Context): Boolean = sp(ctx).getBoolean(K_KEYWORD_IGNORE_CASE, true)

    fun keywordIntervalMs(ctx: Context): Long =
        sp(ctx).getInt(K_KEYWORD_INTERVAL, DEF_KEYWORD_INTERVAL).coerceIn(KEYWORD_INTERVAL_MIN, KEYWORD_INTERVAL_MAX) * 1000L

    fun keywordCooldownMs(ctx: Context): Long =
        sp(ctx).getInt(K_KEYWORD_COOLDOWN, DEF_KEYWORD_COOLDOWN).coerceIn(KEYWORD_COOLDOWN_MIN, KEYWORD_COOLDOWN_MAX) * 1000L

    fun keywordMaxTriggers(ctx: Context): Int =
        sp(ctx).getInt(K_KEYWORD_MAX_TRIGGERS, DEF_KEYWORD_MAX_TRIGGERS).coerceIn(KEYWORD_TRIGGER_MIN, KEYWORD_TRIGGER_MAX)

    fun keywordDirection(ctx: Context): SwipeDirection =
        SwipeDirection.of(sp(ctx).getString(K_KEYWORD_DIRECTION, SwipeDirection.UP.id))

    fun skipKeywordsRaw(ctx: Context): String = sp(ctx).getString(K_SKIP_KEYWORDS, DEF_SKIP_KEYWORDS) ?: DEF_SKIP_KEYWORDS

    fun skipKeywords(ctx: Context): List<String> = splitKeywords(skipKeywordsRaw(ctx))

    fun adMarkersRaw(ctx: Context): String =
        sp(ctx).getString(K_AD_MARKERS, DEF_AD_MARKERS) ?: DEF_AD_MARKERS

    fun adMarkers(ctx: Context): List<String> = splitKeywords(adMarkersRaw(ctx))

    /** 默认开启严格识别：优先保证"没广告时绝不滑动" */
    fun adStrict(ctx: Context): Boolean = sp(ctx).getBoolean(K_AD_STRICT, true)

    fun autoTapEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_AUTO_TAP, true)

    /** 是否开启「仅在选中的应用内生效」 */
    fun appFilterEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_APP_FILTER_ENABLED, false)

    fun appWhitelistRaw(ctx: Context): String = sp(ctx).getString(K_APP_WHITELIST, "") ?: ""

    /** 允许生效的应用包名集合（用英文逗号存储，兼容导出/导入备份） */
    fun appWhitelist(ctx: Context): Set<String> =
        appWhitelistRaw(ctx).split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /**
     * 未开启过滤时一律允许；开启后只有白名单里的包名才允许操作。
     * 开启过滤但列表为空 → 什么都不操作（而不是退回全局生效）。
     */
    fun isAppAllowed(ctx: Context, pkg: String?): Boolean {
        if (!appFilterEnabled(ctx)) return true
        if (pkg.isNullOrEmpty()) return false
        return appWhitelist(ctx).contains(pkg)
    }

    fun floatingDesired(ctx: Context): Boolean = sp(ctx).getBoolean(K_FLOATING_DESIRED, false)

    /** 悬浮窗坐标；-1 表示还没拖过，用默认位置 */
    fun floatingX(ctx: Context): Int = sp(ctx).getInt(K_FLOATING_X, -1)

    fun floatingY(ctx: Context): Int = sp(ctx).getInt(K_FLOATING_Y, -1)

    fun floatingCollapsed(ctx: Context): Boolean = sp(ctx).getBoolean(K_FLOATING_COLLAPSED, false)

    /** 拖动过程中频繁调用，不触发配置热重载 */
    fun setFloatingPos(ctx: Context, x: Int, y: Int) {
        sp(ctx).edit().putInt(K_FLOATING_X, x).putInt(K_FLOATING_Y, y).apply()
    }

    fun setFloatingCollapsed(ctx: Context, collapsed: Boolean) =
        update(ctx) { putBoolean(K_FLOATING_COLLAPSED, collapsed) }

    fun automationPaused(ctx: Context): Boolean = sp(ctx).getBoolean(K_AUTOMATION_PAUSED, false)

    fun statusNotification(ctx: Context): Boolean = sp(ctx).getBoolean(K_STATUS_NOTIFICATION, true)

    fun termsAccepted(ctx: Context): Boolean = sp(ctx).getBoolean(K_TERMS_ACCEPTED, false)

    /** 是否被用户主动彻底退出过（退出后不自动拉起服务） */
    fun exited(ctx: Context): Boolean = sp(ctx).getBoolean(K_EXITED, false)

    fun setExited(ctx: Context, exited: Boolean) = update(ctx) { putBoolean(K_EXITED, exited) }

    /** 自动更新检查节流（不触发无障碍服务配置热重载） */
    fun lastUpdateCheckMs(ctx: Context): Long = sp(ctx).getLong(K_LAST_UPDATE_CHECK_MS, 0L)

    fun setLastUpdateCheckMs(ctx: Context, ms: Long) {
        sp(ctx).edit().putLong(K_LAST_UPDATE_CHECK_MS, ms).apply()
    }

    fun pendingUpdateId(ctx: Context): Long = sp(ctx).getLong(K_PENDING_UPDATE_ID, -1L)

    fun setPendingUpdateId(ctx: Context, id: Long) {
        sp(ctx).edit().putLong(K_PENDING_UPDATE_ID, id).apply()
    }

    fun preferredUpdateSource(ctx: Context): String =
        sp(ctx).getString(K_UPDATE_PREFERRED_SOURCE, "").orEmpty()

    fun setPreferredUpdateSource(ctx: Context, source: String) {
        if (source.isBlank()) return
        sp(ctx).edit().putString(K_UPDATE_PREFERRED_SOURCE, source).apply()
    }

    fun pendingUpdateFallbackUrl(ctx: Context): String =
        sp(ctx).getString(K_PENDING_UPDATE_FALLBACK_URL, "").orEmpty()

    fun pendingUpdateFallbackSource(ctx: Context): String =
        sp(ctx).getString(K_PENDING_UPDATE_FALLBACK_SOURCE, "").orEmpty()

    fun pendingUpdateFallbackName(ctx: Context): String =
        sp(ctx).getString(K_PENDING_UPDATE_FALLBACK_NAME, "").orEmpty()

    fun pendingUpdateFallbackVersionName(ctx: Context): String =
        sp(ctx).getString(K_PENDING_UPDATE_FALLBACK_VERSION, "").orEmpty()

    fun setPendingUpdateFallback(
        ctx: Context,
        url: String,
        source: String,
        name: String,
        versionName: String,
    ) {
        if (url.isBlank()) {
            clearPendingUpdateFallback(ctx)
            return
        }
        sp(ctx).edit()
            .putString(K_PENDING_UPDATE_FALLBACK_URL, url)
            .putString(K_PENDING_UPDATE_FALLBACK_SOURCE, source)
            .putString(K_PENDING_UPDATE_FALLBACK_NAME, name)
            .putString(K_PENDING_UPDATE_FALLBACK_VERSION, versionName)
            .apply()
    }

    fun clearPendingUpdateFallback(ctx: Context) {
        sp(ctx).edit()
            .remove(K_PENDING_UPDATE_FALLBACK_URL)
            .remove(K_PENDING_UPDATE_FALLBACK_SOURCE)
            .remove(K_PENDING_UPDATE_FALLBACK_NAME)
            .remove(K_PENDING_UPDATE_FALLBACK_VERSION)
            .apply()
    }

    /** 无障碍服务重连 / 进程重建后是否应自动恢复滑动（不触发配置热重载） */
    fun runDesired(ctx: Context): Boolean = sp(ctx).getBoolean(K_RUN_DESIRED, false)

    fun setRunDesired(ctx: Context, desired: Boolean) {
        sp(ctx).edit().putBoolean(K_RUN_DESIRED, desired).apply()
    }

    fun statsSwipes(ctx: Context): Int = sp(ctx).getInt(K_STATS_SWIPES, 0)

    fun statsKeywords(ctx: Context): Int = sp(ctx).getInt(K_STATS_KEYWORDS, 0)

    fun statsSkips(ctx: Context): Int = sp(ctx).getInt(K_STATS_SKIPS, 0)

    fun statsDistance(ctx: Context): Int = sp(ctx).getInt(K_STATS_DISTANCE, 0)

    fun macroLastLoop(ctx: Context): Int = sp(ctx).getInt(K_MACRO_LAST_LOOP, 1).coerceIn(1, 99)

    // ------------------------------------------------------------------ 写

    fun edit(ctx: Context): SharedPreferences.Editor = sp(ctx).edit()

    fun update(ctx: Context, block: SharedPreferences.Editor.() -> Unit) {
        sp(ctx).edit().apply(block).apply()
        notifyChanged()
    }

    fun setSpeed(ctx: Context, v: Int) = update(ctx) { putInt(K_SPEED, v.coerceIn(SPEED_MIN, SPEED_MAX)) }

    fun setPauseMode(ctx: Context, m: PauseMode) = update(ctx) { putInt(K_PAUSE_MODE, m.ordinal) }

    fun setPauseTime(ctx: Context, v: Int) = update(ctx) { putInt(K_PAUSE_TIME, v.coerceAtLeast(1)) }

    fun setPauseRange(ctx: Context, min: Int, max: Int) = update(ctx) {
        putInt(K_MIN_PAUSE, min.coerceAtLeast(1))
        putInt(K_MAX_PAUSE, max.coerceAtLeast(1))
    }

    fun setDirection(ctx: Context, d: SwipeDirection) = update(ctx) { putString(K_DIRECTION, d.id) }

    fun setAutoplay(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_AUTOPLAY, on) }

    fun setKeywords(ctx: Context, raw: String) = update(ctx) { putString(K_KEYWORDS, raw) }

    fun setKeywordIgnoreCase(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_KEYWORD_IGNORE_CASE, on) }

    fun setKeywordIntervalSec(ctx: Context, v: Int) = update(ctx) { putInt(K_KEYWORD_INTERVAL, v) }

    fun setKeywordCooldownSec(ctx: Context, v: Int) = update(ctx) { putInt(K_KEYWORD_COOLDOWN, v) }

    fun setKeywordMaxTriggers(ctx: Context, v: Int) = update(ctx) { putInt(K_KEYWORD_MAX_TRIGGERS, v) }

    fun setSkipKeywords(ctx: Context, raw: String) = update(ctx) { putString(K_SKIP_KEYWORDS, raw) }

    fun setAdMarkers(ctx: Context, raw: String) = update(ctx) { putString(K_AD_MARKERS, raw) }

    fun setAdStrict(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_AD_STRICT, on) }

    fun setAutoTap(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_AUTO_TAP, on) }

    fun setAppFilterEnabled(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_APP_FILTER_ENABLED, on) }

    fun setAppWhitelist(ctx: Context, pkgs: Collection<String>) = update(ctx) {
        putString(
            K_APP_WHITELIST,
            pkgs.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().joinToString(","),
        )
    }

    fun setFloatingDesired(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_FLOATING_DESIRED, on) }

    fun setAutomationPaused(ctx: Context, paused: Boolean) = update(ctx) { putBoolean(K_AUTOMATION_PAUSED, paused) }

    fun setStatusNotification(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_STATUS_NOTIFICATION, on) }

    fun setTermsAccepted(ctx: Context, on: Boolean) = update(ctx) { putBoolean(K_TERMS_ACCEPTED, on) }

    fun setMacroLastLoop(ctx: Context, v: Int) = update(ctx) { putInt(K_MACRO_LAST_LOOP, v.coerceIn(1, 99)) }

    fun addStats(ctx: Context, swipes: Int = 0, keywords: Int = 0, skips: Int = 0, distance: Int = 0) {
        if (swipes == 0 && keywords == 0 && skips == 0 && distance == 0) return
        val p = sp(ctx)
        // 统计是高频写入（每次滑动都会加），刻意不触发配置热重载
        p.edit()
            .putInt(K_STATS_SWIPES, p.getInt(K_STATS_SWIPES, 0) + swipes)
            .putInt(K_STATS_KEYWORDS, p.getInt(K_STATS_KEYWORDS, 0) + keywords)
            .putInt(K_STATS_SKIPS, p.getInt(K_STATS_SKIPS, 0) + skips)
            .putInt(K_STATS_DISTANCE, p.getInt(K_STATS_DISTANCE, 0) + distance)
            .apply()
    }

    fun resetStats(ctx: Context) = update(ctx) {
        putInt(K_STATS_SWIPES, 0); putInt(K_STATS_KEYWORDS, 0)
        putInt(K_STATS_SKIPS, 0); putInt(K_STATS_DISTANCE, 0)
    }

    // ------------------------------------------------------------------ 宏

    /**
     * 只认类型为 String 的值。
     * 旧版本曾把 `macro_last_loop`（Int）放在同一前缀下，仅改常量无法清掉已落盘的旧键，
     * 这里按类型过滤，保证任何历史数据都不会抛 ClassCastException。
     */
    fun macroKeys(ctx: Context): List<String> =
        sp(ctx).all.entries
            .filter { it.key.startsWith(K_MACRO_PREFIX) && it.value is String }
            .map { it.key }

    fun macroNames(ctx: Context): List<String> =
        macroKeys(ctx).map { it.removePrefix(K_MACRO_PREFIX) }.sorted()

    fun saveMacro(ctx: Context, macro: Macro) = update(ctx) {
        putString(K_MACRO_PREFIX + macro.name, macro.toJson())
    }

    fun loadMacro(ctx: Context, name: String): Macro? =
        sp(ctx).getString(K_MACRO_PREFIX + name, null)?.let { Macro.fromJson(it) }

    fun deleteMacro(ctx: Context, name: String) = update(ctx) { remove(K_MACRO_PREFIX + name) }

    /** 清掉旧版本误塞进宏命名空间、类型不是 String 的键（如旧的 macro_last_loop） */
    fun dropLegacyMacroEntries(ctx: Context) {
        val bad = sp(ctx).all.entries
            .filter { it.key.startsWith(K_MACRO_PREFIX) && it.value !is String }
            .map { it.key }
        if (bad.isEmpty()) return
        update(ctx) { bad.forEach { remove(it) } }
    }

    /**
     * 老版本升级到本版本时的一次性迁移：
     * 旧版本默认是「固定时间」，会按秒数无条件滑动；如果用户没主动选过别的模式
     * （落盘仍是 FIXED），这里直接切到「广告后」，避免升级后依旧"没广告也乱滑"。
     * 只做一次，之后用户在界面上怎么选都以用户为准。
     */
    fun migrateToAdEndOnce(ctx: Context) {
        val p = sp(ctx)
        if (p.getBoolean(K_AD_END_MIGRATED, false)) return
        val stored = if (p.contains(K_PAUSE_MODE)) {
            p.getInt(K_PAUSE_MODE, DEF_PAUSE_MODE)
        } else {
            DEF_PAUSE_MODE
        }
        val editor = p.edit().putBoolean(K_AD_END_MIGRATED, true)
        if (stored == PauseMode.FIXED.ordinal) {
            editor.putInt(K_PAUSE_MODE, PauseMode.AD_END.ordinal)
        }
        editor.apply()
        notifyChanged()
    }

    /** 重名时自动加后缀，不覆盖已有录制 */
    fun uniqueMacroName(ctx: Context, name: String): String {
        val base = name.trim().ifEmpty { "未命名" }
        if (!sp(ctx).contains(K_MACRO_PREFIX + base)) return base
        var i = 2
        while (sp(ctx).contains(K_MACRO_PREFIX + "$base($i)")) i++
        return "$base($i)"
    }

    // ------------------------------------------------------------------ 工具

    /** 支持中文逗号、英文逗号、顿号、换行、分号分隔 */
    fun splitKeywords(raw: String): List<String> =
        raw.split('，', ',', '、', '；', ';', '\n', '\r', '|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
}

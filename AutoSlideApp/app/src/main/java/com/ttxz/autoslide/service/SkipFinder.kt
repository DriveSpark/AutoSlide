package com.ttxz.autoslide.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.ttxz.autoslide.core.Gestures
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.core.SkipScanResult
import com.ttxz.autoslide.core.bounds
import com.ttxz.autoslide.core.nodeDesc
import com.ttxz.autoslide.core.nodeText
import com.ttxz.autoslide.core.screenHeightPx
import com.ttxz.autoslide.core.screenWidthPx

/**
 * "跳过广告"的节点树探测器。
 *
 * 优先在无障碍节点树里找目标按钮（零截图开销、毫秒级），匹配规则如下：
 *  1. text 命中：文字包含关键词、长度 < 10、且控件尺寸 ≤ 500×300 px（排除整屏容器）
 *  2. desc 命中：contentDescription 包含关键词、长度 < 10
 *  3. viewId 命中：viewId 以 tt_splash_skip_btn 结尾或包含 skip（仅在关键词含"跳过/关闭"意图时生效）
 *  任何一条命中前，先过排除词表（搜索 / 设置 / 完成 / 下一步 …），避免误点界面按钮。
 */
class SkipFinder(private val service: AccessibilityService) {

    companion object {
        private const val TAG = "AutoSlideSkip"

        /** 单次扫描最多访问的节点数，防止在超长列表里卡住 */
        const val SCAN_LIMIT = 2000

        const val TEXT_MAX_LENGTH = 10
        const val BUTTON_MAX_WIDTH_PX = 500
        const val BUTTON_MAX_HEIGHT_PX = 300

        /** 命中即否决的词（出现在文字或描述里，一定不是广告跳过按钮） */
        val EXCLUDE_WORDS = listOf(
            "搜索", "历史记录", "在搜", "阅读并同意", "书签",
            "选好了", "设置", "完成", "下一步", "跳过片",
        )

        /** "跳过/关闭"意图的关键词特征，用于放开 viewId 匹配 */
        private val SKIP_INTENT_WORDS = listOf("跳过", "跳過", "skip", "关闭", "關閉", "关闭广告")

        /** 扫描时忽略的包名：自身悬浮窗与系统界面不参与文字匹配 */
        private val SCAN_SKIP_PACKAGES = setOf(
            "com.ttxz.autoslide",
            "com.android.systemui",
            "android",
        )
    }

    private val tmpRect = Rect()

    // ------------------------------------------------------------------ 扫描

    /** 收集所有可扫描的窗口根节点（活动窗口排最前） */
    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        try {
            val windows = service.windows
            if (windows != null) {
                for (w in windows) {
                    val r = w.root ?: continue
                    // 跳过自身悬浮窗 / 系统界面：面板标题里就带“广告”等字样，
                    // 若参与扫描会被当成广告标记，导致“永远检测到广告、永不滑动”。
                    val pkg = try {
                        r.packageName?.toString()
                    } catch (t: Throwable) {
                        null
                    }
                    if (pkg != null && pkg in SCAN_SKIP_PACKAGES) continue
                    if (w.isActive) roots.add(0, r) else roots.add(r)
                }
            }
        } catch (t: Throwable) {
            Log.v(TAG, "读取 windows 失败: ${t.message}")
        }
        service.rootInActiveWindow?.let {
            val pkg = try {
                it.packageName?.toString()
            } catch (t: Throwable) {
                null
            }
            if (pkg == null || pkg !in SCAN_SKIP_PACKAGES) {
                if (!roots.contains(it)) roots.add(0, it)
            }
        }
        return roots
    }

    /**
     * 在节点树里找文字/描述命中的可见节点，返回归一化中心点（0~1）。
     * 供宏回放的"点击指定文字 / 等待文字"使用。
     */
    fun findTextCenters(texts: List<String>, ignoreCase: Boolean = true, limit: Int = 5): List<Pair<Float, Float>> {
        val wanted = texts.filter { it.isNotBlank() }
        if (wanted.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Float, Float>>(limit)
        val w = service.screenWidthPx.toFloat()
        val h = service.screenHeightPx.toFloat()
        for (root in collectRoots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < SCAN_LIMIT && out.size < limit) {
                val n = queue.removeFirst()
                visited++
                val t = n.nodeText()
                val d = n.nodeDesc()
                val hit = (t.isNotEmpty() && wanted.any { t.contains(it, ignoreCase) }) ||
                    (d.isNotEmpty() && wanted.any { d.contains(it, ignoreCase) })
                if (hit) {
                    val visible = try {
                        n.isVisibleToUser
                    } catch (e: Throwable) {
                        false
                    }
                    val r = n.bounds()
                    if (visible && r.width() > 0 && r.height() > 0) {
                        out.add((r.centerX().toFloat() / w) to (r.centerY().toFloat() / h))
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            if (out.size >= limit) break
        }
        return out
    }

    /**
     * 只读地列出可见节点的文字/描述与归一化中心点。
     * 供"广告是否在播放"一类的状态判断使用（不做点击，不匹配跳过关键词）。
     * @param within 只统计中心点落在该矩形（屏幕坐标）内的节点；小窗模式下传目标窗口 bounds，
     *               避免把身后桌面/其它窗口的文字混进广告判断和页面指纹。
     */
    fun visibleTextItems(limit: Int = 600, within: Rect? = null): List<TextHit> {
        val out = ArrayList<TextHit>(minOf(limit, 64))
        val w = service.screenWidthPx.toFloat().coerceAtLeast(1f)
        val h = service.screenHeightPx.toFloat().coerceAtLeast(1f)
        val seen = HashSet<String>()
        for (root in collectRoots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < SCAN_LIMIT && out.size < limit) {
                val n = queue.removeFirst()
                visited++
                val visible = try {
                    n.isVisibleToUser
                } catch (t: Throwable) {
                    false
                }
                if (visible) {
                    val r = n.bounds()
                    val inTarget = r.width() > 0 && r.height() > 0 &&
                        (within == null || within.contains(r.centerX(), r.centerY()))
                    if (inTarget) {
                        val cx = r.centerX().toFloat()
                        val cy = r.centerY().toFloat()
                        for (raw in arrayOf(n.nodeText(), n.nodeDesc())) {
                            val t = raw.trim()
                            if (t.isEmpty() || !seen.add(t)) continue
                            out.add(TextHit(t, cx / w, cy / h, cx, cy))
                            if (out.size >= limit) break
                        }
                    }
                }
                val count = n.childCount
                for (i in 0 until count) {
                    val c = try {
                        n.getChild(i)
                    } catch (t: Throwable) {
                        null
                    } ?: continue
                    queue.add(c)
                }
            }
            if (out.size >= limit) break
        }
        return out
    }

    data class TextHit(
        val text: String,
        val xNorm: Float,
        val yNorm: Float,
        /** 节点中心点的屏幕像素坐标（小窗模式按目标窗口重新归一化 / 贴底滑动定位用） */
        val centerXPx: Float = 0f,
        val centerYPx: Float = 0f,
    )

    /**
     * 扫描活动窗口 + 其它交互窗口。
     * @param within 非空时只接受中心点落在该矩形（屏幕坐标，通常是目标播放窗口）内的命中；
     *               小窗 / 分屏时避免点到身后桌面或另一个应用的「跳过」按钮。
     */
    fun scanAllWindows(requireVisible: Boolean, within: Rect? = null): SkipScanResult {
        val roots = collectRoots()

        var invisibleCandidates = 0
        var invisibleKind: String? = null
        var visited = 0

        for (root in roots) {
            val result = scanNode(root, requireVisible, SCAN_LIMIT - visited, within)
            visited += result.first
            if (result.second != null) {
                return SkipScanResult(result.second, result.third, invisibleCandidates + result.fourth, invisibleKind ?: result.fifth)
            }
            invisibleCandidates += result.fourth
            invisibleKind = invisibleKind ?: result.fifth
            if (visited >= SCAN_LIMIT) break
        }
        return SkipScanResult(null, null, invisibleCandidates, invisibleKind)
    }

    /** 返回 (访问节点数, 命中节点, 命中方式, 不可见候选数, 不可见命中方式) */
    private fun scanNode(
        root: AccessibilityNodeInfo,
        requireVisible: Boolean,
        limit: Int,
        within: Rect? = null,
    ): Quint {
        if (limit <= 0) return Quint(0, null, null, 0, null)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var invisible = 0
        var invisibleKind: String? = null

        while (queue.isNotEmpty() && visited < limit) {
            val node = queue.removeFirst()
            visited++
            val kind = matchKind(node)
            if (kind != null) {
                val visible = !requireVisible || try {
                    node.isVisibleToUser
                } catch (t: Throwable) {
                    false
                }
                val inTarget = if (within == null) {
                    true
                } else {
                    val r = node.bounds()
                    r.width() > 0 && r.height() > 0 && within.contains(r.centerX(), r.centerY())
                }
                if (visible && inTarget) {
                    Log.i(TAG, "命中跳过按钮 kind=$kind id=${node.viewIdResourceName} text=${node.nodeText()}")
                    return Quint(visited, node, kind, invisible, invisibleKind)
                }
                if (!visible) {
                    invisible++
                    invisibleKind = invisibleKind ?: kind
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                val c = try {
                    node.getChild(i)
                } catch (t: Throwable) {
                    null
                } ?: continue
                queue.add(c)
            }
        }
        return Quint(visited, null, null, invisible, invisibleKind)
    }

    private data class Quint(
        val first: Int,
        val second: AccessibilityNodeInfo?,
        val third: String?,
        val fourth: Int,
        val fifth: String?,
    )

    // ------------------------------------------------------------------ 匹配

    /** 命中返回 "text" / "desc" / "viewId"，否则 null */
    fun matchKind(node: AccessibilityNodeInfo): String? {
        val text = node.nodeText()
        val desc = node.nodeDesc()
        if (text.isEmpty() && desc.isEmpty() && node.viewIdResourceName.isNullOrEmpty()) return null

        // 排除词否决
        for (w in EXCLUDE_WORDS) {
            if (text.contains(w) || desc.contains(w)) return null
        }

        val ctx = service.applicationContext
        val keywords = Prefs.skipKeywords(ctx)
        val ignoreCase = Prefs.keywordIgnoreCase(ctx)

        // 1. 文字命中
        if (text.isNotEmpty() && text.length < TEXT_MAX_LENGTH &&
            matchAny(keywords, text, ignoreCase) && isSkipButtonSize(node)
        ) {
            return "text"
        }

        // 2. 描述命中
        if (desc.isNotEmpty() && desc.length < TEXT_MAX_LENGTH && matchAny(keywords, desc, ignoreCase)) {
            return "desc"
        }

        // 3. viewId 命中（抖音开屏广告的 tt_splash_skip_btn 之类）
        val vid = node.viewIdResourceName
        if (!vid.isNullOrEmpty() && hasSkipIntent(keywords)) {
            val lower = vid.lowercase()
            if (lower.endsWith("tt_splash_skip_btn") || lower.contains("skip")) return "viewId"
        }
        return null
    }

    private fun matchAny(keywords: List<String>, value: String, ignoreCase: Boolean): Boolean =
        keywords.any { it.isNotBlank() && value.contains(it, ignoreCase) }

    private fun hasSkipIntent(keywords: List<String>): Boolean =
        keywords.any { k ->
            SKIP_INTENT_WORDS.any { it.equals(k, ignoreCase = true) || k.contains(it, ignoreCase = true) }
        }

    private fun isSkipButtonSize(node: AccessibilityNodeInfo): Boolean {
        node.getBoundsInScreen(tmpRect)
        val w = tmpRect.width()
        val h = tmpRect.height()
        if (w <= 0 || h <= 0) return false
        return w <= BUTTON_MAX_WIDTH_PX && h <= BUTTON_MAX_HEIGHT_PX
    }

    // ------------------------------------------------------------------ 点击

    /** 依次尝试：自身可点 → 可点祖先 → 按 bounds 坐标补一次点击 */
    fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 8) {
            if (n.isClickable && n.isEnabled) {
                val ok = try {
                    n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (t: Throwable) {
                    false
                }
                if (ok) {
                    Log.i(TAG, "点击成功（节点）depth=$depth")
                    return true
                }
            }
            n = n.parent
            depth++
        }
        val r = node.bounds()
        if (r.width() <= 0 || r.height() <= 0) return false
        val ok = tap(r.centerX().toFloat(), r.centerY().toFloat())
        Log.i(TAG, "点击回退到坐标 ${r.centerX()},${r.centerY()} ok=$ok")
        return ok
    }

    fun tap(x: Float, y: Float): Boolean = Gestures.tap(service, x, y)
}

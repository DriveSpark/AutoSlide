package com.ttxz.autoslide.core

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/** 停顿模式（对应滑动设置卡片上的按钮） */
enum class PauseMode {
    KEYWORD, // 识别到关键词才滑一次
    NONE,    // 连续滑，间隔极短
    FIXED,   // 固定停顿 N 秒
    RANDOM,  // 区间内随机停顿
    AD_END;  // 只在广告播放结束（广告标记消失）时滑一次，其余时间等待

    companion object {
        fun of(v: Int): PauseMode = entries.getOrElse(v) { FIXED }
    }
}

/** 滑动方向：命名 = 手指移动方向 */
enum class SwipeDirection(val id: String) {
    UP("up"), DOWN("down"), LEFT("left"), RIGHT("right");

    companion object {
        fun of(id: String?): SwipeDirection =
            entries.firstOrNull { it.id == id } ?: UP
    }
}

/** 归一化起止坐标（0~1） */
data class SlideCoords(val startX: Float, val startY: Float, val endX: Float, val endY: Float)

/** OCR 识别出的一行文字及其屏幕包围盒（像素） */
data class OcrLine(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    fun contains(x: Int, y: Int): Boolean = x >= left && x <= right && y >= top && y <= bottom
}

/** 一次截屏 + OCR 的结果快照（带时间戳，可设 TTL） */
data class OcrSnapshot(
    val capturedAtMs: Long,
    val width: Float,
    val height: Float,
    val lines: List<OcrLine>,
) {
    val fullText: String = lines.joinToString("\n") { it.text }

    /** 找到与目标文字匹配的第一行的归一化中心点 */
    fun findPosition(target: String): Pair<Float, Float>? {
        val key = normalize(target)
        if (key.isEmpty()) return null
        val w = if (width < 1f) 1f else width
        val h = if (height < 1f) 1f else height
        val line = lines.firstOrNull { normalize(it.text).contains(key) } ?: return null
        return (line.centerX / w).coerceIn(0f, 1f) to (line.centerY / h).coerceIn(0f, 1f)
    }

    /** 命中关键词的所有行（归一化中心点，0~1） */
    fun hits(keywords: List<String>): List<Pair<Float, Float>> {
        val w = if (width < 1f) 1f else width
        val h = if (height < 1f) 1f else height
        return lines.mapNotNull { line ->
            val t = normalize(line.text)
            if (t.isNotEmpty() && keywords.any { it.isNotBlank() && t.contains(normalize(it)) }) {
                (line.centerX / w).coerceIn(0f, 1f) to (line.centerY / h).coerceIn(0f, 1f)
            } else null
        }
    }

    /**
     * 命中关键词的行在**屏幕坐标系**里的中心点，可限定在目标窗口内并排除自身悬浮窗。
     * 小窗 / 分屏时若直接用全屏坐标点击，会点到身后桌面或其它应用的「跳过」字样。
     */
    fun hitsOnScreen(
        keywords: List<String>,
        scaleX: Float,
        scaleY: Float,
        within: Rect? = null,
        exclude: Rect? = null,
    ): List<Pair<Float, Float>> {
        val w = if (width < 1f) 1f else width
        val h = if (height < 1f) 1f else height
        return lines.mapNotNull { line ->
            val t = normalize(line.text)
            if (t.isEmpty() || keywords.none { it.isNotBlank() && t.contains(normalize(it)) }) {
                return@mapNotNull null
            }
            val x = line.centerX / w * scaleX
            val y = line.centerY / h * scaleY
            if (within != null && !within.contains(x.toInt(), y.toInt())) return@mapNotNull null
            if (exclude != null && x >= exclude.left && x <= exclude.right &&
                y >= exclude.top && y <= exclude.bottom
            ) {
                return@mapNotNull null
            }
            x to y
        }
    }

    companion object {
        /** 去掉所有空白与标点，转小写 —— 让"跳过 广告"、"跳過廣告" 也能匹配 */
        fun normalize(s: String): String {
            val sb = StringBuilder(s.length)
            for (c in s) {
                if (!c.isWhitespace() && !isPunct(c)) sb.append(c.lowercaseChar())
            }
            return sb.toString()
        }

        private fun isPunct(c: Char): Boolean {
            if (c.code < 0x80) return !c.isLetterOrDigit()
            return when (c) {
                '，', '。', '、', '；', '：', '？', '！', '（', '）', '【', '】', '《', '》',
                '“', '”', '‘', '’', '·', '～', '—', '｜', '　', '×', '✕',
                -> true
                else -> false
            }
        }
    }
}

/** 节点树扫描结果 */
data class SkipScanResult(
    val node: AccessibilityNodeInfo?,
    val matchKind: String?,
    val invisibleCandidates: Int,
    val invisibleKind: String?,
)

/** 屏幕平均亮度采样结果（用于判断黑屏 / 息屏） */
data class BrightnessInfo(val value: Float, val bitmap: Bitmap?)

/** 宏的单个动作类型 */
enum class MacroAction {
    TAP, LONG_PRESS, SWIPE, BACK, WAIT_FOR, FIND_AND_TAP;

    companion object {
        fun of(name: String?): MacroAction = entries.firstOrNull { it.name == name } ?: TAP
    }
}

/** 宏的单个步骤（坐标全部归一化到 0~1，跨分辨率可用） */
data class MacroStep(
    val action: MacroAction = MacroAction.TAP,
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val endX: Float = 0.5f,
    val endY: Float = 0.5f,
    val duration: Long = 300L,
    val delayMs: Long = 150L,
    /** SWIPE 的完整轨迹点（归一化） */
    val points: List<FloatArray> = emptyList(),
    /** WAIT_FOR / FIND_AND_TAP 的目标文字，多个用逗号分隔 */
    val waitText: String = "",
    /** true = 等文字消失；false = 等文字出现 */
    val waitDisappear: Boolean = false,
    val waitTimeoutMs: Long = 30_000L,
    val waitContinueOnTimeout: Boolean = true,
    /** 回放时优先按控件定位 */
    val targetId: String = "",
    val targetText: String = "",
    /** 第一步仅首轮执行（用于点桌面图标启动 App） */
    val launchOnce: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("action", action.name)
        put("x", x.toDouble()); put("y", y.toDouble())
        put("endX", endX.toDouble()); put("endY", endY.toDouble())
        put("duration", duration); put("delayMs", delayMs)
        if (points.isNotEmpty()) {
            put("points", JSONArray().apply {
                points.forEach { p -> put(JSONArray().apply { put(p[0].toDouble()); put(p[1].toDouble()) }) }
            })
        }
        put("waitText", waitText)
        put("waitDisappear", waitDisappear)
        put("waitTimeoutMs", waitTimeoutMs)
        put("waitContinueOnTimeout", waitContinueOnTimeout)
        put("targetId", targetId)
        put("targetText", targetText)
        put("launchOnce", launchOnce)
    }

    companion object {
        fun fromJson(o: JSONObject): MacroStep {
            val pts = ArrayList<FloatArray>()
            o.optJSONArray("points")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONArray(i) ?: continue
                    pts.add(floatArrayOf(p.optDouble(0).toFloat(), p.optDouble(1).toFloat()))
                }
            }
            return MacroStep(
                action = MacroAction.of(o.optString("action")),
                x = o.optDouble("x", 0.5).toFloat(),
                y = o.optDouble("y", 0.5).toFloat(),
                endX = o.optDouble("endX", 0.5).toFloat(),
                endY = o.optDouble("endY", 0.5).toFloat(),
                duration = o.optLong("duration", 300L),
                delayMs = o.optLong("delayMs", 150L),
                points = pts,
                waitText = o.optString("waitText"),
                waitDisappear = o.optBoolean("waitDisappear", false),
                waitTimeoutMs = o.optLong("waitTimeoutMs", 30_000L),
                waitContinueOnTimeout = o.optBoolean("waitContinueOnTimeout", true),
                targetId = o.optString("targetId"),
                targetText = o.optString("targetText"),
                launchOnce = o.optBoolean("launchOnce", false),
            )
        }
    }
}

/** 一条录制（宏） */
data class Macro(val name: String, val steps: MutableList<MacroStep> = mutableListOf()) {
    fun toJson(): String = JSONObject().apply {
        put("name", name)
        put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
    }.toString()

    companion object {
        fun fromJson(raw: String): Macro? = try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("steps") ?: JSONArray()
            val steps = ArrayList<MacroStep>()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { steps.add(MacroStep.fromJson(it)) }
            Macro(o.optString("name"), steps)
        } catch (t: Throwable) {
            null
        }
    }
}

/** 节点树里定位到的控件信息 */
data class NodeInfo(val info: AccessibilityNodeInfo, val id: String, val text: String, val bounds: Rect)

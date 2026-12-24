package com.ttxz.autoslide.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 手势工厂：所有点击 / 滑动都走 dispatchGesture（无障碍的标准通道）。
 * 轨迹用二次贝塞尔 + 抖动，避免"机器直线滑"的特征。
 */
object Gestures {

    private const val TAG = "AutoSlideGesture"
    const val TAP_DURATION_MS = 60L

    fun buildStrokePath(points: List<Pair<Float, Float>>): Path? {
        if (points.isEmpty()) return null
        val p = Path()
        val first = points.first()
        p.moveTo(first.first, first.second)
        if (points.size == 1) {
            p.lineTo(first.first + 1f, first.second + 1f)
            return p
        }
        if (points.size == 2) {
            p.lineTo(points[1].first, points[1].second)
            return p
        }
        // 以采样点为锚，用中点做二次贝塞尔，让轨迹更顺滑（接近真人手指）
        var prev = first
        var i = 1
        while (i < points.size - 1) {
            val cur = points[i]
            val midX = (cur.first + points[i + 1].first) / 2f
            val midY = (cur.second + points[i + 1].second) / 2f
            p.quadTo(cur.first, cur.second, midX, midY)
            prev = cur
            i++
        }
        val last = points.last()
        p.lineTo(last.first, last.second)
        Log.v(TAG, "path points=${points.size} last=${last.first},${last.second} prev=${prev.first}")
        return p
    }

    fun buildGesture(
        points: List<Pair<Float, Float>>,
        durationMs: Long,
        startTimeMs: Long = 0L,
    ): GestureDescription? {
        val path = buildStrokePath(points) ?: return null
        val stroke = GestureDescription.StrokeDescription(path, startTimeMs, durationMs.coerceAtLeast(1L))
        return GestureDescription.Builder().addStroke(stroke).build()
    }

    fun tap(service: AccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 0.5f, y + 0.5f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return try {
            service.dispatchGesture(gesture, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "tap 失败: ${t.message}")
            false
        }
    }

    fun dispatch(service: AccessibilityService, gesture: GestureDescription?): Boolean =
        dispatch(service, gesture, null)

    /**
     * 派发手势，并把系统的 [GestureResultCallback] 透出来。
     *
     * `onCompleted` 只表示系统把 Stroke 执行完了，并不代表目标应用消费了它；
     * 真正可作为「手势没能送达」硬证据的是 `onCancelled`：系统主动取消/拒绝了这次手势
     * （被更高优先级窗口打断、窗口消失、无障碍通道异常等）。
     */
    fun dispatch(
        service: AccessibilityService,
        gesture: GestureDescription?,
        onCancelled: (() -> Unit)?,
    ): Boolean {
        if (gesture == null) return false
        val callback = if (onCancelled == null) null else object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = Unit
            override fun onCancelled(gestureDescription: GestureDescription?) {
                try {
                    onCancelled()
                } catch (t: Throwable) {
                    Log.w(TAG, "手势取消回调异常: ${t.message}")
                }
            }
        }
        return try {
            service.dispatchGesture(
                gesture,
                callback,
                if (callback == null) null else Handler(Looper.getMainLooper()),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGesture 失败: ${t.message}")
            false
        }
    }

    /**
     * 速度曲线：speed 1~100 → 时长 2900ms ~ 100ms。
     * durationMs = 3000 - (ln(speed/100*0.7 + 1) / ln(1.7)) * 2900
     */
    fun durationForSpeed(speed: Int): Long {
        val s = speed.coerceIn(1, 100) / 100.0
        val ratio = Math.log(s * SPEED_CURVE_FACTOR + 1.0) / Math.log(1.7)
        val d = MAX_GESTURE_DURATION_MS - ratio * (MAX_GESTURE_DURATION_MS - MIN_GESTURE_DURATION_MS)
        return d.toLong().coerceIn(MIN_GESTURE_DURATION_MS, MAX_GESTURE_DURATION_MS)
    }

    const val SPEED_CURVE_FACTOR = 0.7
    const val MAX_GESTURE_DURATION_MS = 3000L
    const val MIN_GESTURE_DURATION_MS = 100L
}

package com.ttxz.autoslide.macro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.Gestures
import com.ttxz.autoslide.core.Macro
import com.ttxz.autoslide.core.MacroAction
import com.ttxz.autoslide.core.MacroStep
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.core.density
import com.ttxz.autoslide.core.dp
import com.ttxz.autoslide.core.nowMs
import com.ttxz.autoslide.core.screenHeightPx
import com.ttxz.autoslide.core.screenWidthPx
import com.ttxz.autoslide.service.SlideAccessibilityService
import kotlin.math.abs
import kotlin.math.hypot

private const val TAG = "AutoSlideRecord"

/**
 * 录制器：铺一层全屏可触摸的透明悬浮层，接住用户的手指动作；
 * 记录完一个动作后把图层临时切成"触摸穿透"，用 dispatchGesture 把这次动作转发给下层 App，
 * 所以录制过程中操作是实时生效的（所见即所得）。
 *
 * 注意：如果图层保持可触摸，dispatchGesture 注入的手势会被我们自己接住 → 死循环。
 * 因此转发前必须先置 FLAG_NOT_TOUCHABLE，回放完再恢复。
 */
class MacroRecorder(
    private val service: SlideAccessibilityService,
    private val name: String,
) {

    private val steps = ArrayList<MacroStep>()
    private var overlay: RecordOverlayView? = null

    /** 结束回调，参数为保存好的宏（取消或空录制时为 null） */
    var onFinished: ((Macro?) -> Unit)? = null

    val isActive: Boolean get() = overlay != null

    private val density get() = service.density

    fun start() {
        if (overlay != null) return
        val view = RecordOverlayView(
            ctx = service,
            title = service.getString(R.string.record_instruction_format, name),
            onGesture = { downX, downY, upX, upY, duration, points, gapMs ->
                recordAndForward(downX, downY, upX, upY, duration, points, gapMs)
            },
            onSave = { finish(true) },
            onCancel = { finish(false) },
        )
        val params = Overlays.fullScreenTouchable(service)
        val ok = Overlays.add(service, view, params)
        if (!ok) {
            onFinished?.invoke(null)
            return
        }
        overlay = view
        service.stopSlide(reason = "开始录制宏")
    }

    /** 保存 / 取消 */
    fun finish(save: Boolean) {
        val view = overlay ?: return
        overlay = null
        Overlays.remove(service, view)
        val macro = if (save && steps.isNotEmpty()) {
            Macro(name, ArrayList(steps)).also { Prefs.saveMacro(service, it) }
        } else null
        onFinished?.invoke(macro)
    }

    // ------------------------------------------------------------------ 记录 + 转发

    private fun recordAndForward(
        downX: Float,
        downY: Float,
        upX: Float,
        upY: Float,
        durationMs: Long,
        points: List<FloatArray>,
        gapMs: Long,
    ) {
        val w = service.screenWidthPx.toFloat()
        val h = service.screenHeightPx.toFloat()
        val distance = pathLength(points)
        val isLongPress = distance < service.dp(12f) && durationMs >= 450L

        // 步骤间隔按"上一个动作结束 → 下一个动作按下"的真实停顿记录，
        // 回放节奏才和手动操作一致（超过 5s 按 5s 算，避免录制时发呆导致回放长时间空等）
        val stepGap = gapMs.coerceIn(0L, 5_000L)

        val normalized = ArrayList<FloatArray>(points.size)
        for (p in points) {
            normalized.add(floatArrayOf((p[0] / w).coerceIn(0f, 1f), (p[1] / h).coerceIn(0f, 1f)))
        }

        val step = when {
            isLongPress -> MacroStep(
                action = MacroAction.LONG_PRESS,
                x = (downX / w).coerceIn(0f, 1f),
                y = (downY / h).coerceIn(0f, 1f),
                endX = (upX / w).coerceIn(0f, 1f),
                endY = (upY / h).coerceIn(0f, 1f),
                duration = durationMs,
                delayMs = stepGap,
            )

            distance < service.dp(12f) -> MacroStep(
                action = MacroAction.TAP,
                x = (downX / w).coerceIn(0f, 1f),
                y = (downY / h).coerceIn(0f, 1f),
                endX = (upX / w).coerceIn(0f, 1f),
                endY = (upY / h).coerceIn(0f, 1f),
                duration = durationMs.coerceAtLeast(60L),
                delayMs = stepGap,
            )

            else -> MacroStep(
                action = MacroAction.SWIPE,
                x = (downX / w).coerceIn(0f, 1f),
                y = (downY / h).coerceIn(0f, 1f),
                endX = (upX / w).coerceIn(0f, 1f),
                endY = (upY / h).coerceIn(0f, 1f),
                duration = durationMs.coerceAtLeast(120L),
                delayMs = stepGap,
                points = normalized,
            )
        }
        steps.add(step)
        overlay?.setStepCount(steps.size)

        // 转发给下层 App（先让图层"触摸穿透"，避免自己接住自己的注入手势）
        val gesture = Gestures.buildGesture(
            points.map { it[0] to it[1] },
            durationMs.coerceAtLeast(60L),
        )
        overlay?.forwardGesture(gesture)
    }

    private fun pathLength(points: List<FloatArray>): Float {
        var d = 0f
        for (i in 1 until points.size) {
            d += hypot(points[i][0] - points[i - 1][0], points[i][1] - points[i - 1][1])
        }
        return d
    }
}

/**
 * 录制提示层：顶部一条提示 + 保存/取消按钮，其余区域捕获并上报手指动作。
 */
@SuppressLint("ViewConstructor")
class RecordOverlayView(
    private val ctx: SlideAccessibilityService,
    title: String,
    private val onGesture: (Float, Float, Float, Float, Long, List<FloatArray>, Long) -> Unit,
    private val onSave: () -> Unit,
    private val onCancel: () -> Unit,
) : FrameLayout(ctx) {

    private val statusText: TextView
    private val points = ArrayList<FloatArray>()
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var lastUpAt = 0L
    private var gapMs = 150L
    private var lastKeptX = 0f
    private var lastKeptY = 0f
    private var forwarding = false

    private val keepDistancePx = ctx.dp(4f)

    init {
        setBackgroundColor(Color.argb(20, 255, 64, 64))
        statusText = TextView(ctx).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(12f).toInt(), ctx.dp(8f).toInt(), ctx.dp(8f).toInt(), ctx.dp(8f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = ctx.dp(12f)
                setColor(Color.argb(230, 28, 28, 34))
            }
            // 吃掉落在提示条上的触摸，避免被当成录制动作
            setOnClickListener { }
        }
        bar.addView(statusText)
        val cancelBtn = Button(ctx).apply {
            text = ctx.getString(R.string.cancel)
            setOnClickListener { onCancel() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = ctx.dp(6f).toInt() }
        }
        bar.addView(cancelBtn)
        val saveBtn = Button(ctx).apply {
            text = ctx.getString(R.string.record_save)
            setOnClickListener { onSave() }
        }
        bar.addView(saveBtn)

        addView(
            bar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                topMargin = Overlays.statusBarHeight(ctx) + ctx.dp(8f).toInt()
                marginStart = ctx.dp(10f).toInt()
                marginEnd = ctx.dp(10f).toInt()
            },
        )

        // 仅用于排查"保存/取消按钮点不到"的定位问题
        bar.post {
            val c = IntArray(2)
            val s = IntArray(2)
            cancelBtn.getLocationOnScreen(c)
            saveBtn.getLocationOnScreen(s)
            android.util.Log.d(
                TAG,
                "录制提示条 bar=${bar.width}x${bar.height} 取消=[${c[0]},${c[1]}+${cancelBtn.width}x${cancelBtn.height}] " +
                    "保存=[${s[0]},${s[1]}+${saveBtn.width}x${saveBtn.height}]",
            )
        }
    }

    fun setStepCount(count: Int) {
        statusText.post {
            statusText.text = ctx.getString(R.string.record_step_count, count)
        }
    }

    fun forwardGesture(gesture: android.accessibilityservice.GestureDescription?) {
        if (gesture == null) return
        forwarding = true
        val params = Overlays.fullScreenNotTouchable(ctx)
        Overlays.update(ctx, this, params)
        val ok = ctx.dispatchGesture(
            gesture,
            object : android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                    restoreTouchable()
                }

                override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                    restoreTouchable()
                }
            },
            null,
        )
        if (!ok) restoreTouchable()
    }

    private fun restoreTouchable() {
        forwarding = false
        postDelayed({
            if (isAttachedToWindow) Overlays.update(ctx, this, Overlays.fullScreenTouchable(ctx))
        }, 60)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 转发瞬间忽略残留事件
        if (forwarding) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                points.clear()
                downX = event.rawX
                downY = event.rawY
                downAt = SystemClock.elapsedRealtime()
                // 与上一个动作的间隔：第一个动作固定 150ms，之后按真实停顿记
                gapMs = if (lastUpAt == 0L) 150L else (downAt - lastUpAt).coerceIn(0L, 5_000L)
                lastKeptX = downX
                lastKeptY = downY
                points.add(floatArrayOf(downX, downY))
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val x = event.rawX
                val y = event.rawY
                if (hypot(x - lastKeptX, y - lastKeptY) >= keepDistancePx) {
                    points.add(floatArrayOf(x, y))
                    lastKeptX = x
                    lastKeptY = y
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val x = event.rawX
                val y = event.rawY
                val duration = nowMs() - downAt
                points.add(floatArrayOf(x, y))
                lastUpAt = SystemClock.elapsedRealtime()
                if (points.size >= 2 || abs(x - downX) > 1f || abs(y - downY) > 1f) {
                    onGesture(downX, downY, x, y, duration, ArrayList(points), gapMs)
                }
                points.clear()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                // 系统打断（例如切换窗口）不算一个动作，直接丢弃
                points.clear()
                return true
            }
        }
        return true
    }
}

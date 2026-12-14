package com.ttxz.autoslide.macro

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.Gestures
import com.ttxz.autoslide.core.Macro
import com.ttxz.autoslide.core.MacroAction
import com.ttxz.autoslide.core.MacroStep
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.core.dp
import com.ttxz.autoslide.core.nowMs
import com.ttxz.autoslide.core.screenHeightPx
import com.ttxz.autoslide.core.screenWidthPx
import com.ttxz.autoslide.service.SlideAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 回放器：按顺序派发录制的动作。
 * 支持 TAP / LONG_PRESS / SWIPE / BACK / WAIT_FOR（等待文字出现或消失）/ FIND_AND_TAP（点击指定文字）。
 */
class MacroPlayer(
    private val service: SlideAccessibilityService,
    private val macro: Macro,
    private val loops: Int,
    private val onDone: (String?) -> Unit,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var bar: View? = null
    private var statusText: TextView? = null
    private var job: Job? = null
    private var lastError: String? = null

    val isActive: Boolean get() = job?.isActive == true

    private val screenW: Float get() = service.screenWidthPx.toFloat()
    private val screenH: Float get() = service.screenHeightPx.toFloat()

    fun start() {
        if (job != null) return
        showBar()
        job = scope.launch { runMacro() }
    }

    fun stop(reason: String? = null) {
        if (reason != null) lastError = reason
        scope.cancel()
        job = null
        bar?.let { Overlays.remove(service, it) }
        bar = null
        onDone(lastError)
    }

    // ------------------------------------------------------------------ 主流程

    private suspend fun runMacro() {
        var aborted = false
        for (loop in 0 until loops) {
            if (aborted) break
            updateBar(
                service.getString(R.string.macro_loop_remaining, loops - loop),
                service.getString(R.string.playback_step, 0, macro.steps.size),
            )
            for ((index, step) in macro.steps.withIndex()) {
                if (Prefs.automationPaused(service)) {
                    // 「暂停所有自动化」会中断回放：如实告诉用户，而不是伪装成"回放结束"
                    finish(service.getString(R.string.playback_paused_abort))
                    return
                }
                if (step.launchOnce && loop > 0) continue
                updateBar(
                    service.getString(R.string.macro_loop_remaining, loops - loop),
                    service.getString(R.string.playback_step, index + 1, macro.steps.size),
                )
                val ok = executeStep(step)
                if (!ok) {
                    aborted = true
                    break
                }
                delay(step.delayMs)
            }
            if (!aborted && loop < loops - 1) delay(400)
        }
        finish(if (aborted) lastError else null)
    }

    private fun finish(message: String?) {
        val v = bar
        bar = null
        v?.let { Overlays.remove(service, it) }
        job = null
        scope.cancel()
        onDone(message)
    }

    private suspend fun executeStep(step: MacroStep): Boolean {
        return when (step.action) {
            MacroAction.TAP -> {
                dispatchAndWait(strokeAt(step.x * screenW, step.y * screenH, step.duration.coerceIn(60L, 200L)))
            }

            MacroAction.LONG_PRESS -> {
                dispatchAndWait(strokeAt(step.x * screenW, step.y * screenH, step.duration.coerceAtLeast(450L)))
            }

            MacroAction.SWIPE -> {
                val points = if (step.points.isNotEmpty()) {
                    step.points.map { it[0] * screenW to it[1] * screenH }
                } else {
                    listOf(step.x * screenW to step.y * screenH, step.endX * screenW to step.endY * screenH)
                }
                dispatchAndWait(Gestures.buildGesture(points, step.duration.coerceIn(120L, 3000L)))
            }

            MacroAction.BACK -> {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(300)
                true
            }

            MacroAction.WAIT_FOR -> {
                val texts = splitTexts(step.waitText)
                if (texts.isEmpty()) {
                    true
                } else {
                    val satisfied = waitForText(texts, step.waitDisappear, step.waitTimeoutMs)
                    if (!satisfied && !step.waitContinueOnTimeout) {
                        lastError = service.getString(R.string.wait_for_timeout, step.waitText)
                        false
                    } else {
                        true
                    }
                }
            }

            MacroAction.FIND_AND_TAP -> {
                val texts = splitTexts(step.targetText.ifBlank { step.waitText })
                if (texts.isEmpty()) {
                    true
                } else {
                    val timeout = step.waitTimeoutMs.coerceAtLeast(3000L)
                    val center = locateText(texts, timeout)
                    if (center == null) {
                        lastError = service.getString(R.string.tap_text_not_found, texts.first())
                        false
                    } else {
                        val ok = dispatchAndWait(strokeAt(center.first * screenW, center.second * screenH, 80L))
                        delay(300)
                        ok
                    }
                }
            }
        }
    }

    private fun strokeAt(x: Float, y: Float, durationMs: Long): GestureDescription? =
        Gestures.buildGesture(listOf(x to y), durationMs)

    /** 派发并等待手势真正完成（保证动作顺序），失败返回 false */
    private suspend fun dispatchAndWait(gesture: GestureDescription?): Boolean {
        if (gesture == null) return false
        return withTimeoutOrNull(6000L) {
            suspendCancellableCoroutine { cont ->
                val accepted = try {
                    service.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(g: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null,
                    )
                } catch (t: Throwable) {
                    false
                }
                if (!accepted && cont.isActive) cont.resume(false)
            }
        } ?: false
    }

    // ------------------------------------------------------------------ 找文字

    /** 节点树优先，OCR 兜底；返回归一化中心点 */
    private suspend fun locateText(texts: List<String>, timeoutMs: Long): Pair<Float, Float>? {
        val deadline = nowMs() + timeoutMs
        var lastOcrAt = 0L
        while (nowMs() < deadline) {
            val centers = service.skips.findTextCenters(texts, ignoreCase = true, limit = 1)
            if (centers.isNotEmpty()) return centers.first()

            if (nowMs() - lastOcrAt > 1200L) {
                lastOcrAt = nowMs()
                val snap = service.ocr.snapshot(maxAgeMs = 0L)
                val hits = snap?.hits(texts)
                if (!hits.isNullOrEmpty()) return hits.first()
            }
            delay(350)
        }
        return null
    }

    private suspend fun waitForText(texts: List<String>, disappear: Boolean, timeoutMs: Long): Boolean {
        val deadline = nowMs() + timeoutMs
        var lastOcrAt = 0L
        while (nowMs() < deadline) {
            var found = service.skips.findTextCenters(texts, ignoreCase = true, limit = 1).isNotEmpty()
            if (!found && nowMs() - lastOcrAt > 1200L) {
                lastOcrAt = nowMs()
                val snap = service.ocr.snapshot(maxAgeMs = 0L)
                found = !snap?.hits(texts).isNullOrEmpty()
            }
            val satisfied = if (disappear) !found else found
            if (satisfied) return true
            if (Prefs.automationPaused(service)) return true
            delay(400)
        }
        return false
    }

    private fun splitTexts(raw: String): List<String> =
        Prefs.splitKeywords(raw).ifEmpty { listOf(raw.trim()) }.filter { it.isNotBlank() }

    // ------------------------------------------------------------------ 状态条

    private fun showBar() {
        val ctx: Context = service
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(10f).toInt(), ctx.dp(6f).toInt(), ctx.dp(10f).toInt(), ctx.dp(6f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = ctx.dp(10f)
                setColor(Color.argb(210, 20, 20, 24))
            }
        }
        statusText = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            text = ctx.getString(R.string.macro_loop_remaining, loops)
        }
        box.addView(
            statusText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val params = Overlays.topBar(ctx, Overlays.statusBarHeight(ctx) + ctx.dp(6f).toInt()).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = ctx.dp(6f).toInt()
        }
        if (Overlays.add(ctx, box, params)) {
            bar = box
        } else {
            statusText = null
        }
    }

    private fun updateBar(remaining: String, progress: String) {
        statusText?.post {
            statusText?.text = "$remaining · $progress"
        }
    }
}

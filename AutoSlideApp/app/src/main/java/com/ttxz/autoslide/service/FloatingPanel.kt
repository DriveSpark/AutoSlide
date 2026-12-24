package com.ttxz.autoslide.service

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.FeatureFlags
import com.ttxz.autoslide.core.PauseMode
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.core.SwipeDirection
import com.ttxz.autoslide.core.dp
import com.ttxz.autoslide.core.nowMs
import com.ttxz.autoslide.core.screenHeightPx
import com.ttxz.autoslide.core.screenWidthPx
import com.ttxz.autoslide.macro.Overlays
import com.ttxz.autoslide.ui.MainActivity
import com.ttxz.autoslide.ui.OverlayDialogs
import com.ttxz.autoslide.ui.toastShort
import kotlin.math.abs

/**
 * 悬浮球 / 控制面板。
 *
 * 直接挂在无障碍服务上（不单独起一个 Service）——无障碍服务本身就是常驻的，
 * 而且它是本进程里唯一 100% 有权限做 overlay 的组件，省掉一层权限与保活问题。
 *
 * 交互：
 *  · 面板 4 个方向键 → 立刻按该方向开始滑动，并自动收成小球
 *  · 拖动手柄 / 小球 → 移动位置，松手自动吸边
 *  · 单击小球 → 展开面板；连点两下小球 → 停止滑动并展开面板
 *  · ❚❚ → 暂停/恢复所有自动功能；◎ → 重新定位窗口并恢复滑动；⚙ → 打开设置；✕ → 关闭悬浮球
 */
class FloatingPanel(private val service: SlideAccessibilityService) {

    private var root: View? = null
    private var panel: View? = null
    private var ball: TextView? = null
    private var title: TextView? = null
    private var btnPause: TextView? = null
    private var btnRelocate: TextView? = null
    private var btnRecord: TextView? = null
    private var btnPlay: TextView? = null
    private var btnRunToggle: TextView? = null
    private var tvPanelState: TextView? = null
    private var params: WindowManager.LayoutParams? = null

    private var lastBallTapAt = 0L

    val isShowing: Boolean get() = root != null

    /**
     * 悬浮窗当前在屏幕上的区域（收起/展开都算）。
     * 截图 OCR 时用来排除自身干扰：面板标题里带“广告”字样，不排除会永远判定为广告中。
     */
    fun frameInScreen(): android.graphics.Rect? {
        val v = root ?: return null
        if (v.width <= 0 || v.height <= 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    // ------------------------------------------------------------------ 显示 / 隐藏

    fun show(): Boolean {
        if (root != null) return true
        if (!Settings.canDrawOverlays(service)) return false

        val v = LayoutInflater.from(service).inflate(R.layout.floating_window, null)
        panel = v.findViewById(R.id.panel)
        ball = v.findViewById(R.id.ball)
        title = v.findViewById(R.id.panel_title)
        btnPause = v.findViewById(R.id.btn_pause)
        btnRelocate = v.findViewById(R.id.btn_relocate)
        btnRecord = v.findViewById(R.id.btn_record)
        btnPlay = v.findViewById(R.id.btn_play)
        btnRunToggle = v.findViewById(R.id.btn_run_toggle)
        tvPanelState = v.findViewById(R.id.tv_panel_state)

        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val sx = Prefs.floatingX(service)
            val sy = Prefs.floatingY(service)
            x = if (sx >= 0) sx else service.screenWidthPx - service.dp(210f).toInt()
            y = if (sy >= 0) sy else (service.screenHeightPx / 3)
        }
        params = p

        if (!Overlays.add(service, v, p)) {
            panel = null
            ball = null
            params = null
            return false
        }
        root = v
        bind(v)
        applyCollapsed(Prefs.floatingCollapsed(service))

        v.post {
            clamp(p)
            Overlays.update(service, v, p)
        }
        return true
    }

    fun hide() {
        val v = root ?: return
        root = null
        Overlays.remove(service, v)
        panel = null
        ball = null
        title = null
        btnPause = null
        btnRecord = null
        btnPlay = null
        btnRunToggle = null
        btnRelocate = null
        tvPanelState = null
        params = null
    }

    fun expand() = applyCollapsed(false)

    fun collapse() = applyCollapsed(true)

    fun refresh() {
        val paused = Prefs.automationPaused(service)
        title?.text = service.getString(R.string.panel_title_mode, modeLabel())
        btnPause?.apply {
            text = if (paused) "▶" else "❚❚"
            contentDescription = service.getString(
                if (paused) R.string.desc_resume_all else R.string.desc_pause_all,
            )
        }
        val playing = service.macros.isPlaying
        btnPlay?.apply {
            text = if (playing) "■" else "⟳"
            contentDescription = service.getString(
                if (playing) R.string.desc_stop_play else R.string.desc_play,
            )
        }
        btnRecord?.isEnabled = !playing
        btnRecord?.alpha = if (playing) 0.4f else 1f

        val st = SlideAccessibilityService.runStatus.value
        val running = st.running
        val stopText = st.text.takeIf { it.isNotBlank() && it != "已停止" }
        tvPanelState?.text = when {
            paused -> service.getString(R.string.automation_paused)
            running -> st.text
            stopText != null -> stopText
            else -> service.getString(R.string.run_state_stopped)
        }
        btnRunToggle?.text = service.getString(
            if (running) R.string.btn_run_stop else R.string.btn_run_start,
        )
        ball?.text = if (running) "滑" else "停"
        ball?.backgroundTintList = ColorStateList.valueOf(
            if (running) 0xFF2E7D32.toInt() else 0xFF607D8B.toInt(),
        )
    }

    private fun modeLabel(): String = when (Prefs.pauseMode(service)) {
        PauseMode.KEYWORD -> service.getString(R.string.mode_keyword)
        PauseMode.NONE -> service.getString(R.string.mode_none)
        PauseMode.FIXED -> service.getString(R.string.mode_fixed)
        PauseMode.RANDOM -> service.getString(R.string.mode_random)
        PauseMode.AD_END -> service.getString(R.string.mode_ad_end)
    }

    private fun applyCollapsed(collapsed: Boolean) {
        panel?.visibility = if (collapsed) View.GONE else View.VISIBLE
        ball?.visibility = if (collapsed) View.VISIBLE else View.GONE
        Prefs.setFloatingCollapsed(service, collapsed)
        val p = params ?: return
        root?.post {
            clamp(p)
            root?.let { Overlays.update(service, it, p) }
        }
        refresh()
    }

    // ------------------------------------------------------------------ 交互

    private fun bind(v: View) {
        v.findViewById<View>(R.id.btn_up).setOnClickListener { startSlide(SwipeDirection.UP) }
        v.findViewById<View>(R.id.btn_down).setOnClickListener { startSlide(SwipeDirection.DOWN) }
        v.findViewById<View>(R.id.btn_left).setOnClickListener { startSlide(SwipeDirection.LEFT) }
        v.findViewById<View>(R.id.btn_right).setOnClickListener { startSlide(SwipeDirection.RIGHT) }
        v.findViewById<View>(R.id.btn_collapse).setOnClickListener { collapse() }
        v.findViewById<View>(R.id.btn_close).setOnClickListener {
            Prefs.setFloatingDesired(service, false)
            hide()
            service.toastShort(service.getString(R.string.toast_floating_closed))
        }
        v.findViewById<View>(R.id.btn_settings).setOnClickListener {
            try {
                service.startActivity(
                    Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (t: Throwable) {
                service.toastShort("无法打开设置：${t.message}")
            }
        }
        v.findViewById<View>(R.id.btn_pause).setOnClickListener {
            val paused = service.togglePause()
            service.toastShort(
                service.getString(if (paused) R.string.automation_paused else R.string.automation_resumed),
            )
            refresh()
        }
        // relocateTarget() 内部已 Toast 定位结果并调用 panel.refresh()，这里不重复提示/刷新
        btnRelocate?.setOnClickListener { service.relocateTarget() }
        v.findViewById<View>(R.id.btn_record).setOnClickListener { startRecordFlow() }
        v.findViewById<View>(R.id.btn_play).setOnClickListener { startPlayFlow() }
        if (!FeatureFlags.MACRO_UI) {
            // 与首页一致：这块功能整体隐藏，悬浮面板也不留入口
            v.findViewById<View>(R.id.btn_record).visibility = View.GONE
            v.findViewById<View>(R.id.btn_play).visibility = View.GONE
        }
        v.findViewById<View>(R.id.btn_run_toggle).setOnClickListener {
            if (SlideAccessibilityService.runStatus.value.running) {
                service.stopSlide(reason = "手动停止")
                service.toastShort(service.getString(R.string.run_stopped))
            } else {
                if (Prefs.automationPaused(service)) Prefs.setAutomationPaused(service, false)
                service.startSlide()
                service.toastShort(service.getString(R.string.run_started))
            }
            refresh()
        }

        // 手柄拖动
        val drag = DragTouch { }
        v.findViewById<View>(R.id.drag_handle).setOnTouchListener(drag)

        // 小球：拖动 + 单击展开 + 连点两下停止滑动
        ball?.setOnTouchListener(
            DragTouch {
                val now = nowMs()
                if (now - lastBallTapAt < 320L) {
                    lastBallTapAt = 0L
                    service.stopSlide(reason = "连点悬浮球停止", toast = true)
                } else {
                    lastBallTapAt = now
                }
                expand()
            },
        )
    }

    private fun startSlide(direction: SwipeDirection) {
        if (Prefs.automationPaused(service)) {
            Prefs.setAutomationPaused(service, false)
        }
        service.startSlide(direction)
        collapse()
    }

    /** 按住拖动 + 松手吸边；没有移动则视为单击 */
    private inner class DragTouch(private val onClick: () -> Unit) : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f
        private var moved = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = params ?: return false
            val slop = service.dp(4f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = p.x
                    startY = p.y
                    downRawX = e.rawX
                    downRawY = e.rawY
                    moved = false
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                    if (moved) {
                        p.x = startX + dx.toInt()
                        p.y = startY + dy.toInt()
                        clamp(p)
                        root?.let { Overlays.update(service, it, p) }
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        snapToEdge(p)
                        Prefs.setFloatingPos(service, p.x, p.y)
                        v.performClick()
                    } else {
                        onClick()
                    }
                    return true
                }
            }
            return false
        }
    }

    private fun clamp(p: WindowManager.LayoutParams) {
        val v = root ?: return
        val w = v.width
        val h = v.height
        if (w > 0) p.x = p.x.coerceIn(0, (service.screenWidthPx - w).coerceAtLeast(0))
        if (h > 0) p.y = p.y.coerceIn(0, (service.screenHeightPx - h).coerceAtLeast(0))
    }

    private fun snapToEdge(p: WindowManager.LayoutParams) {
        val v = root ?: return
        val w = v.width
        if (w <= 0) return
        val center = p.x + w / 2
        p.x = if (center < service.screenWidthPx / 2) 0 else (service.screenWidthPx - w).coerceAtLeast(0)
    }

    // ------------------------------------------------------------------ 录制 / 回放

    private fun startRecordFlow() {
        if (service.macros.isPlaying) {
            service.macros.stopPlay()
            refresh()
            return
        }
        val input = EditText(service).apply {
            hint = service.getString(R.string.record_name_hint)
        }
        OverlayDialogs.show(
            service,
            service.getString(R.string.record_name_title),
            view = input,
            onPositive = {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    service.toastShort(service.getString(R.string.record_name_empty))
                    return@show
                }
                val name = Prefs.uniqueMacroName(service, raw)
                hide() // 录制期间藏起悬浮球，免得挡住要点的位置
                service.macros.beginRecord(name) { macro ->
                    service.toastShort(
                        service.getString(
                            if (macro != null) R.string.macro_saved else R.string.record_cancelled,
                        ),
                    )
                    show()
                    collapse()
                }
            },
        )
    }

    private fun startPlayFlow() {
        if (service.macros.isPlaying) {
            service.macros.stopPlay()
            refresh()
            return
        }
        val names = service.macros.listMacros()
        if (names.isEmpty()) {
            service.toastShort(service.getString(R.string.macro_not_found))
            return
        }
        val labels = names.map { "$it（${service.macros.stepCount(it)} 步）" }
        OverlayDialogs.showList(service, service.getString(R.string.macro_list_title), labels, onPick = { index ->
            val name = names[index]
            val loopsInput = EditText(service).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = service.getString(R.string.macro_loop_hint)
                setText(Prefs.macroLastLoop(service).toString())
            }
            OverlayDialogs.show(
                service,
                service.getString(R.string.macro_loop_title),
                view = loopsInput,
                onPositive = {
                    val loops = loopsInput.text.toString().trim().toIntOrNull()
                    if (loops == null || loops !in 1..99) {
                        service.toastShort(service.getString(R.string.macro_loop_invalid))
                        return@show
                    }
                    val ok = service.macros.play(name, loops) { message ->
                        service.toastShort(message ?: service.getString(R.string.playback_finished))
                        refresh()
                    }
                    if (!ok) service.toastShort(service.getString(R.string.macro_not_found))
                    collapse()
                    refresh()
                },
            )
        })
    }

    /** 供调试 / 状态展示 */
    fun positionText(): String {
        val p = params ?: return "-"
        return "${p.x},${p.y}"
    }

    @Suppress("unused")
    private fun elapsed() = SystemClock.elapsedRealtime()
}

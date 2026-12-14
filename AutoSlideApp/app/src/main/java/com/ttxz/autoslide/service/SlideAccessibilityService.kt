package com.ttxz.autoslide.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.ttxz.autoslide.core.Gestures
import com.ttxz.autoslide.core.PauseMode
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.core.SwipeDirection
import com.ttxz.autoslide.core.bounds
import com.ttxz.autoslide.core.containsLoose
import com.ttxz.autoslide.core.density
import com.ttxz.autoslide.core.dp
import com.ttxz.autoslide.core.findClickableAncestor
import com.ttxz.autoslide.core.nodeDesc
import com.ttxz.autoslide.core.nodeText
import com.ttxz.autoslide.core.nowMs
import com.ttxz.autoslide.core.randomBetween
import com.ttxz.autoslide.core.screenHeightPx
import com.ttxz.autoslide.core.screenWidthPx
import com.ttxz.autoslide.core.textSimilarity
import com.ttxz.autoslide.macro.MacroController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无障碍服务：全部自动化能力的地基。
 *
 * 三套叠加的"广告自动上滑"：
 *  ① 自动点击"跳过"——节点树优先，OCR 兜底（主力，见 [SkipFinder] / [checkAndTapSkipOnce]）
 *  ② 定时 / 随机 / 不停顿滑动（见 [runSlideLoop]）
 *  ③ 关键词检测——截图 OCR，识别到关键词才滑一次（默认模式，见 [awaitKeyword]）
 */
class SlideAccessibilityService : AccessibilityService() {

    /** 运行状态：主界面 / 悬浮窗 / 通知栏共用，用户随时能看到"到底有没有在跑" */
    data class RunStatus(
        val running: Boolean = false,
        val adActive: Boolean = false,
        val text: String = "已停止",
        val lastSignal: String = "",
    )

    companion object {
        private const val TAG = "AutoSlideA11y"

        /** 全局运行状态（与实例解耦，界面可稳定观察） */
        val runStatus = MutableStateFlow(RunStatus())

        /** 更新状态并同步刷新常驻通知 */
        internal fun setRunStatus(s: RunStatus) {
            if (runStatus.value == s) return
            runStatus.value = s
            // 正在退出：不要再把常驻通知服务拉起来，否则刚停掉又被自己唤起
            if (shuttingDown) return
            instance?.let { svc ->
                runCatching { svc.panel.refresh() }
                if (Prefs.statusNotification(svc)) {
                    runCatching { StatusService.start(svc) }
                }
            }
        }

        /** 正在执行"彻底退出"流程（停滑动 → 关悬浮窗 → 关无障碍 → 杀进程） */
        @Volatile
        var shuttingDown = false
            private set

        @Volatile
        var instance: SlideAccessibilityService? = null
            private set

        /** 不停顿模式的两次滑动间隔 */
        const val NO_PAUSE_GAP_MS = 80L

        /** 两次"跳过"点击之间的冷却 */
        const val SKIP_TAP_COOLDOWN_MS = 1500L

        /** 两次 OCR 之间的最短间隔 */
        const val OCR_MIN_INTERVAL_MS = 2000L

        /** 事件去抖 */
        const val EVENT_DEBOUNCE_MS = 150L

        /** 自动连播动作的冷却 */
        const val AUTOPLAY_COOLDOWN_MS = 5000L

        /** 「广告结束才滑动」模式的轮询间隔 */
        const val AD_CHECK_INTERVAL_MS = 400L

        /** 广告标记至少持续这么久才认为是真广告（防止界面文字闪一下就误判） */
        const val AD_MIN_VISIBLE_MS = 3000L

        /** 广告标记消失后，需要稳定这么久才触发滑动 */
        const val AD_END_CONFIRM_MS = 900L

        /** 广告识别的 OCR 最小间隔（节点树查不到时才截图兜底） */
        const val AD_OCR_INTERVAL_MS = 1500L

        /**
         * 广告证据"安静"这么久之后，才认为下一次证据属于**新的一段广告**。
         * 这是"同一段广告只滑一次"的核心：滑完之后如果提示/标记又出现，
         * 只能算刚才那一段的残留，不会再滑第二下。
         */
        const val AD_EPISODE_QUIET_MS = 3000L

        /** 任意两次「广告后」滑动之间的硬性最小间隔：任何理由都不允许更密 */
        const val AD_MIN_SWIPE_INTERVAL_MS = 2500L

        /**
         * 手势派发后，在**手势时长之外**再等页面稳定这么久才开始下一轮探测。
         * 手势本身要 duration 毫秒才结束，提前探测会读到"广告页/提示还没走"的中间态。
         */
        const val AD_POST_SWIPE_SETTLE_MS = 1000L

        /**
         * 同一段广告最多滑几次。
         * 取 1（绝不补滑）：宁可极少数"手势被吞"时由用户手动补一下，
         * 也不能再出现"滑过广告后把刚续播的短剧也滑上去"。
         */
        const val AD_EPISODE_MAX_SWIPES = 1

        /**
         * 「识别到之后才滑一次」的两种模式（AD_END / KEYWORD）共用的手势**最短**时长。
         *
         * 速度曲线最大能把时长压到 100ms，位移却有半个屏幕，系统会按 fling 处理，
         * 一次越过两页——表现就是"滑过广告后，把下一个短剧也滑上去了"。
         * 钳到 800ms 后，等于把这两种模式的有效速度上限压到约 70：
         *   · 速度 ≤ 70  → 按用户设置走（默认 50 约 1360ms，完全不受影响）；
         *   · 速度 > 70  → 一律按 800ms 派发，不再更快。
         */
        const val SAFE_MIN_GESTURE_MS = 800L

        /** 由 [SAFE_MIN_GESTURE_MS] 反推出的有效速度上限（仅用于界面/日志说明） */
        const val SAFE_SPEED_CAP = 70

        /**
         * 关键词模式滑完后，在**手势时长之外**再等页面稳定这么久才允许下一次截图。
         * 这是「关键词模式也滑两个」的根因：冷却默认只有 1s，而手势本身要 1.36s，
         * 下一次 OCR 截到的是过渡中间态、关键词还在屏上 → 同一画面计数 +1 → 又滑一次。
         */
        const val KEYWORD_POST_SWIPE_SETTLE_MS = 500L

        /**
         * “强”广告词：出现在屏幕任何位置都判定为广告。
         * 真实视频广告几乎一定带「跳过 / 关闭广告 / 广告剩余」或倒计时。
         */
        private val AD_STRONG_WORDS = listOf("跳过", "关闭广告", "广告剩余", "跳过此广告")

        /**
         * “弱”广告词（如单纯的「广告 / 赞助 / 推广」）：只有出现在屏幕上方 [AD_WEAK_MAX_Y] 区域才算。
         * 刻意排除正文、卡片标题里出现的“广告”字样，避免没有广告时也误判、乱滑。
         */
        const val AD_WEAK_MAX_Y = 0.35f

        /** 倒计时只认右上角这块区域（避免把正文里的「30秒」当成广告倒计时） */
        const val AD_COUNTDOWN_MAX_Y = 0.30f
        const val AD_COUNTDOWN_MIN_X = 0.60f

        /**
         * 红果等短剧 App 的「互动广告结束、等待用户上滑继续」提示。
         * 出现这段文字时广告本身已经播完，只差用户上滑：
         * 稳定 [AD_HINT_CONFIRM_MS] 后直接滑一次即可，不需要再等标记消失。
         */
        private val AD_CONTINUE_HINTS = listOf(
            "上滑继续看短剧",
            "上滑继续观看",
            "上滑继续看剧",
            "上滑继续看视频",
        )

        /** 「上滑继续…」提示需要连续可见这么久才触发，避免闪屏/误识别 */
        const val AD_HINT_CONFIRM_MS = 1000L

        /** 滑动起点/终点距屏幕边缘的比例与抖动 */
        private const val EDGE_INSET_RATIO = 0.25f
        private const val JITTER_START_DP = 10f
        private const val JITTER_CONTROL_DP = 15f

        val PUSH_DIALOG_TEXTS = listOf("推送通知", "推送提醒")
        val PUSH_IGNORE_TEXTS = listOf("忽略", "取消")

        /** 抖音 / 快手的"自动连播 / 自动上滑"入口 */
        private val AUTOPLAY_LABELS = mapOf(
            "com.ss.android.ugc.aweme" to listOf("自动连播", "自动播放"),
            "com.smile.gifmaker" to listOf("自动上滑", "自动连播"),
            "com.kuaishou.nebula" to listOf("自动上滑", "自动连播"),
        )

        /** 不在这些包名里做自动点击（避免点到自己 / 系统界面） */
        private val IGNORE_PACKAGES = setOf(
            "com.ttxz.autoslide",
            "com.android.systemui",
            "android",
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val autoTapChecking = AtomicBoolean(false)

    @Volatile
    private var slideJob: Job? = null

    /** 每次启动滑动都会 +1；旧协程发现代次不匹配就自行退出，避免"旧任务复活" */
    @Volatile
    private var runGeneration = 0

    @Volatile
    private var lastSkipTapAt = 0L

    @Volatile
    private var lastOcrAt = 0L

    @Volatile
    private var lastEventAt = 0L

    @Volatile
    private var lastAutoplayAt = 0L

    @Volatile
    private var lastAdOcrAt = 0L

    @Volatile
    private var screenOn = true

    private var configJob: Job? = null
    private var eventJob: Job? = null

    lateinit var ocr: ScreenOcr
        private set

    lateinit var skips: SkipFinder
        private set

    lateinit var macros: MacroController
        private set

    lateinit var panel: FloatingPanel
        private set

    val isSliding: Boolean get() = slideJob?.isActive == true

    /** 最后触发关键词时的画面文字指纹，用于判断"还在同一屏" */
    private var lastKeywordScreen: String = ""
    private var sameScreenTriggers = 0

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    Log.i(TAG, "屏幕熄灭，停止滑动")
                    stopSlide()
                }

                Intent.ACTION_SCREEN_ON -> screenOn = true
                Intent.ACTION_USER_PRESENT -> screenOn = true
            }
        }
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 服务重新连上：清掉上一次"退出中"的标记，否则常驻通知不会恢复
        shuttingDown = false
        instance = this
        ocr = ScreenOcr(this)
        skips = SkipFinder(this)
        macros = MacroController(this)
        panel = FloatingPanel(this)

        applyServiceInfo()
        registerScreenReceiver()

        // 配置热重载：任何一处改了设置，滑动循环立刻按新参数走
        configJob?.cancel()
        configJob = scope.launch {
            Prefs.revision.collect {
                Log.v(TAG, "配置已更新：speed=${Prefs.speed(this@SlideAccessibilityService)} mode=${Prefs.pauseMode(this@SlideAccessibilityService)}")
                if (panel.isShowing) panel.refresh()
            }
        }

        if (Prefs.statusNotification(this)) StatusService.start(this)
        if (Prefs.floatingDesired(this)) showPanel()

        Log.i(TAG, "无障碍服务已连接（gen=$runGeneration）")
    }

    override fun onDestroy() {
        Log.i(TAG, "无障碍服务已销毁")
        stopSlide()
        macros.release()
        panel.hide()
        scope.cancel()
        unregisterScreenReceiver()
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {
        Log.w(TAG, "无障碍服务被系统中断")
    }

    private fun applyServiceInfo() {
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        info.notificationTimeout = 100
        info.flags = info.flags or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        serviceInfo = info
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOffReceiver, filter)
        }
    }

    private fun unregisterScreenReceiver() {
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 事件

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (Prefs.automationPaused(this)) return

        val pkg = e.packageName?.toString()
        val cls = e.className?.toString()

        // 切到抖音 / 快手时，尝试打开"自动连播 / 自动上滑"
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (pkg != null && AUTOPLAY_LABELS.containsKey(pkg)) {
                scope.launch { maybeEnableAutoplay(pkg, cls) }
            }
        }

        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return

        if (!Prefs.autoTapEnabled(this)) return
        if (pkg != null && IGNORE_PACKAGES.contains(pkg)) return
        if (macros.isPlaying) return

        // 去抖：内容变化事件非常密集，150ms 内的只处理最后一次
        lastEventAt = nowMs()
        eventJob?.cancel()
        eventJob = scope.launch {
            delay(EVENT_DEBOUNCE_MS)
            if (nowMs() - lastEventAt < EVENT_DEBOUNCE_MS) return@launch
            checkAndTapSkipOnce()
        }
    }

    // ------------------------------------------------------------------ 跳过广告

    /**
     * 一次完整的"找跳过并点击"：
     * 节点树 → 等 500ms 再试一次节点树 → OCR 兜底。
     * 用 CAS 保证同一时刻只有一次在跑。
     */
    suspend fun checkAndTapSkipOnce() {
        if (Prefs.automationPaused(this)) return
        if (!Prefs.autoTapEnabled(this)) return
        if (macros.isPlaying || macros.isRecording) return
        // 「广告结束才滑动」模式：不点跳过，安静等广告自然播完
        if (Prefs.pauseMode(this) == PauseMode.AD_END) return
        if (!autoTapChecking.compareAndSet(false, true)) return
        try {
            dismissPushDialog()
            if (Prefs.autoTapEnabled(this) && tryTree()) return
            delay(500)
            if (tryTree()) return
            tryOcrFallback()
        } catch (c: CancellationException) {
            // 事件去抖/停止滑动时的正常取消，不当作异常
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "自动点击流程异常: ${t.message}")
        } finally {
            autoTapChecking.set(false)
        }
    }

    private fun tryTree(): Boolean {
        val result = skips.scanAllWindows(requireVisible = true)
        val node = result.node ?: return false
        if (nowMs() - lastSkipTapAt < 600L) return false
        val ok = skips.click(node)
        Log.i(TAG, "节点树命中跳过按钮 kind=${result.matchKind} 点击=$ok")
        if (ok) {
            lastSkipTapAt = nowMs()
            Prefs.addStats(this, skips = 1)
            vibrateClick()
        }
        return ok
    }

    private suspend fun tryOcrFallback() {
        if (nowMs() - lastOcrAt < OCR_MIN_INTERVAL_MS) return
        lastOcrAt = nowMs()
        val snap = ocr.snapshot(maxAgeMs = 0L) ?: return
        val keywords = Prefs.skipKeywords(this)
        val hits = snap.hits(keywords)
        if (hits.isEmpty()) return
        if (nowMs() - lastSkipTapAt < SKIP_TAP_COOLDOWN_MS) return
        val p = hits.first()
        val x = p.first * screenWidthPx
        val y = p.second * screenHeightPx
        Log.i(TAG, "OCR 兜底命中跳过关键词，点击 $x,$y")
        if (skips.tap(x, y)) {
            lastSkipTapAt = nowMs()
            Prefs.addStats(this, skips = 1)
            vibrateClick()
        }
    }

    /** 顺手关掉"推送通知"弹窗 */
    private suspend fun dismissPushDialog() {
        val root = rootInActiveWindow ?: return
        var label: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val n = queue.removeFirst()
            visited++
            val t = n.nodeText() + n.nodeDesc()
            if (t.isNotEmpty() && PUSH_DIALOG_TEXTS.any { t.contains(it) }) {
                label = n
                break
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        val anchor = label ?: return
        // 找出同屏的"忽略 / 取消"按钮
        val rowRoot = anchor.parent ?: root
        val found = findTextNode(rowRoot, PUSH_IGNORE_TEXTS) ?: return
        val clickable = found.findClickableAncestor() ?: found
        if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.i(TAG, "已关闭推送通知弹窗")
        }
    }

    private fun findTextNode(root: AccessibilityNodeInfo, texts: List<String>): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 500) {
            val n = queue.removeFirst()
            visited++
            val t = n.nodeText()
            if (t.isNotEmpty() && texts.any { t.contains(it) }) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    private fun vibrateClick() {
        // 轻微反馈，让用户知道"跳过"被点了；用系统 haptic 常量，避免额外权限依赖
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK))
            }
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 广告状态（仅广告结束后滑动模式）

    /** 形如「3s」「5S」「3秒」「3秒后」的倒计时（0s 不算，避免误判） */
    private val adCountdownRegex = Regex("""^[1-9]\d{0,2}\s*(?:s|S|秒|秒后)$""")

    private fun currentTopPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
            ?: windows?.firstOrNull { it.isActive }?.root?.packageName?.toString()
    } catch (t: Throwable) {
        null
    }

    private fun isStrongAdText(s: String): Boolean =
        AD_STRONG_WORDS.any { s.contains(it, true) }

    /** 命中「上滑继续看短剧」这类"广告已播完、等待继续"的提示时返回提示词 */
    private fun adContinueHint(s: String): String? =
        AD_CONTINUE_HINTS.firstOrNull { s.contains(it, true) }

    /**
     * 本应用自身界面里的说明文字（例如「只把『跳过 / 关闭广告』当作广告」）不能被当成广告，
     * 否则从首页点「开始」的一瞬间就会误判、随后误滑。
     */
    private val SELF_UI_MARKERS = listOf(
        "自动滑屏",
        "只把",
        "当作广告",
        "广告识别词",
        "严格识别",
        "命中即视为",
        "不会触发滑动",
        "广告剩余 /",
    )

    private fun isSelfUiText(s: String): Boolean =
        SELF_UI_MARKERS.any { s.contains(it, true) }

    /**
     * 判断一条屏幕文字能否作为广告证据。
     * @param xNorm 文字中心相对屏幕的横向位置（0=左）
     * @param yNorm 文字中心相对屏幕的纵向位置（0=上）
     */
    private fun adTextEvidence(
        text: String,
        xNorm: Float,
        yNorm: Float,
        markers: List<String>,
    ): Boolean {
        if (text.length > 14) return false
        // “跳过片头/片尾”是播放器按钮，不是广告
        if (text.contains("跳过片")) return false
        val strong = isStrongAdText(text)
        val matched = markers.firstOrNull { text.contains(it, true) }
        if (!strong && matched == null) return false
        // 严格模式：只认强信号（跳过 / 关闭广告 / 广告剩余），
        // 「广告 / 赞助 / 推广」这类正文里也可能出现的弱词一律不算，避免没广告时误滑。
        if (Prefs.adStrict(this) && !strong) return false
        if (strong) return true
        // 宽松模式：弱词只认屏幕上方角落，排除正文/底部里的“广告”字样。
        return yNorm <= AD_WEAK_MAX_Y && (xNorm <= 0.32f || xNorm >= 0.68f)
    }

    private fun treeAdSignal(): String? {
        val markers = Prefs.adMarkers(this)
        for (item in skips.visibleTextItems()) {
            val t = item.text
            if (t.contains("自动滑屏")) continue // 自身悬浮窗残留，绝不当作广告
            if (isSelfUiText(t)) continue
            if (adContinueHint(t) != null) return "继续:$t"
            if (adTextEvidence(t, item.xNorm, item.yNorm, markers)) return "文字:$t"
            if (t.length <= 8 && adCountdownRegex.matches(t) &&
                item.xNorm > AD_COUNTDOWN_MIN_X && item.yNorm < AD_COUNTDOWN_MAX_Y
            ) {
                return "倒计时:$t"
            }
        }
        return null
    }

    private suspend fun ocrAdSignal(): String? {
        val snap = ocr.snapshot(maxAgeMs = 0L) ?: return null
        val markers = Prefs.adMarkers(this)
        val w = snap.width.coerceAtLeast(1f)
        val h = snap.height.coerceAtLeast(1f)
        // 排除自身悬浮窗覆盖的区域：面板标题含“广告”，不排除会永远判成广告中
        val self = panel.frameInScreen()
        for (line in snap.lines) {
            val t = line.text.trim()
            if (t.isEmpty()) continue
            if (t.contains("自动滑屏")) continue // 自身悬浮窗标题残留
            if (isSelfUiText(t)) continue
            if (self != null && line.centerX >= self.left && line.centerX <= self.right &&
                line.centerY >= self.top && line.centerY <= self.bottom
            ) {
                continue
            }
            val cx = ((line.left + line.right) / 2f) / w
            val cy = ((line.top + line.bottom) / 2f) / h
            if (adContinueHint(t) != null) return "OCR继续:$t"
            if (adTextEvidence(t, cx, cy, markers)) return "OCR:$t"
            if (t.length <= 8 && adCountdownRegex.matches(t) &&
                cx > AD_COUNTDOWN_MIN_X && cy < AD_COUNTDOWN_MAX_Y
            ) {
                return "OCR倒计时:$t"
            }
        }
        return null
    }

    private data class AdProbe(
        val ad: Boolean?,
        val fromTree: Boolean,
        val signal: String?,
        val hint: String? = null,
        /** true = 当前顶层页面是自己的界面/系统界面，既不算广告也不算"广告结束" */
        val ignored: Boolean = false,
    )

    // ---------------------------------------------------------------- 广告事件（跨轮次）
    //
    // 「广告后」模式有两条触发路径：① 广告标记消失 ② 出现「上滑继续看短剧」提示。
    // 它们描述的是**同一段广告**的两个阶段，如果各自独立触发，就会出现
    // “广告页滑一次 → 落到刚续播的短剧页又滑一次”的双滑。
    // 下面这套状态把它们收拢成"一段广告 = 最多一次滑动"。

    /** 本段广告是否已经滑过（两条路径共用） */
    @Volatile
    private var adEpisodeSwiped = false

    /** 最近一次看到任何广告证据（标记 / 倒计时 / 上滑提示）的时间 */
    @Volatile
    private var adEvidenceAt = 0L

    /** 最近一次「广告后」滑动的时间 */
    @Volatile
    private var lastAdSwipeAt = 0L

    /** 本段广告已经滑了几次 */
    @Volatile
    private var adEpisodeSwipes = 0

    /** 0=还没比对 1=页面已切换 2=页面几乎没变（手势被吞） */
    @Volatile
    private var adEpisodePageChanged = 0

    /** 滑动前记下的这一屏文字指纹 */
    @Volatile
    private var preSwipeFingerprint = ""

    private fun hintOf(signal: String?): String? = when {
        signal == null -> null
        signal.startsWith("OCR继续:") -> signal.removePrefix("OCR继续:")
        signal.startsWith("继续:") -> signal.removePrefix("继续:")
        else -> null
    }

    // ------------------------------------------------------------------ 广告事件状态机

    /**
     * 当前这一屏的文字指纹（只读节点树，零截图开销）。
     * 「广告后」模式用它来判断"滑了一下之后页面到底有没有换"：
     * 换了 → 这一滑生效；没换 → 手势被吞/回弹，才允许补滑。
     */
    private fun pageFingerprint(): String {
        val sb = StringBuilder(256)
        for (item in skips.visibleTextItems(limit = 200)) {
            if (isSelfUiText(item.text)) continue
            sb.append(item.text).append('|')
        }
        return sb.toString()
    }

    /** 本段广告证据安静够久了 → 认为已进入"下一段广告"的可能状态 */
    private fun expireAdEpisode(now: Long) {
        if (!adEpisodeSwiped) return
        if (now - lastAdSwipeAt < AD_MIN_SWIPE_INTERVAL_MS) return
        if (now - adEvidenceAt < AD_EPISODE_QUIET_MS) return
        adEpisodeSwiped = false
        adEpisodeSwipes = 0
        adEpisodePageChanged = 0
        preSwipeFingerprint = ""
        Log.i(TAG, "广告证据已安静 ${now - adEvidenceAt}ms，允许识别下一段广告")
    }

    /**
     * 本段广告还能不能再滑一次。
     *
     * 这是"广告后滑两次"的直接防线：
     *  · 距上次滑动不足 [AD_MIN_SWIPE_INTERVAL_MS] → 一律不许（不管检测到什么）；
     *  · 本段广告已经滑过 → 一律不许（提示残留 / 标记闪回 / OCR 延迟识别都不再算）；
     *  · 只有"这段广告还没滑过"才允许。
     */
    private fun canSwipeThisEpisode(now: Long): Boolean {
        if (now - lastAdSwipeAt < AD_MIN_SWIPE_INTERVAL_MS) return false
        return !adEpisodeSwiped
    }

    /**
     * 滑完之后对照一次滑前/滑后的页面文字指纹，只用于日志诊断：
     * 让用户（和下次排查）能一眼看出"这一滑到底有没有翻页"。
     */
    private fun logPageAfterSwipe() {
        if (!adEpisodeSwiped || adEpisodePageChanged != 0) return
        val pre = preSwipeFingerprint
        val cur = pageFingerprint()
        val same = pre.isNotEmpty() && cur.isNotEmpty() && textSimilarity(pre, cur) >= 0.95
        adEpisodePageChanged = if (same) 2 else 1
        Log.i(
            TAG,
            "滑前/滑后页面指纹比对：${if (same) "几乎没变（手势可能被吞，可手动补一下）" else "已切换（滑动生效）"} " +
                "len=${pre.length}/${cur.length}",
        )
    }

    /** 记一次「广告后」滑动：指纹、时间、次数一起落账 */
    private fun beginAdEpisodeSwipe() {
        val now = nowMs()
        preSwipeFingerprint = pageFingerprint()
        adEpisodePageChanged = 0
        adEpisodeSwiped = true
        adEpisodeSwipes++
        adEvidenceAt = now
        lastAdSwipeAt = now
        Log.i(TAG, "广告后滑动：本段第 ${adEpisodeSwipes} 次（上限 $AD_EPISODE_MAX_SWIPES）")
    }

    /**
     * 手势根本没派发出去（无障碍通道被占用 / gen 已变）时回滚，
     * 否则本段会被误记为"已滑过"，只能干等证据安静 3s 才能重试。
     */
    private fun rollbackAdEpisodeSwipe() {
        adEpisodeSwiped = false
        adEpisodeSwipes = (adEpisodeSwipes - 1).coerceAtLeast(0)
        adEpisodePageChanged = 0
        preSwipeFingerprint = ""
        lastAdSwipeAt = 0L
        Log.w(TAG, "广告后滑动未生效，已回滚本段状态（不算滑过）")
    }

    /**
     * 探测当前是否广告：
     * ad=true 广告中；ad=false 明确不是广告；ad=null 本轮无法判断（节点树没结果且 OCR 被限流）。
     * [treeAuthoritative] 表示上一次命中的是节点树，此时"节点树看不到"就可以直接判定广告结束；
     * 若上一次命中来自 OCR，则必须等下一次 OCR 结果才能下结论，避免限流窗口里误判。
     */
    private suspend fun adProbe(treeAuthoritative: Boolean): AdProbe {
        val pkg = currentTopPackage()
        if (pkg != null && IGNORE_PACKAGES.contains(pkg)) {
            return AdProbe(false, false, null, ignored = true)
        }
        treeAdSignal()?.let { return AdProbe(true, true, it, hintOf(it)) }
        if (treeAuthoritative) return AdProbe(false, true, null)
        val now = nowMs()
        if (now - lastAdOcrAt < AD_OCR_INTERVAL_MS) return AdProbe(null, false, null)
        lastAdOcrAt = now
        val s = ocrAdSignal()
        return if (s != null) AdProbe(true, false, s, hintOf(s)) else AdProbe(false, false, null)
    }

    /**
     * 等到广告播放结束：
     * 检测到广告标记 → 一直等待（不滑动）→ 标记消失并稳定 [AD_END_CONFIRM_MS] → 返回 true。
     * 没有广告时永远等待，不做任何滑动。
     */
    private suspend fun awaitAdEnd(gen: Int): Boolean {
        var firstSeenAt = 0L
        var lastSeenAt = 0L
        var lastSignal = ""
        var fromTree = false
        var hintSince = 0L
        setRunStatus(RunStatus(running = true, adActive = false, text = "运行中 · 等待广告"))
        while (scope.isActive && runGeneration == gen) {
            if (Prefs.automationPaused(this) || !screenOn) {
                firstSeenAt = 0L
                hintSince = 0L
                setRunStatus(RunStatus(running = true, adActive = false, text = "已暂停"))
                delay(500)
                continue
            }
            // 先比对上一滑的页面指纹：低速档手势长（最长 3.9s），
            // 若先 expire 会把状态清掉，这条诊断日志就永远打不出来。
            logPageAfterSwipe()
            // 本段广告证据安静够久 → 才允许把它当成"下一段广告"
            expireAdEpisode(nowMs())
            val probe = adProbe(fromTree)
            val now = nowMs()
            if (probe.ignored) {
                // 当前顶层是自己的界面 / 系统界面：既不算广告，也不该"广告结束"
                firstSeenAt = 0L
                hintSince = 0L
                delay(AD_CHECK_INTERVAL_MS)
                continue
            }
            val hint = probe.hint
            if (probe.ad == true || hint != null) adEvidenceAt = now
            if (hint != null) {
                // 红果式「上滑继续看短剧」：广告已播完，只差上滑；稳定 1s 就滑一次。
                // 若本段广告已经滑过（例如"标记消失"先触发了一次），这里绝对不能再来第二下。
                if (!canSwipeThisEpisode(now)) {
                    hintSince = now
                    // 长时间还停在这里，说明这一滑可能没生效：提示用户手动补一下，而不是悄悄连滑
                    val stuck = now - lastAdSwipeAt >= 3000L
                    setRunStatus(
                        RunStatus(
                            running = true,
                            adActive = true,
                            text = if (stuck) {
                                "广告已播完 · 已滑过（若未翻页请手动上滑一次）"
                            } else {
                                "广告已播完 · 本轮已滑过，等待页面切换"
                            },
                            lastSignal = hint,
                        ),
                    )
                    delay(200)
                    continue
                }
                if (hintSince == 0L) {
                    hintSince = now
                    Log.i(TAG, "检测到广告播完提示「$hint」（${probe.signal}），等待稳定后滑动")
                }
                setRunStatus(
                    RunStatus(
                        running = true,
                        adActive = true,
                        text = "广告已播完 · 即将滑动",
                        lastSignal = hint,
                    ),
                )
                if (now - hintSince >= AD_HINT_CONFIRM_MS) {
                    Log.i(TAG, "广告播完提示稳定 ${now - hintSince}ms，触发滑动")
                    setRunStatus(
                        RunStatus(
                            running = true,
                            adActive = false,
                            text = "广告已结束 · 已滑动",
                            lastSignal = hint,
                        ),
                    )
                    delay(250)
                    return true
                }
                delay(200)
                continue
            }
            when (probe.ad) {
                true -> {
                    hintSince = 0L
                    val signal = probe.signal ?: ""
                    if (firstSeenAt == 0L) {
                        firstSeenAt = now
                        lastSignal = signal
                        Log.i(TAG, "检测到广告（$signal），暂停滑动")
                        setRunStatus(
                            RunStatus(
                                running = true,
                                adActive = true,
                                text = "检测到广告 · 等待播完",
                                lastSignal = signal,
                            ),
                        )
                    }
                    fromTree = probe.fromTree
                    lastSeenAt = now
                    delay(AD_CHECK_INTERVAL_MS)
                }

                false -> {
                    hintSince = 0L
                    if (firstSeenAt == 0L) {
                        delay(AD_CHECK_INTERVAL_MS)
                        continue
                    }
                    // 刚看到过广告，等它稳定消失，避免标记闪一下就误滑
                    if (now - lastSeenAt < AD_END_CONFIRM_MS) {
                        delay(200)
                        continue
                    }
                    if (lastSeenAt - firstSeenAt < AD_MIN_VISIBLE_MS) {
                        Log.d(TAG, "广告标记仅出现 ${lastSeenAt - firstSeenAt}ms，按误判忽略")
                        firstSeenAt = 0L
                        setRunStatus(RunStatus(running = true, adActive = false, text = "运行中 · 等待广告"))
                        delay(AD_CHECK_INTERVAL_MS)
                        continue
                    }
                    // 这一段广告已经滑过了：本次"标记消失"只是滑动之后的页面变化，
                    // 再滑一次就会把刚续播的短剧也滑走（本轮主诉）。
                    if (!canSwipeThisEpisode(now)) {
                        Log.i(TAG, "广告标记消失，但本段广告已滑过（${adEpisodeSwipes} 次），忽略本次触发")
                        firstSeenAt = 0L
                        setRunStatus(RunStatus(running = true, adActive = false, text = "运行中 · 等待下一段广告"))
                        delay(AD_CHECK_INTERVAL_MS)
                        continue
                    }
                    Log.i(TAG, "广告结束（$lastSignal 已消失），触发滑动")
                    setRunStatus(
                        RunStatus(
                            running = true,
                            adActive = false,
                            text = "广告已结束 · 已滑动",
                            lastSignal = lastSignal,
                        ),
                    )
                    delay(250)
                    return true
                }

                null -> {
                    // 节点树没结果、OCR 又被限流：保持现状继续等
                    delay(200)
                }
            }
        }
        return false
    }

    // ------------------------------------------------------------------ 滑动

    /** 开始按当前配置持续滑动 */
    fun startSlide(direction: SwipeDirection? = null) {
        val dir = direction ?: Prefs.direction(this)
        val mode = Prefs.pauseMode(this)
        if (mode == PauseMode.AD_END) {
            // 明确提示：该模式没有广告时不会滑动，避免误以为没生效
            runCatching {
                android.widget.Toast.makeText(
                    this,
                    getString(com.ttxz.autoslide.R.string.mode_ad_end_start_toast),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
        val gen = ++runGeneration
        // 新一轮开始：清掉上一轮"本段广告已滑过"的抑制状态
        adEpisodeSwiped = false
        adEpisodeSwipes = 0
        adEpisodePageChanged = 0
        preSwipeFingerprint = ""
        lastAdSwipeAt = 0L
        adEvidenceAt = 0L
        slideJob?.cancel()
        slideJob = scope.launch {
            Log.i(TAG, "开始滑动 gen=$gen dir=${dir.id} mode=$mode")
            runSlideLoop(gen, dir)
        }
        setRunStatus(
            RunStatus(
                running = true,
                adActive = false,
                text = if (mode == PauseMode.AD_END) "运行中 · 等待广告" else "运行中",
            ),
        )
        if (::panel.isInitialized) panel.refresh()
    }

    fun stopSlide() {
        runGeneration++
        slideJob?.cancel()
        slideJob = null
        Log.i(TAG, "停止滑动")
        setRunStatus(RunStatus(running = false, adActive = false, text = "已停止"))
        if (::panel.isInitialized) panel.refresh()
    }

    /**
     * 彻底退出：把服务自己从系统无障碍名单里摘掉，进程才可能真正结束。
     *
     * 只调 [stopSlide] 是不够的——无障碍服务是系统绑定的组件，只要开关还开着，
     * 进程就会被系统一直持有（最近任务里划掉也会立刻被拉回来）。
     * [disableSelf] 是系统提供的"自己关掉自己"的官方方式，不需要任何额外权限。
     *
     * 代价：无障碍开关会变成关闭状态，下次使用需要重新开启
     * （若用 ADB 授过 WRITE_SECURE_SETTINGS，[A11yController.trySelfEnable] 可自动恢复）。
     */
    fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        Log.i(TAG, "收到退出指令：停滑动 / 关悬浮窗 / 关闭无障碍服务")
        runCatching { stopSlide() }
        runCatching { if (::macros.isInitialized) { macros.stopPlay(); macros.release() } }
        runCatching { if (::panel.isInitialized) panel.hide() }
        runCatching { disableSelf() }
            .onFailure { Log.w(TAG, "disableSelf 失败: ${it.message}") }
    }

    private suspend fun runSlideLoop(gen: Int, initialDirection: SwipeDirection) {
        var direction = initialDirection
        while (scope.isActive && runGeneration == gen) {
            if (Prefs.automationPaused(this)) {
                delay(500)
                continue
            }
            if (!screenOn) {
                delay(500)
                continue
            }

            when (Prefs.pauseMode(this)) {
                PauseMode.KEYWORD -> {
                    // 关键词模式：先识别，命中才滑
                    val direction2 = Prefs.keywordDirection(this)
                    val hit = awaitKeyword(gen)
                    if (!hit) break
                    direction = direction2
                    val gestureMs = dispatchSlide(direction, gen, SAFE_MIN_GESTURE_MS)
                    if (gestureMs == 0L) {
                        delay(600)
                        continue
                    }
                    // 冷却必须覆盖"手势走完 + 页面稳定"：否则下一次截图落在过渡中间态，
                    // 关键词还在屏上，同一画面计数 +1 → 再滑一次（关键词模式的"滑两个"）
                    val wait = maxOf(
                        Prefs.keywordCooldownMs(this),
                        gestureMs + KEYWORD_POST_SWIPE_SETTLE_MS,
                    )
                    delay(wait)
                }

                PauseMode.NONE -> {
                    direction = Prefs.direction(this)
                    dispatchSlide(direction, gen)
                    delay(NO_PAUSE_GAP_MS)
                }

                PauseMode.FIXED -> {
                    direction = Prefs.direction(this)
                    dispatchSlide(direction, gen)
                    delay(Prefs.pauseTime(this) * 1000L)
                }

                PauseMode.RANDOM -> {
                    direction = Prefs.direction(this)
                    dispatchSlide(direction, gen)
                    val pause = randomBetween(Prefs.minPause(this), Prefs.maxPause(this))
                    delay(pause * 1000L)
                }

                PauseMode.AD_END -> {
                    // 没有广告就一直等；广告结束才滑一次
                    val finished = awaitAdEnd(gen)
                    if (!finished) break
                    direction = Prefs.direction(this)
                    // 滑之前记下这一屏的文字指纹，滑完用它判断"到底有没有翻页"
                    beginAdEpisodeSwipe()
                    val gestureMs = dispatchSlide(direction, gen, SAFE_MIN_GESTURE_MS)
                    if (gestureMs == 0L) {
                        // 手势没派发出去（被占用 / 已换轮次）：回滚，否则本段会被当成"已滑过"而卡住
                        rollbackAdEpisodeSwipe()
                        delay(600)
                        continue
                    }
                    // 手势本身要 gestureMs 才结束，结束后页面还要切换/渲染：
                    // 必须等够了再开始下一轮探测，否则读到的是过渡中间态，容易连滑两次
                    delay(gestureMs + AD_POST_SWIPE_SETTLE_MS)
                }
            }
        }
        Log.i(TAG, "滑动循环退出 gen=$gen (当前 gen=$runGeneration)")
        if (runGeneration == gen) {
            setRunStatus(RunStatus(running = false, adActive = false, text = "已停止"))
            if (::panel.isInitialized) panel.refresh()
        }
    }

    /**
     * 关键词模式的等待：每 [Prefs.keywordIntervalMs] 秒截一次屏做 OCR，
     * 命中关键词且"同一画面触发次数"未超限时返回 true（触发一次滑动）。
     */
    private suspend fun awaitKeyword(gen: Int): Boolean {
        var lastCheckAt = 0L
        while (scope.isActive && runGeneration == gen) {
            if (Prefs.automationPaused(this)) {
                delay(300)
                continue
            }
            val interval = Prefs.keywordIntervalMs(this)
            val since = nowMs() - lastCheckAt
            if (since < interval) {
                delay(interval - since)
                continue
            }
            lastCheckAt = nowMs()

            val keywords = Prefs.keywords(this)
            if (keywords.isEmpty()) {
                delay(interval)
                continue
            }
            val snap = ocr.snapshot(maxAgeMs = 0L)
            if (snap == null) {
                delay(1000)
                continue
            }
            val matched = snap.lines.any { line ->
                keywords.any { line.text.containsLoose(it, Prefs.keywordIgnoreCase(this)) }
            }
            if (!matched) {
                sameScreenTriggers = 0
                lastKeywordScreen = ""
                continue
            }

            // 同一画面限制触发次数，避免关键词常驻时无限滑动
            val sim = textSimilarity(snap.fullText, lastKeywordScreen)
            if (sim >= 0.85) {
                sameScreenTriggers++
            } else {
                sameScreenTriggers = 1
                lastKeywordScreen = snap.fullText
            }
            if (sameScreenTriggers > Prefs.keywordMaxTriggers(this)) {
                Log.i(TAG, "同一画面已触发 $sameScreenTriggers 次，暂停触发")
                continue
            }

            Prefs.addStats(this, keywords = 1)
            Log.i(TAG, "关键词命中，触发滑动（第 $sameScreenTriggers 次）")
            lastOcrAt = nowMs()
            return true
        }
        return false
    }

    /**
     * 派发一次滑动，返回手势实际时长（0 = 派发失败）。
     * 调用方需要这个时长：手势在 duration 毫秒内一直是"进行中"，
     * 这段时间里探测到的页面状态都是中间态，不能据此再滑一次。
     */
    private fun dispatchSlide(
        direction: SwipeDirection,
        gen: Int,
        minDurationMs: Long = 0L,
    ): Long {
        if (runGeneration != gen) return 0L
        val speed = Prefs.speed(this)
        var duration = Gestures.durationForSpeed(speed)
        if (minDurationMs > 0L && duration < minDurationMs) {
            // 速度调高时手势只有 100~300ms，系统会按 fling 处理、一次越过两页；
            // 「识别后滑一次」的模式只该翻一页，宁可慢一点（有效速度上限约 70）。
            Log.d(TAG, "手势时长 ${duration}ms 偏短，按 ${minDurationMs}ms 派发以避免 fling 连翻")
            duration = minDurationMs
        }
        val points = buildSlidePoints(direction)
        val gesture = Gestures.buildGesture(points, duration)
        val ok = Gestures.dispatch(this, gesture)
        if (!ok) {
            Log.w(TAG, "滑动派发失败 direction=${direction.id}")
            return 0L
        }
        Prefs.addStats(this, swipes = 1, distance = swipeDistanceCm())
        return duration
    }

    /** 方向命名 = 手指移动方向 */
    private fun buildSlidePoints(direction: SwipeDirection): List<Pair<Float, Float>> {
        val w = screenWidthPx.toFloat()
        val h = screenHeightPx.toFloat()
        val startJitter = dp(JITTER_START_DP)
        val ctrlJitter = dp(JITTER_CONTROL_DP)
        val inset = EDGE_INSET_RATIO

        var sx: Float
        var sy: Float
        var ex: Float
        var ey: Float
        when (direction) {
            SwipeDirection.UP -> {
                sx = w * 0.5f; sy = h * (1f - inset); ex = w * 0.5f; ey = h * inset
            }

            SwipeDirection.DOWN -> {
                sx = w * 0.5f; sy = h * inset; ex = w * 0.5f; ey = h * (1f - inset)
            }

            SwipeDirection.LEFT -> {
                sx = w * (1f - inset); sy = h * 0.5f; ex = w * inset; ey = h * 0.5f
            }

            SwipeDirection.RIGHT -> {
                sx = w * inset; sy = h * 0.5f; ex = w * (1f - inset); ey = h * 0.5f
            }
        }

        val jx1 = (Math.random().toFloat() * 2f - 1f) * startJitter
        val jy1 = (Math.random().toFloat() * 2f - 1f) * startJitter
        val jx2 = (Math.random().toFloat() * 2f - 1f) * startJitter
        val jy2 = (Math.random().toFloat() * 2f - 1f) * startJitter

        sx = (sx + jx1).coerceIn(w * 0.05f, w * 0.95f)
        sy = (sy + jy1).coerceIn(h * 0.05f, h * 0.95f)
        ex = (ex + jx2).coerceIn(w * 0.05f, w * 0.95f)
        ey = (ey + jy2).coerceIn(h * 0.05f, h * 0.95f)

        // 控制点：中点 + 垂直方向抖动，让轨迹不是完美直线
        val cx = (sx + ex) / 2f + (Math.random().toFloat() * 2f - 1f) * ctrlJitter
        val cy = (sy + ey) / 2f + (Math.random().toFloat() * 2f - 1f) * ctrlJitter

        val points = ArrayList<Pair<Float, Float>>(14)
        val steps = 12
        // 起点 → 控制点 → 终点，二次贝塞尔采样
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val mt = 1f - t
            val x = mt * mt * sx + 2 * mt * t * cx + t * t * ex
            val y = mt * mt * sy + 2 * mt * t * cy + t * t * ey
            points.add(x to y)
        }
        return points
    }

    /** 一次滑动约"半个屏幕高"的行程，换算成厘米用于统计 */
    private fun swipeDistanceCm(): Int {
        val hDp = screenHeightPx / density
        val traveledDp = hDp * 0.5f
        val inches = traveledDp / 160f
        return (inches * 2.54f * 100f).toInt()
    }

    // ------------------------------------------------------------------ 自动连播

    private suspend fun maybeEnableAutoplay(pkg: String, cls: String?) {
        if (!Prefs.autoplayEnabled(this)) return
        if (Prefs.automationPaused(this)) return
        if (nowMs() - lastAutoplayAt < AUTOPLAY_COOLDOWN_MS) return
        val labels = AUTOPLAY_LABELS[pkg] ?: return
        delay(600)

        val root = rootInActiveWindow ?: return
        val label = findTextNode(root, labels) ?: run {
            Log.v(TAG, "未找到自动连播入口（$pkg / $cls）")
            return
        }
        val row = label.findClickableAncestor() ?: label.parent ?: label
        val state = readSwitchState(row)
        Log.i(TAG, "自动连播开关状态=$state 包名=$pkg 页面=$cls")
        if (state == null) {
            // 读不出来就不要乱点，避免把已开启的开关关掉
            Log.w(TAG, "无法判断自动连播开关状态，跳过（可在目标 App 里手动开启一次）")
            return
        }
        if (state) {
            lastAutoplayAt = nowMs()
            return
        }
        val clickable = label.findClickableAncestor() ?: row
        val ok = if (clickable.isClickable) {
            clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else {
            val r = clickable.bounds()
            skips.tap(r.centerX().toFloat(), r.centerY().toFloat())
        }
        if (ok) {
            lastAutoplayAt = nowMs()
            Log.i(TAG, "已打开自动连播")
        }
    }

    /**
     * 读开关状态：
     *  1) 子树里有 isCheckable 的节点 → 直接用 isChecked
     *  2) 退化为几何判断：找"轨道"（宽 ≥ 2×高），再找轨道内的小方块（滑块），
     *     滑块中心相对轨道中心偏移 ≤ -8% 视为关，≥ 8% 视为开
     *  读不出来返回 null。
     */
    private fun readSwitchState(row: AccessibilityNodeInfo): Boolean? {
        val nodes = ArrayList<AccessibilityNodeInfo>(32)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(row)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val n = queue.removeFirst()
            visited++
            nodes.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }

        // 1) 标准开关
        for (n in nodes) {
            if (n.isCheckable) return n.isChecked
        }

        // 2) 几何判断
        var track: Rect? = null
        var trackNode: AccessibilityNodeInfo? = null
        for (n in nodes) {
            val r = n.bounds()
            val w = r.width()
            val h = r.height()
            if (w in 40..420 && h in 10..140 && w >= h * 2) {
                track = r
                trackNode = n
                break
            }
        }
        val t = track ?: return null
        val tn = trackNode ?: return null
        var thumb: Rect? = null
        for (i in 0 until tn.childCount) {
            val c = tn.getChild(i) ?: continue
            val r = c.bounds()
            if (r.width() > 0 && r.width() <= t.width() * 0.7f && r.height() > 0) {
                thumb = r
                break
            }
        }
        val th = thumb ?: return null
        val ratio = (th.centerX() - t.centerX()).toFloat() / t.width().toFloat()
        return when {
            ratio <= -0.08f -> false
            ratio >= 0.08f -> true
            else -> null
        }
    }

    // ------------------------------------------------------------------ 供悬浮窗 / 磁贴调用

    /** 显示悬浮球；没有悬浮窗权限时返回 false 并复位开关 */
    fun showPanel(): Boolean {
        val ok = panel.show()
        if (ok) {
            Prefs.setFloatingDesired(this, true)
        } else {
            Prefs.setFloatingDesired(this, false)
        }
        return ok
    }

    fun hidePanel() {
        panel.hide()
        Prefs.setFloatingDesired(this, false)
    }

    fun togglePanel(): Boolean {
        if (panel.isShowing) {
            hidePanel()
            return false
        }
        return showPanel()
    }

    fun refreshPanel() {
        if (panel.isShowing) panel.refresh()
    }

    fun togglePause(): Boolean {
        val paused = !Prefs.automationPaused(this)
        Prefs.setAutomationPaused(this, paused)
        if (paused) stopSlide()
        return paused
    }

    fun activePackageName(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (t: Throwable) {
        null
    }

    /** 供宏回放取屏幕尺寸 */
    fun screenSize(): Pair<Int, Int> = screenWidthPx to screenHeightPx
}

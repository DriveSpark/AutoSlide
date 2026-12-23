package com.ttxz.autoslide.macro

import com.ttxz.autoslide.core.Macro
import com.ttxz.autoslide.core.MacroStep
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.service.SlideAccessibilityService

/** 录制 / 回放的统一入口（挂在无障碍服务上） */
class MacroController(private val service: SlideAccessibilityService) {

    private var recorder: MacroRecorder? = null
    private var player: MacroPlayer? = null

    val isRecording: Boolean get() = recorder?.isActive == true
    val isPlaying: Boolean get() = player?.isActive == true

    /** 开始录制；结束时回调（取消或空录制返回 null） */
    fun beginRecord(name: String, onFinished: (Macro?) -> Unit) {
        if (isRecording) return
        val r = MacroRecorder(service, name)
        r.onFinished = { macro ->
            recorder = null
            onFinished(macro)
        }
        recorder = r
        r.start()
    }

    fun saveRecord() {
        recorder?.finish(true)
    }

    fun cancelRecord() {
        recorder?.finish(false)
    }

    fun listMacros(): List<String> = Prefs.macroNames(service)

    fun stepCount(name: String): Int = Prefs.loadMacro(service, name)?.steps?.size ?: 0

    fun steps(name: String): List<MacroStep> = Prefs.loadMacro(service, name)?.steps?.toList() ?: emptyList()

    /** 在指定位置插入步骤（position = 0 表示插到最前） */
    fun insertStep(name: String, position: Int, step: MacroStep): Boolean {
        val macro = Prefs.loadMacro(service, name) ?: return false
        val list = ArrayList(macro.steps)
        val index = position.coerceIn(0, list.size)
        list.add(index, step)
        Prefs.saveMacro(service, Macro(name, list))
        return true
    }

    fun play(name: String, loops: Int, onFinished: (String?) -> Unit = {}): Boolean {
        if (isPlaying) return false
        val macro = Prefs.loadMacro(service, name) ?: return false
        if (macro.steps.isEmpty()) return false
        // 回放和自动滑动是两套手势，同时在跑会互相抢注入通道：
        // 回放前先把自动滑动停掉（录制时本来就已经停了，这里补上回放这一侧）。
        service.stopSlide(reason = "开始回放宏")
        Prefs.setMacroLastLoop(service, loops)
        val p = MacroPlayer(service, macro, loops) { message ->
            player = null
            onFinished(message)
        }
        player = p
        p.start()
        return true
    }

    fun stopPlay() {
        player?.stop(null)
    }

    fun release() {
        recorder?.finish(false)
        recorder = null
        player?.stop(null)
        player = null
    }
}

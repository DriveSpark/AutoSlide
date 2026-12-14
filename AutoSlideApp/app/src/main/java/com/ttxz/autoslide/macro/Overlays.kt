package com.ttxz.autoslide.macro

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** 悬浮层（录制提示条 / 回放状态条 / 悬浮球都用这类窗口）的通用工具 */
object Overlays {

    const val TYPE_OVERLAY = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    fun wm(ctx: Context): WindowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    fun add(ctx: Context, view: View, params: WindowManager.LayoutParams): Boolean = try {
        wm(ctx).addView(view, params)
        true
    } catch (t: Throwable) {
        false
    }

    fun remove(ctx: Context, view: View) {
        try {
            wm(ctx).removeView(view)
        } catch (_: Throwable) {
        }
    }

    fun update(ctx: Context, view: View, params: WindowManager.LayoutParams) {
        try {
            wm(ctx).updateViewLayout(view, params)
        } catch (_: Throwable) {
        }
    }

    /** 铺满全屏、可接收触摸（录制层） */
    fun fullScreenTouchable(ctx: Context): WindowManager.LayoutParams =
        base(ctx).apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }

    /** 铺满全屏但触摸穿透（回放反馈层） */
    fun fullScreenNotTouchable(ctx: Context): WindowManager.LayoutParams =
        base(ctx).apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

    /** 顶部小条：只是状态展示，触摸穿透，绝不抢注入的手势 */
    fun topBar(ctx: Context, topMarginPx: Int): WindowManager.LayoutParams =
        base(ctx).apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topMarginPx
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

    private fun base(ctx: Context): WindowManager.LayoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        TYPE_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    /** 状态栏高度，用于给顶部提示条留出安全距离 */
    fun statusBarHeight(ctx: Context): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) ctx.resources.getDimensionPixelSize(id) else 0
    }
}

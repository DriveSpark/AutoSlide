package com.ttxz.autoslide.service

import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.ttxz.autoslide.core.Prefs

/**
 * 「彻底退出」的全流程。
 *
 * 为什么需要这个：无障碍服务是系统绑定的组件，只要无障碍开关还开着，
 * 进程就会被系统持有——返回键退出界面、在最近任务里划掉，都会被立刻拉回来，
 * 内存一直占着。想真正退出，必须：
 *
 *  1. 停掉滑动协程、录制/回放；
 *  2. 移除悬浮窗（否则窗口还挂在系统上）；
 *  3. 关闭常驻通知（前台服务本身也是保活手段）；
 *  4. **关闭无障碍服务本身**（[SlideAccessibilityService.shutdown] → `disableSelf()`），
 *     这是让进程可以真正结束的关键一步；
 *  5. 结束进程，让内存立刻释放，而不是留在系统进程缓存里。
 *
 * 副作用：无障碍开关会变成关闭状态，下次使用需要重新开启（或用 ADB 授权后自动恢复）。
 * 只想停止滑动、保留悬浮球和常驻通知，请用 [SlideAccessibilityService.stopSlide]。
 */
object AppExit {

    private const val TAG = "AutoSlideExit"

    /** 给系统一点时间收尾（关闭服务、移除通知），再结束进程 */
    private const val KILL_DELAY_MS = 450L

    /**
     * 彻底退出。可在任意线程/任意组件（Activity、通知按钮、无障碍服务）调用。
     * 调用后进程会在 [KILL_DELAY_MS] 毫秒内结束。
     */
    fun exit(context: Context, reason: String = "user") {
        val app = context.applicationContext

        // 记下"用户主动退出"：开机、应用更新、返回前台时都不再自动拉起服务，
        // 直到用户自己再打开一次 App。
        runCatching { Prefs.setExited(app, true) }

        Log.i(TAG, "彻底退出（$reason）：停滑动 → 关悬浮窗 → 关常驻通知 → 关闭无障碍服务 → 结束进程")

        // 1~4：停滑动 / 录制回放 / 悬浮窗 / 无障碍服务（内部会调 disableSelf）
        runCatching { SlideAccessibilityService.instance?.shutdown() }
            .onFailure { Log.w(TAG, "关闭无障碍服务失败: ${it.message}") }

        // 3：常驻通知服务本身也是保活手段，必须一起停掉
        runCatching { StatusService.stop(app) }
        runCatching {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(StatusService.NOTIFICATION_ID)
        }

        // 5：结束进程，内存立刻归还，而不是留在"已缓存进程"里
        Handler(Looper.getMainLooper()).postDelayed({
            Log.i(TAG, "进程即将结束")
            runCatching {
                Process.killProcess(Process.myPid())
            }
        }, KILL_DELAY_MS)
    }
}

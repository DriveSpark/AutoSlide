package com.ttxz.autoslide.service

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.ui.toastShort

/** 快捷设置磁贴：下拉通知栏一键显示/隐藏悬浮球（并顺带看无障碍状态） */
class SlideTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val a11y = SlideAccessibilityService.instance
        if (a11y == null) {
            toastShort(getString(R.string.tile_permission_toast))
            openA11ySettings()
            return
        }
        if (a11y.panel.isShowing) {
            a11y.hidePanel()
        } else if (!a11y.showPanel()) {
            toastShort(getString(R.string.overlay_permission_required))
        }
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.state = if (SlideAccessibilityService.instance != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                if (Prefs.automationPaused(this)) R.string.automation_paused else R.string.status_a11y_running,
            )
        }
        tile.updateTile()
    }

    private fun openA11ySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (t: Throwable) {
            startActivity(intent)
        }
    }

    @Suppress("unused")
    private fun tileIcon(): Icon? = Icon.createWithResource(this, R.drawable.ic_tile)
}

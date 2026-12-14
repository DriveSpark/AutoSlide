package com.ttxz.autoslide.ui

import android.app.Service
import android.content.Context
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ttxz.autoslide.R

/**
 * 弹窗工具：既能给 Activity 用，也能给 Service（悬浮球）用。
 * 从 Service 弹出时必须把窗口类型改成 TYPE_APPLICATION_OVERLAY，否则会 BadTokenException。
 */
object OverlayDialogs {

    fun show(
        context: Context,
        title: String?,
        view: View? = null,
        message: String? = null,
        positive: String = context.getString(R.string.confirm),
        negative: String? = context.getString(R.string.cancel),
        onPositive: (AlertDialog) -> Unit = {},
    ): AlertDialog {
        val builder = MaterialAlertDialogBuilder(ContextThemeWrapper(context, R.style.Theme_AutoSlide))
        if (title != null) builder.setTitle(title)
        if (message != null) builder.setMessage(message)
        if (view != null) builder.setView(view)
        builder.setPositiveButton(positive) { d, _ -> onPositive(d as AlertDialog) }
        if (negative != null) builder.setNegativeButton(negative, null)
        val dialog = builder.create()
        applyOverlayType(context, dialog)
        dialog.show()
        return dialog
    }

    fun showList(
        context: Context,
        title: String,
        items: List<String>,
        negative: String? = context.getString(R.string.cancel),
        onPick: (Int) -> Unit,
    ): AlertDialog {
        val builder = MaterialAlertDialogBuilder(ContextThemeWrapper(context, R.style.Theme_AutoSlide))
            .setTitle(title)
            .setItems(items.toTypedArray()) { _, which -> onPick(which) }
        if (negative != null) builder.setNegativeButton(negative, null)
        val dialog = builder.create()
        applyOverlayType(context, dialog)
        dialog.show()
        return dialog
    }

    private fun applyOverlayType(context: Context, dialog: AlertDialog) {
        if (context is Service) {
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
    }
}

fun Context.toastShort(message: String) {
    try {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    } catch (_: Throwable) {
    }
}

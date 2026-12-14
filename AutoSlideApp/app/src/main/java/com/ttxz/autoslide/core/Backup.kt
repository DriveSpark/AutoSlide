package com.ttxz.autoslide.core

import android.content.Context
import org.json.JSONObject

/**
 * 配置备份：把 SharedPreferences("slide_settings") 全量导出成 JSON（带类型标记），
 * 换机或清数据后可以一键还原（含所有录制）。
 */
object Backup {

    private const val PREFIX_BOOL = "b:"
    private const val PREFIX_INT = "i:"
    private const val PREFIX_LONG = "l:"
    private const val PREFIX_FLOAT = "f:"
    private const val PREFIX_STRING = "s:"

    fun export(ctx: Context): String {
        val json = JSONObject()
        json.put("__version", 1)
        json.put("__app", "autoslide")
        for ((k, v) in Prefs.sp(ctx).all) {
            val encoded = when (v) {
                is Boolean -> PREFIX_BOOL + v
                is Int -> PREFIX_INT + v
                is Long -> PREFIX_LONG + v
                is Float -> PREFIX_FLOAT + v
                else -> PREFIX_STRING + v.toString()
            }
            json.put(k, encoded)
        }
        return json.toString(2)
    }

    /** 导入会覆盖当前配置；成功返回 true */
    fun import(ctx: Context, text: String): Boolean = try {
        val json = JSONObject(text)
        if (json.optString("__app") != "autoslide") {
            false
        } else {
            val editor = Prefs.sp(ctx).edit()
            editor.clear()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.startsWith("__")) continue
                val raw = json.opt(key)?.toString() ?: continue
                when {
                    raw.startsWith(PREFIX_BOOL) -> editor.putBoolean(key, raw.removePrefix(PREFIX_BOOL).toBoolean())
                    raw.startsWith(PREFIX_INT) -> editor.putInt(key, raw.removePrefix(PREFIX_INT).toIntOrNull() ?: 0)
                    raw.startsWith(PREFIX_LONG) -> editor.putLong(key, raw.removePrefix(PREFIX_LONG).toLongOrNull() ?: 0L)
                    raw.startsWith(PREFIX_FLOAT) -> editor.putFloat(key, raw.removePrefix(PREFIX_FLOAT).toFloatOrNull() ?: 0f)
                    raw.startsWith(PREFIX_STRING) -> editor.putString(key, raw.removePrefix(PREFIX_STRING))
                }
            }
            editor.putBoolean(Prefs.K_TERMS_ACCEPTED, true)
            editor.apply()
            Prefs.notifyChanged()
            true
        }
    } catch (t: Throwable) {
        false
    }
}

package com.ttxz.autoslide.core

import android.content.Context
import android.graphics.Rect
import android.util.TypedValue
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// ------------------------------------------------------------------ 尺寸 / 屏幕

fun Context.dp(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

fun Context.dpInt(value: Float): Int = dp(value).toInt()

val Context.screenWidthPx: Int get() = resources.displayMetrics.widthPixels
val Context.screenHeightPx: Int get() = resources.displayMetrics.heightPixels
val Context.density: Float get() = resources.displayMetrics.density

// ------------------------------------------------------------------ 节点

/** 节点自身的文字（不含子节点） */
fun AccessibilityNodeInfo.nodeText(): String = text?.toString()?.trim().orEmpty()

/** 节点自身的描述（不含子节点） */
fun AccessibilityNodeInfo.nodeDesc(): String = contentDescription?.toString()?.trim().orEmpty()

fun AccessibilityNodeInfo.bounds(): Rect = Rect().also { getBoundsInScreen(it) }

fun AccessibilityNodeInfo.isClickableChain(): Boolean {
    var n: AccessibilityNodeInfo? = this
    var depth = 0
    while (n != null && depth < 8) {
        if (n.isClickable && n.isEnabled) return true
        n = n.parent
        depth++
    }
    return false
}

fun AccessibilityNodeInfo.findClickableAncestor(maxDepth: Int = 8): AccessibilityNodeInfo? {
    var n: AccessibilityNodeInfo? = this
    var depth = 0
    while (n != null && depth <= maxDepth) {
        if (n.isClickable && n.isEnabled) return n
        n = n.parent
        depth++
    }
    return null
}

// ------------------------------------------------------------------ 文本

/** 大小写/全半角无关的包含判断 */
fun String.containsLoose(other: String, ignoreCase: Boolean): Boolean {
    if (other.isEmpty()) return false
    return if (ignoreCase) contains(other, ignoreCase = true) else contains(other)
}

/**
 * 两个字符串的相似度（字符二元组 Jaccard），0~1。
 * 用于判断"还是同一屏内容"——关键词一直挂在屏幕上时不该无限触发。
 */
fun textSimilarity(a: String, b: String): Double {
    if (a.isEmpty() || b.isEmpty()) return 0.0
    if (a == b) return 1.0
    val sa = bigrams(a)
    val sb = bigrams(b)
    if (sa.isEmpty() || sb.isEmpty()) return 0.0
    var inter = 0
    for (g in sa) if (g in sb) inter++
    val union = sa.size + sb.size - inter
    return if (union <= 0) 0.0 else inter.toDouble() / union
}

private fun bigrams(s: String): HashSet<String> {
    val set = HashSet<String>(s.length)
    if (s.length == 1) {
        set.add(s)
        return set
    }
    for (i in 0 until s.length - 1) set.add(s.substring(i, i + 2))
    return set
}

// ------------------------------------------------------------------ Task -> 协程

/** 把 GMS Task（ML Kit 用的）桥接成挂起函数，省掉一个额外依赖 */
suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { t ->
        if (!cont.isActive) return@addOnCompleteListener
        val e = t.exception
        if (e != null) cont.resumeWithException(e) else cont.resume(t.result as T)
    }
}

// ------------------------------------------------------------------ 时间

fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()

fun randomBetween(min: Int, max: Int): Int =
    if (max <= min) min else min + (Math.random() * (max - min + 1)).toInt().coerceAtMost(max - min)

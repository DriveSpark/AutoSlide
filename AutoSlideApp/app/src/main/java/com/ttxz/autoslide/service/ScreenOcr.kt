package com.ttxz.autoslide.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.view.Display
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.ttxz.autoslide.core.OcrLine
import com.ttxz.autoslide.core.OcrSnapshot
import com.ttxz.autoslide.core.awaitResult
import com.ttxz.autoslide.core.nowMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 截图 + 离线中文 OCR（ML Kit，模型随 APK 打包，不依赖 Google Play 服务）。
 *
 * 截图走 AccessibilityService.takeScreenshot（API 30+，我们 minSdk = 30，所以全覆盖，
 * 不需要 Shizuku 之类的特权通道）。
 */
class ScreenOcr(private val service: AccessibilityService) {

    private companion object {
        const val TAG = "AutoSlideOcr"
        var recognizer: TextRecognizer? = null

        /** ML Kit 的识别器不能并发调用，全局串行化 */
        val ocrLock = Mutex()

        /** 超时保护：某些 ROM 上 takeScreenshot 的回调可能永远不来 */
        const val CAPTURE_TIMEOUT_MS = 2500L
        const val RECOGNIZE_TIMEOUT_MS = 5000L
    }

    /** 截图请求本身也串行化，避免上一次未完成时排队堆积 */
    private val captureLock = Mutex()

    /** 最近一次成功识别的内容（TTL 由调用方控制，避免连续事件里重复截图） */
    @Volatile
    var cached: OcrSnapshot? = null
        private set

    @Volatile
    private var lastFailureAt = 0L

    fun invalidate() {
        cached = null
    }

    fun lastFailureAgeMs(): Long = nowMs() - lastFailureAt

    private fun client(): TextRecognizer {
        var r = recognizer
        if (r == null) {
            r = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            recognizer = r
        }
        return r
    }

    /**
     * 取一份 OCR 快照。
     * @param maxAgeMs 允许复用的缓存年龄；<=0 表示必须重新截图识别。
     */
    suspend fun snapshot(maxAgeMs: Long = 0L): OcrSnapshot? {
        val c = cached
        if (c != null && maxAgeMs > 0 && nowMs() - c.capturedAtMs <= maxAgeMs) return c
        if (maxAgeMs <= 0 && c != null) invalidate()
        val bitmap = capture() ?: return cached
        return recognize(bitmap)
    }

    suspend fun recognize(bitmap: Bitmap): OcrSnapshot? = withContext(Dispatchers.Default) {
        ocrLock.withLock {
            try {
                val image = InputImage.fromBitmap(bitmap, 0)
                val result: Text = withTimeoutOrNull(RECOGNIZE_TIMEOUT_MS) {
                    client().process(image).awaitResult()
                } ?: run {
                    lastFailureAt = nowMs()
                    Log.w(TAG, "OCR 识别超时 ${RECOGNIZE_TIMEOUT_MS}ms")
                    return@withLock null
                }
                val snap = toSnapshot(result, bitmap.width.toFloat(), bitmap.height.toFloat())
                cached = snap
                snap
            } catch (t: Throwable) {
                lastFailureAt = nowMs()
                Log.w(TAG, "OCR 识别失败: ${t.message}")
                null
            }
        }
    }

    private fun toSnapshot(result: Text, w: Float, h: Float): OcrSnapshot {
        val lines = ArrayList<OcrLine>(result.textBlocks.sumOf { it.lines.size })
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val text = line.text?.trim().orEmpty()
                if (text.isEmpty()) continue
                lines.add(
                    OcrLine(
                        text = text,
                        left = box.left.toFloat(),
                        top = box.top.toFloat(),
                        right = box.right.toFloat(),
                        bottom = box.bottom.toFloat(),
                    )
                )
            }
        }
        return OcrSnapshot(
            capturedAtMs = nowMs(),
            width = if (w > 0f) w else 1f,
            height = if (h > 0f) h else 1f,
            lines = lines,
        )
    }

    // ------------------------------------------------------------------ 截图

    suspend fun capture(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastFailureAt = nowMs()
            return null
        }
        return try {
            val started = nowMs()
            val shot = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
                captureLock.withLock {
                    withContext(Dispatchers.Main) { requestScreenshot() }
                }
            }
            if (shot == null) {
                lastFailureAt = nowMs()
                if (nowMs() - started >= CAPTURE_TIMEOUT_MS - 100) {
                    Log.w(TAG, "takeScreenshot 超时 ${CAPTURE_TIMEOUT_MS}ms，跳过本次截图")
                }
            }
            shot
        } catch (t: Throwable) {
            lastFailureAt = nowMs()
            Log.w(TAG, "takeScreenshot 异常: ${t.message}")
            null
        }
    }

    private suspend fun requestScreenshot(): Bitmap? = suspendCancellableCoroutine { cont ->
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val hb = result.hardwareBuffer
                        val software = try {
                            Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (t: Throwable) {
                            Log.w(TAG, "wrapHardwareBuffer 失败: ${t.message}")
                            null
                        } finally {
                            try {
                                hb.close()
                            } catch (_: Throwable) {
                            }
                        }
                        if (software == null) lastFailureAt = nowMs()
                        if (cont.isActive) cont.resume(software)
                    }

                    override fun onFailure(errorCode: Int) {
                        lastFailureAt = nowMs()
                        Log.w(TAG, "takeScreenshot 失败 code=$errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        } catch (t: Throwable) {
            lastFailureAt = nowMs()
            Log.w(TAG, "takeScreenshot 调用失败: ${t.message}")
            if (cont.isActive) cont.resume(null)
        }
    }
}

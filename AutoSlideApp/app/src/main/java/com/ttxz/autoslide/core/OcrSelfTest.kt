package com.ttxz.autoslide.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * OCR 模型自检。
 *
 * 模型是打包进 APK 的（`assets/mlkit-google-ocr-models/...` + `libmlkit_google_ocr_pipeline.so`），
 * 既不需要联网下载，也没有"模型管理/下载页"可看。想确认它在当前设备上真的能跑，
 * 就现场画一张写着「跳过广告」的图喂给识别器，看能不能识别出来。
 *
 * 这样做的好处：不依赖无障碍服务、不依赖截图权限，装完应用就能验证。
 */
object OcrSelfTest {

    data class Result(
        val ok: Boolean,
        val text: String,
        val error: String? = null,
    )

    /** 自检结果只跟设备/APK 有关，进程内缓存一份，避免每次开界面都重跑 */
    @Volatile
    var cached: Result? = null
        private set

    private const val SAMPLE = "跳过广告"
    private const val SAMPLE_ASCII = "AutoSlide OCR 1234"

    suspend fun run(force: Boolean = false): Result {
        cached?.let { if (!force) return it }
        return withContext(Dispatchers.Default) {
            var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null
            try {
                val bitmap = drawSample()
                recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitResult()
                val text = result.text?.trim().orEmpty()
                val ok = text.contains("跳") || text.contains("广告") ||
                    text.contains("1234") || text.contains("OCR", ignoreCase = true)
                Result(ok = ok, text = text, error = if (ok) null else "识别结果为空或不匹配").also {
                    cached = it
                }
            } catch (t: Throwable) {
                Result(false, "", t.message ?: t.javaClass.simpleName).also { cached = it }
            } finally {
                try {
                    recognizer?.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 画一张白底黑字的样张：一行中文 + 一行英文数字 */
    private fun drawSample(): Bitmap {
        val w = 760
        val h = 260
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        val chinese = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 84f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText(SAMPLE, 40f, 120f, chinese)

        val ascii = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 46f
        }
        canvas.drawText(SAMPLE_ASCII, 40f, 210f, ascii)
        return bitmap
    }
}

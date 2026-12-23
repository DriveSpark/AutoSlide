package com.ttxz.autoslide.core

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import com.ttxz.autoslide.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查更新：只读取 GitHub Releases 的公开 API，不上传任何本地数据。
 *
 * 版本判断优先取 Release 附件名里的 `-b<versionCode>-release.apk`，
 * 这样和本项目的版本号定义（app/build.gradle.kts）完全一致；
 * 若将来附件命名变化，则回退为对比语义化版本号（versionName）。
 */
object UpdateManager {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/DriveSpark/AutoSlide/releases/latest"

    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 8_000

    private val VERSION_CODE_IN_NAME = Regex("-b(\\d+)-release\\.apk$", RegexOption.IGNORE_CASE)
    private val VERSION_NAME_IN_NAME = Regex("-v([0-9]+(?:\\.[0-9]+)*)-", RegexOption.IGNORE_CASE)

    data class ReleaseInfo(
        val versionCode: Int,
        val versionName: String,
        val title: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val apkSize: Long,
        val releaseUrl: String,
    )

    class UpdateException(message: String) : Exception(message)

    /** 在主线程之外请求 GitHub API；没有新版本时返回 null。 */
    suspend fun checkLatestRelease(
        currentVersionCode: Int,
        currentVersionName: String,
    ): ReleaseInfo? = withContext(Dispatchers.IO) {
        val conn = URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "AutoSlide/$currentVersionName")
            conn.requestMethod = "GET"

            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw UpdateException("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").orEmpty()
            val assets = json.optJSONArray("assets")

            var apkName = ""
            var apkUrl = ""
            var apkSize = 0L
            if (assets != null) {
                var fallback: JSONObject? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name").orEmpty()
                    if (name.endsWith("-release.apk", ignoreCase = true)) {
                        apkName = name
                        apkUrl = a.optString("browser_download_url").orEmpty()
                        apkSize = a.optLong("size", 0L)
                        break
                    }
                    if (fallback == null && name.endsWith(".apk", ignoreCase = true)) {
                        fallback = a
                    }
                }
                if (apkUrl.isEmpty() && fallback != null) {
                    apkName = fallback.optString("name").orEmpty()
                    apkUrl = fallback.optString("browser_download_url").orEmpty()
                    apkSize = fallback.optLong("size", 0L)
                }
            }
            if (apkUrl.isEmpty()) throw UpdateException("Release 中没有找到 APK 安装包")

            val releaseCode = VERSION_CODE_IN_NAME.find(apkName)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val releaseName = VERSION_NAME_IN_NAME.find(apkName)?.groupValues?.get(1)
                ?: tag.removePrefix("v").ifBlank { "?" }

            val hasNewerCode = releaseCode > currentVersionCode
            val hasNewerName = releaseCode <= 0 && compareVersionNames(releaseName, currentVersionName) > 0
            if (!hasNewerCode && !hasNewerName) return@withContext null

            ReleaseInfo(
                versionCode = releaseCode,
                versionName = releaseName,
                title = json.optString("name").ifBlank { tag },
                notes = json.optString("body").orEmpty(),
                apkUrl = apkUrl,
                apkName = apkName,
                apkSize = apkSize,
                releaseUrl = json.optString("html_url").orEmpty(),
            )
        } finally {
            conn.disconnect()
        }
    }

    /** 下载队列入队；返回 DownloadManager 的任务 ID。 */
    fun enqueueDownload(ctx: Context, info: ReleaseInfo): Long {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        // 清理上一次未完成的同版本下载，避免重复堆积
        val oldId = Prefs.pendingUpdateId(ctx)
        if (oldId >= 0) runCatching { dm.remove(oldId) }

        val fileName = info.apkName.ifBlank {
            info.apkUrl.substringAfterLast('/').ifBlank { "AutoSlide-v${info.versionName}.apk" }
        }
        val req = DownloadManager.Request(Uri.parse(info.apkUrl)).apply {
            setTitle(ctx.getString(R.string.check_update_found_title, info.versionName))
            setDescription(ctx.getString(R.string.check_update_downloading))
            setMimeType("application/vnd.android.package-archive")
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
        }
        val id = dm.enqueue(req)
        Prefs.setPendingUpdateId(ctx, id)
        return id
    }

    data class DownloadProgress(
        val status: Int,
        val downloaded: Long,
        val total: Long,
    )

    /** 查询下载状态与进度；找不到任务时返回 null。 */
    fun queryDownload(ctx: Context, id: Long): DownloadProgress? {
        if (id < 0) return null
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        val cursor = dm.query(DownloadManager.Query().setFilterById(id)) ?: return null
        return cursor.use {
            if (!it.moveToFirst()) return null
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val downloaded = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
            ).coerceAtLeast(0L)
            val total = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
            )
            DownloadProgress(status, downloaded, total)
        }
    }

    /** 查询下载状态：SUCCESS / FAILED / PENDING / RUNNING / PAUSED / 或 -1（未找到） */
    fun downloadStatus(ctx: Context, id: Long): Int = queryDownload(ctx, id)?.status ?: -1

    /** 取消下载并清除待处理任务。 */
    fun cancelDownload(ctx: Context, id: Long) {
        if (id >= 0) {
            runCatching {
                val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.remove(id)
            }
        }
        clearPending(ctx)
    }

    /** 调起系统安装器；DownloadManager 提供的 content:// URI 已带临时读取授权。 */
    fun installDownloaded(ctx: Context, id: Long): Boolean {
        if (id < 0) return false
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return false
        val uri = dm.getUriForDownloadedFile(id) ?: return false
        val mime = "application/vnd.android.package-archive"
        // 新系统优先 ACTION_VIEW，旧接口 ACTION_INSTALL_PACKAGE 作为兜底
        val intents = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime),
            Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, mime),
        )
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(intent)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    fun clearPending(ctx: Context) = Prefs.setPendingUpdateId(ctx, -1L)

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format("%d KB", bytes / 1024L)
        bytes > 0 -> String.format("%d B", bytes)
        else -> "-"
    }

    /** 点号分段按数字比较，例如 1.0.10 > 1.0.7 */
    internal fun compareVersionNames(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}

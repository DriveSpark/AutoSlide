package com.ttxz.autoslide.core

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import com.ttxz.autoslide.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查更新：同时读取 GitHub Releases 与 Gitee Releases 的公开接口，不上传任何本地数据。
 *
 * 两路并发请求，按网络情况自动选择：
 *  - 只有一边可用（另一边超时/4xx/5xx）→ 直接用可用的一边；
 *  - 两边都可用但版本不同 → 取版本号更高的一边（避免 Gitee 同步滞后漏掉新版）；
 *  - 两边都可用且版本相同 → 取响应更快的一边（国内通常 Gitee，海外通常 GitHub）。
 *
 * Gitee Release 的 APK 上传在「附件（attach_files）」里，\`assets\` 里通常只有源码压缩包，
 * 因此拿到 release id 后还要查询一次 attach_files。
 *
 * 版本判断优先取 Release 附件名里的 \`-b<versionCode>-release.apk\`，
 * 这样和本项目的版本号定义（app/build.gradle.kts）完全一致；
 * 若将来附件命名变化，则回退为对比语义化版本号（versionName）。
 */
object UpdateManager {

    // 发行仓库：如果 Gitee 用户名和 GitHub 不一致，只改这一行即可
    private const val GITHUB_REPO = "DriveSpark/AutoSlide"
    private const val GITEE_REPO = "DriveSpark/AutoSlide"

    private const val GITHUB_LATEST_API =
        "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    private const val GITEE_LATEST_API =
        "https://gitee.com/api/v5/repos/$GITEE_REPO/releases/latest"
    private const val GITEE_RELEASE_API =
        "https://gitee.com/api/v5/repos/$GITEE_REPO/releases"
    private const val GITEE_WEB =
        "https://gitee.com/$GITEE_REPO"

    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 6_000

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
        /** 命中的更新源：\`GitHub\` 或 \`Gitee\` */
        val source: String,
    )

    class UpdateException(message: String) : Exception(message)

    private data class ApkAsset(
        val name: String,
        val url: String,
        val size: Long,
    )

    private data class SourceResult(
        val info: ReleaseInfo?,
        val elapsedMs: Long,
    )

    private data class Candidate(
        val source: String,
        val info: ReleaseInfo,
        val elapsedMs: Long,
    )

    /** 在主线程之外并发请求 GitHub / Gitee；没有新版本时返回 null。 */
    suspend fun checkLatestRelease(
        currentVersionCode: Int,
        currentVersionName: String,
    ): ReleaseInfo? = withContext(Dispatchers.IO) {
        val githubDeferred = async {
            runCatching { fetchGitHub(currentVersionCode, currentVersionName) }
        }
        val giteeDeferred = async {
            runCatching { fetchGitee(currentVersionCode, currentVersionName) }
        }
        val githubResult = githubDeferred.await()
        val giteeResult = giteeDeferred.await()

        val outcomes = listOfNotNull(githubResult.getOrNull(), giteeResult.getOrNull())
        if (outcomes.isEmpty()) {
            val githubError = githubResult.exceptionOrNull()?.message ?: "未知错误"
            val giteeError = giteeResult.exceptionOrNull()?.message ?: "未知错误"
            throw UpdateException("GitHub: $githubError；Gitee: $giteeError")
        }

        val candidates = buildList {
            githubResult.getOrNull()?.let { out ->
                out.info?.let { add(Candidate("GitHub", it, out.elapsedMs)) }
            }
            giteeResult.getOrNull()?.let { out ->
                out.info?.let { add(Candidate("Gitee", it, out.elapsedMs)) }
            }
        }
        if (candidates.isEmpty()) return@withContext null

        // 版本号高者优先；版本相同时选响应更快的源（国内通常 Gitee 更快）
        val chosen = candidates.reduce { best, cur ->
            when {
                isNewerRelease(cur.info, best.info) -> cur
                isNewerRelease(best.info, cur.info) -> best
                cur.elapsedMs < best.elapsedMs -> cur
                else -> best
            }
        }
        android.util.Log.i(
            "AutoSlideUpdate",
            "检查更新：候选=" + candidates.joinToString { "${it.source}(v${it.info.versionName}/${it.elapsedMs}ms)" } +
                " -> 选择 ${chosen.source}",
        )
        chosen.info
    }

    private fun fetchGitHub(
        currentVersionCode: Int,
        currentVersionName: String,
    ): SourceResult {
        val startedNs = System.nanoTime()
        val body = httpGetText(
            GITHUB_LATEST_API,
            accept = "application/vnd.github+json",
            userAgent = "AutoSlide/$currentVersionName",
        )
        val json = JSONObject(body)
        val tag = json.optString("tag_name").orEmpty()
        val asset = findApkAsset(json.optJSONArray("assets"))
            ?: throw UpdateException("Release 中没有找到 APK 安装包")
        return buildSourceResult(
            source = "GitHub",
            tag = tag,
            title = json.optString("name").ifBlank { tag },
            notes = json.optString("body").orEmpty(),
            releaseUrl = json.optString("html_url").ifBlank {
                "https://github.com/$GITHUB_REPO/releases/tag/$tag"
            },
            asset = asset,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
            startedNs = startedNs,
        )
    }

    private fun fetchGitee(
        currentVersionCode: Int,
        currentVersionName: String,
    ): SourceResult {
        val startedNs = System.nanoTime()
        val body = httpGetText(
            GITEE_LATEST_API,
            accept = "application/json",
            userAgent = "AutoSlide/$currentVersionName",
        )
        val json = JSONObject(body)
        val tag = json.optString("tag_name").orEmpty()
        val title = json.optString("name").ifBlank { tag }
        val notes = json.optString("body").orEmpty()
        val releaseId = json.optLong("id", 0L)
        val releaseUrl = json.optString("html_url").ifBlank {
            if (tag.isNotBlank()) "$GITEE_WEB/releases/tag/$tag" else "$GITEE_WEB/releases"
        }

        // Gitee 的 APK 通常作为附件上传，不在 assets（assets 里多是源码 zip/tar.gz）
        var asset = findApkAsset(json.optJSONArray("assets"))
        if (asset == null && releaseId > 0L) {
            val attachBody = httpGetText(
                "$GITEE_RELEASE_API/$releaseId/attach_files?per_page=100",
                accept = "application/json",
                userAgent = "AutoSlide/$currentVersionName",
            )
            asset = findApkAsset(JSONArray(attachBody))
        }
        if (asset == null) throw UpdateException("Release 中没有找到 APK 安装包")

        return buildSourceResult(
            source = "Gitee",
            tag = tag,
            title = title,
            notes = notes,
            releaseUrl = releaseUrl,
            asset = asset,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
            startedNs = startedNs,
        )
    }

    private fun buildSourceResult(
        source: String,
        tag: String,
        title: String,
        notes: String,
        releaseUrl: String,
        asset: ApkAsset,
        currentVersionCode: Int,
        currentVersionName: String,
        startedNs: Long,
    ): SourceResult {
        val releaseCode = VERSION_CODE_IN_NAME.find(asset.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val releaseName = VERSION_NAME_IN_NAME.find(asset.name)?.groupValues?.get(1)
            ?: tag.removePrefix("v").ifBlank { "?" }

        val hasNewerCode = releaseCode > currentVersionCode
        val hasNewerName = releaseCode <= 0 && compareVersionNames(releaseName, currentVersionName) > 0
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        if (!hasNewerCode && !hasNewerName) return SourceResult(null, elapsedMs)

        return SourceResult(
            info = ReleaseInfo(
                versionCode = releaseCode,
                versionName = releaseName,
                title = title,
                notes = notes,
                apkUrl = asset.url,
                apkName = asset.name,
                apkSize = asset.size,
                releaseUrl = releaseUrl,
                source = source,
            ),
            elapsedMs = elapsedMs,
        )
    }

    private fun findApkAsset(array: JSONArray?): ApkAsset? {
        if (array == null) return null
        var fallback: ApkAsset? = null
        for (i in 0 until array.length()) {
            val a = array.optJSONObject(i) ?: continue
            val name = a.optString("name").orEmpty()
            val rawUrl = a.optString("browser_download_url").orEmpty()
            if (rawUrl.isBlank()) continue
            val url = normalizeDownloadUrl(rawUrl)
            val item = ApkAsset(name, url, a.optLong("size", 0L))
            if (name.endsWith("-release.apk", ignoreCase = true)) return item
            if (fallback == null && name.endsWith(".apk", ignoreCase = true)) fallback = item
        }
        return fallback
    }

    private fun normalizeDownloadUrl(url: String): String =
        if (url.startsWith("http://") || url.startsWith("https://")) url
        else if (url.startsWith("/")) "https://gitee.com$url"
        else url

    private fun isNewerRelease(a: ReleaseInfo, b: ReleaseInfo): Boolean {
        if (a.versionCode > 0 || b.versionCode > 0) return a.versionCode > b.versionCode
        return compareVersionNames(a.versionName, b.versionName) > 0
    }

    private fun httpGetText(url: String, accept: String, userAgent: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Accept", accept)
            conn.setRequestProperty("User-Agent", userAgent)
            conn.requestMethod = "GET"
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw UpdateException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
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

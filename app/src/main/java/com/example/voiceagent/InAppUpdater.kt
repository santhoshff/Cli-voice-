package com.example.voiceagent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File

data class AppReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val htmlUrl: String
)

/**
 * Pure-JVM GitHub Release parser & version comparison helpers for in-app OTA updates.
 */
object InAppUpdateProtocol {
    const val DEFAULT_RELEASE_API = "https://api.github.com/repos/santhoshff/Cli-voice-/releases/latest"

    fun extractVersionCode(tagName: String): Int? {
        val clean = tagName.trim().removePrefix("v").removePrefix("V")
        if (clean.isEmpty()) return null
        val dotParts = clean.split('.')
        return dotParts.lastOrNull()?.toIntOrNull()
    }

    fun parseLatestRelease(rawJson: String): AppReleaseInfo? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        if (root.optBoolean("draft", false)) return null
        val tagName = root.optString("tag_name").trim()
        val versionCode = extractVersionCode(tagName) ?: return null
        val versionName = tagName.removePrefix("v").removePrefix("V").ifBlank { root.optString("name", tagName) }
        val notes = root.optString("body").trim()
        val htmlUrl = root.optString("html_url").trim()

        val assets = root.optJSONArray("assets") ?: return null
        var apkUrl = ""
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (name.endsWith(".apk", ignoreCase = true)) {
                apkUrl = asset.optString("browser_download_url").trim()
                if (apkUrl.isNotEmpty()) break
            }
        }
        if (apkUrl.isEmpty()) return null

        return AppReleaseInfo(
            versionCode = versionCode,
            versionName = versionName,
            releaseNotes = notes,
            apkDownloadUrl = apkUrl,
            htmlUrl = htmlUrl
        )
    }

    fun isUpdateAvailable(currentVersionCode: Int, remote: AppReleaseInfo?): Boolean =
        remote != null && remote.versionCode > currentVersionCode
}

/**
 * Checks GitHub Releases directly inside the app, downloads newer APKs with progress,
 * and triggers Android's package installer via [FileProvider].
 */
object InAppUpdater {
    suspend fun checkForUpdate(
        currentVersionCode: Int,
        releaseApiUrl: String = InAppUpdateProtocol.DEFAULT_RELEASE_API,
        client: OkHttpClient = SharedHttp.client
    ): Result<AppReleaseInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(releaseApiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "CliVoice-Android")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (resp.code == 404) return@use null
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Update check HTTP ${resp.code}")
                }
                val parsed = InAppUpdateProtocol.parseLatestRelease(body)
                if (InAppUpdateProtocol.isUpdateAvailable(currentVersionCode, parsed)) parsed else null
            }
        }
    }

    suspend fun downloadUpdateApk(
        context: Context,
        apkUrl: String,
        client: OkHttpClient = SharedHttp.client,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "cli-voice-update.apk")
            val tmpFile = File(updatesDir, "cli-voice-update.apk.part")

            val req = Request.Builder()
                .url(apkUrl)
                .header("User-Agent", "CliVoice-Android")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Download failed: HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("Empty APK response")
                val totalBytes = body.contentLength()
                body.byteStream().use { input ->
                    tmpFile.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        var copied = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            copied += read
                            if (totalBytes > 0) {
                                onProgress((copied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            onProgress(1f)
            outFile
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permIntent)
            return "Allow 'Install unknown apps' once, then tap Install Update again."
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(installIntent)
        return null
    }
}

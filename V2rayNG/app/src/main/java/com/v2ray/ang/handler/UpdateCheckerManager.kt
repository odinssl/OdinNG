package com.v2ray.ang.handler

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.CheckUpdateResult
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class OdinUpdateManifest(
    val version: String? = null,
    val versionCode: Int? = null,
    val notes: String? = null,
    val apks: Map<String, String>? = null,
    val downloadUrl: String? = null,
)

object UpdateCheckerManager {
    private const val MAX_MANIFEST_BYTES = 64 * 1024
    private const val BUFFER_SIZE = 4 * 1024
    private val digitsRegex = Regex("\\d+")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun checkForUpdate(includePreRelease: Boolean = false): CheckUpdateResult = withContext(Dispatchers.IO) {
        val url = AppConfig.APP_UPDATE_JSON_URL
        val response = fetchManifestJson(url)
            ?: throw IllegalStateException("Failed to fetch update manifest")

        val manifest = JsonUtil.fromJsonSafe(response, OdinUpdateManifest::class.java)
            ?: throw IllegalStateException("Invalid update manifest format")

        val latestVersion = manifest.version?.trim()?.removePrefix("v").orEmpty()
        if (latestVersion.isEmpty()) {
            return@withContext CheckUpdateResult(hasUpdate = false)
        }

        val currentVersion = BuildConfig.VERSION_NAME.trim().removePrefix("v")
        val versionDiff = compareVersions(latestVersion, currentVersion)
        val hasNewerVersionCode = manifest.versionCode != null && manifest.versionCode > BuildConfig.VERSION_CODE
        val hasUpdate = versionDiff > 0 || (versionDiff == 0 && hasNewerVersionCode)

        LogUtil.i(
            AppConfig.TAG,
            "Update check: remote=$latestVersion (${manifest.versionCode}), current=$currentVersion (${BuildConfig.VERSION_CODE}), hasUpdate=$hasUpdate"
        )

        if (!hasUpdate) {
            return@withContext CheckUpdateResult(
                hasUpdate = false,
                latestVersion = latestVersion
            )
        }

        val downloadUrl = resolveDownloadUrl(manifest, Build.SUPPORTED_ABIS.toList())
            ?: throw IllegalStateException("No valid APK download URL found")

        CheckUpdateResult(
            hasUpdate = true,
            latestVersion = latestVersion,
            releaseNotes = manifest.notes?.trim(),
            downloadUrl = downloadUrl,
            isPreRelease = false
        )
    }

    /**
     * Starts downloading the update APK via Android DownloadManager (saving to Downloads),
     * falling back to opening the HTTPS URL in the browser if DownloadManager is unavailable.
     */
    fun startApkDownload(context: Context, downloadUrl: String, version: String?): Boolean {
        val parsed = downloadUrl.toHttpUrlOrNull()
        if (parsed == null || parsed.scheme != "https") {
            return false
        }

        val fileName = parsed.pathSegments.lastOrNull()
            ?.takeIf { it.endsWith(".apk", ignoreCase = true) && !it.contains("..") && !it.contains('/') }
            ?: "Odin-v2rayNG-v${version.orEmpty().ifBlank { "latest" }}.apk"

        return try {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            if (dm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val request = DownloadManager.Request(Uri.parse(downloadUrl))
                    .setTitle(fileName)
                    .setDescription("Odin v2rayNG ${version?.let { "v$it" }.orEmpty()}".trim())
                    .setMimeType("application/vnd.android.package-archive")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                dm.enqueue(request)
                true
            } else {
                Utils.openUri(context, downloadUrl)
                false
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "DownloadManager enqueue failed, falling back to browser", e)
            Utils.openUri(context, downloadUrl)
            false
        }
    }

    private fun fetchManifestJson(url: String): String? {
        val direct = fetchDirectBounded(url)
        if (!direct.isNullOrBlank()) return direct

        // Fallback through local HTTP proxy when VPN/proxy is active and direct access fails.
        val httpPort = SettingsManager.getHttpPort()
        val proxyUsername = SettingsManager.getSocksUsername()
        val proxyPassword = SettingsManager.getSocksPassword()
        return HttpUtil.getUrlContent(
            UrlContentRequest(
                url = url,
                timeout = 8000,
                httpPort = httpPort,
                proxyUsername = proxyUsername,
                proxyPassword = proxyPassword
            )
        )?.take(MAX_MANIFEST_BYTES)
    }

    private fun fetchDirectBounded(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https") return null

        return try {
            val request = Request.Builder()
                .url(parsed)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(BUFFER_SIZE)
                var total = 0
                body.byteStream().use { input ->
                    while (total < MAX_MANIFEST_BYTES) {
                        val count = input.read(buffer, 0, minOf(buffer.size, MAX_MANIFEST_BYTES - total))
                        if (count <= 0) break
                        out.write(buffer, 0, count)
                        total += count
                    }
                }
                String(out.toByteArray(), StandardCharsets.UTF_8)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Direct update manifest fetch failed", e)
            null
        }
    }

    private fun compareVersions(version1: String, version2: String): Int {
        val parts1 = digitsRegex.findAll(version1).map { it.value.toIntOrNull() ?: 0 }.toList()
        val parts2 = digitsRegex.findAll(version2).map { it.value.toIntOrNull() ?: 0 }.toList()
        val count = maxOf(parts1.size, parts2.size)
        for (i in 0 until count) {
            val n1 = parts1.getOrElse(i) { 0 }
            val n2 = parts2.getOrElse(i) { 0 }
            if (n1 != n2) return n1 - n2
        }
        return 0
    }

    private fun resolveDownloadUrl(manifest: OdinUpdateManifest, supportedAbis: List<String>): String? {
        val apksMap = manifest.apks.orEmpty()
        var chosen: String? = manifest.downloadUrl?.takeIf { it.isNotBlank() }

        if (chosen.isNullOrBlank()) {
            chosen = apksMap.entries.firstOrNull { it.key.equals("universal", ignoreCase = true) }?.value
        }
        if (chosen.isNullOrBlank()) {
            for (abi in supportedAbis) {
                val match = apksMap.entries.firstOrNull { it.key.equals(abi, ignoreCase = true) }?.value
                if (!match.isNullOrBlank()) {
                    chosen = match
                    break
                }
            }
        }
        if (chosen.isNullOrBlank()) {
            chosen = apksMap.values.firstOrNull { it.isNotBlank() }
        }
        val raw = chosen?.trim().orEmpty()
        if (raw.isEmpty()) return null

        val resolved = if (raw.startsWith("https://", ignoreCase = true)) {
            raw
        } else if (raw.startsWith("http://", ignoreCase = true) || raw.contains("..")) {
            return null
        } else {
            val cleanRelative = raw.trimStart('/')
            "${AppConfig.APP_UPDATE_BASE_URL}$cleanRelative"
        }

        val parsed = resolved.toHttpUrlOrNull() ?: return null
        return if (parsed.scheme == "https") parsed.toString() else null
    }
}

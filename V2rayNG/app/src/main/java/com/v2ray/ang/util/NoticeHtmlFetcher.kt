package com.v2ray.ang.util

import androidx.core.text.HtmlCompat
import com.v2ray.ang.AppConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

sealed interface NoticeFetchResult {
    data object NotConfigured : NoticeFetchResult
    data class Success(val text: String) : NoticeFetchResult
    data class Error(val detail: String?) : NoticeFetchResult
}

/**
 * Fetches an HTML notice page over HTTP(S) and extracts plain text safely for display in Compose.
 */
object NoticeHtmlFetcher {
    private const val MAX_RESPONSE_BYTES = 512 * 1024
    private const val BUFFER_SIZE = 8 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val headRegex = Regex("<head\\b[^>]*>.*?</head>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val scriptRegex = Regex("<script\\b[^>]*>.*?</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val styleRegex = Regex("<style\\b[^>]*>.*?</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val noscriptRegex = Regex("<noscript\\b[^>]*>.*?</noscript>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val blankLinesRegex = Regex("\n{3,}")

    suspend fun fetchNoticeText(rawUrl: String): NoticeFetchResult {
        val trimmedUrl = rawUrl.trim()
        if (trimmedUrl.isEmpty()) {
            return NoticeFetchResult.NotConfigured
        }

        val parsedUrl = trimmedUrl.toHttpUrlOrNull()
        if (parsedUrl == null || (parsedUrl.scheme != "https" && parsedUrl.scheme != "http")) {
            return NoticeFetchResult.Error("Invalid URL")
        }

        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(parsedUrl)
                    .header("Accept", "text/html, text/plain;q=0.9")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext NoticeFetchResult.Error("HTTP ${response.code}")
                    }
                    val body = response.body
                    val charset = body.contentType()?.charset(StandardCharsets.UTF_8) ?: StandardCharsets.UTF_8
                    val bytes = readBoundedBytes(body.byteStream(), MAX_RESPONSE_BYTES)
                    val rawHtml = String(bytes, charset)
                    val plainText = extractReadableText(rawHtml)
                    NoticeFetchResult.Success(plainText)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to fetch notice HTML", e)
                NoticeFetchResult.Error(e.message)
            }
        }
    }

    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buffer.size, maxBytes - total)
            val count = input.read(buffer, 0, toRead)
            if (count <= 0) break
            out.write(buffer, 0, count)
            total += count
        }
        return out.toByteArray()
    }

    private fun extractReadableText(html: String): String {
        val cleaned = html
            .replace(headRegex, "")
            .replace(scriptRegex, "")
            .replace(styleRegex, "")
            .replace(noscriptRegex, "")
        val decoded = HtmlCompat.fromHtml(cleaned, HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
        return decoded
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .replace(blankLinesRegex, "\n\n")
            .trim()
    }
}

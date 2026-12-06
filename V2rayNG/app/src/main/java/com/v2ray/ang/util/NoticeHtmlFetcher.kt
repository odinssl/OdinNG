package com.v2ray.ang.util

import android.graphics.Typeface
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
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

data class NoticeStyleRange(
    val start: Int,
    val end: Int,
    val isBold: Boolean = false,
    val isItalic: Boolean = false,
    val isUnderline: Boolean = false,
    val relativeSize: Float? = null,
    val colorInt: Int? = null,
)

data class NoticeDocument(
    val text: String,
    val isRtl: Boolean,
    val spans: List<NoticeStyleRange>,
)

sealed interface NoticeFetchResult {
    data object NotConfigured : NoticeFetchResult
    data class Success(val document: NoticeDocument) : NoticeFetchResult
    data class Error(val detail: String?) : NoticeFetchResult
}

/**
 * Fetches an HTML notice page over HTTP(S) and converts safe text/formatting tags
 * into a lightweight style document for Compose rendering (no WebView or script execution).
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
    private val dirRtlRegex = Regex("""dir\s*=\s*["']?rtl["']?""", RegexOption.IGNORE_CASE)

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
                    val document = parseHtmlDocument(rawHtml)
                    NoticeFetchResult.Success(document)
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

    private fun parseHtmlDocument(html: String): NoticeDocument {
        val hasRtlAttribute = dirRtlRegex.containsMatchIn(html)
        val cleaned = html
            .replace(headRegex, "")
            .replace(scriptRegex, "")
            .replace(styleRegex, "")
            .replace(noscriptRegex, "")

        val spanned: Spanned = HtmlCompat.fromHtml(cleaned, HtmlCompat.FROM_HTML_MODE_COMPACT)
        val rawText = spanned.toString()

        // Trim leading and trailing whitespace while keeping span offsets aligned.
        var trimStart = 0
        var trimEnd = rawText.length
        while (trimStart < trimEnd && rawText[trimStart].isWhitespace()) trimStart++
        while (trimEnd > trimStart && rawText[trimEnd - 1].isWhitespace()) trimEnd--

        val trimmedText = rawText.substring(trimStart, trimEnd)
        val styleRanges = mutableListOf<NoticeStyleRange>()

        for (span in spanned.getSpans(trimStart, trimEnd, Any::class.java)) {
            val start = (spanned.getSpanStart(span) - trimStart).coerceIn(0, trimmedText.length)
            val end = (spanned.getSpanEnd(span) - trimStart).coerceIn(0, trimmedText.length)
            if (start >= end) continue

            when (span) {
                is StyleSpan -> {
                    val isBold = span.style == Typeface.BOLD || span.style == Typeface.BOLD_ITALIC
                    val isItalic = span.style == Typeface.ITALIC || span.style == Typeface.BOLD_ITALIC
                    if (isBold || isItalic) {
                        styleRanges += NoticeStyleRange(start = start, end = end, isBold = isBold, isItalic = isItalic)
                    }
                }
                is UnderlineSpan -> {
                    styleRanges += NoticeStyleRange(start = start, end = end, isUnderline = true)
                }
                is RelativeSizeSpan -> {
                    styleRanges += NoticeStyleRange(start = start, end = end, relativeSize = span.sizeChange)
                }
                is ForegroundColorSpan -> {
                    styleRanges += NoticeStyleRange(start = start, end = end, colorInt = span.foregroundColor)
                }
            }
        }

        val isRtl = hasRtlAttribute || containsRtlCharacters(trimmedText)
        return NoticeDocument(
            text = trimmedText,
            isRtl = isRtl,
            spans = styleRanges,
        )
    }

    private fun containsRtlCharacters(text: String): Boolean {
        for (ch in text) {
            val directionality = Character.getDirectionality(ch)
            if (directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
                directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
            ) {
                return true
            }
        }
        return false
    }
}

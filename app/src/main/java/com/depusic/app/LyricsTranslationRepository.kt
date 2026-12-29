package com.depusic.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal sealed interface LyricsTranslationResult {
    data class Translated(
        val text: String,
        val sourceLanguage: String?
    ) : LyricsTranslationResult

    data object EmptyInput : LyricsTranslationResult

    data class Failed(
        val message: String,
        val retryAfterSeconds: Long? = null
    ) : LyricsTranslationResult
}

/**
 * Translates lyric text while preserving line breaks so translated lines can
 * remain associated with their original lyric lines in every display mode.
 *
 * The Google web translation endpoint used here is an unofficial endpoint;
 * callers must handle failures and must never treat a missing result as a
 * valid translation.
 */
internal object LyricsTranslationRepository {
    private const val BASE_URL = "https://translate.googleapis.com/translate_a/single"
    private const val TARGET_LANGUAGE = "fa"
    private const val MAX_INPUT_CHARS = 50_000
    private const val MAX_CHUNK_CHARS = 3_000
    private const val MAX_CONTEXT_LINES = 8

    suspend fun translateToPersian(
        lyrics: String,
        targetLanguage: String = TARGET_LANGUAGE
    ): LyricsTranslationResult = withContext(Dispatchers.IO) {
        val normalized = lyrics.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isBlank()) return@withContext LyricsTranslationResult.EmptyInput
        if (normalized.length > MAX_INPUT_CHARS) {
            return@withContext LyricsTranslationResult.Failed(
                "Lyrics are too long to translate safely."
            )
        }
        if (!targetLanguage.matches(Regex("[a-z]{2,3}(-[A-Z]{2})?"))) {
            return@withContext LyricsTranslationResult.Failed(
                "The requested translation language is not supported."
            )
        }

        val chunks = splitPreservingLines(normalized, MAX_CHUNK_CHARS)
        val translatedChunks = ArrayList<String>(chunks.size)
        var detectedLanguage: String? = null

        for (chunk in chunks) {
            val result = translateChunk(chunk, targetLanguage)
            when (result) {
                is ChunkResult.Success -> {
                    translatedChunks += result.text
                    if (detectedLanguage == null) detectedLanguage = result.sourceLanguage
                }
                is ChunkResult.Failure -> {
                    return@withContext LyricsTranslationResult.Failed(
                        result.message,
                        result.retryAfterSeconds
                    )
                }
            }
        }

        val translated = translatedChunks.joinToString("\n").trim()
        if (translated.isBlank()) {
            LyricsTranslationResult.Failed("The translation service returned an empty result.")
        } else {
            LyricsTranslationResult.Translated(translated, detectedLanguage)
        }
    }

    /**
     * Translates synchronized lyric lines independently so each result keeps
     * the exact index of its source timestamp. Blank source lines are retained.
     * The cap prevents unexpectedly large songs from generating excessive requests.
     */
    /**
     * Mirrors the web player's translation strategy: translate small groups
     * of timestamped lines together, then validate that every source line has
     * exactly one translated counterpart before returning aligned data.
     */
    suspend fun translateLinesToPersian(
        lines: List<String>,
        targetLanguage: String = TARGET_LANGUAGE
    ): LyricsTranslationResult = withContext(Dispatchers.IO) {
        if (lines.isEmpty() || lines.all { it.isBlank() }) {
            return@withContext LyricsTranslationResult.EmptyInput
        }
        if (lines.size > 160 || lines.sumOf { it.length } > MAX_INPUT_CHARS) {
            return@withContext LyricsTranslationResult.Failed(
                "There are too many lyric lines to translate while preserving synchronization."
            )
        }
        if (!targetLanguage.matches(Regex("[a-z]{2,3}(-[A-Z]{2})?"))) {
            return@withContext LyricsTranslationResult.Failed(
                "The requested translation language is not supported."
            )
        }

        val normalizedLines = lines.map { it.replace("\r\n", "\n").replace('\r', '\n').trim() }
        val translatedLines = ArrayList<String>(normalizedLines.size)
        var detectedLanguage: String? = null
        var cursor = 0

        while (cursor < normalizedLines.size) {
            val chunkStart = cursor
            var nonBlankCount = 0
            var chunkChars = 0

            // Keep each request contextual without making it excessively large.
            // Blank lines are retained but do not consume the context-line budget.
            while (cursor < normalizedLines.size) {
                val line = normalizedLines[cursor]
                if (line.isBlank()) {
                    // Never combine separate lyric stanzas in one translation request.
                    // Even short stanzas stay independent to avoid mixing unrelated context.
                    if (nonBlankCount > 0) break
                    cursor++
                    continue
                }
                if (nonBlankCount >= MAX_CONTEXT_LINES ||
                    (nonBlankCount > 0 && chunkChars + line.length > MAX_CHUNK_CHARS)
                ) {
                    break
                }
                nonBlankCount++
                chunkChars += line.length
                cursor++
            }

            val sourceChunk = normalizedLines.subList(chunkStart, cursor)
            val nonBlankChunk = sourceChunk.mapIndexedNotNull { index, line ->
                line.takeIf { it.isNotBlank() }?.let { index to it }
            }
            if (nonBlankChunk.isEmpty()) {
                translatedLines.addAll(sourceChunk.map { "" })
                continue
            }

            // Let the service detect the source language independently for each
            // small group. Lyrics can contain multiple languages or quoted phrases.
            val result = translateChunk(
                nonBlankChunk.joinToString("\n") { it.second },
                targetLanguage
            )
            when (result) {
                is ChunkResult.Success -> {
                    val returnedLines = result.text
                        .replace("\r\n", "\n")
                        .replace('\r', '\n')
                        .split('\n')
                    val translatedChunk = MutableList(sourceChunk.size) { "" }
                    if (returnedLines.size == nonBlankChunk.size && returnedLines.all { it.isNotBlank() }) {
                        nonBlankChunk.forEachIndexed { translatedIndex, sourcePair ->
                            translatedChunk[sourcePair.first] = returnedLines[translatedIndex].trim()
                        }
                    } else {
                        // If the service merges or splits line breaks, retry only this
                        // small group one line at a time instead of failing the whole song.
                        // This fallback sacrifices some context only for the affected group
                        // and keeps every translated result attached to its original line.
                        val fallbackSourceLanguage = result.sourceLanguage?.takeIf {
                            it.matches(Regex("[a-z]{2,3}(-[A-Z]{2})?"))
                        }
                        val fallbackPairs = ArrayList<List<Pair<Int, String>>>()
                        var fallbackCursor = 0
                        while (fallbackCursor < nonBlankChunk.size) {
                            val first = nonBlankChunk[fallbackCursor]
                            val next = nonBlankChunk.getOrNull(fallbackCursor + 1)
                            if (next != null && next.first == first.first + 1) {
                                fallbackPairs += listOf(first, next)
                                fallbackCursor += 2
                            } else {
                                fallbackPairs += listOf(first)
                                fallbackCursor++
                            }
                        }
                        for (fallbackPair in fallbackPairs) {
                            // Retry in pairs only when the source lines are adjacent.
                            // A blank source line marks a stanza boundary and is never crossed.
                            val pairResult = translateChunk(
                                fallbackPair.joinToString("\n") { it.second },
                                targetLanguage,
                                fallbackSourceLanguage
                            )
                            when (pairResult) {
                                is ChunkResult.Success -> {
                                    val pairLines = pairResult.text
                                        .replace("\r\n", "\n")
                                        .replace('\r', '\n')
                                        .split('\n')
                                    if (pairLines.size == fallbackPair.size &&
                                        pairLines.all { it.isNotBlank() }
                                    ) {
                                        fallbackPair.forEachIndexed { index, sourcePair ->
                                            translatedChunk[sourcePair.first] = pairLines[index].trim()
                                        }
                                        continue
                                    }
                                }
                                is ChunkResult.Failure -> {
                                    return@withContext LyricsTranslationResult.Failed(
                                        pairResult.message,
                                        pairResult.retryAfterSeconds
                                    )
                                }
                            }

                            // If even the two-line retry changes line structure,
                            // fall back to individual lines as the final alignment guard.
                            for ((sourceIndex, sourceLine) in fallbackPair) {
                                when (val fallback = translateChunk(
                                    sourceLine,
                                    targetLanguage,
                                    fallbackSourceLanguage
                                )) {
                                    is ChunkResult.Success -> {
                                        val fallbackLine = fallback.text
                                            .replace("\r\n", " ")
                                            .replace('\r', ' ')
                                            .replace('\n', ' ')
                                            .replace(Regex("\\s+"), " ")
                                            .trim()
                                        if (fallbackLine.isBlank()) {
                                            return@withContext LyricsTranslationResult.Failed(
                                                "The translation service returned an empty line. Please retry."
                                            )
                                        }
                                        translatedChunk[sourceIndex] = fallbackLine
                                    }
                                    is ChunkResult.Failure -> {
                                        return@withContext LyricsTranslationResult.Failed(
                                            fallback.message,
                                            fallback.retryAfterSeconds
                                        )
                                    }
                                }
                            }
                        }
                    }
                    translatedLines.addAll(translatedChunk)
                    if (detectedLanguage == null) {
                        detectedLanguage = result.sourceLanguage?.takeIf {
                            it.matches(Regex("[a-z]{2,3}(-[A-Z]{2})?"))
                        }
                    }
                }
                is ChunkResult.Failure -> {
                    return@withContext LyricsTranslationResult.Failed(
                        result.message,
                        result.retryAfterSeconds
                    )
                }
            }
        }

        if (translatedLines.size != lines.size || translatedLines.all { it.isBlank() }) {
            LyricsTranslationResult.Failed("Could not preserve one-to-one lyric translation alignment.")
        } else {
            LyricsTranslationResult.Translated(translatedLines.joinToString("\n"), detectedLanguage)
        }
    }

    private const val MAX_RESPONSE_CHARS = 1_000_000

    private class TranslationResponseTooLargeException : java.io.IOException()

    private sealed interface ChunkResult {
        data class Success(val text: String, val sourceLanguage: String?) : ChunkResult
        data class Failure(val message: String, val retryAfterSeconds: Long? = null) : ChunkResult
    }

    // Serialize requests across concurrent translation jobs and leave a small
    // gap between requests to reduce bursts against the unofficial endpoint.
    private val requestMutex = Mutex()
    private var lastRequestAtMs = 0L
    private const val MIN_REQUEST_INTERVAL_MS = 350L
    private const val MAX_CACHED_CHUNKS = 128

    // A small in-memory LRU avoids retranslating identical chorus/refrain chunks
    // across tracks or overlapping UI requests. Only successful results are kept.
    // Access is serialized by requestMutex; the cache is discarded with the process.
    private val successfulChunkCache =
        object : LinkedHashMap<String, ChunkResult.Success>(MAX_CACHED_CHUNKS, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ChunkResult.Success>?
            ): Boolean = size > MAX_CACHED_CHUNKS
        }

    private fun chunkCacheKey(text: String, targetLanguage: String, sourceLanguage: String?): String {
        val effectiveSource = sourceLanguage
            ?.takeIf { it.matches(Regex("[a-z]{2,3}(-[A-Z]{2})?")) }
            ?: "auto"
        val payload = "$targetLanguage|$effectiveSource|$text"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private suspend fun translateChunk(
        text: String,
        targetLanguage: String,
        sourceLanguage: String? = null
    ): ChunkResult {
        val firstAttempt = performRateLimitedRequest(text, targetLanguage, sourceLanguage)
        val retryDelaySeconds = (firstAttempt as? ChunkResult.Failure)
            ?.retryAfterSeconds
            ?.takeIf { it in 1L..15L }
            ?: return firstAttempt

        // Retry a single HTTP 429 only when the server supplies a short,
        // explicit Retry-After value. Never create an unbounded retry loop.
        delay(retryDelaySeconds * 1_000L)
        return performRateLimitedRequest(text, targetLanguage, sourceLanguage)
    }

    private suspend fun performRateLimitedRequest(
        text: String,
        targetLanguage: String,
        sourceLanguage: String?
    ): ChunkResult = requestMutex.withLock {
        val cacheKey = chunkCacheKey(text, targetLanguage, sourceLanguage)
        successfulChunkCache[cacheKey]?.let { return@withLock it }

        val now = System.currentTimeMillis()
        val waitMs = (MIN_REQUEST_INTERVAL_MS - (now - lastRequestAtMs)).coerceAtLeast(0L)
        if (waitMs > 0L) delay(waitMs)
        lastRequestAtMs = System.currentTimeMillis()

        val result = translateChunkBlocking(text, targetLanguage, sourceLanguage)
        if (result is ChunkResult.Success) {
            successfulChunkCache[cacheKey] = result
        }
        result
    }

    private fun translateChunkBlocking(
        text: String,
        targetLanguage: String,
        sourceLanguage: String? = null
    ): ChunkResult {
        var connection: HttpURLConnection? = null
        return try {
            val query = buildString {
                append("client=gtx&sl=")
                append(
                    encode(
                        sourceLanguage?.takeIf { it.matches(Regex("[a-z]{2,3}(-[A-Z]{2})?")) }
                            ?: "auto"
                    )
                )
                append("&tl=")
                append(encode(targetLanguage))
                append("&dt=t&q=")
                append(encode(text))
            }
            connection = (URL("$BASE_URL?$query").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Depusic/1.0.0")
            }

            val code = connection.responseCode
            if (code == 429) {
                return ChunkResult.Failure(
                    "The translation service is rate-limiting requests. Please try again later.",
                    parseRetryAfterSeconds(connection.getHeaderField("Retry-After"))
                )
            }
            if (code !in 200..299) {
                return ChunkResult.Failure("Translation service returned HTTP $code.")
            }
            val contentType = connection.contentType.orEmpty()
            if (!contentType.contains("json", ignoreCase = true)) {
                return ChunkResult.Failure("Translation service returned an unexpected response.")
            }

            val body = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val output = StringBuilder()
                val buffer = CharArray(8_192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (output.length + count > MAX_RESPONSE_CHARS) {
                        throw TranslationResponseTooLargeException()
                    }
                    output.append(buffer, 0, count)
                }
                output.toString()
            }
            val root = JSONArray(body)
            val segments = root.optJSONArray(0)
                ?: return ChunkResult.Failure("Translation response did not contain translated text.")
            val rawTranslated = buildString {
                for (index in 0 until segments.length()) {
                    val segment = segments.optJSONArray(index) ?: continue
                    val value = segment.optString(0)
                    if (value != "null") append(value)
                }
            }.trim()
            val translated = if (targetLanguage == TARGET_LANGUAGE) {
                normalizePersianTypography(rawTranslated)
            } else {
                rawTranslated
            }
            if (translated.isBlank()) {
                return ChunkResult.Failure("Translation service returned an empty result.")
            }
            ChunkResult.Success(translated, root.optString(2).takeUnless {
                it.isBlank() || it == "null"
            })
        } catch (_: TranslationResponseTooLargeException) {
            ChunkResult.Failure("Translation response was too large.")
        } catch (_: java.net.SocketTimeoutException) {
            ChunkResult.Failure("Translation request timed out. Check your connection and retry.")
        } catch (_: java.io.IOException) {
            ChunkResult.Failure("Could not connect to the translation service.")
        } catch (_: Exception) {
            ChunkResult.Failure("Could not read the translation response.")
        } finally {
            connection?.disconnect()
        }
    }

    private fun splitPreservingLines(text: String, maxChars: Int): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        for (line in text.split('\n')) {
            var remaining = line
            while (remaining.length > maxChars) {
                val splitAt = remaining.lastIndexOf(' ', maxChars).takeIf { it > 0 } ?: maxChars
                if (current.isNotEmpty()) {
                    result += current.toString()
                    current.setLength(0)
                }
                result += remaining.substring(0, splitAt)
                remaining = remaining.substring(splitAt).trimStart()
            }
            val required = remaining.length + if (current.isEmpty()) 0 else 1
            if (current.length + required > maxChars && current.isNotEmpty()) {
                result += current.toString()
                current.setLength(0)
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(remaining)
        }
        if (current.isNotEmpty()) result += current.toString()
        return result
    }

    /**
     * Applies conservative Persian-script and punctuation normalization only.
     * It does not rewrite wording, interpret the song, or alter source lyrics.
     */
    private fun normalizePersianTypography(text: String): String =
        text
            .replace('ي', 'ی')
            .replace('ى', 'ی')
            .replace('ك', 'ک')
            .replace("\u0640", "")
            .split('\n')
            .joinToString("\n") { line ->
                line
                    .replace(Regex("[ \\t]+([،؛؟])"), "$1")
                    .replace(Regex("([،؛؟])(?=\\S)"), "$1 ")
                    .trim()
            }

    private fun parseRetryAfterSeconds(value: String?): Long? {
        val header = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val numericSeconds = header.toLongOrNull()
        if (numericSeconds != null) {
            return numericSeconds.coerceIn(1L, 300L)
        }

        // HTTP also permits Retry-After as an RFC 1123 date, not only seconds.
        val retryAtMs = runCatching {
            ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
        }.getOrNull() ?: return null
        val remainingMs = retryAtMs - System.currentTimeMillis()
        if (remainingMs <= 0L) return null
        return ((remainingMs + 999L) / 1_000L).coerceIn(1L, 300L)
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}

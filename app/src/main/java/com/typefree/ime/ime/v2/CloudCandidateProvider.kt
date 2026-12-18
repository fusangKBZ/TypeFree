package com.typefree.ime.ime.v2

import com.google.gson.JsonParser
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Optional Cloud Candidate SPI (ADR-004, default OFF via [NoOpCloudCandidateProvider]).
 *
 * Strict privacy invariants:
 * - Never invoked when [incognito] is true or in password/sensitive editors.
 * - Transmits ONLY a sanitized ASCII pinyin string and at most one single Hanzi tail character.
 * - Enforces a hard `<= 180ms` timeout cap so typing latency never degrades.
 */
interface CloudCandidateProvider {
    suspend fun fetchCandidates(
        sanitizedPinyin: String,
        tailChar: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        incognito: Boolean = false
    ): List<String>

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 180L
        const val HARD_MAX_TIMEOUT_MS: Long = 180L
    }
}

/**
 * Default-off no-op cloud candidate provider (ADR-004: pure on-device by default).
 */
object NoOpCloudCandidateProvider : CloudCandidateProvider {
    override suspend fun fetchCandidates(
        sanitizedPinyin: String,
        tailChar: String,
        timeoutMs: Long,
        incognito: Boolean
    ): List<String> = emptyList()
}

/**
 * Opt-in OkHttp cloud candidate provider enforcing strict payload sanitization, hard 180ms timeout,
 * and unconditional incognito / password hard-blocking.
 */
class HttpCloudCandidateProvider(
    private val endpointUrlProvider: () -> String,
    private val apiKeyProvider: () -> String = { "" },
    private val enabledProvider: () -> Boolean = { false },
    private val passwordFieldProvider: () -> Boolean = { false },
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val maxCandidates: Int = DEFAULT_MAX_CANDIDATES
) : CloudCandidateProvider {

    constructor(
        endpointUrl: String,
        apiKeyProvider: () -> String = { "" },
        enabledProvider: () -> Boolean = { false },
        passwordFieldProvider: () -> Boolean = { false },
        httpClient: OkHttpClient = defaultHttpClient(),
        maxCandidates: Int = DEFAULT_MAX_CANDIDATES
    ) : this(
        endpointUrlProvider = { endpointUrl },
        apiKeyProvider = apiKeyProvider,
        enabledProvider = enabledProvider,
        passwordFieldProvider = passwordFieldProvider,
        httpClient = httpClient,
        maxCandidates = maxCandidates
    )

    override suspend fun fetchCandidates(
        sanitizedPinyin: String,
        tailChar: String,
        timeoutMs: Long,
        incognito: Boolean
    ): List<String> {
        if (!enabledProvider() || incognito || passwordFieldProvider()) {
            return emptyList()
        }
        val endpoint = endpointUrlProvider().trim()
        if (endpoint.isEmpty() || (!endpoint.startsWith("https://") && !endpoint.startsWith("http://"))) {
            return emptyList()
        }

        val cleanPinyin = sanitizePinyinPayload(sanitizedPinyin)
        if (cleanPinyin.isEmpty()) return emptyList()
        val cleanTail = sanitizeTailChar(tailChar)
        val effectiveTimeoutMs = timeoutMs.coerceIn(1L, CloudCandidateProvider.HARD_MAX_TIMEOUT_MS)

        return withTimeoutOrNull(effectiveTimeoutMs) {
            withContext(Dispatchers.IO) {
                executeRequest(
                    endpoint = endpoint,
                    cleanPinyin = cleanPinyin,
                    cleanTail = cleanTail,
                    timeoutMs = effectiveTimeoutMs
                )
            }
        } ?: emptyList()
    }

    internal fun buildRequest(
        endpoint: String,
        cleanPinyin: String,
        cleanTail: String
    ): Request {
        val payload = buildJsonPayload(cleanPinyin, cleanTail, maxCandidates)
        val builder = Request.Builder()
            .url(endpoint)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isNotEmpty()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        return builder.build()
    }

    private fun executeRequest(
        endpoint: String,
        cleanPinyin: String,
        cleanTail: String,
        timeoutMs: Long
    ): List<String> {
        val scopedClient = httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

        val call = scopedClient.newCall(buildRequest(endpoint, cleanPinyin, cleanTail))
        return runCatching {
            call.execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body?.string().orEmpty()
                parseCandidatesJson(body, maxCandidates)
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        const val DEFAULT_MAX_CANDIDATES: Int = 4
        const val MAX_PINYIN_PAYLOAD_LEN: Int = 64

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(CloudCandidateProvider.HARD_MAX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .connectTimeout(CloudCandidateProvider.HARD_MAX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(CloudCandidateProvider.HARD_MAX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(CloudCandidateProvider.HARD_MAX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

        /**
         * Strips everything except lowercase ASCII letters `[a-z]`, apostrophe `'`, and single
         * separating spaces so neither Hanzi text nor digits/emails/PII can ever leave the device.
         */
        fun sanitizePinyinPayload(raw: String): String {
            if (raw.isBlank()) return ""
            val sb = StringBuilder(minOf(raw.length, MAX_PINYIN_PAYLOAD_LEN))
            var lastWasSpace = true
            for (ch in raw.lowercase(Locale.ROOT)) {
                if (sb.length >= MAX_PINYIN_PAYLOAD_LEN) break
                when {
                    ch in 'a'..'z' || ch == '\'' -> {
                        sb.append(ch)
                        lastWasSpace = false
                    }
                    ch == ' ' && !lastWasSpace -> {
                        sb.append(' ')
                        lastWasSpace = true
                    }
                }
            }
            return sb.toString().trim()
        }

        /**
         * Extracts at most ONE single Hanzi character from [raw] (never sentences, ASCII, or digits).
         */
        fun sanitizeTailChar(raw: String): String {
            if (raw.isEmpty()) return ""
            var end = raw.length
            while (end > 0) {
                val cp = raw.codePointBefore(end)
                val len = Character.charCount(cp)
                if (LocalHanziPinyinConverter.isHanziCodePoint(cp)) {
                    return raw.substring(end - len, end)
                }
                end -= len
            }
            return ""
        }

        internal fun buildJsonPayload(cleanPinyin: String, cleanTail: String, limit: Int): String {
            val safeLimit = limit.coerceIn(1, 8)
            return buildString(96) {
                append("{\"pinyin\":\"")
                append(cleanPinyin)
                append("\",\"tail\":\"")
                append(cleanTail)
                append("\",\"limit\":")
                append(safeLimit)
                append('}')
            }
        }

        internal fun parseCandidatesJson(rawJson: String, maxResults: Int = DEFAULT_MAX_CANDIDATES): List<String> {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return emptyList()
            return runCatching {
                val root = JsonParser.parseString(trimmed)
                val arr = when {
                    root.isJsonArray -> root.asJsonArray
                    root.isJsonObject && root.asJsonObject.has("candidates") && root.asJsonObject.get("candidates").isJsonArray ->
                        root.asJsonObject.getAsJsonArray("candidates")
                    else -> return emptyList()
                }
                val out = LinkedHashSet<String>()
                for (elem in arr) {
                    if (out.size >= maxResults) break
                    if (!elem.isJsonPrimitive || !elem.asJsonPrimitive.isString) continue
                    val cand = elem.asString.trim()
                    if (cand.isNotEmpty() && cand.length <= 24) {
                        out.add(cand)
                    }
                }
                out.toList()
            }.getOrDefault(emptyList())
        }
    }
}

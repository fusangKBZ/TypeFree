package com.typefree.ime.ime.v2

import android.content.Context
import java.io.File
import java.io.FileOutputStream

data class ReplayEvent(
    val timestampMs: Long,
    val axisHint: String,
    val rawCode: String,
    val expectedText: String,
    val shownTop1: String,
    val reason: String,
    val precedingTail: String = "",
    val appDomainId: Int = 0
)

/**
 * Local-only sanitized failure-case flywheel (ADR-010).
 *
 * Records high-signal engine misses (page flip, reading lock/cut, 5s undo-and-retype) into
 * `noBackupFilesDir/typeneo_replay_v2.jsonl` so offline evaluation and Phase 5 `TypeNeo-LM v3`
 * distillation can target real residual errors.
 *
 * Hard privacy guarantees:
 * - Strictly blocked in incognito mode, password fields, or when user disabled the toggle.
 * - Drops any event whose expected/shown text contains emails, URLs, phone numbers, or >= 6 digits.
 * - Caps file size at [maxLines] (default 5,000) with atomic rotation; supports full export & wipe.
 */
class LocalReplayCollector(
    private val storageFile: File,
    private val enabledProvider: () -> Boolean = { true },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxLines: Int = MAX_REPLAY_LINES
) {
    constructor(
        context: Context,
        enabledProvider: () -> Boolean = { true },
        clockMs: () -> Long = System::currentTimeMillis,
        maxLines: Int = MAX_REPLAY_LINES
    ) : this(
        storageFile = File(context.applicationContext.noBackupFilesDir, DEFAULT_FILE_NAME),
        enabledProvider = enabledProvider,
        clockMs = clockMs,
        maxLines = maxLines
    )

    private val lock = Any()

    /**
     * Records a sanitized failure event.
     *
     * Matches pinned Wave 2 contract:
     * `recordFailureEvent(axisHint, rawCode, expectedText, shownTop1, reason, incognito)`
     */
    fun recordFailureEvent(
        axisHint: String,
        rawCode: String,
        expectedText: String,
        shownTop1: String,
        reason: String,
        incognito: Boolean,
        passwordField: Boolean = false,
        precedingTail: String = "",
        appDomainId: Int = 0
    ): Boolean {
        if (!enabledProvider() || incognito || passwordField) return false

        val cleanCode = rawCode.trim()
        val cleanExpected = expectedText.trim()
        val cleanShown = shownTop1.trim()
        val cleanReason = reason.trim().ifEmpty { REASON_NON_TOP1_PICK }
        val cleanAxis = axisHint.trim().ifEmpty { "general" }

        if (cleanCode.isEmpty() || cleanExpected.isEmpty()) return false
        if (cleanExpected == cleanShown) return false
        if (cleanCode.length > MAX_RAW_CODE_LEN || cleanExpected.length > MAX_TEXT_LEN) return false

        // Hard drop if payload contains PII (email, phone, long digit code, URL)
        if (containsSensitivePattern(cleanExpected) ||
            containsSensitivePattern(cleanShown) ||
            containsSensitivePattern(cleanCode)
        ) {
            return false
        }

        val safePreceding = sanitizePrecedingTail(precedingTail)
        val event = ReplayEvent(
            timestampMs = clockMs(),
            axisHint = cleanAxis,
            rawCode = cleanCode,
            expectedText = cleanExpected,
            shownTop1 = cleanShown.take(MAX_TEXT_LEN),
            reason = cleanReason,
            precedingTail = safePreceding,
            appDomainId = appDomainId
        )
        val jsonLine = encodeEventJson(event)

        synchronized(lock) {
            return runCatching {
                storageFile.parentFile?.let { parent ->
                    if (!parent.exists()) parent.mkdirs()
                }
                val existing = if (storageFile.isFile) {
                    storageFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
                } else {
                    emptyList()
                }
                if (existing.size >= maxLines) {
                    val kept = ArrayList<String>(maxLines)
                    val dropCount = (existing.size - maxLines + 1).coerceAtLeast(0)
                    for (i in dropCount until existing.size) {
                        kept.add(existing[i])
                    }
                    kept.add(jsonLine)
                    writeLinesAtomically(storageFile, kept)
                } else {
                    FileOutputStream(storageFile, true).bufferedWriter(Charsets.UTF_8).use { w ->
                        w.append(jsonLine)
                        w.append('\n')
                    }
                }
                true
            }.getOrDefault(false)
        }
    }

    fun count(): Int = synchronized(lock) {
        if (!storageFile.isFile) return 0
        runCatching {
            storageFile.bufferedReader(Charsets.UTF_8).useLines { seq ->
                seq.count { it.isNotBlank() }
            }
        }.getOrDefault(0)
    }

    fun readAllLines(): List<String> = synchronized(lock) {
        if (!storageFile.isFile) return emptyList()
        runCatching {
            storageFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    /**
     * Copies sanitized replay JSONL records to [outFile] and returns exported line count.
     */
    fun exportJsonl(outFile: File): Int = synchronized(lock) {
        val lines = if (storageFile.isFile) {
            runCatching { storageFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() } }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
        outFile.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }
        writeLinesAtomically(outFile, lines)
        lines.size
    }

    fun clearAll() = synchronized(lock) {
        runCatching { storageFile.delete() }
        runCatching { File(storageFile.parentFile, "${storageFile.name}.tmp").delete() }
    }

    private fun writeLinesAtomically(target: File, lines: List<String>) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).bufferedWriter(Charsets.UTF_8).use { writer ->
            for (line in lines) {
                writer.append(line)
                writer.append('\n')
            }
            writer.flush()
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME: String = "typeneo_replay_v2.jsonl"
        const val MAX_REPLAY_LINES: Int = 5_000

        const val REASON_PAGE_FLIP: String = "page_flip"
        const val REASON_READING_CUT: String = "reading_cut"
        const val REASON_UNDO_CORRECTION_5S: String = "undo_5s"
        const val REASON_NON_TOP1_PICK: String = "non_top1_pick"

        private const val MAX_RAW_CODE_LEN: Int = 64
        private const val MAX_TEXT_LEN: Int = 32
        private const val MAX_PRECEDING_TAIL_LEN: Int = 16

        private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private val URL_REGEX = Regex("(?i)(https?://|www\\.)\\S+")
        private val PHONE_CN_REGEX = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")
        private val LONG_DIGITS_REGEX = Regex("\\d{6,}")
        private val DIGIT_SEP_PATTERN = Regex("(?:\\d[\\s-]?){6,}")

        internal fun containsSensitivePattern(text: String): Boolean {
            if (text.isEmpty()) return false
            return EMAIL_REGEX.containsMatchIn(text) ||
                URL_REGEX.containsMatchIn(text) ||
                PHONE_CN_REGEX.containsMatchIn(text) ||
                LONG_DIGITS_REGEX.containsMatchIn(text) ||
                DIGIT_SEP_PATTERN.containsMatchIn(text)
        }

        internal fun sanitizePrecedingTail(raw: String): String {
            if (raw.isBlank()) return ""
            var cleaned = EMAIL_REGEX.replace(raw, "")
            cleaned = URL_REGEX.replace(cleaned, "")
            cleaned = PHONE_CN_REGEX.replace(cleaned, "")
            cleaned = DIGIT_SEP_PATTERN.replace(cleaned, "")
            cleaned = LONG_DIGITS_REGEX.replace(cleaned, "")
            return cleaned.trim().takeLast(MAX_PRECEDING_TAIL_LEN)
        }

        internal fun encodeEventJson(event: ReplayEvent): String {
            return buildString(192) {
                append("{\"ts\":")
                append(event.timestampMs)
                append(",\"axis\":\"")
                appendJsonEscaped(event.axisHint)
                append("\",\"raw_code\":\"")
                appendJsonEscaped(event.rawCode)
                append("\",\"expected\":\"")
                appendJsonEscaped(event.expectedText)
                append("\",\"shown_top1\":\"")
                appendJsonEscaped(event.shownTop1)
                append("\",\"reason\":\"")
                appendJsonEscaped(event.reason)
                if (event.precedingTail.isNotEmpty()) {
                    append("\",\"ctx_tail\":\"")
                    appendJsonEscaped(event.precedingTail)
                }
                append("\",\"domain_id\":")
                append(event.appDomainId)
                append('}')
            }
        }

        private fun StringBuilder.appendJsonEscaped(value: String) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u")
                        append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
    }
}

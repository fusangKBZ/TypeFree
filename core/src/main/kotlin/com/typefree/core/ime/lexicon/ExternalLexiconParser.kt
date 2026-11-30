package com.typefree.core.ime.lexicon

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

enum class ExternalLexiconFormat(val label: String) {
    GBOARD_TXT("Gboard 词典"),
    GBOARD_ZIP("Gboard 词典包"),
    SOGOU_SCEL("搜狗细胞词库"),
    RIME_DICT_YAML("Rime 词库"),
    PLAIN_TEXT("纯文本词库")
}

data class LexiconWordEntry(
    val word: String,
    val pinyin: String,
    val weight: Int = 1000
)

data class ShortcutPhraseCandidate(
    val shortcut: String,
    val word: String
)

data class PrivacyFilteredItem(
    val rawShortcut: String,
    val word: String,
    val reason: String
)

data class ExternalLexiconParseResult(
    val format: ExternalLexiconFormat,
    val suggestedName: String,
    val rimeEntries: List<LexiconWordEntry>,
    val shortcutCandidates: List<ShortcutPhraseCandidate>,
    val privacyFiltered: List<PrivacyFilteredItem>,
    val skippedUnconvertibleCount: Int,
    val totalRawEntries: Int
)

/**
 * Unified local parser for non-`rime.zip` user lexicon imports:
 * - Gboard personal dictionary (`.txt` / `.zip`)
 * - Sogou cell dictionary (`.scel`)
 * - Rime `.dict.yaml`
 * - Plain text word lists & TSVs (`.txt` / `.tsv`)
 * - Local contact display name sanitization
 */
object ExternalLexiconParser {
    private const val MAX_IMPORT_BYTES = 32 * 1024 * 1024
    private const val DEFAULT_WEIGHT = 1000

    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val HANDLE_REGEX = Regex("^@[A-Za-z0-9_.-]{3,}$")
    private val LONG_DIGITS_REGEX = Regex("^\\+?\\d{7,16}$")
    private val ASCII_SHORTCUT_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9]{0,15}$")
    private val BRACKET_NOTE_REGEX = Regex("[\\(（\\[【\\{<][^\\)）\\]】\\}>]*[\\)）\\]】\\}>]")
    private val HANZI_RUN_REGEX = Regex("[\\u3400-\\u9FFF\\uF900-\\uFAFF]+")

    fun parse(
        fileName: String,
        inputStream: InputStream,
        converter: LocalHanziPinyinConverter
    ): ExternalLexiconParseResult {
        val bytes = readBoundedBytes(inputStream)
        return parseBytes(fileName, bytes, converter)
    }

    fun parseBytes(
        fileName: String,
        bytes: ByteArray,
        converter: LocalHanziPinyinConverter
    ): ExternalLexiconParseResult {
        require(bytes.isNotEmpty()) { "所选词库文件为空" }
        val baseName = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        val lower = baseName.lowercase()

        if (lower.endsWith(".scel") || ScelParser.isScelHeader(bytes)) {
            val scel = ScelParser.parse(bytes)
            val suggested = scel.title.ifBlank { stripKnownExtension(baseName) }
            return ExternalLexiconParseResult(
                format = ExternalLexiconFormat.SOGOU_SCEL,
                suggestedName = suggested,
                rimeEntries = scel.entries,
                shortcutCandidates = emptyList(),
                privacyFiltered = emptyList(),
                skippedUnconvertibleCount = scel.skippedCount,
                totalRawEntries = scel.entries.size + scel.skippedCount
            )
        }

        if (lower.endsWith(".zip") || isZipHeader(bytes)) {
            return parseZipContainer(baseName, bytes, converter)
        }

        val text = decodeUtf8OrGb18030(bytes)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')

        val isGboard = isGboardDictionaryText(text)
        val isRimeYaml = !isGboard && (
            lower.endsWith(".dict.yaml") ||
                lower.endsWith(".yaml") ||
                lower.endsWith(".yml") ||
                looksLikeRimeDictYaml(text)
            )

        return when {
            isGboard -> parseGboardText(stripKnownExtension(baseName), text, converter, ExternalLexiconFormat.GBOARD_TXT)
            isRimeYaml -> parseRimeDictYaml(stripKnownExtension(baseName), text, converter)
            else -> parsePlainText(stripKnownExtension(baseName), text, converter)
        }
    }

    fun detectPrivacyReason(shortcut: String, word: String): String? {
        val w = word.trim()
        if (w.isEmpty()) return null
        if (EMAIL_REGEX.containsMatchIn(w)) return "疑似个人邮箱"
        if (HANDLE_REGEX.matches(w)) return "疑似个人账号"
        val digitsOnly = w.replace("-", "").replace(" ", "")
        if (LONG_DIGITS_REGEX.matches(digitsOnly)) return "疑似个人号码/ID"
        if (shortcut.trim() == "@" && w.length >= 4) return "疑似个人账号"
        return null
    }

    /**
     * Extracts a clean 2..4 Hanzi person name from a local contact display name, stripping
     * parenthetical annotations, emojis, digits, and department suffixes.
     */
    fun cleanContactDisplayName(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        val noBrackets = BRACKET_NOTE_REGEX.replace(trimmed, " ").trim()
        val runs = HANZI_RUN_REGEX.findAll(noBrackets)
            .map { it.value }
            .filter { it.length in 2..4 }
            .toList()
        if (runs.isEmpty()) return null

        // Prefer the first 2..4 char Hanzi run (typically the actual person name before "快递"/"公司").
        val candidate = runs.first()
        if (!LocalHanziPinyinConverter.isPureHanzi(candidate)) return null
        if (CONTACT_NOISE_WORDS.any { candidate.contains(it) }) return null
        return candidate
    }

    fun convertContactNamesToEntries(
        rawDisplayNames: Iterable<String>,
        converter: LocalHanziPinyinConverter,
        weight: Int = 1500
    ): Pair<List<LexiconWordEntry>, Int> {
        val dedup = LinkedHashMap<String, LexiconWordEntry>()
        var skipped = 0
        for (raw in rawDisplayNames) {
            val cleaned = cleanContactDisplayName(raw)
            if (cleaned == null) {
                skipped++
                continue
            }
            if (dedup.containsKey(cleaned)) continue
            val py = converter.convert(cleaned, PinyinAnnotateMode.CONTACT_NAME)
            if (py != null) {
                dedup[cleaned] = LexiconWordEntry(word = cleaned, pinyin = py, weight = weight)
            } else {
                skipped++
            }
        }
        return dedup.values.toList() to skipped
    }

    private fun parseZipContainer(
        baseName: String,
        bytes: ByteArray,
        converter: LocalHanziPinyinConverter
    ): ExternalLexiconParseResult {
        var innerName: String? = null
        var innerBytes: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val nameLower = entry.name.lowercase()
                    if (nameLower.endsWith(".txt") ||
                        nameLower.endsWith(".dict.yaml") ||
                        nameLower.endsWith(".tsv") ||
                        nameLower.endsWith(".scel")
                    ) {
                        innerName = entry.name.substringAfterLast('/')
                        innerBytes = readBoundedBytes(zis)
                        break
                    }
                }
                entry = zis.nextEntry
            }
        }
        val payload = innerBytes
            ?: throw IllegalArgumentException("ZIP 压缩包内未找到支持的词库文件（.txt / .dict.yaml / .scel）")
        val targetName = innerName ?: baseName
        val parsed = parseBytes(targetName, payload, converter)
        val format = if (parsed.format == ExternalLexiconFormat.GBOARD_TXT) {
            ExternalLexiconFormat.GBOARD_ZIP
        } else {
            parsed.format
        }
        val suggested = if (parsed.suggestedName.equals("dictionary", ignoreCase = true)) {
            stripKnownExtension(baseName)
        } else {
            parsed.suggestedName
        }
        return parsed.copy(format = format, suggestedName = suggested)
    }

    private fun isGboardDictionaryText(text: String): Boolean {
        val nonEmptyLines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(8).toList()
        if (nonEmptyLines.any { it.startsWith("# Gboard Dictionary", ignoreCase = true) }) {
            return true
        }
        // Heuristic fallback: Gboard TSV without header (`shortcut\tword\tlang\tpos`)
        var gboardLikeRows = 0
        var checked = 0
        for (line in nonEmptyLines) {
            if (line.startsWith("#")) continue
            val parts = line.split('\t')
            checked++
            if (parts.size >= 3 &&
                parts[0].isNotBlank() &&
                parts[1].isNotBlank() &&
                !LocalHanziPinyinConverter.isPureHanzi(parts[0]) &&
                LocalHanziPinyinConverter.isPureHanzi(parts[1]) &&
                parts[2].trim().isEmpty()
            ) {
                gboardLikeRows++
            }
        }
        return checked >= 3 && gboardLikeRows >= 2
    }

    private fun looksLikeRimeDictYaml(text: String): Boolean {
        var sawDash = false
        var sawName = false
        for (line in text.lineSequence().take(40)) {
            val t = line.trim()
            if (t == "---") sawDash = true
            if (sawDash && t.startsWith("name:")) sawName = true
            if (sawDash && sawName && t == "...") return true
        }
        return false
    }

    private fun parseGboardText(
        suggestedName: String,
        text: String,
        converter: LocalHanziPinyinConverter,
        format: ExternalLexiconFormat
    ): ExternalLexiconParseResult {
        val rimeDedup = LinkedHashMap<Pair<String, String>, Int>()
        val snippetDedup = LinkedHashMap<Pair<String, String>, ShortcutPhraseCandidate>()
        val privacyList = ArrayList<PrivacyFilteredItem>()
        var skipped = 0
        var rawCount = 0

        for (rawLine in text.lineSequence()) {
            if (rawLine.isBlank()) continue
            val trimmed = rawLine.trimStart()
            if (trimmed.startsWith("#")) continue

            val parts = rawLine.split('\t')
            if (parts.size < 2) continue
            val shortcut = parts[0].trim()
            val word = parts[1].trim()
            if (word.isEmpty()) continue
            rawCount++

            val privacyReason = detectPrivacyReason(shortcut, word)
            if (privacyReason != null) {
                privacyList.add(PrivacyFilteredItem(shortcut, word, privacyReason))
                continue
            }

            if (LocalHanziPinyinConverter.isPureHanzi(word)) {
                val py = converter.convert(word, PinyinAnnotateMode.STANDARD)
                if (py != null) {
                    rimeDedup.putIfAbsent(word to py, DEFAULT_WEIGHT)
                } else {
                    skipped++
                }
            } else {
                // Mixed Chinese+ASCII or pure English/symbol word -> optional `;shortcut` snippet candidate
                val normalizedShortcut = shortcut.lowercase()
                if (ASCII_SHORTCUT_REGEX.matches(normalizedShortcut)) {
                    val key = normalizedShortcut to word
                    snippetDedup.putIfAbsent(key, ShortcutPhraseCandidate(normalizedShortcut, word))
                } else {
                    skipped++
                }
            }
        }

        val rimeEntries = rimeDedup.entries.map { (k, w) ->
            LexiconWordEntry(word = k.first, pinyin = k.second, weight = w)
        }
        return ExternalLexiconParseResult(
            format = format,
            suggestedName = suggestedName,
            rimeEntries = rimeEntries,
            shortcutCandidates = snippetDedup.values.toList(),
            privacyFiltered = privacyList,
            skippedUnconvertibleCount = skipped,
            totalRawEntries = rawCount
        )
    }

    private fun parseRimeDictYaml(
        suggestedName: String,
        text: String,
        converter: LocalHanziPinyinConverter
    ): ExternalLexiconParseResult {
        val dedup = LinkedHashMap<Pair<String, String>, Int>()
        var parsedDictName = suggestedName
        var inHeader = false
        var skipped = 0
        var rawCount = 0

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line == "---") {
                inHeader = true
                continue
            }
            if (line == "...") {
                inHeader = false
                continue
            }
            if (inHeader) {
                if (line.startsWith("name:")) {
                    val value = line.substringAfter(':').trim().trim('"', '\'')
                    if (value.isNotEmpty()) parsedDictName = value.substringAfterLast('/')
                }
                continue
            }

            val parts = rawLine.split('\t').map { it.trim() }
            val word = parts.getOrNull(0).orEmpty()
            if (word.isEmpty()) continue
            rawCount++

            if (!LocalHanziPinyinConverter.isPureHanzi(word)) {
                skipped++
                continue
            }

            val col1 = parts.getOrNull(1).orEmpty()
            val col2 = parts.getOrNull(2).orEmpty()
            val explicitPinyin = LocalHanziPinyinConverter.normalizePinyinSequence(col1, expectedWord = word)
            val pinyin = explicitPinyin ?: converter.convert(word, PinyinAnnotateMode.STANDARD)
            if (pinyin == null) {
                skipped++
                continue
            }

            val weight = when {
                explicitPinyin != null -> col2.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_WEIGHT
                else -> col1.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_WEIGHT
            }
            val key = word to pinyin
            val prev = dedup[key]
            if (prev == null || weight > prev) {
                dedup[key] = weight
            }
        }

        val entries = dedup.entries.map { (k, w) ->
            LexiconWordEntry(word = k.first, pinyin = k.second, weight = w)
        }
        return ExternalLexiconParseResult(
            format = ExternalLexiconFormat.RIME_DICT_YAML,
            suggestedName = parsedDictName,
            rimeEntries = entries,
            shortcutCandidates = emptyList(),
            privacyFiltered = emptyList(),
            skippedUnconvertibleCount = skipped,
            totalRawEntries = rawCount
        )
    }

    private fun parsePlainText(
        suggestedName: String,
        text: String,
        converter: LocalHanziPinyinConverter
    ): ExternalLexiconParseResult {
        val dedup = LinkedHashMap<Pair<String, String>, Int>()
        val privacyList = ArrayList<PrivacyFilteredItem>()
        var skipped = 0
        var rawCount = 0

        for (rawLine in text.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) continue
            rawCount++

            val parts = if ('\t' in rawLine) {
                rawLine.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
            } else {
                listOf(trimmed)
            }

            var word: String? = null
            var explicitPinyin: String? = null
            var weight = DEFAULT_WEIGHT

            when (parts.size) {
                1 -> {
                    val only = parts[0]
                    val privacy = detectPrivacyReason("", only)
                    if (privacy != null) {
                        privacyList.add(PrivacyFilteredItem("", only, privacy))
                        continue
                    }
                    word = only
                }
                else -> {
                    val c0 = parts[0]
                    val c1 = parts[1]
                    val c2 = parts.getOrNull(2)
                    when {
                        LocalHanziPinyinConverter.isPureHanzi(c0) -> {
                            word = c0
                            explicitPinyin = LocalHanziPinyinConverter.normalizePinyinSequence(c1, expectedWord = c0)
                            weight = if (explicitPinyin != null) {
                                c2?.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_WEIGHT
                            } else {
                                c1.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_WEIGHT
                            }
                        }
                        LocalHanziPinyinConverter.isPureHanzi(c1) -> {
                            word = c1
                            explicitPinyin = LocalHanziPinyinConverter.normalizePinyinSequence(c0, expectedWord = c1)
                            weight = c2?.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_WEIGHT
                        }
                        else -> {
                            val privacy = detectPrivacyReason(c0, c1)
                            if (privacy != null) {
                                privacyList.add(PrivacyFilteredItem(c0, c1, privacy))
                                continue
                            }
                        }
                    }
                }
            }

            val cleanWord = word?.trim().orEmpty()
            if (cleanWord.isEmpty() || !LocalHanziPinyinConverter.isPureHanzi(cleanWord)) {
                skipped++
                continue
            }
            val py = explicitPinyin ?: converter.convert(cleanWord, PinyinAnnotateMode.STANDARD)
            if (py == null) {
                skipped++
                continue
            }
            val key = cleanWord to py
            val prev = dedup[key]
            if (prev == null || weight > prev) {
                dedup[key] = weight
            }
        }

        val entries = dedup.entries.map { (k, w) ->
            LexiconWordEntry(word = k.first, pinyin = k.second, weight = w)
        }
        return ExternalLexiconParseResult(
            format = ExternalLexiconFormat.PLAIN_TEXT,
            suggestedName = suggestedName,
            rimeEntries = entries,
            shortcutCandidates = emptyList(),
            privacyFiltered = privacyList,
            skippedUnconvertibleCount = skipped,
            totalRawEntries = rawCount
        )
    }

    private fun isZipHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte())
    }

    private fun stripKnownExtension(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".dict.yaml") -> fileName.dropLast(".dict.yaml".length)
            lower.endsWith(".yaml") -> fileName.dropLast(".yaml".length)
            lower.endsWith(".yml") -> fileName.dropLast(".yml".length)
            lower.endsWith(".scel") -> fileName.dropLast(".scel".length)
            lower.endsWith(".txt") -> fileName.dropLast(".txt".length)
            lower.endsWith(".tsv") -> fileName.dropLast(".tsv".length)
            lower.endsWith(".zip") -> fileName.dropLast(".zip".length)
            else -> fileName
        }.trim().ifEmpty { "自定义词库" }
    }

    private fun readBoundedBytes(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_IMPORT_BYTES) {
                throw IllegalArgumentException("词库文件超过 ${MAX_IMPORT_BYTES / (1024 * 1024)} MB 大小上限")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeUtf8OrGb18030(bytes: ByteArray): String {
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            runCatching { String(bytes, Charset.forName("GB18030")) }
                .getOrElse { String(bytes, StandardCharsets.UTF_8) }
        }
    }

    private val CONTACT_NOISE_WORDS = setOf(
        "客服", "热线", "快递", "外卖", "物业", "保安", "前台", "骚扰", "诈骗", "推销", "广告"
    )
}

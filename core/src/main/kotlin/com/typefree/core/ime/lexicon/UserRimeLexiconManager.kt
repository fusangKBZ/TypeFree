package com.typefree.core.ime.lexicon

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.math.ln

enum class UserLexiconSource(val code: String, val label: String) {
    GBOARD("gboard", "Gboard 词典"),
    SOGOU_SCEL("scel", "搜狗细胞词库"),
    RIME_DICT("rime", "Rime 词库"),
    PLAIN_TEXT("txt", "文本词库"),
    CURATED_PACK("curated", "精选词包"),
    REMOTE_OPEN_SOURCE("open", "开源在线词库"),
    CONTACTS("contacts", "本机通讯录（仅本地）");

    companion object {
        fun fromCode(code: String): UserLexiconSource {
            return entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: PLAIN_TEXT
        }

        fun fromFormat(format: ExternalLexiconFormat): UserLexiconSource {
            return when (format) {
                ExternalLexiconFormat.GBOARD_TXT, ExternalLexiconFormat.GBOARD_ZIP -> GBOARD
                ExternalLexiconFormat.SOGOU_SCEL -> SOGOU_SCEL
                ExternalLexiconFormat.RIME_DICT_YAML -> RIME_DICT
                ExternalLexiconFormat.PLAIN_TEXT -> PLAIN_TEXT
            }
        }
    }
}

/**
 * Streaming sanitation and anti-pollution policy for external Rime `.dict.yaml` lexicons
 * (e.g. Moegirlpedia, Rime Frost cell dicts, ZhWiktionary, 55 MB ZhWikipedia):
 * - Drops overlong obscure encyclopedia titles (`> maxWordLength` Hanzi) to speed up Rime deploy
 *   and keep candidate strips clean.
 * - Normalizes missing/zero/inflated weights into a gentle ceiling `[minWeight, maxWeight]` so
 *   external packs never override core everyday `base.dict.yaml` words.
 */
data class RimeDictSanitizePolicy(
    val minWordLength: Int = 2,
    val maxWordLength: Int = 8,
    val defaultWeightWhenMissing: Int = 80,
    val minWeight: Int = 40,
    val maxWeight: Int = 400
) {
    fun normalizeExternalWeight(rawWeightToken: String?): Int {
        val clean = rawWeightToken?.trim().orEmpty()
        if (clean.isEmpty()) return defaultWeightWhenMissing
        val parsed = clean.toLongOrNull() ?: return defaultWeightWhenMissing
        if (parsed <= 0L) return minWeight
        if (parsed <= maxWeight.toLong()) return parsed.toInt()
        // Smooth logarithmic compression above maxWeight into [260, maxWeight]
        val extra = parsed - maxWeight.toLong()
        val compressed = (260 + (ln((extra + 1L).toDouble()) * 14.0).toInt()).coerceIn(260, maxWeight)
        return compressed
    }

    companion object {
        val DEFAULT = RimeDictSanitizePolicy()
    }
}

data class UserLexiconDescriptor(
    val id: String,
    val displayName: String,
    val source: UserLexiconSource,
    val enabled: Boolean,
    val wordCount: Int,
    val updatedAtMs: Long,
    val relativeImportPath: String,
    val relativeFilePath: String
)

/**
 * Manages user-imported `.dict.yaml` extension tables stored under `<sharedDir>/cn_dicts/user_*.dict.yaml`
 * and persists their metadata/toggle states in `<sharedDir>/cn_dicts/.user_lexicons.tsv`.
 *
 * All enabled tables are mounted into `rime_ice.dict.yaml` so Full Pinyin, 26-key Flypy,
 * 14-key Flypy, and T9 share them automatically.
 */
class UserRimeLexiconManager(
    private val sharedDir: File
) {
    private val cnDictsDir: File
        get() = File(sharedDir, "cn_dicts")

    private val manifestFile: File
        get() = File(cnDictsDir, MANIFEST_FILENAME)

    fun listLexicons(): List<UserLexiconDescriptor> {
        val dir = cnDictsDir
        if (!dir.isDirectory) return emptyList()

        val stored = readManifest()
        val existingFiles = dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith(USER_DICT_PREFIX) && it.name.endsWith(DICT_YAML_SUFFIX) }
            .associateBy { it.name.removePrefix(USER_DICT_PREFIX).removeSuffix(DICT_YAML_SUFFIX) }

        val result = ArrayList<UserLexiconDescriptor>()
        val seen = HashSet<String>()

        for (meta in stored) {
            val file = existingFiles[meta.id] ?: continue
            seen.add(meta.id)
            result.add(
                meta.copy(
                    relativeImportPath = importPathFor(meta.id),
                    relativeFilePath = filePathFor(meta.id)
                )
            )
        }

        for ((id, file) in existingFiles.entries.sortedBy { it.key }) {
            if (seen.add(id)) {
                val count = countEntries(file)
                result.add(
                    UserLexiconDescriptor(
                        id = id,
                        displayName = when {
                            id == CONTACTS_LEXICON_ID -> "本机通讯录人名"
                            CuratedLexiconCatalog.findPack(id) != null -> CuratedLexiconCatalog.findPack(id)!!.displayName
                            RemoteLexiconCatalog.findPreset(id) != null -> RemoteLexiconCatalog.findPreset(id)!!.displayName
                            else -> id
                        },
                        source = when {
                            id == CONTACTS_LEXICON_ID -> UserLexiconSource.CONTACTS
                            CuratedLexiconCatalog.isCuratedPackId(id) -> UserLexiconSource.CURATED_PACK
                            RemoteLexiconCatalog.isRemotePresetId(id) -> UserLexiconSource.REMOTE_OPEN_SOURCE
                            else -> UserLexiconSource.PLAIN_TEXT
                        },
                        enabled = true,
                        wordCount = count,
                        updatedAtMs = file.lastModified(),
                        relativeImportPath = importPathFor(id),
                        relativeFilePath = filePathFor(id)
                    )
                )
            }
        }

        if (result.size != stored.size) {
            writeManifest(result)
        }
        return result
    }

    fun enabledImportTablePaths(): List<String> {
        return listLexicons()
            .filter { it.enabled && it.wordCount > 0 }
            .map { it.relativeImportPath }
    }

    fun findLexicon(id: String): UserLexiconDescriptor? {
        return listLexicons().firstOrNull { it.id == id }
    }

    fun saveLexicon(
        displayName: String,
        source: UserLexiconSource,
        entries: List<LexiconWordEntry>,
        fixedId: String? = null,
        enabled: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): UserLexiconDescriptor {
        require(entries.isNotEmpty()) { "没有可写入词库的合法中文词条" }
        cnDictsDir.mkdirs()

        val existing = listLexicons().toMutableList()
        val id = fixedId?.let { sanitizeId(it) }?.takeIf { it.isNotEmpty() }
            ?: generateUniqueId(displayName, existing.map { it.id }.toSet())

        val targetFile = File(sharedDir, filePathFor(id))
        val dictName = "$USER_DICT_PREFIX$id"
        val yaml = buildRimeDictYaml(dictName, displayName, source, entries)
        targetFile.writeText(yaml, StandardCharsets.UTF_8)

        val descriptor = UserLexiconDescriptor(
            id = id,
            displayName = displayName.trim().ifEmpty { id },
            source = source,
            enabled = enabled,
            wordCount = entries.size,
            updatedAtMs = nowMs,
            relativeImportPath = importPathFor(id),
            relativeFilePath = filePathFor(id)
        )

        val replaceIdx = existing.indexOfFirst { it.id == id }
        if (replaceIdx >= 0) {
            existing[replaceIdx] = descriptor
        } else {
            existing.add(0, descriptor)
        }
        writeManifest(existing)
        return descriptor
    }

    /**
     * Streams a pre-annotated Rime `.dict.yaml` (such as `moegirl`, `zhwiktionary`, or 55 MB
     * `zhwiki`) directly to disk while rewriting its YAML `name:` header to `user_<id>` and
     * applying [sanitizePolicy] (length cap, pinyin validation, and weight normalization/ceiling),
     * keeping Java heap usage constant and OOM-safe even for 50+ MB encyclopedia dictionaries.
     */
    fun saveStreamingRimeDictYaml(
        fixedId: String,
        displayName: String,
        source: UserLexiconSource,
        inputStream: InputStream,
        enabled: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        sanitizePolicy: RimeDictSanitizePolicy = RimeDictSanitizePolicy.DEFAULT
    ): UserLexiconDescriptor {
        val id = sanitizeId(fixedId)
        require(id.isNotEmpty()) { "无效词库 ID: $fixedId" }
        cnDictsDir.mkdirs()

        val targetFile = File(sharedDir, filePathFor(id))
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        val dictName = "$USER_DICT_PREFIX$id"
        val safeTitle = displayName.replace("\n", " ").replace("\r", " ").trim()
        var wordCount = 0

        try {
            BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
                BufferedWriter(OutputStreamWriter(FileOutputStream(tmpFile), StandardCharsets.UTF_8), 64 * 1024).use { writer ->
                    writer.write("# TypeNeo Streaming Rime Lexicon ($safeTitle · ${source.label})\n")
                    writer.write("# encoding: utf-8\n")
                    writer.write("---\n")
                    writer.write("name: $dictName\n")
                    writer.write("version: \"1.0\"\n")
                    writer.write("sort: by_weight\n")
                    writer.write("...\n")

                    var inHeader = false
                    var sawHeaderEnd = false
                    var line = reader.readLine()
                    while (line != null) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                            line = reader.readLine()
                            continue
                        }
                        if (!sawHeaderEnd && trimmed == "---") {
                            inHeader = true
                            line = reader.readLine()
                            continue
                        }
                        if (inHeader) {
                            if (trimmed == "...") {
                                inHeader = false
                                sawHeaderEnd = true
                            }
                            line = reader.readLine()
                            continue
                        }
                        val firstTab = line.indexOf('\t')
                        if (firstTab > 0 && firstTab < line.lastIndex) {
                            val word = line.substring(0, firstTab).trim()
                            val wordLen = word.length
                            if (
                                wordLen in sanitizePolicy.minWordLength..sanitizePolicy.maxWordLength &&
                                LocalHanziPinyinConverter.isPureHanzi(word) &&
                                word !in NOISE_FRAGMENT_BLOCKLIST
                            ) {
                                val secondTab = line.indexOf('\t', firstTab + 1)
                                val rawPinyin = if (secondTab > firstTab) {
                                    line.substring(firstTab + 1, secondTab).trim()
                                } else {
                                    line.substring(firstTab + 1).trim()
                                }
                                val normalizedPinyin = LocalHanziPinyinConverter.normalizePinyinSequence(
                                    rawPinyin,
                                    expectedWord = word
                                )
                                if (normalizedPinyin != null) {
                                    val rawWeight = if (secondTab > firstTab) {
                                        line.substring(secondTab + 1).substringBefore('\t').trim()
                                    } else {
                                        null
                                    }
                                    val safeWeight = sanitizePolicy.normalizeExternalWeight(rawWeight)
                                    writer.write(word)
                                    writer.write('\t'.code)
                                    writer.write(normalizedPinyin)
                                    writer.write('\t'.code)
                                    writer.write(safeWeight.toString())
                                    writer.write('\n'.code)
                                    wordCount++
                                }
                            }
                        }
                        line = reader.readLine()
                    }
                }
            }
            require(wordCount > 0) { "未解析到有效 Rime 词条" }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (e: Exception) {
            runCatching { tmpFile.delete() }
            throw e
        }

        val existing = listLexicons().toMutableList()
        val descriptor = UserLexiconDescriptor(
            id = id,
            displayName = safeTitle.ifEmpty { id },
            source = source,
            enabled = enabled,
            wordCount = wordCount,
            updatedAtMs = nowMs,
            relativeImportPath = importPathFor(id),
            relativeFilePath = filePathFor(id)
        )
        val replaceIdx = existing.indexOfFirst { it.id == id }
        if (replaceIdx >= 0) {
            existing[replaceIdx] = descriptor
        } else {
            existing.add(0, descriptor)
        }
        writeManifest(existing)
        return descriptor
    }

    /**
     * Parses a Tsinghua THUOCL plain TSV (`word\tfreq`) stream, annotates each pure-Hanzi word
     * locally via [converter], compresses raw corpus frequencies via
     * [RemoteLexiconCatalog.normalizeThuoclWeight], and persists it as a Rime `.dict.yaml`.
     */
    fun saveThuoclTsv(
        fixedId: String,
        displayName: String,
        inputStream: InputStream,
        converter: LocalHanziPinyinConverter,
        enabled: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): UserLexiconDescriptor {
        val dedup = LinkedHashMap<Pair<String, String>, Int>(4096)
        BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
            var line = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    val parts = trimmed.split('\t')
                    val word = parts.getOrNull(0)?.trim().orEmpty()
                    if (word.length in 2..12 && LocalHanziPinyinConverter.isPureHanzi(word)) {
                        if (ExternalLexiconParser.detectPrivacyReason("", word) == null) {
                            val py = converter.convert(word, PinyinAnnotateMode.STANDARD)
                            if (py != null) {
                                val rawFreq = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: 100L
                                val scaledWeight = RemoteLexiconCatalog.normalizeThuoclWeight(rawFreq)
                                val key = word to py
                                val prev = dedup[key]
                                if (prev == null || scaledWeight > prev) {
                                    dedup[key] = scaledWeight
                                }
                            }
                        }
                    }
                }
                line = reader.readLine()
            }
        }
        val entries = dedup.entries.map { (k, w) ->
            LexiconWordEntry(word = k.first, pinyin = k.second, weight = w)
        }
        return saveLexicon(
            displayName = displayName,
            source = UserLexiconSource.REMOTE_OPEN_SOURCE,
            entries = entries,
            fixedId = fixedId,
            enabled = enabled,
            nowMs = nowMs
        )
    }

    fun setEnabled(id: String, enabled: Boolean): Boolean {
        val current = listLexicons().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        if (current[idx].enabled == enabled) return true
        current[idx] = current[idx].copy(enabled = enabled)
        writeManifest(current)
        return true
    }

    fun deleteLexicon(id: String): Boolean {
        val targetFile = File(sharedDir, filePathFor(id))
        val existedFile = targetFile.exists()
        if (existedFile) {
            targetFile.delete()
        }
        val current = listLexicons().filterNot { it.id == id }
        writeManifest(current)
        return existedFile
    }

    fun clearAllUserLexicons() {
        val dir = cnDictsDir
        if (dir.isDirectory) {
            dir.listFiles().orEmpty().forEach { f ->
                if (f.isFile && f.name.startsWith(USER_DICT_PREFIX) && f.name.endsWith(DICT_YAML_SUFFIX)) {
                    f.delete()
                }
            }
        }
        if (manifestFile.exists()) {
            manifestFile.delete()
        }
    }

    private fun buildRimeDictYaml(
        dictName: String,
        displayName: String,
        source: UserLexiconSource,
        entries: List<LexiconWordEntry>
    ): String {
        val safeTitle = displayName.replace("\n", " ").replace("\r", " ").trim()
        return buildString(entries.size * 24 + 192) {
            appendLine("# TypeNeo User Lexicon ($safeTitle · ${source.label})")
            appendLine("# encoding: utf-8")
            appendLine("---")
            appendLine("name: $dictName")
            appendLine("version: \"1.0\"")
            appendLine("sort: by_weight")
            appendLine("...")
            for (e in entries) {
                append(e.word)
                append('\t')
                append(e.pinyin)
                append('\t')
                append(e.weight.coerceAtLeast(1))
                append('\n')
            }
        }
    }

    private fun readManifest(): List<UserLexiconDescriptor> {
        val file = manifestFile
        if (!file.isFile) return emptyList()
        val out = ArrayList<UserLexiconDescriptor>()
        file.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            for (raw in lines) {
                if (raw.isBlank() || raw.startsWith("#")) continue
                val cols = raw.split('\t')
                if (cols.size < 6) continue
                val id = sanitizeId(cols[0])
                if (id.isEmpty()) continue
                val displayName = cols[1].trim().ifEmpty { id }
                val source = UserLexiconSource.fromCode(cols[2].trim())
                val enabled = cols[3].trim() != "0" && !cols[3].trim().equals("false", ignoreCase = true)
                val wordCount = cols[4].trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                val updatedAt = cols[5].trim().toLongOrNull() ?: 0L
                out.add(
                    UserLexiconDescriptor(
                        id = id,
                        displayName = displayName,
                        source = source,
                        enabled = enabled,
                        wordCount = wordCount,
                        updatedAtMs = updatedAt,
                        relativeImportPath = importPathFor(id),
                        relativeFilePath = filePathFor(id)
                    )
                )
            }
        }
        return out
    }

    private fun writeManifest(items: List<UserLexiconDescriptor>) {
        cnDictsDir.mkdirs()
        val content = buildString {
            appendLine("# TypeNeo user lexicon manifest (id\tdisplayName\tsource\tenabled\twordCount\tupdatedAtMs)")
            for (item in items) {
                val cleanName = item.displayName.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
                append(item.id)
                append('\t')
                append(cleanName)
                append('\t')
                append(item.source.code)
                append('\t')
                append(if (item.enabled) "1" else "0")
                append('\t')
                append(item.wordCount)
                append('\t')
                append(item.updatedAtMs)
                append('\n')
            }
        }
        manifestFile.writeText(content, StandardCharsets.UTF_8)
    }

    private fun countEntries(file: File): Int {
        var inHeader = false
        var count = 0
        file.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            for (raw in lines) {
                val t = raw.trim()
                if (t.isEmpty() || t.startsWith("#")) continue
                if (t == "---") {
                    inHeader = true
                    continue
                }
                if (t == "...") {
                    inHeader = false
                    continue
                }
                if (!inHeader && '\t' in raw) count++
            }
        }
        return count
    }

    private fun generateUniqueId(displayName: String, usedIds: Set<String>): String {
        val asciiSlug = sanitizeId(displayName).take(24)
        val hash = shortHash(displayName)
        val base = when {
            asciiSlug.isNotEmpty() && asciiSlug != CONTACTS_LEXICON_ID -> "${asciiSlug}_$hash"
            else -> "pack_$hash"
        }
        if (base !in usedIds) return base
        var suffix = 2
        while ("${base}_$suffix" in usedIds) {
            suffix++
        }
        return "${base}_$suffix"
    }

    private fun sanitizeId(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastUnderscore = false
        for (ch in raw.lowercase()) {
            when {
                ch in 'a'..'z' || ch in '0'..'9' -> {
                    sb.append(ch)
                    lastUnderscore = false
                }
                ch == '_' || ch == '-' || ch == ' ' -> {
                    if (sb.isNotEmpty() && !lastUnderscore) {
                        sb.append('_')
                        lastUnderscore = true
                    }
                }
            }
        }
        return sb.toString().trim('_').take(36)
    }

    private fun shortHash(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
        return bytes.take(3).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val USER_DICT_PREFIX = "user_"
        const val DICT_YAML_SUFFIX = ".dict.yaml"
        const val CONTACTS_LEXICON_ID = "contacts"
        const val MANIFEST_FILENAME = ".user_lexicons.tsv"

        /**
         * Curated high-collision noise fragments from large encyclopedia/corpus dumps that
         * pollute everyday two-char Pinyin candidates when left unguarded.
         */
        private val NOISE_FRAGMENT_BLOCKLIST: Set<String> = setOf(
            "七只", "七里", "史馆", "夹人", "必是", "生得", "输到", "正出", "现局", "真响", "革出"
        )

        fun importPathFor(id: String): String = "cn_dicts/$USER_DICT_PREFIX$id"
        fun filePathFor(id: String): String = "cn_dicts/$USER_DICT_PREFIX$id$DICT_YAML_SUFFIX"
    }
}

package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.ExternalLexiconParser
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Device-local 14-key Xiaohe Shuangpin personal lexicon index backed strictly by enabled
 * local Contacts (`UserLexiconSource.CONTACTS`) and Gboard Chinese (`UserLexiconSource.GBOARD`)
 * dictionaries under `<sharedDir>/cn_dicts/`.
 *
 * Key guarantees:
 * - Zero disk I/O and zero locking on the [lookup] hot path (lock-free atomic snapshot read).
 * - Only enabled personal sources (`CONTACTS`, `GBOARD`), pure Hanzi entries, and existing valid
 *   readings in the `.dict.yaml` files are indexed (preserving surname polyphones such as
 *   `单明 -> shan ming`, `解小芳 -> xie xiao fang`, `欧阳娜娜 -> ou yang na na`).
 * - Exact lowercase glide/swipe tokens in `rawCode` are strictly enforced against each entry's
 *   exact 2-letter Xiaohe code, and apostrophe (`'`) syllable boundaries are respected.
 * - Background rebuilds swap snapshots atomically with monotonic generation guards so stale
 *   asynchronous builds can never overwrite newer refreshes, disables, deletions, or clears.
 */
internal class Flypy14PersonalLexicon internal constructor(
    private val backgroundExecutor: Executor = defaultBackgroundExecutor(),
    private val onBeforeBuildForTest: ((Long) -> Unit)? = null,
    private val onBeforeCommitForTest: ((Long) -> Unit)? = null
) {

    constructor() : this(defaultBackgroundExecutor(), null, null)

    private data class IndexedEntry(
        val word: String,
        val exactCode: String,
        val weight: Int,
        val sourcePriority: Int
    )

    private data class Snapshot(
        val byMergedKey: Map<String, List<IndexedEntry>>,
        val entryCount: Int,
        val version: Long,
        val ready: Boolean
    ) {
        companion object {
            val EMPTY = Snapshot(
                byMergedKey = emptyMap(),
                entryCount = 0,
                version = 0L,
                ready = false
            )
        }
    }

    private data class SourceDictFile(
        val file: File,
        val source: UserLexiconSource
    )

    private val generation = AtomicLong(0L)
    private val commitLock = Any()
    private val snapshotRef = AtomicReference(Snapshot.EMPTY)

    val isReady: Boolean
        get() = snapshotRef.get().ready

    val entryCount: Int
        get() = snapshotRef.get().entryCount

    val snapshotVersion: Long
        get() = snapshotRef.get().version

    /**
     * Looks up enabled personal lexicon words matching 14-key Xiaohe [rawCode].
     *
     * - Returns `emptyList()` immediately if the index is not ready, [limit] <= 0, or [rawCode]
     *   is empty, contains command prefixes (`;`, `/`), has invalid characters, or violates 2-key
     *   syllable boundaries around `'`.
     * - Ambiguous uppercase dual-key tokens (`Q E T U O A D G J Z C B`) match either letter on
     *   that key; exact lowercase glide/swipe tokens (`a-z`) must match the entry's exact Xiaohe
     *   letter at the same position.
     * - Results are deduplicated by word and ordered by weight descending, source priority
     *   (Contacts before Gboard on equal weight), then lexicographically.
     */
    fun lookup(rawCode: String, limit: Int = DEFAULT_LOOKUP_LIMIT): List<String> {
        if (limit <= 0 || rawCode.isEmpty()) return emptyList()
        val snap = snapshotRef.get()
        if (snap.byMergedKey.isEmpty()) return emptyList()

        val first = rawCode[0]
        if (first == ';' || first == '/' || first == '\'' || rawCode[rawCode.lastIndex] == '\'') {
            return emptyList()
        }

        val compactRaw = StringBuilder(rawCode.length)
        val mergedKey = StringBuilder(rawCode.length)
        var segLen = 0
        for (i in rawCode.indices) {
            val ch = rawCode[i]
            if (ch == '\'') {
                if (segLen == 0 || (segLen and 1) != 0) return emptyList()
                segLen = 0
                continue
            }
            val code = ch.code
            if (code >= CHAR_TO_MERGED_TOKEN.size) return emptyList()
            val merged = CHAR_TO_MERGED_TOKEN[code]
            if (merged == '\u0000') return emptyList()
            compactRaw.append(ch)
            mergedKey.append(merged)
            segLen++
        }
        if (segLen == 0 || (segLen and 1) != 0) return emptyList()

        val syllableCount = compactRaw.length / 2
        if (syllableCount !in MIN_WORD_LENGTH..MAX_WORD_LENGTH) return emptyList()

        val bucket = snap.byMergedKey[mergedKey.toString()] ?: return emptyList()
        val out = ArrayList<String>(minOf(limit, bucket.size))
        for (entry in bucket) {
            if (!matchesExactSwipes(compactRaw, entry.exactCode)) continue
            if (entry.word !in out) {
                out.add(entry.word)
                if (out.size >= limit) break
            }
        }
        return out
    }

    /**
     * Schedules a non-blocking asynchronous rebuild from [sharedDir].
     * Returns the monotonically increasing target generation for this refresh request.
     */
    fun scheduleRefresh(sharedDir: File): Long {
        val targetGen = generation.incrementAndGet()
        backgroundExecutor.execute {
            runCatching {
                runBuildAndCommit(sharedDir, targetGen, skipIfSupersededBeforeRead = true)
            }
        }
        return targetGen
    }

    /**
     * Synchronously rebuilds the index from [sharedDir] and commits it atomically if not
     * superseded by a newer refresh or [clear]. Returns the indexed unique entry count
     * (or current snapshot entry count if superseded).
     */
    fun refreshFromSharedDirSync(sharedDir: File): Int {
        val targetGen = generation.incrementAndGet()
        runBuildAndCommit(sharedDir, targetGen, skipIfSupersededBeforeRead = false)
        return snapshotRef.get().entryCount
    }

    /**
     * Immediately clears the in-memory index and invalidates any in-flight older rebuilds so
     * cleared/deleted entries can never be resurrected by late background work.
     */
    fun clear() {
        synchronized(commitLock) {
            val nextGen = generation.incrementAndGet()
            snapshotRef.set(
                Snapshot(
                    byMergedKey = emptyMap(),
                    entryCount = 0,
                    version = nextGen,
                    ready = false
                )
            )
        }
    }

    private fun runBuildAndCommit(
        sharedDir: File,
        targetGen: Long,
        skipIfSupersededBeforeRead: Boolean
    ): Boolean {
        onBeforeBuildForTest?.invoke(targetGen)
        if (skipIfSupersededBeforeRead && targetGen < generation.get()) {
            return false
        }
        val built = buildSnapshot(sharedDir, targetGen)
        onBeforeCommitForTest?.invoke(targetGen)
        synchronized(commitLock) {
            if (targetGen != generation.get()) {
                return false
            }
            snapshotRef.set(built)
            return true
        }
    }

    private fun buildSnapshot(sharedDir: File, version: Long): Snapshot {
        val sources = discoverEnabledPersonalDictFiles(sharedDir)
        if (sources.isEmpty()) {
            return Snapshot(
                byMergedKey = emptyMap(),
                entryCount = 0,
                version = version,
                ready = true
            )
        }

        // Keyed by mergedKey -> (Triple(word, exactCode) -> best IndexedEntry)
        val grouped = HashMap<String, HashMap<Pair<String, String>, IndexedEntry>>(256)
        var acceptedLines = 0

        for (dict in sources) {
            if (acceptedLines >= MAX_TOTAL_ENTRIES) break
            val file = dict.file
            if (!file.isFile || file.length() !in 1L..MAX_FILE_BYTES) continue
            val sourcePriority = sourcePriorityOf(dict.source)
            val defaultWeight = defaultWeightFor(dict.source)

            runCatching {
                BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { reader ->
                    var inHeader = false
                    var isFirstLine = true
                    var rawLine = reader.readLine()
                    while (rawLine != null && acceptedLines < MAX_TOTAL_ENTRIES) {
                        val line = if (isFirstLine) {
                            isFirstLine = false
                            rawLine.removePrefix("\uFEFF")
                        } else {
                            rawLine
                        }
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                            rawLine = reader.readLine()
                            continue
                        }
                        if (!inHeader && trimmed == "---") {
                            inHeader = true
                            rawLine = reader.readLine()
                            continue
                        }
                        if (inHeader) {
                            if (trimmed == "...") {
                                inHeader = false
                            }
                            rawLine = reader.readLine()
                            continue
                        }

                        if (consumeDictLine(line, sourcePriority, defaultWeight, grouped)) {
                            acceptedLines++
                        }
                        rawLine = reader.readLine()
                    }
                }
            }
        }

        if (grouped.isEmpty()) {
            return Snapshot(
                byMergedKey = emptyMap(),
                entryCount = 0,
                version = version,
                ready = true
            )
        }

        val finalMap = HashMap<String, List<IndexedEntry>>(grouped.size * 4 / 3 + 8)
        val uniqueWords = HashSet<String>(acceptedLines.coerceAtLeast(16))
        for ((mergedKey, bucketMap) in grouped) {
            val sorted = bucketMap.values.sortedWith(ENTRY_COMPARATOR)
            finalMap[mergedKey] = sorted
            for (entry in sorted) {
                uniqueWords.add(entry.word)
            }
        }

        return Snapshot(
            byMergedKey = finalMap,
            entryCount = uniqueWords.size,
            version = version,
            ready = true
        )
    }

    private fun consumeDictLine(
        line: String,
        sourcePriority: Int,
        defaultWeight: Int,
        grouped: HashMap<String, HashMap<Pair<String, String>, IndexedEntry>>
    ): Boolean {
        val firstTab = line.indexOf('\t')
        if (firstTab <= 0 || firstTab >= line.lastIndex) return false

        val word = line.substring(0, firstTab).trim()
        if (!LocalHanziPinyinConverter.isPureHanzi(word)) return false
        val wordLen = LocalHanziPinyinConverter.hanziLength(word)
        if (wordLen !in MIN_WORD_LENGTH..MAX_WORD_LENGTH) return false
        if (ExternalLexiconParser.detectPrivacyReason("", word) != null) return false

        val secondTab = line.indexOf('\t', firstTab + 1)
        val rawPinyin = if (secondTab > firstTab) {
            line.substring(firstTab + 1, secondTab).trim()
        } else {
            line.substring(firstTab + 1).trim()
        }
        if (rawPinyin.isEmpty()) return false

        val normalizedPinyin = LocalHanziPinyinConverter.normalizePinyinSequence(
            raw = rawPinyin,
            expectedWord = word
        ) ?: return false

        val exactCodes = encodePinyinToXiaoheCodes(normalizedPinyin)
        if (exactCodes.isEmpty()) return false

        val weight = if (secondTab > firstTab) {
            val thirdTab = line.indexOf('\t', secondTab + 1)
            val rawWeight = if (thirdTab > secondTab) {
                line.substring(secondTab + 1, thirdTab).trim()
            } else {
                line.substring(secondTab + 1).trim()
            }
            rawWeight.toIntOrNull()?.coerceAtLeast(1) ?: defaultWeight
        } else {
            defaultWeight
        }

        var indexedAny = false
        for (exactCode in exactCodes) {
            val mergedKey = exactCodeToMergedKey(exactCode) ?: continue
            val bucket = grouped.getOrPut(mergedKey) { HashMap(4) }
            val dedupKey = word to exactCode
            val candidate = IndexedEntry(
                word = word,
                exactCode = exactCode,
                weight = weight,
                sourcePriority = sourcePriority
            )
            val prev = bucket[dedupKey]
            if (prev == null || isHigherPriority(candidate, prev)) {
                bucket[dedupKey] = candidate
            }
            indexedAny = true
        }
        return indexedAny
    }

    /**
     * Read-only discovery matching [UserRimeLexiconManager.listLexicons] without mutating
     * `.user_lexicons.tsv`, strictly filtering to enabled [PERSONAL_SOURCES].
     */
    private fun discoverEnabledPersonalDictFiles(sharedDir: File): List<SourceDictFile> {
        val cnDictsDir = File(sharedDir, "cn_dicts")
        if (!cnDictsDir.isDirectory) return emptyList()

        val result = ArrayList<SourceDictFile>(4)
        val seenIds = HashSet<String>()
        val manifestFile = File(cnDictsDir, UserRimeLexiconManager.MANIFEST_FILENAME)
        if (manifestFile.isFile) {
            runCatching {
                manifestFile.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    for (raw in lines) {
                        if (raw.isBlank() || raw.startsWith("#")) continue
                        val cols = raw.split('\t')
                        if (cols.size < 6) continue
                        val id = sanitizeId(cols[0])
                        if (id.isEmpty()) continue
                        seenIds.add(id)
                        val source = UserLexiconSource.fromCode(cols[2].trim())
                        if (source !in PERSONAL_SOURCES) continue
                        val enabledCol = cols[3].trim()
                        val enabled = enabledCol != "0" && !enabledCol.equals("false", ignoreCase = true)
                        if (!enabled) continue
                        val file = File(sharedDir, UserRimeLexiconManager.filePathFor(id))
                        if (file.isFile && file.length() in 1L..MAX_FILE_BYTES) {
                            result.add(SourceDictFile(file = file, source = source))
                        }
                    }
                }
            }
        }

        // Match UserRimeLexiconManager fallback: an unmanifested user_contacts.dict.yaml is
        // treated as enabled CONTACTS, while a contacts entry explicitly disabled in the manifest
        // is already in seenIds and stays excluded.
        val contactsId = UserRimeLexiconManager.CONTACTS_LEXICON_ID
        if (contactsId !in seenIds) {
            val contactsFile = File(sharedDir, UserRimeLexiconManager.filePathFor(contactsId))
            if (contactsFile.isFile && contactsFile.length() in 1L..MAX_FILE_BYTES) {
                result.add(SourceDictFile(file = contactsFile, source = UserLexiconSource.CONTACTS))
            }
        }
        return result
    }

    companion object {
        const val DEFAULT_LOOKUP_LIMIT: Int = 6
        const val MIN_WORD_LENGTH: Int = 2
        const val MAX_WORD_LENGTH: Int = 12
        const val MAX_FILE_BYTES: Long = 8L * 1024L * 1024L
        const val MAX_TOTAL_ENTRIES: Int = 100_000
        private const val MAX_CODE_VARIANTS_PER_ENTRY: Int = 16
        private const val CONTACTS_DEFAULT_WEIGHT: Int = 1500
        private const val GBOARD_DEFAULT_WEIGHT: Int = 1000

        val PERSONAL_SOURCES: Set<UserLexiconSource> = setOf(
            UserLexiconSource.CONTACTS,
            UserLexiconSource.GBOARD
        )

        val shared: Flypy14PersonalLexicon = Flypy14PersonalLexicon()

        private val SYLLABLE_ALIASES: Map<String, String> = mapOf(
            "lue" to "lve",
            "nue" to "nve",
            "jv" to "ju",
            "qv" to "qu",
            "xv" to "xu",
            "yv" to "yu",
            "jve" to "jue",
            "qve" to "que",
            "xve" to "xue",
            "yve" to "yue"
        )

        private val PINYIN_TO_XIAOHE_CODES: Map<String, List<String>> = run {
            val grouped = HashMap<String, ArrayList<String>>(430)
            for ((code, pinyin) in Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN) {
                grouped.getOrPut(pinyin) { ArrayList(2) }.add(code)
            }
            for ((_, list) in grouped) {
                list.sort()
            }
            grouped
        }

        private val CHAR_TO_MERGED_TOKEN: CharArray = CharArray(128).apply {
            for (row in Flypy14KeyHelper.KEY_ROWS) {
                for (spec in row) {
                    this[spec.tapToken.code] = spec.tapToken
                    this[spec.leftChar.code] = spec.tapToken
                    spec.rightChar?.let { this[it.code] = spec.tapToken }
                }
            }
        }

        private val ENTRY_COMPARATOR: Comparator<IndexedEntry> =
            compareByDescending<IndexedEntry> { it.weight }
                .thenByDescending { it.sourcePriority }
                .thenBy { it.word }
                .thenBy { it.exactCode }

        private fun defaultBackgroundExecutor(): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "Flypy14PersonalLexicon").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY - 1
                }
            }

        private fun sourcePriorityOf(source: UserLexiconSource): Int = when (source) {
            UserLexiconSource.CONTACTS -> 2
            UserLexiconSource.GBOARD -> 1
            else -> 0
        }

        private fun defaultWeightFor(source: UserLexiconSource): Int = when (source) {
            UserLexiconSource.CONTACTS -> CONTACTS_DEFAULT_WEIGHT
            else -> GBOARD_DEFAULT_WEIGHT
        }

        private fun isHigherPriority(candidate: IndexedEntry, existing: IndexedEntry): Boolean {
            if (candidate.weight != existing.weight) return candidate.weight > existing.weight
            return candidate.sourcePriority > existing.sourcePriority
        }

        private fun matchesExactSwipes(compactRaw: CharSequence, exactCode: String): Boolean {
            if (compactRaw.length != exactCode.length) return false
            for (i in 0 until compactRaw.length) {
                val token = compactRaw[i]
                if (token in 'a'..'z' && token != exactCode[i]) return false
            }
            return true
        }

        internal fun encodePinyinToXiaoheCodes(normalizedPinyin: String): List<String> {
            val syllables = normalizedPinyin.split(' ')
            if (syllables.size !in MIN_WORD_LENGTH..MAX_WORD_LENGTH) return emptyList()

            var variants = ArrayList<String>(1)
            variants.add("")
            for (rawSyl in syllables) {
                val syl = SYLLABLE_ALIASES[rawSyl] ?: rawSyl
                val codes = PINYIN_TO_XIAOHE_CODES[syl] ?: return emptyList()
                val next = ArrayList<String>(minOf(variants.size * codes.size, MAX_CODE_VARIANTS_PER_ENTRY))
                outer@ for (prefix in variants) {
                    for (code in codes) {
                        next.add(prefix + code)
                        if (next.size >= MAX_CODE_VARIANTS_PER_ENTRY) break@outer
                    }
                }
                variants = next
            }
            return variants
        }

        internal fun exactCodeToMergedKey(exactCode: String): String? {
            if (exactCode.isEmpty() || (exactCode.length and 1) != 0) return null
            val sb = StringBuilder(exactCode.length)
            for (i in exactCode.indices) {
                val ch = exactCode[i]
                val code = ch.code
                if (code >= CHAR_TO_MERGED_TOKEN.size) return null
                val merged = CHAR_TO_MERGED_TOKEN[code]
                if (merged == '\u0000') return null
                sb.append(merged)
            }
            return sb.toString()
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
    }
}

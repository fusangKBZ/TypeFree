package com.typefree.ime.ime.v2

import android.content.Context
import com.typefree.ime.ime.engine.CompactEnglishLexicon
import com.typefree.ime.ime.predict.EnglishWordSuggester
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Zipf frequency-ranked SymSpell English typo correction (edit distance <= 2) + QWERTY physical
 * spatial tie-breaking + lightweight English bigram next-word predictor (Milestone 3).
 *
 * Backed by [CompactEnglishLexicon] (`en.dict.yaml` / `en_ext.dict.yaml`) and built-in Zipf core
 * ranks so it works immediately offline on both Android devices and pure JVM unit tests.
 */
class SymSpellEnglishEngine(
    initialEntries: List<CompactEnglishLexicon.EnglishWordEntry>? = null
) {

    private data class WordRecord(
        val display: String,
        val lower: String,
        val zipfScore: Double,
        val preserveCuratedCasing: Boolean
    )

    private data class ScoredCandidate(
        val record: WordRecord,
        val score: Double,
        val editDist: Int,
        val isPrefixMatch: Boolean
    )

    private val lock = Any()
    private val dictionary = HashMap<String, WordRecord>(4096)
    private val deleteIndex = HashMap<String, MutableList<String>>(32_768)
    private val prefixBuckets = HashMap<String, MutableList<String>>(4096)
    private val onlineBigrams = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()

    init {
        if (initialEntries != null) {
            loadFromEntries(initialEntries)
        } else {
            seedBuiltInDefaults()
        }
    }

    val vocabularySize: Int
        get() = synchronized(lock) { dictionary.size }

    fun loadFromContextAssets(context: Context) {
        val entries = CompactEnglishLexicon.loadFromContextAssets(context)
        if (entries.isNotEmpty()) {
            loadFromEntries(entries)
        }
    }

    fun loadFromRimeSharedDir(sharedDir: File) {
        val entries = CompactEnglishLexicon.loadFromRimeSharedDir(sharedDir)
        if (entries.isNotEmpty()) {
            loadFromEntries(entries)
        }
    }

    fun loadFromEntries(entries: List<CompactEnglishLexicon.EnglishWordEntry>) {
        synchronized(lock) {
            dictionary.clear()
            deleteIndex.clear()
            prefixBuckets.clear()

            seedBuiltInEntriesLocked()
            for (entry in entries) {
                val lower = entry.lowerCode.trim().lowercase(Locale.ROOT)
                if (lower.length !in MIN_WORD_LEN..MAX_WORD_LEN || !isPureAsciiLetters(lower)) continue
                val curatedDisplay = CURATED_CASE_MAP[lower]
                val hasSpecialCase = curatedDisplay != null || entry.text.any { it in 'A'..'Z' }
                val display = curatedDisplay ?: entry.text.trim().ifEmpty { lower }
                val zipf = maxOf(
                    EnglishWordSuggester.zipfScoreFor(lower),
                    weightToZipf(entry.weight)
                )
                upsertWordLocked(
                    WordRecord(
                        display = display,
                        lower = lower,
                        zipfScore = zipf,
                        preserveCuratedCasing = hasSpecialCase
                    )
                )
            }
            rebuildIndexesLocked()
        }
    }

    /**
     * Suggests Zipf-ranked English completions and SymSpell typo corrections (Damerau-Levenshtein
     * edit distance <= [maxEditDistance], capped at 2) with QWERTY keyboard spatial tie-breaking.
     *
     * Matches pinned Wave 2 contract:
     * `suggest(prefix, maxResults, maxEditDistance)`
     */
    fun suggest(
        prefix: String,
        maxResults: Int = 6,
        maxEditDistance: Int = DEFAULT_MAX_EDIT_DISTANCE
    ): List<String> {
        if (maxResults <= 0) return emptyList()
        val trimmed = prefix.trim()
        if (trimmed.length !in 1..MAX_WORD_LEN || !isPureAsciiLetters(trimmed)) return emptyList()

        val lower = trimmed.lowercase(Locale.ROOT)
        val clampedEditDist = maxEditDistance.coerceIn(0, MAX_INDEXED_EDIT_DISTANCE)

        val candidates = HashMap<String, ScoredCandidate>(64)

        synchronized(lock) {
            // 1. Exact dictionary match
            dictionary[lower]?.let { exact ->
                candidates[lower] = ScoredCandidate(
                    record = exact,
                    score = exact.zipfScore + EXACT_MATCH_BONUS,
                    editDist = 0,
                    isPrefixMatch = true
                )
            }

            // 2. Prefix completions (fast bucket lookup)
            val bucketKey = lower.take(min(lower.length, PREFIX_BUCKET_LEN))
            val bucket = prefixBuckets[bucketKey]
            if (bucket != null) {
                for (word in bucket) {
                    if (word.length < lower.length || !word.startsWith(lower)) continue
                    val rec = dictionary[word] ?: continue
                    val deltaLen = word.length - lower.length
                    val score = if (deltaLen == 0) {
                        rec.zipfScore + EXACT_MATCH_BONUS
                    } else {
                        rec.zipfScore + PREFIX_COMPLETION_BONUS - 0.06 * min(deltaLen, 12)
                    }
                    val existing = candidates[word]
                    if (existing == null || score > existing.score) {
                        candidates[word] = ScoredCandidate(rec, score, editDist = 0, isPrefixMatch = true)
                    }
                }
            }

            // 3. SymSpell symmetric-delete typo candidates (edit distance 1..clampedEditDist)
            if (clampedEditDist > 0 && lower.length >= 2) {
                val queryPrefix = lower.take(PREFIX_INDEX_LEN)
                val queryDeletes = LinkedHashSet<String>(32)
                queryDeletes.add(queryPrefix)
                generateDeletes(queryPrefix, clampedEditDist, queryDeletes)

                val visited = HashSet<String>(64)
                for (del in queryDeletes) {
                    // Direct lookup: query itself might be a superstring of a dict word (insertion typo)
                    dictionary[del]?.let { rec ->
                        if (visited.add(rec.lower)) {
                            evaluateTypoCandidate(lower, rec, clampedEditDist, candidates)
                        }
                    }
                    val postings = deleteIndex[del] ?: continue
                    for (dictWord in postings) {
                        if (!visited.add(dictWord)) continue
                        val rec = dictionary[dictWord] ?: continue
                        evaluateTypoCandidate(lower, rec, clampedEditDist, candidates)
                    }
                }
            }
        }

        if (candidates.isEmpty()) return emptyList()

        return candidates.values
            .asSequence()
            .sortedWith(
                compareByDescending<ScoredCandidate> { it.score }
                    .thenBy { it.editDist }
                    .thenByDescending { it.record.zipfScore }
                    .thenBy { it.record.lower.length }
                    .thenBy { it.record.lower }
            )
            .take(maxResults)
            .map { formatOutputCase(it.record, trimmed) }
            .distinct()
            .toList()
    }

    /**
     * Predicts likely next English words following [prevWord] using built-in conversational/tech
     * bigrams merged with online learned bigrams.
     *
     * Matches pinned Wave 2 contract:
     * `predictNextEnglish(prevWord, maxResults)`
     */
    fun predictNextEnglish(
        prevWord: String,
        maxResults: Int = 4
    ): List<String> {
        if (maxResults <= 0) return emptyList()
        val key = prevWord.trim().lowercase(Locale.ROOT)
        if (key.isEmpty() || !isPureAsciiLetters(key)) return emptyList()

        val scored = LinkedHashMap<String, Double>()

        // 1. Online learned bigrams get highest priority
        onlineBigrams[key]?.forEach { (next, count) ->
            val bonus = 2.0 + ln((count + 1).toDouble())
            scored[next] = (scored[next] ?: 0.0) + bonus
        }

        // 2. Built-in high-frequency English bigrams
        BUILTIN_BIGRAMS[key]?.forEachIndexed { idx, next ->
            val base = 1.5 - idx * 0.12
            scored[next] = (scored[next] ?: 0.0) + base
        }

        if (scored.isEmpty()) return emptyList()

        return scored.entries
            .asSequence()
            .sortedByDescending { it.value }
            .take(maxResults)
            .map { (w, _) -> CURATED_CASE_MAP[w] ?: w }
            .toList()
    }

    fun recordEnglishBigram(prevWord: String, nextWord: String, incognito: Boolean = false) {
        if (incognito) return
        val p = prevWord.trim().lowercase(Locale.ROOT)
        val n = nextWord.trim().lowercase(Locale.ROOT)
        if (p.isEmpty() || n.isEmpty() || !isPureAsciiLetters(p) || !isPureAsciiLetters(n)) return
        if (onlineBigrams.size >= MAX_ONLINE_BIGRAM_KEYS && !onlineBigrams.containsKey(p)) return
        val followers = onlineBigrams.computeIfAbsent(p) { ConcurrentHashMap() }
        followers.compute(n) { _, prev -> ((prev ?: 0) + 1).coerceAtMost(1_000) }
    }

    fun clearOnlineBigrams() {
        onlineBigrams.clear()
    }

    private fun seedBuiltInDefaults() {
        synchronized(lock) {
            dictionary.clear()
            deleteIndex.clear()
            prefixBuckets.clear()
            seedBuiltInEntriesLocked()
            rebuildIndexesLocked()
        }
    }

    private fun seedBuiltInEntriesLocked() {
        for (entry in CompactEnglishLexicon.builtInHighFreqEntries()) {
            val lower = entry.lowerCode.lowercase(Locale.ROOT)
            if (lower.length !in MIN_WORD_LEN..MAX_WORD_LEN || !isPureAsciiLetters(lower)) continue
            val curated = CURATED_CASE_MAP[lower]
            upsertWordLocked(
                WordRecord(
                    display = curated ?: entry.text,
                    lower = lower,
                    zipfScore = maxOf(EnglishWordSuggester.zipfScoreFor(lower), weightToZipf(entry.weight)),
                    preserveCuratedCasing = curated != null
                )
            )
        }
        for (raw in CompactEnglishLexicon.CURATED_MIXED_ENGLISH_CODES) {
            val lower = raw.trim().lowercase(Locale.ROOT)
            if (lower.length !in MIN_WORD_LEN..MAX_WORD_LEN || !isPureAsciiLetters(lower)) continue
            val curated = CURATED_CASE_MAP[lower]
            upsertWordLocked(
                WordRecord(
                    display = curated ?: lower,
                    lower = lower,
                    zipfScore = maxOf(EnglishWordSuggester.zipfScoreFor(lower), 5.05),
                    preserveCuratedCasing = curated != null
                )
            )
        }
        for ((word, zipf) in EXTRA_CORE_ZIPF_WORDS) {
            val curated = CURATED_CASE_MAP[word]
            upsertWordLocked(
                WordRecord(
                    display = curated ?: word,
                    lower = word,
                    zipfScore = zipf,
                    preserveCuratedCasing = curated != null
                )
            )
        }
    }

    private fun upsertWordLocked(record: WordRecord) {
        val prev = dictionary[record.lower]
        if (prev == null || record.zipfScore > prev.zipfScore || (record.preserveCuratedCasing && !prev.preserveCuratedCasing)) {
            dictionary[record.lower] = WordRecord(
                display = if (record.preserveCuratedCasing) record.display else (prev?.takeIf { it.preserveCuratedCasing }?.display ?: record.display),
                lower = record.lower,
                zipfScore = maxOf(record.zipfScore, prev?.zipfScore ?: 0.0),
                preserveCuratedCasing = record.preserveCuratedCasing || (prev?.preserveCuratedCasing == true)
            )
        }
    }

    private fun rebuildIndexesLocked() {
        deleteIndex.clear()
        prefixBuckets.clear()

        val sortedWords = dictionary.values
            .sortedWith(compareByDescending<WordRecord> { it.zipfScore }.thenBy { it.lower })

        for (rec in sortedWords) {
            val w = rec.lower
            val maxBucketLen = min(w.length, PREFIX_BUCKET_LEN)
            for (len in 1..maxBucketLen) {
                prefixBuckets.computeIfAbsent(w.substring(0, len)) { ArrayList() }.add(w)
            }
            if (w.length >= 2) {
                val pref = w.take(PREFIX_INDEX_LEN)
                val deletes = LinkedHashSet<String>(16)
                deletes.add(pref)
                generateDeletes(pref, MAX_INDEXED_EDIT_DISTANCE, deletes)
                for (del in deletes) {
                    val posting = deleteIndex.computeIfAbsent(del) { ArrayList(4) }
                    if (posting.size < MAX_POSTINGS_PER_DELETE) {
                        posting.add(w)
                    }
                }
            }
        }
    }

    private fun evaluateTypoCandidate(
        query: String,
        rec: WordRecord,
        maxEditDist: Int,
        candidates: HashMap<String, ScoredCandidate>
    ) {
        val target = rec.lower
        if (abs(query.length - target.length) > maxEditDist) return
        val dist = damerauLevenshteinDistance(query, target, maxEditDist)
        if (dist <= 0 || dist > maxEditDist) return

        // QWERTY physical spatial tie-break: adjacent-key typos receive significantly smaller penalty
        // than distant-key edits.
        val spatialCost = computeQwertySpatialCost(query, target, dist)
        val editPenalty = dist * EDIT_DISTANCE_PENALTY + spatialCost * SPATIAL_TIEBREAK_WEIGHT
        val firstCharBonus = if (query[0] == target[0]) FIRST_CHAR_MATCH_BONUS else 0.0
        val score = rec.zipfScore - editPenalty + firstCharBonus
        val prev = candidates[target]
        if (prev == null || score > prev.score) {
            candidates[target] = ScoredCandidate(
                record = rec,
                score = score,
                editDist = dist,
                isPrefixMatch = false
            )
        }
    }

    private fun generateDeletes(word: String, maxDist: Int, out: MutableSet<String>) {
        if (maxDist <= 0 || word.length <= 1) return
        val level1 = ArrayList<String>(word.length)
        for (i in word.indices) {
            val del = word.removeRange(i, i + 1)
            if (del.isNotEmpty() && out.add(del)) {
                level1.add(del)
            }
        }
        if (maxDist >= 2) {
            for (d1 in level1) {
                if (d1.length <= 1) continue
                for (i in d1.indices) {
                    val d2 = d1.removeRange(i, i + 1)
                    if (d2.isNotEmpty()) {
                        out.add(d2)
                    }
                }
            }
        }
    }

    private fun formatOutputCase(record: WordRecord, rawPrefix: String): String {
        if (rawPrefix.isEmpty()) return record.display
        val allUpper = rawPrefix.length >= 2 && rawPrefix.all { it in 'A'..'Z' }
        if (allUpper) return record.lower.uppercase(Locale.ROOT)
        if (record.preserveCuratedCasing) return record.display
        return EnglishWordSuggester.adaptCase(record.display, rawPrefix)
    }

    companion object {
        const val DEFAULT_MAX_EDIT_DISTANCE: Int = 2
        private const val MAX_INDEXED_EDIT_DISTANCE: Int = 2
        private const val PREFIX_INDEX_LEN: Int = 7
        private const val PREFIX_BUCKET_LEN: Int = 3
        private const val MIN_WORD_LEN: Int = 2
        private const val MAX_WORD_LEN: Int = 24
        private const val MAX_POSTINGS_PER_DELETE: Int = 24
        private const val MAX_ONLINE_BIGRAM_KEYS: Int = 512

        private const val EXACT_MATCH_BONUS: Double = 2.40
        private const val PREFIX_COMPLETION_BONUS: Double = 1.15
        private const val EDIT_DISTANCE_PENALTY: Double = 2.35
        private const val SPATIAL_TIEBREAK_WEIGHT: Double = 0.65
        private const val FIRST_CHAR_MATCH_BONUS: Double = 0.35

        private val QWERTY_POSITIONS: Map<Char, Pair<Float, Float>> = mapOf(
            'q' to (0.0f to 0.0f), 'w' to (1.0f to 0.0f), 'e' to (2.0f to 0.0f), 'r' to (3.0f to 0.0f),
            't' to (4.0f to 0.0f), 'y' to (5.0f to 0.0f), 'u' to (6.0f to 0.0f), 'i' to (7.0f to 0.0f),
            'o' to (8.0f to 0.0f), 'p' to (9.0f to 0.0f),

            'a' to (0.25f to 1.0f), 's' to (1.25f to 1.0f), 'd' to (2.25f to 1.0f), 'f' to (3.25f to 1.0f),
            'g' to (4.25f to 1.0f), 'h' to (5.25f to 1.0f), 'j' to (6.25f to 1.0f), 'k' to (7.25f to 1.0f),
            'l' to (8.25f to 1.0f),

            'z' to (0.75f to 2.0f), 'x' to (1.75f to 2.0f), 'c' to (2.75f to 2.0f), 'v' to (3.75f to 2.0f),
            'b' to (4.75f to 2.0f), 'n' to (5.75f to 2.0f), 'm' to (6.75f to 2.0f)
        )

        private val CURATED_CASE_MAP: Map<String, String> = mapOf(
            "ios" to "iOS",
            "macos" to "macOS",
            "iphone" to "iPhone",
            "ipad" to "iPad",
            "android" to "Android",
            "github" to "GitHub",
            "gitlab" to "GitLab",
            "chatgpt" to "ChatGPT",
            "openai" to "OpenAI",
            "deepseek" to "DeepSeek",
            "typeneo" to "TypeNeo",
            "typefree" to "TypeFree",
            "qwen" to "Qwen",
            "claude" to "Claude",
            "gemini" to "Gemini",
            "api" to "API",
            "sdk" to "SDK",
            "ndk" to "NDK",
            "jni" to "JNI",
            "sql" to "SQL",
            "pdf" to "PDF",
            "wifi" to "WiFi",
            "ok" to "OK",
            "ai" to "AI",
            "llm" to "LLM",
            "mcp" to "MCP"
        )

        private val EXTRA_CORE_ZIPF_WORDS: Map<String, Double> = mapOf(
            "the" to 7.60, "hello" to 6.40, "world" to 6.10, "receive" to 5.45,
            "because" to 6.20, "tomorrow" to 5.90, "morning" to 5.95, "meeting" to 5.85,
            "android" to 5.75, "github" to 5.65, "deepseek" to 5.60, "qwen" to 5.55,
            "keyboard" to 5.50, "project" to 5.90, "message" to 5.70, "thanks" to 6.15,
            "please" to 6.10, "friend" to 5.75, "really" to 6.05, "should" to 6.15,
            "different" to 5.80, "important" to 5.85, "question" to 5.75, "remember" to 5.70
        )

        private val BUILTIN_BIGRAMS: Map<String, List<String>> = mapOf(
            "thank" to listOf("you", "god", "goodness", "everyone"),
            "thanks" to listOf("for", "a", "so", "again"),
            "good" to listOf("morning", "night", "luck", "job", "idea"),
            "see" to listOf("you", "if", "the", "what"),
            "how" to listOf("are", "to", "about", "much"),
            "i" to listOf("am", "have", "think", "will", "want"),
            "you" to listOf("are", "can", "have", "know", "want"),
            "we" to listOf("are", "can", "need", "will", "should"),
            "looking" to listOf("forward", "for", "at", "good"),
            "forward" to listOf("to", "it", "the"),
            "let" to listOf("me", "us", "it", "them"),
            "please" to listOf("let", "check", "send", "help", "note"),
            "nice" to listOf("to", "work", "job", "day"),
            "have" to listOf("a", "to", "you", "been"),
            "want" to listOf("to", "some", "more", "this"),
            "need" to listOf("to", "help", "more", "some"),
            "going" to listOf("to", "be", "on", "out"),
            "pull" to listOf("request", "the", "up", "from"),
            "code" to listOf("review", "base", "for", "is"),
            "machine" to listOf("learning", "code", "is"),
            "happy" to listOf("birthday", "new", "to", "with"),
            "no" to listOf("problem", "worries", "way", "need"),
            "of" to listOf("course", "the", "this", "all"),
            "in" to listOf("the", "this", "a", "case"),
            "on" to listOf("the", "my", "this", "time"),
            "at" to listOf("the", "home", "work", "all")
        )

        private fun weightToZipf(weight: Int): Double {
            return 3.40 + ((weight - 500).coerceIn(0, 400) / 400.0) * 2.60
        }

        private fun isPureAsciiLetters(s: String): Boolean {
            if (s.isEmpty()) return false
            for (ch in s) {
                if (ch !in 'a'..'z' && ch !in 'A'..'Z') return false
            }
            return true
        }

        /**
         * Optimal String Alignment / Damerau-Levenshtein distance bounded by [maxDist].
         * Handles adjacent character transpositions (e.g. `teh` -> `the`, `andorid` -> `android`)
         * as edit distance 1.
         */
        internal fun damerauLevenshteinDistance(a: String, b: String, maxDist: Int = 2): Int {
            val n = a.length
            val m = b.length
            if (a == b) return 0
            if (abs(n - m) > maxDist) return maxDist + 1
            if (n == 0) return m
            if (m == 0) return n

            val prev2 = IntArray(m + 1)
            var prev = IntArray(m + 1) { it }
            var curr = IntArray(m + 1)

            for (i in 1..n) {
                curr[0] = i
                var rowMin = curr[0]
                val ca = a[i - 1]
                for (j in 1..m) {
                    val cb = b[j - 1]
                    val cost = if (ca == cb) 0 else 1
                    var best = min(
                        min(prev[j] + 1, curr[j - 1] + 1),
                        prev[j - 1] + cost
                    )
                    if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                        best = min(best, prev2[j - 2] + 1)
                    }
                    curr[j] = best
                    if (best < rowMin) rowMin = best
                }
                if (rowMin > maxDist) return maxDist + 1
                System.arraycopy(prev, 0, prev2, 0, m + 1)
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[m]
        }

        internal fun qwertyKeyDistance(a: Char, b: Char): Double {
            if (a == b) return 0.0
            val pa = QWERTY_POSITIONS[a.lowercaseChar()] ?: return 3.0
            val pb = QWERTY_POSITIONS[b.lowercaseChar()] ?: return 3.0
            val dx = (pa.first - pb.first).toDouble()
            val dy = (pa.second - pb.second).toDouble()
            return sqrt(dx * dx + dy * dy)
        }

        internal fun computeQwertySpatialCost(query: String, target: String, editDist: Int): Double {
            if (query.length == target.length) {
                // Check for adjacent transposition (very cheap physical timing slip)
                var mismatches = 0
                var totalSpatial = 0.0
                var i = 0
                while (i < query.length) {
                    if (query[i] != target[i]) {
                        if (i + 1 < query.length && query[i] == target[i + 1] && query[i + 1] == target[i]) {
                            totalSpatial += 0.45 // transposition is very plausible
                            i += 2
                            continue
                        }
                        mismatches++
                        totalSpatial += qwertyKeyDistance(query[i], target[i])
                    }
                    i++
                }
                return if (mismatches == 0) totalSpatial else totalSpatial
            }
            // Insertion / deletion (omitted or extra tap): moderate neutral spatial cost
            return editDist * 1.10
        }
    }
}

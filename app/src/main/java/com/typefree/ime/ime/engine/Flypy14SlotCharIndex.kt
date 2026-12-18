package com.typefree.ime.ime.engine

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln

/**
 * Compact in-memory lookup table mapping any 2-key 14-key Xiaohe Shuangpin token pair
 * (ambiguous dual-key like `BU`, `CU`, mixed swipe+tap like `nU`, or exact lowercase like `ni`)
 * to its top frequency-ranked single Hanzi characters from bundled `cn_dicts/8105.dict.yaml`,
 * along with base-dictionary-attested polyphone emission priors from `cn_dicts/base.dict.yaml`.
 *
 * Used by the C++17 NEON incremental neural beam decoder (`NeuralRerankerBridge.beamDecodeSlots`)
 * to decode 14-key long sentences without Rime `Poet`'s `-12` per-edge segmentation bias or
 * unattested archaic polyphone leaks (e.g. `车(ju)`, `折(she)`, `家(jie:0)`).
 */
class Flypy14SlotCharIndex {

    @Volatile
    private var pinyinToChars: Map<String, List<Pair<Char, Int>>> = emptyMap()

    @Volatile
    private var charMaxWeight: Map<Char, Int> = emptyMap()

    @Volatile
    private var baseAttestedCharPinyins: Map<Char, Map<String, Int>> = emptyMap()

    @Volatile
    private var baseMaxCountByChar: Map<Char, Int> = emptyMap()

    @Volatile
    private var baseTwoCharByPinyinPair: Map<String, List<Pair<String, Int>>> = emptyMap()

    private val slotPriorCache = ConcurrentHashMap<String, Pair<String, FloatArray>>()

    private val expandedSlotPriorCache = ConcurrentHashMap<String, Pair<String, FloatArray>>()

    private val bridgeWordsCache = ConcurrentHashMap<String, String>()

    private val pinyinPairsCache = ConcurrentHashMap<String, List<Pair<String, Int>>>()

    data class ResolvedBeamInputs(
        val slotCharLists: List<String>,
        val slotPriors: List<FloatArray>,
        val bridgeWords: List<String>
    )

    val isLoaded: Boolean
        get() = pinyinToChars.isNotEmpty()

    fun loadFromContextAssets(context: Context): Boolean {
        if (isLoaded && baseAttestedCharPinyins.isNotEmpty()) return true
        return runCatching {
            if (!isLoaded) {
                context.assets.open(ASSET_8105_PATH).use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        loadFromLines(reader.lineSequence())
                    }
                }
            }
            if (baseAttestedCharPinyins.isEmpty()) {
                runCatching {
                    context.assets.open(ASSET_BASE_PATH).use { stream ->
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                            loadBaseAttestationFromLines(reader.lineSequence())
                        }
                    }
                }
            }
            isLoaded
        }.getOrDefault(false)
    }

    fun loadFromLines(lines: Sequence<String>) {
        val grouped = HashMap<String, ArrayList<Pair<Char, Int>>>(512)
        val maxWeights = HashMap<Char, Int>(8192)
        var inBody = false
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (!inBody) {
                if (line == "...") {
                    inBody = true
                }
                continue
            }
            if (line.isEmpty() || line.startsWith("#")) continue
            val tab1 = line.indexOf('\t')
            if (tab1 != 1) continue // strictly single BMP Hanzi char
            val ch = line[0]
            if (ch.code < 0x3400) continue
            val tab2 = line.indexOf('\t', tab1 + 1)
            val py = if (tab2 > tab1) line.substring(tab1 + 1, tab2).trim() else line.substring(tab1 + 1).trim()
            if (py.isEmpty() || py.contains(' ')) continue
            val weight = if (tab2 > tab1) {
                val tab3 = line.indexOf('\t', tab2 + 1)
                val wtStr = if (tab3 > tab2) line.substring(tab2 + 1, tab3).trim() else line.substring(tab2 + 1).trim()
                wtStr.toIntOrNull() ?: 1
            } else {
                1
            }
            grouped.getOrPut(py) { ArrayList(16) }.add(ch to weight)
            val prevMax = maxWeights[ch]
            if (prevMax == null || weight > prevMax) {
                maxWeights[ch] = weight
            }
        }
        if (grouped.isNotEmpty()) {
            for ((_, list) in grouped) {
                list.sortByDescending { it.second }
            }
            charMaxWeight = maxWeights
            pinyinToChars = grouped
            slotPriorCache.clear()
            expandedSlotPriorCache.clear()
        }
    }

    /**
     * Loads multi-character word attestations from `cn_dicts/base.dict.yaml` so modern productive
     * polyphones (`埋:man`, `给:ji`, `觉:jiao`, `没:mo`, `乐:yue`, `重:chong`, `还:huan`) receive
     * `0.0f` prior while unattested archaic readings (`车:ju`, `折:she`, `家:jie:0`) are filtered
     * or softly penalized.
     */
    fun loadBaseAttestationFromLines(lines: Sequence<String>) {
        val attested = HashMap<Char, HashMap<String, Int>>(4096)
        val twoCharByPair = HashMap<String, ArrayList<Pair<String, Int>>>(8192)
        var inBody = false
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (!inBody) {
                if (line == "...") {
                    inBody = true
                }
                continue
            }
            if (line.isEmpty() || line.startsWith("#")) continue
            val tab1 = line.indexOf('\t')
            if (tab1 < 2) continue // multi-character phrases only
            val word = line.substring(0, tab1).trim()
            if (word.length < 2) continue
            val tab2 = line.indexOf('\t', tab1 + 1)
            val pyStr = if (tab2 > tab1) line.substring(tab1 + 1, tab2).trim() else line.substring(tab1 + 1).trim()
            if (pyStr.isEmpty()) continue
            val syllables = pyStr.split(' ')
            if (syllables.size != word.length) continue
            for (i in word.indices) {
                val ch = word[i]
                if (ch.code < 0x3400) continue
                val syl = syllables[i].trim()
                if (syl.isEmpty()) continue
                val map = attested.getOrPut(ch) { HashMap(4) }
                map[syl] = (map[syl] ?: 0) + 1
            }
            if (word.length == 2 && word[0].code >= 0x3400 && word[1].code >= 0x3400) {
                val weight = if (tab2 > tab1) {
                    val tab3 = line.indexOf('\t', tab2 + 1)
                    val wtStr = if (tab3 > tab2) line.substring(tab2 + 1, tab3).trim() else line.substring(tab2 + 1).trim()
                    wtStr.toIntOrNull() ?: 0
                } else {
                    0
                }
                if (weight >= MIN_PINYIN_WORD_WEIGHT) {
                    val s0 = syllables[0].trim()
                    val s1 = syllables[1].trim()
                    if (s0.isNotEmpty() && s1.isNotEmpty()) {
                        twoCharByPair.getOrPut("$s0 $s1") { ArrayList(4) }.add(word to weight)
                    }
                }
            }
        }
        if (attested.isNotEmpty()) {
            val maxByChar = HashMap<Char, Int>(attested.size)
            for ((ch, pyCounts) in attested) {
                var best = 0
                for (c in pyCounts.values) {
                    if (c > best) best = c
                }
                maxByChar[ch] = best
            }
            baseAttestedCharPinyins = attested
            baseMaxCountByChar = maxByChar
            baseTwoCharByPinyinPair = twoCharByPair
            slotPriorCache.clear()
            expandedSlotPriorCache.clear()
            bridgeWordsCache.clear()
            pinyinPairsCache.clear()
        }
    }

    /**
     * Returns up to [maxChars] frequency-ranked candidate characters for a 2-key 14-key slot `(t1, t2)`.
     */
    internal fun frequencyFor(char: Char, reading: String): Int {
        val entries = pinyinToChars[reading] ?: return charMaxWeight[char] ?: 0
        return entries.firstOrNull { it.first == char }?.second ?: 0
    }

    fun charsForSlot(t1: Char, t2: Char, maxChars: Int = MAX_CHARS_PER_SLOT): String {
        return charsAndPriorsForSlot(t1, t2, maxChars).first
    }

    /**
     * Returns `(chars, priors)` for a 2-key 14-key slot `(t1, t2)`.
     * - Hard-drops only unattested `wt == 0 && charMaxWt >= 10_000` placeholder readings.
     * - Applies a soft Bayesian log-prior (floored at `-2.5f`) only to unattested rare/archaic
     *   readings (`wt <= 1 && charMaxWt >= 10_000`, or `baseMaxCount >= 3 && wt < charMaxWt * 0.10`).
     * - Keeps all monophones and all `base.dict.yaml`-attested polyphones at `0.0f`.
     */
    fun charsAndPriorsForSlot(
        t1: Char,
        t2: Char,
        maxChars: Int = MAX_CHARS_PER_SLOT
    ): Pair<String, FloatArray> {
        val table = pinyinToChars
        if (table.isEmpty() || maxChars <= 0) return "" to EMPTY_PRIORS
        val key = "$t1$t2"
        if (maxChars == MAX_CHARS_PER_SLOT) {
            slotPriorCache[key]?.let { return it }
            expandedSlotPriorCache[key]?.let { expanded ->
                val sliced = if (expanded.first.length <= MAX_CHARS_PER_SLOT) {
                    expanded
                } else {
                    expanded.first.substring(0, MAX_CHARS_PER_SLOT) to
                        expanded.second.copyOf(MAX_CHARS_PER_SLOT)
                }
                slotPriorCache[key] = sliced
                return sliced
            }
        } else if (maxChars == EXPANDED_MAX_CHARS_PER_SLOT) {
            expandedSlotPriorCache[key]?.let { return it }
            slotPriorCache[key]?.let { base ->
                if (base.first.length < MAX_CHARS_PER_SLOT) {
                    if (expandedSlotPriorCache.size < MAX_EXPANDED_SLOT_CACHE_SIZE) {
                        expandedSlotPriorCache[key] = base
                    }
                    return base
                }
            }
        }

        val l1 = Flypy14KeyHelper.tokenToLetters(t1)
        val l2 = Flypy14KeyHelper.tokenToLetters(t2)
        if (l1.isEmpty() || l2.isEmpty()) return "" to EMPTY_PRIORS

        val maxWeights = charMaxWeight
        val attestedMap = baseAttestedCharPinyins
        val maxBaseMap = baseMaxCountByChar

        val bestEntry = HashMap<Char, Pair<Int, Float>>(128)
        for (a in l1) {
            for (b in l2) {
                val py = Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["$a$b"] ?: continue
                val entries = table[py] ?: continue
                for ((ch, wt) in entries) {
                    val maxWt = maxWeights[ch] ?: wt
                    val attested = (attestedMap[ch]?.get(py) ?: 0) > 0
                    if (wt == 0 && maxWt >= RARE_MAX_WEIGHT_THRESHOLD && !attested) {
                        continue
                    }
                    val maxBaseCount = maxBaseMap[ch] ?: 0
                    val prior = if (!attested && (
                            (wt <= 1 && maxWt >= RARE_MAX_WEIGHT_THRESHOLD) ||
                            (maxBaseCount >= UNATTESTED_BASE_MAX_THRESHOLD &&
                                wt.toDouble() < maxWt.toDouble() * UNATTESTED_WEIGHT_RATIO_THRESHOLD)
                        )
                    ) {
                        ln(wt.coerceAtLeast(1).toDouble() / maxWt.coerceAtLeast(1).toDouble())
                            .toFloat()
                            .coerceIn(SOFT_PRIOR_FLOOR, 0f)
                    } else {
                        0f
                    }
                    val prev = bestEntry[ch]
                    if (prev == null || prior > prev.second || (prior == prev.second && wt > prev.first)) {
                        bestEntry[ch] = wt to prior
                    }
                }
            }
        }
        if (bestEntry.isEmpty()) return "" to EMPTY_PRIORS

        val sorted = bestEntry.entries
            .sortedByDescending { it.value.first }
            .take(maxChars)
        val sb = StringBuilder(sorted.size)
        val priors = FloatArray(sorted.size)
        for (i in sorted.indices) {
            sb.append(sorted[i].key)
            priors[i] = sorted[i].value.second
        }
        val result = sb.toString() to priors
        if (maxChars == MAX_CHARS_PER_SLOT) {
            slotPriorCache[key] = result
        } else if (maxChars == EXPANDED_MAX_CHARS_PER_SLOT) {
            if (expandedSlotPriorCache.size < MAX_EXPANDED_SLOT_CACHE_SIZE) {
                expandedSlotPriorCache[key] = result
            }
            if (result.first.length <= MAX_CHARS_PER_SLOT) {
                slotPriorCache.putIfAbsent(key, result)
            }
        }
        return result
    }

    /**
     * Returns concatenated top-[maxWords] high-frequency 2-char `base.dict.yaml` words
     * (`weight >= MIN_BRIDGE_WORD_WEIGHT`) matching adjacent 14-key / 26-key slot pair
     * `(t0, t1) -> (t2, t3)`. Deduplicates words keeping maximum weight.
     */
    fun bridgeWordsForSlotPair(
        t0: Char,
        t1: Char,
        t2: Char,
        t3: Char,
        maxWords: Int = MAX_BRIDGE_WORDS_PER_PAIR
    ): String {
        val twoCharMap = baseTwoCharByPinyinPair
        if (twoCharMap.isEmpty() || maxWords <= 0) return ""
        val key = "$t0$t1$t2$t3"
        if (maxWords == MAX_BRIDGE_WORDS_PER_PAIR) {
            bridgeWordsCache[key]?.let { return it }
        }

        val l0 = Flypy14KeyHelper.tokenToLetters(t0)
        val l1 = Flypy14KeyHelper.tokenToLetters(t1)
        val l2 = Flypy14KeyHelper.tokenToLetters(t2)
        val l3 = Flypy14KeyHelper.tokenToLetters(t3)
        if (l0.isEmpty() || l1.isEmpty() || l2.isEmpty() || l3.isEmpty()) return ""

        val py0List = ArrayList<String>(4)
        for (a in l0) {
            for (b in l1) {
                val py = Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["$a$b"] ?: continue
                if (py !in py0List) py0List.add(py)
            }
        }
        if (py0List.isEmpty()) return ""

        val py1List = ArrayList<String>(4)
        for (a in l2) {
            for (b in l3) {
                val py = Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["$a$b"] ?: continue
                if (py !in py1List) py1List.add(py)
            }
        }
        if (py1List.isEmpty()) return ""

        val dedup = HashMap<String, Int>(24)
        for (py0 in py0List) {
            for (py1 in py1List) {
                val entries = twoCharMap["$py0 $py1"] ?: continue
                for ((word, wt) in entries) {
                    if (wt < MIN_BRIDGE_WORD_WEIGHT) continue
                    val prev = dedup[word]
                    if (prev == null || wt > prev) {
                        dedup[word] = wt
                    }
                }
            }
        }
        if (dedup.isEmpty()) {
            if (maxWords == MAX_BRIDGE_WORDS_PER_PAIR) {
                bridgeWordsCache[key] = ""
            }
            return ""
        }

        val sorted = dedup.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(maxWords)
        val sb = StringBuilder(sorted.size * 2)
        for (entry in sorted) {
            sb.append(entry.key)
        }
        val result = sb.toString()
        if (maxWords == MAX_BRIDGE_WORDS_PER_PAIR) {
            bridgeWordsCache[key] = result
        }
        return result
    }

    /**
     * Returns top-[maxPairs] space-separated 2-syllable Pinyin combinations (e.g. `"ni hao"`,
     * `"bu hui"`, `"ni hui"`) backed by high-frequency 2-char words in `base.dict.yaml`,
     * ordered by maximum word frequency descending.
     */
    fun topPinyinPairsForSlotPair(
        t0: Char,
        t1: Char,
        t2: Char,
        t3: Char,
        maxPairs: Int = MAX_PINYIN_PAIRS_PER_SLOT_PAIR
    ): List<String> {
        return topPinyinPairsWithWeightForSlotPair(t0, t1, t2, t3, maxPairs).map { it.first }
    }

    /**
     * Returns top-[maxPairs] `(pinyinPair, maxWordWeight)` entries backed by `base.dict.yaml`
     * for adjacent 14-key slots `(t0, t1) -> (t2, t3)`, ordered by max 2-char word frequency descending.
     */
    fun topPinyinPairsWithWeightForSlotPair(
        t0: Char,
        t1: Char,
        t2: Char,
        t3: Char,
        maxPairs: Int = MAX_PINYIN_PAIRS_PER_SLOT_PAIR
    ): List<Pair<String, Int>> {
        val twoCharMap = baseTwoCharByPinyinPair
        if (twoCharMap.isEmpty() || maxPairs <= 0) return emptyList()
        val key = "$t0$t1$t2$t3"
        if (maxPairs == MAX_PINYIN_PAIRS_PER_SLOT_PAIR) {
            pinyinPairsCache[key]?.let { return it }
        }

        val l0 = Flypy14KeyHelper.tokenToLetters(t0)
        val l1 = Flypy14KeyHelper.tokenToLetters(t1)
        val l2 = Flypy14KeyHelper.tokenToLetters(t2)
        val l3 = Flypy14KeyHelper.tokenToLetters(t3)
        if (l0.isEmpty() || l1.isEmpty() || l2.isEmpty() || l3.isEmpty()) return emptyList()

        val py0List = ArrayList<String>(4)
        for (a in l0) {
            for (b in l1) {
                val py = Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["$a$b"] ?: continue
                if (py !in py0List) py0List.add(py)
            }
        }
        if (py0List.isEmpty()) return emptyList()

        val py1List = ArrayList<String>(4)
        for (a in l2) {
            for (b in l3) {
                val py = Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["$a$b"] ?: continue
                if (py !in py1List) py1List.add(py)
            }
        }
        if (py1List.isEmpty()) return emptyList()

        val bestByPair = ArrayList<Pair<String, Int>>(16)
        for (py0 in py0List) {
            for (py1 in py1List) {
                val pairKey = "$py0 $py1"
                val entries = twoCharMap[pairKey] ?: continue
                var bestWt = 0
                for ((_, wt) in entries) {
                    if (wt > bestWt) bestWt = wt
                }
                if (bestWt > 0) {
                    bestByPair.add(pairKey to bestWt)
                }
            }
        }
        val result = if (bestByPair.isEmpty()) {
            emptyList()
        } else {
            bestByPair
                .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
                .take(maxPairs)
        }
        if (maxPairs == MAX_PINYIN_PAIRS_PER_SLOT_PAIR) {
            pinyinPairsCache[key] = result
        }
        return result
    }

    /**
     * Returns the maximum single-character frequency in `8105.dict.yaml` for each valid Mandarin
     * Pinyin syllable matched by 14-key slot `(t0, t1)`.
     */
    fun topSingleSyllableWeightsForSlot(t0: Char, t1: Char): Map<String, Int> {
        val table = pinyinToChars
        if (table.isEmpty()) return emptyMap()
        val l0 = Flypy14KeyHelper.tokenToLetters(t0)
        val l1 = Flypy14KeyHelper.tokenToLetters(t1)
        if (l0.isEmpty() || l1.isEmpty()) return emptyMap()
        val out = HashMap<String, Int>(4)
        for (a in l0) {
            for (b in l1) {
                val py = Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["$a$b"] ?: continue
                val topWeight = table[py]?.firstOrNull()?.second ?: continue
                val prev = out[py]
                if (prev == null || topWeight > prev) {
                    out[py] = topWeight
                }
            }
        }
        return out
    }

    /**
     * Returns up to [maxChars] frequency-ranked single Hanzi characters for an exact Mandarin
     * Pinyin [syllable] (from `8105.dict.yaml`), used when a multi-syllable lock needs trailing
     * single-character accessibility even if Rime's top page is saturated by phrases.
     */
    fun topSingleCharsForSyllable(syllable: String, maxChars: Int = 28): List<String> {
        if (maxChars <= 0) return emptyList()
        val clean = syllable.trim().lowercase()
        if (clean.isEmpty()) return emptyList()
        val entries = pinyinToChars[clean] ?: return emptyList()
        val out = ArrayList<String>(minOf(maxChars, entries.size))
        val seen = HashSet<Char>(minOf(maxChars, entries.size) * 2)
        for ((ch, _) in entries) {
            if (seen.add(ch)) {
                out.add(ch.toString())
                if (out.size >= maxChars) break
            }
        }
        return out
    }

    /**
     * Returns the `base.dict.yaml` weight of a 2-character [word] under [pinyinPair] (`"p0 p1"`),
     * or `0` if unattested.
     */
    fun twoCharWordWeight(pinyinPair: String, word: String): Int {
        if (word.length != 2) return 0
        val entries = baseTwoCharByPinyinPair[pinyinPair.trim().lowercase()] ?: return 0
        for ((w, wt) in entries) {
            if (w == word) return wt
        }
        return 0
    }

    /**
     * Parses a 14-key [rawCode] into per-syllable candidate char lists for neural beam decoding.
     */
    fun resolveSlotsForRawCode(rawCode: String): List<String>? {
        return resolveBeamInputsForRawCode(rawCode)?.slotCharLists
    }

    /**
     * Parses a 14-key [rawCode] into `(slotCharLists, slotPriors)` for neural beam decoding.
     */
    fun resolveSlotsWithPriorsForRawCode(rawCode: String): Pair<List<String>, List<FloatArray>>? {
        val resolved = resolveBeamInputsForRawCode(rawCode) ?: return null
        return resolved.slotCharLists to resolved.slotPriors
    }

    /**
     * Parses a 14-key / 26-key [rawCode] into `(slotCharLists, slotPriors, bridgeWords)` for
     * neural beam decoding with 2-char lexicon bridge rescue.
     *
     * Returns `null` when:
     * - The char index is not yet loaded.
     * - [rawCode] contains an incomplete (odd-length) syllable segment or non-Flypy14 characters.
     * - Any 2-key slot maps to zero valid Xiaohe Mandarin syllables (e.g. English typing).
     * - Total syllable count is outside the configured range (default 3..20).
     */
    fun resolveBeamInputsForRawCode(
        rawCode: String,
        minSyllables: Int = MIN_BEAM_SYLLABLES,
        maxCharsPerSlot: Int = MAX_CHARS_PER_SLOT
    ): ResolvedBeamInputs? {
        if (!isLoaded || rawCode.isEmpty() || maxCharsPerSlot <= 0) return null
        if (rawCode.startsWith(";") || rawCode.startsWith("/")) return null
        if (rawCode.endsWith("'")) return null

        val segments = rawCode.split('\'')
        val slots = ArrayList<String>(rawCode.length / 2)
        val priors = ArrayList<FloatArray>(rawCode.length / 2)
        val bridges = ArrayList<String>(rawCode.length / 2)
        var prevC1 = '\u0000'
        var prevC2 = '\u0000'
        for (seg in segments) {
            if (seg.isEmpty()) return null
            if ((seg.length and 1) != 0) return null
            var i = 0
            while (i < seg.length) {
                val c1 = seg[i]
                val c2 = seg[i + 1]
                if (!Flypy14KeyHelper.isFlypy14InputChar(c1) || !Flypy14KeyHelper.isFlypy14InputChar(c2)) {
                    return null
                }
                val (chars, slotPrior) = charsAndPriorsForSlot(c1, c2, maxCharsPerSlot)
                if (chars.isEmpty()) return null
                slots.add(chars)
                priors.add(slotPrior)
                if (slots.size == 1) {
                    bridges.add("")
                } else {
                    bridges.add(bridgeWordsForSlotPair(prevC1, prevC2, c1, c2))
                }
                prevC1 = c1
                prevC2 = c2
                if (slots.size > MAX_BEAM_SYLLABLES) return null
                i += 2
            }
        }
        if (slots.size < minSyllables) return null
        return ResolvedBeamInputs(
            slotCharLists = slots,
            slotPriors = priors,
            bridgeWords = bridges
        )
    }

    /** Recover an unambiguous display reading for a composed candidate, respecting exact swipes. */
    internal fun readingForCandidate(rawCode: String, text: String): String? {
        val code = rawCode.replace("'", "")
        if (code.length != 2 * text.length) return null
        val output = ArrayList<String>(text.length)
        for (i in text.indices) {
            val readings = Flypy14KeyHelper.validSyllablesForSlot(code.substring(2 * i, 2 * i + 2))
            var matched: String? = null
            for (py in readings) {
                if (pinyinToChars[py]?.any { it.first == text[i] } != true) continue
                if (matched != null) return null
                matched = py
            }
            output.add(matched ?: return null)
        }
        return output.joinToString(" ")
    }

    companion object {
        const val ASSET_8105_PATH: String = "rime/cn_dicts/8105.dict.yaml"
        const val ASSET_BASE_PATH: String = "rime/cn_dicts/base.dict.yaml"
        const val MAX_CHARS_PER_SLOT: Int = 80
        const val EXPANDED_MAX_CHARS_PER_SLOT: Int = 100
        const val MAX_EXPANDED_SLOT_CACHE_SIZE: Int = 512
        const val MIN_BEAM_SYLLABLES: Int = 3
        const val MAX_BEAM_SYLLABLES: Int = 20
        const val RARE_MAX_WEIGHT_THRESHOLD: Int = 10_000
        const val UNATTESTED_BASE_MAX_THRESHOLD: Int = 3
        const val UNATTESTED_WEIGHT_RATIO_THRESHOLD: Double = 0.10
        const val SOFT_PRIOR_FLOOR: Float = -2.5f
        const val MIN_PINYIN_WORD_WEIGHT: Int = 15_000
        const val MIN_BRIDGE_WORD_WEIGHT: Int = 100_000
        const val MAX_BRIDGE_WORDS_PER_PAIR: Int = 12
        const val MAX_PINYIN_PAIRS_PER_SLOT_PAIR: Int = 8

        private val EMPTY_PRIORS: FloatArray = FloatArray(0)

        val shared: Flypy14SlotCharIndex = Flypy14SlotCharIndex()
    }
}

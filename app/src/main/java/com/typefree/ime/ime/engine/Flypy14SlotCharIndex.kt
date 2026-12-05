package com.typefree.ime.ime.engine

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap

/**
 * Compact in-memory lookup table mapping any 2-key 14-key Xiaohe Shuangpin token pair
 * (ambiguous dual-key like `BU`, `CU`, mixed swipe+tap like `nU`, or exact lowercase like `ni`)
 * to its top frequency-ranked single Hanzi characters from bundled `cn_dicts/8105.dict.yaml`.
 *
 * Used by the C++17 NEON incremental neural beam decoder (`NeuralRerankerBridge.beamDecodeSlots`)
 * to decode 14-key long sentences without Rime `Poet`'s `-12` per-edge segmentation bias.
 */
class Flypy14SlotCharIndex {

    @Volatile
    private var pinyinToChars: Map<String, List<Pair<Char, Int>>> = emptyMap()

    private val slotCache = ConcurrentHashMap<String, String>()

    val isLoaded: Boolean
        get() = pinyinToChars.isNotEmpty()

    fun loadFromContextAssets(context: Context): Boolean {
        if (isLoaded) return true
        return runCatching {
            context.assets.open(ASSET_8105_PATH).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    loadFromLines(reader.lineSequence())
                }
            }
            isLoaded
        }.getOrDefault(false)
    }

    fun loadFromLines(lines: Sequence<String>) {
        val grouped = HashMap<String, ArrayList<Pair<Char, Int>>>(512)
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
        }
        if (grouped.isNotEmpty()) {
            for ((_, list) in grouped) {
                list.sortByDescending { it.second }
            }
            slotCache.clear()
            pinyinToChars = grouped
        }
    }

    /**
     * Returns up to [maxChars] frequency-ranked candidate characters for a 2-key 14-key slot `(t1, t2)`.
     */
    fun charsForSlot(t1: Char, t2: Char, maxChars: Int = MAX_CHARS_PER_SLOT): String {
        val table = pinyinToChars
        if (table.isEmpty()) return ""
        val key = "$t1$t2"
        if (maxChars == MAX_CHARS_PER_SLOT) {
            slotCache[key]?.let { return it }
        }

        val l1 = Flypy14KeyHelper.tokenToLetters(t1)
        val l2 = Flypy14KeyHelper.tokenToLetters(t2)
        if (l1.isEmpty() || l2.isEmpty()) return ""

        val bestWeight = HashMap<Char, Int>(128)
        for (a in l1) {
            for (b in l2) {
                val py = Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["$a$b"] ?: continue
                val entries = table[py] ?: continue
                for ((ch, wt) in entries) {
                    val prev = bestWeight[ch]
                    if (prev == null || wt > prev) {
                        bestWeight[ch] = wt
                    }
                }
            }
        }
        if (bestWeight.isEmpty()) return ""

        val sorted = bestWeight.entries
            .sortedByDescending { it.value }
            .take(maxChars)
        val sb = StringBuilder(sorted.size)
        for (e in sorted) {
            sb.append(e.key)
        }
        val result = sb.toString()
        if (maxChars == MAX_CHARS_PER_SLOT) {
            slotCache[key] = result
        }
        return result
    }

    /**
     * Parses a 14-key [rawCode] into per-syllable candidate char lists for neural beam decoding.
     *
     * Returns `null` when:
     * - The char index is not yet loaded.
     * - [rawCode] contains an incomplete (odd-length) syllable segment or non-Flypy14 characters.
     * - Any 2-key slot maps to zero valid Xiaohe Mandarin syllables (e.g. English typing).
     * - Total syllable count is outside `[MIN_BEAM_SYLLABLES, MAX_BEAM_SYLLABLES]` (`3..20`).
     */
    fun resolveSlotsForRawCode(rawCode: String): List<String>? {
        if (!isLoaded || rawCode.isEmpty()) return null
        if (rawCode.startsWith(";") || rawCode.startsWith("/")) return null
        if (rawCode.endsWith("'")) return null

        val segments = rawCode.split('\'')
        val slots = ArrayList<String>(rawCode.length / 2)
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
                val chars = charsForSlot(c1, c2)
                if (chars.isEmpty()) return null
                slots.add(chars)
                if (slots.size > MAX_BEAM_SYLLABLES) return null
                i += 2
            }
        }
        if (slots.size < MIN_BEAM_SYLLABLES) return null
        return slots
    }

    companion object {
        const val ASSET_8105_PATH: String = "rime/cn_dicts/8105.dict.yaml"
        const val MAX_CHARS_PER_SLOT: Int = 80
        const val MIN_BEAM_SYLLABLES: Int = 3
        const val MAX_BEAM_SYLLABLES: Int = 20

        val shared: Flypy14SlotCharIndex = Flypy14SlotCharIndex()
    }
}
